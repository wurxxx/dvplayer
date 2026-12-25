using System.ComponentModel;
using System.IO;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Effects;
using System.Windows.Media.Imaging;
using System.Windows.Navigation;
using System.Windows.Shell;
using System.Windows.Threading;
using DvPlayer.Controls;
using DvPlayer.Dialogs;
using DvPlayer.Services;
using DvPlayer.Views;
using Wpf.Ui.Controls;

namespace DvPlayer;

public partial class MainWindow : FluentWindow
{
    /// <summary>托盘图标：设置打开时才有；隐藏到托盘期间靠它回来。</summary>
    private TrayIcon? _tray;

    /// <summary>从托盘菜单退出：重写关闭流程，真的关掉程序。</summary>
    private bool _exiting;

    private readonly DispatcherTimer _syncTimer = new() { Interval = TimeSpan.FromMinutes(1) };

    /// <summary>--tray-test 期间允许关闭拦截（其它自检一律跑完就退）。</summary>
    private bool _trayTest;

    /// <summary>
    /// 最近一次非最小化的状态。最小化后从任务栏「关闭窗口」退出时，
    /// WindowState 已经是 Minimized，不能拿它判断上次是不是最大化。
    /// </summary>
    private WindowState _lastVisibleState = WindowState.Normal;

    /// <summary>
    /// 截图 / 播放 / 各种 -- 自检都是「跑完就退」，不能被托盘留住。
    /// 正常双击启动没有命令行参数。
    /// </summary>
    private static bool SelfCheckRun =>
        Environment.GetCommandLineArgs().Skip(1).Any(arg => arg.StartsWith("--", StringComparison.Ordinal));

    /// <summary>
    /// 自检用：模拟「上次退出时是最大化」，在窗口显示前就把状态设成最大化。
    /// 真实启动只有这一条路径能复现「按钮图标没同步」。
    /// </summary>
    private static bool StartMaximizedForTest =>
        Environment.GetCommandLineArgs().Contains("--window-start-maximized");

    public MainWindow()
    {
        InitializeComponent();

        // 设计稿 1440×900 是按 100% 缩放算的。笔记本常见的 125% / 150% 下
        // 工作区只有 1000×600 多 DIP，窗口按原尺寸居中就会顶出屏幕上方，
        // 标题区和右上角的窗口按钮都点不到。启动时先收一次。
        FitToWorkArea();

        // 2K 屏上 1440×900 只占中间一块：记住用户上次调好的尺寸 / 最大化状态。
        // 放在 FitToWorkArea 之后：先保证能放得下，再套用保存值。
        ApplySavedWindowBounds();

        // 页面的 Loaded 早于窗口的 Loaded：这里先按当前 DPI 设一次海报解码比例，
        // 否则第一屏海报会按 100% 请求；窗口落到目标屏后再在
        // OnSourceInitialized / OnLoaded 里修正。
        PosterLoader.DpiScale = VisualTreeHelper.GetDpi(this).DpiScaleX;

        // v3.1 外壳：开合只认点击（☰ 胶囊 / 面板头部 ☰ / Ctrl+B），
        // 悬停不做预览展开——展开态一旦可被悬停收回，用户就找不到收回入口。
        _globalSearchTimer.Tick += OnGlobalSearchDebounceTick;
        // 上次退出是展开的：首帧直接摆成展开态，不放滑入动画。
        if (RailPinned)
        {
            _railExpanded = true;
            RailPanelShift.X = 0;
            RailPanel.Visibility = Visibility.Visible;
            // 胶囊整块淡掉（含右上角的更新红点）：展开态由面板底部承接提示。
            NavPillHost.Opacity = 0;
            NavPillHost.IsHitTestVisible = false;
        }
        ApplyShellLayout();
        ThemeService.Changed += () => Dispatcher.BeginInvoke(() =>
            RailMirror.Opacity = ThemeService.IsLight ? 0.14 : 0.22);
        RailMirror.Opacity = ThemeService.IsLight ? 0.14 : 0.22;

        // 顶栏液态玻璃：磨砂半径读色板键 TopBarGlassBlurRadius——
        // 换外观时整本色板被换掉，挂 ThemeService.Changed 重取；折射 / 高光 /
        // 暗角由控件内 HLSL 承担，tint 走控件 TintBrush（XAML DynamicResource）。
        ApplyTopBarGlassFrostRadius();
        ThemeService.Changed += ApplyTopBarGlassFrostRadius;

        // 页面级切换动画：换页前拆旧覆盖层、给出详情记下旧页并抑制其重载
        // （见字段区注释）。
        ContentFrame.Navigating += OnContentNavigating;

        Loaded += OnLoaded;
        _syncTimer.Tick += async (_, _) =>
        {
            if (IsActive && (AppServices.Instance.Settings.SyncRefreshMinutes ?? 5) > 0)
                await SyncAutoRunner.RunIfDueAsync(false);
        };
        Activated += async (_, _) =>
        {
            _syncTimer.Start();
            await SyncAutoRunner.RunIfDueAsync(true);
        };
        Deactivated += (_, _) => _syncTimer.Stop();

        // 第二个实例双击 exe 时会广播 ActivateMessage：把主窗口从托盘叫出来。
        SourceInitialized += OnSourceInitialized;

        // 每个源连完都会发一次：侧栏的红绿灯跟着立刻变，不等最慢的源。
        AppServices.Instance.ConnectionChanged += OnConnectionsChanged;
        Closing += OnClosing;
        Closed += (_, _) =>
        {
            AppServices.Instance.ConnectionChanged -= OnConnectionsChanged;
            _tray?.Dispose();
        };
    }

    private void OnConnectionsChanged(object? sender, EventArgs e) =>
        Dispatcher.BeginInvoke(UpdateSourceNavStatus);

    private void OnSourceInitialized(object? sender, EventArgs e)
    {
        if (PresentationSource.FromVisual(this) is HwndSource source)
        {
            source.AddHook(OnAppMessage);
        }

        // 窗口已经在目标显示器上创建：按真实 DPI 修正海报解码比例。
        PosterLoader.DpiScale = VisualTreeHelper.GetDpi(this).DpiScaleX;
    }

    /// <summary>第二个实例启动后广播「把主窗口叫出来」，这里接住。</summary>
    private IntPtr OnAppMessage(IntPtr hwnd, int message, IntPtr wParam, IntPtr lParam, ref bool handled)
    {
        if (message == App.ActivateMessage)
        {
            Dispatcher.BeginInvoke(ShowFromTray);
            handled = true;
        }

        return IntPtr.Zero;
    }

    /// <summary>
    /// 把设计稿尺寸收进当前显示器工作区（已扣掉任务栏），四周留 16 DIP。
    /// 窗口位置交给 XAML 的 <c>CenterScreen</c>，只要尺寸不超过工作区，
    /// 居中就不会算出负的顶边。
    /// </summary>
    private void FitToWorkArea()
    {
        var area = SystemParameters.WorkArea;
        if (area.Width < 320 || area.Height < 240)
        {
            // 读不到工作区（远程会话刚起来时可能出现）：保持 XAML 的默认值。
            return;
        }

        // 最小尺寸也得跟着放宽，否则 1366×768 / 125% 这种工作区高度不到
        // 700 DIP 的屏幕上，MinHeight=680 会让窗口根本缩不下来。
        var maxWidth = Math.Max(320, area.Width - WindowMargin * 2);
        var maxHeight = Math.Max(240, area.Height - WindowMargin * 2);
        MinWidth = Math.Min(MinWidth, maxWidth);
        MinHeight = Math.Min(MinHeight, maxHeight);

        var size = ClampToWorkArea(area, new Size(Width, Height));
        Width = size.Width;
        Height = size.Height;
    }

    /// <summary>套用上次退出时的窗口尺寸 / 位置；没有记录就保持 XAML 的设计尺寸。</summary>
    private void ApplySavedWindowBounds()
    {
        var settings = AppServices.Instance.Settings;

        if (settings.WindowWidth is double width &&
            settings.WindowHeight is double height)
        {
            // 只按主显示器工作区收拢：副屏上保存的尺寸 / 位置会被拉回主屏。
            // 单屏笔记本是当前目标环境；多屏记忆要按保存矩形选显示器，
            // 等真有多屏需求再做。
            var area = SystemParameters.WorkArea;
            Width = Math.Max(MinWidth,
                Math.Min(width, Math.Max(320, area.Width - WindowMargin * 2)));
            Height = Math.Max(MinHeight,
                Math.Min(height, Math.Max(240, area.Height - WindowMargin * 2)));

            if (settings.WindowLeft is double left && settings.WindowTop is double top)
            {
                // 显示器换了 / 拔了：位置收回工作区，别让窗口出现在屏幕外。
                // CenterScreen 会在显示时重新居中，手动定位要改成 Manual。
                WindowStartupLocation = WindowStartupLocation.Manual;
                Left = Math.Clamp(left, area.Left, Math.Max(area.Left, area.Right - Width));
                Top = Math.Clamp(top, area.Top, Math.Max(area.Top, area.Bottom - Height));
            }
        }

        // 先还原 Normal 尺寸 / 位置，再进入最大化：最大化状态下关闭时
        // RestoreBounds 取的是这里设好的 Normal 矩形，顺序反了就会把设计稿
        // 尺寸（1440×900）当成「还原尺寸」存下来。
        if (settings.WindowMaximized || StartMaximizedForTest)
        {
            WindowState = WindowState.Maximized;
            // 窗口还没显示时 StateChanged 不一定发：显式记下，
            // 「最大化启动 → 最小化 → 关闭」才不会丢最大化偏好。
            _lastVisibleState = WindowState.Maximized;
            // Show 之前设置最大化时，WPF 会把内部记录的上一状态一起改成
            // Maximized，创建窗口时的 WM_SIZE 因此不再触发 StateChanged。
            // 图标必须在这里主动同步，否则启动后按钮还画着「最大化」。
            UpdateMaximizeVisual();
        }
    }

    /// <summary>退出 / 收进托盘时记下窗口尺寸与位置（自检不写，别污染真实配置）。</summary>
    private void SaveWindowBounds()
    {
        if (SelfCheckRun)
        {
            return;
        }

        var bounds = WindowState == WindowState.Normal
            ? new Rect(Left, Top, Width, Height)
            : RestoreBounds;
        if (bounds.Width < 320 || bounds.Height < 240)
        {
            return;
        }

        // 只看最近一次非最小化的状态：最小化后从任务栏关闭时 WindowState
        // 可能已经是 Minimized，或者还没同步，都不能拿它判断最大化。
        var settings = AppServices.Instance.Settings;
        settings.WindowWidth = bounds.Width;
        settings.WindowHeight = bounds.Height;
        settings.WindowLeft = bounds.Left;
        settings.WindowTop = bounds.Top;
        settings.WindowMaximized = _lastVisibleState == WindowState.Maximized;
        settings.Save();
    }

    /// <summary>窗口四周留出的空隙（DIP），别贴死屏幕边缘和任务栏。</summary>
    private const double WindowMargin = 16;

    /// <summary>
    /// 尺寸夹进工作区：宽高各不超过「工作区 - 2×边距」。
    /// 抽成纯函数是为了自检能拿 125% / 150% 这些本机不一定有的工作区直接验算。
    /// </summary>
    internal static Size ClampToWorkArea(Rect area, Size desired)
    {
        var maxWidth = Math.Max(320, area.Width - WindowMargin * 2);
        var maxHeight = Math.Max(240, area.Height - WindowMargin * 2);
        return new Size(
            Math.Round(Math.Min(desired.Width, maxWidth)),
            Math.Round(Math.Min(desired.Height, maxHeight)));
    }

    private async void OnLoaded(object sender, RoutedEventArgs e)
    {
        // 启动时就是最大化不会走 StateChanged：这里按当前状态再校一次内容边距。
        UpdateMaximizedPadding();

        // 海报按物理像素请求：125% / 150% 缩放下载 / 解码得更大，显示不虚。
        PosterLoader.DpiScale = VisualTreeHelper.GetDpi(this).DpiScaleX;

        // 托盘图标跟设置走：打开「关闭时最小化到托盘」就常驻。
        SyncTrayIcon();

        try
        {
            await OnLoadedCoreAsync();
        }
        catch (Exception ex)
        {
            // async void 里没人 await：异常直接结束进程，脚本只能看到「没反应」。
            // 写清楚原因再退出，至少日志里能查到。
            Trace.Write("startup failed: " + ex);
            Application.Current.Shutdown(1);
        }
    }

    private async Task OnLoadedCoreAsync()
    {
        // --gpu-list：把 DXGI 枚举到的显卡写进 player.log，供远程核对选卡功能。
        if (Environment.GetCommandLineArgs().Contains("--gpu-list"))
        {
            var adapters = VideoAdapters.All();
            Trace.Write("gpu adapters: " +
                        (adapters.Count == 0 ? "(none)" : string.Join(" | ", adapters)));

            // 同一行命令里连「存的卡解析成哪块 / 是否回退自动」一起写出来，
            // 换机、拔卡这种失配分支不用真的换硬件也能核对。
            var stored = AppServices.Instance.Settings.VideoAdapter;
            var resolved = VideoAdapters.Match(stored, adapters);
            Trace.Write($"gpu selected=\"{stored ?? ""}\" resolved=\"{resolved ?? "(auto)"}\"");

            Application.Current.Shutdown();
            return;
        }

        // --tray-test <目录>：验证关闭收进托盘、从托盘显示、从托盘退出。
        if (ArgumentAfter("--tray-test") is { Length: > 0 } trayDir)
        {
            await RunTrayTestAsync(trayDir);
            return;
        }

        // --window-test：没人能手动点按钮，自检一遍最小化 / 最大化 / 关闭，
        // 结果写到 %TEMP%\dvplayer\window-test.log，供远程核对。
        if (Environment.GetCommandLineArgs().Contains("--window-test"))
        {
            await RunWindowTestAsync();
            return;
        }

        // --dialog-test：自动点一次确认、一次取消，验证深色确认框的返回值。
        if (Environment.GetCommandLineArgs().Contains("--dialog-test"))
        {
            var logPath = Path.Combine(Path.GetTempPath(), "dvplayer", "dialog-test.log");
            Directory.CreateDirectory(Path.GetDirectoryName(logPath)!);
            File.WriteAllText(logPath, "");
            void Log(string line) => File.AppendAllText(logPath, line + Environment.NewLine);

            // 确认框是模态的，用 DispatcherTimer 在它的消息循环里点按钮。
            void ClickLater(string name, int delay)
            {
                var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(delay) };
                timer.Tick += (_, _) =>
                {
                    timer.Stop();
                    var dialog = Application.Current.Windows.OfType<ConfirmDialog>().FirstOrDefault();
                    if (dialog?.FindName(name) is System.Windows.Controls.Button button)
                    {
                        button.RaiseEvent(new RoutedEventArgs(ButtonBase.ClickEvent));
                    }
                    else
                    {
                        Log($"找不到 {name}");
                    }
                };
                timer.Start();
            }

            ClickLater("ConfirmButton", 700);
            Log($"点确认 → Ask={ConfirmDialog.Ask(this, "删除服务器", "测试一下", "删除")}");

            ClickLater("CancelButton", 700);
            Log($"点取消 → Ask={ConfirmDialog.Ask(this, "删除服务器", "测试一下", "删除")}");

            Application.Current.Shutdown();
            return;
        }

        // --custom-import-test <文件>：走真实导入对话框（识别 → 确认导入），核对结果与落盘。
        // 只在显式设置 DVPLAYER_TEST_HOOKS=1 时启用，避免正式包暴露隐藏入口。
        if (Environment.GetEnvironmentVariable("DVPLAYER_TEST_HOOKS") == "1" &&
            ArgumentAfter("--custom-import-test") is { Length: > 0 } customFile)
        {
            var logPath = Path.Combine(Path.GetTempPath(), "dvplayer", "custom-import-test.log");
            Directory.CreateDirectory(Path.GetDirectoryName(logPath)!);
            File.WriteAllText(logPath, "");
            void Log(string line) => File.AppendAllText(logPath, line + Environment.NewLine);

            var dialog = new CustomSourceDialog(null, null);
            var stage = 0;
            var ticks = 0;
            var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(400) };
            timer.Tick += (_, _) =>
            {
                ticks++;
                try
                {
                    switch (stage)
                    {
                        case 0:
                            if (!dialog.IsLoaded) break;
                            dialog.LocalSourceRadio.IsChecked = true;
                            dialog.LocalPathBox.Text = customFile;
                            Log("选择文件=" + Path.GetFileName(customFile));
                            dialog.PreviewButton.RaiseEvent(new RoutedEventArgs(ButtonBase.ClickEvent));
                            Log("点击识别来源");
                            stage = 1;
                            ticks = 0;
                            break;
                        case 1:
                            if (dialog.ConfirmButton.Visibility == Visibility.Visible && dialog.ConfirmButton.IsEnabled)
                            {
                                Log("识别完成：" + dialog.StatusText.Text);
                                dialog.ConfirmButton.RaiseEvent(new RoutedEventArgs(ButtonBase.ClickEvent));
                                Log("点击确认导入");
                                stage = 2;
                                ticks = 0;
                            }
                            else if (ticks > 60)
                            {
                                Log("识别超时：" + dialog.StatusText.Text);
                                stage = 9;
                            }
                            break;
                        case 2:
                            if (dialog.ImportedSourceId is { Length: > 0 } importedId)
                            {
                                Log("导入成功 id=" + importedId);
                                Log("连接=" + dialog.ImportConnected);
                                Log("结果=" + dialog.ResultMessage);
                                stage = 8;
                            }
                            else if (ticks > 75)
                            {
                                Log("导入超时：" + dialog.StatusText.Text);
                                stage = 9;
                            }
                            break;
                    }
                }
                catch (Exception ex)
                {
                    Log("异常：" + ex.Message);
                    stage = 9;
                }

                if (stage >= 8)
                {
                    timer.Stop();
                    if (dialog.IsVisible)
                    {
                        dialog.Close();
                    }
                }
            };
            timer.Start();
            dialog.ShowDialog();
            var imported = dialog.ImportedSourceId;
            var persisted = imported is { Length: > 0 } &&
                            AppServices.Instance.Settings.Sources.Any(source => source.Id == imported);
            Log("设置已保存=" + persisted);
            Log("RESULT=" + (persisted ? "import-ok" : "import-failed"));
            Application.Current.Shutdown(persisted ? 0 : 1);
            return;
        }

        // --dialog-shot <目录>：把深色确认框单独渲染一张，检查它和页面是不是一套。
        if (ArgumentAfter("--dialog-shot") is { Length: > 0 } dialogDir)
        {
            var dialog = new ConfirmDialog();
            dialog.Configure("删除服务器",
                "删除服务器「飞牛影视」？\n播放记录与已收藏的进度都还在，\n重新添加这个源就能接上。",
                "删除", danger: true, showCancel: true);
            dialog.Owner = this;
            dialog.Show();
            await Task.Delay(700);

            var origin = dialog.PointToScreen(new Point(0, 0));
            var dpi = VisualTreeHelper.GetDpi(dialog);
            Trace.Write($"dialog bounds {dialog.ActualWidth:0}x{dialog.ActualHeight:0} " +
                        $"at {origin.X / dpi.DpiScaleX:0},{origin.Y / dpi.DpiScaleY:0}");

            UiCapture.Save(dialog, Path.Combine(dialogDir, "confirm.png"));
            dialog.Close();
            Application.Current.Shutdown();
            return;
        }

        // --update-shot <目录>：单独渲染「发现新版本」卡片，检查它和页面是不是一套。
        if (ArgumentAfter("--update-shot") is { Length: > 0 } updateDir)
        {
            var fakeVersion = ArgumentAfter("--fake-update") is { Length: > 0 } version
                ? version
                : "9.9.9";
            var result = UpdateService.FakeResult(fakeVersion);

            var dialog = new UpdateDialog();
            dialog.Configure(result, AppServices.AppVersion);
            dialog.Owner = this;
            dialog.Show();
            await Task.Delay(700);

            UiCapture.Save(dialog, Path.Combine(updateDir, "update-dialog.png"));
            dialog.Close();
            Application.Current.Shutdown();
            return;
        }

        // --update-verify <url>：下载安装包并按 GitHub 的 sha256 / size 校验，
        // 结果写日志。用来核对应用内更新的下载与摘要校验链路。
        if (ArgumentAfter("--update-verify") is { Length: > 0 } verifyUrl)
        {
            var sha = ArgumentAfter("--update-sha") ?? "";
            var size = long.TryParse(ArgumentAfter("--update-size"), out var parsedSize)
                ? parsedSize
                : (long?)null;
            try
            {
                var path = await UpdateInstaller.DownloadAsync(
                    verifyUrl, proxy: null, "0.0.0", sha, size, CancellationToken.None);
                Trace.Write($"update verify ok bytes={new FileInfo(path).Length}");
                File.Delete(path);
            }
            catch (Exception ex)
            {
                Trace.Write("update verify failed: " + ex.Message);
                Environment.ExitCode = 1;
            }

            Application.Current.Shutdown();
            return;
        }

        // --ui-test <目录>：单独渲染「搜索框 + 深色滚动条」，验证点整块能聚焦、
        // 滚动条不再是系统浅色条。没人能远程点界面，只能靠这个核对。
        if (ArgumentAfter("--ui-test") is { Length: > 0 } uiDir)
        {
            await RunUiTestAsync(uiDir);
            return;
        }

        var shotDir = ScreenshotDir();
        var start = StartTag();

        // 先定当前源，服务器首页才知道该拉哪个源；顺便把左下角版本显示出来。
        RefreshSourceStatus();

        Trace.Write($"startup page tag={start} setting={AppServices.Instance.Settings.StartPage}");

        // 启动页都是真实菜单项：选中哪一项，右边就是哪一页。
        SelectNav(start);

        // 每日推荐：当天已有缓存就只补匹配，不重复请求 TMDB / 豆瓣。
        _ = DailyService.RefreshIfNeededAsync();

        // 顺手查一次更新：不挡启动，有结果才在左下角版本号下面提示。
        UpdateService.AvailabilityChanged -= OnUpdateAvailabilityChanged;
        UpdateService.AvailabilityChanged += OnUpdateAvailabilityChanged;
        _ = CheckUpdatesOnStartupAsync();

        // --switch-line <源 id>=<地址>：启动后 2 秒切一条线路——这时第一轮连接
        // 通常还没结束，正好覆盖「上一轮的写回不能盖掉用户刚切的线路」。
        if (ArgumentAfter("--switch-line") is { Length: > 0 } earlySwitch &&
            earlySwitch.Contains('='))
        {
            var spec = earlySwitch;
            _ = Task.Delay(2000).ContinueWith(_ => Dispatcher.BeginInvoke(new Action(() =>
            {
                var sep = spec.IndexOf('=');
                if (sep <= 0)
                {
                    return;
                }

                if (AppServices.Instance.SwitchLine(spec[..sep], spec[(sep + 1)..]))
                {
                    _ = AppServices.Instance.ConnectAllAsync();
                }
            })));
        }

        // 截图巡检时不受「启动时自动连接」开关影响，否则回归会拍到空页面。
        if (AppServices.Instance.Settings.AutoConnect || shotDir is not null)
        {
            await TryAutoConnectAsync();
        }
        else
        {
            RefreshSourceStatus();
        }

        // --source <源 id>：把首页范围切到某个源（默认停在「全部源」/上次的源）。
        // 回归「继续观看」要看某个源自己的记录时用得上。
        if (ArgumentAfter("--source") is { Length: > 0 } shotSource &&
            AppServices.Instance.Settings.Sources.Any(s => s.Id == shotSource))
        {
            OpenSource(shotSource);
            await Task.Delay(1500);
        }

        // --subtitle-test <itemId>：验证详情页/播放器共用的字幕自动选择结果。
        if (ArgumentAfter("--subtitle-test") is { Length: > 0 } subtitleItem &&
            AppServices.Instance.Core is { } subtitleCore)
        {
            var info = subtitleCore.MediaInfo(subtitleItem);
            if (info.Ok && info.Data is { } data)
            {
                var index = TrackPrefs.ResolveSubtitle(subtitleItem, data.Subtitles);
                var name = index >= 0 && index < data.Subtitles.Count
                    ? TrackPrefs.SubtitleName(data.Subtitles[index])
                    : "关闭";
                Trace.Write($"subtitle test item={subtitleItem} subs={data.Subtitles.Count} " +
                            $"index={index} name={name}");
            }
            else
            {
                Trace.Write($"subtitle test item={subtitleItem} failed={info.Error}");
            }

            Close();
            return;
        }

        // --cloud-check：远程只读核对账号资料、首页、标准库浏览与详情资源接口。
        if (Environment.GetCommandLineArgs().Contains("--cloud-check") &&
            AppServices.Instance.Core is { } checkCore)
        {
            try
            {
                var cloud = AppServices.Instance.Settings.Sources
                    .FirstOrDefault(s => s.Kind is "p115" or "quark");
                if (cloud is not null)
                {
                    var profile = await CloudCatalog.Call(new { op = "profile", source = cloud.Id });
                    string P(string key) => profile.TryGetProperty(key, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() ?? "" : "";
                    string Raw(string key) => profile.TryGetProperty(key, out var v) ? v.GetRawText() : "";
                    var hasAvatar = P("avatar").Length > 0;
                    Trace.Write($"cloud-check profile kind={cloud.Kind} name={P("name")} userId={P("userId")} vip={Raw("vip")} member={P("membership")} avatar={hasAvatar} used={Raw("used")} total={Raw("total")} warning={P("warning")} debug={Raw("_debugKeys")} type={Raw("_debugType")}");
                }
                var home = await CloudCatalog.Call(new { op = "home" });
                var libraries = home.TryGetProperty("libraries", out var libs) && libs.ValueKind == JsonValueKind.Array
                    ? libs.EnumerateArray().ToList() : new List<JsonElement>();
                Trace.Write($"cloud-check home libraries={libraries.Count}");
                if (libraries.Count > 0)
                {
                    var id = libraries[0].GetProperty("id").GetInt64();
                    var title = libraries[0].TryGetProperty("name", out var n) ? n.GetString() : "";
                    var list = await CloudCatalog.Call(new { op = "list", id, browse = true, offset = 0, limit = 20 });
                    var count = list.TryGetProperty("items", out var rows) && rows.ValueKind == JsonValueKind.Array ? rows.GetArrayLength() : 0;
                    Trace.Write($"cloud-check list id={id} title={title} items={count}");
                    var found = await Task.Run(() => checkCore.Discover("", Array.Empty<string>(), new[] { "catalog:" + id }, 0, 20));
                    Trace.Write($"cloud-check discover ok={found.Ok} items={found.Data?.Items.Count ?? 0} more={found.Data?.More} err={found.Error ?? ""}");
                    if (found.Data?.Items.FirstOrDefault() is { } item)
                    {
                        Trace.Write($"cloud-check item id={item.Id} kind={item.Kind} title={item.Title} poster={!string.IsNullOrEmpty(item.PosterPath)} tmdb={item.TmdbId}");
                        var detail = await Task.Run(() => checkCore.ItemDetail(item.Id));
                        var source = await Task.Run(() => checkCore.ItemSources(item.Id, true));
                        ApiResult<ImageSourceDto>? image = string.IsNullOrWhiteSpace(item.PosterPath) ? null : checkCore.ImageSource(item.PosterPath, 320);
                        Trace.Write($"cloud-check detail ok={detail.Ok} kind={detail.Data?.Kind} title={detail.Data?.Title} sources={source.Data?.Count ?? 0} sourceErr={source.Error ?? ""} image={image?.Ok} imageErr={image?.Error ?? ""}");
                    }
                }
            }
            catch (Exception ex)
            {
                Trace.Write("cloud-check failed: " + ex.Message);
            }
            Close();
            return;
        }

        // --search-test <关键词>：打印聚合搜索的条目 / 来源，以及详情页「资源」
        // 列表的行数。同一部片在同一个源里有多条（剧 + 季）时应该只算一个来源。
        if (ArgumentAfter("--search-test") is { Length: > 0 } searchQuery &&
            AppServices.Instance.Core is { } searchCore)
        {
            var result = await Task.Run(() => searchCore.Search(searchQuery));
            var found = result.Data?.Items ?? new List<MediaItemDto>();
            Trace.Write($"search test query={searchQuery} ok={result.Ok} " +
                        $"n={found.Count} err={result.Error}");
            for (var index = 0; index < found.Count; index++)
            {
                var item = found[index];
                var sources = item.Sources ?? new List<ItemSourceDto>();
                Trace.Write($"search item {item.Id} | {item.Title} | {item.Kind} | " +
                            $"sources={sources.Count} [" +
                            string.Join(" | ", sources.Select(source =>
                                $"{source.SourceName}#{source.SourceId}:{source.ItemId}")) +
                            "]");

                // 「资源」列表每次都要重新搜一遍，只查前几条，别把 80 条都跑一遍。
                if (index < 5)
                {
                    var rows = searchCore.ItemSources(item.Id);
                    var rowText = string.Join(" | ", (rows.Data ?? new List<ItemSourceDto>())
                        .Select(source => $"{source.SourceName}#{source.SourceId}:{source.ItemId}"));
                    Trace.Write($"search rows {item.Id} ok={rows.Ok} " +
                                $"n={rows.Data?.Count ?? 0} [{rowText}]");
                }
            }

            Close();
            return;
        }

        // --libs-test：逐个媒体库打印前几条，核对多库时数据有没有串。
        if (Environment.GetCommandLineArgs().Contains("--libs-test") &&
            AppServices.Instance.Core is { } libsCore)
        {
            var libs = await Task.Run(libsCore.Libraries);
            var list = libs.Data ?? new List<MediaLibraryDto>();
            Trace.Write($"libs test n={list.Count} ok={libs.Ok} err={libs.Error}");
            foreach (var library in list)
            {
                var page = await Task.Run(() => libsCore.Items(
                    library.Id, 1, 6, new ListQuery { Sort = "added", Descending = true }));
                Trace.Write($"libs test {library.Id} | {library.Title} | " +
                            $"total={page.Data?.Total} ok={page.Ok} err={page.Error}");
                foreach (var item in page.Data?.Items ?? new List<MediaItemDto>())
                {
                    Trace.Write($"  item {item.Id} | {item.Title} | {item.PosterPath}");
                }
            }

            Close();
            return;
        }

        // --drag-test：模拟「指针停在同一格」两次，验证不会 A/B 来回换。
        if (Environment.GetCommandLineArgs().Contains("--drag-test"))
        {
            SourceNav.UpdateLayout();
            RunDragStabilityTest();
            (ContentFrame.Content as SourcesPage)?.RunDragStabilityTest();
            Close();
            return;
        }

        // --reorder-test：直接调用拖动排序的落位逻辑，验证设置顺序真的写回。
        if (Environment.GetCommandLineArgs().Contains("--reorder-test"))
        {
            var sources = AppServices.Instance.Settings.Sources;
            var before = string.Join(" | ", sources.Select(s => s.Name));
            if (sources.Count >= 3)
            {
                MoveSourceOrder(sources[0].Id, sources[2].Id);
                (ContentFrame.Content as SourcesPage)?.ReloadOrder();
            }
            var after = string.Join(" | ", sources.Select(s => s.Name));
            Trace.Write($"reorder test before: {before} / after: {after}");
            Close();
            return;
        }

        // --playlist <容器 id>：只量选集加载耗时（不起播放器、不占带宽），
        // 用来对比「边播边拼选集」时服务端响应慢多少。
        if (ArgumentAfter("--playlist") is { Length: > 0 } playlistOnly &&
            AppServices.Instance.Core is { } playlistCore)
        {
            var loaded = await Playlists.LoadAsync(playlistCore, playlistOnly);
            Trace.Write($"--playlist items={loaded.Items.Count} title={loaded.Title}");
            Close();
            return;
        }

        // --play-record [序号]：从观看记录续播，验证选集列表真的拼出来了。
        // 加 --play-from-start：同一条记录改走「重头看」路径（显式 0 起播），
        // 关窗后核对记录里的旧位置没被本次小位置洗掉（上报地板巡检）。
        if (ArgumentAfter("--play-record") is { Length: > 0 } recordArg &&
            ArgumentAfter("--play-shot") is { Length: > 0 } recordDir)
        {
            await CaptureRecordAsync(recordArg, recordDir,
                fromStart: Environment.GetCommandLineArgs()
                    .Contains("--play-from-start", StringComparer.Ordinal));
            Close();
            return;
        }

        // --disc-menu <iso> --disc-shot <目录>：进盘内菜单，截菜单画面并试按键。
        // `--disc-menu-trace`：把 mpv 的 stream 日志提到 trace，libbluray 的
        // GC / IG 鼠标命中细节会进 mpv 的 log-file，查「菜单点不动」用。
        // 无值开关：`ArgumentAfter` 会把下一个 `--xxx` 当成没有，所以直接查。
        if (Environment.GetCommandLineArgs().Contains("--disc-menu-trace"))
        {
            DvPlayer.Player.LibMpvProcess.TraceLibbluray = true;
        }

        if (ArgumentAfter("--disc-menu") is { Length: > 0 } discMenuIso &&
            ArgumentAfter("--disc-shot") is { Length: > 0 } discMenuDir)
        {
            await CaptureDiscMenuAsync(discMenuIso, discMenuDir);
            return;
        }

        // --disc-list <iso> --disc-shot <目录>：只截原盘标题选择框。
        if (ArgumentAfter("--disc-list") is { Length: > 0 } discListIso &&
            ArgumentAfter("--disc-shot") is { Length: > 0 } discListDir)
        {
            await CaptureDiscListAsync(discListIso, discListDir);
            return;
        }

        // --play-file <路径>：直接播本地文件，跳过媒体库。
        // 用来验字幕这类与片源无关的能力（造一条双字幕样片最省事）。
        if (ArgumentAfter("--play-file") is { Length: > 0 } localFile)
        {
            var filePlayer = PlayWindow.OpenFile(this, localFile);

            if (ArgumentAfter("--play-focus-shot") is { Length: > 0 } focusDir)
            {
                Directory.CreateDirectory(focusDir);
                await filePlayer.RunChromeFocusHideTestAsync(focusDir);
            }
            else if (ArgumentAfter("--play-input") is { Length: > 0 } inputDir)
            {
                // 本地样片也走真实鼠标输入自检：与 --play <itemId> --play-shot
                // --play-input 同一条 RunInputTestAsync 路径。计划任务起的进程
                // 拿前台锁，Activate 可能不提窗口，用 AttachThreadInput 那套。
                Directory.CreateDirectory(inputDir);
                await Task.Delay(9000);
                filePlayer.BringToFrontForShot();
                await Task.Delay(600);
                await filePlayer.RunInputTestAsync(inputDir);
                await Task.Delay(600);
                UiCapture.SaveDesktop(Path.Combine(inputDir, "desktop-input.png"));
            }
            else if (ArgumentAfter("--play-click-probe") is { Length: > 0 } probeDir)
            {
                // 进程内模拟探针：不走合成鼠标事件，控制台会话锁屏时也能跑。
                Directory.CreateDirectory(probeDir);
                await Task.Delay(9000);
                await filePlayer.RunSurfaceClickProbeAsync(probeDir);
                await Task.Delay(300);
            }
            else if (ArgumentAfter("--play-chapter-probe") is { Length: > 0 } chapterDir)
            {
                // 章节探针：章节按钮 / 章节面板 / 点行跳章起点（结果写 player.log）。
                Directory.CreateDirectory(chapterDir);
                await Task.Delay(9000);
                await filePlayer.RunChapterProbeAsync(chapterDir);
                await Task.Delay(300);
            }
            else if (ArgumentAfter("--play-fullscreen-keys") is { Length: > 0 })
            {
                // 回车 / Esc / F11 全屏快捷键回归：真实键盘事件，结果写 player.log。
                await Task.Delay(9000);
                filePlayer.BringToFrontForShot();
                await Task.Delay(600);
                await filePlayer.RunFullscreenKeyTestAsync();
                await Task.Delay(500);
                filePlayer.Close();
                Close();
                return;
            }
            else if (ArgumentAfter("--play-check") is { Length: > 0 } fileCheckDir)
            {
                await RunPlayCheckAsync(null, fileCheckDir, filePlayer);
            }
            else if (ArgumentAfter("--play-shot") is { Length: > 0 } fileShotDir)
            {
                // 本地文件也走播放页截图：验进度条悬停这类与片源无关的壳能力。
                Directory.CreateDirectory(fileShotDir);
                await Task.Delay(9000);
                filePlayer.ShowChromeForShot();
                filePlayer.SetShotBackground(true);
                await Task.Delay(600);
                UiCapture.Save(filePlayer, Path.Combine(fileShotDir, "play-file.png"));
                await CaptureSeekHoverAsync(filePlayer, fileShotDir);
                filePlayer.Close();
                Close();
                return;
            }
            else if (ArgumentAfter("--chrome-shot") is { Length: > 0 } chromeDir)
            {
                await CaptureChromeShotAsync(filePlayer, chromeDir);
            }
            else
            {
                await Task.Delay(9000);
            }

            filePlayer.Close();
            Close();
            return;
        }

        // --play-iso <iso>：直接播蓝光原盘；--play-iso-title N 选标题。
        if (ArgumentAfter("--play-iso") is { Length: > 0 } isoPath)
        {
            var isoTitle = int.TryParse(ArgumentAfter("--play-iso-title"), out var wanted)
                ? wanted
                : (int?)null;
            var discStart = double.TryParse(ArgumentAfter("--play-start"), out var discAt)
                ? Math.Max(0, discAt)
                : (double?)null;

            if (ArgumentAfter("--play-check") is { Length: > 0 } isoCheckDir)
            {
                var discPlayer = await OpenDiscAsync(isoPath, isoTitle, discStart, silent: true);
                if (discPlayer is not null)
                {
                    await RunPlayCheckAsync(null, isoCheckDir, discPlayer);
                }

                Close();
                return;
            }

            if (ArgumentAfter("--play-shot") is { Length: > 0 } isoShotDir)
            {
                await CaptureDiscAsync(isoPath, isoTitle, discStart, isoShotDir);
                Close();
                return;
            }

            var discWindow = await OpenDiscAsync(isoPath, isoTitle, discStart, silent: true);
            if (int.TryParse(ArgumentAfter("--play-seconds"), out var discSeconds) &&
                discSeconds > 0)
            {
                await Task.Delay(TimeSpan.FromSeconds(discSeconds));
                discWindow?.Close();
                Close();
            }

            return;
        }

        // 脚本化验证用：--play <itemId>，可再加 --play-seconds N 自动退出。
        var playId = ArgumentAfter("--play");
        if (playId is not null)
        {
            // --play-fail-shot <目录>：验证「打开失败不关窗」——窗内错误面板 + 重试。
            if (ArgumentAfter("--play-fail-shot") is { Length: > 0 } failDir)
            {
                Directory.CreateDirectory(failDir);
                var failed = await PlayWindow.OpenAsync(this, playId);
                Trace.Write($"fail shot open player={failed is not null} " +
                            $"alive={failed?.IsAlive}");
                await Task.Delay(1200);
                if (failed is { IsAlive: true })
                {
                    UiCapture.Save(failed, Path.Combine(failDir, "error.png"));
                    failed.RetryForShot();
                    await Task.Delay(3000);
                    Trace.Write($"fail shot retry alive={failed.IsAlive}");
                    UiCapture.Save(failed, Path.Combine(failDir, "error-retry.png"));
                }

                failed?.Close();
                Close();
                return;
            }

            // --play-cover-shot <目录>：抓打开遮罩（慢网络下不能透出桌面）。1.5 秒一张，
            // 12 秒再一张，31 秒第三张，验证「一直没出画面时黑底始终不透明」。
            if (ArgumentAfter("--play-cover-shot") is { Length: > 0 } coverDir)
            {
                Directory.CreateDirectory(coverDir);
                var coverPlayer = await PlayWindow.OpenAsync(this, playId);
                Trace.Write($"cover shot open player={coverPlayer is not null}");
                await Task.Delay(1500);
                Trace.Write($"cover shot 1 player={coverPlayer is not null} alive={coverPlayer?.IsAlive}");
                if (coverPlayer is { IsAlive: true })
                {
                    Trace.Write("cover shot cursor " + coverPlayer.ProbeCursorForShot());
                    UiCapture.SaveDesktop(Path.Combine(coverDir, "opening-desktop.png"));
                    UiCapture.Save(coverPlayer, Path.Combine(coverDir, "opening.png"));

                    // 打开遮罩上双击：应当最大化（不是全屏），顶栏和右上角三按钮还在，
                    // 指针仍旧是箭头；再走一次同一条路径还原成窗口态。
                    Trace.Write("cover shot dblclick max " + coverPlayer.ProbeOpeningDoubleClick());
                    await Task.Delay(700);
                    UiCapture.SaveDesktop(Path.Combine(coverDir, "opening-max-desktop.png"));
                    UiCapture.Save(coverPlayer, Path.Combine(coverDir, "opening-max.png"));
                    Trace.Write("cover shot dblclick restore " + coverPlayer.ProbeOpeningDoubleClick());
                    await Task.Delay(400);
                }

                await Task.Delay(10500);
                Trace.Write($"cover shot 12 player={coverPlayer is not null} alive={coverPlayer?.IsAlive}");
                if (coverPlayer is { IsAlive: true })
                {
                    UiCapture.SaveDesktop(Path.Combine(coverDir, "opening-12s-desktop.png"));
                    UiCapture.Save(coverPlayer, Path.Combine(coverDir, "opening-12s.png"));
                }

                await Task.Delay(19000);
                Trace.Write($"cover shot 31 player={coverPlayer is not null} alive={coverPlayer?.IsAlive}");
                if (coverPlayer is { IsAlive: true })
                {
                    UiCapture.Save(coverPlayer, Path.Combine(coverDir, "opening-31s.png"));
                }

                coverPlayer?.Close();
                Close();
                return;
            }

            // --play-fullscreen-shot <png>：点窗口右上角的最大化（出画后 = 真正全屏），
            // 从桌面抓一张，核对任务栏是否被盖住、窗口按钮是否收掉。
            if (ArgumentAfter("--play-fullscreen-shot") is { Length: > 0 } fullscreenShot)
            {
                var fsPlayer = await PlayWindow.OpenAsync(this, playId);
                await Task.Delay(7000);
                if (fsPlayer is { IsAlive: true })
                {
                    // 等首帧：出画前点最大化只是铺满工作区，测不到全屏。
                    for (var i = 0; i < 60 && !fsPlayer.ReadyForShot; i++)
                    {
                        await Task.Delay(500);
                    }

                    fsPlayer.BringToFrontForShot();
                    await Task.Delay(600);
                    fsPlayer.ClickMaximizeForShot();
                    await Task.Delay(1500);
                    UiCapture.SaveDesktop(fullscreenShot);
                    var fsDir = Path.GetDirectoryName(fullscreenShot)!;
                    UiCapture.Save(fsPlayer, Path.Combine(fsDir, "play-fullscreen.png"));
                    Trace.Write("fullscreen shot " + fsPlayer.DescribeFeatureState());
                    Trace.Write("fullscreen cover " + fsPlayer.ProbeFullscreenCoverForShot());

                    // 再点一次同一个按钮：应该退回窗口态，右上角按钮回来。
                    fsPlayer.ClickMaximizeForShot();
                    await Task.Delay(900);
                    UiCapture.Save(fsPlayer, Path.Combine(fsDir, "play-windowed.png"));
                    Trace.Write("exit fullscreen " + fsPlayer.DescribeFeatureState());
                    Trace.Write("windowed cover " + fsPlayer.ProbeFullscreenCoverForShot());
                }
                else
                {
                    Trace.Write("fullscreen shot player missing");
                }

                fsPlayer?.Close();
                Close();
                return;
            }

            // --play-narrow-shot <png>：收成竖屏窄窗，核对片名从左边开始、不被挤断。
            if (ArgumentAfter("--play-narrow-shot") is { Length: > 0 } narrowShot)
            {
                var narrow = await PlayWindow.OpenAsync(this, playId);
                for (var i = 0; i < 60 && narrow is { IsAlive: true } && !narrow.ReadyForShot; i++)
                {
                    await Task.Delay(500);
                }

                if (narrow is { IsAlive: true })
                {
                    narrow.ResizeForShot(430, 760);
                    await Task.Delay(900);
                    UiCapture.Save(narrow, narrowShot);
                    Trace.Write("narrow shot " + narrow.DescribeFeatureState());

                    // 长片名回归：窄窗里标题必须被省略，不能压到右上角窗口按钮上。
                    narrow.SetTitleForShot("三界婚书，二胎夫君是真神 第二季 第 12 集 大结局 特别加长版");
                    await Task.Delay(400);
                    Trace.Write("long title " + narrow.DescribeTitleLayout());
                    UiCapture.Save(narrow,
                        Path.Combine(Path.GetDirectoryName(narrowShot) ?? ".", "narrow-long.png"));
                }

                narrow?.Close();
                Close();
                return;
            }

            // --play-shot <目录>：把播放页的控制条 / 选集 / 菜单各截一张。
            if (ArgumentAfter("--play-shot") is { Length: > 0 } playDir)
            {
                await CapturePlayerAsync(playId, playDir);
                Close();
                return;
            }

            // --play-check <目录>：五项功能自检，结果写 player.log。
            if (ArgumentAfter("--play-check") is { Length: > 0 } checkDir)
            {
                await RunPlayCheckAsync(playId, checkDir);
                Close();
                return;
            }

            // 自检：带上 `--play-series <剧 id>` 才有选集，下一集预加载只在这种
            // 形态下生效；`--play-start <秒>` 用来把起播点挪到片尾验自动接下一集。
            var series = await BuildShotPlaylistAsync().ConfigureAwait(true);
            var playStart = double.TryParse(ArgumentAfter("--play-start"), out var startAt)
                ? startAt
                : (double?)null;
            var player = await PlayWindow.OpenAsync(this, playId,
                startSeconds: playStart,
                playlist: series?.Items,
                seriesTitle: series?.Title);

            if (int.TryParse(ArgumentAfter("--play-seconds"), out var seconds) && seconds > 0)
            {
                await Task.Delay(TimeSpan.FromSeconds(seconds));
                player?.Close();
                Close();
            }

            return;
        }

        // --focus-hover <focus>:<hover>：焦点 + 真实悬停叠加态自检，
        // 抓真实桌面（含 adorner 焦点环）后退出，不跑页面巡检。
        if (ArgumentAfter("--focus-hover") is { Length: > 0 } focusHoverSpec)
        {
            await FocusHoverForShotAsync(
                focusHoverSpec, ScreenshotDir() ?? @"D:\dvshots-focushover\app");
            Application.Current.Shutdown();
            return;
        }

        // --focus-path <path>：☰ 焦点获取路径穷举自检，
        // 真实鼠标 / 键盘输入走系统输入队列，抓真实桌面后退出，不跑页面巡检。
        if (ArgumentAfter("--focus-path") is { Length: > 0 } focusPathSpec)
        {
            await FocusPathForShotAsync(
                focusPathSpec, ScreenshotDir() ?? @"D:\dvshots-focushover\app");
            Application.Current.Shutdown();
            return;
        }

        if (ArgumentAfter("--cloud-shot") is { Length: > 0 } cloudShotDir)
        {
            await CaptureCloudTourAsync(cloudShotDir);
            Application.Current.Shutdown();
            return;
        }

        if (ArgumentAfter("--cloud-dialogs-shot") is { Length: > 0 } cloudDialogDir)
        {
            await CaptureCloudDialogsAsync(cloudDialogDir);
            Application.Current.Shutdown();
            return;
        }

        if (ArgumentAfter("--cloud-detail-shot") is { Length: > 0 } cloudDetailDir)
        {
            await CaptureCloudDetailAsync(cloudDetailDir);
            Application.Current.Shutdown();
            return;
        }

        if (ArgumentAfter("--source-popup-shot") is { Length: > 0 } popupShotDir)
        {
            await CaptureSourcePopupAsync(popupShotDir);
            Application.Current.Shutdown();
            return;
        }

        if (shotDir is not null)
        {
            await CaptureTourAsync(shotDir);
        }
    }

    private async Task CaptureCloudTourAsync(string dir)
    {
        Directory.CreateDirectory(dir);
        // 远程会话断开时 DWM 不再出帧，软件渲染保证 RenderTargetBitmap 仍能取到内容。
        RenderOptions.ProcessRenderMode = RenderMode.SoftwareOnly;
        await Task.Delay(600);
        SelectNav("sources");
        await Task.Delay(4500);
        UiCapture.Save((FrameworkElement)Content, Path.Combine(dir, "sources.png"));
        SelectNav("libraries");
        await Task.Delay(4500);
        if (ContentFrame.Content is not LibrariesPage page)
        {
            Trace.Write("cloud shot: libraries page not ready");
            return;
        }
        UiCapture.Save((FrameworkElement)Content, Path.Combine(dir, "cloud-home.png"));
        if (page.OpenCloudBrowserForShot())
        {
            await Task.Delay(3000);
            UiCapture.Save((FrameworkElement)Content, Path.Combine(dir, "cloud-explorer.png"));
            if (page.CurrentCloudExplorer is { } explorer)
            {
                explorer.ShowSelectionForShot();
                await Task.Delay(600);
                UiCapture.Save((FrameworkElement)Content, Path.Combine(dir, "cloud-explorer-select.png"));
            }
        }
        if (!await page.OpenFirstCloudLibraryForShotAsync())
        {
            Trace.Write("cloud shot: no cloud library");
            return;
        }
        await Task.Delay(1500);
        UiCapture.Save((FrameworkElement)Content, Path.Combine(dir, "cloud-library.png"));
        if (!await page.OpenFirstCloudLibraryManagerForShotAsync())
        {
            Trace.Write("cloud shot: no cloud library manager");
            return;
        }
        UiCapture.Save((FrameworkElement)Content, Path.Combine(dir, "cloud-manager.png"));
        if (page.CurrentCloudLibrary is { } view)
        {
            await view.SetFilterForShotAsync("unmatched", "all", null);
            UiCapture.Save((FrameworkElement)Content, Path.Combine(dir, "cloud-library-unmatched.png"));
            await view.SetFilterForShotAsync("failed", "all", null);
            UiCapture.Save((FrameworkElement)Content, Path.Combine(dir, "cloud-library-failed.png"));
            await view.SetFilterForShotAsync("noPoster", "movie", null);
            UiCapture.Save((FrameworkElement)Content, Path.Combine(dir, "cloud-library-noposter.png"));
            await view.SetFilterForShotAsync("all", "all", "zzzzzz-no-such-movie-zzzz");
            UiCapture.Save((FrameworkElement)Content, Path.Combine(dir, "cloud-library-empty.png"));
            await view.SetFilterForShotAsync("all", "all", null);
            await view.OpenMatchForShotAsync(false, Path.Combine(dir, "cloud-match.png"), false, null);
            await view.OpenMatchForShotAsync(false, Path.Combine(dir, "cloud-match-results.png"), true, null);
            await view.OpenMatchForShotAsync(false, Path.Combine(dir, "cloud-match-empty.png"), true, "zzzzzzzz-no-such-movie-zzzz");
            await view.OpenMatchForShotAsync(true, Path.Combine(dir, "cloud-match-posters.png"), false, "12405");
            WindowState = WindowState.Normal;
            Width = 1100;
            Height = 760;
            await Task.Delay(900);
            UiCapture.Save((FrameworkElement)Content, Path.Combine(dir, "cloud-library-narrow.png"));
            Width = 1440;
            Height = 900;
            await Task.Delay(700);
            await page.ShowScrapePrefsForShotAsync(Path.Combine(dir, "cloud-prefs.png"));
            ScrapePreferencesDialog.GlobalForShot(this, Path.Combine(dir, "cloud-prefs-global.png"));
            await view.OpenScrapeForShotAsync(Path.Combine(dir, "cloud-scrape.png"));
            await page.ShowCreateDialogForShotAsync(Path.Combine(dir, "cloud-create.png"));
        }
    }

    private async Task CaptureSourcePopupAsync(string dir)
    {
        Directory.CreateDirectory(dir);
        RenderOptions.ProcessRenderMode = RenderMode.SoftwareOnly;
        SelectNav("libraries");
        await Task.Delay(4500);
        var source = AppServices.Instance.Settings.Sources
            .FirstOrDefault(s => s.Kind is "p115" or "quark");
        if (source is null)
        {
            Trace.Write("source popup shot: no cloud source");
            return;
        }
        await ShowSourceDrillAsync(source);
        SourcePopup.IsOpen = true;
        await Task.Delay(900);
        if (SourcePopup.Child is FrameworkElement child)
            UiCapture.Save(child, Path.Combine(dir, "source-popup.png"));
    }

    private async Task CaptureCloudDetailAsync(string dir)
    {
        Directory.CreateDirectory(dir);
        RenderOptions.ProcessRenderMode = RenderMode.SoftwareOnly;
        SelectNav("libraries");
        await Task.Delay(4500);
        if (ContentFrame.Content is LibrariesPage page && await page.OpenFirstCloudDetailForShotAsync())
        {
            await Task.Delay(1200);
            UiCapture.Save((FrameworkElement)Content, Path.Combine(dir, "cloud-detail.png"));
        }
        else
        {
            Trace.Write("cloud detail shot: detail not ready");
        }
    }

    private async Task CaptureCloudDialogsAsync(string dir)
    {
        Directory.CreateDirectory(dir);
        RenderOptions.ProcessRenderMode = RenderMode.SoftwareOnly;
        SelectNav("libraries");
        await Task.Delay(4500);
        if (ContentFrame.Content is not LibrariesPage page ||
            !await page.OpenFirstCloudLibraryManagerForShotAsync())
        {
            Trace.Write("cloud dialogs shot: manager not ready");
            return;
        }
        await page.ShowScrapePrefsForShotAsync(Path.Combine(dir, "cloud-prefs.png"));
        ScrapePreferencesDialog.GlobalForShot(this, Path.Combine(dir, "cloud-prefs-global.png"));
        if (page.CurrentCloudLibrary is { } view)
            await view.OpenScrapeForShotAsync(Path.Combine(dir, "cloud-scrape.png"));
        await page.ShowCreateDialogForShotAsync(Path.Combine(dir, "cloud-create.png"));
    }

    /// <summary>
    /// --seek-hover &lt;0..1&gt;：真实鼠标停在进度条该比例处，截悬停时间预览。
    /// 没传这个参数就什么也不做；播放页 / 本地文件截图共用。
    /// </summary>
    private async Task CaptureSeekHoverAsync(PlayWindow player, string dir)
    {
        if (!double.TryParse(ArgumentAfter("--seek-hover"), out var seekHoverAt))
        {
            return;
        }

        player.BringToFrontForShot();
        await Task.Delay(400);
        Trace.Write("seek hover " + await player.HoverSeekForShot(seekHoverAt));
        UiCapture.Save(player, Path.Combine(dir, "play-seek-hover.png"));
        UiCapture.SaveDesktop(Path.Combine(dir, "desktop-seek-hover.png"));
        player.ClearSeekHoverForShot();
        await Task.Delay(250);
    }

    /// <summary>
    /// 播放页截图：等 mpv 出画面后分别截控制条、选集面板、音频菜单和「更多」菜单。
    /// 菜单是独立窗口，得单独渲染。
    /// </summary>
    private async Task CapturePlayerAsync(string itemId, string dir)
    {
        Directory.CreateDirectory(dir);

        var shot = await BuildShotPlaylistAsync().ConfigureAwait(true);
        var playlist = shot?.Items;
        var seriesTitle = shot?.Title;

        // `--play first` 让截图落在 --play-series 的第一集上，省得另外记一个集 id。
        if (itemId is "first" or "-")
        {
            if (playlist is not { Count: > 0 })
            {
                Trace.Write("--play first 需要 --play-series");
                return;
            }

            itemId = playlist[0].Id;
        }

        // --play-start 0：自检时强制从头上放，别接上次看过的位置（快播完时会把
        // 截图时间点撞到 EOF）。和 --play-check 用同一个参数。
        double? startOverride = null;
        if (double.TryParse(ArgumentAfter("--play-start"), out var startAt))
        {
            startOverride = Math.Max(0, startAt);
        }

        var player = await PlayWindow.OpenAsync(this, itemId, startOverride, playlist, seriesTitle);
        if (player is null)
        {
            return;
        }

        // --play-keys：真实键盘事件验证左右键快进 / Shift ±30 秒。
        if (Environment.GetCommandLineArgs().Contains("--play-keys"))
        {
            await Task.Delay(9000);
            player.Activate();
            await Task.Delay(600);
            await player.RunKeyboardTestAsync();
            player.Close();
            return;
        }

        // --play-surface-keys：视频窗在前台时按键是否转发到浮层快捷键。
        if (Environment.GetCommandLineArgs().Contains("--play-surface-keys"))
        {
            await Task.Delay(9000);
            await player.RunSurfaceKeyTestAsync();
            player.Close();
            return;
        }

        // --play-key-hide：控制条自动隐藏（焦点被清）后按键是否还生效。
        if (Environment.GetCommandLineArgs().Contains("--play-key-hide"))
        {
            await Task.Delay(3000);
            await player.RunKeyHideTestAsync();
            player.Close();
            return;
        }

        // --play-pin：真实鼠标点图钉，验证置顶落在两层窗口上、状态写进设置。
        if (Environment.GetCommandLineArgs().Contains("--play-pin"))
        {
            await Task.Delay(7000);
            player.Activate();
            await Task.Delay(600);
            await player.RunPinTestAsync(dir);
            UiCapture.SaveDesktop(Path.Combine(dir, "desktop-pin.png"));
            player.Close();
            return;
        }

        // --play-input：真实鼠标事件验证双击暂停 / 单击隐藏控件 / 拖窗口 / 改大小。
        if (ArgumentAfter("--play-input") is not null)
        {
            await Task.Delay(9000);
            // 计划任务起的进程拿前台锁，Activate 可能不提窗口，用 AttachThreadInput 那套。
            player.BringToFrontForShot();
            await Task.Delay(600);
            await player.RunInputTestAsync(dir);
            await Task.Delay(600);
            UiCapture.SaveDesktop(Path.Combine(dir, "desktop-input.png"));
            player.Close();
            return;
        }

        // --play-min：最小化 / 还原，验证浮层不会飘在桌面上。
        if (ArgumentAfter("--play-min") is not null)
        {
            await Task.Delay(9000);
            await player.RunMinimizeTestAsync(dir);
            player.Close();
            return;
        }

        // 打开后先看一眼：控制条应该立即出现（3 秒无操作才会自动隐藏）。
        await Task.Delay(1500);
        UiCapture.SaveDesktop(Path.Combine(dir, "desktop-open.png"));

        // 网络流要一会儿才出画面。
        await Task.Delay(8500);

        // 刚打开、还没碰过任何窗口时，控制条就该在。
        Trace.Write("player bounds (fresh) " + player.DescribeBounds());
        UiCapture.SaveDesktop(Path.Combine(dir, "desktop-early.png"));

        // 回归：最小化主窗口，播放窗是独立窗口，应该继续放着（视频 + 控制条都在）。
        WindowState = WindowState.Minimized;
        await Task.Delay(1500);
        Trace.Write("main minimized, player bounds " + player.DescribeBounds());
        UiCapture.SaveDesktop(Path.Combine(dir, "desktop-main-min.png"));
        WindowState = WindowState.Normal;
        await Task.Delay(1200);

        // 播放窗现在是独立窗口，库拿回前台会把它盖住；巡检要看播放窗，再点回它。
        Activate();
        await Task.Delay(600);
        player.Activate();
        await Task.Delay(800);

        // --play-end：跳到片尾，验证剧集接下一集、电影回到开头（窗口都不关）。
        if (ArgumentAfter("--play-end") is not null)
        {
            player.SkipToEndForShot();
            await Task.Delay(22000);
            Trace.Write("eof state " + player.DescribePlaybackState());
            player.ShowChromeForShot();
            await Task.Delay(600);
            UiCapture.SaveScreen(player, Path.Combine(dir, "play-next.png"));
            UiCapture.SaveDesktop(Path.Combine(dir, "desktop-end.png"));
            player.Close();
            return;
        }

        // --play-pick N：像点右侧选集那样切到第 N 集，验证是从头开始，
        // 而不是接着上一回看到的位置（看完的集会立刻 EOF 跳到下一集）。
        if (int.TryParse(ArgumentAfter("--play-pick"), out var pick) && playlist is { Count: > 0 })
        {
            player.PickEpisodeForShot(pick);
            await Task.Delay(9000);
            Trace.Write("pick state " + player.DescribePlaybackState());
            player.Close();
            return;
        }

        player.ShowChromeForShot();
        await Task.Delay(700);

        // --play-bounds WxH：把播放窗摆成窄窗口（竖屏短剧的 400 来像素宽），
        // 验证右侧面板会跟着收窄，不会左边被切掉。
        if (ArgumentAfter("--play-bounds")?.Split('x') is { Length: 2 } bounds &&
            double.TryParse(bounds[0], out var boundsWidth) &&
            double.TryParse(bounds[1], out var boundsHeight))
        {
            player.SetBoundsForShot(boundsWidth, boundsHeight);
            await Task.Delay(400);
        }

        Trace.Write("player bounds " + player.DescribeBounds());

        // 真实画面：从桌面抓，才能同时看到视频和浮层（RTB 只有浮层）。
        UiCapture.SaveDesktop(Path.Combine(dir, "desktop.png"));
        UiCapture.SaveScreen(player, Path.Combine(dir, "play-screen.png"));
        player.SetShotBackground(true);
        UiCapture.Save(player, Path.Combine(dir, "play.png"));

        await CaptureSeekHoverAsync(player, dir);

        // 播放器自己可能带着列表：剧集的选集，或原盘的标题（--play 直接点 ISO）。
        if (player.EpisodeCount > 0)
        {
            player.ShowEpisodesForShot();
            await Task.Delay(900);

            Trace.Write("episodes panel " + player.DescribeEpisodesPanel());

            // 透明底要等分层窗口重画一帧，立刻抓会拿到上一帧（全黑）。
            player.SetShotBackground(false);
            await Task.Delay(500);
            UiCapture.SaveScreen(player, Path.Combine(dir, "play-episodes-screen.png"));

            player.SetShotBackground(true);
            await Task.Delay(300);
            UiCapture.Save(player, Path.Combine(dir, "play-episodes.png"));
            player.ShowEpisodesForShot();
            await Task.Delay(300);
        }

        if (player.OpenAudioMenuForShot() is { } audioMenu)
        {
            await Task.Delay(700);
            UiCapture.Save(audioMenu, Path.Combine(dir, "play-audio.png"));
            audioMenu.IsOpen = false;
            await Task.Delay(300);
        }

        if (player.OpenSubtitleMenuForShot() is { } subtitleMenu)
        {
            await Task.Delay(700);
            UiCapture.Save(subtitleMenu, Path.Combine(dir, "play-subtitle.png"));
            subtitleMenu.IsOpen = false;
            await Task.Delay(300);
        }

        if (player.OpenMoreMenuForShot() is { } moreMenu)
        {
            await Task.Delay(700);
            UiCapture.Save(moreMenu, Path.Combine(dir, "play-more.png"));
            moreMenu.IsOpen = false;
            await Task.Delay(300);
        }

        player.ShowMediaInfoForShot();
        await Task.Delay(600);
        UiCapture.Save(player, Path.Combine(dir, "play-info.png"));

        player.Close();
    }

    /// <summary>读原盘标题并开播放窗（媒体库里的 ISO 条目也走这条）。</summary>
    private Task<PlayWindow?> OpenDiscAsync(string isoPath, int? titleNumber = null,
        double? startOverride = null, bool silent = false)
        => PlayWindow.OpenDiscAsync(this, isoPath, titleNumber, startOverride, null, silent);

    /// <summary>
    /// 自检：进盘内菜单（libbluray HDMV 导航 + mpv 的 IG overlay），
    /// 截菜单画面，再按方向键 / 回车看菜单是否响应。
    /// </summary>
    private async Task CaptureDiscMenuAsync(string isoPath, string dir)
    {
        Directory.CreateDirectory(dir);
        isoPath = BluRayDisc.DevicePath(isoPath);

        var (probe, error) = await BluRayDisc.ProbeAsync(isoPath);
        Trace.Write($"disc menu iso={Path.GetFileName(isoPath)} " +
                    $"titles={probe?.Titles.Count ?? 0} err={error ?? "-"}");

        PlayWindow player;
        if (probe is null)
        {
            // DVD 镜像：mpv 的 dvdnav 进盘自己的 DVD 菜单。
            if (!await DvdDisc.ProbeAsync(isoPath))
            {
                Application.Current.Shutdown();
                return;
            }

            Trace.Write($"disc menu dvd iso={Path.GetFileName(isoPath)}");
            player = PlayWindow.OpenDvd(this, isoPath);
        }
        else
        {
            player = PlayWindow.OpenDiscMenu(this, isoPath, probe);
        }

        // 自检窗口别落到屏幕外：计划任务起的窗口有时在任务栏下面，
        // 注入的鼠标（真实点击）就点不到。
        var work = SystemParameters.WorkArea;
        if (player.Left < work.Left || player.Top < work.Top ||
            player.Left + player.Width > work.Right ||
            player.Top + player.Height > work.Bottom)
        {
            player.Left = work.Left + 40;
            player.Top = work.Top + 40;
        }

        // 菜单要等 libbluray / libdvdnav 起菜单、overlay 出来。
        // DVD 的「使用须知」通常要先放几十秒，`--disc-menu-delay` 可以等更久。
        var menuDelay = 8.0;
        if (double.TryParse(ArgumentAfter("--disc-menu-delay"),
                System.Globalization.NumberStyles.Float,
                System.Globalization.CultureInfo.InvariantCulture, out var parsedDelay))
        {
            menuDelay = Math.Clamp(parsedDelay, 0, 300);
        }
        await Task.Delay(TimeSpan.FromSeconds(menuDelay));
        Trace.Write("disc menu " + player.DescribeDiscMenu());
        // 画面是 mpv 的子窗口，WPF 截不到，让 mpv 自己截。
        player.ScreenshotForShot(Path.Combine(dir, "disc-menu.png"));
        await Task.Delay(1500);

        // 晃一下鼠标：菜单期间控制条不能冒出来（菜单自己就是界面）。
        Trace.Write("disc menu after-mousemove " + player.MouseMoveForShot());
        player.ScreenshotForShot(Path.Combine(dir, "disc-menu-mousemove.png"));
        await Task.Delay(1200);

        // 自检：看菜单按钮那个点上是谁在接鼠标（壳的控件应该已经让开）。
        var hitArg = ArgumentAfter("--disc-menu-hittest");
        if (!string.IsNullOrEmpty(hitArg))
        {
            foreach (var point in hitArg.Split(';', StringSplitOptions.RemoveEmptyEntries))
            {
                var parts = point.Split(',');
                if (parts.Length == 2 &&
                    double.TryParse(parts[0], System.Globalization.NumberStyles.Float,
                        System.Globalization.CultureInfo.InvariantCulture, out var hx) &&
                    double.TryParse(parts[1], System.Globalization.NumberStyles.Float,
                        System.Globalization.CultureInfo.InvariantCulture, out var hy))
                {
                    Trace.Write($"disc hittest {hx:0.###},{hy:0.###} " +
                                player.HitTestForShot(hx, hy));
                }
            }
        }

        // `--disc-menu-realclick=0.49,0.88`：按视频画面归一化坐标注入真实左键，
        // 验证 DiscPos 的黑边换算 + 点击转发。点完看截图的菜单有没有变。
        // `--disc-menu-realclick2=...` 是第二次点击（二级菜单里的按钮）。
        var clickIndex = 0;
        foreach (var arg in new[] { "--disc-menu-realclick", "--disc-menu-realclick2" })
        {
            var realClick = ArgumentAfter(arg);
            if (string.IsNullOrEmpty(realClick))
            {
                continue;
            }

            clickIndex++;
            var parts = realClick.Split(',');
            if (parts.Length == 2 &&
                double.TryParse(parts[0], System.Globalization.NumberStyles.Float,
                    System.Globalization.CultureInfo.InvariantCulture, out var cx) &&
                double.TryParse(parts[1], System.Globalization.NumberStyles.Float,
                    System.Globalization.CultureInfo.InvariantCulture, out var cy))
            {
                player.RealClickForShot(cx, cy);
                await Task.Delay(2500);
                Trace.Write($"disc menu after-realclick{clickIndex} " +
                            player.DescribeDiscMenu());
                player.ScreenshotForShot(Path.Combine(dir, $"disc-menu-click{clickIndex}.png"));
                await Task.Delay(1200);
            }
        }

            // 自检：先喂 WPF 鼠标位置再抛真实按下 / 抬起，走完整的用户点击路径。
            var synthReal = ArgumentAfter("--disc-menu-synth-real");
            if (!string.IsNullOrEmpty(synthReal))
            {
                var parts = synthReal.Split(',');
                if (parts.Length == 2 &&
                    double.TryParse(parts[0], System.Globalization.NumberStyles.Float,
                        System.Globalization.CultureInfo.InvariantCulture, out var rx) &&
                    double.TryParse(parts[1], System.Globalization.NumberStyles.Float,
                        System.Globalization.CultureInfo.InvariantCulture, out var ry))
                {
                    await player.SynthRealClickForShot(rx, ry);
                    await Task.Delay(1800);
                    Trace.Write("disc menu synth-real-after " + player.DescribeDiscMenu());
                    player.ScreenshotForShot(Path.Combine(dir, "disc-menu-synth-real.png"));
                    await Task.Delay(1200);
                }
            }

        // 自检：按顺序走多次点击，把整条菜单路径一次走完。
        // `--disc-menu-click-mode=post` 改走真实窗口消息（命中测试 / 独立窗口
        // 抢鼠标都按 Windows 规则来），默认是把事件直接抛给 Root。
        var clickSeq = ArgumentAfter("--disc-menu-clicks");
        var clickMode = ArgumentAfter("--disc-menu-click-mode") ?? "";
        var postClicks = clickMode == "post";
        // discnav：跳过 WPF，直接按画面归一化坐标把 hover + click 交给盘。
        // 自检会话里鼠标位置受真实光标影响，只有这条路径坐标是确定的。
        var discClicks = clickMode == "discnav";
        if (!string.IsNullOrEmpty(clickSeq))
        {
            var index = 0;
            foreach (var item in clickSeq.Split(';', StringSplitOptions.RemoveEmptyEntries))
            {
                var parts = item.Split(',');
                if (parts.Length != 2 ||
                    !double.TryParse(parts[0], System.Globalization.NumberStyles.Float,
                        System.Globalization.CultureInfo.InvariantCulture, out var sx0) ||
                    !double.TryParse(parts[1], System.Globalization.NumberStyles.Float,
                        System.Globalization.CultureInfo.InvariantCulture, out var sy0))
                {
                    continue;
                }

                if (discClicks)
                {
                    player.DiscMouseForShot("mouse-move", sx0, sy0);
                    await Task.Delay(400);
                    player.DiscMouseForShot("mouse-click", sx0, sy0);
                }
                else if (postClicks)
                {
                    await player.PostClickForShot(sx0, sy0);
                }
                else
                {
                    await player.SynthRealClickForShot(sx0, sy0);
                }

                await Task.Delay(2000);
                Trace.Write($"disc menu seq{index} {sx0:0.###},{sy0:0.###} " +
                            player.DescribeDiscMenu());
                player.ScreenshotForShot(Path.Combine(dir, $"disc-menu-seq{index}.png"));
                await Task.Delay(900);
                index++;
            }
        }

        // 自检：依次悬停到几个位置，看按钮高亮跟着走到哪（确认 IG 按钮的实际位置）。
        var hoverSeq = ArgumentAfter("--disc-menu-hovers");
        if (!string.IsNullOrEmpty(hoverSeq))
        {
            var index = 0;
            foreach (var item in hoverSeq.Split(';', StringSplitOptions.RemoveEmptyEntries))
            {
                var parts = item.Split(',');
                if (parts.Length != 2 ||
                    !double.TryParse(parts[0], System.Globalization.NumberStyles.Float,
                        System.Globalization.CultureInfo.InvariantCulture, out var hx0) ||
                    !double.TryParse(parts[1], System.Globalization.NumberStyles.Float,
                        System.Globalization.CultureInfo.InvariantCulture, out var hy0))
                {
                    continue;
                }

                player.DiscMouseForShot("mouse-move", hx0, hy0);
                await Task.Delay(1500);
                Trace.Write($"disc menu hover{index} {hx0:0.###},{hy0:0.###}");
                player.ScreenshotForShot(Path.Combine(dir, $"disc-menu-hover{index}.png"));
                await Task.Delay(700);
                index++;
            }
        }

        // 按方向键下移，看按钮高亮是否跟着变；再回车看是否切到正片。
        player.DiscNavForShot("down");
        await Task.Delay(1500);
        Trace.Write("disc menu after-down " + player.DescribeDiscMenu());
        player.ScreenshotForShot(Path.Combine(dir, "disc-menu-down.png"));
        await Task.Delay(1500);

        // `--disc-menu-keys=select,right,right,select` 走完整菜单路径；
        // `--disc-menu-select` 是它的简写（只按一次回车）。
        var menuKeys = ArgumentAfter("--disc-menu-keys");
        if (string.IsNullOrEmpty(menuKeys) &&
            Environment.GetCommandLineArgs().Contains("--disc-menu-select"))
        {
            menuKeys = "select";
        }

        if (!string.IsNullOrEmpty(menuKeys))
        {
            var shot = 0;
            foreach (var key in menuKeys.Split(',', StringSplitOptions.RemoveEmptyEntries))
            {
                player.DiscNavForShot(key.Trim());
                await Task.Delay(1500);
                Trace.Write($"disc menu key={key} " + player.DescribeDiscMenu());
                if (++shot == menuKeys.Split(',').Length)
                {
                    player.ScreenshotForShot(Path.Combine(dir, "disc-menu-play.png"));
                    await Task.Delay(1500);
                }
            }

            // 自检：直接给 discnav 发视频画面归一化坐标的悬停 / 点击，
            // 绕开窗口堆叠和 WPF 事件，单独验证按钮命中区域。
            foreach (var (arg, kind, shotName) in new[]
                     {
                         ("--disc-menu-hover-after", "mouse-move", "disc-menu-after-hover.png"),
                         ("--disc-menu-click-after", "mouse-click", "disc-menu-after-click.png"),
                     })
            {
                var value = ArgumentAfter(arg);
                if (string.IsNullOrEmpty(value))
                {
                    continue;
                }

                var parts = value.Split(',');
                if (parts.Length == 2 &&
                    double.TryParse(parts[0], System.Globalization.NumberStyles.Float,
                        System.Globalization.CultureInfo.InvariantCulture, out var nx) &&
                    double.TryParse(parts[1], System.Globalization.NumberStyles.Float,
                        System.Globalization.CultureInfo.InvariantCulture, out var ny))
                {
                    player.DiscMouseForShot(kind, nx, ny);
                    await Task.Delay(1800);
                    Trace.Write($"disc menu {kind}-after {nx:0.###},{ny:0.###} " +
                                player.DescribeDiscMenu());
                    player.ScreenshotForShot(Path.Combine(dir, shotName));
                    await Task.Delay(1200);
                }
            }

            // 自检：改窗口尺寸，验证画面比例和窗口不一致（上下黑边）时的换算。
            var winSizeArg = ArgumentAfter("--disc-menu-winsize");
            if (!string.IsNullOrEmpty(winSizeArg))
            {
                var wh = winSizeArg.Split('x');
                if (wh.Length == 2 &&
                    double.TryParse(wh[0], System.Globalization.NumberStyles.Float,
                        System.Globalization.CultureInfo.InvariantCulture, out var ww) &&
                    double.TryParse(wh[1], System.Globalization.NumberStyles.Float,
                        System.Globalization.CultureInfo.InvariantCulture, out var whh))
                {
                    player.ResizeForShot(ww, whh);
                    await Task.Delay(800);
                }
            }

            // 自检：合成一次 WPF 左键按下 / 抬起，验证「窗口坐标 → DiscPos → discnav」。
            var synth = ArgumentAfter("--disc-menu-synth");
            if (!string.IsNullOrEmpty(synth))
            {
                var parts = synth.Split(',');
                if (parts.Length == 2 &&
                    double.TryParse(parts[0], System.Globalization.NumberStyles.Float,
                        System.Globalization.CultureInfo.InvariantCulture, out var sx) &&
                    double.TryParse(parts[1], System.Globalization.NumberStyles.Float,
                        System.Globalization.CultureInfo.InvariantCulture, out var sy))
                {
                    player.SynthClickWinForShot(sx, sy);
                    await Task.Delay(1800);
                    Trace.Write("disc menu synth-after " + player.DescribeDiscMenu());
                    player.ScreenshotForShot(Path.Combine(dir, "disc-menu-synth.png"));
                    await Task.Delay(1200);
                }
            }

            // 菜单收起后 mpv 已切到正片：等绑定把条目 id 换成正片标题。
            await Task.Delay(9000);

            // 自检：控制条显示时按钮要能接鼠标，自动隐藏后不能再接
            // （否则点画面底部会命中看不见的音轨 / 字幕按钮）。
            var hitAfter = ArgumentAfter("--disc-menu-hittest-after");
            if (!string.IsNullOrEmpty(hitAfter))
            {
                player.ShowChromeForShot();
                await Task.Delay(600);
                foreach (var point in hitAfter.Split(';', StringSplitOptions.RemoveEmptyEntries))
                {
                    var parts = point.Split(',');
                    if (parts.Length == 2 &&
                        double.TryParse(parts[0], System.Globalization.NumberStyles.Float,
                            System.Globalization.CultureInfo.InvariantCulture, out var sx2) &&
                        double.TryParse(parts[1], System.Globalization.NumberStyles.Float,
                            System.Globalization.CultureInfo.InvariantCulture, out var sy2))
                    {
                        Trace.Write($"disc hittest-shown {sx2:0.###},{sy2:0.###} " +
                                    player.HitTestForShot(sx2, sy2));
                    }
                }

                await Task.Delay(6000);
                foreach (var point in hitAfter.Split(';', StringSplitOptions.RemoveEmptyEntries))
                {
                    var parts = point.Split(',');
                    if (parts.Length == 2 &&
                        double.TryParse(parts[0], System.Globalization.NumberStyles.Float,
                            System.Globalization.CultureInfo.InvariantCulture, out var ax) &&
                        double.TryParse(parts[1], System.Globalization.NumberStyles.Float,
                            System.Globalization.CultureInfo.InvariantCulture, out var ay))
                    {
                        Trace.Write($"disc hittest-after {ax:0.###},{ay:0.###} " +
                                    player.HitTestForShot(ax, ay));
                    }
                }
            }
            Trace.Write("disc menu final " + player.DescribeDiscMenu());
            player.ScreenshotForShot(Path.Combine(dir, "disc-menu-final.png"));
            await Task.Delay(1500);
        }

        player.Close();
        Application.Current.Shutdown();
    }

    /// <summary>自检：读标题列表，打开播放器右侧的「标题」面板截一张。</summary>
    private async Task CaptureDiscListAsync(string isoPath, string dir)
    {
        Directory.CreateDirectory(dir);
        isoPath = BluRayDisc.DevicePath(isoPath);

        var (probe, error) = await BluRayDisc.ProbeAsync(isoPath);
        Trace.Write($"disc list iso={Path.GetFileName(isoPath)} " +
                    $"titles={probe?.Titles.Count ?? 0} err={error ?? "-"}");
        if (probe is null)
        {
            Application.Current.Shutdown();
            return;
        }

        Trace.Write("disc list titles " + string.Join("; ", probe.Titles.Select(title =>
            $"{(probe.IsFeature(title) ? "feature" : "extra")}:{title.TitleNumber}" +
            $"/{title.Mpls}/{title.DurationLabel}")));

        var player = await OpenDiscAsync(isoPath, null, null, silent: true);
        if (player is not null)
        {
            await Task.Delay(12000);
            player.ShowChromeForShot();
            player.ShowEpisodesForShot();
            await Task.Delay(900);
            Trace.Write("disc list panel " + player.DescribeEpisodesPanel());
            UiCapture.Save(player, Path.Combine(dir, "disc-titles.png"));
            player.Close();
        }

        Application.Current.Shutdown();
    }

    /// <summary>自检：直接播原盘某个标题，截视频 + 浮层。</summary>
    private async Task CaptureDiscAsync(string isoPath, int? titleNumber, double? startOverride,
        string dir)
    {
        Directory.CreateDirectory(dir);

        var player = await OpenDiscAsync(isoPath, titleNumber, startOverride, silent: true);
        if (player is null)
        {
            return;
        }

        // 原盘要先读盘头、找 title，起画面比网络流慢一点。
        await Task.Delay(14000);
        player.ShowChromeForShot();
        await Task.Delay(800);
        Trace.Write("disc state " + player.DescribeFeatureState());

        UiCapture.SaveDesktop(Path.Combine(dir, "disc-desktop.png"));
        UiCapture.SaveScreen(player, Path.Combine(dir, "disc-screen.png"));

        player.SetShotBackground(true);
        await Task.Delay(500);
        UiCapture.Save(player, Path.Combine(dir, "disc-overlay.png"));
        player.SetShotBackground(false);

        // 右侧「标题」面板：和选集是同一套面板，正片 / 花絮都在里面。
        player.ShowEpisodesForShot();
        await Task.Delay(800);
        Trace.Write($"disc panel {player.DescribeEpisodesPanel()} title={player.CurrentTitle}");
        UiCapture.Save(player, Path.Combine(dir, "disc-titles.png"));

        // 切到第二个标题，确认原盘内部换标题不查核心、直接换 bd:// 地址。
        if (player.EpisodeCount > 1)
        {
            player.PickEpisodeForShot(1);
            await Task.Delay(12000);
            Trace.Write($"disc switched {player.DescribeFeatureState()} " +
                        $"title={player.CurrentTitle}");
            UiCapture.SaveScreen(player, Path.Combine(dir, "disc-title-2.png"));
        }

        player.Close();
    }

    /// <summary>
    /// --play-file ... --chrome-shot <目录>：本地样片验控制条外观 / 自动隐藏。
    ///
    /// 1）胶囊闲置 / 悬停两色；2）矮窗口里右侧长面板不压控制条；3）鼠标停在面板 /
    /// 菜单上超过 5 秒也不收；4）鼠标挪开 5 秒后面板 + 菜单 + 控制条一起收；
    /// 5）重复 ShowChrome 不再反复起重淡入。结果都写 player.log。
    /// </summary>
    private async Task CaptureChromeShotAsync(PlayWindow player, string dir)
    {
        Directory.CreateDirectory(dir);

        for (var i = 0; i < 60 && !player.ReadyForShot; i++)
        {
            await Task.Delay(250);
        }

        player.BringToFrontForShot();
        player.ShowChromeForShot();
        await Task.Delay(500);

        if (ArgumentAfter("--play-bounds")?.Split('x') is { Length: 2 } bounds &&
            double.TryParse(bounds[0], out var boundsWidth) &&
            double.TryParse(bounds[1], out var boundsHeight))
        {
            player.SetBoundsForShot(boundsWidth, boundsHeight);
            await Task.Delay(800);
        }

        Trace.Write("chrome shot idle " + player.DescribeChromeForShot());

        // 闲置色：鼠标先挪开，别把悬停态拍进去。
        player.ParkCursorAwayForShot();
        await Task.Delay(600);
        UiCapture.SaveDesktop(Path.Combine(dir, "chrome-idle.png"));
        UiCapture.SaveScreen(player, Path.Combine(dir, "chrome-idle-screen.png"));

        // 悬停色。
        player.HoverChromeForShot();
        await Task.Delay(600);
        UiCapture.SaveDesktop(Path.Combine(dir, "chrome-hover.png"));

        // 长面板 + 矮窗口：底边必须在控制条上沿以上。
        player.ShowSubtitleStyleForShot();
        await Task.Delay(900);
        player.HoverSubtitleStylePanelForShot();
        await Task.Delay(500);
        Trace.Write("chrome shot panel " + player.DescribeChromeForShot());
        UiCapture.SaveDesktop(Path.Combine(dir, "chrome-panel.png"));

        // 鼠标停在面板上：过了 5 秒也不该收。
        await Task.Delay(6500);
        Trace.Write("chrome shot panel-hover " + player.DescribeChromeForShot());

        // 鼠标挪开：5 秒后面板和控制条一起收。
        player.ParkCursorAwayForShot();
        await Task.Delay(6500);
        Trace.Write("chrome shot idle-closed " + player.DescribeChromeForShot());
        UiCapture.SaveScreen(player, Path.Combine(dir, "chrome-closed.png"));

        // 菜单开着、鼠标停在菜单上：不收；挪开后菜单和控制条一起收。
        player.ShowChromeForShot();
        await Task.Delay(500);
        if (player.OpenMoreMenuForShot() is { } menu)
        {
            await Task.Delay(600);
            UiCapture.SaveDesktop(Path.Combine(dir, "chrome-menu.png"));
            player.HoverOpenMenuForShot();
            await Task.Delay(6500);
            Trace.Write("chrome shot menu-hover " + player.DescribeChromeForShot());

            player.ParkCursorAwayForShot();
            await Task.Delay(6500);
            Trace.Write("chrome shot menu-closed " + player.DescribeChromeForShot());
            menu.IsOpen = false;
        }

        // 二级菜单：画面比例 / 定时关闭这些现在挂在同一棵菜单树上，不再另开 ContextMenu。
        player.ShowChromeForShot();
        player.OpenMoreMenuForShot();
        await Task.Delay(600);
        Trace.Write("chrome shot submenu " + player.ExpandMoreSubmenuForShot("画面比例"));
        await Task.Delay(900);
        UiCapture.SaveDesktop(Path.Combine(dir, "chrome-submenu.png"));
        player.CloseMenusForShot();
        await Task.Delay(500);

        // 菜单和右侧面板同一时间只留一层：开菜单会把面板收掉。
        player.ShowChromeForShot();
        player.ShowSubtitleStyleForShot();
        await Task.Delay(400);
        Trace.Write("chrome shot overlay-panel " + player.DescribeChromeForShot());

        var clickMenu = player.OpenMoreMenuForShot();
        await Task.Delay(600);
        Trace.Write("chrome shot click-before paused=" + player.PausedForShot + " " +
                    player.DescribeChromeForShot());
        await player.ClickSurfaceBlankForShotAsync(1);
        await Task.Delay(500);
        Trace.Write("chrome shot click-single paused=" + player.PausedForShot + " " +
                    player.DescribeChromeForShot());
        await player.ClickSurfaceBlankForShotAsync(2);
        await Task.Delay(500);
        Trace.Write("chrome shot click-double paused=" + player.PausedForShot + " " +
                    player.DescribeChromeForShot());
        if (clickMenu is { IsOpen: true })
        {
            clickMenu.IsOpen = false;
        }

        // 打开面板后单击空白同样只收面板、不暂停（先等过 1 秒双击窗口）。
        player.ShowChromeForShot();
        player.ShowSubtitleStyleForShot();
        await Task.Delay(1400);
        await player.ClickSurfaceBlankForShotAsync(1);
        await Task.Delay(500);
        Trace.Write("chrome shot click-panel paused=" + player.PausedForShot + " " +
                    player.DescribeChromeForShot());

        // 淡入去重：控制条已经亮着时再叫 30 次，fadeStart 不该再涨。
        player.ShowChromeForShot();
        await Task.Delay(500);
        Trace.Write("chrome shot repeat-before " + player.DescribeChromeForShot());
        Trace.Write("chrome shot repeat-after " + player.RepeatShowChromeForShot(30));
    }

    /// <summary>
    /// --play-check <目录> --play-features a,b,c：五项功能的远程自检。
    ///
    /// 片头 / 片尾标记要在开窗前写好，起播跳过才走得到；其余项目在出画后逐个执行，
    /// 状态和结果都写进 player.log（远程只能看日志）。
    /// </summary>
    private async Task RunPlayCheckAsync(string? itemId, string dir, PlayWindow? opened = null)
    {
        Directory.CreateDirectory(dir);

        var shot = await BuildShotPlaylistAsync().ConfigureAwait(true);
        var playlist = shot?.Items;
        var seriesTitle = shot?.Title;
        var features = (ArgumentAfter("--play-features") ?? "")
            .Split(',', StringSplitOptions.RemoveEmptyEntries);

        // `--play first`：落在 --play-series 的第一集上。
        if (itemId is "first" or "-")
        {
            if (playlist is not { Count: > 0 })
            {
                Trace.Write("--play first 需要 --play-series");
                return;
            }

            itemId = playlist[0].Id;
        }

        var markerKey = opened?.ItemId ??
                        (string.IsNullOrWhiteSpace(seriesTitle) ? itemId ?? "" : seriesTitle!);
        var preset = new SkipMarker();
        foreach (var feature in features)
        {
            // 只切前两个冒号：aspect:16:9 的值本身带冒号。
            var parts = feature.Split(':', 3);
            if (parts.Length == 3 && parts[0] == "mark" && double.TryParse(parts[2], out var at))
            {
                if (parts[1] == "intro")
                {
                    preset.IntroEnd = at;
                }
                else if (parts[1] == "outro")
                {
                    preset.OutroStart = at;
                }
            }
        }

        if (!preset.IsEmpty)
        {
            SkipMarkers.Save(markerKey, preset);
            Trace.Write($"features preset key={markerKey} intro={preset.IntroEnd} outro={preset.OutroStart}");
        }

        // --play-start 0：自检时强制从头上放，别接上次看过的位置。
        double? startOverride = null;
        if (double.TryParse(ArgumentAfter("--play-start"), out var startAt))
        {
            startOverride = Math.Max(0, startAt);
        }

        var player = opened ?? await PlayWindow.OpenAsync(this, itemId ?? "", startOverride,
            playlist, seriesTitle, silentFailure: true);
        if (player is null)
        {
            Trace.Write("features: 播放窗没打开，跳过自检");
            return;
        }

        await Task.Delay(7000);
        Trace.Write("features state " + player.DescribeFeatureState());

        foreach (var feature in features)
        {
            var parts = feature.Split(':', 2);
            switch (parts[0])
            {
                case "aspect" when parts.Length > 1:
                    player.SetAspectForShot(parts[1]);
                    break;

                case "sleep" when parts.Length > 1 && double.TryParse(parts[1], out var seconds):
                    player.SetSleepSecondsForShot(seconds);
                    break;

                case "danmaku":
                    player.TestDanmakuForShot();
                    break;

                case "subsearch":
                    player.SearchSubtitlesForShot();
                    break;

                case "audiotoggle":
                    Trace.Write("audio toggle " + player.ToggleAudioOutputForShot());
                    await Task.Delay(800);
                    break;

                case "volume" when parts.Length > 1 &&
                                   double.TryParse(parts[1], out var volumePercent):
                    player.SetVolumeForShot(volumePercent);
                    await Task.Delay(800);
                    Trace.Write("volume -> " + player.DescribeFeatureState());
                    break;

                case "frame":
                    // 原盘 / 网络片都能用：mpv 自己解码出的一帧，锁屏也能验。
                    Trace.Write("frame requested " +
                                (player.SaveVideoFrameForShot(
                                    Path.Combine(dir, "video-frame.png")) ? "ok" : "no ipc"));
                    await Task.Delay(1500);
                    break;

                case "audioout":
                    player.ShowChromeForShot();
                    await Task.Delay(1200);
                    if (player.OpenAudioOutputForShot() is { } audioOutMenu)
                    {
                        await Task.Delay(700);
                        UiCapture.Save(audioOutMenu, Path.Combine(dir, "play-audioout.png"));
                        audioOutMenu.IsOpen = false;
                    }
                    break;

                case "submenu":
                    player.ShowChromeForShot();
                    await Task.Delay(600);
                    if (player.OpenSubtitleMenuForShot() is { } subtitleMenu)
                    {
                        await Task.Delay(700);
                        UiCapture.Save(subtitleMenu, Path.Combine(dir, "play-submenu.png"));
                        subtitleMenu.IsOpen = false;
                        await Task.Delay(300);
                    }
                    break;

                case "secondarymenu":
                    player.ShowChromeForShot();
                    await Task.Delay(600);
                    if (player.OpenSecondarySubtitleMenuForShot() is { } secondaryMenu)
                    {
                        await Task.Delay(900);
                        Trace.Write("secondarymenu " +
                                    player.CaptureSecondarySubmenuForShot(dir));
                        secondaryMenu.IsOpen = false;
                        await Task.Delay(300);
                    }
                    break;

                case "overlay":
                    player.ShowChromeForShot();
                    player.SetShotBackground(true);
                    await Task.Delay(600);
                    UiCapture.Save(player, Path.Combine(dir, "play-overlay.png"));
                    player.SetShotBackground(false);
                    break;

                case "subtitle":
                    await player.SubtitleRoundTripForShot();
                    break;

                case "bilingual":
                    // 双字幕：主字幕 + 辅字幕同时显示，用 mpv 自己截一张（带字幕渲染）。
                    if (player.SelectSecondarySubtitleForShot() is { } bilingual)
                    {
                        Trace.Write(bilingual);
                        player.ShowChromeForShot();
                        await Task.Delay(2500);
                        player.SaveVideoFrameWithSubsForShot(
                            Path.Combine(dir, "play-bilingual.png"));
                        await Task.Delay(1200);
                        UiCapture.SaveDesktop(Path.Combine(dir, "play-bilingual-desktop.png"));
                    }
                    break;

                case "substyle" when parts.Length > 1:
                    // substyle:scale:position:ratio:secondaryPosition
                    var styleNums = parts[1].Split(':');
                    if (styleNums.Length >= 4 &&
                        double.TryParse(styleNums[0], out var subScale) &&
                        double.TryParse(styleNums[1], out var subPos) &&
                        double.TryParse(styleNums[2], out var subRatio) &&
                        double.TryParse(styleNums[3], out var secondaryPos))
                    {
                        player.SetSubtitleStyleForShot(subScale, subPos, subRatio, secondaryPos);
                    }
                    break;

                case "substylepanel":
                    player.ShowChromeForShot();
                    player.ShowSubtitleStyleForShot();
                    await Task.Delay(900);
                    UiCapture.Save(player, Path.Combine(dir, "play-substyle.png"));
                    Trace.Write("substyle panel " + player.DescribeFeatureState());
                    break;

                case "danmakupanel":
                    // danmakupanel:<区域>[,<字号>,<速度>]：区域与字号/速度一起设定，便于回归截图。
                    if (parts.Length > 1)
                    {
                        var danmakuValues = parts[1].Split(',');
                        if (danmakuValues.Length > 0 &&
                            int.TryParse(danmakuValues[0], out var danmakuArea))
                        {
                            player.SetDanmakuAreaForShot(danmakuArea);
                        }

                        if (danmakuValues.Length > 1 &&
                            int.TryParse(danmakuValues[1], out var danmakuFont))
                        {
                            player.SetDanmakuFontForShot(danmakuFont);
                        }

                        if (danmakuValues.Length > 2 &&
                            int.TryParse(danmakuValues[2], out var danmakuSpeed))
                        {
                            player.SetDanmakuSpeedForShot(danmakuSpeed);
                        }
                    }
                    player.ShowChromeForShot();
                    player.OpenDanmakuPanelForShot();
                    await Task.Delay(900);
                    UiCapture.Save(player, Path.Combine(dir, "play-danmaku-panel.png"));
                    Trace.Write("danmaku panel " + player.DescribeFeatureState());
                    break;

                case "narrowdanmaku":
                    // 窄窗口：弹幕面板要和字幕样式面板一样按窗口夹宽。
                    player.ResizeForShot(430, 760);
                    await Task.Delay(700);
                    player.ShowChromeForShot();
                    player.OpenDanmakuPanelForShot();
                    await Task.Delay(900);
                    UiCapture.Save(player, Path.Combine(dir, "play-danmaku-narrow.png"));
                    Trace.Write("narrow danmaku " + player.DescribeFeatureState());
                    break;

                case "framesubs":
                    // 样式改完再截一帧（带字幕渲染），验证字号 / 位置真的跟着变。
                    player.SaveVideoFrameWithSubsForShot(
                        Path.Combine(dir, "play-framesubs.png"));
                    await Task.Delay(1500);
                    break;

                case "narrowstyle":
                    // 竖屏 / 窄窗口：字幕样式面板要按窗口夹宽，矮窗口里自己滚动。
                    player.ResizeForShot(430, 760);
                    await Task.Delay(700);
                    player.ShowChromeForShot();
                    player.ShowSubtitleStyleForShot();
                    await Task.Delay(900);
                    UiCapture.Save(player, Path.Combine(dir, "play-substyle-narrow.png"));
                    Trace.Write("narrow style " + player.DescribeFeatureState());
                    break;

                case "bilingual-off":
                    Trace.Write(player.ClearSecondarySubtitleForShot());
                    await Task.Delay(800);
                    break;

                case "bilingual-promote":
                    // 把辅字幕切成主字幕：mpv 不允许同一轨同时占 sid / secondary-sid，
                    // 让位必须先发。用截帧判断，别只信壳自己的状态。
                    Trace.Write(player.PromoteSecondaryForShot());
                    await Task.Delay(2500);
                    player.SaveVideoFrameWithSubsForShot(
                        Path.Combine(dir, "play-promote.png"));
                    await Task.Delay(1200);
                    break;

                case "danmaku-takes-slot":
                    // 后开的赢：辅字幕占着 secondary-sid 时开弹幕，辅字幕要让位。
                    Trace.Write(player.DanmakuTakesSlotForShot());
                    await Task.Delay(1200);
                    break;

                case "skipoutro":
                    player.SkipOutroForShot();
                    break;

                case "fullscreen":
                    // 全屏后从桌面抓一张：核对任务栏是否被盖住、窗口按钮是否收掉。
                    player.ToggleFullscreenForShot();
                    await Task.Delay(1200);
                    UiCapture.SaveDesktop(Path.Combine(dir, "play-fullscreen-screen.png"));
                    Trace.Write("fullscreen shot " + player.DescribeFeatureState());
                    break;

                case "menu":
                    if (player.OpenMoreMenuForShot() is { } menu)
                    {
                        await Task.Delay(500);
                        UiCapture.Save(menu, Path.Combine(dir, "play-more.png"));
                        menu.IsOpen = false;
                        await Task.Delay(300);
                    }

                    break;

                case "aspectmenu":
                    if (player.OpenAspectMenuForShot() is { } aspectMenu)
                    {
                        await Task.Delay(500);
                        UiCapture.Save(aspectMenu, Path.Combine(dir, "play-aspect.png"));
                        aspectMenu.IsOpen = false;
                        await Task.Delay(300);
                    }

                    break;

                case "sleepmenu":
                    if (player.OpenSleepMenuForShot() is { } sleepMenu)
                    {
                        await Task.Delay(500);
                        UiCapture.Save(sleepMenu, Path.Combine(dir, "play-sleep.png"));
                        sleepMenu.IsOpen = false;
                        await Task.Delay(300);
                    }

                    break;
            }

            await Task.Delay(500);
        }

        await Task.Delay(2000);
        Trace.Write("features state " + player.DescribeFeatureState());

        // 定时关闭会把窗口自己关掉：等它，别提前收摊。
        var until = DateTime.UtcNow.AddSeconds(12);
        while (player.IsAlive && DateTime.UtcNow < until)
        {
            await Task.Delay(500);
        }

        Trace.Write($"features closed={!player.IsAlive} state={player.DescribeFeatureState()}");
        player.Close();
    }

    /// <summary>--play-series <剧 id>：拼一份选集列表 + 剧名，给播放页截图用。</summary>
    /// <summary>
    /// 续播巡检：拿观看记录里的第 N 条（默认第一条），走和「继续观看」一样的
    /// <see cref="Playlists.PlayRecordAsync"/>，再截整屏。
    /// <paramref name="fromStart"/> 为真时改走「重头看」路径（显式 0 起播）：
    /// 播几秒关窗后重读记录，核对旧位置没被本次小位置覆盖（上报地板巡检）。
    /// </summary>
    private async Task CaptureRecordAsync(string arg, string dir, bool fromStart = false)
    {
        Directory.CreateDirectory(dir);

        if (AppServices.Instance.Core is not { } core)
        {
            Trace.Write("--play-record 没有可用的源");
            return;
        }

        var result = await Task.Run(() => core.Records()).ConfigureAwait(true);
        var records = result.Data ?? new List<PlayRecordDto>();
        var index = int.TryParse(arg, out var picked) && picked > 0 ? picked - 1 : 0;
        if (index >= records.Count)
        {
            Trace.Write($"--play-record 记录不足 index={index} count={records.Count}");
            return;
        }

        var record = records[index];
        Trace.Write($"--play-record item={record.ItemId} parent={record.ParentId} " +
                    $"series={record.SeriesTitle} s={record.SeasonNumber} e={record.EpisodeNumber} " +
                    $"pos={record.PositionSeconds} fromStart={fromStart}");

        if (fromStart)
        {
            await CaptureRecordFromStartAsync(core, record);
            return;
        }

        PlayWindow? player;

        if (Environment.GetCommandLineArgs().Contains("--play-spam"))
        {
            // 连点自检：同时点两次，第二次应该被闸门挡掉，只留一个窗口。
            var first = Playlists.PlayRecordAsync(this, record);
            var second = Playlists.PlayRecordAsync(this, record);
            var opened = await Task.WhenAll(first, second);
            Trace.Write("play spam opened=" +
                        $"{(opened[0] is not null ? 1 : 0) + (opened[1] is not null ? 1 : 0)}");
            player = opened[0] ?? opened[1];
        }
        else
        {
            player = await Playlists.PlayRecordAsync(this, record);
        }

        if (player is null)
        {
            return;
        }

        // 选集是后台补的：--play-wait 秒之后才截，等它到货再验侧栏。
        var waitMs = int.TryParse(ArgumentAfter("--play-wait"), out var waitSeconds) && waitSeconds > 0
            ? waitSeconds * 1000
            : 9000;
        await Task.Delay(waitMs);

        // --play-end：从续播放到片尾，验证真的接上了下一集。
        if (ArgumentAfter("--play-end") is not null)
        {
            player.SkipToEndForShot();
            await Task.Delay(22000);
            Trace.Write("eof state " + player.DescribePlaybackState());
            player.Close();
            return;
        }

        player.ShowChromeForShot();
        await Task.Delay(600);
        Trace.Write($"record player bounds {player.DescribeBounds()}");
        UiCapture.SaveDesktop(Path.Combine(dir, "desktop-record.png"));
        UiCapture.SaveScreen(player, Path.Combine(dir, "play-record.png"));

        // 选集是后台补的，这里渲染一张浮层截图验证侧栏真的补进来了。
        player.ShowEpisodesForShot();
        await Task.Delay(800);
        Trace.Write($"record episodes panel {player.DescribeEpisodesPanel()}");
        player.SetShotBackground(true);
        await Task.Delay(300);
        UiCapture.Save(player, Path.Combine(dir, "play-record-episodes.png"));

        // --play-episode N：换集自检——等价于点选集面板第 N 行，再截一张，
        // 验证「继续观看」带进来的选集真的能换集起播。
        if (ArgumentAfter("--play-episode") is { Length: > 0 } episodeArg &&
            int.TryParse(episodeArg, out var episodeIndex))
        {
            // 不叫 picked：外层 :1875 的 TryParse 已经占了这个名（CS0136）。
            var pickedEpisode = await player.PickEpisodeForSelfTest(episodeIndex);
            Trace.Write($"--play-episode index={episodeIndex} picked={pickedEpisode}");
            await Task.Delay(9000);
            Trace.Write("episode switch state " + player.DescribePlaybackState());
            player.ShowEpisodesForShot();
            await Task.Delay(800);
            Trace.Write($"record episodes panel after switch " +
                        $"{player.DescribeEpisodesPanel()}");
            player.SetShotBackground(true);
            await Task.Delay(300);
            UiCapture.Save(player, Path.Combine(dir, "play-record-episode-switch.png"));
        }

        player.Close();
    }

    /// <summary>
    /// 「重头看」巡检：同一条记录显式 0 起播（和详情页「重头看」同一条路），
    /// 播一小段后关窗——关窗上报会把本次的小位置写回去，上报地板应把它夹在
    /// 起播那一刻的服务端位置上。关窗后重读记录核对：旧位置不倒退。
    /// </summary>
    private async Task CaptureRecordFromStartAsync(MediaCore core, PlayRecordDto record)
    {
        var before = record.PositionSeconds;

        // 显式 0 = 重头看；解析失败时 silentFailure 直接返回 null，不弹框。
        var player = await PlayWindow.OpenAsync(
            this, record.ItemId, 0, silentFailure: true).ConfigureAwait(true);
        if (player is null)
        {
            Trace.Write("--play-from-start 开窗失败");
            return;
        }

        // 播一小段就够：位置要明显小于旧位置，才能看出地板有没有接住。
        var waitMs = int.TryParse(ArgumentAfter("--play-wait"), out var waitSeconds) && waitSeconds > 0
            ? waitSeconds * 1000
            : 8000;
        await Task.Delay(waitMs);
        Trace.Write("--play-from-start state " + player.DescribePlaybackState());

        // 关窗：stopped 上报在这里同步发出（最多等 0.8 秒）。
        player.Close();
        await Task.Delay(1500);

        // 重读记录：位置应仍不低于关窗前（被小位置覆盖即巡检失败）。
        var reread = await Task.Run(() => core.Records()).ConfigureAwait(true);
        var now = (reread.Data ?? new List<PlayRecordDto>())
            .FirstOrDefault(item => item.ItemId == record.ItemId);
        Trace.Write($"--play-from-start check item={record.ItemId} before={before} " +
                    $"after={now?.PositionSeconds ?? -1} " +
                    $"kept={(now is null || now.PositionSeconds >= before)}");
    }

    private static async Task<(List<PlayEpisode> Items, string? Title, bool Complete)?> BuildShotPlaylistAsync()
    {
        var seriesId = ArgumentAfter("--play-series");
        if (seriesId is null || AppServices.Instance.Core is not { } core)
        {
            return null;
        }

        var loaded = await Playlists.LoadAsync(core, seriesId).ConfigureAwait(true);
        return loaded.Items.Count == 0 ? null : loaded;
    }

    /// <summary>启动页来自设置；只接受导航里真实存在的项。</summary>
    private static string StartTag()
    {
        var page = AppServices.Instance.Settings.StartPage;
        // 「上次打开的媒体库」= 上次的源范围首页，落到「首页」项。
        if (page == "lastLibrary")
        {
            return "last";
        }

        // 老配置里的 "libraries"（服务器首页）现在就是「首页」项。
        if (page == "libraries")
        {
            return "libraries";
        }

        return page is "daily" or "records" or "search" or "settings" ? page : "sources";
    }

    private bool _syncingSources;
    private bool _loadingSourceNavIcons;
    private readonly Dictionary<string, ImageSource> _sourceNavIcons = new(StringComparer.Ordinal);

    private static string? ScreenshotDir() => ArgumentAfter("--screenshot");

    private static string? ArgumentAfter(string flag)
    {
        var args = Environment.GetCommandLineArgs();

        // `--flag=value` 这种写法（自检脚本里传逗号列表时更顺手）。
        var inline = args.FirstOrDefault(
            item => item.StartsWith(flag + "=", StringComparison.Ordinal));
        if (inline is not null)
        {
            return inline[(flag.Length + 1)..];
        }

        var index = Array.IndexOf(args, flag);
        if (index < 0 || index + 1 >= args.Length)
        {
            return null;
        }

        // 下一个参数是另一个开关（如 `--screenshot --window 1600x900`）时，
        // 不能把它当成取值，否则截图会写到名字叫 `--window` 的目录里。
        var value = args[index + 1];
        return value.StartsWith("--", StringComparison.Ordinal) ? null : value;
    }

    /// <summary>--screenshot 之后可再跟页面名，只巡检指定的页。</summary>
    private static string[] ScreenshotPages()
    {
        var args = Environment.GetCommandLineArgs();
        var index = Array.IndexOf(args, "--screenshot");
        var known = new[] { "libraries", "sources", "daily", "records", "search", "iptv", "settings" };
        if (index < 0 || index + 2 >= args.Length)
        {
            return known;
        }

        var pages = args.Skip(index + 2).Where(known.Contains).ToArray();
        return pages.Length == 0 ? new[] { "libraries" } : pages;
    }

    /// <summary>
    /// --focus 自检（焦点视觉回归）：给指定顶栏控件上键盘焦点，
    /// 多截一张 focus-&lt;target&gt;.png。target：navpill / rail / pill / search /
    /// min / max / close / refresh。min / max / close 原本 Focusable=False，
    /// 焦点根本落不上来；rail 要先展开导航面板才有这颗钮。
    /// 截图后焦点留在控件上（Session 0 里清不掉），本次运行的常规页面截图
    /// 也会带焦点态；要干净常规态单跑一次不带 --focus 的截图。
    /// </summary>
    private async Task FocusTopBarForShotAsync(string target, string dir)
    {
        var control = await ResolveTopBarForShotAsync(target);
        if (control is null)
        {
            return;
        }

        Activate();
        var requested = control.Focus();
        Trace.Write($"focus {target} requested={requested} " +
                    $"actual={(Keyboard.FocusedElement as FrameworkElement)?.Name ?? "null"}");
        await Task.Delay(600); // 等焦点环与 IsFocused 触发器画稳
        Trace.Write($"focus {target} at-shot isFocused={control.IsFocused} " +
                    $"kbd={(Keyboard.FocusedElement as FrameworkElement)?.Name ?? "null"}");
        UiCapture.Save(this, Path.Combine(dir, $"focus-{target}.png"));

        // 不清焦点：Session 0 自检里 Keyboard.ClearFocus 不生效（焦点拿不走），
        // 清了也白清；本次运行后面的常规页面截图因此也带焦点态，属预期——
        // 要干净常规态就单跑一次不带 --focus 的截图。
    }

    /// <summary>
    /// 按 target 名取顶栏控件，并做截图前置：rail 要先展开导航面板才有这颗钮；
    /// navpill 反过来——面板展开态会把 NavPillHost 整块 opacity=0 藏起来
    /// （面板头部自带品牌区），展开态是跨进程持久化的，先收起再拍，
    /// 保证 navpill 截图永远是收起态的顶栏。取不到 / 名字不认识返回 null。
    /// </summary>
    private async Task<UIElement?> ResolveTopBarForShotAsync(string target)
    {
        UIElement? control = target switch
        {
            "navpill" => NavPillButton,
            "rail" => RailCollapseButton,
            "pill" => SourcePillButton,
            "search" => GlobalSearchBox,
            "min" => MinimizeButton,
            "max" => MaximizeButton,
            "close" => CloseButton,
            "refresh" => RefreshTopButton,
            _ => null,
        };

        if (control is null)
        {
            Trace.Write($"focus target unknown: {target}");
            return null;
        }

        if (target == "rail" && !_railExpanded)
        {
            SetRailExpanded(true);
            await Task.Delay(1200); // 等面板滑入动画停稳
        }

        if (target == "navpill" && _railExpanded)
        {
            SetRailExpanded(false);
            await Task.Delay(1200); // 等面板滑出动画停稳
        }

        return control;
    }

    /// <summary>
    /// --focus-hover &lt;focusTarget&gt;:&lt;hoverTarget&gt; 自检：
    /// 复验反馈「鼠标在按钮上时焦点视觉看不清」，而 --focus 钩子只上键盘
    /// 焦点、没有鼠标悬停，恰好避开真实操作的叠加态。这个钩子给键盘焦点和/或
    /// 真实鼠标悬停（SetCursorPos 到控件中心，WPF 的 IsMouseOver 自己跟上），
    /// 然后 SaveScreen 抓真实桌面整窗（含 FocusRing 那层 adorner——RenderTargetBitmap
    /// 拍不到），落 fh-&lt;focus&gt;-&lt;hover&gt;.png 后退出。target 同 --focus，
    /// 另认 none（不上焦点 / 不悬停；hover 为 none 时鼠标挪到屏幕右下角，
    /// 避免残留悬停污染常规态对照）。仅测试路径。
    /// </summary>
    private async Task FocusHoverForShotAsync(string spec, string dir)
    {
        var parts = spec.Split(':', 2);
        var focusTarget = parts[0];
        var hoverTarget = parts.Length > 1 ? parts[1] : "none";
        static bool Known(string t) =>
            t is "none" or "navpill" or "rail" or "pill" or "search" or
                "min" or "max" or "close" or "refresh";

        if (!Known(focusTarget) || !Known(hoverTarget))
        {
            Trace.Write($"focus-hover bad spec: {spec}");
            return;
        }

        Directory.CreateDirectory(dir);
        var focusCtrl = focusTarget == "none" ? null : await ResolveTopBarForShotAsync(focusTarget);
        var hoverCtrl = hoverTarget == "none" ? null : await ResolveTopBarForShotAsync(hoverTarget);
        if ((focusTarget != "none" && focusCtrl is null) ||
            (hoverTarget != "none" && hoverCtrl is null))
        {
            return;
        }

        Activate();
        if (focusCtrl is not null)
        {
            focusCtrl.Focus();
        }

        await Task.Delay(600); // 等焦点触发器画稳

        if (hoverCtrl is FrameworkElement hoverFe)
        {
            var center = hoverFe.PointToScreen(
                new Point(hoverFe.ActualWidth / 2, hoverFe.ActualHeight / 2));
            SetCursorPos((int)center.X, (int)center.Y);
        }
        else
        {
            SetCursorPos(GetSystemMetrics(0) - 10, GetSystemMetrics(1) - 10);
        }

        await Task.Delay(900); // 等 IsMouseOver 触发器画稳
        Trace.Write($"focus-hover {spec} isFocused={focusCtrl?.IsFocused} " +
                    $"isMouseOver={hoverCtrl?.IsMouseOver} " +
                    $"kbd={(Keyboard.FocusedElement as FrameworkElement)?.Name ?? "null"}");
        UiCapture.SaveScreen(this, Path.Combine(dir, $"fh-{focusTarget}-{hoverTarget}.png"));
    }

    /// <summary>
    /// --focus-path &lt;path&gt; 自检（☰ 焦点路径穷举）：
    /// 反馈「☰ 焦点看不清」，截图里 ☰ 没有琥珀描边；隐藏焦点假设
    /// （点 ☰ 展开后焦点留在 opacity=0 胶囊上）已被证伪（没点过展开）。
    /// 这个钩子用真实输入穷举 ☰（NavPillButton）的焦点获取路径，各路径抓一张
    /// 真实桌面（SaveScreen，含 adorner 层）：
    ///   a-click  真实鼠标点击 ☰。副作用：导航展开、胶囊淡出到 opacity=0，
    ///            焦点留在被隐藏的胶囊上（隐藏焦点态本身也留档取证）；
    ///   b-tab    真实 Tab 键直到焦点落到 ☰，记录完整 Tab 序列（核键盘可达性
    ///            与到达成本）；
    ///   c-hover  仅鼠标悬停 ☰、不点击也不上键盘焦点（核是否把悬停
    ///            当焦点——悬停只换 NavHoverBrush 底色，本来就没有描边）；
    ///   d-return 先真实点击搜索框把焦点挪走，再 Tab 回 ☰（焦点返回路径）；
    ///   e-click-max：真实鼠标点击最大化按钮。修复前点击后按钮
    ///            持有键盘焦点，FocusFillBrush 一直盖着 hover（颜色不还原、
    ///            悬停无反馈）；修复后 post 的 isFocused 应为 false。抓三张
    ///            真实桌面：pre 点击前悬停对照、post 点击后（底色应还原）、
    ///            hover 点击后再悬停（反馈应恢复）。
    /// 输入走系统输入队列（mouse_event / keybd_event），应用进程 DPI-aware，
    /// PointToScreen 与 SaveScreen 同物理像素。仅测试路径。
    /// </summary>
    private async Task FocusPathForShotAsync(string spec, string dir)
    {
        if (spec is not ("a-click" or "b-tab" or "c-hover" or "d-return" or "e-click-max"))
        {
            Trace.Write($"focus-path bad spec: {spec}");
            return;
        }

        Directory.CreateDirectory(dir);
        // navpill 前置：导航面板展开态会把 NavPillHost 整块淡成 opacity=0
        // （跨进程持久化），先收起，保证每次跑的都是收起态顶栏。
        var pill = await ResolveTopBarForShotAsync("navpill") as FrameworkElement;
        if (pill is null)
        {
            return;
        }

        Activate();
        var hwnd = new WindowInteropHelper(this).Handle;
        var foreground = SetForegroundWindow(hwnd);
        // 刚启动的进程可能被前台锁挡住（首轮实测 SetForegroundWindow 返回
        // False，鼠标点不到自己），重试几次拿到前台再继续。
        for (var retry = 0; !foreground && retry < 5; retry++)
        {
            await Task.Delay(200);
            foreground = SetForegroundWindow(hwnd);
        }
        Trace.Write($"focus-path {spec} start foreground={foreground} " +
                    $"kbd0={(Keyboard.FocusedElement as FrameworkElement)?.Name ?? "null"}");
        await Task.Delay(400);

        var center = pill.PointToScreen(
            new Point(pill.ActualWidth / 2, pill.ActualHeight / 2));

        switch (spec)
        {
            case "a-click":
                SetCursorPos((int)center.X, (int)center.Y);
                await Task.Delay(500); // 等 IsMouseOver 画稳再点
                mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, UIntPtr.Zero);
                await Task.Delay(60);
                mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, UIntPtr.Zero);
                await Task.Delay(80); // 胶囊淡出 180ms，抓还看得见的一瞬
                Trace.Write($"focus-path a-click mid isFocused={pill.IsFocused} " +
                            $"isMouseOver={pill.IsMouseOver} " +
                            $"kbd={(Keyboard.FocusedElement as FrameworkElement)?.Name ?? "null"} " +
                            $"expanded={_railExpanded} hostOpacity={NavPillHost.Opacity:0.00}");
                UiCapture.SaveScreen(this, Path.Combine(dir, "fp-a-click-mid.png"));
                await Task.Delay(1800); // 等展开动画与淡出完全停稳
                Trace.Write($"focus-path a-click after isFocused={pill.IsFocused} " +
                            $"isMouseOver={pill.IsMouseOver} " +
                            $"kbd={(Keyboard.FocusedElement as FrameworkElement)?.Name ?? "null"} " +
                            $"expanded={_railExpanded} hostOpacity={NavPillHost.Opacity:0.00}");
                UiCapture.SaveScreen(this, Path.Combine(dir, "fp-a-click-after.png"));
                break;

            case "b-tab":
                // 鼠标挪到屏幕右下角，避免残留悬停污染纯键盘焦点对照。
                SetCursorPos(GetSystemMetrics(0) - 10, GetSystemMetrics(1) - 10);
                await Task.Delay(300);
                var tabbed = await TabUntilAsync("NavPillButton", maxSteps: 80);
                await Task.Delay(600); // 等焦点触发器画稳
                Trace.Write($"focus-path b-tab reached={tabbed} isFocused={pill.IsFocused} " +
                            $"isMouseOver={pill.IsMouseOver} " +
                            $"kbd={(Keyboard.FocusedElement as FrameworkElement)?.Name ?? "null"}");
                UiCapture.SaveScreen(this, Path.Combine(dir, "fp-b-tab.png"));
                break;

            case "c-hover":
                SetCursorPos((int)center.X, (int)center.Y);
                await Task.Delay(900);
                Trace.Write($"focus-path c-hover isFocused={pill.IsFocused} " +
                            $"isMouseOver={pill.IsMouseOver} " +
                            $"kbd={(Keyboard.FocusedElement as FrameworkElement)?.Name ?? "null"}");
                UiCapture.SaveScreen(this, Path.Combine(dir, "fp-c-hover.png"));
                break;

            case "d-return":
                // 先真实点击搜索框把焦点挪走（TextBox，点击不触发任何开合行为）。
                var searchCenter = GlobalSearchBox.PointToScreen(
                    new Point(GlobalSearchBox.ActualWidth / 2, GlobalSearchBox.ActualHeight / 2));
                SetCursorPos((int)searchCenter.X, (int)searchCenter.Y);
                await Task.Delay(400);
                mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, UIntPtr.Zero);
                await Task.Delay(60);
                mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, UIntPtr.Zero);
                await Task.Delay(500);
                Trace.Write($"focus-path d-return after-search kbd={(Keyboard.FocusedElement as FrameworkElement)?.Name ?? "null"} " +
                            $"pillIsFocused={pill.IsFocused}");
                var returned = await TabUntilAsync("NavPillButton", maxSteps: 40);
                await Task.Delay(600);
                Trace.Write($"focus-path d-return returned={returned} isFocused={pill.IsFocused} " +
                            $"isMouseOver={pill.IsMouseOver} " +
                            $"kbd={(Keyboard.FocusedElement as FrameworkElement)?.Name ?? "null"}");
                UiCapture.SaveScreen(this, Path.Combine(dir, "fp-d-return.png"));
                break;

            case "e-click-max":
                // 真实鼠标点击最大化按钮，核「点击后颜色还原、
                // 悬停反馈恢复」。修复前 post 的 isFocused=True（按钮持有
                // 键盘焦点，FocusFillBrush 常驻）；修复后应为 False。
                // 先真实点一下搜索框把窗口激活：SetForegroundWindow 常被
                // 前台锁拒掉，不激活窗口直接点 max，点击引发的激活流程会
                // 插进来搅焦点，测不到「活跃窗口上点按钮」场景。
                var activateCenter = GlobalSearchBox.PointToScreen(
                    new Point(GlobalSearchBox.ActualWidth / 2, GlobalSearchBox.ActualHeight / 2));
                SetCursorPos((int)activateCenter.X, (int)activateCenter.Y);
                await Task.Delay(400);
                mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, UIntPtr.Zero);
                await Task.Delay(60);
                mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, UIntPtr.Zero);
                await Task.Delay(600);
                Trace.Write($"focus-path e-click-max activated={IsActive} " +
                            $"kbd={(Keyboard.FocusedElement as FrameworkElement)?.Name ?? "null"}");

                var maxCenter = MaximizeButton.PointToScreen(
                    new Point(MaximizeButton.ActualWidth / 2, MaximizeButton.ActualHeight / 2));
                SetCursorPos((int)maxCenter.X, (int)maxCenter.Y);
                await Task.Delay(500); // 等 IsMouseOver 画稳再点
                Trace.Write($"focus-path e-click-max pre isFocused={MaximizeButton.IsFocused} " +
                            $"isMouseOver={MaximizeButton.IsMouseOver} " +
                            $"kbd={(Keyboard.FocusedElement as FrameworkElement)?.Name ?? "null"} " +
                            $"state={WindowState}");
                UiCapture.SaveScreen(this, Path.Combine(dir, "fp-e-click-max-pre.png"));
                mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, UIntPtr.Zero);
                await Task.Delay(60);
                mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, UIntPtr.Zero);
                await Task.Delay(300);
                Trace.Write($"focus-path e-click-max post300 isFocused={MaximizeButton.IsFocused} " +
                            $"focusWithin={MaximizeButton.IsKeyboardFocusWithin} " +
                            $"kbdType={Keyboard.FocusedElement?.GetType().Name ?? "null"} " +
                            $"kbd={(Keyboard.FocusedElement as FrameworkElement)?.Name ?? "null"}");
                await Task.Delay(700); // 等最大化动画停稳
                Trace.Write($"focus-path e-click-max post isFocused={MaximizeButton.IsFocused} " +
                            $"isMouseOver={MaximizeButton.IsMouseOver} " +
                            $"kbdType={Keyboard.FocusedElement?.GetType().Name ?? "null"} " +
                            $"kbd={(Keyboard.FocusedElement as FrameworkElement)?.Name ?? "null"} " +
                            $"state={WindowState}");
                UiCapture.SaveScreen(this, Path.Combine(dir, "fp-e-click-max-post.png"));

                // 点击后再悬停：核悬停反馈恢复（「悬停无变化」
                // 态）。最大化后按钮位置变了，重新算中心。
                var hoverCenter = MaximizeButton.PointToScreen(
                    new Point(MaximizeButton.ActualWidth / 2, MaximizeButton.ActualHeight / 2));
                SetCursorPos((int)hoverCenter.X, (int)hoverCenter.Y);
                await Task.Delay(600);
                Trace.Write($"focus-path e-click-max hover post isMouseOver={MaximizeButton.IsMouseOver} " +
                            $"isFocused={MaximizeButton.IsFocused}");
                UiCapture.SaveScreen(this, Path.Combine(dir, "fp-e-click-max-hover.png"));
                break;
        }
    }

    /// <summary>按 Tab 直到 Keyboard.FocusedElement 的 Name 等于目标，逐次记录
    /// 焦点落点（诊断 Tab 可达性与到达成本）；到顶没落上返回 false。</summary>
    private static async Task<bool> TabUntilAsync(string targetName, int maxSteps)
    {
        var seq = new List<string>();
        for (var i = 1; i <= maxSteps; i++)
        {
            keybd_event(VK_TAB, 0, 0, 0);
            keybd_event(VK_TAB, 0, KEYEVENTF_KEYUP, 0);
            await Task.Delay(160);
            var name = (Keyboard.FocusedElement as FrameworkElement)?.Name ?? "null";
            seq.Add(name);
            if (name == targetName)
            {
                Trace.Write($"focus-path tab-seq reached in {i}: {string.Join(" -> ", seq)}");
                return true;
            }
        }

        Trace.Write($"focus-path tab-seq NOT-REACHED in {maxSteps}: {string.Join(" -> ", seq)}");
        return false;
    }

    [DllImport("user32.dll")]
    private static extern bool SetCursorPos(int x, int y);

    [DllImport("user32.dll")]
    private static extern int GetSystemMetrics(int index);

    [DllImport("user32.dll")]
    private static extern bool SetForegroundWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern void mouse_event(uint flags, uint dx, uint dy, uint data, UIntPtr extra);

    [DllImport("user32.dll")]
    private static extern void keybd_event(byte vk, byte scan, uint flags, UIntPtr extra);

    private const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
    private const uint MOUSEEVENTF_LEFTUP = 0x0004;
    private const uint KEYEVENTF_KEYUP = 0x0002;
    private const byte VK_TAB = 0x09;

    /// <summary>依次打开每个页面并保存一张 PNG，然后退出。用于无桌面环境的回归。</summary>
    private async Task CaptureTourAsync(string dir)
    {
        // --window <宽>x<高>：换窗口尺寸再截图，用来验证自适应网格。
        if (ArgumentAfter("--window")?.Split('x') is { Length: 2 } size &&
            double.TryParse(size[0], out var windowWidth) &&
            double.TryParse(size[1], out var windowHeight))
        {
            WindowState = WindowState.Normal;
            Left = 0;
            Top = 0;
            Width = Math.Max(MinWidth, windowWidth);
            Height = Math.Max(MinHeight, windowHeight);
            UpdateLayout();
            await Task.Delay(600);
        }

        // --series <id>[,<id>...]：额外截详情页，用来验证剧集 / 未刮削目录两种布局。
        var seriesIds = ArgumentAfter("--series")?
            .Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
        // `--series first`：从库里挑一部真正有集的条目，省得手抄 guid。
        if (seriesIds is ["first"] && AppServices.Instance.Core is { } firstCore)
        {
            var libs = await Task.Run(firstCore.Libraries).ConfigureAwait(true);
            string? picked = null;

            foreach (var lib in libs.Data ?? new List<MediaLibraryDto>())
            {
                var items = await Task.Run(() => firstCore.Items(lib.Id, 1, 40, new ListQuery()))
                    .ConfigureAwait(true);

                // 目录里可能空着（只有标题没有文件），挨个点进去看一下。
                var candidates = (items.Data?.Items ?? new List<MediaItemDto>())
                    .Where(it => it.Kind is "series" or "folder")
                    .Take(8);

                foreach (var candidate in candidates)
                {
                    var kids = await Task.Run(() => firstCore.Children(candidate.Id, 1, 5))
                        .ConfigureAwait(true);
                    if (kids.Ok && kids.Data?.Items.Count > 0)
                    {
                        picked = candidate.Id;
                        break;
                    }
                }

                if (picked is not null)
                {
                    break;
                }
            }

            seriesIds = picked is null ? null : new[] { picked };
        }

        if (seriesIds is not null)
        {
            var season = int.TryParse(ArgumentAfter("--series-season"), out var n) ? n - 1 : 0;
            // 远程源的详情页可能要拉十几秒；回归截图默认等 6 秒，慢源用 --series-wait 调。
            var seriesWait = int.TryParse(ArgumentAfter("--series-wait"), out var seconds) && seconds > 0
                ? seconds
                : 6;

            for (var i = 0; i < seriesIds.Length; i++)
            {
                ContentFrame.Navigate(new SeriesPage(seriesIds[i], season,
                    ArgumentAfter("--resume")));
                await Task.Delay(seriesWait * 1000);

                if (ContentFrame.Content is SeriesPage scrollShot &&
                    int.TryParse(ArgumentAfter("--series-scroll"), out var seriesOffset))
                {
                    scrollShot.ScrollByForShot(seriesOffset);
                    await Task.Delay(600);
                }

                // --scroll-burst <dir>：滚动穿越顶栏阈值时连拍逐帧（白线
                // 排查 / 修后复验的自检路径，见 BurstScrollShootAsync）。
                if (ArgumentAfter("--scroll-burst") is { Length: > 0 } burstDir &&
                    ContentFrame.Content is SeriesPage burstPage)
                {
                    await BurstScrollShootAsync(
                        burstPage.ScrollForShot(), burstPage.HeroHeightForShot(), burstDir);
                }

                if (Environment.GetCommandLineArgs().Contains("--arrow-click") &&
                    ContentFrame.Content is SeriesPage arrowShot)
                {
                    arrowShot.ScrollEpisodeRowForShot();
                    await Task.Delay(600);
                }

                if (ContentFrame.Content is SeriesPage arrowsPage &&
                    Environment.GetCommandLineArgs().Contains("--row-arrows"))
                {
                    arrowsPage.ShowRowArrowsForShot();
                    await Task.Delay(400);
                }

                if (Environment.GetCommandLineArgs().Contains("--season-menu") &&
                    ContentFrame.Content is SeriesPage seasonShot &&
                    seasonShot.OpenSeasonMenuForShot() is { } seasonMenu)
                {
                    await Task.Delay(700);
                    UiCapture.Save(seasonMenu, Path.Combine(dir, "series-season-menu.png"));
                    seasonMenu.IsOpen = false;
                    await Task.Delay(300);
                }

                // --pick-season 2,3,1[:间隔毫秒]：像真实点击那样连点季菜单
                // （间隔模拟快速连点）。截图应是最后点中那一季的背景；过程中
                // 晚到旧图的丢弃与最终态核对看 player.log 的 hero bg 行。
                if (ArgumentAfter("--pick-season") is { Length: > 0 } pickSeason &&
                    ContentFrame.Content is SeriesPage pickSeasonPage)
                {
                    var pickParts = pickSeason.Split(':', 2);
                    var pickInterval = pickParts.Length == 2 &&
                            int.TryParse(pickParts[1], out var pickMs)
                        ? Math.Max(0, pickMs)
                        : 150;
                    foreach (var token in pickParts[0].Split(
                                 ',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
                    {
                        if (int.TryParse(token, out var pickNumber))
                        {
                            pickSeasonPage.PickSeasonForShot(pickNumber);
                            await Task.Delay(pickInterval);
                        }
                    }

                    // 等最后一张背景图下载、落定再截。
                    await Task.Delay(3000);
                    UiCapture.Save(this, Path.Combine(dir, "series-pick-season.png"));
                }

                // --trakt-menu：和点详情页「Trakt」按钮一样拼菜单，截下来核对匹配结果和评分状态。
                if (Environment.GetCommandLineArgs().Contains("--trakt-menu") &&
                    ContentFrame.Content is SeriesPage traktShot &&
                    await traktShot.OpenTraktMenuForShotAsync() is { } traktMenu)
                {
                    await Task.Delay(700);
                    // ContextMenu 是独立弹层，RTB 捕获前要先给它一个足够大的布局尺寸，
                    // 否则会按弹层默认的 140x140 截，菜单项被裁掉。
                    traktMenu.Measure(new Size(600, 1200));
                    traktMenu.Arrange(new Rect(new Point(0, 0), traktMenu.DesiredSize));
                    traktMenu.UpdateLayout();
                    UiCapture.Save(traktMenu, Path.Combine(dir, "series-trakt-menu.png"));
                    // ContextMenu 在独立弹层里，RTB 只能截到弹层自身；再抓一张桌面看真实位置。
                    UiCapture.SaveDesktop(Path.Combine(dir, "series-trakt-screen.png"));
                    traktMenu.IsOpen = false;
                    await Task.Delay(300);
                }

                if (ContentFrame.Content is SeriesPage seriesPage &&
                    Environment.GetCommandLineArgs().Contains("--detail-bottom"))
                {
                    seriesPage.ScrollToMediaInfoForShot();
                    await Task.Delay(1200);
                }

                // --pick-track subtitle:1[,audio:0]：像点媒体信息卡那样切轨，
                // 验证卡片可点、单选、以及和顶部按钮的联动。
                if (ArgumentAfter("--pick-track") is { Length: > 0 } pickTrack &&
                    ContentFrame.Content is SeriesPage pickPage)
                {
                    foreach (var part in pickTrack.Split(',', StringSplitOptions.RemoveEmptyEntries))
                    {
                        var pair = part.Split(':');
                        if (pair.Length == 2 && int.TryParse(pair[1], out var trackIndex))
                        {
                            pickPage.PickTrackForShot(pair[0].Trim().ToLowerInvariant(), trackIndex);
                        }
                    }
                    await Task.Delay(500);
                }

                // --media-scroll <像素>：把媒体信息横向行滚一段，让右边的卡片进画面。
                if (ArgumentAfter("--media-scroll") is { Length: > 0 } mediaScroll &&
                    double.TryParse(mediaScroll, out var mediaOffset) &&
                    ContentFrame.Content is SeriesPage mediaPage)
                {
                    mediaPage.ScrollMediaInfoForShot(mediaOffset);
                    await Task.Delay(700);
                }

                // --range <from>：点快捷选集段（1-30 / 31-60 …），确认滚到那一段。
                if (int.TryParse(ArgumentAfter("--range"), out var rangeFrom) &&
                    ContentFrame.Content is SeriesPage rangePage)
                {
                    await rangePage.ClickRangeForShotAsync(rangeFrom);
                    await Task.Delay(900);
                    UiCapture.Save(this, Path.Combine(dir, "series-range.png"));
                }

                // --episode S:EE：把选集行直接滚到某一集，核对跨季边界（S1 末集 → S2E01）。
                if (ArgumentAfter("--episode") is { Length: > 0 } episodeArg &&
                    ContentFrame.Content is SeriesPage episodePage)
                {
                    var pair = episodeArg.Split(':');
                    if (pair.Length == 2 &&
                        int.TryParse(pair[0], out var shotSeason) &&
                        int.TryParse(pair[1], out var shotEpisode))
                    {
                        var found = false;
                        for (var attempt = 0; attempt < 12 && !found; attempt++)
                        {
                            found = episodePage.JumpToEpisodeForShot(shotSeason, shotEpisode);
                            if (!found)
                            {
                                await Task.Delay(1000);
                            }
                        }
                        await Task.Delay(900);
                        UiCapture.Save(this, Path.Combine(dir, "series-episode.png"));
                    }
                }

                // --select-episode S:EE：模拟单击选中某一集，验证选中高亮 /
                // 媒体信息跟随选中集 / 播放按钮文案。截图存 series-selected.png。
                if (ArgumentAfter("--select-episode") is { Length: > 0 } selectArg &&
                    ContentFrame.Content is SeriesPage selectPage)
                {
                    var pair = selectArg.Split(':');
                    if (pair.Length == 2 &&
                        int.TryParse(pair[0], out var selSeason) &&
                        int.TryParse(pair[1], out var selEpisode))
                    {
                        // 集可能还没补页补到：找不到就重试几轮。
                        for (var attempt = 0; attempt < 12 &&
                             !selectPage.ClickEpisodeForShot(selSeason, selEpisode);
                             attempt++)
                        {
                            await Task.Delay(1000);
                        }

                        // 给选中集的媒体信息留取数 / 渲染时间。
                        await Task.Delay(2500);
                        UiCapture.Save(this, Path.Combine(dir, "series-selected.png"));
                    }
                }

                // --double-click-episode S:EE：模拟双击起播（真实双击同一条路径），
                // 播几秒自动关窗（--double-click-close 可调）后回详情截图：
                // 验证「双击才播放」和「播完刷新跟随刚播的那集」。
                if (ArgumentAfter("--double-click-episode") is { Length: > 0 } doubleArg &&
                    ContentFrame.Content is SeriesPage doublePage)
                {
                    var pair = doubleArg.Split(':');
                    if (pair.Length == 2 &&
                        int.TryParse(pair[0], out var ddSeason) &&
                        int.TryParse(pair[1], out var ddEpisode))
                    {
                        var closeAfter = double.TryParse(ArgumentAfter("--double-click-close"),
                            out var ddSeconds) ? ddSeconds : 8;
                        for (var attempt = 0; attempt < 12; attempt++)
                        {
                            if (await doublePage.DoubleClickEpisodeForShotAsync(
                                    ddSeason, ddEpisode, closeAfter))
                            {
                                break;
                            }

                            await Task.Delay(1000);
                        }

                        await Task.Delay(1500);
                        UiCapture.Save(this, Path.Combine(dir, "series-after-double-play.png"));
                    }
                }

                // --series-play [秒]：从详情页真的点一次「播放」，播几秒后关窗，
                // 再等页面刷新完截图。验证「看完一集回详情，续播点/继续观看已更新」。
                if (ArgumentAfter("--series-play") is { Length: > 0 } playArg &&
                    ContentFrame.Content is SeriesPage playPage)
                {
                    var closeAfter = double.TryParse(playArg, out var secs) ? secs : 8;
                    double? startAt = double.TryParse(ArgumentAfter("--series-play-start"),
                        out var st) ? st : null;
                    await playPage.PlayForShotAsync(startAt, closeAfter);
                    await Task.Delay(1500);
                    UiCapture.Save(this, Path.Combine(dir, "series-after-play.png"));
                }

                var name = seriesIds.Length == 1 ? "series.png" : $"series-{i + 1}.png";
                UiCapture.Save(this, Path.Combine(dir, name));

                // --person-first：点第一个演员进作品页。
                var personIndex = int.TryParse(ArgumentAfter("--person-index"), out var pi) ? pi : 0;
                if (Environment.GetCommandLineArgs().Contains("--person-first") &&
                    ContentFrame.Content is SeriesPage castPage &&
                    castPage.FirstPersonForShot(personIndex) is { } person)
                {
                    ContentFrame.Navigate(new PersonPage(person.Id, person.Name));
                    await Task.Delay(9000);
                    UiCapture.Save(this, Path.Combine(dir, "person.png"));
                }

                Navigate("libraries");
                await Task.Delay(1500);
            }
        }

        // --delay N：每页再多等 N 秒，用来验证 Hero 自动轮播这类定时行为。
        var extraDelay = int.TryParse(ArgumentAfter("--delay"), out var extra) ? extra : 0;

        // --hover：媒体库页把 Hero 箭头亮出来，检查位置（模拟不了真实鼠标悬停）。
        var previewHover = Environment.GetCommandLineArgs().Contains("--hover");

        foreach (var tag in ScreenshotPages())
        {
            SelectNav(tag);

            // 搜索页第一次要跨库拉索引，媒体库首页要等 Hero 大图，都比别的页慢。
            await Task.Delay((tag == "search" ? 15000 : tag == "daily" ? 18000
                : tag == "libraries" ? 9000 : 5000)
                             + extraDelay * 1000);

            // --daily-detail <片名>：打开推荐里那条的资料页（媒体源里没有的条目）。
            if (ArgumentAfter("--daily-detail") is { Length: > 0 } dailyDetail
                && ContentFrame.Content is DailyPage)
            {
                var hit = DailyService.Items.FirstOrDefault(item =>
                    item.Title.Contains(dailyDetail, StringComparison.Ordinal) && !item.InLibrary);
                Trace.Write($"daily detail {dailyDetail} -> {hit?.Title ?? "(none)"}");
                if (hit is not null)
                {
                    ContentFrame.Navigate(new DailyDetailPage(hit));
                    await Task.Delay(6000);
                    UiCapture.Save(this, Path.Combine(dir, "daily-detail.png"));
                }
            }

            // --daily-tab series：每日推荐切到剧集（核对分类切换）。
            if (tag == "daily" && ArgumentAfter("--daily-tab") is { Length: > 0 } dailyTab
                && ContentFrame.Content is DailyPage tabbedDaily)
            {
                tabbedDaily.ShowTabForShot(dailyTab);
                await Task.Delay(600);
            }

            // --settings-tab play：设置页直接停在「播放」分组（核对缓冲大小这种项）。
            if (tag == "settings" && ArgumentAfter("--settings-tab") is { Length: > 0 } settingsTab &&
                ContentFrame.Content is SettingsPage tabbedSettings)
            {
                tabbedSettings.ShowTabForShot(settingsTab);
                await Task.Delay(600);
            }

            // --settings-scroll <像素>：设置页再滚一段，核对首屏以下的项
            // （弹幕「类型」复选框这种在「弹幕 / 字幕」分组深处的）。
            if (ArgumentAfter("--settings-scroll") is { Length: > 0 } settingsScroll &&
                double.TryParse(settingsScroll, out var settingsOffset) &&
                ContentFrame.Content is SettingsPage scrolledSettings)
            {
                scrolledSettings.ScrollForShot(settingsOffset);
                await Task.Delay(400);
            }

            // --plex-form：服务器页打开「添加服务器」并选中 Plex，
            // 验证表单只剩「登录 Plex」按钮（没有地址 / 线路 / 密码）。
            if (Environment.GetCommandLineArgs().Contains("--plex-form") &&
                ContentFrame.Content is SourcesPage plexPage)
            {
                plexPage.ShowPlexAddFormForShot();
                await Task.Delay(500);
            }

            // --cloud-form p115|quark：服务器页打开对应的网盘添加表单，
            // 验证选中网盘类型后登录区接上类型并开始出码（出二维码或网络错误
            // 都算接线成功，空面板才是坏了）。
            if (ArgumentAfter("--cloud-form") is { Length: > 0 } cloudForm &&
                ContentFrame.Content is SourcesPage cloudPage)
            {
                cloudPage.ShowCloudAddFormForShot(cloudForm.Trim().ToLowerInvariant());
                await Task.Delay(3000);
            }

            // --cookie-panel：网盘添加表单的 Cookie 粘贴区展开并填一段示例凭据，
            // 核对掩码显示（M-6 回归：以前 Cookie 明文摆在输入框里）。
            if (Environment.GetCommandLineArgs().Contains("--cookie-panel") &&
                ContentFrame.Content is SourcesPage cookiePage)
            {
                cookiePage.CloudLoginPanel.ShowMaskedCookieForShot();
                await Task.Delay(400);
            }

            // --edit-source：服务器页打开第一个源的编辑表单。
            if (Environment.GetCommandLineArgs().Contains("--edit-source") &&
                ContentFrame.Content is SourcesPage sourcesPage)
            {
                sourcesPage.EditFirstSourceForShot();
                await Task.Delay(400);
            }

            // --add-form <类型> [--add-advanced] [--add-rows N]：服务器页直接打开指定类型的
            // 「添加服务器」表单（不走类型对话框）。--add-advanced 同时展开「高级选项」，
            // --add-rows 给本地 / STRM 类型追加目录行；核对分组、居中、紧凑输入框、实底。
            if (ArgumentAfter("--add-form") is { Length: > 0 } addFormKind &&
                ContentFrame.Content is SourcesPage addFormPage)
            {
                var addRows = int.TryParse(ArgumentAfter("--add-rows"), out var rows) ? rows : 0;
                addFormPage.ShowAddFormForShot(
                    addFormKind.Trim().ToLowerInvariant(),
                    Environment.GetCommandLineArgs().Contains("--add-advanced"),
                    addRows);
                await Task.Delay(500);
            }

            // --resize-window WxH：表单展开后把主窗口改一次尺寸，核对弹层 resize
            // 重挂生效（开着表单拖窗口后仍盖满整窗、居中基准跟窗）。
            if (ArgumentAfter("--resize-window") is { Length: > 0 } resizeSpec)
            {
                var parts = resizeSpec.Split('x');
                if (parts.Length == 2 &&
                    double.TryParse(parts[0], out var rw) &&
                    double.TryParse(parts[1], out var rh))
                {
                    Width = rw;
                    Height = rh;
                }
                await Task.Delay(300);
            }
            if (ContentFrame.Content is SourcesPage geomLogPage)
            {
                geomLogPage.LogFormGeometryForShot();
            }

            // --add-picker：打开「添加服务器」类型选择对话框（非模态）并合成截图。
            // 对话框是独立窗口，主窗口 Save 拍不到；投影要有页面垫底才看得清档位。
            if (Environment.GetCommandLineArgs().Contains("--add-picker") &&
                ContentFrame.Content is SourcesPage pickerPage)
            {
                var pickerDialog = pickerPage.ShowAddPickerForShot();
                await Task.Delay(600);
                UiCapture.SaveOverlay(this, pickerDialog, Path.Combine(dir, "add-picker.png"));
                pickerDialog.Close();
                await Task.Delay(300);
            }

            // --confirm：打开确认框（非模态）合成截图，核对投影与类型对话框同一档。
            if (Environment.GetCommandLineArgs().Contains("--confirm"))
            {
                var confirmDialog = new ConfirmDialog { Owner = this };
                confirmDialog.Configure("删除这个服务器？",
                    "自检截图：核对确认框投影与类型选择对话框同一档。",
                    "删除", danger: true, showCancel: true);
                confirmDialog.Show();
                await Task.Delay(600);
                UiCapture.SaveOverlay(this, confirmDialog, Path.Combine(dir, "confirm.png"));
                confirmDialog.Close();
                await Task.Delay(300);
            }

            // --rename-shot：打开重命名对话框（非模态）合成截图，核对输入框尺寸与占位。
            if (Environment.GetCommandLineArgs().Contains("--rename-shot"))
            {
                var renameDialog = RenameLibraryDialog.ShowForShot(this);
                await Task.Delay(600);
                UiCapture.SaveOverlay(this, renameDialog, Path.Combine(dir, "rename.png"));
                renameDialog.Close();
                await Task.Delay(300);
            }

            // --inline-search <关键词>：截图时停在全局搜索结果。
            // 「媒体 / 搜索 / 收藏」分段已随 #19 改版移除：搜索走顶栏搜索框
            // （回填 → 防抖 → 切搜索页），这里直接喂给搜索页，不走防抖。
            var inlineQuery = ArgumentAfter("--inline-search");
            if (inlineQuery is not null)
            {
                SetGlobalSearchText(inlineQuery);
                if (ContentFrame.Content is SearchPage inlineSearch)
                {
                    inlineSearch.ApplyExternalQuery(inlineQuery);
                }
                else
                {
                    SelectNav("search");
                    await Task.Delay(6000);
                }
            }

            // --favorites：截图时停在「收藏」。收藏分段在「记录」页
            // （LibrariesPage 顶栏分段已移除），先导航过去。
            if (Environment.GetCommandLineArgs().Contains("--favorites"))
            {
                // 显式声明为可空：as 的结果可能为 null，原先 is not RecordsPage favPage
                // 的模式变量不可空，赋给它会报 CS8600。语义不变：不在记录页就先导航，再取一次。
                RecordsPage? favPage = ContentFrame.Content as RecordsPage;
                if (favPage is null)
                {
                    SelectNav("records");
                    await Task.Delay(1500);
                    favPage = ContentFrame.Content as RecordsPage;
                }

                if (favPage is not null)
                {
                    favPage.ShowFavoritesForShot();
                    await Task.Delay(3000);
                }
            }

            // --records-general-fav：停在「通用」，再让收藏数据晚到一次。
            // 回归：收藏的竖版海报不能盖到「继续观看」那一行上。
            if (Environment.GetCommandLineArgs().Contains("--records-general-fav") &&
                ContentFrame.Content is RecordsPage generalFav)
            {
                generalFav.ShowGeneralForShot();
                await Task.Delay(1200);
                if (await generalFav.FavoriteFirstForShotAsync() is { Length: > 0 } favId)
                {
                    await Task.Delay(1200);
                    UiCapture.Save(this, Path.Combine(dir, "records-general-fav.png"));
                    await generalFav.UnfavoriteForShotAsync(favId);
                }
            }

            // --menu-records：记录页「观看」第一张卡片的右键菜单单独渲染。
            if (Environment.GetCommandLineArgs().Contains("--menu-records") &&
                ContentFrame.Content is RecordsPage menuRecords)
            {
                menuRecords.ShowWatchForShot();
                await Task.Delay(2500);
                if (menuRecords.OpenFirstWatchMenuForShot() is { } watchMenu)
                {
                    await Task.Delay(700);
                    UiCapture.Save(watchMenu, Path.Combine(dir, "records-watch-menu.png"));
                    watchMenu.IsOpen = false;
                    await Task.Delay(300);
                }
            }

            // --menu-fav：临时收藏一条，截「收藏」页和它的卡片菜单，再撤回。
            if (Environment.GetCommandLineArgs().Contains("--menu-fav") &&
                ContentFrame.Content is RecordsPage favShot)
            {
                favShot.ShowFavoritesForShot();
                await Task.Delay(1500);
                if (await favShot.FavoriteFirstForShotAsync() is { Length: > 0 } favId)
                {
                    await Task.Delay(1500);
                    UiCapture.Save(this, Path.Combine(dir, "records-favorites.png"));
                    if (favShot.OpenFirstFavoriteMenuForShot() is { } favMenu)
                    {
                        await Task.Delay(700);
                        UiCapture.Save(favMenu, Path.Combine(dir, "records-favorite-menu.png"));
                        favMenu.IsOpen = false;
                        await Task.Delay(300);
                    }

                    await favShot.UnfavoriteForShotAsync(favId);
                }
            }

            if (previewHover && ContentFrame.Content is LibrariesPage hoverPage)
            {
                hoverPage.PreviewHeroArrows();
                await Task.Delay(400);
            }

            // --hero-next N：走「点右箭头」同一条路径翻 N 帧，每帧存一张。
            // 回归：全部源下详情补齐把 hero 池换空，箭头点了没反应（用户报）。
            if (tag == "libraries" && ContentFrame.Content is LibrariesPage stepPage &&
                int.TryParse(ArgumentAfter("--hero-next"), out var steps) && steps > 0)
            {
                for (var step = 1; step <= steps; step++)
                {
                    // 等背景图下载 + 淡入完成再截图，否则拍到的是上一张。
                    Trace.Write($"hero step {step} {await stepPage.StepHeroForShotAsync()}");
                    await Task.Delay(600);
                    UiCapture.Save(this, Path.Combine(dir, $"libraries-hero{step}.png"));
                }
            }

            // --browse-folder：媒体库页进第一个库的第一个目录、再进一层，
            // 核对栈与面包屑跟着层走（M-8 回归：以前面包屑停在库名）。
            if (Environment.GetCommandLineArgs().Contains("--browse-folder") &&
                tag == "libraries" && ContentFrame.Content is LibrariesPage folderPage)
            {
                var trail = await folderPage.EnterTwoFoldersForShotAsync();
                Trace.Write("browse-folder trail " + (trail ?? "(none)"));
                await Task.Delay(600);
            }

            // --scroll <像素>：把服务器首页往下滚，检查横幅下面的分组行。
            if (int.TryParse(ArgumentAfter("--scroll"), out var offset) && offset > 0 &&
                ContentFrame.Content is LibrariesPage scrollPage)
            {
                scrollPage.ScrollOverview(offset);
                await Task.Delay(800);
            }

            if (tag == "iptv" && ArgumentAfter("--iptv-edit") is { Length: > 0 } editSpec &&
                ContentFrame.Content is IptvPage iptvPage)
            {
                iptvPage.OpenEditorForShot(editSpec);
                await Task.Delay(1400);
                UiCapture.Save(this, Path.Combine(dir, "iptv-edit.png"));
                iptvPage.CloseEditorForShot();
                await Task.Delay(300);
            }

            if (tag == "iptv" && ArgumentAfter("--iptv-play") is { Length: > 0 } playName &&
                ContentFrame.Content is IptvPage playPage)
            {
                try
                {
                    var player = await playPage.PlayForShotAsync(playName);
                    Trace.Write("iptv play window=" + (player is null ? "null" : "ok"));
                    if (player is not null)
                    {
                        await Task.Delay(8000);
                        var shotPath = Path.Combine(dir, "iptv-play.png");
                        var before = Directory.GetFiles(dir, "*.png").ToHashSet();
                        player.CaptureLiveFrame(shotPath);
                        await Task.Delay(2500);
                        if (!File.Exists(shotPath))
                        {
                            var newest = Directory.GetFiles(dir, "*.png")
                                .Where(file => !before.Contains(file))
                                .OrderByDescending(File.GetLastWriteTimeUtc)
                                .FirstOrDefault();
                            if (newest is not null) File.Move(newest, shotPath, overwrite: true);
                        }
                        Trace.Write("iptv play shot exists=" + File.Exists(shotPath));
                        await Task.Delay(500);
                        player.Close();
                    }
                }
                catch (Exception error)
                {
                    Trace.Write("iptv play fail " + error.GetType().Name + " " + error.Message);
                }
            }

            // --focus <target>：给顶栏控件上焦点再截一张焦点态。
            // 放在常规页面截图之前：截完焦点交回窗口，tag.png 仍是不带焦点的常规态。
            var focusTarget = ArgumentAfter("--focus");
            if (focusTarget is { Length: > 0 })
            {
                await FocusTopBarForShotAsync(focusTarget, dir);
            }

            // --scroll-burst <dir>：首页也连拍一段阈值穿越（首页沉浸 hero 与
            // 详情页同一条顶栏带、同一块玻璃控件；子目录 home/ 隔开，别覆盖
            // 同一次运行里详情页那批帧）。
            if (tag == "libraries" && ArgumentAfter("--scroll-burst") is { Length: > 0 } burstHomeDir &&
                ContentFrame.Content is LibrariesPage burstHome)
            {
                await BurstScrollShootAsync(
                    burstHome.ScrollForShot(), burstHome.HeroHeightForShot(),
                    Path.Combine(burstHomeDir, "home"));
            }

            UiCapture.Save(this, Path.Combine(dir, tag + ".png"));

            // --lines：服务器页的线路选择器单独渲染一张（Popup 不在主窗口图层里）。
            if (tag == "sources" &&
                Environment.GetCommandLineArgs().Contains("--lines") &&
                ContentFrame.Content is SourcesPage lineShot)
            {
                lineShot.ShowLinePickerForShot();
                await Task.Delay(6500);
                lineShot.CaptureLinePickerForShot(Path.Combine(dir, "sources-lines.png"));
                lineShot.CloseLinePickerForShot();
            }

            // --lines-cycles：连续打开 / 关闭 7 次，再截最后一张，验证 Popup
            // 不会像 macOS 的旧 popover 那样把首帧短内容的高度定死。
            if (tag == "sources" &&
                Environment.GetCommandLineArgs().Contains("--lines-cycles") &&
                ContentFrame.Content is SourcesPage cyclePage)
            {
                for (var cycle = 0; cycle < 7; cycle++)
                {
                    cyclePage.ShowLinePickerForShot(probe: false);
                    await Task.Delay(400);
                    cyclePage.CloseLinePickerForShot();
                    await Task.Delay(200);
                }

                cyclePage.ShowLinePickerForShot();
                await Task.Delay(5500);
                cyclePage.CaptureLinePickerForShot(Path.Combine(dir, "sources-lines-cycles.png"));
                cyclePage.CloseLinePickerForShot();
            }
        }

        // --browse：再进第一个库的网格，验证库内列表 / 过滤器。
        if (Environment.GetCommandLineArgs().Contains("--browse"))
        {
            Nav.SelectedItem = null;
            ContentFrame.Navigate(CreateLibrariesPage());
            await Task.Delay(6000);

            if (ContentFrame.Content is LibrariesPage page)
            {
                // --menu-continue：首页「继续观看」卡片的右键菜单。
                if (Environment.GetCommandLineArgs().Contains("--menu-continue") &&
                    page.OpenFirstContinueMenu() is { } continueMenu)
                {
                    await Task.Delay(700);
                    UiCapture.Save(continueMenu, Path.Combine(dir, "continue-menu.png"));
                    continueMenu.IsOpen = false;
                    await Task.Delay(300);
                }

                await page.ShowFirstLibraryAsync();
                await Task.Delay(8000);

                // --browse-cat <all|tv|movie|genre|folder>：切到某个类别再截图。
                if (ArgumentAfter("--browse-cat") is { Length: > 0 } category)
                {
                    page.SelectCategoryForShot(category);
                    await Task.Delay(3000);
                }

                // --browse-sort <added|name|release|rating>：选排序字段。
                if (ArgumentAfter("--browse-sort") is { Length: > 0 } sortField)
                {
                    page.SelectSortForShot(sortField);
                    await Task.Delay(2500);
                }

                // --menu：把第一张卡片的右键菜单单独渲染成 PNG。
                if (Environment.GetCommandLineArgs().Contains("--menu"))
                {
                    if (page.OpenFirstCardMenu() is { } menu)
                    {
                        await Task.Delay(700);
                        UiCapture.Save(menu, Path.Combine(dir, "card-menu.png"));

                        // --menu-click：点第一项（添加到收藏夹），验证 Click 能拿到卡片 id，
                        // 截完整窗口让状态行的提示入镜，然后把收藏恢复。
                        if (Environment.GetCommandLineArgs().Contains("--menu-click") &&
                            menu.Items.OfType<System.Windows.Controls.MenuItem>().FirstOrDefault() is { } first)
                        {
                            var id = (menu.PlacementTarget as FrameworkElement)?.Tag as string;
                            first.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.MenuItem.ClickEvent));
                            await Task.Delay(3200);
                            UiCapture.Save(this, Path.Combine(dir, "menu-click.png"));

                            if (id is not null && AppServices.Instance.Core is { } core)
                            {
                                await Task.Run(() => core.SetFavorite(id, false));
                            }
                        }

                        menu.IsOpen = false;
                        await Task.Delay(300);
                    }
                }

                // --browse-scroll <像素>：滚到接近底部，验证「自动加载更多」。
                if (int.TryParse(ArgumentAfter("--browse-scroll"), out var browseOffset) &&
                    browseOffset > 0)
                {
                    page.ScrollBrowse(browseOffset);
                    await Task.Delay(2500);
                }

                UiCapture.Save(this, Path.Combine(dir, "library-browse.png"));
            }
        }

        Application.Current.Shutdown();
    }

    /// <summary>从页面里跳到侧栏的某一项，并同步高亮。</summary>
    public void NavigateTo(string tag) => SelectNav(tag);

    /// <summary>
    /// 点的是已经高亮的菜单项时 SelectionChanged 不触发，单独补一次导航。
    /// 启动后「服务器」是亮的但页面在源首页，点它应该回到服务器列表。
    /// 在 MouseDown 里判断：此时选中项还没被 ListBox 改掉。
    /// </summary>
    private void OnNavPreviewMouseDown(object sender, MouseButtonEventArgs e)
    {
        if (ItemsControl.ContainerFromElement(Nav, e.OriginalSource as DependencyObject)
                is not ListBoxItem clicked ||
            !ReferenceEquals(clicked, Nav.SelectedItem) ||
            clicked.Tag is not string tag)
        {
            return;
        }

        // 已经在这个页面就别重建（记录 / 搜索每次重建都要重新拉数据）。
        var alreadyOnPage = tag switch
        {
            "sources" => ContentFrame.Content is SourcesPage,
            "daily" => ContentFrame.Content is DailyPage,
            "records" => ContentFrame.Content is RecordsPage,
            "search" => ContentFrame.Content is SearchPage,
            "settings" => ContentFrame.Content is SettingsPage,
            _ => false,
        };
        if (!alreadyOnPage)
        {
            Navigate(tag);
        }
    }

    private void SelectNav(string tag)
    {
        foreach (var item in Nav.Items.OfType<ListBoxItem>())
        {
            if ((item.Tag as string) == tag)
            {
                // 选中项没变时 SelectionChanged 不触发，得手动导航。
                if (ReferenceEquals(Nav.SelectedItem, item))
                {
                    Navigate(tag);
                }
                else
                {
                    Nav.SelectedItem = item;
                }

                return;
            }
        }

        // 「上次打开的媒体库」没有菜单项：直接开那个源的首页；没记过 / 源已删
        // 就退回「服务器」页。
        if (tag == "last")
        {
            var settings = AppServices.Instance.Settings;
            var last = settings.LastSourceId;
            if (last == ScopeAll)
            {
                OpenSource(ScopeAll);
                return;
            }

            if (!string.IsNullOrEmpty(last) &&
                settings.Sources.Any(source => source.Id == last))
            {
                OpenSource(last);
            }
            else
            {
                SelectNav("sources");
            }

            return;
        }
    }

    private async Task TryAutoConnectAsync()
    {
        var (ok, error) = await AppServices.Instance.ConnectSavedAsync();
        RefreshSourceStatus();

        // 源连上后再匹配一遍：启动时先抓到的推荐可能还没法查库。
        _ = DailyService.MatchAllAsync();

        // 左下角只放版本；连不上的原因在「服务器」页看，这里只记一条日志。
        if (!ok && error is not null)
        {
            Trace.Write("auto connect failed: " + error);
        }
    }

    // —— 更新提示 ——

    private async Task CheckUpdatesOnStartupAsync()
    {
        // 截图巡检：`--fake-update 9.9.9` 直接把更新提示点亮，不依赖线上是否
        // 真有新版本（截图机连 GitHub 经常失败）。这条只点亮侧栏，不弹框，
        // 免得截图流程被模态框挡住；弹框样子用 `--update-shot` 单独截。
        if (ArgumentAfter("--fake-update") is { Length: > 0 } fake)
        {
            UpdateService.ShowFakeUpdate(fake);
            return;
        }

        var result = await UpdateService.CheckAsync(
            AppServices.AppVersion, AppServices.Instance.Settings.GithubProxy);

        // 启动检测到新版本：弹更新提示框（可直接更新，也可自己去下载）。
        // 检查可能要十几秒，那时用户已经切走 / 在播放窗里：只保留侧栏提示，
        // 不再把主窗口的模态框盖到别人正在做的事情上。
        if (result.Status == UpdateCheckStatus.Available && IsActive)
        {
            if (Dispatcher.CheckAccess())
            {
                UpdateDialog.ShowPrompt(this, result, AppServices.AppVersion);
            }
            else
            {
                _ = Dispatcher.BeginInvoke(new Action(() =>
                    UpdateDialog.ShowPrompt(this, result, AppServices.AppVersion)));
            }
        }
    }

    private void OnUpdateAvailabilityChanged()
    {
        // 检查可能在线程池上完成：切回 UI 线程改控件。
        if (Dispatcher.CheckAccess())
        {
            ApplyUpdateHint();
        }
        else
        {
            Dispatcher.BeginInvoke(ApplyUpdateHint);
        }
    }

    private void ApplyUpdateHint()
    {
        if (UpdateService.AvailableVersion is not { Length: > 0 } version)
        {
            UpdateHintText.Text = "";
            UpdateHintText.Visibility = Visibility.Collapsed;
            NavPillUpdateDot.Visibility = Visibility.Collapsed;
            return;
        }

        UpdateHintText.Text = $"可更新 v{version}";
        UpdateHintText.ToolTip = $"发现新版本 v{version}，点这里打开「设置 → 关于」";
        UpdateHintText.Visibility = Visibility.Visible;

        // 收起是默认状态，面板里的「可更新 vX」看不见：☰ 胶囊右上角点一颗红点。
        // 展开后胶囊淡掉，红点跟着走，由面板底部那行承接。
        NavPillUpdateDot.Visibility = Visibility.Visible;
    }

    private void OnVersionHintClick(object sender, MouseButtonEventArgs e)
    {
        SelectNav("settings");
        Dispatcher.BeginInvoke(() =>
        {
            if (ContentFrame.Content is SettingsPage page)
            {
                page.ShowTabForShot("about");
            }
        }, DispatcherPriority.Loaded);
    }

    /// <summary>连接状态变化后刷新左下角版本和服务器列表的状态点。</summary>
    public void RefreshSourceStatus()
    {
        var services = AppServices.Instance;
        VersionText.Text = "版本 " + AppServices.AppVersion;
        VersionText.ToolTip = services.Connections.Count > 0 && !services.IsConnected
            ? "所有服务器都没有连上"
            // 侧栏只放应用版本；核心版本放悬停提示，装错旧 dll 时能对出来。
            : "共享核心 " + (services.CoreVersion ?? "未加载");

        RefreshSourceNav();
    }

    /// <summary>
    /// 侧栏的源列表：配置过的都列出来，连上的点亮一点。
    /// <paramref name="selectId"/> 用于「用户刚点了这个源」：这时导航可能还没落地，
    /// 不能用 ContentFrame.Content 判断，否则会把刚选中的源清掉
    /// （只留下鼠标悬停色，鼠标一移开就像没选中）。
    /// </summary>
    private void RefreshSourceNav(string? selectId = null)
    {
        if (SourceNav is null)
        {
            return;
        }

        var services = AppServices.Instance;
        var settings = services.Settings;

        var items = settings.Sources
            .Select(source =>
            {
                var connection = services.Connections.FirstOrDefault(c => c.Id == source.Id);
                var icon = source.Kind == "custom" && _sourceNavIcons.TryGetValue(source.Base, out var custom)
                    ? custom
                    : SourceIcons.PackImage(source.Kind);
                return new SourceNavItem(
                    source.Id,
                    source.Name,
                    connection?.Ok == true,
                    connection?.Connecting == true,
                    icon);
            })
            .ToList();

        var selected = selectId ?? settings.LastSourceId;
        if (selected != ScopeAll && items.All(i => i.Id != selected))
        {
            // 记的源被删了或从没选过：退到第一个连上的。
            selected = (items.FirstOrDefault(i => i.Ok) ?? items.FirstOrDefault())?.Id;
            if (selected is not null)
            {
                settings.LastSourceId = selected;
                settings.Save();
            }
        }

        _syncingSources = true;
        SourceNav.ItemsSource = items;
        // 停在源首页时点亮这个源；在服务器 / 记录 / 搜索页时这里不会有选中态
        // （清掉选中由 OnNavSelectionChanged / OpenSource 负责）。
        var onSourceHome = selectId is not null || ContentFrame?.Content is LibrariesPage;
        SourceNav.SelectedItem = onSourceHome
            ? items.FirstOrDefault(i => i.Id == selected)
            : null;
        _syncingSources = false;

        UpdateSourcePill();
        _ = LoadSourceNavCustomIconsAsync();
    }

    private async Task LoadSourceNavCustomIconsAsync()
    {
        if (_loadingSourceNavIcons) return;
        _loadingSourceNavIcons = true;
        try
        {
            var sources = AppServices.Instance.Settings.Sources;
            if (!sources.Any(source => source.Kind == "custom")) return;
            var dirs = sources
                .Where(source => source.Kind == "custom")
                .Select(source => string.IsNullOrWhiteSpace(source.DataDir) ? CustomSourceClient.DataDir : source.DataDir)
                .Where(dir => !string.IsNullOrWhiteSpace(dir))
                .Distinct(StringComparer.OrdinalIgnoreCase)
                .ToList();
            var icons = new Dictionary<string, ImageSource>(StringComparer.Ordinal);
            foreach (var dir in dirs)
            {
                var result = await CustomSourceClient.ListAssetsAsync(dir);
                if (!result.Ok || result.Data is null) continue;
                foreach (var asset in result.Data)
                {
                    if (SourceIcons.FromPngBase64(asset.IconPng, 36) is { } image)
                    {
                        icons[asset.AssetId] = image;
                    }
                }
            }
            _sourceNavIcons.Clear();
            foreach (var pair in icons) _sourceNavIcons[pair.Key] = pair.Value;
            if (icons.Count == 0) return;
            await Dispatcher.InvokeAsync(() =>
            {
                if (SourceNav.ItemsSource is not List<SourceNavItem> items) return;
                foreach (var item in items)
                {
                    var source = sources.FirstOrDefault(source => source.Id == item.Id);
                    if (source?.Kind == "custom" && _sourceNavIcons.TryGetValue(source.Base, out var icon))
                    {
                        item.IconImage = icon;
                    }
                }
            });
        }
        catch (Exception ex) when (ex is IOException or InvalidOperationException or System.Net.Http.HttpRequestException)
        {
            // 图标读取失败时保留通用来源图标。
        }
        finally
        {
            _loadingSourceNavIcons = false;
        }
    }

    /// <summary>
    /// 左栏主菜单的高亮跟当前页对齐（页面换完之后调用）。
    /// 「首页」和服务器项是两个维度：前者是「在哪页」，后者是「哪个源」，
    /// 首页上两者同时亮是正常的。
    /// </summary>
    private void SyncNavHighlight()
    {
        if (Nav?.Items is null || _syncingNav)
        {
            return;
        }

        var tag = ContentFrame?.Content switch
        {
            LibrariesPage => "libraries",
            SourcesPage => "sources",
            DailyPage => "daily",
            RecordsPage => "records",
            SearchPage => "search",
            IptvPage => "iptv",
            SettingsPage => "settings",
            _ => null,
        };

        // 详情页不改菜单高亮：它盖在下面那层页面上，高亮应该还是底层页。
        if (tag is null)
        {
            return;
        }

        var target = Nav.Items.OfType<ListBoxItem>()
            .FirstOrDefault(item => (item.Tag as string) == tag);
        if (target is null || ReferenceEquals(Nav.SelectedItem, target))
        {
            return;
        }

        _syncingNav = true;
        Nav.SelectedItem = target;
        _syncingNav = false;
    }

    /// <summary>
    /// 逐源刷状态点：只改现有项的 Ok / Pending，不重建列表，
    /// 拖动排序时也不会被打断。源增删导致结构变了才整表重建。
    /// </summary>
    private void UpdateSourceNavStatus()
    {
        if (SourceNav?.ItemsSource is not List<SourceNavItem> items)
        {
            RefreshSourceNav();
            return;
        }

        var sources = AppServices.Instance.Settings.Sources;
        if (items.Count != sources.Count ||
            items.Where((item, i) => item.Id != sources[i].Id).Any())
        {
            RefreshSourceNav();
            return;
        }

        var connections = AppServices.Instance.Connections;
        foreach (var item in items)
        {
            var connection = connections.FirstOrDefault(c => c.Id == item.Id);
            item.Ok = connection?.Ok == true;
            item.Pending = connection?.Connecting == true;
        }

        Trace.Write("nav status " + string.Join("; ", items.Select(i =>
            i.Name + "=" + (i.Pending ? "connecting" : i.Ok ? "ok" : "fail"))));

        UpdateSourcePill();
    }

    /// <summary>清掉服务器列表的选中，不触发切换源。</summary>
    private void ClearSourceSelection()
    {
        if (SourceNav is null || SourceNav.SelectedItem is null)
        {
            return;
        }

        _syncingSources = true;
        SourceNav.SelectedItem = null;
        _syncingSources = false;
    }

    private void OnSourceSelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_syncingSources || SourceNav.SelectedItem is not SourceNavItem item)
        {
            return;
        }

        // 按下鼠标时 ListBox 会立刻选中：这时候还不能进源，
        // 不然一按下去拖动就开始加载页面，拖拽和点击也会打架。
        // 记下来，等松开时确认不是拖动再打开。
        if (_navPointerDown)
        {
            _navPendingOpenId = item.Id;
            return;
        }

        OpenSource(item.Id);
    }

    /// <summary>左侧服务器列表拖动排序：拖动经过就实时让位，松手不再等待。</summary>
    private Point _sourceNavDragStart;
    private SourceNavItem? _sourceNavDragItem;
    private bool _sourceNavDragging;
    private FrameworkElement? _navDragVisual;
    /// <summary>鼠标按下但还没松开：这段时间不打开源。</summary>
    private bool _navPointerDown;
    /// <summary>按下时指针下的源，松开且没拖动就打开它。</summary>
    private string? _navPendingOpenId;
    /// <summary>
    /// 拖动开始时各槽位的纵向范围（按列表位置记录，不随动画变化）。
    /// 用槽位算落点，就不会因为列表正在滑动而命中旧位置、来回跳。
    /// </summary>
    private List<(double Top, double Bottom)>? _navSlots;

    private void OnSourceNavPreviewMouseDown(object sender, MouseButtonEventArgs e)
    {
        _sourceNavDragStart = e.GetPosition(SourceNav);
        _sourceNavDragItem = (e.OriginalSource as FrameworkElement)?.DataContext as SourceNavItem;
        _sourceNavDragging = false;
        _navPointerDown = _sourceNavDragItem is not null;
        _navPendingOpenId = _sourceNavDragItem?.Id;

        if (_sourceNavDragItem is null)
        {
            return;
        }

        _navSlots = CaptureNavSlots();

        // ListBox 在按下时就会选中并触发 SelectionChanged（进而想打开源）。
        // 拖动本来就不该改选中项，这里直接吃掉按下事件，松手时再判断是点还是拖。
        SourceNav.CaptureMouse();
        e.Handled = true;
        Trace.Write("navdrag down " + _sourceNavDragItem.Id);
    }

    private List<(double Top, double Bottom)> CaptureNavSlots()
    {
        var slots = new List<(double Top, double Bottom)>();
        for (var i = 0; i < SourceNav.Items.Count; i++)
        {
            if (SourceNav.ItemContainerGenerator.ContainerFromIndex(i) is not FrameworkElement element)
            {
                continue;
            }

            var top = element.TranslatePoint(new Point(0, 0), SourceNav).Y;
            slots.Add((top, top + element.ActualHeight));
        }

        return slots;
    }

    private void OnSourceNavPreviewMouseMove(object sender, MouseEventArgs e)
    {
        if (e.LeftButton != MouseButtonState.Pressed || _sourceNavDragItem is null)
        {
            return;
        }

        var position = e.GetPosition(SourceNav);
        if (!_sourceNavDragging &&
            Math.Abs(position.X - _sourceNavDragStart.X) < 8 &&
            Math.Abs(position.Y - _sourceNavDragStart.Y) < 8)
        {
            return;
        }

        // 一进入拖动就压暗原项，明确「在拖这一项」。
        if (!_sourceNavDragging)
        {
            _sourceNavDragging = true;
            Cursor = Cursors.SizeAll;
            _navDragVisual = NavContainer(_sourceNavDragItem.Id);
            if (_navDragVisual is not null)
            {
                _navDragVisual.Opacity = 0.5;
            }
        }

        // 落点按「固定槽位」算：鼠标在哪一格就换到那一格。换位后
        // 鼠标仍在同一格，命中的正好是拖着的这一项，自然不会再换回来。
        if (_navSlots is not { Count: > 0 } slots)
        {
            return;
        }

        if (NavTargetAt(position.Y) is { } targetId && targetId != _sourceNavDragItem.Id)
        {
            MoveSourceOrder(_sourceNavDragItem.Id, targetId);
        }
    }

    /// <summary>这个纵坐标落在哪一格，那一格现在是哪个源。</summary>
    private string? NavTargetAt(double y)
    {
        if (_navSlots is not { Count: > 0 } slots)
        {
            return null;
        }

        var nearest = -1;
        var best = double.MaxValue;
        for (var i = 0; i < slots.Count; i++)
        {
            var center = (slots[i].Top + slots[i].Bottom) / 2;
            var distance = Math.Abs(y - center);
            if (distance < best)
            {
                best = distance;
                nearest = i;
            }
        }

        var sources = AppServices.Instance.Settings.Sources;
        return nearest >= 0 && nearest < sources.Count ? sources[nearest].Id : null;
    }

    /// <summary>自检：指针停在第三格不动，换过去之后应该认出「就是自己」，不会来回跳。</summary>
    private void RunDragStabilityTest()
    {
        if (SourceNav.Items.Count < 3)
        {
            Trace.Write("drag test nav skipped");
            return;
        }

        var before = string.Join(" | ", AppServices.Instance.Settings.Sources.Select(s => s.Name));
        _sourceNavDragItem = SourceNav.Items[0] as SourceNavItem;
        _navSlots = CaptureNavSlots();
        if (_navSlots.Count < 3 || _sourceNavDragItem is null)
        {
            Trace.Write("drag test nav no slots");
            _navSlots = null;
            return;
        }

        var y = (_navSlots[2].Top + _navSlots[2].Bottom) / 2;
        var first = NavTargetAt(y);
        if (first is not null)
        {
            MoveSourceOrder(_sourceNavDragItem.Id, first);
        }

        SourceNav.UpdateLayout();
        var second = NavTargetAt(y);
        var after = string.Join(" | ", AppServices.Instance.Settings.Sources.Select(s => s.Name));
        Trace.Write($"drag test nav before={before} first={first} second={second} " +
                    $"drag={_sourceNavDragItem.Id} order={after} " +
                    $"stable={second == _sourceNavDragItem.Id}");
        _navSlots = null;
        _sourceNavDragItem = null;
    }

    private static void RestoreNavVisual(FrameworkElement? element)
    {
        if (element is null)
        {
            return;
        }

        element.Opacity = 1;
        element.RenderTransform = Transform.Identity;
    }

    private FrameworkElement? NavContainer(string id)
    {
        for (var i = 0; i < SourceNav.Items.Count; i++)
        {
            if (SourceNav.ItemContainerGenerator.ContainerFromIndex(i) is FrameworkElement element &&
                element.DataContext is SourceNavItem item && item.Id == id)
            {
                return element;
            }
        }

        return null;
    }

    private Dictionary<string, Point> CaptureNavPositions()
    {
        var map = new Dictionary<string, Point>();
        for (var i = 0; i < SourceNav.Items.Count; i++)
        {
            if (SourceNav.ItemContainerGenerator.ContainerFromIndex(i) is FrameworkElement element &&
                element.DataContext is SourceNavItem item)
            {
                map[item.Id] = element.TranslatePoint(new Point(0, 0), SourceNav);
            }
        }

        return map;
    }

    private void AnimateNavReorder(Dictionary<string, Point> before)
    {
        SourceNav.UpdateLayout();
        var moved = 0;
        for (var i = 0; i < SourceNav.Items.Count; i++)
        {
            if (SourceNav.ItemContainerGenerator.ContainerFromIndex(i) is not FrameworkElement element ||
                element.DataContext is not SourceNavItem item ||
                !before.TryGetValue(item.Id, out var old))
            {
                continue;
            }

            var now = element.TranslatePoint(new Point(0, 0), SourceNav);
            var dy = old.Y - now.Y;
            if (Math.Abs(dy) < 0.5)
            {
                continue;
            }

            var transform = new TranslateTransform(0, dy);
            element.RenderTransform = transform;
            transform.BeginAnimation(TranslateTransform.YProperty,
                new DoubleAnimation(0, TimeSpan.FromMilliseconds(240))
                {
                    EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut },
                });
            moved++;
        }

        if (moved > 0)
        {
            Trace.Write($"nav flip items={moved}");
        }
    }

    private void OnSourceNavPreviewMouseUp(object sender, MouseButtonEventArgs e)
    {
        var dragging = _sourceNavDragging;
        var source = _sourceNavDragItem;
        var pendingOpen = _navPendingOpenId;
        _sourceNavDragging = false;
        _sourceNavDragItem = null;
        _navPointerDown = false;
        _navPendingOpenId = null;
        _navSlots = null;
        Cursor = Cursors.Arrow;
        RestoreNavVisual(_navDragVisual);
        _navDragVisual = null;

        if (SourceNav.IsMouseCaptured)
        {
            SourceNav.ReleaseMouseCapture();
        }

        // 点一下（没拖动）：打开这个源。
        if (!dragging)
        {
            if (pendingOpen is not null)
            {
                OpenSource(pendingOpen);
            }

            return;
        }

        e.Handled = true;

        // 拖动过程中每跨一格只改内存顺序，松手时再落盘一次：
        // 以前每跨一格都同步 Save（现在是 DPAPI 加密 + 写盘），拖一下写十几次。
        AppServices.Instance.Settings.Save();
        Trace.Write("navdrag up from=" + (source?.Id ?? "null"));
    }

    /// <summary>鼠标捕获丢了（拖出窗口松手）：收拾一下视觉状态，别一直卡在半透明。</summary>
    private void OnSourceNavLostMouseCapture(object sender, MouseEventArgs e)
    {
        // 列表换位会重建项容器，偶尔把鼠标捕获弄丢：还按着就继续抓着。
        if (_navPointerDown && Mouse.LeftButton == MouseButtonState.Pressed)
        {
            Dispatcher.BeginInvoke(() =>
            {
                if (_navPointerDown && !SourceNav.IsMouseCaptured)
                {
                    SourceNav.CaptureMouse();
                }
            });
            return;
        }

        // 拖动中被系统抢走捕获（Alt+Tab / 弹窗）：顺序只在内存里改过，
        // 这里也落盘一次，别让这次拖动白做。
        if (_sourceNavDragging)
        {
            AppServices.Instance.Settings.Save();
            Trace.Write("navdrag lost capture, saved");
        }

        _sourceNavDragging = false;
        _sourceNavDragItem = null;
        _navPointerDown = false;
        _navPendingOpenId = null;
        _navSlots = null;
        Cursor = Cursors.Arrow;
        RestoreNavVisual(_navDragVisual);
        _navDragVisual = null;
    }

    /// <summary>把 dragId 挪到 targetId 的位置，两边列表一起刷新。
    /// save 为 true 时顺序立即写回设置（右键菜单路径）；侧栏拖动每跨一格
    /// 只改内存，由松手 / 丢捕获时统一落盘，避免拖动一次写十几次盘。</summary>
    private void MoveSourceOrder(string dragId, string targetId, bool save = false)
    {
        var sources = AppServices.Instance.Settings.Sources;
        var from = sources.FindIndex(s => s.Id == dragId);
        var to = sources.FindIndex(s => s.Id == targetId);
        if (from < 0 || to < 0 || from == to)
        {
            return;
        }

        var before = CaptureNavPositions();
        var item = sources[from];
        sources.RemoveAt(from);
        sources.Insert(to, item);
        Trace.Write("nav order " + string.Join(" | ", sources.Select(x => x.Name)));

        if (save)
        {
            AppServices.Instance.Settings.Save();
        }

        RefreshSourceStatus();
        (ContentFrame.Content as SourcesPage)?.ReloadOrder();
        Dispatcher.BeginInvoke(() =>
        {
            AnimateNavReorder(before);

            // 刷新会重建列表项，拖动中的那一项要重新压暗。
            if (_sourceNavDragging && _sourceNavDragItem is { } dragged)
            {
                _navDragVisual = NavContainer(dragged.Id);
                if (_navDragVisual is not null)
                {
                    _navDragVisual.Opacity = 0.5;
                }
            }
        }, DispatcherPriority.Loaded);
    }

    /// <summary>侧边栏右键：把当前源上移 / 下移一位。</summary>
    private void OnSourceMoveUp(object sender, RoutedEventArgs e) => MoveSourceRelative(sender, -1);

    private void OnSourceMoveDown(object sender, RoutedEventArgs e) => MoveSourceRelative(sender, 1);

    /// <summary>侧边栏右键：置顶 / 置底。</summary>
    private void OnSourceMoveTop(object sender, RoutedEventArgs e) => MoveSourceToEdge(sender, top: true);

    private void OnSourceMoveBottom(object sender, RoutedEventArgs e) => MoveSourceToEdge(sender, top: false);

    private void MoveSourceRelative(object sender, int delta)
    {
        if (sender is not System.Windows.Controls.MenuItem { Tag: string id })
        {
            return;
        }
        var sources = AppServices.Instance.Settings.Sources;
        var index = sources.FindIndex(s => s.Id == id);
        var target = index + delta;
        if (index < 0 || target < 0 || target >= sources.Count)
        {
            return;
        }
        MoveSourceOrder(id, sources[target].Id, save: true);
    }

    private void MoveSourceToEdge(object sender, bool top)
    {
        if (sender is not System.Windows.Controls.MenuItem { Tag: string id })
        {
            return;
        }
        var sources = AppServices.Instance.Settings.Sources;
        if (sources.Count < 2 || sources.All(s => s.Id != id))
        {
            return;
        }
        var target = top ? sources[0].Id : sources[^1].Id;
        if (target != id)
        {
            MoveSourceOrder(id, target, save: true);
        }
    }

    /// <summary>给设置页用：加完本地源直接跳到它的首页。</summary>
    public void OpenSourceById(string id) => OpenSource(id);

    private void OpenSource(string id)
    {
        var settings = AppServices.Instance.Settings;

        // 「全部源」：LastSourceId 写 "all"，首页认它就不做单源过滤，
        // 库/海报/Hero 直接聚合所有已连接的源（核心本来就是跨源的）。
        if (id == ScopeAll)
        {
            if (settings.LastSourceId == ScopeAll && ContentFrame.Content is LibrariesPage allPage)
            {
                allPage.OpenSourceHome(ScopeAll);
                SelectHomeNav();
                RefreshSourceNav(null);
                return;
            }

            settings.LastSourceId = ScopeAll;
            settings.Save();
            Trace.Write("open source id=all");
            // 首页是菜单第一项：高亮落在「首页」上，不是把菜单清空。
            // 服务器项另有自己的高亮（表示当前范围），两者分工不冲突。
            SelectHomeNav();
            ContentFrame.Navigate(CreateLibrariesPage());
            RefreshSourceNav(null);
            return;
        }

        // 已经在看这个源了：也许停在「收藏」或库内网格，回到媒体首页就行。
        if (settings.LastSourceId == id && ContentFrame.Content is LibrariesPage page)
        {
            page.OpenSourceHome(id);
            // 点了已经打开的源：选中态也要补上，别只在鼠标悬停时好看。
            SelectHomeNav();
            RefreshSourceNav(id);
            return;
        }

        settings.LastSourceId = id;
        settings.Save();
        Trace.Write("open source id=" + id);

        // 首页高亮「首页」，服务器列表高亮这个源：前者是「在哪页」，
        // 后者是「哪个源是当前范围」。先换页面再刷新侧栏：
        // RefreshSourceNav 靠当前页是不是源首页来决定高亮。
        SelectHomeNav();
        ContentFrame.Navigate(CreateLibrariesPage());
        // 导航是异步落地的：这里直接点名要高亮哪个源，别等 Content 更新。
        RefreshSourceNav(id);
    }

    internal void OpenLiveSource(LibrariesPage origin, string id)
    {
        if (ContentFrame.Content != origin || AppServices.Instance.Settings.LastSourceId != id) return;
        var live = new CustomLivePage(id);
        void SkipRedirect(object sender, NavigationEventArgs args)
        {
            ContentFrame.Navigated -= SkipRedirect;
            if (args.Content == live && ContentFrame.CanGoBack) ContentFrame.RemoveBackEntry();
        }
        ContentFrame.Navigated += SkipRedirect;
        if (!ContentFrame.Navigate(live)) ContentFrame.Navigated -= SkipRedirect;
        RefreshSourceNav(id);
    }

    /// <summary>把左栏高亮落到「首页」项（不触发导航，页面已经换过了）。</summary>
    private void SelectHomeNav()
    {
        if (Nav?.Items is null)
        {
            return;
        }

        foreach (var item in Nav.Items.OfType<ListBoxItem>())
        {
            if ((item.Tag as string) == "libraries")
            {
                _syncingNav = true;
                Nav.SelectedItem = item;
                _syncingNav = false;
                return;
            }
        }
    }

    private sealed class SourceNavItem : INotifyPropertyChanged
    {
        private bool _ok;
        private bool _pending;

        private ImageSource _iconImage;

        public SourceNavItem(string id, string name, bool ok, bool pending, ImageSource iconImage)
        {
            Id = id;
            Name = name;
            _ok = ok;
            _pending = pending;
            _iconImage = iconImage;
        }

        public string Id { get; }

        public string Name { get; }

        /// <summary>连上了：状态点点亮。逐源回报时只改这一项，不重建列表。</summary>
        public bool Ok
        {
            get => _ok;
            set
            {
                if (_ok == value)
                {
                    return;
                }

                _ok = value;
                PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(Ok)));
            }
        }

        /// <summary>还在建连：状态点用灰色。</summary>
        public bool Pending
        {
            get => _pending;
            set
            {
                if (_pending == value)
                {
                    return;
                }

                _pending = value;
                PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(Pending)));
            }
        }

        /// <summary>侧栏名字左边的服务器图标。</summary>
        public ImageSource IconImage
        {
            get => _iconImage;
            set
            {
                if (ReferenceEquals(_iconImage, value)) return;
                _iconImage = value;
                PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(IconImage)));
            }
        }

        public event PropertyChangedEventHandler? PropertyChanged;
    }

    /// <summary>程序性设置菜单选中（不触发导航）：页面已经由调用方换过了。</summary>
    private bool _syncingNav;

    private void OnNavSelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        // XAML 里第一个项 IsSelected="True"，会在 ContentFrame 构造之前触发一次。
        if (ContentFrame is null)
        {
            return;
        }

        // 代码里补高亮（OpenSource 换完页再点亮「首页」）不该再触发一轮导航。
        if (_syncingNav)
        {
            return;
        }

        if (Nav.SelectedItem is ListBoxItem { Tag: string tag })
        {
            // 离开源首页后，下面服务器列表不该还留着选中态。
            if (tag != "libraries")
            {
                ClearSourceSelection();
            }

            Navigate(tag);
        }
    }

    /// <summary>首页统一从这里创建：挂上「继续观看 ›」跳记录页。</summary>
    private LibrariesPage CreateLibrariesPage()
    {
        var page = new LibrariesPage();
        page.RecordsRequested += () => NavigateTo("records");
        return page;
    }

    private void Navigate(string tag)
    {
        // 已经在源首页了就别重建：重建会让首页把库列表、每个库、海报全再拉一遍。
        if (tag == "libraries" && ContentFrame.Content is LibrariesPage)
        {
            return;
        }

        Trace.Write("nav " + tag);
        Page page = tag switch
        {
            "libraries" => CreateLibrariesPage(),
            "sources" => new SourcesPage(),
            "daily" => new DailyPage(),
            "records" => new RecordsPage(),
            "search" => new SearchPage(),
            "iptv" => new IptvPage(),
            "settings" => new SettingsPage(),
            _ => CreateLibrariesPage(),
        };

        ContentFrame.Navigate(page);
    }

    // ── v3 外壳：导航面板 / 顶栏 ────────────────────────────────────────────
    // 正文左边距跟展开态走：收起 40，展开推挤到 224。开合只认点击
    // （☰ 胶囊展开 / 面板头部 ☰ 收回 / Ctrl+B 切换）。详情页隐藏顶栏浮层，
    // 正文顶到窗口最上。

    /// <summary>全局搜索逐字防抖：输入即搜，但别每个字符打一遍源。</summary>
    private readonly DispatcherTimer _globalSearchTimer = new() { Interval = TimeSpan.FromMilliseconds(300) };

    /// <summary>程序性回填顶栏搜索框（切到搜索页 / 点历史标签）时不触发搜索防抖。</summary>
    private bool _suppressGlobalSearch;

    /// <summary>把查询词回填顶栏搜索框，不触发二次搜索（搜索页自己会跑）。</summary>
    public void SetGlobalSearchText(string text)
    {
        _suppressGlobalSearch = true;
        GlobalSearchBox.Text = text;
        _suppressGlobalSearch = false;
    }

    /// <summary>顶栏源胶囊的跨源范围：正文不传源，核心聚合所有已连接源。</summary>
    public const string ScopeAll = "all";

    /// <summary>镜像跟片的首页：Hero 换帧时把新图映到 rail 玻璃底。</summary>
    private LibrariesPage? _mirrorSource;

    /// <summary>
    /// 当前挂接的沉浸式大图页（顶栏底色滚动感知）：首页 /
    /// 媒体详情实现 ITopBarScrollAware，hero 滚过一大半才显示顶栏
    /// 半透明底色；其它页不挂接，底色照旧常显。
    /// </summary>
    private ITopBarScrollAware? _topBarAware;

    // —— 页面级切换动画（主导航换页 / 进出详情页）——
    // 参数与系统动画开关见 Services/PageTransitions.cs。转场在 Frame 上
    // 拦截：Navigating 里先拆掉进行中的出详情覆盖层，再判断本次导航的
    // 类别。只有出详情一类需要旧页继续动画：换页前记下旧详情页的引用
    // 并抑制它的重载，换页后把它换亲进命中透传的覆盖层 Frame（正文之上、
    // 顶栏底色之下）淡出并向右推回，新页在底下直接显出。覆盖层载体只能是
    // Frame：WPF 强制 Page 的视觉父级为 Window 或 Frame。换亲活体视觉而不是
    // 截位图快照：RenderTargetBitmap 要遍历整棵可视化树并重算背景模糊等
    // 效果，同步渲染会卡住返回动作；换亲不产生额外渲染，旧页的 OnLoaded
    // 已被抑制，数据不会再拉一遍。进详情 / 主导航换页只给进入页做淡入
    // （推入 / 上移），动画作用在正文 Frame 上。转场进行中再次导航先同步
    // 拆覆盖层，动画回调用世代号判失效，连点 / 快速返回按打断处理，不崩溃。

    /// <summary>出详情淡出用的覆盖层容器：必须是 Frame——WPF 强制 Page 的
    /// 视觉父级只能是 Window 或 Frame，放进 Grid 会抛 InvalidOperationException。
    /// 代码动态建挂，平时为 null。</summary>
    private Frame? _transitionOverlay;

    /// <summary>出详情淡出要换亲的旧详情页（Navigating 记引用，换页后挪进覆盖层）。</summary>
    private FrameworkElement? _transitionPendingOutgoing;

    /// <summary>覆盖层沿用的正文旧边距（Navigating 时抓取，旧页按原位置摆）。</summary>
    private Thickness _transitionOutgoingMargin;

    /// <summary>转场世代号：每次导航 / 拆覆盖层自增，旧动画回调见异号即失效。</summary>
    private int _transitionGeneration;

    /// <summary>本次导航是否具备转场条件（有旧页且转场未关闭）。</summary>
    private bool _transitionPendingActive;

    /// <summary>本次导航的旧页是否详情页（进 / 出详情的分类依据）。</summary>
    private bool _transitionOldIsDetail;

    /// <summary>导航栏展开态是否持久化（Settings.RailPinned，字段名沿用：v3.1 起
    /// 语义 = 上次开合结果，不再是「钉住 vs 悬停预览」的钉住）。快捷键 Ctrl+B。</summary>
    private static bool RailPinned
    {
        get => AppServices.Instance.Settings.RailPinned;
        set
        {
            var settings = AppServices.Instance.Settings;
            if (settings.RailPinned == value)
            {
                return;
            }

            settings.RailPinned = value;
            settings.Save();
        }
    }

    /// <summary>按展开态和当前页摆正文 / 顶栏边距（展开推挤 224，收起只剩页边距）。</summary>
    private void ApplyShellLayout()
    {
        if (ContentFrame is null || TopBar is null)
        {
            return;
        }

        // 详情页保留全局顶栏（用户以 mac 截图为准：详情页上源胶囊 / 刷新 /
        // 搜索都在）。媒体详情（SeriesPage / DailyDetailPage）2026-12-11 起
        // 改沉浸式：正文铺到顶栏底下，返回按钮上移进顶栏（TopBackButton）。
        var detail = ContentFrame.Content is SeriesPage or PersonPage or DailyDetailPage;
        TopBar.Visibility = Visibility.Visible;
        // 切页直接摆值（可能正停在开合动画中途，按当前态对齐）；
        // 先把推挤动画的 hold 释放掉，不然 SetValue 会被动画值盖住。
        ReleaseInsetAnimations();
        // 上边距按页走（沉浸式顶栏，对齐 macOS ShellView）：首页正文从窗口顶
        // 开始，Hero 一直铺到顶栏底下；媒体详情同契约（详情页也是沉浸式）。
        // 顶栏浮层压在图上；TopBarBackground
        // 半透明底色在沉浸页改由 hero 滚动感知显隐（滚过一大半
        // 才显，见 OnContentNavigated / SetTopBarBackgroundVisible），
        // 非沉浸页常显。PersonPage 是列表页没有大图，照旧让出顶栏带；
        // 其余页也照旧——macOS 非首页同样垫一条。
        var immersiveTop = ContentFrame.Content
            is LibrariesPage or SeriesPage or DailyDetailPage;
        ContentFrame.Margin = new Thickness(_railExpanded ? 224 : 0, immersiveTop ? 0 : 52, 0, 0);
        // 返回按钮上移进顶栏（macOS DetailPage 也在顶栏区域左上、与胶囊同
        // 一行）：只在两个媒体详情页显示；PersonPage 的返回钮仍跟页标题
        // 排在一起（它没沉浸，顶栏带还在）。语义不变：导航栈回退一步。
        TopBackButton.Visibility = ContentFrame.Content is SeriesPage or DailyDetailPage
            ? Visibility.Visible
            : Visibility.Collapsed;
        // 顶栏 68 = 躲左上 ☰（12+32+余量），与正文左缘不再对齐（正文 0+页面 padding 28）。
        TopBar.Margin = new Thickness(_railExpanded ? 240 : 68, 0, 150, 0);
        // 刷新钮只在媒体库首页出现：详情页不再
        // 显示，含从首页进来的——此前跟着下面 onHome 的规则在首页进来的详情
        // 上也显示，OnTopRefreshClick 的回退栈首页实例同批删掉）。
        RefreshTopButton.Visibility = ContentFrame.Content is LibrariesPage
            ? Visibility.Visible
            : Visibility.Collapsed;

        // 底层页是不是首页（从首页进来的详情也算）：只剩源胶囊一个消费方——
        // 刷新钮已改严格首页不再走这里。源胶囊只在首页出现：每日推荐 / 记录 /
        // 搜索 / 服务器 / 设置都不读当前源（它们是跨源全量），胶囊留在那里显示
        // 的「当前范围」并不生效，用户会以为这些页面也跟着源过滤（2026-12-01
        // 用户报「左栏和顶栏逻辑冲突」）。范围只在它真起作用的地方显示。
        var onHome = detail
            ? _lastNonDetailContent is LibrariesPage
            : ContentFrame.Content is LibrariesPage;
        SourcePillButton.Visibility = onHome ? Visibility.Visible : Visibility.Collapsed;
        UpdateSourcePill();
        // 磨玻璃：正文边距变了（侧栏推挤），截图带跟着对齐重截。
        RequestTopBarGlassCapture();
    }

    private void ReleaseInsetAnimations()
    {
        ContentFrame.BeginAnimation(FrameworkElement.MarginProperty, null);
        TopBar.BeginAnimation(FrameworkElement.MarginProperty, null);
    }

    /// <summary>
    /// 顶栏半透明底色的显隐：沉浸式大图页由 hero 滚动感知驱动
    /// （滚过一大半才显），180ms 透明度淡入淡出；非沉浸页常显，直接摆值。
    /// 底色本身 IsHitTestVisible=False，透明度不影响窗口拖动区。
    /// </summary>
    private void SetTopBarBackgroundVisible(bool visible, bool animate)
    {
        if (TopBarBackground is null)
        {
            return;
        }

        // 先取当前视觉值（可能停在淡入淡出中途）再释放动画：HoldEnd 的动画
        // 一撤，透明度会snap回旧本地值，拿它当新动画起点才不会跳变。
        var current = TopBarBackground.Opacity;
        TopBarBackground.BeginAnimation(UIElement.OpacityProperty, null);
        var target = visible ? 1.0 : 0.0;
        if (!animate || Math.Abs(current - target) < 0.01)
        {
            TopBarBackground.Opacity = target;
        }
        else
        {
            TopBarBackground.BeginAnimation(UIElement.OpacityProperty,
                new DoubleAnimation(current, target, TimeSpan.FromMilliseconds(180))
                {
                    EasingFunction = new SineEase { EasingMode = EasingMode.EaseInOut },
                });
        }

        // 磨玻璃跟着底色的显隐走：显示且沉浸页才开截图定时器，
        // 其余立即停（淡出动画期间玻璃不必再刷）。
        UpdateTopBarGlassState(visible);
    }

    /// <summary>hero 滚动越过阈值（页面事件）：淡入 / 淡出顶栏底色。</summary>
    private void OnTopBarAwareVisibilityChanged(bool visible) =>
        SetTopBarBackgroundVisible(visible, animate: true);

    // —— 顶栏液态玻璃 ——
    //
    // 玻璃只归沉浸页（首页 / 媒体详情）：非沉浸页顶栏退回磨玻璃
    // 改造前的均匀半透明实底（TopBarSolidFill，见 UpdateTopBarGlassState 切层），
    // 本节的截图 / 玻璃机制只在沉浸页生效。
    //
    // 顶栏底色（TopBarBackground）从均匀半透明实底改窗内液态玻璃：顶栏正下方
    // 内容的低清截图喂 LiquidGlass 控件（Controls/LiquidGlass.cs），控件内磨砂
    // 模糊 + HLSL 边缘折射 / 高光 / 暗角 + tint sibling 层。滚动感知的显隐
    // 契约不动，只换材质。截图路线沿用项目既有的窗内捕获
    // （docs/UI-DESIGN.md §6.5-2 / §8.2）：WPF-UI 4.3 没有窗口内 Acrylic 画刷；
    // DWM backdrop 只管整窗、且整窗垫底已决定不再赌系统 backdrop（§8.6）。

    /// <summary>磨玻璃截图降采样倍数：1/4 分辨率对模糊层已够，把每帧渲染
    /// 成本压到最低（测试机 150% 缩放下 52 DIP 的带子只约 20 像素高）。</summary>
    private const int TopBarGlassDownsample = 4;

    /// <summary>磨玻璃兜底刷新间隔：事件驱动（滚动 / 换帧 / 加载完成）为主，
    /// 此定时器仅作保险丝（防信号遗漏导致玻璃停旧帧）。</summary>
    private static readonly TimeSpan TopBarGlassInterval = TimeSpan.FromMilliseconds(500);

    private DispatcherTimer? _topBarGlassTimer;
    private bool _topBarGlassCaptureQueued;

    /// <summary>滚动活动节流：距上次请求 ≥100ms 才真正触发捕获。</summary>
    private DateTime _lastScrollGlassCapture = DateTime.MinValue;

    /// <summary>当前页是否沉浸式（正文从窗口顶起排、顶栏底下有真内容可糊）：
    /// 与 ApplyShellLayout 的 immersiveTop 同口径。</summary>
    private bool IsImmersiveTopPage() =>
        ContentFrame?.Content is LibrariesPage or SeriesPage or DailyDetailPage;

    /// <summary>
    /// 顶栏带两层按页切 + 按「底色显示 × 页面沉浸」启停磨玻璃刷新。
    /// 切层：沉浸页（首页 / 媒体详情，与 IsImmersiveTopPage 同口径、与
    /// ITopBarScrollAware 实现集合一致）显玻璃收旧实底；非沉浸页反过来——
    /// 只显磨玻璃改造前的均匀半透明实底，玻璃整条 Collapsed（陈旧截图位图
    /// 不再透出，定时器也不启，无泄漏）。本方法只在 SetTopBarBackgroundVisible
    /// 里被调，每次导航必达（OnContentNavigated 无条件走），切层与带的显隐
    /// 同一批摆值，同一帧生效不闪。
    /// 刷玻璃：任一不满足立即停（淡出动画期间玻璃不必再刷）。启动后先补截
    /// 一帧，淡入首帧就是新玻璃。
    /// </summary>
    private void UpdateTopBarGlassState(bool barVisible)
    {
        var immersive = IsImmersiveTopPage();
        TopBarSolidFill.Visibility = immersive ? Visibility.Collapsed : Visibility.Visible;
        TopBarGlass.Visibility = immersive ? Visibility.Visible : Visibility.Collapsed;

        if (!(barVisible && immersive))
        {
            _topBarGlassTimer?.Stop();
            return;
        }

        if (_topBarGlassTimer is null)
        {
            _topBarGlassTimer = new DispatcherTimer(DispatcherPriority.Render)
            {
                Interval = TopBarGlassInterval,
            };
            _topBarGlassTimer.Tick += (_, _) => CaptureTopBarGlass();
        }

        _topBarGlassTimer.Start();
        RequestTopBarGlassCapture();
    }

    /// <summary>排一帧磨玻璃截图（合并重复请求，布局完成后执行）。切页、
    /// 侧栏开合、窗口最大化 / 还原都会改变顶栏底下的内容，都从这里走。</summary>
    private void RequestTopBarGlassCapture()
    {
        if (_topBarGlassCaptureQueued)
        {
            return;
        }

        _topBarGlassCaptureQueued = true;
        Dispatcher.BeginInvoke(DispatcherPriority.Loaded, () =>
        {
            _topBarGlassCaptureQueued = false;
            CaptureTopBarGlass();
        });
    }

    /// <summary>滚动活动驱动磨玻璃重截（节流 ≥100ms，避免每帧触发）。</summary>
    private void OnScrollActivityForGlass()
    {
        var now = DateTime.UtcNow;
        if (now - _lastScrollGlassCapture < TimeSpan.FromMilliseconds(100))
            return;

        _lastScrollGlassCapture = now;
        RequestTopBarGlassCapture();
    }

    /// <summary>
    /// 截一帧「顶栏正下方内容」铺到磨玻璃层下：RenderTargetBitmap 按 1/4
    /// 分辨率渲染 ContentFrame 的顶栏高度条带，位图喂 LiquidGlass 控件、
    /// 控件内做磨砂模糊。截图带对齐正文左上角：侧栏展开时正文推挤到 224，
    /// 玻璃带跟着走（glass.Margin = frame.Margin）。
    /// </summary>
    private void CaptureTopBarGlass()
    {
        var bar = TopBarBackground;
        var glass = TopBarGlass;
        if (bar is null || glass is null)
        {
            return;
        }

        if (!IsVisible || WindowState == WindowState.Minimized || !IsImmersiveTopPage())
        {
            return;
        }

        var frame = ContentFrame;
        if (frame is null || frame.ActualWidth <= 0 || bar.ActualHeight <= 0)
        {
            return;
        }

        // 截图带对齐正文（侧栏展开时正文左边距 224）。
        glass.Margin = frame.Margin;

        var dpi = VisualTreeHelper.GetDpi(frame);
        var scale = dpi.DpiScaleX / TopBarGlassDownsample;
        var width = (int)Math.Ceiling(frame.ActualWidth * scale);
        var height = (int)Math.Ceiling(bar.ActualHeight * scale);
        if (width <= 0 || height <= 0)
        {
            return;
        }

        try
        {
            // 不对 ContentFrame 设 clip：捕获带本就在 RTB 位图界内，Render 的
            // 代价是整棵可视化树遍历，与 clip / 位图界无关（实测设 clip 不降本），
            // 单次捕获代价随树规模上升的问题靠捕获降频缓解。
            var bitmap = new RenderTargetBitmap(width, height, 96 * scale, 96 * scale,
                PixelFormats.Pbgra32);
            bitmap.Render(frame);
            glass.GlassBitmap = bitmap;
        }
        catch (Exception ex)
        {
            // 磨玻璃是装饰层：截图失败留上一帧和 tint，不影响主流程。
            Trace.Write("top bar glass capture failed: " + ex.Message);
        }
    }

    /// <summary>
    /// --scroll-burst &lt;dir&gt; 自检（白线排查 / 修后复验同一条路径）：
    /// 先滚回顶（顶栏带淡出、磨玻璃停刷），再向下滚穿越阈值（带淡入、磨玻璃
    /// 开始刷）；每步整窗 RTB 截一帧，并把滚动偏移 / 带透明度 / DPI / 磨玻璃
    /// 位图尺寸追加进 burst.log，帧与几何可对照定位（白线在第几行、带底缘
    /// 在 capture 的哪一行、淡入中途长什么样）。
    /// </summary>
    /// <summary>连拍前把主窗口抢回前台：screen-* 是窗口
    /// 矩形的桌面 BitBlt，别的窗口（Explorer 等）盖在上面就抓成遮挡者；前台锁
    /// 首试常失败，重试几次（同 FocusPathForShotAsync 的处理）。</summary>
    private async Task EnsureForegroundForShotAsync()
    {
        Activate();
        var hwnd = new WindowInteropHelper(this).Handle;
        var foreground = SetForegroundWindow(hwnd);
        for (var retry = 0; !foreground && retry < 5; retry++)
        {
            await Task.Delay(200);
            foreground = SetForegroundWindow(hwnd);
        }

        Trace.Write($"burst foreground={foreground} active={IsActive}");
    }

    private async Task BurstScrollShootAsync(ScrollViewer scroll, double hero, string dir)
    {
        Directory.CreateDirectory(dir);
        await EnsureForegroundForShotAsync();
        var log = Path.Combine(dir, "burst.log");
        File.WriteAllText(log, string.Empty);

        var dpi = VisualTreeHelper.GetDpi(this);
        File.AppendAllText(log,
            $"dpi={dpi.DpiScaleX:F2} window={ActualWidth:F1}x{ActualHeight:F1} " +
            $"barH={TopBarBackground.ActualHeight:F1} heroH={hero:F1} " +
            $"threshold={hero * TopBarScrollBand.ThresholdRatio:F1}" +
            Environment.NewLine);

        var frame = 0;
        async Task ShootAsync(string phase, double offset)
        {
            scroll.ScrollToVerticalOffset(offset);
            await Task.Delay(70);
            var name = $"{phase}-{frame:D4}.png";
            UiCapture.Save(this, Path.Combine(dir, name));
            // 真机视角一帧：桌面 BitBlt（含 DWM 合成与物理像素缩放），
            // 实际看到的白线若在合成层，RTB logical 截图看不到，靠这帧抓。
            UiCapture.SaveScreen(this, Path.Combine(dir, $"screen-{name}"));
            File.AppendAllText(log,
                $"{name} phase={phase} offset={scroll.VerticalOffset:F1} " +
                $"opacity={TopBarBackground.Opacity:F3} " +
                $"bitmap={(TopBarGlass.GlassBitmap is BitmapSource b
                    ? b.PixelWidth + "x" + b.PixelHeight
                    : "null")}" +
                Environment.NewLine);
            frame++;
        }

        // 滚回顶：带淡出（玻璃停刷），连拍淡出过程。
        for (var o = scroll.VerticalOffset; o > 0; o -= 120)
        {
            await ShootAsync("up", Math.Max(0, o));
        }

        // 向下滚穿越阈值：带淡入 + 磨玻璃开始刷，连拍淡入过程与带显后多位置。
        var down = hero + 600;
        for (var o = 0.0; o <= down; o += 90)
        {
            await ShootAsync("down", o);
        }
    }

    /// <summary>磨砂半径：读色板键 TopBarGlassBlurRadius（深浅两本各一档，
    /// 换外观整本被换掉时由 ThemeService.Changed 重取）。键缺失兜底 40。</summary>
    private void ApplyTopBarGlassFrostRadius()
    {
        TopBarGlass.FrostRadius = Application.Current.TryFindResource("TopBarGlassBlurRadius") is double r
            ? r
            : 40;
    }

    private bool _railExpanded;

    /// <summary>最近一次非详情页的实例（源胶囊在详情页判断底层页是不是首页用；
    /// 刷新钮已改严格首页、不再消费它，见 ApplyShellLayout）。</summary>
    private object? _lastNonDetailContent;

    /// <summary>展开 / 收起动画：面板滑入 + 正文推挤走同一条三点曲线
    /// （72% 处过冲、回稳，近似 mac 的 cubic-bezier(.34,1.28,.5,1)）。</summary>
    private static readonly Duration RailAnim = new(TimeSpan.FromMilliseconds(420));

    private void SetRailExpanded(bool expanded)
    {
        if (RailPanel is null || expanded == _railExpanded)
        {
            return;
        }

        _railExpanded = expanded;
        RailPinned = expanded;

        // 展开时胶囊淡掉（面板头部自带品牌区）；收起淡回。
        // 淡的是整块 NavPillHost：红点不能留在展开态里（面板底部已有「可更新 vX」）。
        NavPillHost.BeginAnimation(UIElement.OpacityProperty,
            new DoubleAnimation(expanded ? 0 : 1, TimeSpan.FromMilliseconds(180)));
        NavPillHost.IsHitTestVisible = !expanded;

        if (ContentFrame is not null && TopBar is not null)
        {
            AnimateLeftPush(ContentFrame, expanded ? 224 : 0);
            AnimateLeftPush(TopBar, expanded ? 240 : 68);
        }

        if (!expanded)
        {
            // 收回：滑出后再藏（收起也要有动画，不是瞬间消失）。
            var outAnim = new DoubleAnimationUsingKeyFrames();
            outAnim.KeyFrames.Add(new LinearDoubleKeyFrame(RailPanelShift.X, KeyTime.FromPercent(0)));
            outAnim.KeyFrames.Add(new LinearDoubleKeyFrame(-224, KeyTime.FromPercent(1)));
            outAnim.Duration = new Duration(TimeSpan.FromMilliseconds(220));
            outAnim.Completed += (_, _) => RailPanel.Visibility = Visibility.Collapsed;
            RailPanelShift.BeginAnimation(TranslateTransform.XProperty, outAnim);
            // 磨玻璃：正文推挤回 0，截图带重新对齐（动画中由
            // 截图定时器自愈，这里补一帧即时的）。
            RequestTopBarGlassCapture();
            return;
        }

        RailPanel.Visibility = Visibility.Visible;
        var inAnim = new DoubleAnimationUsingKeyFrames { Duration = RailAnim };
        inAnim.KeyFrames.Add(new LinearDoubleKeyFrame(-224, KeyTime.FromPercent(0)));
        inAnim.KeyFrames.Add(new LinearDoubleKeyFrame(8, KeyTime.FromPercent(0.72)));
        inAnim.KeyFrames.Add(new LinearDoubleKeyFrame(0, KeyTime.FromPercent(1)));
        RailPanelShift.BeginAnimation(TranslateTransform.XProperty, inAnim);
        // 磨玻璃：正文推挤到 224，截图带重新对齐。
        RequestTopBarGlassCapture();
    }

    /// <summary>推挤正文 / 顶栏左边距：和面板同一条三点曲线（过冲 8px 回稳）。</summary>
    private static void AnimateLeftPush(FrameworkElement el, double to)
    {
        var cur = el.Margin;
        var mid = to + (to >= cur.Left ? 8 : -8);
        var anim = new ThicknessAnimationUsingKeyFrames { Duration = RailAnim };
        anim.KeyFrames.Add(new LinearThicknessKeyFrame(cur, KeyTime.FromPercent(0)));
        anim.KeyFrames.Add(new LinearThicknessKeyFrame(
            new Thickness(mid, cur.Top, cur.Right, cur.Bottom), KeyTime.FromPercent(0.72)));
        anim.KeyFrames.Add(new LinearThicknessKeyFrame(
            new Thickness(to, cur.Top, cur.Right, cur.Bottom), KeyTime.FromPercent(1)));
        el.BeginAnimation(FrameworkElement.MarginProperty, anim);
    }

    /// <summary>☰ 胶囊（收起态唯一的导航入口）：点一下展开，状态写回设置。</summary>
    private void OnNavPillClick(object sender, RoutedEventArgs e)
    {
        SetRailExpanded(true);
    }

    /// <summary>面板头部 ☰（展开态的鼠标收回入口）：点一下收起。</summary>
    private void OnRailCollapseClick(object sender, RoutedEventArgs e)
    {
        SetRailExpanded(false);
    }

    private void OnShellPreviewKeyDown(object sender, KeyEventArgs e)
    {
        // Ctrl+B 为主：Ctrl+. 被微软拼音全局占用为中英文标点切换，中文
        // 输入法环境下按键到不了应用，只作英文键盘的兼容通道保留。
        if (Keyboard.Modifiers.HasFlag(ModifierKeys.Control)
            && (e.Key == Key.B || e.Key == Key.OemPeriod))
        {
            SetRailExpanded(!_railExpanded);
            e.Handled = true;
        }
    }

    private void OnContentNavigated(object sender, NavigationEventArgs e)
    {
        // 记下最近一次非详情页：源胶囊靠它在详情页判断底层页是不是首页
        // （详情盖在搜索 / 记录页上时胶囊不显示）。
        if (ContentFrame.Content is not (SeriesPage or PersonPage or DailyDetailPage))
        {
            _lastNonDetailContent = ContentFrame.Content;
        }
        ApplyShellLayout();
        // 菜单高亮跟当前页对齐：从源胶囊 / 详情页返回 / 设置页跳转回来时，
        // 高亮不能还停在上一页。首页上「首页」和服务器项同时亮（两个维度）。
        SyncNavHighlight();
        if (ContentFrame.Content is LibrariesPage)
        {
            RefreshSourceNav();
        }
        else if (ContentFrame.Content is not (SeriesPage or PersonPage or DailyDetailPage))
        {
            // 非首页、非详情：服务器列表不该还留着选中态。
            ClearSourceSelection();
        }

        // 搜索页的查询词只有一个来源：顶栏搜索框。切回搜索页时把落盘的词
        // 填回框里（页面 OnLoaded 自己会搜一次，这里别再触发一轮）。
        if (e.Content is SearchPage)
        {
            SetGlobalSearchText(AppServices.Instance.Settings.SearchKeyword ?? "");
        }

        // 顶栏底色滚动感知：沉浸式大图页（首页 / 媒体详情）的
        // hero 滚动驱动 TopBarBackground 显隐；其它页不挂接、底色常显。
        // 切页先摘旧页再挂新页，并拉一次当前状态直接摆值（不播动画）——
        // 首页 KeepAlive 复用实例，GoBack 回来时滚动偏移可能还在。
        var aware = e.Content as ITopBarScrollAware;
        if (!ReferenceEquals(_topBarAware, aware))
        {
            if (_topBarAware is not null)
            {
                _topBarAware.TopBarBackgroundVisibilityChanged -= OnTopBarAwareVisibilityChanged;
                _topBarAware.ScrollActivity -= OnScrollActivityForGlass;
            }

            _topBarAware = aware;
            if (aware is not null)
            {
                aware.TopBarBackgroundVisibilityChanged += OnTopBarAwareVisibilityChanged;
                aware.ScrollActivity += OnScrollActivityForGlass;
            }
        }

        SetTopBarBackgroundVisible(aware?.SyncTopBarBackgroundState() ?? true, animate: false);

        // rail 镜像只跟当前首页实例要帧；离开首页保留最后一帧。
        var page = e.Content as LibrariesPage;
        if (!ReferenceEquals(_mirrorSource, page))
        {
            if (_mirrorSource is not null)
            {
                _mirrorSource.HeroBackdropChanged -= OnHeroBackdrop;
                _mirrorSource.BrowseContentChanged -= OnBrowseContentChanged;
            }

            _mirrorSource = page;
            if (page is not null)
            {
                page.HeroBackdropChanged += OnHeroBackdrop;
                page.BrowseContentChanged += OnBrowseContentChanged;
                ApplyRailMirror(page.CurrentHeroBackdrop);
                AmbientTint.Apply(page.CurrentHeroBackdrop);
            }
            // 其他页面一律保留最近一次首页 Hero 的氛围底——mac 的整页
            // 渐变在所有页面一直在（用户 2026-12-01「其他页面也应该保持
            // 氛围，而不是只有详情页」）。首页 Hero 为空时由 LibrariesPage
            // 侧 Apply(null) 兜底。
        }

        // 换页完成后套页面级切换动画（转场关闭 / 无旧页时内部直接返回）。
        ApplyContentTransition();
    }

    /// <summary>
    /// 换页提交前：先同步拆掉进行中的出详情覆盖层（上一次转场可能还没
    /// 淡完），再判断本次导航的类别。只有出详情（旧页是详情页且本次是
    /// 回退）需要旧页继续动画：记下旧页引用、正文旧边距，并抑制它的重载
    /// （换亲会重新触发 Loaded，而数据早已就绪），换页后把它按原位置挪进
    /// 覆盖层淡出。转场关闭 / 无旧页时只拆覆盖层，不准备任何转场。
    /// </summary>
    private void OnContentNavigating(object sender, System.Windows.Navigation.NavigatingCancelEventArgs e)
    {
        AbortPageTransition();
        _transitionPendingOutgoing = null;
        _transitionPendingActive = false;
        _transitionOldIsDetail = false;

        var old = ContentFrame.Content as FrameworkElement;
        if (old is null || !PageTransitions.AnimationsEnabled)
        {
            return;
        }

        _transitionPendingActive = true;
        _transitionOldIsDetail = IsDetailPage(old);
        _transitionOutgoingMargin = ContentFrame.Margin;
        if (_transitionOldIsDetail && e.NavigationMode == NavigationMode.Back)
        {
            _transitionPendingOutgoing = old;
            SuppressDetailReload(old);
        }
    }

    /// <summary>
    /// 换页后按类别套转场：
    /// - 出详情（Navigating 里已记下旧页引用）：旧页换亲进命中透传的覆盖层，
    ///   淡出并向右推回（进详情方向的反向），新页在底下直接显出；
    /// - 进详情（旧页非详情、新页是详情页）：正文从右侧（前进方向）轻推入；
    /// - 其余换页（主导航换页等）：正文纯淡入，轻微上移。
    /// 转场关闭 / 首次导航 / 无新页时不播动画。
    /// </summary>
    private void ApplyContentTransition()
    {
        var incoming = ContentFrame.Content as FrameworkElement;
        var outgoing = _transitionPendingOutgoing;
        _transitionPendingOutgoing = null;
        if (incoming is null || !_transitionPendingActive)
        {
            return;
        }

        if (outgoing is not null)
        {
            AnimateOutgoingDetail(outgoing);
        }
        else if (!_transitionOldIsDetail && IsDetailPage(incoming))
        {
            AnimateIncoming(pushIn: true);
        }
        else
        {
            AnimateIncoming(pushIn: false);
        }
    }

    private static bool IsDetailPage(object content) =>
        content is SeriesPage or PersonPage or DailyDetailPage;

    /// <summary>
    /// 换亲前置抑制标志：换亲会重新触发页面的 OnLoaded，而页面数据早已
    /// 就绪，各详情页的 OnLoaded 见到标志就跳过这次多余的重载（见各页
    /// SuppressReload）。标志只对本次换亲的实例生效，实例随导航丢弃。
    /// </summary>
    private static void SuppressDetailReload(FrameworkElement page)
    {
        switch (page)
        {
            case SeriesPage series:
                series.SuppressReload = true;
                break;
            case PersonPage person:
                person.SuppressReload = true;
                break;
            case DailyDetailPage daily:
                daily.SuppressReload = true;
                break;
        }
    }

    /// <summary>
    /// 进入页动画，两种模式：
    /// - pushIn（进详情）：从右侧前进方向轻推入，只位移、不淡入。详情是沉浸
    ///   深色页，此刻旧页已被移出正文、底下没有页面承接，淡入会整片透出窗口
    ///   亮底色，与深色详情强对比会闪一下；推入位移全程不透明、不露底色，顺滑。
    /// - 主导航换页：纯淡入加轻微上移。那些页背景与窗口底色接近，淡入透出不明显。
    /// 先清残留动画、摆好起点再动；结束后落回常态并撤掉临时变换，不遮住后续的
    /// 直摆值。转场世代号变了说明已被下一次导航打断，什么都不碰。
    /// </summary>
    private void AnimateIncoming(bool pushIn)
    {
        var generation = ++_transitionGeneration;
        var frame = ContentFrame;
        var originalTransform = frame.RenderTransform;
        var fade = !pushIn;

        frame.BeginAnimation(UIElement.OpacityProperty, null);
        var transform = new TranslateTransform
        {
            X = pushIn ? PageTransitions.SlideDip : 0,
            Y = pushIn ? 0 : PageTransitions.RiseDip,
        };
        frame.RenderTransform = transform;
        // 主导航从 0 淡入；进详情保持不透明（显式摆 1，防止上一次被打断的
        // 转场残留 0 让整页透明、露出底色）。
        frame.Opacity = fade ? 0 : 1;

        Trace.Write(pushIn ? "transition detail-in" : "transition page-in");

        var duration = TimeSpan.FromMilliseconds(PageTransitions.DurationMs);
        var ease = PageTransitions.CreateEase();

        if (fade)
        {
            frame.BeginAnimation(UIElement.OpacityProperty,
                new DoubleAnimation(1, duration) { EasingFunction = ease });
        }

        // 收尾回调同时挂在水平、垂直位移上（幂等，谁先完成谁干活）：结束后落回
        // 常态、撤掉临时变换；世代号变了说明已被打断，什么都不碰。两种模式各自
        // 只有一个轴有实际位移，挂两个保证收尾必然触发。
        EventHandler cleanup = (_, _) =>
        {
            if (generation != _transitionGeneration)
            {
                return;
            }

            if (fade)
            {
                frame.BeginAnimation(UIElement.OpacityProperty, null);
                frame.Opacity = 1;
            }

            frame.RenderTransform = originalTransform;
        };

        var slide = new DoubleAnimation(0, duration) { EasingFunction = ease };
        slide.Completed += cleanup;
        transform.BeginAnimation(TranslateTransform.XProperty, slide);

        var rise = new DoubleAnimation(0, duration) { EasingFunction = ease };
        rise.Completed += cleanup;
        transform.BeginAnimation(TranslateTransform.YProperty, rise);
    }

    /// <summary>
    /// 出详情动画：新页已在正文底下显出，把旧详情页按原正文边距换亲进命中
    /// 透传的覆盖层 Frame（正文之上、顶栏底色之下），淡出并向右推回，结束后拆掉
    /// 覆盖层。覆盖层不吃输入，转场期间用户可继续操作新页；期间再次导航
    /// 由下一次 Navigating 同步拆掉。
    /// 换亲活体视觉而不是截位图快照：整页 RenderTargetBitmap 要遍历整棵
    /// 可视化树并重算背景模糊等效果，同步渲染会卡住返回动作；换亲不产生
    /// 额外渲染，旧页的 OnLoaded 已被抑制，数据不会再拉一遍。
    /// </summary>
    private void AnimateOutgoingDetail(FrameworkElement outgoing)
    {
        if (Content is not Grid root)
        {
            return;
        }

        var generation = ++_transitionGeneration;
        // 覆盖层载体必须是 Frame：WPF 强制 Page 的视觉父级只能是 Window 或
        // Frame，放进 Grid 会立刻抛 InvalidOperationException（见字段区注释）。
        // Frame 与正文 ContentFrame 同在根 Grid 单格叠加，沿用正文旧边距即可
        // 对齐位置；NavigationUIVisibility=Hidden 与正文同口径藏掉导航按钮。
        var overlay = new Frame
        {
            IsHitTestVisible = false,
            Margin = _transitionOutgoingMargin,
            NavigationUIVisibility = NavigationUIVisibility.Hidden,
            Background = null,
        };
        Panel.SetZIndex(overlay, 10);
        root.Children.Add(overlay);
        overlay.Content = outgoing;
        _transitionOverlay = overlay;

        Trace.Write("transition detail-out");

        var duration = TimeSpan.FromMilliseconds(PageTransitions.DurationMs);
        var ease = PageTransitions.CreateEase();
        var transform = new TranslateTransform();
        outgoing.RenderTransform = transform;
        var opacity = new DoubleAnimation(0, duration) { EasingFunction = ease };
        opacity.Completed += (_, _) =>
        {
            if (generation != _transitionGeneration)
            {
                return;
            }

            RemoveTransitionOverlay();
        };
        outgoing.BeginAnimation(UIElement.OpacityProperty, opacity);
        transform.BeginAnimation(TranslateTransform.XProperty,
            new DoubleAnimation(PageTransitions.SlideDip, duration) { EasingFunction = ease });
    }

    /// <summary>拆掉出详情覆盖层：快照随覆盖层一起丢弃。</summary>
    private void RemoveTransitionOverlay()
    {
        if (_transitionOverlay is null)
        {
            return;
        }

        var overlay = _transitionOverlay;
        _transitionOverlay = null;
        overlay.Content = null;
        if (Content is Grid root)
        {
            root.Children.Remove(overlay);
        }
    }

    /// <summary>
    /// 打断语义：任何新导航提交前都先走这里——进行中的出详情覆盖层同步
    /// 拆掉，世代号自增让未完成的动画回调全部失效。连点 / 快速返回按打断
    /// 处理，不排队不崩溃。
    /// </summary>
    private void AbortPageTransition()
    {
        _transitionGeneration++;
        RemoveTransitionOverlay();
    }

    private void OnHeroBackdrop(System.Windows.Media.Imaging.BitmapSource? bitmap) =>
        Dispatcher.BeginInvoke(() =>
        {
            ApplyRailMirror(bitmap);
            AmbientTint.Apply(bitmap);
            RequestTopBarGlassCapture();
        });

    /// <summary>库内海报批次加载完成：驱动磨玻璃补截。</summary>
    private void OnBrowseContentChanged() => RequestTopBarGlassCapture();

    /// <summary>rail 镜像玻璃换帧；图没下来（null）留着上一张。</summary>
    private void ApplyRailMirror(System.Windows.Media.Imaging.BitmapSource? bitmap)
    {
        if (bitmap is not null)
        {
            RailMirror.Source = bitmap;
            RailMirrorHost.Visibility = Visibility.Visible;
        }
    }

    // —— 顶栏：源胶囊 / 刷新 / 全局搜索 ——

    private void OnSourcePillClick(object sender, RoutedEventArgs e)
    {
        // 弹层和浮出面板的服务器列表用同一份数据（含状态点）。
        SourcePopupList.ItemsSource = SourceNav.ItemsSource;
        SourcePopupDrill.Visibility = Visibility.Collapsed;
        SourcePopupRoot.Visibility = Visibility.Visible;
        SourcePopup.IsOpen = true;
    }

    private async void OnSourcePopupItemClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: string id })
        {
            return;
        }

        var source = AppServices.Instance.Settings.Sources.FirstOrDefault(s => s.Id == id);
        if (source is { Kind: "p115" or "quark" })
        {
            await ShowSourceDrillAsync(source);
            return;
        }

        SourcePopup.IsOpen = false;
        OpenSource(id);
    }

    /// <summary>网盘来源先下钻到账号 / 库 / 快捷目录，避免来源入口直接落到管理工作台。</summary>
    private async Task ShowSourceDrillAsync(SourceConfig source)
    {
        SourcePopupDrill.Children.Clear();
        SourcePopupRoot.Visibility = Visibility.Collapsed;
        SourcePopupDrill.Visibility = Visibility.Visible;

        System.Windows.Controls.Button Row(string glyph, string label, string? hint = null)
        {
            var panel = new StackPanel { Orientation = Orientation.Horizontal };
            panel.Children.Add(new System.Windows.Controls.TextBlock
            {
                Text = glyph, FontFamily = (FontFamily)FindResource("IconFont"), FontSize = 14,
                Width = 20, TextAlignment = TextAlignment.Center, VerticalAlignment = VerticalAlignment.Center,
                Foreground = (Brush)FindResource("MutedBrush"),
            });
            var texts = new StackPanel { Margin = new Thickness(8, 0, 0, 0) };
            texts.Children.Add(new System.Windows.Controls.TextBlock
            {
                Text = label, FontSize = 13.5, Foreground = (Brush)FindResource("TextBrush"),
                TextTrimming = TextTrimming.CharacterEllipsis, ToolTip = label,
            });
            if (!string.IsNullOrWhiteSpace(hint))
                texts.Children.Add(new System.Windows.Controls.TextBlock
                {
                    Text = hint, FontSize = 11, Foreground = (Brush)FindResource("FaintBrush"),
                    TextTrimming = TextTrimming.CharacterEllipsis,
                });
            panel.Children.Add(texts);
            var button = new System.Windows.Controls.Button
            {
                Content = panel,
                HorizontalContentAlignment = HorizontalAlignment.Stretch,
                Padding = new Thickness(10, 6, 10, 6),
                Style = (Style)FindResource("PopupRowButton"),
            };
            return button;
        }

        AddDrillRow("返回全部来源", "\uE72B", () =>
        {
            SourcePopupDrill.Visibility = Visibility.Collapsed;
            SourcePopupRoot.Visibility = Visibility.Visible;
        });
        AddDrillRow(source.Name + " · 整个账号", "\uE774", () =>
        {
            SourcePopup.IsOpen = false;
            OpenCloudDestination(source.Id, null, null);
        });

        try
        {
            var (libraries, shortcuts) = await ScopeCatalog.CloudEntriesAsync(source.Id);
            foreach (var library in libraries)
            {
                var id = library.LibraryId.StartsWith("catalog:", StringComparison.Ordinal) &&
                         long.TryParse(library.LibraryId["catalog:".Length..], out var number)
                    ? number : 0;
                if (id <= 0) continue;
                var journal = library.Title;
                var button = Row("\uE8B7", journal, "媒体库");
                var title = journal;
                button.Click += (_, _) =>
                {
                    SourcePopup.IsOpen = false;
                    OpenCloudDestination(source.Id, id, null, title);
                };
                SourcePopupDrill.Children.Add(button);
            }
            foreach (var shortcut in shortcuts)
            {
                var node = shortcut.Node;
                var button = Row("\uE8B7", shortcut.Title, "快捷文件夹");
                button.Click += (_, _) =>
                {
                    SourcePopup.IsOpen = false;
                    OpenCloudDestination(source.Id, null, node);
                };
                SourcePopupDrill.Children.Add(button);
            }
            if (libraries.Count == 0 && shortcuts.Count == 0)
            {
                SourcePopupDrill.Children.Add(new System.Windows.Controls.TextBlock
                {
                    Text = "还没有媒体库或快捷文件夹", FontSize = 12.5,
                    Foreground = (Brush)FindResource("FaintBrush"), Margin = new Thickness(10, 6, 10, 6),
                });
            }
        }
        catch (Exception ex)
        {
            Trace.Write("source drill failed: " + ex.Message);
            SourcePopupDrill.Children.Add(new System.Windows.Controls.TextBlock
            {
                Text = "暂时无法读取账号目录，仍可进入账号首页", FontSize = 12.5,
                Foreground = (Brush)FindResource("FaintBrush"), Margin = new Thickness(10, 6, 10, 6),
            });
        }

        void AddDrillRow(string label, string glyph, Action click)
        {
            var button = Row(glyph, label);
            button.Click += (_, _) => click();
            SourcePopupDrill.Children.Add(button);
        }
    }

    private void OpenCloudDestination(string sourceId, long? libraryId, JsonElement? node, string? libraryTitle = null)
    {
        var settings = AppServices.Instance.Settings;
        settings.LastSourceId = sourceId;
        settings.Save();
        SelectHomeNav();
        if (ContentFrame.Content is not LibrariesPage page)
        {
            ContentFrame.Navigate(CreateLibrariesPage());
            if (ContentFrame.Content is not LibrariesPage created) return;
            page = created;
        }
        RefreshSourceNav(sourceId);
        if (libraryId is long id)
            page.OpenCatalogLibraryFromNav(sourceId, id, libraryTitle);
        else if (node is JsonElement shortcut)
            page.OpenCloudNodeFromNav(sourceId, shortcut);
        else
            page.OpenCatalogSourceHome(sourceId);
    }

    /// <summary>顶栏胶囊的文字和状态点：跟着 LastSourceId 走，与服务器列表同源。</summary>
    private void UpdateSourcePill()
    {
        if (SourcePillText is null)
        {
            return;
        }

        var services = AppServices.Instance;
        var source = services.Settings.Sources.FirstOrDefault(s => s.Id == services.Settings.LastSourceId);
        if (services.Settings.LastSourceId == ScopeAll)
        {
            SourcePillText.Text = "全部源";
            SourcePillDot.Fill = services.Connections.Any(c => c.Ok)
                ? FindBrush("SuccessBrush")
                : FindBrush("FaintBrush");
            return;
        }

        if (source is null)
        {
            SourcePillText.Text = services.Settings.Sources.Count > 0 ? "媒体源" : "未添加源";
            SourcePillDot.Fill = FindBrush("FaintBrush");
            return;
        }

        SourcePillText.Text = source.Name;
        var connection = services.Connections.FirstOrDefault(c => c.Id == source.Id);
        SourcePillDot.Fill = connection switch
        {
            { Ok: true } => FindBrush("SuccessBrush"),
            { Connecting: true } => FindBrush("FaintBrush"),
            null => FindBrush("FaintBrush"),
            _ => FindBrush("DangerBrush"),
        };
    }

    private static Brush FindBrush(string key) =>
        Application.Current.TryFindResource(key) as Brush ?? Brushes.Gray;

    private void OnTopRefreshClick(object sender, RoutedEventArgs e)
    {
        // 刷新钮只在底层页是首页时显示（ApplyShellLayout 严格判 LibrariesPage），
        // 折叠的按钮命中不了，这里直接取当前首页实例换一批推荐；null 条件只是
        // 防御（导航提交与可见性更新之间的瞬间点进来也不动作）。
        var home = ContentFrame.Content as LibrariesPage;
        home?.RefreshHome();
    }

    /// <summary>顶栏返回按钮（仅媒体详情页显示）：导航栈回退一步，和页内
    /// 旧返回钮 / Esc 同一口径（CanGoBack 为 false 时不动作，例如巡检
    /// --series 直达详情没有上一页）。</summary>
    private void OnTopBackClick(object sender, RoutedEventArgs e)
    {
        if (ContentFrame.NavigationService?.CanGoBack == true)
        {
            ContentFrame.NavigationService.GoBack();
        }
    }

    private void OnGlobalSearchChanged(object sender, TextChangedEventArgs e)
    {
        if (_suppressGlobalSearch)
        {
            return;
        }
        // 和搜索页共用 SearchKeyword：词先进设置对象，页面落地时自己读。
        AppServices.Instance.Settings.SearchKeyword = GlobalSearchBox.Text.Trim();
        _globalSearchTimer.Stop();
        _globalSearchTimer.Start();
    }

    private void OnGlobalSearchDebounceTick(object? sender, EventArgs e)
    {
        _globalSearchTimer.Stop();
        var query = GlobalSearchBox.Text;
        if (ContentFrame.Content is SearchPage page)
        {
            page.ApplyExternalQuery(query);
        }
        else if (!string.IsNullOrWhiteSpace(query))
        {
            SelectNav("search");
        }
    }

    // ── 无标题栏窗口 ────────────────────────────────────────────────────────
    // 没有标题栏：内容从窗口最顶上开始，右上角只浮三个
    // 自绘按钮（最小化 / 最大化 / 关闭）。拖动和双击缩放落在顶栏 52 整条上，
    // 和源胶囊 / ☰ 胶囊同一行高，跟系统标题栏的手感一致。

    private const double CaptionDragHeight = 52;

    /// <summary>
    /// 无标题栏靠 WindowChrome：把整块客户区铺满窗口，系统只留 4px 的缩放边。
    /// 这里自己设一遍、不调用 base —— WPF-UI 的实现带 DWM 合成检查，在没有
    /// 桌面合成的会话里会跳过，窗口就退回系统标题栏。
    /// </summary>
    protected override void SetWindowChrome()
    {
        try
        {
            WindowChrome.SetWindowChrome(this, new WindowChrome
            {
                CaptionHeight = 0,
                CornerRadius = default,
                GlassFrameThickness = new Thickness(0.00001),
                ResizeBorderThickness = ResizeMode == ResizeMode.NoResize
                    ? default
                    : new Thickness(4),
                UseAeroCaptionButtons = false,
            });
        }
        catch (COMException)
        {
            // 和 WPF-UI 一致：设不上就算了，至少页面还能用。
        }
    }

    private void OnWindowMouseDown(object sender, MouseButtonEventArgs e)
    {
        if (e.ChangedButton != MouseButton.Left)
        {
            return;
        }

        // 只有窗口最上面一条当标题栏；页面里的点击照常往下走。
        if (e.GetPosition(this).Y > CaptionDragHeight)
        {
            return;
        }

        // 按钮、输入框这些自己处理点击，别被拖动吃掉。
        if (IsInteractive(e.OriginalSource as DependencyObject))
        {
            return;
        }

        if (e.ClickCount == 2)
        {
            ToggleMaximize();
            return;
        }

        if (WindowState == WindowState.Maximized)
        {
            RestoreFromDrag(e);
        }

        try
        {
            DragMove();
        }
        catch (InvalidOperationException)
        {
            // 鼠标已经抬起（快速点击）时 DragMove 会抛，忽略即可。
        }
    }

    /// <summary>最大化状态下拖标题栏：先还原，并让光标留在标题栏上的相对位置。</summary>
    private void RestoreFromDrag(MouseButtonEventArgs e)
    {
        var ratio = e.GetPosition(this).X / Math.Max(1, ActualWidth);
        var restoreWidth = RestoreBounds.Width;
        var dpi = VisualTreeHelper.GetDpi(this).DpiScaleX;
        var screen = PointToScreen(e.GetPosition(this));

        WindowState = WindowState.Normal;
        Left = screen.X / dpi - restoreWidth * ratio;
        Top = Math.Max(0, screen.Y / dpi - CaptionDragHeight / 2);
    }

    private static bool IsInteractive(DependencyObject? source)
    {
        while (source is not null)
        {
            if (source is ButtonBase or TextBoxBase or ComboBox or ScrollBar
                or Slider or ListBoxItem or TabItem)
            {
                return true;
            }

            source = VisualTreeHelper.GetParent(source);
        }

        return false;
    }

    /// <summary>
    /// 兜底：鼠标按下拖出、没产生 Click 时（Click 里的恢复走不到），
    /// 把 Focusable 恢复回去，按钮不会被永久剔出 Tab 序列。两个入口互补：
    /// 按钮捕获了鼠标的话松开必丢捕获（LostMouseCapture）；没捕获的模型下
    /// 指针拖出按钮边界会走 MouseLeave。Click 路径上也会恢复，幂等。
    /// </summary>
    private void OnCaptionButtonRestoreFocusable(object sender, MouseEventArgs e)
    {
        if (sender is ButtonBase b)
        {
            b.Focusable = true;
        }
    }

    private void OnCaptionButtonPreviewMouseDown(object sender, MouseButtonEventArgs e)
    {
        // 压住 WPF 的 click-to-focus：鼠标按下期间暂失 Focusable，这一次
        // 点击就不给按钮键盘焦点（根因：焦点一给，IsFocused
        // 触发器就垫上 FocusFillBrush，点击后底色退不掉）。Click 里同步
        // 恢复 Focusable=true，Tab 可达性不受影响。
        if (sender is ButtonBase b)
        {
            b.Focusable = false;
        }
    }

    /// <summary>
    /// 鼠标点击窗口按钮后，不把键盘焦点留在按钮上。
    ///
    /// 机制：去掉 Focusable=False 之后，WPF 默认在鼠标按下时把
    /// 键盘焦点给到按钮（focus-path a-click 探针实证过「焦点留在被点元素
    /// 上」）。点 max 后窗口保持激活，按钮一直持有焦点，CaptionButton 的
    /// IsFocused 触发器持续垫 FocusFillBrush，且 focus 触发器声明在
    /// IsMouseOver 之后、压过 hover——观感就是「点击后颜色不还原、
    /// 悬停无反馈」。min 看似正常只是最小化失去激活、恢复时焦点未必留在
    /// 按钮上，不是行为差异而是焦点存活差异。
    ///
    /// 修法（从源头压）：鼠标按下期间（PreviewMouseLeftButtonDown → Click）
    /// 把按钮 Focusable 暂设 false，WPF 的 click-to-focus 在按下时读
    /// Focusable，这一次点击就不给按钮键盘焦点——IsFocused 触发器不触发，
    /// FocusFillBrush 不垫，底色自然退场，hover / 常态照常接管。Click 里
    /// 恢复 Focusable=true，Tab 可达性不受影响。
    /// 不在 Click 里补 Keyboard.ClearFocus() / Focus() 抢焦点：真机实证
    /// （探针 e-click-max）ClearFocus 把焦点清成 null 时按钮的
    /// IsFocused 不翻、Window.Focus() 又是 no-op，事后补救都退不掉底色；
    /// 不拿焦点才是干净解。
    /// 键盘激活（Space / Enter）不走 PreviewMouseLeftButtonDown——Focusable
    /// 只在鼠标按下期间暂失，键盘路径全程 true，焦点保留，键盘用户不丢位、
    /// 仍能连按切换。
    /// 触发器序 hover < focus < press 不动——「Tab 焦点
    /// 视觉不被 hover 盖掉」原样保住。
    /// </summary>
    private void EndCaptionMousePress(object sender)
    {
        if (sender is ButtonBase b)
        {
            b.Focusable = true;
        }
    }

    private void OnMinimizeClick(object sender, RoutedEventArgs e)
    {
        EndCaptionMousePress(sender);
        WindowState = WindowState.Minimized;
    }

    private void OnMaximizeClick(object sender, RoutedEventArgs e)
    {
        EndCaptionMousePress(sender);
        ToggleMaximize();
    }

    private void OnCloseClick(object sender, RoutedEventArgs e)
    {
        EndCaptionMousePress(sender);
        Close();
    }

    /// <summary>
    /// 按设置同步托盘图标：打开就常驻，关掉就收起来。设置页改完开关也调这里。
    /// </summary>
    public void SyncTrayIcon()
    {
        if (!_exiting && (!SelfCheckRun || _trayTest) &&
            AppServices.Instance.Settings.CloseToTray)
        {
            EnsureTray();
            return;
        }

        _tray?.Dispose();
        _tray = null;
    }

    private void EnsureTray()
    {
        if (_tray is not null)
        {
            return;
        }

        _tray = new TrayIcon("DV Player");
        _tray.ShowRequested += () => Dispatcher.BeginInvoke(ShowFromTray);
        _tray.ExitRequested += () => Dispatcher.BeginInvoke(ExitFromTray);
    }

    private void OnClosing(object? sender, CancelEventArgs e)
    {
        // 不管这次是真退出还是收进托盘，都把窗口尺寸 / 位置记下来。
        SaveWindowBounds();

        if (_exiting || (SelfCheckRun && !_trayTest) ||
            !AppServices.Instance.Settings.CloseToTray)
        {
            return;
        }

        // 关闭 = 收进托盘：只隐藏主窗口。正在播放的窗口是独立的，继续显示、
        // 继续播放，关主界面不该打断它。托盘菜单里再真正退出。
        e.Cancel = true;
        EnsureTray();
        Hide();
        Trace.Write("window hidden to tray players=" +
                    Application.Current.Windows.OfType<PlayWindow>().Count());
    }

    /// <summary>托盘左键 / 菜单「显示主界面」：还原窗口并拿到前台。</summary>
    public void ShowFromTray()
    {
        Show();
        if (WindowState == WindowState.Minimized)
        {
            // 回到最小化之前的状态：最大化窗口最小化后再唤回，不能掉成普通窗口。
            WindowState = _lastVisibleState;
        }

        Activate();
        // 从托盘回来时窗口在后面：短暂置顶再放开，确保真的到最前面。
        Topmost = true;
        Topmost = false;
        Focus();
        Trace.Write("window shown from tray");
    }

    /// <summary>托盘菜单「退出」：真正关闭程序。</summary>
    public void ExitFromTray()
    {
        _exiting = true;
        _tray?.Dispose();
        _tray = null;
        Trace.Write("exit from tray");
        // 播放窗先直接关掉（不走淡出交还）：退出序列不能被关窗淡出拦着，
        // 进度上报 / mpv 清理在这里同步走完，Shutdown 时已经没有播放窗。
        PlayWindow.ForceCloseAllForExit();
        Application.Current.Shutdown();
    }

    private void ToggleMaximize() =>
        WindowState = WindowState == WindowState.Maximized
            ? WindowState.Normal
            : WindowState.Maximized;

    private void OnWindowStateChanged(object sender, EventArgs e)
    {
        // 最小化不算：从任务栏「关闭窗口」退出时状态是 Minimized，
        // 不能因此丢掉「上次最大化」的偏好。
        if (WindowState != WindowState.Minimized)
        {
            _lastVisibleState = WindowState;
        }

        UpdateMaximizeVisual();
        UpdateMaximizedPadding();
        // 磨玻璃：最大化 / 还原改了正文宽度，重截一帧
        // （显示中由截图定时器自愈，这里补即时的）。
        RequestTopBarGlassCapture();
    }

    /// <summary>
    /// Windows 10 上 WPF-UI 会额外给窗口补一根 1 DIP 边框（#3A3A3A，
    /// ClientAreaBorder.ApplyDefaultWindowBorder）。最大化时这根边框在屏幕外，
    /// 但内容仍被它往里推 1 DIP；再叠加 ClientAreaBorder 按缩放边设的
    /// 6.5 DIP 内边距，内容就比窗口外扩多 1 DIP，顶部 / 左右露出一条透明像素
    /// （底部贴着任务栏不明显）。这里把内边距减掉边框厚度，内容正好贴住屏幕边。
    /// Win11 的边框为 0，算出来就是原值，行为不变。
    /// 必须晚于 WPF-UI 自己的 StateChanged —— 它先按缩放边把 Padding 设好。
    /// </summary>
    private void UpdateMaximizedPadding()
    {
        Dispatcher.BeginInvoke(() =>
        {
            if (WindowState != WindowState.Maximized ||
                FindClientAreaBorder(this) is not { } area)
            {
                return;
            }

            var frame = area.WindowChromeNonClientFrameThickness;
            var edge = BorderThickness;
            area.SetCurrentValue(System.Windows.Controls.Border.PaddingProperty, new Thickness(
                Math.Max(0, frame.Left - edge.Left),
                Math.Max(0, frame.Top - edge.Top),
                Math.Max(0, frame.Right - edge.Right),
                Math.Max(0, frame.Bottom - edge.Bottom)));
        }, DispatcherPriority.Loaded);
    }

    /// <summary>WPF-UI 模板根 AdornerDecorator 下就是 ClientAreaBorder，按类型找一层就够。</summary>
    private static ClientAreaBorder? FindClientAreaBorder(DependencyObject root)
    {
        for (var i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
        {
            var child = VisualTreeHelper.GetChild(root, i);
            if (child is ClientAreaBorder area)
            {
                return area;
            }

            if (FindClientAreaBorder(child) is { } found)
            {
                return found;
            }
        }

        return null;
    }

    /// <summary>
    /// 按当前 WindowState 同步右上角按钮的图标和提示。
    /// 启动时在 Show() 之前设置最大化不会触发 StateChanged，必须显式调用一次。
    /// </summary>
    private void UpdateMaximizeVisual()
    {
        if (MaximizeGlyph is null)
        {
            return;
        }

        var maximized = WindowState == WindowState.Maximized;
        MaximizeGlyph.Text = maximized ? "\uE923" : "\uE922";
        MaximizeButton.ToolTip = maximized ? "还原" : "最大化";
    }

    protected override void OnDpiChanged(DpiScale oldDpi, DpiScale newDpi)
    {
        base.OnDpiChanged(oldDpi, newDpi);
        // 只影响后续的取图请求：已经解码好的图留在内存缓存里，
        // 拖到别的缩放后旧图会一直用到下次进页面。
        PosterLoader.DpiScale = newDpi.DpiScaleX;
    }

    /// <summary>
    /// UI 自检：搜索框整块聚焦 + 深色滚动条，截图和日志写到指定目录。
    private async Task RunUiTestAsync(string dir)
    {
        Directory.CreateDirectory(dir);
        var logPath = Path.Combine(dir, "ui-test.log");
        File.WriteAllText(logPath, "");
        void Log(string line) => File.AppendAllText(logPath, line + Environment.NewLine);

        var window = new Window
        {
            Width = 760,
            Height = 560,
            WindowStyle = WindowStyle.None,
            ResizeMode = ResizeMode.NoResize,
            WindowStartupLocation = WindowStartupLocation.CenterScreen,
            ShowInTaskbar = false,
            Background = (Brush)FindResource("BgBrush"),
        };

        var searchBorder = new Border
        {
            Style = (Style)FindResource("SearchBoxBorder"),
            Width = 300,
            Height = 36,
            HorizontalAlignment = HorizontalAlignment.Left,
        };
        SearchBoxFocus.SetEnabled(searchBorder, true);

        var grid = new Grid();
        grid.Children.Add(new System.Windows.Controls.TextBlock
        {
            Text = "\uE721",
            Style = (Style)FindResource("SearchBoxIcon"),
        });
        var input = new System.Windows.Controls.TextBox
        {
            Style = (Style)FindResource("SearchBoxInput"),
        };
        grid.Children.Add(input);
        var placeholder = new System.Windows.Controls.TextBlock
        {
            Text = "搜索",
            Style = (Style)FindResource("SearchBoxPlaceholder"),
        };
        grid.Children.Add(placeholder);
        searchBorder.Child = grid;

        var scroll = new ScrollViewer
        {
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
            Height = 300,
            Margin = new Thickness(0, 18, 0, 0),
        };
        scroll.Content = new Border
        {
            Height = 1200,
            Background = (Brush)FindResource("SurfaceBrush"),
        };

        var panel = new StackPanel { Margin = new Thickness(24) };
        panel.Children.Add(searchBorder);
        panel.Children.Add(scroll);
        window.Content = panel;

        input.Text = "搜索测试 abc";
        placeholder.Visibility = Visibility.Collapsed;
        window.Show();
        await Task.Delay(600);

        // 点在搜索框的图标 / 内边距位置（事件直接发给 Border，等价于点空白处）。
        searchBorder.RaiseEvent(new MouseButtonEventArgs(
            Mouse.PrimaryDevice, 0, MouseButton.Left)
        {
            RoutedEvent = UIElement.MouseLeftButtonDownEvent,
        });
        await Task.Delay(200);

        Log($"search focus={input.IsFocused}");
        Log($"input text={input.Text}");
        Log($"scroll visible={scroll.ComputedVerticalScrollBarVisibility}");
        UiCapture.Save(window, Path.Combine(dir, "ui-test.png"));

        window.Close();
        Application.Current.Shutdown();
    }

    /// 依次点三个窗口按钮，把状态写进 `%TEMP%\dvplayer\window-test.log`。
    /// 走的是真实的 Click 事件，验证 XAML 里的接线和 WindowState 行为；
    /// 最后点关闭，进程应该直接退出（日志停在「点关闭」）。
    /// </summary>
    /// <summary>
    /// 关闭到托盘的自检：真的走一次「点 × → 收进托盘 → 从托盘显示 → 从托盘退出」。
    /// 结果写 tray-test.log；收进托盘后抓一张桌面，看通知区域有没有图标。
    /// </summary>
    private async Task RunTrayTestAsync(string dir)
    {
        Directory.CreateDirectory(dir);
        var logPath = Path.Combine(dir, "tray-test.log");
        File.WriteAllText(logPath, "");
        void Log(string line) => File.AppendAllText(logPath, line + Environment.NewLine);

        var settings = AppServices.Instance.Settings;
        var previous = settings.CloseToTray;
        settings.CloseToTray = true;
        _trayTest = true;
        SyncTrayIcon();
        Log($"icon={(_tray is not null ? "created" : "missing")}");
        if (_tray is not null)
        {
            Log("icon " + _tray.TrayRectForTest());
        }

        // 开关写盘后能读回来（设置页的开关走的是同一份配置）。
        settings.Save();
        Log($"persisted={AppSettings.Load().CloseToTray}");

        // 可选 --play <id>：先开一集，验证关闭到托盘不打断播放。
        PlayWindow? player = null;
        if (ArgumentAfter("--play") is { Length: > 0 } trayPlayId)
        {
            // 这个自检分支跳过了正常启动流程，源还没连：先连上再开播。
            await AppServices.Instance.ConnectSavedAsync();
            player = await PlayWindow.OpenAsync(this, trayPlayId);
            for (var i = 0; i < 60 && player is { IsAlive: true } && !player.ReadyForShot; i++)
            {
                await Task.Delay(500);
            }

            Log($"player ready={player?.ReadyForShot} paused={player?.PausedForShot} " +
                (player?.DescribeFeatureState() ?? ""));
        }

        // 真的关一次：应该被拦下来，窗口隐藏、进程还在，播放窗继续播。
        Close();
        await Task.Delay(3000);
        Log($"after close visible={IsVisible} state={WindowState} " +
            $"player paused={player?.PausedForShot} shown={player?.IsShownForShot}");
        if (player is { IsAlive: true })
        {
            Log("after close player " + player.DescribeFeatureState());
        }

        UiCapture.SaveDesktop(Path.Combine(dir, "tray-hidden.png"));

        // 托盘右键菜单：显示主界面 / 退出。没这个菜单就没法真正退出。
        _tray?.OpenMenuForTest();
        await Task.Delay(600);
        if (_tray is not null)
        {
            var menu = _tray.MenuForShot;
            var items = string.Join("/", menu.Items
                .OfType<System.Windows.Controls.MenuItem>()
                .Select(item => item.Header));
            Log($"menu open={menu.IsOpen} items={items}");
            UiCapture.Save(menu, Path.Combine(dir, "tray-menu.png"));
            menu.IsOpen = false;
        }

        ShowFromTray();
        await Task.Delay(800);
        Log($"after show visible={IsVisible} state={WindowState} topmost={Topmost} " +
            $"player paused={player?.PausedForShot} shown={player?.IsShownForShot}");
        UiCapture.SaveDesktop(Path.Combine(dir, "tray-shown.png"));

        settings.CloseToTray = previous;
        settings.Save();

        // --tray-hold <秒>：暂停一会儿再退出，方便在托盘上核对图标 / 点开溢出面板。
        if (ArgumentAfter("--tray-hold") is { Length: > 0 } holdText &&
            int.TryParse(holdText, out var hold) && hold > 0)
        {
            Log($"hold {hold}s");
            await Task.Delay(TimeSpan.FromSeconds(hold));
        }

        player?.Close();
        Log("exit through tray");
        ExitFromTray();
    }

    private async Task RunWindowTestAsync()
    {
        var path = Path.Combine(Path.GetTempPath(), "dvplayer", "window-test.log");

        void Log(string line)
        {
            try
            {
                Directory.CreateDirectory(Path.GetDirectoryName(path)!);
                File.AppendAllText(path, line + Environment.NewLine);
            }
            catch
            {
                // 自检写日志失败不影响结论。
            }
        }

        try
        {
            File.Delete(path);
        }
        catch
        {
            // 没有旧日志就算了。
        }

        // 内容左上角在屏幕上的位置 vs 窗口可见边（DWM 扩展帧）。
        // 最大化时两者应当重合；不重合就是顶部 / 左右露出的那条缝。
        // 注意 PointToScreen 给的是物理像素，窗口矩形也是物理像素。
        void LogContentEdge(string label)
        {
            if (Content is not FrameworkElement root)
            {
                return;
            }

            var origin = root.PointToScreen(new Point(0, 0));
            var handle = new WindowInteropHelper(this).Handle;
            if (DwmGetWindowAttribute(handle, DwmwaExtendedFrameBounds, out var frame,
                    Marshal.SizeOf<Win32Rect>()) != 0)
            {
                GetWindowRect(handle, out frame);
            }

            Log($"{label} state={WindowState} 内容原点={origin.X:0},{origin.Y:0} " +
                $"屏幕边={frame.Left},{frame.Top} " +
                $"缝隙={origin.X - frame.Left:0},{origin.Y - frame.Top:0}");
        }

        await Task.Delay(800);
        var chrome = WindowChrome.GetWindowChrome(this);
        Log($"起始 state={WindowState} size={ActualWidth:0}x{ActualHeight:0} 工作区={SystemParameters.WorkArea} " +
            $"图标={(MaximizeGlyph.Text == "\uE923" ? "还原" : "最大化")} 提示={MaximizeButton.ToolTip}");
        LogContentEdge("启动");
        // 启动时就是最大化的情况：先留一张图，确认右上角画的是「还原」。
        UiCapture.Save(this, Path.Combine(Path.GetDirectoryName(path)!, "window-test-start.png"));

        // 125% / 150% 缩放的工作区本机不一定有，用几组常见值验算「夹进工作区」：
        // 顶边为负就是这次要修的「窗口顶部超出屏幕」。
        foreach (var (label, workWidth, workHeight) in new[]
                 {
                     ("1080p@100%", 1920.0, 1040.0),
                     ("1080p@125%", 1536.0, 832.0),
                     ("1080p@150%", 1280.0, 693.0),
                     ("1366x768@125%", 1093.0, 590.0),
                 })
        {
            var work = new Rect(0, 0, workWidth, workHeight);
            var size = ClampToWorkArea(work, new Size(1440, 900));
            var top = (workHeight - size.Height) / 2;
            Log($"适配 {label} 工作区={workWidth:0}x{workHeight:0} → " +
                $"窗口={size.Width:0}x{size.Height:0} 居中顶边={top:0} " +
                $"越界={(size.Width > workWidth || size.Height > workHeight || top < 0 ? "是" : "否")}");
        }
        Log($"chrome 标题区={chrome?.CaptionHeight} 缩放边={chrome?.ResizeBorderThickness} " +
            $"系统按钮={chrome?.UseAeroCaptionButtons}");

        // 客户区应该约等于整个窗口（只差 4px 缩放边），否则说明还有系统标题栏。
        var normalHwnd = new WindowInteropHelper(this).Handle;
        GetWindowRect(normalHwnd, out var normalWindow);
        GetClientRect(normalHwnd, out var normalClient);
        Log($"普通矩形={normalWindow.Left},{normalWindow.Top} " +
            $"{normalWindow.Right - normalWindow.Left}x{normalWindow.Bottom - normalWindow.Top} " +
            $"客户区={normalClient.Right}x{normalClient.Bottom}");

        MinimizeButton.RaiseEvent(new RoutedEventArgs(ButtonBase.ClickEvent));
        await Task.Delay(900);
        Log($"点最小化 → state={WindowState}");
        WindowState = WindowState.Normal;
        await Task.Delay(700);

        MaximizeButton.RaiseEvent(new RoutedEventArgs(ButtonBase.ClickEvent));
        await Task.Delay(900);
        Log($"点最大化 → state={WindowState} size={ActualWidth:0}x{ActualHeight:0} " +
            $"图标={(MaximizeGlyph.Text == "\uE923" ? "还原" : "最大化")} 提示={MaximizeButton.ToolTip}");
        LogContentEdge("点按钮");

        // 最大化时窗口会比工作区大出系统边框的厚度；FluentWindow 的模板里
        // ClientAreaBorder 会用内边距把内容收回工作区。这里把两边都量出来，
        // 确认内容原点落在边距内、右上角的按钮没有被裁到屏幕外。
        var hwnd = new WindowInteropHelper(this).Handle;
        GetWindowRect(hwnd, out var windowRect);
        GetClientRect(hwnd, out var clientRect);
        var area = SystemParameters.WorkArea;
        Log($"最大化矩形={windowRect.Left},{windowRect.Top} " +
            $"{windowRect.Right - windowRect.Left}x{windowRect.Bottom - windowRect.Top} " +
            $"客户区={clientRect.Right}x{clientRect.Bottom} " +
            $"工作区={area.Left:0},{area.Top:0} {area.Width:0}x{area.Height:0}");

        if (Content is FrameworkElement contentRoot)
        {
            var origin = contentRoot.TransformToAncestor(this).Transform(new Point(0, 0));
            Log($"内容窗口内偏移={origin.X:0},{origin.Y:0} 尺寸={contentRoot.ActualWidth:0}x{contentRoot.ActualHeight:0}");
        }

        // 顺便把最大化时的界面存一张，看看按钮有没有被裁掉。
        UiCapture.Save(this, Path.Combine(Path.GetDirectoryName(path)!, "window-test.png"));

        MaximizeButton.RaiseEvent(new RoutedEventArgs(ButtonBase.ClickEvent));
        await Task.Delay(700);
        Log($"再点一次 → state={WindowState} " +
            $"图标={(MaximizeGlyph.Text == "\uE923" ? "还原" : "最大化")}");
        LogContentEdge("再点");

        // 最大化 → 最小化 → 从托盘唤回：应回到最大化，不能掉成普通窗口。
        WindowState = WindowState.Maximized;
        await Task.Delay(600);
        MinimizeButton.RaiseEvent(new RoutedEventArgs(ButtonBase.ClickEvent));
        await Task.Delay(600);
        ShowFromTray();
        await Task.Delay(800);
        Log($"托盘唤回 → state={WindowState} " +
            $"图标={(MaximizeGlyph.Text == "\uE923" ? "还原" : "最大化")}");
        LogContentEdge("托盘唤回");

        Log("点关闭 → 这行之后进程应该直接退出");
        CloseButton.RaiseEvent(new RoutedEventArgs(ButtonBase.ClickEvent));
        await Task.Delay(1500);
        Log("关闭没生效：进程还在");
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct Win32Rect
    {
        public int Left;
        public int Top;
        public int Right;
        public int Bottom;
    }

    [DllImport("user32.dll")]
    private static extern bool GetWindowRect(IntPtr hwnd, out Win32Rect rect);

    [DllImport("user32.dll")]
    private static extern bool GetClientRect(IntPtr hwnd, out Win32Rect rect);

    /// <summary>DWMWA_EXTENDED_FRAME_BOUNDS：屏幕上看得见的窗口边，不含被裁到屏幕外的缩放边。</summary>
    private const int DwmwaExtendedFrameBounds = 9;

    [DllImport("dwmapi.dll")]
    private static extern int DwmGetWindowAttribute(
        IntPtr hwnd, int attribute, out Win32Rect value, int size);
}
