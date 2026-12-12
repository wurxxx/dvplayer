using System.ComponentModel;
using System.IO;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using DvPlayer.Dialogs;
using DvPlayer.Services;

namespace DvPlayer.Views;

/// <summary>
/// 媒体源管理页。源是一张张卡片：顶栏一个刷新、一个添加，
/// 添加表单按需展开，不常驻占地方。
/// </summary>
public partial class SourcesPage : Page
{
    /// <summary>核心按 camelCase 解析；直接 Serialize 匿名对象会是 PascalCase。</summary>
    private static readonly JsonSerializerOptions CoreJson = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
    };

    public SourcesPage()
    {
        InitializeComponent();
        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
    }

    /// <summary>正在编辑的源；null 表示是新增。</summary>
    private string? _editingId;

    /// <summary>表单的类型：由「添加」弹框选定，编辑时沿用原类型，界面不再提供切换。</summary>
    private string _formKind = "fnos";

    /// <summary>线路选择器当前对应的源；null 表示没打开。</summary>
    private string? _linePopupSourceId;
    /// <summary>最近一次测速结果（自动择优按钮复用）。</summary>
    private LineProbeReportDto? _lineProbeReport;
    /// <summary>正在测速的源 id；null 表示没有探测在跑。</summary>
    private string? _lineProbingId;
    /// <summary>探测代际：每次打开选择器 / 关闭弹窗都 +1，旧探测回来对不上号就丢弃。</summary>
    private int _lineProbeGeneration;

    /// <summary>每张卡片最近一次刮削的就地反馈；卡片重建（刷新统计/连接）后仍然保留。</summary>
    private readonly Dictionary<string, (string Text, bool Error, bool Busy)> _scrapeStates = new();

    /// <summary>每个源当前线路的显示名（来自核心 `LineInfo.name`）。</summary>
    private Dictionary<string, string> _lineNames = new(StringComparer.Ordinal);
    /// <summary>每个源的库统计；没有就整行不显示。</summary>
    private Dictionary<string, SourceCountsDto> _stats = new(StringComparer.Ordinal);
    /// <summary>卡片数据的代际：源列表变了之后，旧的后台结果直接丢掉。</summary>
    private int _cardDataGeneration;

    /// <summary>进行中的 Plex 登录会话；null 表示没在登录。</summary>
    private string? _plexSession;
    /// <summary>本轮登录拿到的服务器；选中后回填地址与令牌。</summary>
    private List<PlexServerDto> _plexServers = new();
    /// <summary>登录轮询的取消源；关窗口或重新登录时取消。</summary>
    private CancellationTokenSource? _plexPolling;

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        AppServices.Instance.ConnectionChanged -= OnConnectionChanged;
        AppServices.Instance.ConnectionChanged += OnConnectionChanged;

        RefreshSources();
        _ = RefreshCardDataAsync();
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        AppServices.Instance.ConnectionChanged -= OnConnectionChanged;
        // 页面卸载兜底摘 resize 重挂：表单开着时被导航走也不能留悬挂引用。
        DetachResizeRelayout();
    }

    private void OnConnectionChanged(object? sender, EventArgs e) =>
        Dispatcher.BeginInvoke(() =>
        {
            RefreshSources();
            _ = RefreshCardDataAsync();
        });

    /// <summary>表单当前类型。新增由「添加」弹框选定；编辑沿用原类型。</summary>
    private string SelectedKind() => _formKind;

    /// <summary>设置表单类型；保留旧配置里的别名（feiniu / cifs），未知值原样留给表单兜底。</summary>
    private void SelectKind(string kind)
    {
        _formKind = kind switch
        {
            "feiniu" => "fnos",
            "cifs" => "smb",
            _ => kind,
        };
        UpdateKindUi();
    }

    /// <summary>表单标题 / 默认名里的类型称呼。</summary>
    private static string TypeNoun(string kind) => kind switch
    {
        "local" => "本地文件夹",
        "strm" => "STRM 文件夹",
        "smb" or "cifs" => "SMB",
        "nfs" => "NFS",
        "webdav" => "WebDAV",
        "fnos" or "feiniu" => "飞牛影视",
        "emby" => "Emby",
        "jellyfin" => "Jellyfin",
        "plex" => "Plex",
        "p115" => "115 网盘",
        "quark" => "夸克网盘",
        _ => "服务器",
    };

    private const string DefaultBase = "http://192.168.1.10:8005";

    /// <summary>每个类型要的字段不一样：本地要路径，文件协议要地址（加账号），服务器要地址加账号。</summary>
    private void UpdateKindUi()
    {
        // InitializeComponent 里 IsChecked="True" 会先触发一次，那时控件还没建全。
        if (CredentialPanel is null || BaseLabel is null || AddTitle is null ||
            ProxyPanel is null || LinePanel is null)
        {
            return;
        }

        var kind = SelectedKind();
        var local = kind is "local" or "strm";
        // 飞牛影视也要账号密码（原来漏了，加文件协议源时把凭据面板一起藏掉了）。
        // Plex 例外：它没有账号密码，走官方网页登录，凭据面板换成登录面板。
        var plex = kind == "plex";
        var cloud = kind is "p115" or "quark";
        var needsCredentials =
            kind is "fnos" or "feiniu" or "emby" or "jellyfin" or "smb" or "cifs" or "webdav";

        CredentialPanel.Visibility = needsCredentials ? Visibility.Visible : Visibility.Collapsed;
        if (CloudLoginPanel is not null)
        {
            CloudLoginPanel.Visibility = cloud ? Visibility.Visible : Visibility.Collapsed;
            if (cloud)
            {
                // 添加路径：切到网盘类型就把登录区接到当前类型并开始扫码；
                // 编辑路径（StartEdit）随后会带着已存凭据再 SetSource 一次，
                // 这里不抢，免得把「已登录」盖成一次扫码会话。
                if (_editingId is null)
                {
                    CloudLoginPanel.SetSource(kind, null, null, ProxyBox.Text);
                }
            }
            else
            {
                CloudLoginPanel.Reset();
            }
        }
        if (plex && UserBox is not null && PassBox is not null)
        {
            // 凭据面板在 Plex 下是收起的：切过来先把账号密码清掉，
            // 免得把上一种类型残留的密码当成 Plex 令牌存进源里。
            UserBox.Text = string.Empty;
            PassBox.Password = string.Empty;
        }
        if (PlexLoginPanel is not null)
        {
            PlexLoginPanel.Visibility = plex ? Visibility.Visible : Visibility.Collapsed;
            if (!plex)
            {
                ResetPlexLogin();
            }
        }
        Services.Trace.Write($"source form kind={kind} credentials={CredentialPanel.Visibility}");
        // 只有走 HTTP 的服务器才有代理 / 多线路：本地目录、SMB / NFS / WebDAV 是系统挂载。
        var http = kind is "fnos" or "feiniu" or "emby" or "jellyfin" or "plex" or "p115" or "quark";
        ProxyPanel.Visibility = http ? Visibility.Visible : Visibility.Collapsed;
        // Plex 的地址与线路由登录后自动带出，不再让用户手填；网盘没有地址。
        LinePanel.Visibility = http && !plex && !cloud ? Visibility.Visible : Visibility.Collapsed;
        AddressPanel.Visibility = local || plex || cloud ? Visibility.Collapsed : Visibility.Visible;
        LocalPathsPanel.Visibility = local ? Visibility.Visible : Visibility.Collapsed;
        if (OnlineScrapeCheck is not null)
        {
            OnlineScrapeCheck.Visibility = kind == "strm" ? Visibility.Visible : Visibility.Collapsed;
        }
        if (local)
        {
            EnsureLocalPathRows();
        }
        BaseLabel.Visibility = plex || cloud ? Visibility.Collapsed : Visibility.Visible;
        BaseLabel.Text = kind switch
        {
            "local" or "strm" => "文件夹 / ISO（可以加多个）",
            "smb" or "cifs" => "SMB 地址",
            "nfs" => "NFS 地址",
            "webdav" => "WebDAV 地址",
            _ => "服务器地址",
        };

        FormHint.Text = kind switch
        {
            "local" => "可以加多个目录：里面的每个视频是一个条目；剧按 Season / S01E01 分季分集，同目录的 .nfo 和海报会一起读。",
            "strm" => "目录里的每个 .strm 是一个条目；同目录 .nfo 和海报会一起读，播放时才解析 .strm 里的地址。默认不联网。",
            "smb" or "cifs" => "写到共享名，例如 smb://192.168.1.10/影视；系统挂载后直接读本地路径，ISO 原盘也能播。",
            "nfs" => "Windows 需要先启用「NFS 客户端」功能；NFS 走匿名挂载，不需要账号密码。",
            "webdav" => "Windows 需要启用「WebClient」服务（默认关闭），服务器要支持 WebDAV。",
            "emby" => "Emby 用账号密码登录；也可以只填 API Key（用户名留空，密码框填 Key）。",
            "jellyfin" => "Jellyfin 用账号密码登录；也可以只填 API Key（用户名留空，密码框填 Key）。",
            "plex" => "点「登录 Plex」在官方页面授权，登录后自动列出服务器、地址和线路。",
            "p115" => "扫码或粘贴 Cookie 登录 115 网盘；按目录浏览，播放时才取直链，不在后台扫全盘。",
            "quark" => "扫码或粘贴 Cookie 登录夸克网盘；按目录浏览，播放时才取直链。",
            _ => "飞牛影视用账号密码登录。",
        };

        UserLabel.Text = kind switch
        {
            "emby" or "jellyfin" => "用户名（可留空，只用 API Key）",
            _ => "用户名",
        };
        PassLabel.Text = kind switch
        {
            "emby" or "jellyfin" => "密码 / API Key",
            _ => "密码",
        };

        AddTitle.Text = (_editingId is null ? "添加" : "编辑") + TypeNoun(kind);
        AddSubmitButton.Content = _editingId is null ? "添加并连接" : "保存并连接";

        // 切换类型时别把上一个类型的示例值留在框里。
        var sample = kind switch
        {
            "local" or "strm" or "p115" or "quark" => string.Empty,
            "smb" or "cifs" => "smb://192.168.1.10/影视",
            "nfs" => "nfs://192.168.1.10:/volume1/media",
            "webdav" => "https://192.168.1.10:5006/dav",
            _ => DefaultBase,
        };
        var current = BaseBox.Text.Trim();
        if (string.IsNullOrEmpty(current) || IsSampleAddress(current))
        {
            BaseBox.Text = sample;
        }

        // 名称不再按类型预填：留空 = 用服务器自己的名字（Emby / Jellyfin 从
        // /System/Info/Public 读）。以前预填「飞牛影视」，切类型时又被 IsDefaultName
        // 判定成默认值改写成「Emby」，存下来就变成真的叫「Emby」的源，
        // 之后清空名称也拿不回服务器真名。
        //
        // 反向也一样：从飞牛（名字还是默认的「飞牛影视」）改成 Emby，得把这个
        // 默认名清掉，否则「飞牛影视」会被当成用户取的名字存进 Emby 源里，
        // 之后既不会重新获取，卡片也一直叫飞牛影视。
        if (!cloud && IsDefaultName(NameBox.Text))
        {
            NameBox.Text = string.Empty;
        }
        if (cloud && string.IsNullOrWhiteSpace(NameBox.Text))
        {
            NameBox.Text = TypeNoun(kind);
        }
    }

    private static readonly string[] SampleAddresses =
    {
        DefaultBase,
        "smb://192.168.1.10/影视",
        "nfs://192.168.1.10:/volume1/media",
        "https://192.168.1.10:5006/dav",
    };

    private static bool IsSampleAddress(string text) =>
        SampleAddresses.Contains(text);

    private static readonly string[] DefaultNames =
    {
        "飞牛影视", "Emby", "Jellyfin", "SMB", "NFS", "WebDAV", "本地文件夹",
        "本地文件", "服务器",
    };

    private static bool IsDefaultName(string text) => DefaultNames.Contains(text);

    /// <summary>本地源选目录（ISO 也可以直接在路径框里填）。可以多选。</summary>
    private void OnBrowseClick(object sender, RoutedEventArgs e)
    {
        var picker = new Microsoft.Win32.OpenFolderDialog
        {
            Title = "选择要加入媒体库的文件夹",
            Multiselect = true,
        };

        if (picker.ShowDialog(Window.GetWindow(this)) != true)
        {
            return;
        }

        var picked = (picker.FolderNames ?? Array.Empty<string>())
            .Where(path => !string.IsNullOrWhiteSpace(path))
            .ToList();
        if (picked.Count == 0)
        {
            return;
        }

        // 之前只有一行空路径：直接替换，不留空行。
        var all = CollectLocalPaths();
        all.AddRange(picked);
        LocalPathList.Children.Clear();
        foreach (var path in all.Distinct(StringComparer.OrdinalIgnoreCase))
        {
            AddLocalPathRow(path);
        }

        if (string.IsNullOrWhiteSpace(NameBox.Text) ||
            NameBox.Text is "飞牛影视" or "本地文件" or "本地文件夹")
        {
            NameBox.Text = System.IO.Path.GetFileName(
                picked[0].TrimEnd(System.IO.Path.DirectorySeparatorChar));
        }
    }

    /// <summary>加一行路径输入；本地文件夹源可以有多行。</summary>
    private void AddLocalPathRow(string text)
    {
        var row = new Grid { Margin = new Thickness(0, 0, 0, 8) };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var box = new TextBox
        {
            Text = text,
            Style = (Style)FindResource("InputForm"),
            Margin = new Thickness(0),
        };
        var remove = new Button
        {
            Content = "移除",
            Style = (Style)FindResource("GhostButton"),
            Margin = new Thickness(8, 0, 0, 0),
            VerticalAlignment = VerticalAlignment.Center,
        };
        remove.Click += (_, _) =>
        {
            LocalPathList.Children.Remove(row);
            EnsureLocalPathRows();
        };

        Grid.SetColumn(box, 0);
        Grid.SetColumn(remove, 1);
        row.Children.Add(box);
        row.Children.Add(remove);
        LocalPathList.Children.Add(row);
    }

    private void OnAddPathRow(object sender, RoutedEventArgs e) => AddLocalPathRow(string.Empty);

    /// <summary>本地面板至少留一行，免得用户删空后没法再输入。</summary>
    private void EnsureLocalPathRows()
    {
        if (LocalPathList.Children.Count == 0)
        {
            AddLocalPathRow(string.Empty);
        }
    }

    private List<string> CollectLocalPaths() =>
        LocalPathList.Children
            .OfType<Grid>()
            .Select(row => row.Children.OfType<TextBox>().FirstOrDefault()?.Text.Trim() ?? "")
            .Where(text => text.Length > 0)
            .ToList();

    /// <summary>加一行备用线路（别名 + 地址）；HTTP 服务器源可以有多条。</summary>
    private void AddLineRow(string text, string name = "")
    {
        var row = new Grid { Margin = new Thickness(0, 0, 0, 8) };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(126) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var alias = new TextBox
        {
            Text = name,
            Style = (Style)FindResource("InputForm"),
            Margin = new Thickness(0, 0, 8, 0),
            ToolTip = "线路别名；留空用默认名",
        };
        var box = new TextBox
        {
            Text = text,
            Style = (Style)FindResource("InputForm"),
            Margin = new Thickness(0),
        };
        var remove = new Button
        {
            Content = "移除",
            Style = (Style)FindResource("GhostButton"),
            Margin = new Thickness(8, 0, 0, 0),
            VerticalAlignment = VerticalAlignment.Center,
        };
        remove.Click += (_, _) => LineList.Children.Remove(row);

        Grid.SetColumn(alias, 0);
        Grid.SetColumn(box, 1);
        Grid.SetColumn(remove, 2);
        row.Children.Add(alias);
        row.Children.Add(box);
        row.Children.Add(remove);
        LineList.Children.Add(row);
    }

    private void OnAddLineRow(object sender, RoutedEventArgs e) => AddLineRow(string.Empty);

    /// <summary>表单里的备用线路：去空、去重，也不重复当前地址。</summary>
    private List<(string Name, string Url)> CollectLineRows()
    {
        var primary = BaseBox.Text.Trim();
        var rows = new List<(string, string)>();
        foreach (var row in LineList.Children.OfType<Grid>())
        {
            var boxes = row.Children.OfType<TextBox>()
                .OrderBy(Grid.GetColumn)
                .ToList();
            if (boxes.Count < 2)
            {
                continue;
            }
            var name = boxes[0].Text.Trim();
            var url = boxes[1].Text.Trim();
            if (url.Length > 0 && url != primary && rows.All(item => item.Item2 != url))
            {
                rows.Add((name, url));
            }
        }
        return rows;
    }

    private List<string> CollectLines() => CollectLineRows().Select(row => row.Url).ToList();

    /// <summary>线路别名以 URL 为键；空别名不存。</summary>
    private Dictionary<string, string> CollectLineNames(List<string> lines)
    {
        var names = new Dictionary<string, string>(StringComparer.Ordinal);
        var primary = BaseBox.Text.Trim();
        var primaryName = MainLineNameBox.Text.Trim();
        if (primary.Length > 0 && primaryName.Length > 0)
        {
            names[primary] = primaryName;
        }
        foreach (var (name, url) in CollectLineRows())
        {
            if (name.Length > 0 && lines.Contains(url))
            {
                names[url] = name;
            }
        }
        return names;
    }

    /// <summary>卡片上的一行地址：多目录时显示数量 + 第一个路径；多线路时显示线路数。</summary>
    private static string AddressSummary(SourceConfig source)
    {
        if (source.Kind is "p115" or "quark")
        {
            return string.IsNullOrWhiteSpace(source.Account)
                ? "网盘 · 未登录"
                : $"网盘 · {source.Account}";
        }
        var paths = source.Paths?.Where(path => !string.IsNullOrWhiteSpace(path)).ToList()
                    ?? new List<string>();
        if (source.Kind is "local" or "strm" && paths.Count > 1)
        {
            return $"{paths.Count} 个文件夹 · {paths[0]}";
        }

        var lines = source.AllLines;
        if (lines.Count > 1)
        {
            return $"{source.Base} · {lines.Count} 条线路";
        }
        return source.Base;
    }

    /// <summary>拖动排序：按下卡片、移动超过阈值、松手时换位置。</summary>
    private Point _sourceDragStart;
    private SourceCard? _sourceDragCard;
    private bool _sourceDragging;
    private FrameworkElement? _dragSourceCardVisual;
    private FrameworkElement? _dragHoverCardVisual;
    private Point _dragGhostOffset;
    /// <summary>
    /// 拖动开始时各卡片槽位（按位置记录，不随重排动画变化）。
    /// 落点按槽位算，卡片滑动时命中的旧位置不会造成来回跳。
    /// </summary>
    private List<(SourceCard Card, Rect Bounds)>? _cardSlots;

    private void OnSourceGridPreviewMouseDown(object sender, MouseButtonEventArgs e)
    {
        _sourceDragStart = e.GetPosition(SourceGrid);
        _sourceDragCard = (e.OriginalSource as FrameworkElement)?.DataContext as SourceCard;
        _sourceDragging = false;
    }

    private void OnSourceGridPreviewMouseMove(object sender, MouseEventArgs e)
    {
        if (e.LeftButton != MouseButtonState.Pressed || _sourceDragCard is null)
        {
            return;
        }

        var position = e.GetPosition(SourceGrid);
        if (!_sourceDragging &&
            Math.Abs(position.X - _sourceDragStart.X) < 8 &&
            Math.Abs(position.Y - _sourceDragStart.Y) < 8)
        {
            return;
        }

        if (!_sourceDragging)
        {
            _sourceDragging = true;
            Cursor = Cursors.SizeAll;
            // 卡片本身是 Hand 光标，拖动时用 ForceCursor 让整个网格压过子元素的设置。
            SourceGrid.Cursor = Cursors.SizeAll;
            SourceGrid.ForceCursor = true;

            // 捕获鼠标：拖到卡片网格外松手也要收到 MouseUp，
            // 否则 ghost、半透明卡片和 SizeAll 光标都会留在界面上。
            SourceGrid.CaptureMouse();
            _cardSlots = CaptureCardSlots();
            _dragSourceCardVisual = CardContainer(_sourceDragCard.Id);
            if (_dragSourceCardVisual is not null)
            {
                _dragSourceCardVisual.Opacity = 0.35;
                _dragGhostOffset = e.GetPosition(_dragSourceCardVisual);
                ShowDragGhost(_dragSourceCardVisual);
            }
        }

        // 快照跟着鼠标走。
        var layerPoint = e.GetPosition(DragLayer);
        Canvas.SetLeft(DragGhost, layerPoint.X - _dragGhostOffset.X);
        Canvas.SetTop(DragGhost, layerPoint.Y - _dragGhostOffset.Y);

        // 经过别的源就实时让位：按最近槽位判断，鼠标停在某一格时
        // 换过去后那一格正好是拖着的这张卡，不会再来回换。
        if (_cardSlots is { Count: > 0 } slots)
        {
            SourceCard? target = null;
            var best = double.MaxValue;
            foreach (var (card, bounds) in slots)
            {
                var dx = position.X - (bounds.Left + bounds.Width / 2);
                var dy = position.Y - (bounds.Top + bounds.Height / 2);
                var distance = dx * dx + dy * dy;
                if (distance < best)
                {
                    best = distance;
                    target = card;
                }
            }

            if (target is not null && target.Id != _sourceDragCard.Id &&
                SameGroup(_sourceDragCard.Id, target.Id))
            {
                MoveSource(_sourceDragCard.Id, target.Id);
            }
        }
    }

    /// <summary>把卡片截成一张图，作为拖动时跟随鼠标的「快照」。</summary>
    private void ShowDragGhost(FrameworkElement source)
    {
        var width = source.ActualWidth;
        var height = source.ActualHeight;
        if (width < 1 || height < 1)
        {
            return;
        }

        var dpi = VisualTreeHelper.GetDpi(source);
        var bitmap = new RenderTargetBitmap(
            (int)Math.Ceiling(width * dpi.DpiScaleX),
            (int)Math.Ceiling(height * dpi.DpiScaleY),
            96 * dpi.DpiScaleX,
            96 * dpi.DpiScaleY,
            PixelFormats.Pbgra32);
        bitmap.Render(source);

        DragGhost.Width = width;
        DragGhost.Height = height;
        DragGhost.Background = new ImageBrush(bitmap) { Stretch = Stretch.Fill };
        DragGhost.Visibility = Visibility.Visible;
    }

    private void HideDragGhost()
    {
        DragGhost.Visibility = Visibility.Collapsed;
        DragGhost.Background = null;
    }

    private static void RestoreCardVisual(FrameworkElement? element)
    {
        if (element is null)
        {
            return;
        }

        element.Opacity = 1;
        element.RenderTransform = Transform.Identity;
    }

    private FrameworkElement? CardContainer(string id)
    {
        for (var i = 0; i < SourceGrid.Items.Count; i++)
        {
            if (SourceGrid.ItemContainerGenerator.ContainerFromIndex(i) is FrameworkElement element &&
                element.DataContext is SourceCard card && card.Id == id)
            {
                return element;
            }
        }

        return null;
    }

    /// <summary>记录每张卡片重排前的位置，用来做位移动画。</summary>
    private Dictionary<string, Point> CaptureCardPositions()
    {
        var map = new Dictionary<string, Point>();
        for (var i = 0; i < SourceGrid.Items.Count; i++)
        {
            if (SourceGrid.ItemContainerGenerator.ContainerFromIndex(i) is FrameworkElement element &&
                element.DataContext is SourceCard card)
            {
                map[card.Id] = element.TranslatePoint(new Point(0, 0), SourceGrid);
            }
        }

        return map;
    }

    /// <summary>重排后从旧位置滑到新位置，而不是瞬间跳过去。</summary>
    private void AnimateReorder(Dictionary<string, Point> before)
    {
        SourceGrid.UpdateLayout();
        for (var i = 0; i < SourceGrid.Items.Count; i++)
        {
            if (SourceGrid.ItemContainerGenerator.ContainerFromIndex(i) is not FrameworkElement element ||
                element.DataContext is not SourceCard card ||
                !before.TryGetValue(card.Id, out var old))
            {
                continue;
            }

            var now = element.TranslatePoint(new Point(0, 0), SourceGrid);
            var dx = old.X - now.X;
            var dy = old.Y - now.Y;
            if (Math.Abs(dx) < 0.5 && Math.Abs(dy) < 0.5)
            {
                continue;
            }

            var transform = new TranslateTransform(dx, dy);
            element.RenderTransform = transform;
            var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
            var duration = TimeSpan.FromMilliseconds(240);
            transform.BeginAnimation(TranslateTransform.XProperty,
                new DoubleAnimation(0, duration) { EasingFunction = ease });
            transform.BeginAnimation(TranslateTransform.YProperty,
                new DoubleAnimation(0, duration) { EasingFunction = ease });
        }
    }

    private void OnSourceGridPreviewMouseUp(object sender, MouseButtonEventArgs e)
    {
        var dragging = _sourceDragging;
        var source = _sourceDragCard;
        _sourceDragging = false;
        _sourceDragCard = null;
        _cardSlots = null;
        SourceGrid.ForceCursor = false;
        SourceGrid.Cursor = null;
        Cursor = Cursors.Arrow;

        if (SourceGrid.IsMouseCaptured)
        {
            SourceGrid.ReleaseMouseCapture();
        }

        RestoreCardVisual(_dragSourceCardVisual);
        RestoreCardVisual(_dragHoverCardVisual);
        _dragSourceCardVisual = null;
        _dragHoverCardVisual = null;
        HideDragGhost();

        // 没拖动就是单击：整张卡片都能进这个源的媒体首页（编辑 / 删除按钮除外）。
        if (!dragging)
        {
            if (source is not null && !IsInsideButton(e.OriginalSource as DependencyObject))
            {
                (Window.GetWindow(this) as MainWindow)?.OpenSourceById(source.Id);
                e.Handled = true;
            }
            return;
        }

        if (source is null)
        {
            return;
        }

        var target = NearestCardAt(e.GetPosition(SourceGrid));
        if (target is null || target.Id == source.Id || !SameGroup(source.Id, target.Id))
        {
            return;
        }

        MoveSource(source.Id, target.Id);
        e.Handled = true;
    }

    /// <summary>点击落在这张卡片自己的编辑 / 删除按钮上时，交给按钮处理。</summary>
    private static bool IsInsideButton(DependencyObject? node)
    {
        for (; node is not null; node = VisualTreeHelper.GetParent(node))
        {
            if (node is System.Windows.Controls.Primitives.ButtonBase)
            {
                return true;
            }
        }
        return false;
    }

    /// <summary>捕获被系统抢走（Alt+Tab、弹窗）时按取消处理，别留下 ghost。</summary>
    private void OnSourceGridLostCapture(object sender, MouseEventArgs e)
    {
        if (!_sourceDragging)
        {
            return;
        }

        _sourceDragging = false;
        _sourceDragCard = null;
        _cardSlots = null;
        SourceGrid.ForceCursor = false;
        SourceGrid.Cursor = null;
        Cursor = Cursors.Arrow;
        RestoreCardVisual(_dragSourceCardVisual);
        RestoreCardVisual(_dragHoverCardVisual);
        _dragSourceCardVisual = null;
        _dragHoverCardVisual = null;
        HideDragGhost();
    }

    /// <summary>记录拖动开始时每张卡片的位置，作为固定的落点槽位（分组标题不算）。</summary>
    private List<(SourceCard Card, Rect Bounds)> CaptureCardSlots()
    {
        var slots = new List<(SourceCard, Rect)>();
        for (var i = 0; i < SourceGrid.Items.Count; i++)
        {
            if (SourceGrid.ItemContainerGenerator.ContainerFromIndex(i) is not FrameworkElement element ||
                element.DataContext is not SourceCard card)
            {
                continue;
            }

            var topLeft = element.TranslatePoint(new Point(0, 0), SourceGrid);
            slots.Add((card, new Rect(topLeft, new Size(element.ActualWidth, element.ActualHeight))));
        }

        return slots;
    }

    /// <summary>离这个点最近的槽位现在是哪张卡。</summary>
    private SourceCard? NearestCardAt(Point point)
    {
        if (_cardSlots is not { Count: > 0 } slots)
        {
            return null;
        }

        SourceCard? nearest = null;
        var best = double.MaxValue;
        foreach (var (card, bounds) in slots)
        {
            var dx = point.X - (bounds.Left + bounds.Width / 2);
            var dy = point.Y - (bounds.Top + bounds.Height / 2);
            var distance = dx * dx + dy * dy;
            if (distance < best)
            {
                best = distance;
                nearest = card;
            }
        }

        return nearest;
    }

    /// <summary>
    /// 自检：指针停在第三张卡片不动，换过去后应该认出「就是自己」，不会来回跳。
    /// </summary>
    public void RunDragStabilityTest()
    {
        SourceGrid.UpdateLayout();
        var attempt = CaptureCardSlots();
        if (attempt.Count < 3)
        {
            Services.Trace.Write("drag test card skipped");
            return;
        }

        var before = string.Join(" | ", AppServices.Instance.Settings.Sources.Select(x => x.Name));
        _cardSlots = attempt;
        var drag = _cardSlots[0].Card;
        var bounds = _cardSlots[2].Bounds;
        var point = new Point(bounds.Left + bounds.Width / 2, bounds.Top + bounds.Height / 2);
        var first = NearestCardAt(point);
        if (first is not null)
        {
            MoveSource(drag.Id, first.Id);
        }

        SourceGrid.UpdateLayout();
        var second = NearestCardAt(point);
        var after = string.Join(" | ", AppServices.Instance.Settings.Sources.Select(x => x.Name));
        Services.Trace.Write($"drag test card before={before} first={first?.Id} " +
                             $"second={second?.Id} drag={drag.Id} order={after} " +
                             $"stable={second?.Id == drag.Id}");
        _cardSlots = null;
    }

    /// <summary>分组是按类型分的，跨组拖动没有意义；只允许同组换位。</summary>
    private static bool SameGroup(string id, string targetId)
    {
        var sources = AppServices.Instance.Settings.Sources;
        var first = sources.FirstOrDefault(s => s.Id == id);
        var second = sources.FirstOrDefault(s => s.Id == targetId);
        return first is not null && second is not null &&
               HttpKinds.Contains(first.Kind) == HttpKinds.Contains(second.Kind);
    }

    /// <summary>把 id 挪到 targetId 的位置，顺序写回设置并刷新两侧列表。</summary>
    private void MoveSource(string id, string targetId)
    {
        var sources = AppServices.Instance.Settings.Sources;
        var from = sources.FindIndex(s => s.Id == id);
        var to = sources.FindIndex(s => s.Id == targetId);
        if (from < 0 || to < 0 || from == to)
        {
            return;
        }

        var before = CaptureCardPositions();
        var item = sources[from];
        sources.RemoveAt(from);
        sources.Insert(to, item);
        AppServices.Instance.Settings.Save();
        Services.Trace.Write("source order " + string.Join(" | ", sources.Select(x => x.Name)));

        RefreshSources();
        (Window.GetWindow(this) as MainWindow)?.RefreshSourceStatus();
        Dispatcher.BeginInvoke(() =>
        {
            AnimateReorder(before);

            // 刷新会重建卡片容器，拖动中的那张要重新压暗。
            if (_sourceDragging && _sourceDragCard is { } dragged)
            {
                _dragSourceCardVisual = CardContainer(dragged.Id);
                if (_dragSourceCardVisual is not null)
                {
                    _dragSourceCardVisual.Opacity = 0.35;
                }
            }
        }, DispatcherPriority.Loaded);
    }

    /// <summary>左侧列表拖动排序后，这里跟着换顺序。</summary>
    public void ReloadOrder() => RefreshSources();

    private void RefreshSources()
    {
        var services = AppServices.Instance;
        var sources = services.Settings.Sources;
        var connections = services.Connections;

        var items = new List<object>();
        var media = sources.Where(s => HttpKinds.Contains(s.Kind)).ToList();
        var storage = sources.Where(s => !HttpKinds.Contains(s.Kind)).ToList();
        if (media.Count > 0)
        {
            items.Add(new SourceSection("媒体服务器"));
            items.AddRange(media.Select(s => MapCard(s, connections)));
        }
        if (storage.Count > 0)
        {
            items.Add(new SourceSection("本地与网络存储"));
            items.AddRange(storage.Select(s => MapCard(s, connections)));
        }
        SourceGrid.ItemsSource = items;

        var ok = connections.Count(c => c.Ok);
        EmptyState.Visibility = sources.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        ReconnectButton.IsEnabled = sources.Count > 0;

        StatusText.Text = sources.Count == 0
            ? ""
            : ok == sources.Count
                ? $"{sources.Count} 个服务器 · 全部已连接"
                : $"{sources.Count} 个服务器 · {ok} 个已连接";
    }

    /// <summary>只有走 HTTP 的服务器有线路；挂载类源的 Base 是路径，不能切。</summary>
    private static readonly HashSet<string> HttpKinds = new(StringComparer.Ordinal)
    {
        "fnos", "feiniu", "emby", "jellyfin", "plex",
    };

    /// <summary>源卡片的一行数据：别名 / 统计 / 在线点 / 失败原因。</summary>
    private SourceCard MapCard(SourceConfig source, IReadOnlyList<SourceConnection> connections)
    {
        var connection = connections.FirstOrDefault(c => c.Id == source.Id);
        var connected = connection is { Ok: true };
        var http = HttpKinds.Contains(source.Kind);
        var hasLines = http && source.AllLines.Count > 1;
        var lineName = _lineNames.TryGetValue(source.Id, out var name) && name.Length > 0
            ? name
            : source.LineNames?.TryGetValue(source.Base, out var custom) == true &&
              !string.IsNullOrWhiteSpace(custom)
                ? custom
                : ShortAddress(source.Base);
        var subtitle = http ? lineName : AddressSummary(source);

        var countsText = _stats.TryGetValue(source.Id, out var counts) ? counts.DisplayText : null;
        string? hint = null;
        if (connection is { Connecting: true })
        {
            hint = "正在连接…";
        }
        else if (connection is { Ok: false })
        {
            hint = "连接失败：" + (connection.Error ?? "未知错误");
        }

        var scrape = _scrapeStates.GetValueOrDefault(source.Id);
        var scrapeText = scrape.Busy ? "刮削中…" : scrape.Text;
        return new SourceCard
        {
            Id = source.Id,
            Name = source.Name,
            IconPath = SourceIcons.Pack(source.Kind),
            ScrapeVisibility = source.Kind == "strm" ? Visibility.Visible : Visibility.Collapsed,
            Base = subtitle,
            BaseTip = http ? source.Base : subtitle,
            BaseVisibility = hasLines ? Visibility.Collapsed : Visibility.Visible,
            LineChipVisibility = hasLines ? Visibility.Visible : Visibility.Collapsed,
            LineChipText = lineName,
            LineCountText = $"· {source.AllLines.Count} 条",
            LineTip = "当前线路：" + source.Base,
            CountsText = countsText ?? "",
            CountsVisibility = countsText is null ? Visibility.Collapsed : Visibility.Visible,
            HintText = hint ?? "",
            HintVisibility = hint is null ? Visibility.Collapsed : Visibility.Visible,
            ScrapeStatusText = scrape.Busy ? scrapeText : ShortScrapeMessage(scrapeText, scrape.Error),
            ScrapeStatusTip = scrapeText,
            ScrapeStatusVisibility = string.IsNullOrEmpty(scrapeText)
                ? Visibility.Collapsed : Visibility.Visible,
            ScrapeStatusBrush = (Brush)Application.Current.Resources[
                scrape.Error ? "DangerBrush" : "FaintBrush"]!,
            ScrapeEnabled = !scrape.Busy,
            DotBrush = (Brush)Application.Current.Resources[connected ? "SuccessBrush" : "FaintBrush"]!,
            DotTip = connected ? "在线" : "未连接",
        };
    }

    /// <summary>
    /// 卡片副标题（当前线路别名）和库统计：先读缓存立即显示，再在后台刷新。
    /// 统计接口拿不到就保持空，不画 0 占位。
    /// </summary>
    private async Task RefreshCardDataAsync()
    {
        var generation = ++_cardDataGeneration;
        var services = AppServices.Instance;
        var sources = services.Settings.Sources.ToList();
        var connections = services.Connections.ToList();
        var cacheDir = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "dvplayer");

        // 缓存和线路别名都是本地计算，先一次性读出来让卡片立刻完整。
        var cached = await Task.Run(() => sources
            .Select(source => (source.Id, Result: MediaCore.CachedSourceCounts(source, cacheDir)))
            .Where(item => item.Result.Ok && item.Result.Data is { IsEmpty: false })
            .ToDictionary(item => item.Id, item => item.Result.Data!));
        if (generation != _cardDataGeneration)
        {
            return;
        }

        var names = await Task.Run(() => sources
            .Where(source => HttpKinds.Contains(source.Kind))
            .Select(source => (source.Id, Result: MediaCore.InspectLines(source)))
            .Where(item => item.Result.Ok && item.Result.Data is not null)
            .ToDictionary(
                item => item.Id,
                item => item.Result.Data!.Lines.FirstOrDefault(line => line.Current)?.Name ?? ""));
        if (generation != _cardDataGeneration)
        {
            return;
        }

        await Dispatcher.InvokeAsync(() =>
        {
            if (generation != _cardDataGeneration)
            {
                return;
            }
            // 只剔除已删除的源；拉取失败（没有缓存）的源保留上次成功值，
            // 和 macOS / Android 的「按存活 id 过滤 + 增量更新」对齐，
            // 避免一次统计失败把整行数字抹掉、下次刷新又跳出来。
            var live = sources.Select(source => source.Id).ToHashSet();
            foreach (var id in _stats.Keys.Where(id => !live.Contains(id)).ToList())
            {
                _stats.Remove(id);
            }
            foreach (var (id, counts) in cached)
            {
                _stats[id] = counts;
            }
            _lineNames = names;
            RefreshSources();
        });

        // 一轮建连还没结束就别统计：每连上一个源都会触发这里，等状态落定再拉。
        if (connections.Any(connection => connection.Connecting))
        {
            return;
        }

        var targets = sources
            .Where(source => HttpKinds.Contains(source.Kind) &&
                             connections.FirstOrDefault(c => c.Id == source.Id) is { Ok: true })
            .ToList();
        if (targets.Count == 0)
        {
            return;
        }

        var tasks = targets
            .Select(source => Task.Run(() =>
                (source.Id, Result: MediaCore.SourceCounts(source, cacheDir))))
            .ToArray();
        var results = await Task.WhenAll(tasks);
        if (generation != _cardDataGeneration)
        {
            return;
        }

        var fresh = results
            .Where(item => item.Result.Ok && item.Result.Data is { IsEmpty: false })
            .ToDictionary(item => item.Id, item => item.Result.Data!);
        if (fresh.Count == 0)
        {
            return;
        }
        await Dispatcher.InvokeAsync(() =>
        {
            if (generation != _cardDataGeneration)
            {
                return;
            }
            foreach (var (id, counts) in fresh)
            {
                _stats[id] = counts;
            }
            RefreshSources();
        });
    }

    /// <summary>工具条的「添加」：先选类型，再展开对应表单；已经展开时当作收起。</summary>
    private void OnAddPickClick(object sender, RoutedEventArgs e)
    {
        if (AddPanel.Visibility == Visibility.Visible)
        {
            CloseAddPanel();
            return;
        }

        if (Window.GetWindow(this) is not MainWindow window)
        {
            return;
        }

        // 服务器页只加网盘 / NAS 与媒体服务器；直播去直播页加。
        var kind = AddSourceDialog.Pick(window,
            new[] { SourceKindGroup.Storage, SourceKindGroup.Media });
        if (kind is null)
        {
            return;
        }

        ShowAddForm(kind);
    }

    /// <summary>按弹框选定的类型展开添加表单（切页过来时也走这里）。</summary>
    public void ShowAddForm(string kind)
    {
        // 这一定是「添加」路径：把可能残留的编辑态清掉，
        // UpdateKindUi 里的网盘登录接线才认得出该走添加分支。
        _editingId = null;
        ResetAddPanel();
        SelectKind(kind);
        if (SelectedKind() is "local" or "strm" && string.IsNullOrWhiteSpace(NameBox.Text))
        {
            NameBox.Text = "本地文件夹";
        }
        AddPanel.Visibility = Visibility.Visible;
        AnimateFormIn();
        NameBox.Focus();
    }

    private void OnCancelAddClick(object sender, RoutedEventArgs e) => CloseAddPanel();

    /// <summary>点表单外收起（卡片下的透明命中层，不再垫遮罩）；和「取消」同一条路径。</summary>
    private void OnFormScrimClick(object sender, MouseButtonEventArgs e) => CloseAddPanel();

    /// <summary>展开 / 收起「高级选项」（item 274 分组）：备用线路、联网刮削、代理、
    /// 海报墙这些可选项折在这里；必填常用项在基础区常显，不受影响。</summary>
    private void OnAdvancedToggleClick(object sender, RoutedEventArgs e) =>
        SetAdvancedExpanded(AdvancedPanel.Visibility != Visibility.Visible);

    /// <summary>设置「高级选项」的展开状态，并同步箭头方向与文案。</summary>
    private void SetAdvancedExpanded(bool expanded)
    {
        if (AdvancedPanel is null)
        {
            return;
        }
        AdvancedPanel.Visibility = expanded ? Visibility.Visible : Visibility.Collapsed;
        if (AdvancedChevron is not null)
        {
            // E76C = 右箭头（收起），E70D = 下箭头（展开），与 Segoe MDL2 惯例一致。
            AdvancedChevron.Text = expanded ? "\uE70D" : "\uE76C";
        }
        if (AdvancedToggleLabel is not null)
        {
            AdvancedToggleLabel.Text = expanded ? "收起高级选项" : "高级选项";
        }
    }

    /// <summary>弹层扩到整个应用窗口：ContentFrame 左边距让侧栏（224/0）、上边距让
    /// 顶栏（52/0），页面根网格自己还有 32/18 边距——固定负边距盖不全这些（Owner
    /// 274 验收反馈：居中和投影要和选类型窗口一样相对应用窗口，而不是服务器页面
    /// 内容区）。显示时量弹层在窗口坐标里的 rect，用负边距一次补平盖满整窗；透明
    /// 命中层的模态语义和 picker 一致（表单开着时点卡片外收起）。</summary>
    private void LayoutFormOverlayToWindow()
    {
        var window = Window.GetWindow(this);
        // 量页面根网格（随页面一起布局，弹层 Collapsed 时也有 rect）而不是弹层自己：
        // 弹层未布局时 ActualWidth 还是 0，量不到。
        var root = System.Windows.Media.VisualTreeHelper.GetParent(FormOverlay)
                   as FrameworkElement;
        if (window is null || root is null || root.ActualWidth <= 0) return;
        var topLeft = root.TranslatePoint(new Point(0, 0), window);
        var topRight = root.TranslatePoint(new Point(root.ActualWidth, 0), window);
        FormOverlay.Margin = new Thickness(
            -topLeft.X, -topLeft.Y,
            -(window.ActualWidth - topRight.X), 0);
    }

    /// <summary>弹层 resize 重挂挂在哪个窗口上（null = 没挂）。LayoutFormOverlayToWindow
    /// 是一次性量测：弹层开着拖窗口边框 / 跨屏 DPI 变化都不会重算，overlay 尺寸会
    /// stale（评审 L1）。表单打开时挂、收起或页面卸载时摘，不留悬挂引用。</summary>
    private Window? _overlayResizeWindow;

    private void AttachResizeRelayout()
    {
        var window = Window.GetWindow(this);
        if (window is null || ReferenceEquals(_overlayResizeWindow, window)) return;
        DetachResizeRelayout();
        window.SizeChanged += OnOverlayWindowResized;
        _overlayResizeWindow = window;
    }

    private void DetachResizeRelayout()
    {
        if (_overlayResizeWindow is null) return;
        _overlayResizeWindow.SizeChanged -= OnOverlayWindowResized;
        _overlayResizeWindow = null;
    }

    private void OnOverlayWindowResized(object sender, SizeChangedEventArgs e)
    {
        // 量测补平重跑一遍：resize 后弹层照旧盖满整窗、居中基准跟窗。
        LayoutFormOverlayToWindow();
    }

    /// <summary>表单从类型弹框的位置翻转进来：横向缩放到 1，读起来像翻到背面。</summary>
    private void AnimateFormIn()
    {
        LayoutFormOverlayToWindow();
        AttachResizeRelayout();
        AddPanel.RenderTransformOrigin = new Point(0.5, 0.5);
        var scale = new ScaleTransform(0.04, 1);
        AddPanel.RenderTransform = scale;
        scale.BeginAnimation(ScaleTransform.ScaleXProperty,
            new DoubleAnimation(0.04, 1, TimeSpan.FromMilliseconds(260))
            {
                EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut },
            });
    }

    /// <summary>收起表单并回到「新增」状态。</summary>
    private void CloseAddPanel()
    {
        DetachResizeRelayout();
        AddPanel.Visibility = Visibility.Collapsed;
        AddStatus.Text = "";
        _editingId = null;
        ResetAddPanel();
    }

    private void ResetAddPanel()
    {
        AddTitle.Text = "添加";
        AddSubmitButton.Content = "添加并连接";
        AddStatus.Text = "";
        NameBox.Text = string.Empty;
        BaseBox.Text = DefaultBase;
        LocalPathList.Children.Clear();
        AddLocalPathRow(string.Empty);
        LineList.Children.Clear();
        MainLineNameBox.Text = string.Empty;
        UserBox.Text = string.Empty;
        PassBox.Password = string.Empty;
        ProxyBox.Text = string.Empty;
        CloudLoginPanel.Reset();
        ResetPlexLogin();
        LoadCollageOptions(null);
        // 新增路径：高级选项默认折叠（item 274）。编辑路径在 StartEdit 里按已有值决定。
        SetAdvancedExpanded(false);
        SelectKind("fnos");
    }

    // —— Plex 网页登录 ——

    /// <summary>
    /// 登录 Plex：向核心要一个 PIN，打开官方页面，然后轮询到授权成功。
    /// 地址与令牌由核心给出，界面不拼接。
    /// </summary>
    private async void OnPlexSignInClick(object sender, RoutedEventArgs e)
    {
        if (_plexSession is not null)
        {
            // 再点一次就是取消：先让核心丢掉会话，再清界面。
            ResetPlexLogin();
            PlexSignInButton.Content = "登录 Plex";
            SetPlexStatus("已取消登录。");
            return;
        }

        PlexSignInButton.IsEnabled = false;
        // PlexLoginStart 是阻塞 P/Invoke（向 plex.tv 申请 PIN，最长 ~15s）：
        // 挪到线程池，不能压着 UI 线程，否则整个窗口冻结。
        var start = await Task.Run(() => MediaCore.PlexLoginStart("DV Player"));
        PlexSignInButton.IsEnabled = true;
        if (!start.Ok || start.Data is not { } begun)
        {
            SetPlexStatus("无法开始登录：" + (start.Error ?? "未知错误"), error: true);
            return;
        }

        _plexSession = begun.Session;
        PlexSignInButton.Content = "取消登录";
        SetPlexStatus("已在浏览器打开 Plex 授权页，请在网页上确认后回到这里。");

        // 只打开核心给出的官方地址，不做任何改写或拼接。
        OpenBrowser(begun.AuthUrl);
        await PollPlexLoginAsync(begun.Session, Math.Max(begun.PollAfterMs, 1000));
    }

    /// <summary>按核心给的间隔轮询，直到授权、过期或用户取消。</summary>
    private async Task PollPlexLoginAsync(string session, int firstDelayMs)
    {
        _plexPolling?.Cancel();
        _plexPolling?.Dispose();
        _plexPolling = new CancellationTokenSource();
        var token = _plexPolling.Token;

        var delay = firstDelayMs;
        while (!token.IsCancellationRequested && _plexSession == session)
        {
            try
            {
                await Task.Delay(delay, token).ConfigureAwait(true);
            }
            catch (OperationCanceledException)
            {
                return;
            }

            if (_plexSession != session)
            {
                return;
            }

            // PlexLoginPoll 是阻塞 P/Invoke（轮询 PIN + 资源发现，最长 ~30s）：
            // 挪到线程池；续体仍回 UI 上下文（ConfigureAwait(true)），下面的界面更新都在 UI 线程。
            var poll = await Task.Run(() => MediaCore.PlexLoginPoll(session));
            if (!poll.Ok || poll.Data is not { } state)
            {
                // 一次网络抖动不该让整次登录作废：PIN 有 5 分钟，退避重试。
                // 只有会话失效 / 需要重新授权才结束（和 mac 的 isFatalForLogin 同一条）。
                var error = poll.Error ?? "未知错误";
                if (!IsFatalPlexError(error))
                {
                    SetPlexStatus("网络暂时不可用，正在重试…", error: false);
                    delay = Math.Clamp(delay * 2, 1500, 5000);
                    continue;
                }

                SetPlexStatus("登录状态读取失败：" + error, error: true);
                EndPlexSession();
                return;
            }

            if (state.IsAuthorized)
            {
                // 授权是在浏览器里点的：把窗口拉回前台，等同于「验证后跳回程序」。
                Window.GetWindow(this)?.Activate();
                FillPlexServers(state.Servers);
                EndPlexSession();
                return;
            }

            if (state.IsExpired)
            {
                SetPlexStatus("登录已超时，请重新点「登录 Plex」。", error: true);
                EndPlexSession();
                return;
            }

            delay = Math.Clamp(state.PollAfterMs, 1000, 30000);
        }
    }

    /// <summary>
    /// 轮询错误里哪些是致命的：会话失效 / 需要重新授权 / 参数错误。
    /// 其余（超时、网络、限流、上游 5xx）都继续等，和 mac `isFatalForLogin` 一致。
    /// </summary>
    private static bool IsFatalPlexError(string error) =>
        error.StartsWith("SESSION_UNKNOWN", StringComparison.Ordinal)
        || error.StartsWith("NEEDS_AUTH", StringComparison.Ordinal)
        || error.StartsWith("INVALID_ARGUMENT", StringComparison.Ordinal);

    /// <summary>登录成功：填下拉框并选第一台在线服务器。</summary>
    private void FillPlexServers(List<PlexServerDto> servers)
    {
        _plexServers = servers ?? new List<PlexServerDto>();
        PlexServerBox.Items.Clear();
        foreach (var server in _plexServers)
        {
            var label = server.Name;
            if (!server.Online)
            {
                label += "（离线）";
            }
            if (!server.Owned)
            {
                label += "（共享）";
            }
            // 「名称 · N 条线路」：选之前就能看出这台服务器给了几个可用地址。
            label += $" · {PlexLines(server).Count} 条线路";
            PlexServerBox.Items.Add(new ComboBoxItem { Content = label, Tag = server });
        }

        if (_plexServers.Count == 0)
        {
            PlexServerPanel.Visibility = Visibility.Collapsed;
            SetPlexStatus("登录成功，但这个账号没有可见的 Plex 服务器。", error: true);
            return;
        }

        PlexServerPanel.Visibility = Visibility.Visible;
        var preferred = _plexServers.FindIndex(server => server.Online);
        PlexServerBox.SelectedIndex = preferred >= 0 ? preferred : 0;
        SetPlexStatus($"已登录，找到 {_plexServers.Count} 台服务器。");
    }

    /// <summary>选服务器就把地址、令牌和备用线路写进表单。</summary>
    private void OnPlexServerChanged(object sender, SelectionChangedEventArgs e)
    {
        if (PlexServerBox?.SelectedItem is not ComboBoxItem { Tag: PlexServerDto server })
        {
            return;
        }

        BaseBox.Text = server.Base;
        // 令牌走密码框：保存逻辑不用第二份，界面也不给它单独的输入框。
        PassBox.Password = server.Token;
        // 备用线路整排重建：LinePanel 在 Plex 下是收起的，但保存时 CollectLines
        // 照样会把这里填的行写进源配置，所以一次登录就把全部线路落盘。
        LineList.Children.Clear();
        foreach (var line in PlexLines(server))
        {
            if (!string.Equals(line, server.Base, StringComparison.OrdinalIgnoreCase))
            {
                AddLineRow(line);
            }
        }
    }

    /// <summary>这台服务器的全部地址：主地址在前，备用线路去空去重。</summary>
    private static List<string> PlexLines(PlexServerDto server)
    {
        var lines = new List<string>();
        if (!string.IsNullOrWhiteSpace(server.Base))
        {
            lines.Add(server.Base);
        }
        foreach (var line in server.Lines ?? new List<string>())
        {
            if (!string.IsNullOrWhiteSpace(line) &&
                !lines.Contains(line, StringComparer.OrdinalIgnoreCase))
            {
                lines.Add(line);
            }
        }
        return lines;
    }

    private void SetPlexStatus(string message, bool error = false)
    {
        if (PlexStatus is null)
        {
            return;
        }
        PlexStatus.Text = message;
        PlexStatus.Visibility = string.IsNullOrEmpty(message) ? Visibility.Collapsed : Visibility.Visible;
        PlexStatus.Foreground = error
            ? (Brush)(TryFindResource("DangerBrush") ?? Brushes.OrangeRed)
            : (Brush)(TryFindResource("MutedBrush") ?? Brushes.Gray);
    }

    /// <summary>结束当前登录（不动界面上的服务器选择，用户可能还要用）。</summary>
    private void EndPlexSession()
    {
        if (_plexSession is { } session)
        {
            // cancel 同为 P/Invoke：核心修复后只是删一条会话表记录、通常瞬回，
            // 但也不在 UI 线程上冒险——丢给线程池，火忘不管（进程退出时会话随之消失）。
            _ = Task.Run(() => MediaCore.PlexLoginCancel(session));
        }
        _plexPolling?.Cancel();
        _plexPolling?.Dispose();
        _plexPolling = null;
        _plexSession = null;
        PlexSignInButton.Content = "登录 Plex";
    }

    /// <summary>彻底复位：取消登录、清服务器列表、清状态行。</summary>
    private void ResetPlexLogin()
    {
        EndPlexSession();
        _plexServers = new List<PlexServerDto>();
        if (PlexServerBox is not null)
        {
            PlexServerBox.Items.Clear();
        }
        if (PlexServerPanel is not null)
        {
            PlexServerPanel.Visibility = Visibility.Collapsed;
        }
        SetPlexStatus(string.Empty);
    }

    /// <summary>用系统浏览器打开核心给出的登录页；失败时给提示而不是静默。</summary>
    private static void OpenBrowser(string url)
    {
        try
        {
            System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(url)
            {
                UseShellExecute = true,
            });
        }
        catch (Exception)
        {
            // 打不开浏览器不算致命：页面地址仍可从状态行提示，用户可以手动打开。
        }
    }

    private void OnCollageEnabledChanged(object sender, RoutedEventArgs e)
    {
        if (LibraryCollageStylePanel is not null)
            LibraryCollageStylePanel.Visibility = LibraryCollageSwitch.IsChecked == true
                ? Visibility.Visible : Visibility.Collapsed;
    }

    private void LoadCollageOptions(string? sourceId)
    {
        var options = AppServices.Instance.Settings.CollageFor(sourceId);
        LibraryCollageSwitch.IsChecked = options.Enabled;
        var selected = LibraryCollageStyleBox.Items.OfType<ComboBoxItem>()
            .FirstOrDefault(item => string.Equals(item.Tag as string, options.Style,
                StringComparison.Ordinal));
        LibraryCollageStyleBox.SelectedItem = selected ?? LibraryCollageStyleBox.Items[0];
    }

    private void SaveCollageOptions(AppSettings settings, string sourceId)
    {
        settings.LibraryCollages[sourceId] = new LibraryCollageOptions
        {
            Enabled = LibraryCollageSwitch.IsChecked == true,
            Style = (LibraryCollageStyleBox.SelectedItem as ComboBoxItem)?.Tag as string
                    ?? LibraryCollageOptions.Slice,
        };
    }

    /// <summary>截图巡检用：打开「添加服务器」并选中 Plex（只有登录按钮的表单）。</summary>
    public void ShowPlexAddFormForShot() => ShowAddForm("plex");

    /// <summary>截图巡检用：打开 115 / 夸克「添加网盘源」表单（自动出二维码）。</summary>
    public void ShowCloudAddFormForShot(string kind) => ShowAddForm(kind);

    /// <summary>截图巡检用：打开第一个源的编辑表单。</summary>
    public void EditFirstSourceForShot()
    {
        var first = AppServices.Instance.Settings.Sources.FirstOrDefault();
        if (first is not null)
        {
            StartEdit(first.Id, scrollIntoView: false);
        }
    }

    /// <summary>截图巡检用：打开指定类型的「添加服务器」表单。
    /// advanced = 同时展开「高级选项」（核对展开态）；extraRows = 本地 / STRM 类型
    /// 追加的目录行数（核对长表单滚动不裁切）。</summary>
    public void ShowAddFormForShot(string kind, bool advanced = false, int extraRows = 0)
    {
        ShowAddForm(kind);
        if (kind is "local" or "strm")
        {
            for (var i = 0; i < extraRows; i++)
            {
                AddLocalPathRow($@"D:\Movies\dir{i + 2}");
            }
        }
        if (advanced)
        {
            SetAdvancedExpanded(true);
        }
    }

    /// <summary>截图巡检用：把表单居中的几何量写进日志，排查弹层布局偏移用。</summary>
    public void LogFormGeometryForShot()
    {
        var window = Window.GetWindow(this);
        var panelOrigin = window is null
            ? new Point(-1, -1)
            : AddPanel.TranslatePoint(new Point(0, 0), window);
        Services.Trace.Write(
            $"form-geom vp={FormScroller.ViewportHeight:F1} overlayH={FormOverlay.ActualHeight:F1} " +
            $"panelH={AddPanel.ActualHeight:F1} panelW={AddPanel.ActualWidth:F1} " +
            $"panelX={panelOrigin.X:F1} panelY={panelOrigin.Y:F1} " +
            $"win={(window is null ? "null" : $"{window.ActualWidth:F1}x{window.ActualHeight:F1}")}");
    }

    /// <summary>截图巡检用：非模态打开「添加服务器」类型选择对话框。
    /// Pick 走 ShowDialog 会卡住截图流程，这里只 Show 给合成截图用。</summary>
    public AddSourceDialog ShowAddPickerForShot()
    {
        var dialog = new AddSourceDialog(
            new[] { SourceKindGroup.Storage, SourceKindGroup.Media });
        if (Window.GetWindow(this) is Window owner)
        {
            dialog.Owner = owner;
        }
        dialog.Show();
        return dialog;
    }

    private async void OnScrapeClick(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.Tag is not string id) return;
        var settings = AppServices.Instance.Settings;
        var config = settings.Sources.FirstOrDefault(source => source.Id == id);
        if (config is null) return;
        var card = SourceGrid.Items.OfType<SourceCard>().FirstOrDefault(item => item.Id == id);
        SetScrapeState(card, "刮削中…", error: false, busy: true);
        var message = "刮削失败：未知错误";
        var failed = true;
        try
        {
            var offset = 0;
            var total = 0;
            var scraped = 0;
            var skipped = 0;
            while (true)
            {
                var payload = JsonSerializer.Serialize(new
                {
                    config,
                    online = config.OnlineScrape,
                    tmdbApiKey = settings.TmdbApiKey ?? "",
                    language = "zh-CN",
                    proxy = settings.TmdbProxy ?? "",
                    offset,
                    limit = 200,
                }, CoreJson);
                var raw = await Task.Run(() => MediaCore.ScrapeSource(payload));
                JsonNode? root;
                try
                {
                    root = JsonNode.Parse(raw);
                }
                catch (Exception)
                {
                    message = "刮削失败：核心返回不是 JSON";
                    failed = true;
                    break;
                }
                if (root?["ok"]?.GetValue<bool>() != true)
                {
                    message = "刮削失败：" + (root?["error"]?.GetValue<string>() ?? "未知错误");
                    failed = true;
                    break;
                }
                var data = root["data"];
                total = data?["total"]?.GetValue<int>() ?? total;
                scraped += data?["scraped"]?.GetValue<int>() ?? 0;
                skipped += data?["skipped"]?.GetValue<int>() ?? 0;
                var next = data?["nextOffset"]?.GetValue<int>() ?? total;
                var done = data?["done"]?.GetValue<bool>() ?? true;
                if (done)
                {
                    message = "已刮削 " + scraped + " 条" +
                              (skipped > 0 ? "，跳过 " + skipped + " 条" : "");
                    failed = false;
                    break;
                }
                if (next <= offset)
                {
                    message = "刮削失败：批次进度没有前进";
                    failed = true;
                    break;
                }
                offset = next;
                SetScrapeState(card, $"刮削中 {offset}/{total}…", error: false, busy: true);
            }
        }
        catch (Exception ex)
        {
            message = "刮削失败：" + ex.Message;
            failed = true;
        }
        finally
        {
            SetScrapeState(card, message, failed, busy: false);
        }
    }

    /// <summary>失败原因可能带长路径：卡片只显示「原因」，完整文本进 ToolTip。</summary>
    private static string ShortScrapeMessage(string text, bool error)
    {
        if (!error) return text;
        var index = text.LastIndexOf('：');
        return index > 6 ? text[..index].TrimEnd('：') : text;
    }

    /// <summary>更新卡片就地反馈，并记住状态供卡片重建后恢复。</summary>
    private void SetScrapeState(SourceCard? card, string text, bool error, bool busy)
    {
        if (card is null) return;
        _scrapeStates[card.Id] = (text, error, busy);
        card.SetScrapeState(
            busy ? text : ShortScrapeMessage(text, error), text, error, busy);
    }

    private void OnEditClick(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: string id })
        {
            StartEdit(id, scrollIntoView: true);
        }
    }

    /// <summary>编辑：把现有源填回表单，密码留空表示不改。</summary>
    private void StartEdit(string id, bool scrollIntoView)
    {
        var source = AppServices.Instance.Settings.Sources.FirstOrDefault(s => s.Id == id);
        if (source is null)
        {
            return;
        }

        _editingId = id;
        AddPanel.Visibility = Visibility.Visible;
        AnimateFormIn();
        AddTitle.Text = "编辑服务器";
        AddSubmitButton.Content = "保存并连接";

        // 面板是复用的：先清掉上一个源（可能是本地源）留下的路径行，
        // 免得之后切成本地类型时把旧路径保存到当前这个源上。
        LocalPathList.Children.Clear();
        LineList.Children.Clear();

        SelectKind(source.Kind);
        UpdateKindUi();
        if (OnlineScrapeCheck is not null)
        {
            OnlineScrapeCheck.IsChecked = source.OnlineScrape;
        }

        NameBox.Text = source.Name;
        BaseBox.Text = source.Base;
        if (source.Kind is "local" or "strm")
        {
            // UpdateKindUi 刚补的空行不要，下面按保存的路径重建。
            LocalPathList.Children.Clear();
            var paths = source.Paths?.Where(path => !string.IsNullOrWhiteSpace(path)).ToList()
                        ?? new List<string>();
            if (paths.Count == 0 && !string.IsNullOrWhiteSpace(source.Base))
            {
                paths.Add(source.Base);
            }
            if (paths.Count == 0)
            {
                paths.Add(string.Empty);
            }
            foreach (var path in paths)
            {
                AddLocalPathRow(path);
            }
        }
        UserBox.Text = source.Username;
        PassBox.Password = string.Empty;
        ProxyBox.Text = source.Proxy;
        if (source.Kind is "p115" or "quark")
        {
            CloudLoginPanel.SetSource(source.Kind, source.Credential, source.Account, source.Proxy);
        }
        LoadCollageOptions(id);

        MainLineNameBox.Text = source.LineNames?.TryGetValue(source.Base, out var primaryName) == true
            ? primaryName
            : string.Empty;
        foreach (var line in source.Lines?.Where(item => !string.IsNullOrWhiteSpace(item))
                     ?? Enumerable.Empty<string>())
        {
            var alias = source.LineNames?.TryGetValue(line, out var savedName) == true ? savedName : "";
            AddLineRow(line, alias);
        }
        // 高级选项默认折叠；但这个源在代理 / 备用线路 / 别名 / 联网刮削 / 海报墙上已有值时
        // 自动展开，编辑不把已填的数据藏起来（item 274）。
        var hasAdvanced =
            !string.IsNullOrWhiteSpace(source.Proxy) ||
            (source.Lines?.Any(item => !string.IsNullOrWhiteSpace(item)) ?? false) ||
            (source.LineNames?.Count > 0) ||
            source.OnlineScrape ||
            LibraryCollageSwitch.IsChecked == true;
        SetAdvancedExpanded(hasAdvanced);
        // NFS 与 Plex 没有密码框，别留一句「密码留空」让人找。
        AddStatus.Text = SelectedKind() is "nfs" or "plex" ? string.Empty : "密码留空表示不修改。";

        NameBox.Focus();
        if (scrollIntoView)
        {
            AddPanel.BringIntoView();
        }
    }

    private async void OnReconnectClick(object sender, RoutedEventArgs e)
    {
        await ReconnectAsync("已重新连接全部服务器。");
    }

    /// <summary>
    /// 卡片上的线路胶囊：打开线路选择器。类型 / 协议 / 端口 / 测速都在核心算，
    /// 这里只把结果排成行；打开时自动测一轮。
    /// </summary>
    private async void OnLineClick(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string id } button)
        {
            return;
        }

        var source = AppServices.Instance.Settings.Sources.FirstOrDefault(s => s.Id == id);
        if (source is null)
        {
            return;
        }

        _linePopupSourceId = id;
        _lineProbeReport = null;
        _lineProbingId = null;
        _lineProbeGeneration++;
        LinePopupName.Text = source.Name;
        LinePopupStatus.Text = "";
        LineMeasureButton.IsEnabled = true;
        LineAutoButton.IsEnabled = true;
        FillLineRows(source, null);
        LinePopup.PlacementTarget = button;
        LinePopup.IsOpen = true;

        await ProbeLinesAsync(source);
    }

    private void OnLinePopupClosed(object? sender, EventArgs e)
    {
        _linePopupSourceId = null;
        _lineProbeReport = null;
        _lineProbingId = null;
        // 关闭后在途的探测回来时 generation 对不上，结果直接丢弃。
        _lineProbeGeneration++;
    }

    /// <summary>关掉选择器时别把测速结果写到已经换掉的源上。</summary>
    private SourceConfig? CurrentLineSource()
    {
        if (_linePopupSourceId is null)
        {
            return null;
        }

        return AppServices.Instance.Settings.Sources.FirstOrDefault(s => s.Id == _linePopupSourceId);
    }

    private void FillLineRows(SourceConfig source, LineProbeReportDto? report)
    {
        var inspected = MediaCore.InspectLines(source);
        List<LineInfoDto>? lines;
        if (report is not null)
        {
            lines = report.Lines
                .Select(line => new LineInfoDto(
                    line.Url, line.Name, line.Kind, line.KindLabel, line.Scheme,
                    line.Host, line.Port, line.Address, line.Current))
                .ToList();
        }
        else
        {
            lines = inspected.Ok && inspected.Data is not null ? inspected.Data.Lines : null;
        }

        if (lines is null)
        {
            LineItems.ItemsSource = null;
            LinePopupStatus.Text = inspected.Error ?? "无法读取线路";
            return;
        }

        var probed = report is null
            ? new Dictionary<string, ProbedLineDto>(StringComparer.Ordinal)
            : report.Lines.ToDictionary(line => line.Url, StringComparer.Ordinal);

        LineItems.ItemsSource = lines.Select(line =>
        {
            var latency = probed.TryGetValue(line.Url, out var item) ? item : null;
            var latencyText = latency is null
                ? (_lineProbingId is not null ? "检测中…" : "未测速")
                : latency.LatencyMs is int ms
                    ? ms < 1 ? "<1 ms" : $"{ms} ms"
                    : "不可达";
            var light = ThemeService.IsLight;
            var latencyBrush = latency is null
                ? ThemeBrush("FaintBrush")
                : latency.LatencyTone switch
                {
                    "good" => LineGreen,
                    "slow" => LineRemote(light),
                    _ => LineDanger(light),
                };
            var kindBrush = line.Kind switch
            {
                "local" or "strm" => LineGreen,
                "relay" => LineAccent,
                _ => LineRemote(light),
            };

            return new LineRowView
            {
                Url = line.Url,
                Name = line.Name,
                KindLabel = line.KindLabel,
                Detail = string.IsNullOrEmpty(line.Scheme)
                    ? "地址格式无法解析"
                    : $"{line.Address} · {line.Scheme}",
                GlyphGeometry = line.Kind switch
                {
                    "local" or "strm" => HomeGlyph,
                    "relay" => RelayGlyph,
                    _ => GlobeGlyph,
                },
                KindBrush = kindBrush,
                KindSoftBrush = SoftBrush(kindBrush),
                RowBrush = line.Current ? LineSelected(light) : Brushes.Transparent,
                CheckVisibility = line.Current ? Visibility.Visible : Visibility.Collapsed,
                EmptyCircleVisibility = line.Current ? Visibility.Collapsed : Visibility.Visible,
                CircleBrush = LineCircle(light),
                LatencyText = latencyText,
                LatencyBrush = latencyBrush,
            };
        }).ToList();
        var overflow = lines.Count > 7 ? Visibility.Visible : Visibility.Collapsed;
        LineFade.Visibility = overflow;
        LineScrollHint.Visibility = overflow;
    }

    private static Brush ThemeBrush(string key) =>
        Application.Current.Resources[key] as Brush ?? Brushes.Transparent;

    // 线路选择器固定的一套琥珀色，和 mac / Android 相同；不跟 Windows 主题色走。
    private static readonly Brush LineAccent = Frozen(0xFFB020);
    private static readonly Brush LineGreen = Frozen(0x4ADE80);

    private static Brush Frozen(uint hex) =>
        new SolidColorBrush(Color.FromRgb((byte)(hex >> 16), (byte)(hex >> 8), (byte)hex));

    private static Brush LineSelected(bool light) => Frozen(light ? 0xFDF5E7u : 0x392A0Eu);
    private static Brush LineCircle(bool light) => Frozen(light ? 0xD7DBE2u : 0x3B3B49u);
    private static Brush LineRemote(bool light) => Frozen(light ? 0x4B5361u : 0xBDBDCBu);
    private static Brush LineDanger(bool light) => Frozen(light ? 0xC8261Bu : 0xFF6B6Bu);

    /// 三端共用的 14×14 线性图标；坐标和 mac 的 Path、Android 的 Canvas 相同。
    private static readonly Geometry HomeGlyph = FrozenGeometry(
        "M2.2,6.4 L7,2 L11.8,6.4 M3.4,5.8 L3.4,11.8 L10.6,11.8 L10.6,5.8");
    private static readonly Geometry GlobeGlyph = FrozenGeometry(
        "M2.2,7 A4.8,4.8 0 1 0 11.8,7 A4.8,4.8 0 1 0 2.2,7 " +
        "M2.2,7 L11.8,7 M7,2.2 C4.2,4.2 4.2,9.8 7,11.8 " +
        "C9.8,9.8 9.8,4.2 7,2.2");
    private static readonly Geometry RelayGlyph = FrozenGeometry(
        "M10.8,3.2 C8.6,1.6 5.5,1.7 3.7,3.4 C1.7,5.3 1.7,8.7 3.7,10.6 " +
        "C5.6,12.4 8.9,12.4 10.8,10.8 M8.5,1.2 L11.3,2.1 L10.4,4.8");

    private static Geometry FrozenGeometry(string data)
    {
        var geometry = Geometry.Parse(data);
        geometry.Freeze();
        return geometry;
    }

    private static Brush SoftBrush(Brush brush)
    {
        if (brush is not SolidColorBrush solid)
        {
            return Brushes.Transparent;
        }

        var color = solid.Color;
        var soft = new SolidColorBrush(Color.FromArgb(31, color.R, color.G, color.B));
        soft.Freeze();
        return soft;
    }

    /// <summary>测速：核心逐条发一次请求，最长约 4 秒。后台线程跑，不卡界面。</summary>
    private async Task ProbeLinesAsync(SourceConfig source)
    {
        // 同一时间只跑一轮探测：重复点击「测速」不再起第二轮。
        if (_lineProbingId is not null)
        {
            return;
        }

        _lineProbingId = source.Id;
        var generation = ++_lineProbeGeneration;
        LinePopupStatus.Text = "测速中…";
        LineMeasureButton.IsEnabled = false;
        LineAutoButton.IsEnabled = false;
        FillLineRows(source, null);

        var result = await Task.Run(() => MediaCore.ProbeLines(source));

        // 回来时弹窗已关 / 已换源 / 又开过新一轮：这一轮结果作废，
        // 绝不写进别的源的界面（旧实现按「源 id 相同」判断，重开同一源
        // 时旧结果会盖掉新一轮）。
        if (_lineProbeGeneration != generation || _linePopupSourceId != source.Id)
        {
            return;
        }

        _lineProbingId = null;
        LineMeasureButton.IsEnabled = true;
        LineAutoButton.IsEnabled = true;
        LinePopupStatus.Text = "";
        if (!result.Ok || result.Data is null)
        {
            LinePopupStatus.Text = "测速失败";
            return;
        }

        _lineProbeReport = result.Data;
        FillLineRows(source, result.Data);
    }

    /// <summary>截图用：打开第一个多线路源的线路选择器（与点卡片胶囊同一条路径）。</summary>
    public void ShowLinePickerForShot(bool probe = true)
    {
        var source = AppServices.Instance.Settings.Sources
            .FirstOrDefault(s => s.AllLines.Count > 1);
        if (source is null)
        {
            return;
        }

        _linePopupSourceId = source.Id;
        _lineProbeReport = null;
        _lineProbingId = null;
        _lineProbeGeneration++;
        LinePopupName.Text = source.Name;
        LinePopupStatus.Text = "";
        LineMeasureButton.IsEnabled = true;
        LineAutoButton.IsEnabled = true;
        FillLineRows(source, null);
        LinePopup.PlacementTarget = this;
        LinePopup.Placement = System.Windows.Controls.Primitives.PlacementMode.Center;
        LinePopup.IsOpen = true;
        if (probe)
        {
            _ = ProbeLinesAsync(source);
        }
    }

    /// <summary>截图用：把 Popup 的内容单独渲染成 PNG（Popup 是独立窗口）。</summary>
    public void CaptureLinePickerForShot(string path)
    {
        if (LinePopup.Child is FrameworkElement child && child.ActualWidth > 0)
        {
            UiCapture.Save(child, path);
        }
    }

    public void CloseLinePickerForShot() => LinePopup.IsOpen = false;

    private async void OnLineMeasureClick(object sender, RoutedEventArgs e)
    {
        if (CurrentLineSource() is { } source)
        {
            await ProbeLinesAsync(source);
        }
    }

    private async void OnLineAutoClick(object sender, RoutedEventArgs e)
    {
        if (CurrentLineSource() is not { } source)
        {
            return;
        }

        if (_lineProbeReport is null)
        {
            await ProbeLinesAsync(source);
        }

        if (CurrentLineSource() is not { } current)
        {
            return;
        }

        if (_lineProbeReport?.Best is not { } best)
        {
            LinePopupStatus.Text = "没有可达的线路";
            return;
        }

        if (string.Equals(best, current.Base, StringComparison.Ordinal))
        {
            LinePopupStatus.Text = "已是最快线路";
            return;
        }

        LinePopup.IsOpen = false;
        await SwitchLineAsync(current.Id, best);
    }

    private async void OnLineRowClick(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string url } || CurrentLineSource() is not { } source)
        {
            return;
        }

        LinePopup.IsOpen = false;
        if (!string.Equals(url, source.Base, StringComparison.Ordinal))
        {
            await SwitchLineAsync(source.Id, url);
        }
    }

    /// <summary>卡片胶囊上的短地址：去掉协议，只留 host:port。</summary>
    private static string ShortAddress(string raw)
    {
        var text = raw.Trim();
        foreach (var prefix in new[] { "https://", "http://" })
        {
            if (text.StartsWith(prefix, StringComparison.OrdinalIgnoreCase))
            {
                text = text[prefix.Length..];
                break;
            }
        }

        return text.TrimEnd('/');
    }

    /// <summary>手动切换线路：写回设置后重连，下次启动也优先用这条。</summary>
    private async Task SwitchLineAsync(string id, string line)
    {
        if (!AppServices.Instance.SwitchLine(id, line))
        {
            return;
        }

        StatusText.Text = "正在切换线路…";
        await ReconnectAsync($"已切换到线路：{line}");
    }

    private async void OnRemoveClick(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string id })
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        var source = settings.Sources.FirstOrDefault(s => s.Id == id);
        if (source is null)
        {
            return;
        }

        // 删除要重连整库，误触代价不小，先确认（用 app 自己的深色确认框）。
        var confirmed = ConfirmDialog.Ask(Window.GetWindow(this),
            "删除服务器",
            $"删除服务器「{source.Name}」？\n播放记录与已收藏的进度都还在，\n重新添加这个源就能接上。",
            "删除");
        if (!confirmed)
        {
            return;
        }

        NetMount.Release(id);
        settings.Sources.RemoveAll(s => s.Id == id);
        settings.LibraryCollages.Remove(id);
        settings.HomeLibraries.Remove(id);
        if (_editingId == id)
        {
            // 编辑的就是这条：不收表单的话，之后点保存会用同一个 id 把它写回来。
            CloseAddPanel();
        }

        if (settings.LastSourceId == id)
        {
            settings.LastSourceId = null;
        }

        settings.Save();

        if (settings.Sources.Count == 0)
        {
            AppServices.Instance.Disconnect();
            RefreshSources();
            (Window.GetWindow(this) as MainWindow)?.RefreshSourceStatus();
            StatusText.Text = "已删除所有服务器。";
            return;
        }

        await ReconnectAsync("已删除，其它源重新连好了。");
    }

    private async void OnAddClick(object sender, RoutedEventArgs e)
    {
        // 留空 = 让核心用服务器自己的名字（Emby / Jellyfin 读 /System/Info/Public）。
        // 以前回退成「飞牛影视」，对 Emby 就是错的名字，而且会被当成用户取名，
        // 之后清空名称也不会再重新获取。
        var name = NameBox.Text.Trim();
        var baseUri = BaseBox.Text.Trim();
        var proxy = ProxyBox.Text.Trim();
        var user = UserBox.Text.Trim();
        var pass = PassBox.Password;
        // 编辑已有源时类型锁定：沿用原类型；只有新增才采用弹框里选的类型。
        var settings = AppServices.Instance.Settings;
        var editing = _editingId is null
            ? null
            : settings.Sources.FirstOrDefault(s => s.Id == _editingId);
        var kind = SourceTypeLock.EffectiveKind(editing?.Kind, SelectedKind());

        // 网盘：扫码 / Cookie 登录后的凭据直接进 SourceConfig；存盘时由
        // AppSettings 用 DPAPI 密封，不写明文。地址与账号密码都不适用。
        if (kind is "p115" or "quark")
        {
            var credential = CloudLoginPanel.Credential;
            if (string.IsNullOrWhiteSpace(credential))
            {
                credential = editing?.Credential ?? "";
            }
            if (string.IsNullOrWhiteSpace(credential))
            {
                AddStatus.Text = "请先扫码或粘贴 Cookie 登录。";
                return;
            }
            var displayName = string.IsNullOrWhiteSpace(name) ? TypeNoun(kind) : name;
            var account = CloudLoginPanel.Account;
            if (string.IsNullOrWhiteSpace(account))
            {
                account = editing?.Account ?? "";
            }
            var cloudConfig = new SourceConfig(
                editing?.Id ?? "src-" + Guid.NewGuid().ToString("N")[..8],
                displayName,
                kind,
                string.Empty,
                string.Empty,
                string.Empty,
                Path.GetDirectoryName(AppSettings.FilePath) ?? string.Empty,
                proxy,
                Credential: credential,
                Account: string.IsNullOrWhiteSpace(account) ? null : account);
            settings.Sources.RemoveAll(s => s.Id == cloudConfig.Id);
            settings.Sources.Add(cloudConfig);
            settings.LastSourceId = cloudConfig.Id;
            SaveCollageOptions(settings, cloudConfig.Id);
            settings.Save();

            PassBox.Password = string.Empty;
            CloseAddPanel();
            _ = ReconnectAsync(null);
            _ = RefreshCardDataAsync();
            (Window.GetWindow(this) as MainWindow)?.RefreshSourceStatus();
            return;
        }

        // 本地文件夹：校验路径，不要账号密码，进度文件放本机配置目录。
        if (kind == "local")

        // 本地文件夹 / STRM 库：校验路径，不要账号密码，进度文件放本机配置目录。
        if (kind is "local" or "strm")
        {
            var paths = CollectLocalPaths();
            if (paths.Count == 0)
            {
                AddStatus.Text = "至少填一个文件夹，先点「选择文件夹…」。";
                return;
            }

            var missing = paths
                .Where(path => !Directory.Exists(path) && !File.Exists(path))
                .ToList();
            if (missing.Count > 0)
            {
                AddStatus.Text = "这些路径不存在：" + string.Join("、", missing);
                return;
            }

            var localSettings = AppServices.Instance.Settings;
            var localConfig = new SourceConfig(
                _editingId ?? "src-" + Guid.NewGuid().ToString("N")[..8],
                string.IsNullOrWhiteSpace(NameBox.Text)
                    ? (kind == "strm" ? "STRM 文件夹" : "本地文件夹")
                    : NameBox.Text.Trim(),
                kind,
                paths[0],
                string.Empty,
                string.Empty,
                Path.GetDirectoryName(AppSettings.FilePath) ?? string.Empty,
                Paths: paths.Count > 1 ? paths : null,
                OnlineScrape: kind == "strm" && OnlineScrapeCheck.IsChecked == true);

            localSettings.Sources.RemoveAll(s => s.Id == localConfig.Id);
            localSettings.HomeLibraries.Remove(localConfig.Id);
            localSettings.Sources.Add(localConfig);
            localSettings.LastSourceId = localConfig.Id;
            SaveCollageOptions(localSettings, localConfig.Id);
            localSettings.Save();

            AddStatus.Text = "正在扫描…";
            var (localOk, localError) = await ReconnectAsync(null);
            if (localOk)
            {
                CloseAddPanel();
                StatusText.Text = "已添加本地文件夹：" + localConfig.Name;
                (Window.GetWindow(this) as MainWindow)?.OpenSourceById(localConfig.Id);
            }
            else
            {
                // 和服务器分支一样锁成「编辑这一条」：路径写错了再点保存是改它，
                // 不会又生成一条新的僵尸源。
                _editingId = localConfig.Id;
                AddTitle.Text = "编辑服务器";
                AddSubmitButton.Content = "保存并连接";
                AddStatus.Text = "添加失败：" + (localError ?? "读不到这个目录");
            }

            return;
        }

        // 文件协议源：地址不是 http，交给系统去挂载；NFS 可以匿名。
        var mount = NetMount.IsMount(kind);
        if (mount && string.IsNullOrWhiteSpace(baseUri))
        {
            AddStatus.Text = kind switch
            {
                "nfs" => "填 NFS 地址，例如 nfs://192.168.1.10:/volume1/media",
                "webdav" => "填 WebDAV 地址，例如 https://192.168.1.10:5006/dav",
                _ => "填 SMB 地址，例如 smb://192.168.1.10/影视",
            };
            return;
        }

        if (!mount && !Uri.TryCreate(baseUri, UriKind.Absolute, out _))
        {
            AddStatus.Text = "服务器地址无效，例如 http://192.168.1.10:8005";
            return;
        }

        // Emby / Jellyfin 支持只填 API Key：用户名留空，密码框里放 Key。
        // Plex 不再手填任何东西：登录后地址与令牌由核心回填，这里只校验登录是否完成。
        // 编辑时允许留空（表示沿用原凭据）；NFS 匿名挂载不需要账号。
        var apiKeyOnly = kind is "emby" or "jellyfin" or "plex";
        var anonymous = kind == "nfs";
        var editingExisting = _editingId is not null;
        if (!anonymous && !editingExisting &&
            string.IsNullOrEmpty(user) && (!apiKeyOnly || string.IsNullOrEmpty(pass)))
        {
            AddStatus.Text = kind switch
            {
                "plex" => "请点「登录 Plex」在官方页面完成授权。",
                "emby" or "jellyfin" => "请填写用户名，或只填 API Key（密码框）。",
                _ => "请填写用户名。",
            };
            return;
        }

        // 编辑时密码留空 = 沿用原来的密码。
        var effectivePass = string.IsNullOrEmpty(pass) && editing is not null
            ? editing.Password
            : pass;

        if (!anonymous && editing is null && string.IsNullOrEmpty(effectivePass))
        {
            AddStatus.Text = kind == "plex" ? "请先登录 Plex。" : "请填写密码或 API Key。";
            return;
        }

        // 文件协议源的配置保留原始类型和地址（表单回显），连接时才换成挂载后的本地路径。
        var dataDir = mount
            ? Path.GetDirectoryName(AppSettings.FilePath) ?? string.Empty
            : string.Empty;
        // 备用线路只对 HTTP 服务器源有意义；本地 / 挂载源把地址当路径用。
        var lines = mount || kind is "local" or "strm" ? new List<string>() : CollectLines();
        // 别名以 URL 为键：切线路 / 自动换线不会让名字错位。#26 也改这一带时
        // 从这里往后 rebase，别改动上一行。
        // Plex 的线路由登录带出、表单里没有别名输入：保留已有别名，别在编辑时丢掉。
        var lineNames = kind == "plex"
            ? editing?.LineNames ?? new Dictionary<string, string>()
            : mount || kind is "local" or "strm"
                ? new Dictionary<string, string>()
                : CollectLineNames(lines);
        var config = new SourceConfig(
            editing?.Id ?? "src-" + Guid.NewGuid().ToString("N")[..8],
            name,
            kind,
            baseUri,
            user,
            effectivePass,
            dataDir,
            proxy,
            Lines: lines.Count > 0 ? lines : null,
            LineNames: lineNames.Count > 0 ? lineNames : null,
            OnlineScrape: kind == "strm" && OnlineScrapeCheck.IsChecked == true);

        // 地址可能变了，先卸掉旧的挂载（重连时会按新地址重挂）。
        if (editing is not null)
        {
            NetMount.Release(editing.Id);
        }

        // 同一地址同一账号不重复加，按最新提交的为准（编辑自己不算重复）。
        // 被顶掉的可能是挂载过的源：不 Release 会留下盘符/会话。
        var deduped = settings.Sources
            .Where(s => s.Id != config.Id && s.Base == baseUri && s.Username == user)
            .ToList();
        foreach (var old in deduped)
        {
            NetMount.Release(old.Id);
            settings.Sources.Remove(old);
            settings.LibraryCollages.Remove(old.Id);
            settings.HomeLibraries.Remove(old.Id);
        }

        settings.Sources.RemoveAll(s => s.Id == config.Id);
        settings.Sources.Add(config);
        settings.LastSourceId = config.Id;
        SaveCollageOptions(settings, config.Id);
        settings.Save();

        // 连接可能被慢源拖很久（甚至不返回）：设置已经落盘，先把表单收起来，
        // 连接结果由卡片和状态栏显示，别让「保存并连接」一直等下去。
        // 状态栏只报整轮结果（「已连接 N 个服务器」/「部分源不可用：…」），
        // 不能把「别的源连上了」说成刚保存的这个源连上了。
        PassBox.Password = string.Empty;
        CloseAddPanel();
        _ = ReconnectAsync(null);
        _ = RefreshCardDataAsync();
        (Window.GetWindow(this) as MainWindow)?.RefreshSourceStatus();
    }

    /// <summary>重建聚合句柄（加/删源之后必须重连，hub 是新建的）。</summary>
    private async Task<(bool Ok, string? Error)> ReconnectAsync(string? okMessage)
    {
        StatusText.Text = "正在连接…";

        var (ok, error) = await AppServices.Instance.ConnectAllAsync().ConfigureAwait(true);

        RefreshSources();
        (Window.GetWindow(this) as MainWindow)?.RefreshSourceStatus();

        StatusText.Text = ok
            ? okMessage ?? $"已连接 {AppServices.Instance.SourceSummary}"
            : "连接失败：" + (error ?? "未知错误");

        return (ok, error);
    }

    /// <summary>线路选择器的一行。</summary>
    private sealed class LineRowView
    {
        public string Url { get; init; } = "";
        /// <summary>显示名：自定义别名，或核心给的默认名（主线路 / 线路 N）。</summary>
        public string Name { get; init; } = "";
        public string KindLabel { get; init; } = "";
        public string Detail { get; init; } = "";
        public Geometry? GlyphGeometry { get; init; }
        public Brush KindBrush { get; init; } = Brushes.Transparent;
        public Brush KindSoftBrush { get; init; } = Brushes.Transparent;
        public Brush RowBrush { get; init; } = Brushes.Transparent;
        public Visibility CheckVisibility { get; init; } = Visibility.Collapsed;
        public Visibility EmptyCircleVisibility { get; init; } = Visibility.Visible;
        public Brush CircleBrush { get; init; } = Brushes.Transparent;
        public string LatencyText { get; init; } = "";
        public Brush LatencyBrush { get; init; } = Brushes.Transparent;
    }

    private sealed class SourceCard : INotifyPropertyChanged
    {
        public event PropertyChangedEventHandler? PropertyChanged;

        private void Raise(string name) =>
            PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(name));

        private string _scrapeStatusText = "";
        private string _scrapeStatusTip = "";
        private Visibility _scrapeStatusVisibility = Visibility.Collapsed;
        private Brush _scrapeStatusBrush = Brushes.Transparent;
        private bool _scrapeEnabled = true;

        /// <summary>刮削就地状态；卡片重建前后都能显示。</summary>
        public string ScrapeStatusText
        {
            get => _scrapeStatusText;
            internal set { _scrapeStatusText = value; Raise(nameof(ScrapeStatusText)); }
        }

        public string ScrapeStatusTip
        {
            get => _scrapeStatusTip;
            internal set { _scrapeStatusTip = value; Raise(nameof(ScrapeStatusTip)); }
        }

        public Visibility ScrapeStatusVisibility
        {
            get => _scrapeStatusVisibility;
            internal set { _scrapeStatusVisibility = value; Raise(nameof(ScrapeStatusVisibility)); }
        }

        public Brush ScrapeStatusBrush
        {
            get => _scrapeStatusBrush;
            internal set { _scrapeStatusBrush = value; Raise(nameof(ScrapeStatusBrush)); }
        }

        public bool ScrapeEnabled
        {
            get => _scrapeEnabled;
            internal set { _scrapeEnabled = value; Raise(nameof(ScrapeEnabled)); }
        }

        public void SetScrapeState(string text, string tip, bool error, bool busy)
        {
            ScrapeStatusText = text;
            ScrapeStatusTip = tip;
            ScrapeStatusVisibility = string.IsNullOrEmpty(text)
                ? Visibility.Collapsed : Visibility.Visible;
            ScrapeStatusBrush = (Brush)Application.Current.Resources[
                error ? "DangerBrush" : "FaintBrush"]!;
            ScrapeEnabled = !busy;
        }

        public string Id { get; init; } = "";
        public string Name { get; init; } = "";
        public string IconPath { get; init; } = "";
        /// <summary>STRM 库才显示「刮削并缓存」。</summary>
        public Visibility ScrapeVisibility { get; init; } = Visibility.Collapsed;
        /// <summary>单线路 / 本地源的副标题。</summary>
        public string Base { get; init; } = "";
        public string BaseTip { get; init; } = "";
        /// <summary>单线路时显示纯文本副标题，多线路时换成可点的线路胶囊。</summary>
        public Visibility BaseVisibility { get; init; } = Visibility.Visible;
        public Visibility LineChipVisibility { get; init; } = Visibility.Collapsed;
        public string LineChipText { get; init; } = "";
        public string LineCountText { get; init; } = "";
        public string LineTip { get; init; } = "";
        /// <summary>「电影:N  剧集:N」；没拿到时整行收起。</summary>
        public string CountsText { get; init; } = "";
        public Visibility CountsVisibility { get; init; } = Visibility.Collapsed;
        /// <summary>只在不健康时显示：正在连接 / 失败原因。</summary>
        public string HintText { get; init; } = "";
        public Visibility HintVisibility { get; init; } = Visibility.Collapsed;
        public Brush? DotBrush { get; init; }
        public string DotTip { get; init; } = "";
        /// <summary>ItemContainerStyle 用它判断分组标题（通栏）。</summary>
        public bool IsSection => false;
    }
}

/// <summary>卡片列表里的分组标题：独占一整行。</summary>
public sealed record SourceSection(string Title)
{
    public bool IsSection => true;
}

/// <summary>卡片与分组标题共用同一个 ItemsControl；按数据类型选模板。</summary>
public sealed class SourceItemTemplateSelector : DataTemplateSelector
{
    public DataTemplate? CardTemplate { get; set; }
    public DataTemplate? SectionTemplate { get; set; }

    public override DataTemplate? SelectTemplate(object item, DependencyObject container) =>
        item is SourceSection ? SectionTemplate : CardTemplate;
}
