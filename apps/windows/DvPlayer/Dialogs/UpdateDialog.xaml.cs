using System;
using System.ComponentModel;
using System.Diagnostics;
using System.Net.Http;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;

namespace DvPlayer.Dialogs;

/// <summary>
/// 启动时检测到新版本的提示框：可以应用内直接更新，也可以打开 Release
/// 页面自己下载。样式和 <see cref="ConfirmDialog"/> 共用一套深色卡片。
/// </summary>
public partial class UpdateDialog : Window
{
    private string? _version;
    private string? _releaseUrl;
    private string? _assetUrl;
    private string? _assetSha256;
    private long? _assetSize;
    private bool _busy;
    private CancellationTokenSource? _cancel;

    public UpdateDialog()
    {
        InitializeComponent();
    }

    /// <summary>有可用更新时弹出；没有安装包就只留「自己下载」。</summary>
    public static void ShowPrompt(Window? owner, Services.UpdateCheckResult result,
                                  string currentVersion)
    {
        if (result.Status != Services.UpdateCheckStatus.Available)
        {
            return;
        }

        var dialog = new UpdateDialog();
        dialog.Configure(result, currentVersion);
        if (owner is not null && !ReferenceEquals(owner, dialog))
        {
            dialog.Owner = owner;
        }

        dialog.ShowDialog();
    }

    /// <summary>填内容；自检截图也走这里。</summary>
    public void Configure(Services.UpdateCheckResult result, string currentVersion)
    {
        _version = result.Version;
        _releaseUrl = result.Url ?? Services.UpdateService.ReleasesUrl;
        _assetUrl = result.AssetUrl;
        _assetSha256 = result.AssetSha256;
        _assetSize = result.AssetSize;

        TitleText.Text = $"发现新版本 v{result.Version}";
        MessageText.Text = $"当前版本 v{currentVersion}。可以直接在应用内下载更新，"
                           + "完成后会自动重启；也可以打开 Release 页面自己下载。";

        if (string.IsNullOrWhiteSpace(_assetUrl))
        {
            UpdateButton.Visibility = Visibility.Collapsed;
            MessageText.Text = $"当前版本 v{currentVersion}。这个版本没有可直接安装的"
                               + "安装包，请打开 Release 页面自己下载。";
        }

        ApplyNotes(result.Notes);
    }

    /// <summary>把 Release 正文渲染进更新说明卡；没有正文时整张卡收起。</summary>
    private void ApplyNotes(string? raw)
    {
        var lines = Services.UpdateNotes.Parse(raw);
        NotesPanel.Children.Clear();
        if (lines.Count == 0)
        {
            NotesCard.Visibility = Visibility.Collapsed;
            return;
        }

        for (var index = 0; index < lines.Count; index++)
        {
            var line = lines[index];
            if (line.Heading)
            {
                var heading = new TextBlock
                {
                    Text = line.Text,
                    FontSize = 11.5,
                    FontWeight = FontWeights.SemiBold,
                    TextWrapping = TextWrapping.Wrap,
                    Margin = new Thickness(0, index == 0 ? 0 : 9, 0, 0),
                };
                heading.SetResourceReference(TextBlock.ForegroundProperty, "AccentInkBrush");
                NotesPanel.Children.Add(heading);
                continue;
            }

            var row = new Grid
            {
                Margin = new Thickness(0, index == 0 ? 0 : 5, 0, 0),
            };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            row.ColumnDefinitions.Add(new ColumnDefinition
            {
                Width = new GridLength(1, GridUnitType.Star),
            });

            var dot = new TextBlock
            {
                Text = "·",
                FontSize = 12.5,
                Margin = new Thickness(0, 0, 7, 0),
            };
            dot.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
            Grid.SetColumn(dot, 0);
            row.Children.Add(dot);

            var text = new TextBlock
            {
                Text = line.Text,
                FontSize = 12.5,
                LineHeight = 19,
                TextWrapping = TextWrapping.Wrap,
            };
            text.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            Grid.SetColumn(text, 1);
            row.Children.Add(text);
            NotesPanel.Children.Add(row);
        }

        NotesCard.Visibility = Visibility.Visible;
    }

    private async void OnUpdateClick(object sender, RoutedEventArgs e)
    {
        if (_busy || string.IsNullOrWhiteSpace(_assetUrl) ||
            string.IsNullOrWhiteSpace(_version))
        {
            return;
        }

        SetBusy(true);
        _cancel = new CancellationTokenSource();
        ShowStatus($"正在下载 v{_version}…", error: false);

        // 在 UI 线程创建 Progress<T>，回调会自动回到 UI 线程。
        var progress = new Progress<Services.UpdateDownloadProgress>(p =>
        {
            StatusText.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            if (p.Verifying)
            {
                // 下载完、正在校验：切回不确定转圈。
                StatusProgress.Visibility = Visibility.Visible;
                DownloadProgress.Visibility = Visibility.Collapsed;
                StatusText.Text = "正在校验安装包…";
                return;
            }
            StatusText.Text = Services.UpdateInstaller.FormatProgressText(_version!, p);
            if (p.TotalBytes <= 0)
            {
                // 拿不到总量时别画死的 0%：退回转圈，文字里仍报已下载和速度。
                StatusProgress.Visibility = Visibility.Visible;
                DownloadProgress.Value = 0;
                DownloadProgress.Visibility = Visibility.Collapsed;
                return;
            }

            StatusProgress.Visibility = Visibility.Collapsed;
            DownloadProgress.Visibility = Visibility.Visible;
            DownloadProgress.Value = Services.UpdateInstaller.ProgressPercent(p);
        });

        string setup;
        try
        {
            var proxy = Services.AppServices.Instance.Settings.GithubProxy;
            setup = await Services.UpdateInstaller.DownloadAsync(
                _assetUrl, proxy, _version, _assetSha256, _assetSize, _cancel.Token, progress);
        }
        catch (OperationCanceledException)
        {
            SetBusy(false);
            ShowStatus("已取消下载。", error: false);
            return;
        }
        catch (Exception ex)
        {
            SetBusy(false);
            ShowStatus(FriendlyDownloadError(ex), error: true);
            return;
        }

        ShowStatus("正在启动安装程序，完成后会自动重新打开…", error: false);
        try
        {
            // 静默安装并退出本进程；安装器结束后会重新拉起新版本。
            Services.UpdateInstaller.RunAndExit(setup);
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            // UAC 被取消：别让应用退出。
            SetBusy(false);
            ShowStatus("已取消安装（需要管理员权限）。", error: false);
        }
        catch (Exception ex)
        {
            SetBusy(false);
            ShowStatus("无法启动安装程序：" + ex.Message, error: true);
        }
    }

    private void OnDownloadClick(object sender, RoutedEventArgs e)
    {
        OpenUrl(_releaseUrl ?? Services.UpdateService.ReleasesUrl);
        Close();
    }

    private void OnLaterClick(object sender, RoutedEventArgs e)
    {
        if (_busy)
        {
            _cancel?.Cancel();
        }

        Close();
    }

    private void SetBusy(bool busy)
    {
        _busy = busy;
        LaterButton.Content = busy ? "取消" : "稍后";
        UpdateButton.IsEnabled = !busy;
        DownloadButton.IsEnabled = !busy;
        if (busy)
        {
            StatusProgress.Visibility = Visibility.Visible;
            DownloadProgress.Visibility = Visibility.Collapsed;
        }
        else
        {
            StatusProgress.Visibility = Visibility.Collapsed;
            DownloadProgress.Value = 0;
            DownloadProgress.Visibility = Visibility.Collapsed;
        }
    }

    private void ShowStatus(string text, bool error)
    {
        StatusRow.Visibility = Visibility.Visible;
        StatusText.Text = text;
        StatusText.SetResourceReference(TextBlock.ForegroundProperty,
            error ? "DangerBrush" : "MutedBrush");
        if (!_busy || error)
        {
            // 结束 / 出错：归零隐藏，别留下半截进度。
            StatusProgress.Visibility = Visibility.Collapsed;
            DownloadProgress.Value = 0;
            DownloadProgress.Visibility = Visibility.Collapsed;
        }
        else
        {
            // 连接中 / 校验中 / 启动安装中：不确定转圈；下载中由 progress 回调切走。
            StatusProgress.Visibility = Visibility.Visible;
            DownloadProgress.Visibility = Visibility.Collapsed;
        }
    }

    private static string FriendlyDownloadError(Exception ex) =>
        ex switch
        {
            HttpRequestException => "下载失败：网络不可用或代理不可达。",
            InvalidOperationException => ex.Message,
            _ => "下载失败：" + ex.Message,
        };

    private static void OpenUrl(string url)
    {
        try
        {
            Process.Start(new ProcessStartInfo(url) { UseShellExecute = true });
        }
        catch (Exception)
        {
            // 打不开浏览器就算了，地址还在页面上。
        }
    }

    private void OnWindowMouseDown(object sender, MouseButtonEventArgs e)
    {
        if (e.ChangedButton != MouseButton.Left)
        {
            return;
        }

        // 按钮上的点击不能拿来拖窗，否则按钮点不动。
        if (e.OriginalSource is DependencyObject source && InsideButton(source))
        {
            return;
        }

        try
        {
            DragMove();
        }
        catch (InvalidOperationException)
        {
            // 快速点击时鼠标已经抬起，忽略。
        }
    }

    private static bool InsideButton(DependencyObject? node)
    {
        while (node is not null)
        {
            if (node is ButtonBase)
            {
                return true;
            }

            node = VisualTreeHelper.GetParent(node);
        }

        return false;
    }

    protected override void OnClosed(EventArgs e)
    {
        _cancel?.Cancel();
        _cancel?.Dispose();
        _cancel = null;
        base.OnClosed(e);
    }
}
