using System.Collections.ObjectModel;
using System.Globalization;
using System.IO;
using System.Text;
using System.Text.Json;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using DvPlayer.Controls;
using DvPlayer.Dialogs;
using DvPlayer.Services;

namespace DvPlayer.Views;

/// <summary>
/// 媒体库页。服务器首页：顶部是源名与「媒体 / 搜索 / 收藏」分段，
/// 下面是 Hero 横幅、「我的媒体」库卡片、继续观看，以及每个库一行横向海报。
/// 点库卡片或某行的箭头进入原来的网格视图（可下钻目录、加载更多）。
/// </summary>
public partial class LibrariesPage : Page, ITopBarScrollAware
{
    /// <summary>Hero 轮播池上限：8 个圆点是 mac 的规格，别改。</summary>
    private const int HeroPoolSize = 8;

    private const int PreviewPerLibrary = 12;

    /// <summary>Hero 随机取样时每库挑几条候选。</summary>
    private const int HeroItemsPerLibrary = 6;

    /// <summary>一轮随机取样最多取多少条详情：库多时别把详情请求打成几十个。</summary>
    private const int HeroSampleBudget = 32;

    /// <summary>Hero 随机取样页大小：每库只挑 6 条，取 100 条等于让服务器白算 94 条。</summary>
    private const int SamplePageSize = 24;

    private const double ScrollStep = 262;

    // —— Hero 版式规格（三端共享，改动先对齐 mac 的 heroHeight / heroCopy）——
    /// <summary>全宽大图高度 = clamp(360, Overview 视口高 * 0.58, 560)；拿不到视口时用 420。
    /// 下限与 mac（360–560）、Android、core layout.rs 的 hero_min_height 一致。</summary>
    private const double HeroHeightRatio = 0.58;
    private const double HeroHeightMin = 360;
    private const double HeroHeightMax = 560;
    private const double HeroHeightFallback = 420;
    /// <summary>中文标题 = clamp(40, heroH * 0.125, 64)。</summary>
    private const double HeroTitleRatio = 0.125;
    private const double HeroTitleMin = 40;
    private const double HeroTitleMax = 64;
    private const double HeroTitleLineHeight = 1.14;
    /// <summary>英文名 = 中文标题 * 0.34。</summary>
    private const double HeroOriginalRatio = 0.34;
    /// <summary>视差：底图上移 scroll * 0.35，最多放大 1.06 倍。</summary>
    private const double HeroParallaxShift = 0.35;
    private const double HeroParallaxZoom = 0.06;
    /// <summary>文案在 scroll &gt; heroH * 0.15 后淡出，到 heroH * 0.55 完全消失。</summary>
    private const double HeroCopyFadeStart = 0.15;
    private const double HeroCopyFadeSpan = 0.40;

    /// <summary>库网格最多挂多少张卡：Grid 用的是 WrapPanel，没有虚拟化。</summary>
    private const int MaxBrowseCards = 1500;



    private static int PageSize => Math.Max(10, AppServices.Instance.Settings.PageSize);

    private List<MediaLibraryDto> _libraries = new();
    /// <summary>套过别名 / 隐藏状态的库；首页和「我的媒体」面板都吃这一份。</summary>
    private List<ResolvedHomeLibrary> _resolvedLibraries = new();
    /// <summary>首页实际要显示的库（已隐藏的不在里）。</summary>
    private List<MediaLibraryDto> _visibleLibraries = new();
    /// <summary>最近一次首页数据；改名 / 排序后就地重建 sections，不再拉网络。</summary>
    private List<LibrarySnapshot> _lastSnapshots = new();
    /// <summary>custom v2 栏目独立于普通库快照，成功空首页也保留这一状态。</summary>
    private readonly List<HomeSectionDto> _customHomeSections = new();
    private string? _customHomeSourceId;
    /// <summary>自定义源首页（CustomHome）最近一次加载失败的原因；成功取回后清空。
    /// 回退逐库后屏上仍无内容时据此出错误态（源名 + 原因 + 重试），不再让 Hero
    /// 停在「正在读取…」误导用户以为还在加载——源已经在了，只是这次没加载出来。</summary>
    private string? _customHomeError;
    /// <summary>本轮是否有库的第一页读取失败：StatusText 已带原因，重试钮据此
    /// 显示（与 RefreshHome 同入口），失败不再只有一行字没有出口。</summary>
    private bool _libraryReadFailed;
    /// <summary>最近一轮各源媒体库列表读取失败的原因（sourceId → 错误文本），
    /// 来自 <see cref="MediaCore.LibrariesDetailed"/> 的带失败清单口径。源已连接
    /// 却没读出库时界面据此出错误态（原因 + 重试），不再静默缺源；每轮加载
    /// 整体替换，源恢复（有库返回）后对应条目自然消失。</summary>
    private Dictionary<string, string> _libraryErrors = new();
    /// <summary>自定义首页海报的并发上限：一次打完所有卡，站点限速时只会一起排队。</summary>
    private static readonly SemaphoreSlim CustomPosterSlots = new(6, 6);
    private List<LibraryCardItem> _libraryCards = new();
    private List<LibraryCardItem> _serverLibraryCards = new();
    private List<LibraryCardItem> _cloudLibraryCards = new();
    private readonly Dictionary<string, List<(string? Kind, string? Poster, string? Backdrop)>> _cloudArtworks = new();
    /// <summary>库内网格是从「我的媒体」点进来的：返回时回库卡清单，不回首页。</summary>
    private bool _browseFromMyMedia;
    /// <summary>管理面板拖拽排序。</summary>
    private const string ManageDragFormat = "DvPlayer.HomeLibraryId";
    private Point _manageDragStart;
    private string? _manageDragId;
    private Task? _overviewTask;
    private CancellationTokenSource? _artworkCancellation;

    /// <summary>Hero 轮播的候选（有横版图的条目，最多 8 个）。</summary>
    private readonly List<HeroItem> _heroPool = new();
    private int _heroIndex;
    private int _heroVersion;

    /// <summary>Hero 补齐任务的序号：冷启动会连着跑两次（连上前 + 连上后），
    /// 只让最后那次改池子，否则后完成的会把用户翻到的位置顶回去。</summary>
    private int _heroPoolVersion;

    /// <summary>用户手动点过箭头 / 圆点。之后补齐只能原地合并，不能重排池子。</summary>
    private bool _heroStepped;

    /// <summary>已经落到背景上的那一张，避免重复淡入同一张图。</summary>
    private string? _shownHeroId;
    private string? _shownHeroPath;

    private readonly DispatcherTimer _heroTimer = new() { Interval = TimeSpan.FromSeconds(8) };

    /// <summary>聚焦横幅换帧：MainWindow 拿它把同一张图映到 rail 玻璃底。</summary>
    public event Action<System.Windows.Media.Imaging.BitmapSource?>? HeroBackdropChanged;

    /// <summary>「继续观看 ›」：MainWindow 负责切到记录页。</summary>
    public event Action? RecordsRequested;

    /// <summary>库内网格海报批次加载完成：MainWindow 拿它驱动磨玻璃补截。</summary>
    public event Action? BrowseContentChanged;

    /// <summary>当前落在背景上的那一帧（新打开页面时补发给 rail 镜像）。</summary>
    public System.Windows.Media.Imaging.BitmapSource? CurrentHeroBackdrop { get; private set; }

    /// <summary>
    /// 顶栏底色滚动感知：hero 滚过一大半才让外壳显顶栏半透明底色。
    /// hero 高度以 HeroShell 为准（UpdateHeroSize 按视口算好的那个）。
    /// </summary>
    private readonly TopBarScrollBand _topBarBand;

    /// <inheritdoc />
    public event Action<bool>? TopBarBackgroundVisibilityChanged
    {
        add { _topBarBand.VisibilityChanged += value; }
        remove { _topBarBand.VisibilityChanged -= value; }
    }

    /// <inheritdoc />
    public event Action? ScrollActivity
    {
        add { _topBarBand.ScrollActivity += value; }
        remove { _topBarBand.ScrollActivity -= value; }
    }

    /// <inheritdoc />
    public bool SyncTopBarBackgroundState() => _topBarBand.Sync();

    // —— 启动计时（--timing 时写日志，定位首页为什么慢）——
    private static readonly System.Diagnostics.Stopwatch StartupClock =
        System.Diagnostics.Stopwatch.StartNew();

    private static bool Timing => Environment.GetCommandLineArgs().Contains("--timing");

    private static void Trace(string stage)
    {
        if (!Timing)
        {
            return;
        }

        try
        {
            var dir = Path.Combine(Path.GetTempPath(), "dvplayer");
            Directory.CreateDirectory(dir);
            File.AppendAllText(Path.Combine(dir, "startup.log"),
                $"{StartupClock.ElapsedMilliseconds,6} ms  {stage}{Environment.NewLine}");
        }
        catch
        {
            // 计时失败不影响首页。
        }
    }

    private string? _libraryId;
    private string _libraryTitle = "";
    /// <summary>当前网格所属源；虚拟栏目列表没有 MediaLibraryDto，也靠它取 scoped filters。</summary>
    private string? _librarySourceId;

    /// <summary>当前列表的父节点（媒体库或某个目录）。</summary>
    private string? _parentId;
    private bool _childrenMode;

    /// <summary>目录路径，用于面包屑和「返回上层」。</summary>
    private readonly List<(string Id, string Title)> _stack = new();

    /// <summary>已经取到的全部卡片；顶栏搜索只过滤这一份，不再打服务器。</summary>
    private List<ItemCard> _allCards = new();

    /// <summary>当前显示的卡片。滚到底自动续页，往这里追加而不是整份重设。</summary>
    private readonly ObservableCollection<ItemCard> _visible = new();

    /// <summary>「继续观看」行。移除观看记录时直接从这里删一张。</summary>
    private readonly ObservableCollection<RecordCard> _continueCards = new();

    /// <summary>首页「继续观看」的卡片 → 原始记录：续播要拿剧名 / 季号去拼选集。</summary>
    private readonly Dictionary<string, PlayRecordDto> _continueRecords = new();

    /// <summary>「继续观看」露出的 id（记录 + 季 / 剧集父级）：Hero 候选排除这些。</summary>
    private HashSet<string> _heroExcluded = new();

    private int? _knownTotal;
    private bool _loadingPage;
    private bool _hasMore;
    private DateTime _retryAfter = DateTime.MinValue;
    /// <summary>首屏失败后的自动重试次数（见 ScheduleRetry）。</summary>
    private int _pageRetries;

    /// <summary>类别 / 排序 / 风格一变就换一个版本号，丢掉过期的分页结果。</summary>
    private int _browseVersion;

    private string _sortField = "added";
    private bool _sortDescending = true;

    private List<GenreDto> _genres = new();
    private string? _activeGenre;

    private List<FilterDefinitionDto> _customFilters = new();
    private readonly Dictionary<string, JsonElement> _customFilterValues = new();
    private string? _customFilterScope;
    private string? _customFiltersLoadedFor;
    private int _customFilterVersion;
    private string? _nextCursor;
    private bool _cursorPaging;

    private int _page;

    /// <summary>上次成功加载的第一页条数：刷新时按它替换，第一页变短不留旧尾巴。</summary>
    private int _firstPageCount;

    private readonly string? _scopeOverride;

    public LibrariesPage() : this(null)
    {
    }

    public LibrariesPage(string? privateScopeId)
    {
        _scopeOverride = privateScopeId;
        // 页面实例留在 journal 里：从详情页 GoBack 回来时沿用同一个实例，
        // 库网格的分类 / 排序 / 风格 / 分页和滚动位置都还在，不用重新选一遍。
        KeepAlive = true;
        InitializeComponent();
        // 顶栏底色滚动感知：hero 滚过一大半（阈值见
        // TopBarScrollBand.ThresholdRatio）就让外壳淡入顶栏半透明底色，
        // 滚回顶部再淡出融进大图。
        _topBarBand = new TopBarScrollBand(OverviewRoot, () => HeroShell.Height);
        _topBarBand.Attach();
        // OverviewRoot 叠在 Hero 上（滚动时内容往上盖 Hero），而 ScrollViewer 按设计
        // 边界内永远自命中，Hero 露出区域的悬停/点击会被它截走（2026-12-11 实测：
        // Hero 中心最上层命中就是 OverviewRoot）。这个区域让命中透给下层 Hero。
        OverviewRoot.ShouldPassThrough = p => p.Y < HeroPlaceholder.ActualHeight - OverviewRoot.VerticalOffset;
        ContinueRow.ItemsSource = _continueCards;
        SortBox.SelectedIndex = 0;
        UpdateSortIcon();
        _heroTimer.Tick += (_, _) => _ = ShowHeroAsync(_heroIndex + 1);
        // Hero 站位由 UpdateHeroSize 按视口算（OverviewPanel 的 SizeChanged 也会叫它）。
        SizeChanged += (_, _) => UpdateHeroSize();
        // 首帧还没数据时别露动作按钮（各空态分支同样会收掉）。
        HeroActions.Visibility = Visibility.Collapsed;
        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        _heroTimer.Stop();
        _artworkCancellation?.Cancel();
        AppServices.Instance.ConnectionChanged -= OnConnectionChanged;
        AppServices.Instance.LibraryCoversChanged -= OnLibraryCoversChanged;
        AppServices.Instance.HomeLibrariesChanged -= OnHomeLibrariesChanged;
        AppServices.Instance.CatalogChanged -= OnCatalogChanged;
        ThemeService.Changed -= OnThemeChanged;
    }

    private Task RetryCloudHomeArtworkAsync()
    {
        var arts = _cloudLibraryCards
            .SelectMany(card => card.Arts)
            .Where(art => !string.IsNullOrWhiteSpace(art.Path))
            .ToArray();
        return arts.Length == 0
            ? Task.CompletedTask
            : Task.WhenAll(arts.Select(art => art.ApplyPosterAsync(art.Path)));
    }

    /// <summary>
    /// 页面常驻（KeepAlive），轮播圆点是 C# 里取的色板笔刷，换外观时得自己重建一次。
    /// </summary>
    private void OnThemeChanged()
    {
        if (IsLoaded)
        {
            UpdateDots();
        }
    }

    private void OnLibraryCoversChanged(object? sender, EventArgs e) =>
        _ = ApplyLibraryArtworkAsync(_artworkPages);

    private void OnHomeLibrariesChanged(object? sender, EventArgs e)
    {
        if (!IsLoaded || CatalogHost.Content != null) return;
        _loaded = false;
        _loadedSignature = "";
        OnLoaded(this, new RoutedEventArgs());
    }

    private void OnCatalogChanged(object? sender, EventArgs e)
    {
        if (!IsLoaded || !IsVisible || CatalogHost.Content != null) return;
        _ = RefreshCatalogHomeAsync();
    }

    private void OnConnectionChanged(object? sender, EventArgs e) =>
        // 登录在后台线程完成，重新拉数据必须回到 UI 线程。
        Dispatcher.BeginInvoke(() =>
        {
            var signature = ConnectionSignature();
            // 网盘账号首页的库卡可能先于核心挂载源完成而渲染，首轮海报因此取不到。
            // 连接状态变化后对已有库卡重试一次，不重建整页、不丢当前滚动位置。
            if (IsVisible)
            {
                _ = RetryCloudHomeArtworkAsync();
            }

            // 页面已经被别的页替换，或者连接状态没变，就别再拉一遍。
            if (!IsVisible || (_loaded && signature == _loadedSignature))
            {
                Services.Trace.Write(
                    $"home conn skip visible={IsVisible} loaded={_loaded} sig={signature} was={_loadedSignature}");
                return;
            }

            Services.Trace.Write($"home conn reload sig={signature} was={_loadedSignature}");
            OnLoaded(this, new RoutedEventArgs());
        });

    private async void OnLoaded(object sender, RoutedEventArgs e)
    {
        // 冷启动时登录还没完成，连上之后靠这个事件重新拉一次。
        AppServices.Instance.ConnectionChanged -= OnConnectionChanged;
        AppServices.Instance.ConnectionChanged += OnConnectionChanged;
        AppServices.Instance.LibraryCoversChanged -= OnLibraryCoversChanged;
        AppServices.Instance.LibraryCoversChanged += OnLibraryCoversChanged;
        AppServices.Instance.HomeLibrariesChanged -= OnHomeLibrariesChanged;
        AppServices.Instance.HomeLibrariesChanged += OnHomeLibrariesChanged;
        AppServices.Instance.CatalogChanged -= OnCatalogChanged;
        AppServices.Instance.CatalogChanged += OnCatalogChanged;

        // 页面常驻（KeepAlive），轮播圆点是 C# 里取的色板笔刷：
        // 每次回到本页都重新钉一次订阅，换外观时把它们重建。
        ThemeService.Changed -= OnThemeChanged;
        ThemeService.Changed += OnThemeChanged;

        Trace("OnLoaded");
        var (effectiveId, _) = EffectivePageScope();
        var lastSource = AppServices.Instance.Settings.Sources
            .FirstOrDefault(s => s.Id == effectiveId);
        var cloudHome = lastSource is { Kind: "p115" or "quark" };
        if (!_initialScopeOpened || _homeScopeId != (effectiveId ?? MainWindow.ScopeAll))
            OpenSourceHome(effectiveId);
        if (CatalogHost.Content != null) return;
        // 网盘账号首页由 RouteSourceHomeAsync 按范围刷新；其他入口补全局自建库区。
        if (!cloudHome || lastSource is null)
            _ = RefreshCatalogHomeAsync();

        var signature = ConnectionSignature();

        // Loaded 会跟着导航重复触发，已经按同样的连接状态拉过就不再拉。
        if (_loaded && signature == _loadedSignature)
        {
            Services.Trace.Write($"home onload skip sig={signature}");
            _ = ApplyLibraryArtworkAsync(_artworkPages);
            // 随机播放开关可能在设置页改过：卡片不重建，就地刷按钮可见性。
            var shuffleVis = AppServices.Instance.Settings.LibraryShuffle
                ? Visibility.Visible
                : Visibility.Collapsed;
            foreach (var card in _libraryCards)
            {
                card.ShuffleVisibility = shuffleVis;
            }
            // 从详情页返回：网格留在原处，只把已加载的页重拉一遍。
            // 不重置分类 / 排序 / 分页，也不跳回顶部（进度、收藏状态会变）。
            if (BrowseRoot.Visibility == Visibility.Visible)
            {
                _ = RefreshBrowseAsync();
            }
            else if (OverviewPanel.Visibility == Visibility.Visible)
            {
                // 回到首页：同签名 skip 时首页行原本不重拉，详情页里
                // 标记过的「已看」反映不到行上——这里重拉各库第一页原地换条目。
                _ = RefreshHomeRowsAsync();
            }

            return;
        }

        Services.Trace.Write(
            $"home onload start sig={signature} connected={AppServices.Instance.IsConnected} visible={IsVisible}");
        _overviewTask = LoadOverviewAsync();
        await _overviewTask.ConfigureAwait(true);
    }

    private bool _loaded;
    private string _loadedSignature = "";

    /// <summary>
    /// 连接状态的指纹：源和连没连上，变了才需要重新拉。
    /// 必须带上「核心就绪」：所有源回报 ok 与 Core 赋值之间有一瞬，
    /// 这时只比源状态会把「还不能读」误记成「已经按这个状态拉过」，
    /// 随后 Core 就绪的那次事件指纹相同就被跳过，首页永远停在「正在读取…」。
    /// </summary>
    private string ConnectionSignature() =>
        (AppServices.Instance.IsConnected ? "core" : "nocore") + "|" +
        (EffectivePageScope().IsPrivateSession ? "priv:" : "norm:") +
        LibraryCollagePolicy.Fingerprint(EffectivePageScope().SourceId,
            System.Text.Json.JsonSerializer.Serialize(AppServices.Instance.Settings.Sources),
            System.Text.Json.JsonSerializer.Serialize(AppServices.Instance.Settings.LibraryCollages),
            AppServices.Instance.Settings.LibraryShuffle.ToString()) + "|" +
        // 连完变 ok、连完变失败都要重载：只看 Ok 的话，慢源超时后
        // 页面会永远停在「正在连接媒体源…」。
        string.Join("|", AppServices.Instance.Connections.Select(c =>
            $"{c.Id}:{(c.Connecting ? "c" : c.Ok ? "ok" : "no")}"));

    /// <summary>截图巡检用：等首页数据就绪后直接进第一个库的网格。</summary>
    public async Task ShowFirstLibraryAsync()
    {
        if (_overviewTask is not null)
        {
            await _overviewTask.ConfigureAwait(true);
        }

        if (_visibleLibraries.Count > 0)
        {
            await ShowLibraryAsync(_visibleLibraries[0].Id).ConfigureAwait(true);
        }
    }

    // —— 源首页 ——

    private bool _loading;
    private int _loadVersion;
    /// <summary>加载期间又有连接变化：这一轮结束后补跑一次。</summary>
    private bool _reloadPending;

    /// <summary>上次首页的数据。启动先把它画出来，实时数据回来再替换。</summary>
    private HomeSnapshot? _snapshot;

    /// <summary>顶栏刷新按钮：整页重拉（Hero 候选、继续观看、媒体行都重跑一遍）。</summary>
    public void RefreshHome() => _ = LoadOverviewAsync();

    /// <summary>自定义源首页失败错误态的重试钮：与顶栏刷新同一入口，
    /// 复用 RefreshHome 的 _loadVersion 世代守卫与单飞机制，不另起加载路径。</summary>
    private void OnHomeRetryClick(object sender, RoutedEventArgs e) => RefreshHome();

    /// <summary>
    /// 首页一次性要拉库列表、每库一页、播放记录、Hero 详情和一堆海报。
    /// 分两段跑：先把手上的东西画出来，Hero 详情和海报在后台补。
    /// </summary>
    private async Task LoadOverviewAsync()
    {
        // Loaded 和 ConnectionChanged 会连着触发好几次，重复加载会让首页更慢。
        if (_loading)
        {
            // 加载中才连上的源：这一轮拿到的数据已经过时，结束后得再补一次。
            // 直接丢掉的话，最后那一次连接变化没有后续事件，首页就永远缺那个源。
            _reloadPending = true;
            Services.Trace.Write("home load busy, queued");
            return;
        }

        _loading = true;
        _artworkCancellation?.Cancel();
        var version = ++_loadVersion;
        // 指纹必须在发请求之前采样：数据反映的是「此刻的已连接源」。
        // 结束后再采样，会把加载期间才连上的源也算进去，它的库永远补不进来。
        var signature = ConnectionSignature();
        // 图片 / 拼贴缓存的作用域跟稳定指纹走（见 ArtworkScopeSignature）：
        // 同一轮加载里反复回到本页（OnLoaded 的 skip 分支也会重画封面）指纹不变，
        // 命中同一份缓存；核心实例或源配置、拼贴偏好真的变了，指纹变，旧缓存
        // 自然作废。连接状态（各源 c/ok/no）不进作用域：冷启动各轮重载命中
        // 同一份缓存，封面不重复下载解码。
        // 以前每次加载都换新 Guid，缓存永远打不中，还让 PosterLoader 的
        // 内存表按轮膨胀（同一张图换 key 重下一份）——不能退回去。
        _artworkScope = ArtworkScopeSignature();
        Services.Trace.Write(
            $"home load begin v={version} sig={signature} connected={AppServices.Instance.IsConnected}");
        try
        {
            await LoadOverviewCoreAsync(version).ConfigureAwait(true);
        }
        catch (ObjectDisposedException)
        {
            // 加载途中用户点了「重新连接」：旧核心已释放，这一轮作废。
            Services.Trace.Write($"home load aborted v={version} (core disposed)");
        }
        finally
        {
            _loading = false;

            if (version == _loadVersion)
            {
                _loadedSignature = signature;
                _loaded = true;
            }

            // 加载期间收到过连接变化：状态还没反映到这一轮数据里，补一次。
            if (_reloadPending)
            {
                _reloadPending = false;
                if (!_loaded || ConnectionSignature() != _loadedSignature)
                {
                    // 补跑不在任何 await 链上：异常必须自己记下来，否则会变成
                    // 未观察任务，而 _loaded 已经写死，页面不会再重试。
                    _overviewTask = ReloadPendingAsync();
                }
            }

            Services.Trace.Write(
                $"home load end v={version} cur={_loadVersion} sig={signature} loadedSig={_loadedSignature}");
        }
    }

    private async Task ReloadPendingAsync()
    {
        try
        {
            await LoadOverviewAsync().ConfigureAwait(true);
        }
        catch (Exception ex)
        {
            Services.Trace.Write("home pending reload failed: " + ex);
        }
    }

    private async Task LoadOverviewCoreAsync(int version)
    {
        var services = AppServices.Instance;
        if (!services.IsConnected || !IsVisible)
        {
            Services.Trace.Write(
                $"home core skip v={version} connected={services.IsConnected} visible={IsVisible}");
            _sourceTitle = "媒体库";

            // Hero 的 XAML 默认文案是「正在读取…」。连不上时如果不动它，
            // 整页看起来像一直在读（冷启动还没连完、自动连接关掉时尤其明显）。
            var connections = services.Connections;
            var noSources = services.NormalSources.Count == 0;
            var connecting = connections.Any(c => c.Connecting);
            var allFailed = !noSources && !connecting && connections.Count > 0 &&
                            connections.All(c => !c.Ok);

            StatusText.Text = noSources
                ? "还没有配置媒体源，先去「服务器」添加一个。"
                : connecting
                    ? "正在连接媒体源…"
                    : allFailed
                        ? "媒体源没有连上，去「服务器」检查地址或账号。"
                        : "未连接媒体源，点右上角的重新连接。";

            if (IsVisible)
            {
                HeroTitle.Text = noSources
                    ? "还没有媒体源"
                    : connecting
                        ? "正在连接媒体源…"
                        : allFailed
                            ? "媒体源没有连上"
                            : "未连接媒体源";
                HeroMeta.Text = noSources
                    ? "去「服务器」添加一个源"
                    : connecting
                        ? "连上后会显示库和海报"
                        : allFailed
                            ? "去「服务器」检查地址或账号"
                            : "点右上角重新连接";
                HeroOverview.Text = string.Empty;
                HeroChips.ItemsSource = null;
                HeroChips.Visibility = Visibility.Collapsed;
                HeroDots.ItemsSource = null;
                HeroDots.Visibility = Visibility.Collapsed;
                HeroPrev.Visibility = Visibility.Collapsed;
                HeroNext.Visibility = Visibility.Collapsed;
                HideHeroExtras();
                HeroActions.Visibility = Visibility.Collapsed;
                _heroTimer.Stop();
            }

            return;
        }

        var core = services.Core!;
        // 存活内存隐私会话匹配 _scopeOverride 时才按该源过滤；否则一律按非隐私常规规则过滤，
        // 保证 KeepAlive 的旧隐私页面在会话结束后被返回命中也绝不显示私有内容。
        var (effectiveSourceId, isPrivateSession) = EffectivePageScope();
        var sourceId = effectiveSourceId;
        if (_homeScopeId != (sourceId ?? MainWindow.ScopeAll)) EnsureHomeScope(sourceId);
        var sourceOk = sourceId is not null && (isPrivateSession
            ? services.Connections.Any(c => c.Id == sourceId && (c.Ok || c.OfflineIndex))
            : services.Connections.Any(c => c.Id == sourceId && c.Ok));

        var sourceName = services.Connections.FirstOrDefault(c => c.Id == sourceId)?.Name
                         ?? services.Settings.Sources.FirstOrDefault(s => s.Id == sourceId)?.Name;
        _sourceTitle = sourceId == MainWindow.ScopeAll ? "全部源"
                       : sourceName
                       ?? services.NormalConnections.FirstOrDefault(c => c.Ok)?.Name
                       ?? "媒体库";
        var customSourceId = sourceOk && sourceId is not null &&
                             sourceId != MainWindow.ScopeAll &&
                             string.Equals(SourceKind(sourceId), "custom", StringComparison.OrdinalIgnoreCase)
            ? sourceId
            : null;
        if (!string.Equals(_customHomeSourceId, customSourceId, StringComparison.Ordinal))
        {
            ClearCustomHome();
        }
        // 每轮开始清掉上一轮的自定义源首页错误：这一轮可能成功（成功分支再清
        // 一次），也可能根本不是自定义源——旧错误不能残留到这一轮的界面。
        // 重试钮一并收起：重试成功路径会提前 return，不会走到错误态分支，
        // 不在这里收的话上一轮的错误钮会一直挂在页上。
        _customHomeError = null;
        _libraryReadFailed = false;
        _libraryErrors = new();
        HomeRetryButton.Visibility = Visibility.Collapsed;
        // 错误卡与 hero 的显隐每轮重置：这一轮要么出卡（真全空失败），要么
        // 恢复 hero 正常铺横幅，不互相残留。卡态收起的空栏目头也在这里恢复，
        // 之后由正常渲染按内容决定显隐。
        HomeErrorCard.Visibility = Visibility.Collapsed;
        HomeErrorTopSpacer.Visibility = Visibility.Collapsed;
        ContinueHeader.Visibility = Visibility.Visible;
        ContinueRowGrid.Visibility = Visibility.Visible;
        MyMediaHeader.Visibility = Visibility.Visible;
        MyMediaRow.Visibility = Visibility.Visible;
        HeroShell.Visibility = Visibility.Visible;
        HeroPlaceholder.Visibility = Visibility.Visible;
        StatusText.Text = "正在读取…";

        if (sourceName is not null && !sourceOk)
        {
            // hub 已经能用了（别的源先连上、页面可以出内容），只是这个源自己
            // 还在连：说清楚是在连它，而不是「没有连上」。以前这里直接把还
            // 没返回的源当失败，慢源在连的时候点它就只有一句「没有连上」。
            if (services.Connections.Any(c => c.Id == sourceId && c.Connecting))
            {
                StatusText.Text = "正在连接媒体源…";
                _heroTimer.Stop();
                _heroPool.Clear();
                HeroTitle.Text = "正在连接媒体源…";
                HeroMeta.Text = "连上后会显示库和海报";
                HeroOverview.Text = string.Empty;
                HeroChips.ItemsSource = null;
                HeroChips.Visibility = Visibility.Collapsed;
                HeroDots.ItemsSource = null;
                HeroDots.Visibility = Visibility.Collapsed;
                HeroPrev.Visibility = Visibility.Collapsed;
                HeroNext.Visibility = Visibility.Collapsed;
                HideHeroExtras();
                HeroActions.Visibility = Visibility.Collapsed;
                Services.Trace.Write($"home source connecting v={version} source={sourceName}");
                return;
            }

            StatusText.Text = "这个服务器没有连上，去「服务器」检查地址或账号。";
            // Hero 的 XAML 默认文案是「正在读取…」。源没连上时必须换成明确状态，
            // 否则整页看起来像一直卡在加载（冒烟截图里就是这样）。
            _heroTimer.Stop();
            _heroPool.Clear();
            HeroTitle.Text = sourceName + " 没有连上";
            HeroMeta.Text = "去「服务器」检查地址或账号";
            HeroOverview.Text = string.Empty;
            HeroChips.ItemsSource = null;
            HeroChips.Visibility = Visibility.Collapsed;
            HeroDots.ItemsSource = null;
            HeroDots.Visibility = Visibility.Collapsed;
            HeroPrev.Visibility = Visibility.Collapsed;
            HeroNext.Visibility = Visibility.Collapsed;
            HideHeroExtras();
            Services.Trace.Write($"home core offline v={version} source={sourceName}");
            return;
        }

        var scopedCloud = _catalogScope is not null && AppServices.Instance.Settings.Sources
            .Any(s => s.Id == _catalogScope && s.Kind is ("p115" or "quark"));
        _heroTimer.Stop();
        _heroPool.Clear();
        _heroStepped = false;

        // 先用上次的数据把首屏铺满（海报有磁盘缓存，秒开），再去拉实时数据。
        // 网盘账号首页不使用服务器快照；服务器快照也按当前来源过滤，避免
        // 旧页面写下的跨源 Hero / 库 / 记录在切换来源时串进来。
        _snapshot = scopedCloud || customSourceId is not null ? null : ReadSnapshot(sourceId);
        if (_snapshot is not null)
        {
            ApplySnapshot(_snapshot, sourceId);
            Trace("缓存首屏");
        }

        // 服务器首页走带失败清单的库列表口径：部分源失败时失败原因也带回来，
        // 界面据此出错误态，不再静默缺源；自定义源走单源口径（无跨源聚合）。
        ApiResult<List<MediaLibraryDto>> librariesResult;
        List<SourceFailureDto> libraryFailures;
        if (customSourceId is null)
        {
            var detailed = await Task.Run(() => core.LibrariesDetailed()).ConfigureAwait(true);
            librariesResult = detailed.Ok && detailed.Data is not null
                ? ApiResult<List<MediaLibraryDto>>.Success(detailed.Data.Libraries)
                : ApiResult<List<MediaLibraryDto>>.Fail(detailed.Error ?? "未知错误");
            libraryFailures = detailed.Data?.Errors ?? new();
        }
        else
        {
            libraryFailures = new();
            librariesResult = await Task.Run(
                () => core.SourceLibraries(customSourceId)).ConfigureAwait(true);
        }
        Trace($"libraries: {librariesResult.Data?.Count ?? 0} 个");
        if (version != _loadVersion || !IsVisible)
        {
            Services.Trace.Write(
                $"home core stale libraries v={version} cur={_loadVersion} visible={IsVisible}");
            return;
        }
        if (!librariesResult.Ok || librariesResult.Data is null)
        {
            Services.Trace.Write(
                $"home core libraries failed v={version} err={librariesResult.Error}");

            if (_snapshot is null)
            {
                StatusText.Text = "读取媒体库失败：" + (librariesResult.Error ?? "未知错误");
                HeroTitle.Text = "读取媒体库失败";
                HeroMeta.Text = librariesResult.Error ?? "稍后点「重新连接」再试";
                HeroOverview.Text = string.Empty;
            }

            return;
        }

        if (customSourceId is not null && librariesResult.Data.Count > 0 &&
            librariesResult.Data.Any(l => string.Equals(l.Category, "live", StringComparison.OrdinalIgnoreCase)) &&
            Window.GetWindow(this) is MainWindow main)
        {
            main.OpenLiveSource(this, customSourceId);
            return;
        }

        // 各源失败原因整轮替换：源恢复（有库返回）后条目自然消失。单源范围
        // 只看自己的失败，「全部源」（ScopeAll）看全部；轮首已清空，这里整体写入。
        _libraryErrors = libraryFailures
            .Where(f => sourceId is null || sourceId == MainWindow.ScopeAll
                        || f.SourceId == sourceId)
            .GroupBy(f => f.SourceId)
            .ToDictionary(g => g.Key, g => g.First().Error);

        _libraries = isPrivateSession
            ? librariesResult.Data.Where(l => l.Category != "cloud" && l.SourceId == sourceId).ToList()
            : PrivacySourceRules.FilterLibraries(
                librariesResult.Data.Where(l => l.Category != "cloud"), services.Settings.PrivacySources)
                .Where(l => !sourceOk || l.SourceId == sourceId).ToList();
        SetCloudHomeChrome(scopedCloud);

        RefreshResolvedLibraries();
        LibrariesCount.Text = $"{_libraries.Count}";
        MyMediaMoreButton.Visibility = _libraries.Count > 0
            ? Visibility.Visible
            : Visibility.Collapsed;

        var recordsTask = Task.Run(core.Records);
        if (customSourceId is not null)
        {
            ApiResult<HomeFeedDto> home;
            try
            {
                home = await Task.Run(() => core.CustomHome(customSourceId)).ConfigureAwait(true);
            }
            catch (Exception ex) when (ex is ObjectDisposedException or DllNotFoundException
                or BadImageFormatException or EntryPointNotFoundException)
            {
                home = ApiResult<HomeFeedDto>.Fail(ex.Message);
            }
            if (version != _loadVersion || !IsVisible)
            {
                return;
            }

            if (home.Ok && home.Data is not null)
            {
                _customHomeError = null;
                _serverLibraryCards = BuildLibraryCards(_resolvedLibraries.Where(r =>
                    !r.Hidden && r.Library.Category != "hidden"));
                RebuildHomeLibraryCards();
                var customSections = ApplyCustomHomeFeed(home.Data, customSourceId);
                // 分类卡的拼贴封面用各栏目自己的条目：自定义源没有逐库预览页，
                // 以前这里没有候选图，卡片就一直是渐变占位。
                _artworkPages = BuildCustomHomeArtworkPages();
                _ = ApplyLibraryArtworkAsync(_artworkPages);
                // 海报逐行铺开，不等最后一张：首页先出来，图随后到。
                _ = ApplyCustomHomePostersAsync(customSections, version);
                var records = await recordsTask.ConfigureAwait(true);
                if (version != _loadVersion || !IsVisible)
                {
                    return;
                }
                if (records.Ok && records.Data is not null)
                {
                    ApplyRecords(records.Data, sourceId, sourceOk);
                }
                return;
            }

            // 记录自定义源首页加载失败原因：回退逐库后屏上仍无内容时，UI 据此出
            // 错误态（源名 + 原因 + 重试），不再静默让 Hero 停在「正在读取…」。
            _customHomeError = home.Error;
            Trace("custom home 不可用，回退逐库预览");
            ClearCustomHome();
        }

        // 各库首页和播放记录同时发：记录不依赖库列表，没必要排在后面。
        // 首页每行默认按「添加时间」倒序，和点进库里的默认排序一致；
        // 不传排序时各家服务器默认值不一样（飞牛入库倒序、Emby 按名称），
        // nas 的飞牛库会跟飞牛源显示不一样。
        var addedQuery = new ListQuery { Sort = "added", Descending = true };
        // hidden 分类只用于分类筛选，不是首页栏目；放首页会多打
        // 一整批慢请求，还在「我的媒体」里占位。仍保留在库菜单里按需进入。
        var homeLibraries = _visibleLibraries
            .Where(l => l.Category is not ("cloud" or "hidden"))
            .ToList();
        var pendingPages = homeLibraries
            .Select(library => (
                Library: library,
                Task: Task.Run(() =>
                {
                    var page = core.Items(library.Id, 1, PreviewPerLibrary, addedQuery);
                    return (Library: library, Page: page);
                })))
            .ToList();
        var pages = new List<(MediaLibraryDto Library, ApiResult<PagedDto<MediaItemDto>> Page)>(pendingPages.Count);
        while (pendingPages.Count > 0)
        {
            var completed = await Task.WhenAny(pendingPages.Select(p => p.Task)).ConfigureAwait(true);
            if (version != _loadVersion || !IsVisible)
            {
                Services.Trace.Write(
                    $"home core stale v={version} cur={_loadVersion} visible={IsVisible}");
                return;
            }

            pendingPages.RemoveAll(p => ReferenceEquals(p.Task, completed));
            pages.Add(await completed.ConfigureAwait(true));

            // 自定义源每库要等一次脚本请求：来一库就先画一行，别让最慢的源
            // 把整个首屏拖到十几秒之后才出现任何内容。
            var partial = pages
                .Where(p => p.Page.Ok && p.Page.Data is not null)
                .Select(p => new LibrarySnapshot
                {
                    Library = p.Library,
                    Items = p.Page.Data!.Items,
                    Total = p.Page.Data.KnownTotal,
                })
                .ToList();
            if (partial.Count > 0)
            {
                var partialSections = BuildSections(partial, _resolvedLibraries);
                ApplySections(partialSections);
                foreach (var card in partialSections.SelectMany(s2 => s2.Items))
                {
                    if (!string.IsNullOrWhiteSpace(card.PosterPath))
                    {
                        _ = card.ApplyPosterAsync(card.PosterPath);
                    }
                }
            }
        }

        if (version != _loadVersion || !IsVisible)
        {
            Services.Trace.Write(
                $"home core stale v={version} cur={_loadVersion} visible={IsVisible}");
            return;
        }

        Trace("items 全部回来");

        _serverLibraryCards = BuildLibraryCards(_resolvedLibraries.Where(r =>
            !r.Hidden && r.Library.Category != "hidden"));
        RebuildHomeLibraryCards();

        var snapshots = pages
            .Where(p => p.Page.Ok && p.Page.Data is not null)
            .Select(p => new LibrarySnapshot
            {
                Library = p.Library,
                Items = p.Page.Data!.Items,
                Total = p.Page.Data.KnownTotal,
            })
            .ToList();

        _lastSnapshots = snapshots;
        var sections = BuildSections(snapshots, _resolvedLibraries);
        _artworkPages = snapshots;
        _ = ApplyLibraryArtworkAsync(_artworkPages);

        // 库首页下载失败时以前完全静默，界面看起来像「这个库是空的」。
        var failed = pages.Where(p => !p.Page.Ok).ToList();

        // 缓存里已经有详情版的 Hero 就先留着，别退回列表海报再闪一下；
        // 当前来源没有可展示的服务器库时必须清空，不能把旧来源 Hero 留下来。
        if (_heroPool.Count == 0 || (_libraries.Count == 0 && snapshots.Count == 0))
        {
            ApplyHeroPool(null, snapshots);
        }

        ApplySections(sections);
        StatusText.Text = failed.Count switch
        {
            0 => "",
            _ when failed.Count == pages.Count =>
                "读取库内容失败：" + (failed[0].Page.Error ?? "未知错误"),
            _ => "部分库读取失败：" + string.Join("、", failed.Select(p => p.Library.Title)),
        };
        _libraryReadFailed = failed.Count > 0;
        Trace("sections 画完");
        Services.Trace.Write($"home core done v={version} libs={_libraries.Count} failed={failed.Count}");

        if (_heroPool.Count > 0)
        {
            // 池子可能是缓存 / 上一轮补齐留下的，用户也许已经翻到某帧：
            // 只有刚用列表海报建池（_heroIndex 还停在 0）才跳回第一帧。
            await ShowHeroAsync(_heroPool.Count > 1 ? _heroIndex : 0).ConfigureAwait(true);
            Trace("hero 首帧（列表海报）");
        }
        else if (homeLibraries.Count > 0)
        {
            // 兜底标题也走解析后的显示名：homeLibraries 存的是 DTO，
            // 直接拿 .Title 会绕过用户别名。
            HeroTitle.Text = _resolvedLibraries.First(r =>
                !r.Hidden && r.Library.Category != "hidden").Title;
            HeroMeta.Text = "";
            HeroOverview.Text = "这个库里还没有条目。";
            HideHeroExtras();
        }

        // 源已连接但媒体库列表读取失败（如 Emby /Views 403）：整表口径会静默
        // 跳过失败源，主区域仍无内容时出明确错误态（源名 + 原因 + 重试），
        // 不再静默缺源、也不误报「这个库里还没有条目」——源已经在了，只是
        // 库列表这次没读出来。有内容时不盖内容：失败信息只进 StatusText
        // （可诊断，不打扰正在看的内容）。重试钮复用 RefreshHome（与首拉同
        // 入口，重取库列表）。与自定义源首页错误同屏时库失败优先（与手机同序）。
        var libraryErrorDetails = _libraryErrors
            .OrderBy(kv => kv.Key)
            .Select(kv => $"「{SourceDisplayName(kv.Key)}」：{kv.Value}")
            .ToList();
        if (libraryErrorDetails.Count > 0)
        {
            Services.Trace.Write(
                $"home core library errors v={version}: "
                + string.Join(" | ", _libraryErrors.Select(kv => kv.Key + "=" + kv.Value)));
        }

        if (libraryErrorDetails.Count > 0 && sections.Count == 0 && _heroPool.Count == 0)
        {
            // 真全空：错误卡接管主区域（与 mac 首页错误卡同版式：图标 + 标题 +
            // 逐源原因 + 重试胶囊钮），hero 与它的占位一并收起，不留半截横幅
            // 把失败文字摊在图上。重试钮在卡里，同走 RefreshHome（首拉同入口，
            // 重取库列表）。与自定义源首页错误同屏时库失败优先（与手机同序）。
            ShowHomeErrorCard("媒体库加载失败", libraryErrorDetails);
        }
        else if (_customHomeError is not null && sections.Count == 0 && _heroPool.Count == 0)
        {
            // 自定义源首页加载失败：回退逐库后主区域仍无内容时出同一张错误卡
            // （标题按失败原因给，与 mac 同）——源已经在了，只是这次没加载出来。
            var customName = services.Connections.FirstOrDefault(c => c.Id == customSourceId)?.Name
                ?? services.Settings.Sources.FirstOrDefault(s => s.Id == customSourceId)?.Name
                ?? sourceName;
            var customReasons = string.IsNullOrEmpty(customName)
                ? new List<string> { _customHomeError }
                : new List<string> { $"「{customName}」：{_customHomeError}" };
            ShowHomeErrorCard("首页加载失败", customReasons);
        }
        else
        {
            // 有内容时不盖内容：失败信息只进底部一行诊断（与 mac 的 Caption 同
            // 口径「源名 媒体库读取失败：原因」），不压错误卡也不另给重试钮
            // （出口在顶栏刷新）；_libraryReadFailed 是另一态（库第一页读取失败），
            // 它的重试钮照旧；都没有时收起。
            if (libraryErrorDetails.Count > 0 && StatusText.Text.Length == 0)
            {
                StatusText.Text = string.Join("；", _libraryErrors
                    .OrderBy(kv => kv.Key)
                    .Select(kv => $"「{SourceDisplayName(kv.Key)}」媒体库读取失败：{kv.Value}"));
            }
            HomeRetryButton.Visibility =
                _libraryReadFailed ? Visibility.Visible : Visibility.Collapsed;
        }

        // 继续观看（当前源的全部记录，取前 12 条未看完的）。
        // 排在 hero 详情补齐之前：hero 取样要按「继续观看露出的 id」去重，
        // 记录没到就开跑的话，排除表是空的，去重形同虚设。
        var recordsResult = await recordsTask.ConfigureAwait(true);
        if (recordsResult.Ok && recordsResult.Data is not null)
        {
            ApplyRecords(recordsResult.Data, sourceId, sourceOk);
            Trace("records 画完");
        }
        else if (recordsResult.Data is null && StatusText.Text.Length == 0)
        {
            // 继续观看失败不影响库内容，但别让「没有记录」和「读不到记录」长得一样。
            StatusText.Text = "读取观看记录失败：" + (recordsResult.Error ?? "未知错误");
        }

        // 详情补齐横版图和简介，不挡首屏。
        _ = UpgradeHeroAsync(snapshots, sourceId, version);

        // 快照不等海报：结构 / 列表 / 记录已经齐了就先落盘，下次启动直接铺出来；
        // 以前要等全部海报（含慢图 / 超时）下完才写，慢图会把快照写盘一起拖住。
        var snapshotRecords = recordsResult.Ok && recordsResult.Data is not null
            ? recordsResult.Data
                .Where(r => isPrivateSession
                    ? r.SourceId == sourceId
                    : (!services.IsPrivateSource(r.SourceId) && (!sourceOk || r.SourceId == sourceId)))
                .ToList()
            : null;
        WriteSnapshot(sourceId, snapshots, _heroPool, snapshotRecords);

        // 库卡片与分组里的海报最后补，先把结构画出来。
        var all = sections.SelectMany(s2 => s2.Items).ToList();
        await Task.WhenAll(all.Select(c => c.ApplyPosterAsync(c.PosterPath))).ConfigureAwait(true);
        await Task.WhenAll(_libraryCards
            .SelectMany(c => c.Arts)
            .Where(a => !string.IsNullOrWhiteSpace(a.Path))
            .Select(a => a.ApplyPosterAsync(a.Path))).ConfigureAwait(true);
        Trace("首屏海报下载完成");
    }

    // —— 首页媒体库配置（顺序 / 别名 / 隐藏）——

    private void RefreshResolvedLibraries()
    {
        _resolvedLibraries = HomeLibraryConfig.ResolveGrouped(
            _libraries, AppServices.Instance.Settings.HomeLibraries);
        _visibleLibraries = _resolvedLibraries
            .Where(r => !r.Hidden)
            .Select(r => r.Library)
            .ToList();

        AllHiddenCard.Visibility = _libraries.Count > 0 && _visibleLibraries.Count == 0
            ? Visibility.Visible
            : Visibility.Collapsed;
        AllHiddenHint.Text = $"{_libraries.Count} 个媒体库不在首页显示";
    }

    private string DisplayTitle(string libraryId) =>
        _resolvedLibraries.FirstOrDefault(r => r.Library.Id == libraryId)?.Title
        ?? MediaText.Clean(_libraries.FirstOrDefault(l => l.Id == libraryId)?.Title);

    /// <summary>最近一次画到首页的 sections：右键标记后就地按 Id 更新「已看」角标。</summary>
    private List<LibrarySection> _sections = new();

    private void ApplySections(List<LibrarySection> sections)
    {
        _sections = sections;
        Sections.ItemsSource = sections;
    }

    /// <summary>库卡清单和首页同一份数据；整页打开时同步。</summary>
    private void SyncMyMediaCards()
    {
        MyMediaCards.ItemsSource = _libraryCards;
        if (MyMediaRoot.Visibility == Visibility.Visible)
        {
            UpdateMyMediaEmpty();
        }
    }

    private void UpdateMyMediaEmpty()
    {
        var visible = _libraryCards.Count;
        MyMediaCount.Text = $"{visible} 个";
        MyMediaEmpty.Visibility = visible == 0 ? Visibility.Visible : Visibility.Collapsed;
        MyMediaEmpty.Text = _libraries.Count == 0
            ? "还没有媒体库。"
            : "所有媒体库都已隐藏，点右上角「管理」恢复。";
        MyMediaManageButton.Visibility = _libraries.Count > 0
            ? Visibility.Visible
            : Visibility.Collapsed;
    }

    /// <summary>改名 / 排序后就地重排，不重新请求服务器；隐藏变化走 RefreshHome。</summary>
    private void ApplyHomeLibraryConfig()
    {
        RefreshResolvedLibraries();
        _serverLibraryCards = BuildLibraryCards(_resolvedLibraries.Where(r => !r.Hidden));
        RebuildHomeLibraryCards();
        _ = ApplyLibraryArtworkAsync(_artworkPages);
        if (_customHomeSourceId is not null)
        {
            return;
        }
        var visibleIds = _visibleLibraries.Select(l => l.Id).ToHashSet(StringComparer.Ordinal);
        var pages = _lastSnapshots.Where(p => visibleIds.Contains(p.Library.Id)).ToList();
        ApplySections(BuildSections(pages, _resolvedLibraries));
    }

    private void ClearCustomHome()
    {
        _customHomeSourceId = null;
        _customHomeSections.Clear();
    }

    /// <summary>栏目「更多」按 moreId + moreTarget 分派；旧核心缺少 moreTarget 时走原规则。</summary>
    private SectionMoreAction? ResolveSectionMore(HomeSectionDto section, string sourceId)
    {
        var decision = HomeSectionMoreResolver.Resolve(
            section, sourceId, _libraries, _resolvedLibraries);
        return decision is null
            ? null
            : new SectionMoreAction(
                decision.Id,
                decision.Kind == HomeSectionMoreKind.List,
                decision.Title,
                decision.SourceId);
    }

    private List<LibrarySection> BuildCustomSections(IReadOnlyList<HomeSectionDto> sections)
    {
        var sourceId = _customHomeSourceId ?? "";
        return sections.Select(section => new LibrarySection
        {
            Id = section.Id,
            Title = MediaText.Clean(section.Title),
            CountLabel = HomeLibraryConfig.CountLabel(section.ItemCount),
            MoreAction = ResolveSectionMore(section, sourceId),
            Items = new ObservableCollection<ItemCard>(
                section.Items.Select(i => ToCard(i, showWatchedBadge: true))),
        }).ToList();
    }

    private List<LibrarySection> ApplyCustomHomeFeed(HomeFeedDto feed, string sourceId)
    {
        _customHomeSourceId = sourceId;
        _customHomeSections.Clear();
        _customHomeSections.AddRange(feed.Sections);
        _lastSnapshots.Clear();
        _artworkPages.Clear();

        var sections = BuildCustomSections(_customHomeSections);
        ApplySections(sections);
        ApplyCustomHero(_customHomeSections);
        StatusText.Text = "";
        return sections;
    }

    /// <summary>详情返回时保留栏目和 Hero，只替换仍相同栏目的条目。</summary>
    private List<LibrarySection> RefreshCustomHomeFeed(HomeFeedDto feed, string sourceId)
    {
        _customHomeSections.Clear();
        _customHomeSections.AddRange(feed.Sections);
        _lastSnapshots.Clear();
        _artworkPages.Clear();

        var freshSections = BuildCustomSections(_customHomeSections);
        var canMerge = _customHomeSourceId == sourceId &&
            _sections.Count == freshSections.Count;
        for (var i = 0; canMerge && i < freshSections.Count; i++)
        {
            canMerge = _sections[i].Id == freshSections[i].Id &&
                _sections[i].Title == freshSections[i].Title &&
                _sections[i].MoreAction == freshSections[i].MoreAction &&
                _sections[i].CountLabel == freshSections[i].CountLabel;
        }

        if (!canMerge)
        {
            _customHomeSourceId = sourceId;
            ApplySections(freshSections);
            StatusText.Text = "";
            return freshSections;
        }

        for (var i = 0; i < freshSections.Count; i++)
        {
            var items = _sections[i].Items;
            items.Clear();
            foreach (var card in freshSections[i].Items)
            {
                items.Add(card);
            }
        }
        StatusText.Text = "";
        return _sections;
    }

    private void ApplyCustomHero(IReadOnlyList<HomeSectionDto> sections)
    {
        _heroTimer.Stop();
        _heroPool.Clear();
        _heroIndex = 0;
        var items = sections.SelectMany(s => s.Items)
            .Where(i => !string.IsNullOrWhiteSpace(i.PosterPath) ||
                        !string.IsNullOrWhiteSpace(i.BackdropPath))
            .OrderBy(_ => Random.Shared.Next())
            .ToList();
        _heroPool.AddRange(HeroSpread(items, i => i.SourceId, i => i.Title, HeroPoolSize)
            .Select(i => ToHeroFromItem(i) with
            {
                BackdropPath = i.BackdropPath,
                Overview = i.Overview ?? "",
            }));

        if (_heroPool.Count > 0)
        {
            _ = ShowHeroAsync(0);
            return;
        }

        HeroTitle.Text = "暂无首页内容";
        HeroMeta.Text = "";
        HeroOverview.Text = "";
        HeroChips.ItemsSource = null;
        HeroChips.Visibility = Visibility.Collapsed;
        HeroDots.ItemsSource = null;
        HeroDots.Visibility = Visibility.Collapsed;
        HeroPrev.Visibility = Visibility.Collapsed;
        HeroNext.Visibility = Visibility.Collapsed;
        HideHeroExtras();
        HeroFit.Visibility = Visibility.Collapsed;
        HeroBlur.Visibility = Visibility.Collapsed;
        HeroPoster.Visibility = Visibility.Collapsed;
        HeroFade.Visibility = Visibility.Collapsed;
        HeroNeutral.Visibility = Visibility.Visible;
        CurrentHeroBackdrop = null;
        HeroBackdropChanged?.Invoke(null);
    }

    /// <summary>
    /// 自定义首页海报：逐行、限并发地铺。以前是一次 <c>Task.WhenAll</c> 打完所有卡，
    /// 站点限速时整页要等最慢的那张；现在首屏几行先到，后面的行依次补。
    /// </summary>
    private async Task ApplyCustomHomePostersAsync(IReadOnlyList<LibrarySection> sections, int version)
    {
        try
        {
            foreach (var section in sections)
            {
                if (version != _loadVersion || !IsVisible)
                {
                    return;
                }

                await Task.WhenAll(section.Items.Select(card => LoadCustomPosterAsync(card, version))).ConfigureAwait(true);
            }
        }
        catch (Exception ex)
        {
            // 海报失败只留渐变占位，不影响首页其余部分。
            Services.Trace.Write("custom home posters " + ex.GetType().Name);
        }
    }

    private async Task LoadCustomPosterAsync(ItemCard card, int version)
    {
        await CustomPosterSlots.WaitAsync().ConfigureAwait(true);
        try
        {
            if (version != _loadVersion || !IsVisible)
            {
                return;
            }

            await card.ApplyPosterAsync(card.PosterPath).ConfigureAwait(true);
        }
        finally
        {
            CustomPosterSlots.Release();
        }
    }

    /// <summary>
    /// 自定义源的库卡封面候选：栏目和库一一对应时，用这一栏的条目拼贴。
    /// 自定义源没有逐库预览页，这里不给候选，分类卡就只有渐变占位。
    /// </summary>
    private List<LibrarySnapshot> BuildCustomHomeArtworkPages()
    {
        var pages = new List<LibrarySnapshot>();
        foreach (var section in _customHomeSections)
        {
            if (!string.Equals(section.MoreTarget, "list", StringComparison.Ordinal) ||
                string.IsNullOrEmpty(section.MoreId) || section.Items.Count == 0)
            {
                continue;
            }

            var library = _libraries.FirstOrDefault(l => l.Id == section.MoreId);
            if (library is null || pages.Any(page => page.Library.Id == library.Id))
            {
                continue;
            }

            pages.Add(new LibrarySnapshot { Library = library, Items = section.Items.ToList() });
        }

        return pages;
    }

    private async Task RefreshCustomHomeAsync(MediaCore core, string sourceId, int version)
    {
        var services = AppServices.Instance;
        if (services.Settings.LastSourceId != sourceId ||
            !services.Connections.Any(c => c.Id == sourceId && c.Ok) ||
            !string.Equals(SourceKind(sourceId), "custom", StringComparison.OrdinalIgnoreCase))
        {
            return;
        }

        ApiResult<HomeFeedDto> home;
        try
        {
            home = await Task.Run(() => core.CustomHome(sourceId)).ConfigureAwait(true);
        }
        catch (Exception ex) when (ex is ObjectDisposedException or DllNotFoundException
            or BadImageFormatException or EntryPointNotFoundException)
        {
            home = ApiResult<HomeFeedDto>.Fail(ex.Message);
        }
        if (version != _loadVersion || !IsVisible || _customHomeSourceId != sourceId ||
            !home.Ok || home.Data is null)
        {
            return;
        }

        var sections = RefreshCustomHomeFeed(home.Data, sourceId);
        _artworkPages = BuildCustomHomeArtworkPages();
        _ = ApplyLibraryArtworkAsync(_artworkPages);
        await ApplyCustomHomePostersAsync(sections, version).ConfigureAwait(true);
    }

    private string SourceNameFor(string sourceId) =>
        AppServices.Instance.Connections.FirstOrDefault(c => c.Id == sourceId)?.Name
        ?? AppServices.Instance.Settings.Sources.FirstOrDefault(s => s.Id == sourceId)?.Name
        ?? sourceId;

    // —— 首页数据装配（缓存和实时共用）——

    private void RebuildHomeLibraryCards()
    {
        _libraryCards = _serverLibraryCards.Concat(_cloudLibraryCards).ToList();
        LibraryCards.ItemsSource = _libraryCards;
        SyncMyMediaCards();
        LibrariesCount.Text = $"{_libraryCards.Count}";
        MyMediaMoreButton.Visibility = _libraryCards.Count > 0
            ? Visibility.Visible
            : Visibility.Collapsed;
    }

    private List<LibraryCardItem> BuildLibraryCards(IEnumerable<ResolvedHomeLibrary> libraries)
    {
        var items = libraries.ToList();
        // 核心不再往标题里拼「· 源名」：只有「全部源」里真的重名时才在卡片下方
        // 标一行服务器名；单源范围里每张卡都挂同一个名字，纯噪音。
        var duplicated = AppServices.Instance.Settings.LastSourceId == MainWindow.ScopeAll
            ? items.GroupBy(item => item.Title, StringComparer.Ordinal)
                .Where(group => group.Count() > 1)
                .SelectMany(group => group)
                .Select(item => item.Library.Id)
                .ToHashSet(StringComparer.Ordinal)
            : new HashSet<string>(StringComparer.Ordinal);
        return items.Select(item =>
        {
            var library = item.Library;
            var label = duplicated.Contains(library.Id) ? SourceNameFor(library.SourceId) : "";
            if (library.ItemCount is >= 0)
            {
                label = label.Length == 0 ? $"{library.ItemCount} 条" : $"{label} · {library.ItemCount} 条";
            }
            var card = new LibraryCardItem
            {
                Id = library.Id,
                SourceId = library.SourceId,
                Title = item.Title,
                // 空串也占住这一行（xaml 里 MinHeight），同一行卡片底部才齐平。
                SourceLabel = label,
                Initial = Palette.InitialOf(item.Title),
                PosterPath = library.PosterPath,
            };
            card.UseGradient(library.Id + item.Title);
            card.ShuffleVisibility = AppServices.Instance.Settings.LibraryShuffle
                ? Visibility.Visible
                : Visibility.Collapsed;
            return card;
        }).ToList();
    }

    private List<LibrarySnapshot> _artworkPages = new();
    /// <summary>图片 / 拼贴缓存作用域：只跟核心实例与源 / 拼贴配置走，不含连接
    /// 状态（见 <see cref="ArtworkScopeSignature"/>）。同一轮加载内稳定，配置或
    /// 核心实例变了才换。</summary>
    private string _artworkScope = "";
    private MediaCore? _artworkCore;

    /// <summary>
    /// 图片 / 拼贴缓存作用域的采样点。以前直接用 ConnectionSignature()：它带每个源
    /// 的 c/ok/no 瞬态后缀，冷启动各源陆续连上 / 超时，作用域每轮都变，库拼贴的
    /// 内存 / 磁盘缓存与拼贴缓存全部 miss，同一组封面被重复下载解码（用户报的
    /// 「图片刷新 2-3 次」）。改成稳定指纹：核心实例 + 源 / 拼贴配置 + 随机播放，
    /// 不含连接状态——冷启动各轮重载命中同一份缓存。原有语义保留：核心实例变化
    /// （重连 / 换源）仍换作用域（旧核心的图不能再用），源配置 / 拼贴偏好变化仍
    /// 换作用域（旧缓存作废）。重载触发逻辑（ConnectionSignature / _loadedSignature）
    /// 不归这里管，不受影响。
    /// </summary>
    private static string ArtworkScopeSignature() =>
        LibraryCollagePolicy.ArtworkScope(
            AppServices.Instance.Core is { } core
                ? core.InstanceId.ToString(CultureInfo.InvariantCulture)
                : null,
            AppServices.Instance.Settings.LastSourceId,
            System.Text.Json.JsonSerializer.Serialize(AppServices.Instance.Settings.Sources),
            System.Text.Json.JsonSerializer.Serialize(AppServices.Instance.Settings.LibraryCollages),
            AppServices.Instance.Settings.LibraryShuffle.ToString());

    private string CollageSourceFingerprint(string? sourceId)
    {
        var settings = AppServices.Instance.Settings;
        var source = settings.Sources.FirstOrDefault(item => item.Id == sourceId);
        return LibraryCollagePolicy.Fingerprint(_artworkScope, sourceId,
            System.Text.Json.JsonSerializer.Serialize(source),
            System.Text.Json.JsonSerializer.Serialize(settings.CollageFor(sourceId)));
    }

    private static string? SourceKind(string? sourceId) =>
        AppServices.Instance.Connections.FirstOrDefault(c => c.Id == sourceId)?.Kind
        ?? AppServices.Instance.Settings.Sources.FirstOrDefault(s => s.Id == sourceId)?.Kind;

    /// <summary>源的展示名：连接记录优先，其次设置列表，都没有退回 id。</summary>
    private static string SourceDisplayName(string sourceId) =>
        AppServices.Instance.Connections.FirstOrDefault(c => c.Id == sourceId)?.Name
        ?? AppServices.Instance.Settings.Sources.FirstOrDefault(s => s.Id == sourceId)?.Name
        ?? sourceId;

    /// <summary>首页加载失败错误态卡（与 mac 首页错误卡同版式：图标 + 标题 +
    /// 逐源原因 + 重试胶囊钮）。真全空时由它接管主区域：hero 与它的占位一并
    /// 收起，不留半截横幅把失败文字摊在图上；底部 StatusText / 旧重试钮收起
    /// （原因在卡里、出口在卡里的重试钮）。重试与首拉同入口（RefreshHome，
    /// _loadVersion 世代守卫 + 单飞），有库列表失败记录时先重取库列表。</summary>
    private void ShowHomeErrorCard(string title, IReadOnlyList<string> reasons)
    {
        HomeErrorTitle.Text = title;
        HomeErrorReasons.Text = string.Join("\n", reasons);
        HomeErrorCard.Visibility = Visibility.Visible;
        // 顶栏是悬浮的（52px）：hero 收起后内容会顶到窗口顶钻到顶栏底下，
        // 占位给卡片让出顶栏下方的间距。
        HomeErrorTopSpacer.Visibility = Visibility.Visible;
        // 接管主区域时空栏目头不留在卡下面（mac 同口径：空块不渲染）——继续
        // 观看的头 / 行 / 空态文案与我的媒体的头 / 行一并收起，下一轮轮首
        // 或正常渲染恢复。
        ContinueHeader.Visibility = Visibility.Collapsed;
        ContinueRowGrid.Visibility = Visibility.Collapsed;
        ContinueEmpty.Visibility = Visibility.Collapsed;
        MyMediaHeader.Visibility = Visibility.Collapsed;
        MyMediaRow.Visibility = Visibility.Collapsed;
        HeroShell.Visibility = Visibility.Collapsed;
        HeroPlaceholder.Visibility = Visibility.Collapsed;
        StatusText.Text = string.Empty;
        HomeRetryButton.Visibility = Visibility.Collapsed;
        HideHeroExtras();
        _heroTimer.Stop();
    }

    /// <summary>Plex 关闭「生成海报墙」后的统一回退图；加载失败就让原封面兜底。</summary>
    private static readonly Lazy<BitmapSource?> PlexFallbackCover = new(LoadPlexFallbackCover);

    private static BitmapSource? LoadPlexFallbackCover()
    {
        try
        {
            var path = System.IO.Path.Combine(
                AppContext.BaseDirectory, "Assets", "plex-library-fallback.png");
            if (!System.IO.File.Exists(path)) return null;

            var bitmap = new BitmapImage();
            bitmap.BeginInit();
            bitmap.UriSource = new Uri(path, UriKind.Absolute);
            bitmap.CacheOption = BitmapCacheOption.OnLoad;
            bitmap.DecodePixelWidth = 640;
            bitmap.EndInit();
            bitmap.Freeze();
            return bitmap;
        }
        catch (Exception ex)
        {
            Services.Trace.Write("plex fallback failed: " + ex.GetType().Name);
            return null;
        }
    }

    private async Task ApplyLibraryArtworkAsync(IReadOnlyList<LibrarySnapshot> pages)
    {
        _artworkCancellation?.Cancel();
        _artworkCancellation?.Dispose();
        _artworkCancellation = new CancellationTokenSource();
        var cancellation = _artworkCancellation.Token;
        var core = AppServices.Instance.Core;
        if (!ReferenceEquals(_artworkCore, core))
        {
            // 换了核心实例（重连 / 换源）：旧核心的图不能再用，换新作用域。
            // 稳定指纹里带核心实例标识，重采一次自然换键。
            _artworkCore = core;
            _artworkScope = ArtworkScopeSignature();
        }
        var cards = _libraryCards.ToArray();
        try
        {
            // Limit concurrency across libraries; each wall needs at most eight small images.
            foreach (var card in cards)
            {
                cancellation.ThrowIfCancellationRequested();
                if (!IsVisible || !ReferenceEquals(core, AppServices.Instance.Core)) return;
                var fingerprint = CollageSourceFingerprint(card.SourceId);
                var options = AppServices.Instance.Settings.CollageFor(card.SourceId);
                bool Current() => !cancellation.IsCancellationRequested && IsVisible &&
                    ReferenceEquals(core, AppServices.Instance.Core) && _libraryCards.Contains(card) &&
                    fingerprint == CollageSourceFingerprint(card.SourceId);

                try
                {
                    if (options.Enabled)
                    {
                        var needs = LibraryCollageOptions.ArtworkNeeds(options.Style);
                        var candidates = card.Id.StartsWith("catalog:", StringComparison.Ordinal)
                            ? (_cloudArtworks.TryGetValue(card.Id, out var cloudWorks)
                                ? cloudWorks
                                : new List<(string? Kind, string? Poster, string? Backdrop)>())
                            : (pages.FirstOrDefault(page => page.Library.Id == card.Id)?.Items
                                    ?? new List<MediaItemDto>())
                                .Select(item =>
                                    ((string?)item.Kind, item.PosterPath, item.BackdropPath)).ToList();
                        var posters = LibraryCollagePolicy.SelectPosters(candidates,
                            Math.Max(1, needs.Posters));
                        var backdrops = LibraryCollagePolicy.SelectBackdrops(candidates,
                            Math.Max(1, needs.Backdrops));
                        // 封面只烙库名：核心已不再拼源名，别名优先。
                        var title = card.Title;
                        var key = LibraryCollagePolicy.Fingerprint("wall-v3-600x300", fingerprint,
                            card.Id, title, options.Style,
                            System.Text.Json.JsonSerializer.Serialize(posters),
                            System.Text.Json.JsonSerializer.Serialize(backdrops));
                        var collage = Services.LibraryCollage.Cached(key);
                        if (collage is null && (posters.Count > 0 || backdrops.Count > 0))
                        {
                            var posterTask = Task.WhenAll(posters.Select(path =>
                                PosterLoader.LoadScopedAsync(path, 240, core, fingerprint)));
                            var backdropTask = Task.WhenAll(backdrops.Select(path =>
                                PosterLoader.LoadScopedAsync(path, 240, core, fingerprint)));
                            await Task.WhenAll(posterTask, backdropTask)
                                .WaitAsync(cancellation).ConfigureAwait(true);
                            if (!Current()) return;
                            var validPosters = (await posterTask).OfType<BitmapSource>().ToList();
                            var validBackdrops = (await backdropTask).OfType<BitmapSource>().ToList();
                            collage = Services.LibraryCollage.Compose(validPosters, validBackdrops,
                                title, options.Style);
                            if (collage is not null && validPosters.Count == posters.Count &&
                                validBackdrops.Count == backdrops.Count)
                            {
                                Services.LibraryCollage.Remember(key, collage);
                            }
                        }
                        if (collage is not null && Current())
                        {
                            card.ApplyGeneratedCover(collage);
                            continue;
                        }
                    }

                    if (!options.Enabled &&
                        string.Equals(SourceKind(card.SourceId), "plex", StringComparison.OrdinalIgnoreCase) &&
                        PlexFallbackCover.Value is { } plexFallback)
                    {
                        if (Current()) card.ApplyLibraryCover(plexFallback);
                        continue;
                    }

                    // Empty libraries and failed images retain the existing cover/placeholder.
                    var cover = await PosterLoader.LoadScopedAsync(card.PosterPath, 400, core, fingerprint)
                        .WaitAsync(cancellation).ConfigureAwait(true);
                    if (Current() && cover is not null) card.ApplyLibraryCover(cover);
                }
                catch (OperationCanceledException) { throw; }
                catch (Exception ex)
                {
                    // Retry on refresh/re-entry. Do not log URLs or credentials.
                    Services.Trace.Write("library artwork failed: " + ex.GetType().Name);
                }
            }
        }
        catch (OperationCanceledException) { }
    }

    private List<LibrarySection> BuildSections(
        IReadOnlyList<LibrarySnapshot> pages,
        IReadOnlyList<ResolvedHomeLibrary> resolved)
    {
        var titles = resolved
            .GroupBy(r => r.Library.Id, StringComparer.Ordinal)
            .ToDictionary(g => g.Key, g => g.First().Title, StringComparer.Ordinal);
        var sections = new List<LibrarySection>();
        foreach (var page in pages)
        {
            sections.Add(new LibrarySection
            {
                Id = page.Library.Id,
                Title = titles.GetValueOrDefault(page.Library.Id)
                        ?? MediaText.Clean(page.Library.Title),
                MoreAction = new SectionMoreAction(page.Library.Id, IsLibrary: true),
                CountLabel = HomeLibraryConfig.CountLabel(page.Library.ItemCount ??
                    (string.Equals(SourceKind(page.Library.SourceId), "custom", StringComparison.OrdinalIgnoreCase)
                        ? null : page.Total)),
                Items = new ObservableCollection<ItemCard>(
                    page.Items.Select(i => ToCard(i, showWatchedBadge: true))),
            });

            // 「我的媒体」用最近入库的三张海报拼图，和列表顺序一致。
            var card = _libraryCards.FirstOrDefault(c => c.Id == page.Library.Id);
            if (card is not null && card.Arts.Count == 0 &&
                string.IsNullOrWhiteSpace(card.PosterPath))
            {
                foreach (var item in page.Items
                             .Where(i => !string.IsNullOrWhiteSpace(i.PosterPath))
                             .Take(3))
                {
                    var art = new LibraryArt
                    {
                        Path = item.PosterPath,
                        Initial = Palette.InitialOf(item.Title),
                    };
                    art.UseGradient(item.Id + item.Title);
                    card.Arts.Add(art);
                }
            }
        }

        return sections;
    }

    /// <summary>
    /// 详情转 Hero，详情里缺海报时回落到列表接口那一份。
    /// 飞牛有些剧集的 `/item/&lt;guid&gt;` 详情 `posters` 是空的，只按详情建池会把
    /// 海报弄丢，海报卡只剩渐变占位（用户报）。
    /// </summary>
    private static HeroItem HeroFromDetail(
        MediaDetailDto detail, IReadOnlyDictionary<string, string> listPosters)
    {
        var hero = ToHero(detail);
        return string.IsNullOrWhiteSpace(hero.PosterPath) &&
               listPosters.TryGetValue(hero.Id, out var poster)
            ? hero with { PosterPath = poster }
            : hero;
    }

    /// <summary>列表里各条目的海报（详情缺海报时回落用）。</summary>
    private static Dictionary<string, string> ListPosters(
        IReadOnlyList<LibrarySnapshot> pages)
    {
        var map = new Dictionary<string, string>();
        foreach (var item in pages.SelectMany(p => p.Items))
        {
            if (!string.IsNullOrWhiteSpace(item.PosterPath))
            {
                map[item.Id] = item.PosterPath;
            }
        }

        return map;
    }

    private void ApplyHeroPool(IReadOnlyList<MediaDetailDto>? details, IReadOnlyList<LibrarySnapshot> pages)
    {
        _heroPool.Clear();

        // 列表接口给的海报：飞牛有些剧集的详情里 `posters` 是空的（实测「良辰入清欢」
        // 「辩词与心跳」），只按详情建池会把海报丢掉，海报卡只剩渐变占位（用户报）。
        var listPosters = ListPosters(pages);

        if (details is { Count: > 0 })
        {
            var picked = HeroSpread(
                details
                    .Where(d => !string.IsNullOrWhiteSpace(d.BackdropPath) ||
                                !string.IsNullOrWhiteSpace(d.PosterPath))
                    // 有横版图的排前面：竖版海报裁成横幅会放大、也不好看。
                    .OrderBy(d => string.IsNullOrWhiteSpace(d.BackdropPath) ? 1 : 0)
                    .ThenByDescending(d => HeroQuality(d.Title))
                    .ThenBy(d => string.IsNullOrWhiteSpace(d.Overview) ? 1 : 0)
                    .ThenByDescending(d => d.Rating ?? 0)
                    .ToList(),
                d => LibrarySourceOf(d.Id),
                d => d.Title,
                HeroPoolSize);

            _heroPool.AddRange(picked.Select(d => HeroFromDetail(d, listPosters)));
            return;
        }

        // 首帧兜底也用随机顺序：列表行按「最近添加」排，但 Hero 不该总从最新入库的那几个开始。
        _heroPool.AddRange(HeroSpread(
                pages.SelectMany(p => p.Items
                        .Where(item => !string.IsNullOrWhiteSpace(item.PosterPath)))
                    .OrderBy(_ => Random.Shared.Next())
                    .ToList(),
                item => item.SourceId,
                item => item.Title,
                HeroPoolSize)
            .Select(ToHeroFromItem));
    }

    /// <summary>
    /// 「全部源」下让各源都有机会进 Hero：先按**源**轮流各露一条（保证每个源都出现），
    /// 再按传入顺序补满 <paramref name="target"/> 条。
    /// 不设「每源 N 条」的硬上限：库里只有一个源有海报（或只有一个库）时，
    /// 硬上限会把圆点压成两三个——用户 2026-12-01 明确否掉了这个做法。
    /// 单源范围走独立分支：照原顺序、同标题去重、收到 <paramref name="target"/> 条为止
    /// ——已验收的单源轮播不能因为这个改动变样。
    /// </summary>
    private static List<T> HeroSpread<T>(
        IReadOnlyList<T> items, Func<T, string?> sourceOf, Func<T, string?> titleOf, int target)
    {
        var seen = new HashSet<string>();

        // 单源：照原顺序取，不按源轮流（只有一个源），只做同标题去重并收到 8 条。
        if (AppServices.Instance.Settings.LastSourceId != MainWindow.ScopeAll)
        {
            var solo = new List<T>(Math.Min(target, items.Count));
            foreach (var item in items)
            {
                if (solo.Count >= target)
                {
                    break;
                }

                if (seen.Add(HeroTitleKey(titleOf(item))))
                {
                    solo.Add(item);
                }
            }

            return solo;
        }

        var spread = new List<T>(Math.Min(target, items.Count));

        void Take(T item)
        {
            if (spread.Count >= target)
            {
                return;
            }

            // 同标题跨源去重：重复的跳过，继续往后取，别让去重把圆点变少。
            if (seen.Add(HeroTitleKey(titleOf(item))))
            {
                spread.Add(item);
            }
        }

        // 第一轮：每个源先露一条，顺序按源在列表里出现的先后。
        foreach (var group in items.GroupBy(item => sourceOf(item) ?? ""))
        {
            Take(group.First());
        }

        // 补满：按传入顺序往后取，直到够 target 条或者取完。
        foreach (var item in items)
        {
            if (spread.Count >= target)
            {
                break;
            }

            Take(item);
        }

        return spread;
    }

    /// <summary>条目 id 形如「源id:内部 id」，取前面的源 id；取不到就返回 null。</summary>
    private static string? LibrarySourceOf(string? itemId)
    {
        var colon = (itemId ?? "").IndexOf(':');
        return colon > 0 ? itemId![..colon] : null;
    }

    /// <summary>标题归一化键：跨源的同名条目（空格/大小写/标点差异）算一个。</summary>
    private static string HeroTitleKey(string? title) =>
        new string((title ?? "").Where(char.IsLetterOrDigit).ToArray()).ToLowerInvariant();

    /// <summary>清晰度档位：4K > 1080 > 未知。同标题跨源去重时优先高清。</summary>
    private static int HeroQuality(string? title)
    {
        var t = (title ?? "").ToLowerInvariant();
        if (t.Contains("4k") || t.Contains("2160"))
        {
            return 2;
        }

        return t.Contains("1080") ? 1 : 0;
    }

    private void ApplyRecords(IReadOnlyList<PlayRecordDto> records, string? sourceId, bool sourceOk)
    {
        var (effectiveId, isPrivateSession) = EffectivePageScope();
        var continuing = records
            .Where(r => isPrivateSession
                ? r.SourceId == effectiveId
                : (!AppServices.Instance.IsPrivateSource(r.SourceId) && (!sourceOk || r.SourceId == sourceId)))
            .Where(HeroResumeMatch.IsUnfinished)
            .OrderByDescending(r => r.LastPlayed ?? 0)
            .Take(12)
            .ToList();

        var cards = continuing.Select(ToRecordCard).ToList();
        _continueCards.Clear();
        _continueRecords.Clear();
        foreach (var card in cards)
        {
            _continueCards.Add(card);
        }

        foreach (var record in continuing)
        {
            _continueRecords[record.ItemId] = record;
        }

        // Hero 候选与继续观看去重（同 mac shownRecordIds）：那一行露出的
        // 记录本身和它的季 / 剧集父级都不进主推。只影响之后的取样，
        // 已经在池子里的不重排（用户可能正看着某一帧）。
        _heroExcluded = HeroResumeMatch.ShownIds(continuing);

        // Hero 主按钮可能比 records 先到：进度落定后刷一次「继续观看」文案。
        if (_heroPool.Count > 0)
        {
            UpdateHeroActions(_heroPool[_heroIndex]);
        }

        // 错误卡接管主区域时空态文案不跟着露出来（卡在顶部，底部不该再有一条
        // 「还没有看到一半的内容。」）；其余轮次按记录数正常显隐。
        ContinueEmpty.Visibility =
            cards.Count == 0 && HomeErrorCard.Visibility != Visibility.Visible
                ? Visibility.Visible
                : Visibility.Collapsed;
        ContinueCount.Text = cards.Count == 0 ? "" : $"全部 {cards.Count} 个";
        ContinueMoreButton.Visibility = cards.Count == 0 ? Visibility.Collapsed : Visibility.Visible;

        // 继续观看卡：横版剧照优先（和 mac 同图源），没有才退回海报。
        _ = Task.WhenAll(cards.Select(c => c.ApplyPosterAsync(c.BackdropPath ?? c.PosterPath)));
    }

    /// <summary>把上次的首页贴上去，不等网络。</summary>
    private void ApplySnapshot(HomeSnapshot snapshot, string? expectedSource)
    {
        if (_customHomeSourceId is not null)
        {
            return;
        }
        var (effId, priv) = EffectivePageScope();
        bool KeepSource(string? sid) => priv
            ? sid == effId
            : !AppServices.Instance.IsPrivateSource(sid);
        var allSource = string.IsNullOrEmpty(expectedSource) || expectedSource == MainWindow.ScopeAll;
        var pages = snapshot.Pages
            .Where(p => p.Library.Category is not ("cloud" or "hidden") &&
                        KeepSource(p.Library.SourceId) &&
                        (allSource || p.Library.SourceId == expectedSource))
            .ToList();
        var heroes = snapshot.Heroes
            .Where(hero => KeepSource(LibrarySourceOf(hero.Id)) &&
                           (allSource || LibrarySourceOf(hero.Id) == expectedSource))
            .ToList();

        if (pages.Count == 0)
        {
            _lastSnapshots.Clear();
            _artworkPages.Clear();
            RefreshResolvedLibraries();
            _serverLibraryCards = BuildLibraryCards(_resolvedLibraries.Where(r =>
                !r.Hidden && r.Library.Category != "hidden"));
            RebuildHomeLibraryCards();
            ApplySections(new List<LibrarySection>());
            ApplyHeroPool(null, pages);
            ApplyRecords(snapshot.Records, expectedSource, sourceOk: !allSource && expectedSource is not null);
            return;
        }

        // 当前列表里有、快照里没有的库（典型：刚取消隐藏、还没进过快照的）
        // 先留着——直接整份覆盖的话，计数和库卡会先缩回去、实时数据到了
        // 再弹回来，肉眼就是一次闪变。
        var merged = pages.Select(p => p.Library).ToList();
        var mergedIds = merged.Select(l => l.Id).ToHashSet(StringComparer.Ordinal);
        foreach (var library in _libraries)
        {
            if (!mergedIds.Contains(library.Id))
            {
                merged.Add(library);
            }
        }

        _libraries = merged;
        _lastSnapshots = pages;
        RefreshResolvedLibraries();
        _serverLibraryCards = BuildLibraryCards(_resolvedLibraries.Where(r =>
            !r.Hidden && r.Library.Category != "hidden"));
        RebuildHomeLibraryCards();
        _artworkPages = pages;
        _ = ApplyLibraryArtworkAsync(_artworkPages);
        ApplySections(BuildSections(pages, _resolvedLibraries));
        StatusText.Text = "";

        // 用户在重载前已经翻到某帧：按 id 找回那一帧，别拉回第一张。
        var keepId = _heroPool.Count > 0
            ? _heroPool[Math.Clamp(_heroIndex, 0, _heroPool.Count - 1)].Id
            : null;

        ApplyHeroPool(heroes, pages);
        if (_heroPool.Count > 0)
        {
            var index = keepId is null ? 0 : _heroPool.FindIndex(h => h.Id == keepId);
            _ = ShowHeroAsync(index < 0 ? 0 : index);
        }

        ApplyRecords(snapshot.Records, expectedSource, sourceOk: !allSource && expectedSource is not null);
    }

    // —— 首页快照 ——

    private static readonly System.Text.Json.JsonSerializerOptions SnapshotJson = new()
    {
        PropertyNameCaseInsensitive = true,
        PropertyNamingPolicy = System.Text.Json.JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull,
    };

    private static string SnapshotPath(string? sourceId)
    {
        var safe = new string((sourceId ?? "none")
            .Select(c => char.IsLetterOrDigit(c) ? c : '_')
            .ToArray());
        return Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "dvplayer",
            $"home-{safe}.json");
    }

    private static HomeSnapshot? ReadSnapshot(string? sourceId)
    {
        try
        {
            var file = SnapshotPath(sourceId);
            if (!File.Exists(file))
            {
                return null;
            }

            var snapshot = System.Text.Json.JsonSerializer.Deserialize<HomeSnapshot>(
                File.ReadAllText(file), SnapshotJson);
            // 快照文件名按来源隔离还不够：旧版本曾经把整个跨源页面写进
            // 单源文件。来源字段对不上就直接丢弃，别把别人的 Hero 画出来。
            if (snapshot is null || !string.Equals(snapshot.SourceId ?? "", sourceId ?? "", StringComparison.Ordinal))
            {
                return null;
            }

            // Hero 快照里 `posterPath` / `backdropPath` 的语义在 2026-12-01 改过：
            // 以前两者都存横版图（海报卡还没出现），现在海报卡只认 poster。
            // 旧快照的 Hero 读回来会把横版图塞进 2:3 的竖卡，留出大片黑边；
            // 只丢 Hero，库列表和播放记录还能用来铺首屏。
            if (snapshot is not null && snapshot.HeroFormat < HomeSnapshot.HeroFormatCurrent)
            {
                snapshot.Heroes = new List<MediaDetailDto>();
            }

            return snapshot;
        }
        catch
        {
            return null;
        }
    }

    private void WriteSnapshot(
        string? sourceId, IReadOnlyList<LibrarySnapshot> pages,
        IReadOnlyList<HeroItem> heroes, IReadOnlyList<PlayRecordDto>? records)
    {
        try
        {
            var (effId, priv) = EffectivePageScope();
            bool KeepSource(string? sid) => priv
                ? sid == effId
                : !AppServices.Instance.IsPrivateSource(sid);
            var cleanRecords = (records?.ToList() ?? ReadSnapshot(sourceId)?.Records ?? new List<PlayRecordDto>())
                .Where(r => KeepSource(r.SourceId)).ToList();
            var snapshot = new HomeSnapshot
            {
                SourceId = sourceId ?? "",
                Pages = pages.Where(p => KeepSource(p.Library.SourceId)).ToList(),
                Records = cleanRecords,
                SavedAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds(),
                HeroFormat = HomeSnapshot.HeroFormatCurrent,
            };

            // Hero 只存详情形式的条目才有简介；占位海报也一样能画，存下来省一趟网络。
            // 位置对应 MediaDetailDto：Id, Title, Kind, OriginalTitle, Overview,
            // PosterPath, BackdropPath, ...（海报卡要 PosterPath，底图要 BackdropPath）。
            snapshot.Heroes = heroes
                .Where(h => KeepSource(LibrarySourceOf(h.Id)))
                .Select(h => new MediaDetailDto(
                    h.Id, h.Title, h.Kind, h.OriginalTitle, h.Overview,
                    h.PosterPath, h.BackdropPath,
                    null, null, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null))
                .ToList();

            var file = SnapshotPath(sourceId);
            Directory.CreateDirectory(Path.GetDirectoryName(file)!);
            File.WriteAllText(file, System.Text.Json.JsonSerializer.Serialize(snapshot, SnapshotJson));
        }
        catch
        {
            // 快照失败不影响首页。
        }
    }

    /// <summary>
    /// 后台把 Hero 候选补成详情（横版图 / 简介 / 评分）。
    /// 完成后若是同一条目就原地换成高清图，否则换成第一条有横版图的。
    /// </summary>
    private async Task UpgradeHeroAsync(
        IReadOnlyList<LibrarySnapshot> pages, string? sourceId, int version)
    {
        var core = AppServices.Instance.Core;
        if (core is null)
        {
            return;
        }

        var poolVersion = ++_heroPoolVersion;

        // 取数口径是「库内随机」（用户 2026-12-01）：以前取每库第一页（最近添加）
        // 的前 12 条，全部源下命中的总是那几个刚入库的本地样片（一个海报都没有），
        // 圆点凑不满、氛围取错。随机翻页后每库机会均等。
        var previous = _heroPool.ToList();
        var listPosters = ListPosters(pages);

        // 最多两轮：第一轮随机页没有横版图（本地样片就是这种）再换一页碰运气。
        // 两轮结果合并后统一处理，别在第二轮把池子整份换掉。
        var list = new List<MediaDetailDto>();
        for (var round = 0; round < 2; round++)
        {
            var sampled = await SampleHeroDetailsAsync(core, pages).ConfigureAwait(true);
            if (version != _loadVersion || poolVersion != _heroPoolVersion || !IsVisible)
            {
                return;
            }

            foreach (var detail in sampled)
            {
                // 与继续观看去重（同 mac）：那一行露出的记录 / 季 / 剧集不进主推。
                // 记录可能比 hero 详情晚到，所以每轮都重新查一次排除表。
                if (_heroExcluded.Contains(detail.Id))
                {
                    continue;
                }

                if (!string.IsNullOrWhiteSpace(detail.BackdropPath) ||
                    !string.IsNullOrWhiteSpace(detail.PosterPath))
                {
                    if (list.All(d => d.Id != detail.Id))
                    {
                        list.Add(detail);
                    }
                }
            }

            // 够凑满一轮圆点就收手；不够就再随机翻一轮（本地样片库常见）。
            if (list.Count(d => HasBackdrop(d)) >= HeroPoolSize)
            {
                break;
            }
        }

        if (list.Count == 0 || version != _loadVersion || poolVersion != _heroPoolVersion || !IsVisible)
        {
            return;
        }

        Trace("hero 详情补齐");

        // 用户已经在翻页：只把详情原地合并回同一个位置，绝不重排。
        // 重排会把正看着的那一帧挪走——点了下一张又跳回来。
        if (previous.Count > 0 && _heroStepped)
        {
            var byId = list.ToDictionary(d => d.Id);
            var merged = 0;
            for (var i = 0; i < _heroPool.Count; i++)
            {
                if (byId.TryGetValue(_heroPool[i].Id, out var detail))
                {
                    _heroPool[i] = MergeHero(_heroPool[i], detail);
                    merged++;
                }
            }

            // 详情里还有池子没覆盖到的（首帧只有列表海报）：补在后面凑圆点。
            foreach (var detail in list)
            {
                if (_heroPool.Count >= HeroPoolSize)
                {
                    break;
                }

                if (_heroPool.All(h => h.Id != detail.Id))
                {
                    _heroPool.Add(HeroFromDetail(detail, listPosters));
                    merged++;
                }
            }

            if (merged == 0)
            {
                return;
            }

            // 当前帧原地刷新（换成横版图 / 补简介），圆点位置不动。
            await ShowHeroAsync(_heroIndex).ConfigureAwait(true);
            if (_heroPool.Count > 1)
            {
                _heroTimer.Start();
            }

            WriteSnapshot(sourceId, pages, _heroPool, null);
            return;
        }

        // 还没人翻过页：首帧那池列表海报只是占位，换成随机取样的详情池；
        // 详情不够 8 条时用原来那些有图的补满，别让圆点缩水。
        ApplyHeroPool(list, pages);
        foreach (var hero in previous)
        {
            if (_heroPool.Count >= HeroPoolSize)
            {
                break;
            }

            if (_heroPool.All(h => h.Id != hero.Id))
            {
                _heroPool.Add(hero);
            }
        }

        if (_heroPool.Count == 0)
        {
            return;
        }

        await ShowHeroAsync(0).ConfigureAwait(true);
        if (_heroPool.Count > 1)
        {
            _heroTimer.Start();
        }

        // 补进来的占位条目还没取过详情，只有竖版海报——底图只能拿海报虚化，
        // 虽然不再裁成竖直窄图，但氛围会糊成一片。这里再补一次详情换成横版图；
        // 取不到横版图的保持原样，不影响轮播（同 mac upgradeMissingBackdrops）。
        await UpgradeMissingBackdropsAsync(core, sourceId, version, poolVersion)
            .ConfigureAwait(true);

        // Hero 详情写回快照，下次启动直接就是横版图。
        WriteSnapshot(sourceId, pages, _heroPool, null);
    }

    /// <summary>给池子里还没有横版图的条目补一次详情（最多 8 条，串行跑）。</summary>
    private async Task UpgradeMissingBackdropsAsync(
        MediaCore core, string? sourceId, int version, int poolVersion)
    {
        var missing = _heroPool.Where(h => string.IsNullOrWhiteSpace(h.BackdropPath))
            .Select(h => h.Id)
            .ToList();
        if (missing.Count == 0)
        {
            return;
        }

        var fixedCount = 0;
        for (var i = 0; i < _heroPool.Count; i++)
        {
            if (version != _loadVersion || poolVersion != _heroPoolVersion || !IsVisible)
            {
                return;
            }

            var hero = _heroPool[i];
            // backdrop 现在只存真正的横版图（不再拿海报兜底），判空就够。
            if (!string.IsNullOrWhiteSpace(hero.BackdropPath))
            {
                continue;
            }

            var result = await Task.Run(() => core.ItemDetail(hero.Id)).ConfigureAwait(true);
            if (!result.Ok || result.Data is null)
            {
                continue;
            }

            // 详情里没有横版图：保持原样，别把海报也弄丢。
            if (!HasBackdrop(result.Data))
            {
                continue;
            }

            // 原地换：圆点位置不动，正在看的那一帧也不跳。
            // 用合并而不是整条替换：详情可能没有 poster（飞牛剧集），
            // 整条换会把列表里的海报弄丢，海报卡只剩渐变。
            _heroPool[i] = MergeHero(hero, result.Data);
            fixedCount++;
        }

        if (fixedCount == 0 || version != _loadVersion || poolVersion != _heroPoolVersion ||
            !IsVisible)
        {
            return;
        }

        Trace($"hero 补横版图 {fixedCount}/{missing.Count}");
        await ShowHeroAsync(_heroIndex).ConfigureAwait(true);
        if (_heroPool.Count > 1)
        {
            _heroTimer.Start();
        }
    }

    /// <summary>详情里有没有真正的横版图（同 mac：只看 backdrop 是否为空）。</summary>
    private static bool HasBackdrop(MediaDetailDto detail) =>
        !string.IsNullOrWhiteSpace(detail.BackdropPath);

    /// <summary>
    /// Hero 取样只认顶层内容：电影 + 剧集（并集词汇同 mac 的 `heroKindsQuery`；
    /// "series" 是 Emby 对剧集的别名，其余源忽略不认识的类型）。
    /// </summary>
    private static ListQuery HeroKindsQuery => new()
    {
        Kinds = new List<string> { "movie", "tv", "series" },
    };

    /// <summary>
    /// 每库随机翻一页，挑几条有海报的非目录条目取详情，凑成 Hero 候选。
    /// 只挑有海报的：详情页没刮削的条目就算取回来也撑不起横幅。
    ///
    /// 飞牛等的祖先列表绝大多数是单集 / 季（本库 10 万+ 条里顶层电影 / 剧集
    /// 才一千多）：无过滤的随机页号几乎碰不到顶层内容，而单集详情是空对象、
    /// 没有横版图，Hero 会全落进虚化分支（2026-12-11 复现；mac 已在 3975c1a
    /// 修掉，这里是同款修复）。所以先带类型过滤探第 1 页拿过滤后的 total，
    /// 再在过滤范围内随机翻页；随机页恰好是第 1 页就复用探页结果，不多打请求。
    /// </summary>
    private static async Task<List<MediaDetailDto>> SampleHeroDetailsAsync(
        MediaCore core, IReadOnlyList<LibrarySnapshot> pages)
    {
        var picked = await Task.WhenAll(pages.Select(async page =>
        {
            // 先带类型过滤探第 1 页拿过滤后的 total；探页失败该库就没有候选。
            var first = await Task.Run(() =>
                core.Items(page.Library.Id, 1, SamplePageSize, HeroKindsQuery))
                .ConfigureAwait(false);
            if (!first.Ok || first.Data is null)
            {
                return new List<string>();
            }

            // 在过滤范围内随机翻页；随机页是第 1 页时直接复用探页结果。
            // 随机页请求失败就回退探页结果，不为它放弃这个库。
            var knownTotal = first.Data.KnownTotal;
            var pageNumber = knownTotal.HasValue && knownTotal.Value > 0
                ? RandomPageOf(knownTotal.Value)
                : 1;
            var paged = first.Data;
            if (pageNumber != 1)
            {
                var random = await Task.Run(() =>
                    core.Items(page.Library.Id, pageNumber, SamplePageSize, HeroKindsQuery))
                    .ConfigureAwait(false);
                if (random.Ok && random.Data is not null)
                {
                    paged = random.Data;
                }
            }

            return paged.Items
                .Where(item => !string.Equals(item.Kind, "folder", StringComparison.OrdinalIgnoreCase))
                .Where(item => !string.IsNullOrWhiteSpace(item.PosterPath))
                .OrderBy(_ => Random.Shared.Next())
                .Take(HeroItemsPerLibrary)
                .Select(item => item.Id)
                .ToList();
        })).ConfigureAwait(true);

        var ids = picked
            .SelectMany(x => x)
            .Distinct()
            .OrderBy(_ => Random.Shared.Next())
            .Take(HeroSampleBudget)
            .ToList();
        if (ids.Count == 0)
        {
            return new List<MediaDetailDto>();
        }

        // 全库共用一个闸门：每库各自开闸会把并发打到几十个请求。
        using var gate = new SemaphoreSlim(6);
        var details = await Task.WhenAll(ids.Select(async id =>
        {
            await gate.WaitAsync().ConfigureAwait(false);
            try
            {
                return await Task.Run(() => core.ItemDetail(id)).ConfigureAwait(false);
            }
            finally
            {
                gate.Release();
            }
        })).ConfigureAwait(true);

        return details
            .Where(d => d.Ok && d.Data is not null)
            .Select(d => d.Data!)
            .ToList();
    }

    /// <summary>库内随机页号（1 起）；条目数未知时就在第一页取。</summary>
    private static int RandomPageOf(int total)
    {
        var pages = Math.Max(1, (total + SamplePageSize - 1) / SamplePageSize);
        return pages > 1 ? Random.Shared.Next(1, pages + 1) : 1;
    }

    private static HeroItem ToHeroFromItem(MediaItemDto item) => new()
    {
        Id = item.Id,
        Kind = item.Kind,
        Title = MediaText.Clean(item.Title),
        Meta = MediaText.Describe(item),
        Overview = "",
        Chips = new List<string>(),
        PosterPath = item.PosterPath,
        // 列表接口没有横版图（飞牛实测）：底图先空着，渲染时回退到海报虚化。
        // 留空也是给 UpgradeMissingBackdropsAsync 的信号：这条还没取过详情。
        BackdropPath = null,
    };

    // —— Hero 轮播 ——

    /// <summary>
    /// 详情回来后的合并（同 mac 的 `mergeHero`）：换横版图 / 简介 / 评分，
    /// 但**保留 base 已有的海报和原名**。
    ///
    /// 不能直接整条替换：飞牛有些剧集的 `/item/&lt;guid&gt;` 详情里 `poster` 是空的，
    /// 整条换掉就把列表里拿到的海报弄丢了，海报卡只剩渐变占位（用户报）。
    /// </summary>
    private static HeroItem MergeHero(HeroItem prior, MediaDetailDto detail)
    {
        var hero = ToHero(detail);
        return new HeroItem
        {
            Id = prior.Id,
            Kind = string.IsNullOrWhiteSpace(hero.Kind) ? prior.Kind : hero.Kind,
            Title = string.IsNullOrWhiteSpace(detail.Title) ? prior.Title : hero.Title,
            OriginalTitle = hero.OriginalTitle ?? prior.OriginalTitle,
            Meta = string.IsNullOrWhiteSpace(hero.Meta) ? prior.Meta : hero.Meta,
            Overview = string.IsNullOrWhiteSpace(hero.Overview) ? prior.Overview : hero.Overview,
            Chips = hero.Chips.Count > 0 ? hero.Chips : prior.Chips,
            Rating = hero.Rating > 0 ? hero.Rating : prior.Rating,
            PosterPath = string.IsNullOrWhiteSpace(hero.PosterPath) ? prior.PosterPath : hero.PosterPath,
            // 详情没横版图时退回 prior：占位条目的 backdrop 是海报，虚化后至少还有氛围。
            BackdropPath = string.IsNullOrWhiteSpace(hero.BackdropPath)
                ? prior.BackdropPath
                : hero.BackdropPath,
        };
    }

    private static HeroItem ToHero(MediaDetailDto item) => new()
    {
        Id = item.Id,
        Kind = item.Kind,
        Title = MediaText.Clean(item.Title),
        OriginalTitle = OriginalTitleOf(item),
        Meta = BuildMeta(item),
        Overview = Collapse(item.Overview),
        Chips = new[] { DisplayResolution.Readable(item.Resolution), item.ColorRange, item.AudioType }
            .Where(v => !string.IsNullOrWhiteSpace(v))
            .Select(v => v!.Trim())
            .Distinct()
            .ToList(),
        Rating = item.Rating ?? 0,
        // 海报只认海报：没有海报就显示渐变 + 首字母。别退回横版图——
        // 横图装进 2:3 的竖卡会留出大片黑边（mac 同样只用 poster）。
        PosterPath = item.PosterPath,
        // backdrop 只存**真正的横版图**，不拿海报兜底（同 mac 的 heroFromDetail）：
        // 兜底会让「这条有没有横版图」的信息丢掉，upgradeMissingBackdrops 就再
        // 也补不上横图，底图只能一直糊一张竖海报。渲染时才回退到海报。
        BackdropPath = item.BackdropPath,
    };

    /// <summary>
    /// 原名只在真的不一样时才给：飞牛常把 `original_title` 写成同一个中文标题，
    /// 副标题位置就会和片名重复一遍（mac 同样处理）。
    /// 注意先判空再 Clean——`Clean` 会把空串变成「(未命名)」。
    /// </summary>
    private static string? OriginalTitleOf(MediaDetailDto item)
    {
        if (string.IsNullOrWhiteSpace(item.OriginalTitle))
        {
            return null;
        }

        var original = MediaText.Clean(item.OriginalTitle);
        return string.Equals(original, MediaText.Clean(item.Title),
            StringComparison.OrdinalIgnoreCase)
            ? null
            : original;
    }

    /// <summary>简介里的换行和空行压成空格，免得三行文字被拆成两段。</summary>
    private static string Collapse(string? text) =>
        string.IsNullOrWhiteSpace(text)
            ? ""
            : string.Join(' ', text.Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries));

    private static string BuildMeta(MediaDetailDto item)
    {
        var parts = new List<string>();
        var year = !string.IsNullOrWhiteSpace(item.ReleaseDate) && item.ReleaseDate.Length >= 4
            ? item.ReleaseDate[..4]
            : null;
        if (!string.IsNullOrWhiteSpace(year))
        {
            parts.Add(year);
        }

        parts.Add(MediaText.KindLabel(item.Kind));

        var episodes = item.LocalEpisodeCount is > 1 ? item.LocalEpisodeCount : item.EpisodeCount;
        if (episodes is > 1)
        {
            parts.Add($"{episodes} 集");
        }

        return string.Join(" · ", parts);
    }

    /// <summary>切到第 index 条（循环）。背景做一次交叉淡入，文字立即换。</summary>
    private async Task ShowHeroAsync(int index)
    {
        if (_heroPool.Count == 0)
        {
            return;
        }

        var version = ++_heroVersion;
        var count = _heroPool.Count;
        _heroIndex = ((index % count) + count) % count;

        var hero = _heroPool[_heroIndex];
        HeroTitle.Text = hero.Title;
        // 原名副标题：与片名不同才显示（见 OriginalTitleOf）。
        // 英文名全大写 + 细字距（WPF 没有 letter-spacing，用发丝空格模拟）。
        HeroOriginal.Text = string.IsNullOrEmpty(hero.OriginalTitle)
            ? ""
            : SpaceOut(hero.OriginalTitle.ToUpperInvariant());
        HeroOriginal.Visibility = string.IsNullOrWhiteSpace(hero.OriginalTitle)
            ? Visibility.Collapsed
            : Visibility.Visible;
        // 跨源轮播：kicker 标注这一帧来自哪台服务器（单源不标，同 mac）。
        var sourceName = HeroSourceName(hero.Id);
        HeroKicker.Text = sourceName ?? "";
        HeroKickerPill.Visibility = sourceName is null ? Visibility.Collapsed : Visibility.Visible;
        HeroMeta.Text = hero.Meta;
        HeroOverview.Text = hero.Overview;
        HeroChips.ItemsSource = hero.Chips;
        HeroChips.Visibility = hero.Chips.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        // 评分单独一枚徽章（星形 + 数值）：>0 才显示，不再挤在 Meta 里。
        HeroRating.Text = hero.Rating.ToString("0.0");
        HeroRatingPill.Visibility = hero.Rating is > 0 ? Visibility.Visible : Visibility.Collapsed;
        HeroBadgeRow.Visibility = hero.Rating is > 0 || hero.Chips.Count > 0
            ? Visibility.Visible
            : Visibility.Collapsed;
        UpdateHeroActions(hero);
        UpdateDots();

        HeroPrev.IsEnabled = count > 1;
        HeroNext.IsEnabled = count > 1;

        // 有横版图时铺满清晰横图；只有竖海报时不再模糊整张背景，
        // 而是左侧文案、右侧完整清晰海报。
        var hasBackdrop = !string.IsNullOrWhiteSpace(hero.BackdropPath);
        var artPath = hasBackdrop ? hero.BackdropPath : hero.PosterPath;
        ApplyHeroLayout(hasBackdrop);

        if (string.IsNullOrWhiteSpace(artPath))
        {
            HeroFit.Visibility = Visibility.Collapsed;
            HeroBlur.Visibility = Visibility.Collapsed;
            HeroPoster.Visibility = Visibility.Collapsed;
            return;
        }

        var shownOnFit = HeroFit.Visibility == Visibility.Visible;
        var shownOnPoster = HeroPoster.Visibility == Visibility.Visible && HeroPosterBrush.ImageSource is not null;
        if (hero.Id == _shownHeroId && artPath == _shownHeroPath &&
            ((hasBackdrop && shownOnFit) || (!hasBackdrop && shownOnPoster)))
        {
            return;
        }

        var bitmap = await PosterLoader.LoadAsync(artPath, hasBackdrop ? 1280 : 640).ConfigureAwait(true);
        if (version != _heroVersion)
        {
            return;
        }

        if (bitmap is null)
        {
            return;
        }

        if (hasBackdrop)
        {
            var fit = new ImageBrush(bitmap) { Stretch = Stretch.UniformToFill };
            fit.Freeze();
            HeroFadeBlur.Visibility = Visibility.Collapsed;
            HeroFadeFit.Background = fit;
            HeroFadeFit.Visibility = Visibility.Visible;
            HeroFade.Visibility = Visibility.Visible;
            HeroFade.BeginAnimation(OpacityProperty,
                new DoubleAnimation(0, 1, TimeSpan.FromMilliseconds(320))
                {
                    EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut },
                });
            await Task.Delay(340).ConfigureAwait(true);
            if (version != _heroVersion)
            {
                return;
            }

            HeroFit.Background = fit;
            HeroFit.Visibility = Visibility.Visible;
            HeroBlur.Visibility = Visibility.Collapsed;
            HeroPoster.Visibility = Visibility.Collapsed;
            HeroNeutral.Visibility = Visibility.Collapsed;
            HeroFade.BeginAnimation(OpacityProperty, null);
            HeroFade.Opacity = 0;
            HeroFade.Visibility = Visibility.Collapsed;
        }
        else
        {
            HeroPosterBrush.ImageSource = bitmap;
            HeroPoster.Visibility = Visibility.Visible;
            HeroPoster.Opacity = 0;
            HeroPoster.BeginAnimation(OpacityProperty,
                new DoubleAnimation(0, 1, TimeSpan.FromMilliseconds(260))
                {
                    EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut },
                });
            HeroFit.Visibility = Visibility.Collapsed;
            HeroBlur.Visibility = Visibility.Collapsed;
            HeroFade.Visibility = Visibility.Collapsed;
            HeroNeutral.Visibility = Visibility.Visible;
        }

        _shownHeroId = hero.Id;
        _shownHeroPath = artPath;
        CurrentHeroBackdrop = bitmap;
        HeroBackdropChanged?.Invoke(bitmap);
    }

    private void ApplyHeroLayout(bool hasBackdrop)
    {
        HeroNeutral.Visibility = hasBackdrop ? Visibility.Collapsed : Visibility.Visible;
        if (hasBackdrop)
        {
            HeroPoster.Visibility = Visibility.Collapsed;
        }
        HeroCopy.Margin = hasBackdrop ? new Thickness(64, 0, 40, 56) : new Thickness(84, 0, 336, 56);
        HeroCopy.MaxWidth = hasBackdrop ? 900 : 640;
        HeroTitle.MaxWidth = hasBackdrop ? 760 : 540;
        HeroOriginal.MaxWidth = hasBackdrop ? 640 : 440;
        HeroMeta.MaxWidth = hasBackdrop ? 760 : 520;
        HeroOverview.MaxWidth = hasBackdrop ? 620 : 500;
        HeroBottomFade.Visibility = hasBackdrop ? Visibility.Visible : Visibility.Collapsed;
    }

    /// <summary>
    /// Hero 高度 = clamp(380, 视口高 * 0.58, 560)，视口高指 Overview 滚动区可视高度；
    /// 还没布局出来（冷启动第一帧）时用 420 兜底。占位块必须与 hero 等高，
    /// 否则内容会从错误的位置开始盖上来。
    /// </summary>
    private void UpdateHeroSize()
    {
        var viewport = OverviewRoot.ViewportHeight;
        var height = viewport > 1
            ? Math.Clamp(viewport * HeroHeightRatio, HeroHeightMin, HeroHeightMax)
            : HeroHeightFallback;
        height = Math.Round(height);
        if (Math.Abs(HeroShell.Height - height) < 0.5 &&
            Math.Abs(HeroPlaceholder.Height - height) < 0.5)
        {
            return;
        }

        HeroShell.Height = height;
        HeroPlaceholder.Height = height;
        UpdateHeroTypography(height);
        UpdateHeroParallax();
        // hero 高度变了，顶栏底色的滚动阈值跟着变：
        // 停在原处没滚动也要重判，翻转了就报给外壳。
        _topBarBand.Reevaluate();
    }

    /// <summary>标题字号只跟 hero 高度走：clamp(40, heroH * 0.125, 64)；英文名 = 中文 * 0.34。</summary>
    private void UpdateHeroTypography(double heroHeight)
    {
        var size = Math.Round(Math.Clamp(heroHeight * HeroTitleRatio, HeroTitleMin, HeroTitleMax));
        var line = Math.Round(size * HeroTitleLineHeight);
        HeroTitle.FontSize = size;
        HeroTitle.LineHeight = line;
        // 最多两行，超出按字符边界省略（TextTrimming 在 XAML 里是 CharacterEllipsis）。
        HeroTitle.MaxHeight = line * 2;
        HeroOriginal.FontSize = Math.Max(12, Math.Round(size * HeroOriginalRatio));
    }

    /// <summary>
    /// 滚轮视差：底图上移 + 最多 1.06 倍放大，文案在 heroH*0.15 后线性淡出、
    /// heroH*0.55 完全消失。只改变换和透明度，不重排布局、不每帧建对象。
    /// </summary>
    private void UpdateHeroParallax()
    {
        var height = HeroShell.Height;
        if (height <= 0)
        {
            return;
        }

        var offset = OverviewRoot.VerticalOffset;
        var travel = Math.Min(offset, height);
        HeroBackdropShift.Y = travel * HeroParallaxShift;
        var scale = 1 + travel / height * HeroParallaxZoom;
        HeroBackdropScale.ScaleX = scale;
        HeroBackdropScale.ScaleY = scale;
        HeroCopy.Opacity = 1 - Math.Clamp(
            (offset - height * HeroCopyFadeStart) / (height * HeroCopyFadeSpan), 0, 1);
    }

    private void OnOverviewSize(object sender, SizeChangedEventArgs e) => UpdateHeroSize();

    /// <summary>
    /// hero 钉在 ScrollViewer 底层：鼠标停在它上面时滚轮事件到不了滚动流，转给 OverviewRoot。
    /// </summary>
    private void OnHeroWheel(object sender, MouseWheelEventArgs e)
    {
        // 滚轮落在 Hero 上（命中透传后）时转给滚动流。不能简单 RaiseEvent 一个
        // 等价 MouseWheelEventArgs：其公开构造不填 RoutedEvent，2026-12-11 真机
        // 实测直接崩进程（见 ForwardWheel 注释）。ForwardWheel 补好 RoutedEvent
        // 后走 ScrollViewer 自己的 OnMouseWheel 算法，步长与内容区滚轮一致。
        OverviewRoot.ForwardWheel(e.MouseDevice, e.Delta);
        e.Handled = true;
    }

    /// <summary>英文名的细字距：WPF 没有 letter-spacing，用发丝空格（U+200A）模拟。</summary>
    private static string SpaceOut(string text)
    {
        var builder = new StringBuilder(text.Length * 2);
        foreach (var ch in text)
        {
            if (builder.Length > 0)
            {
                builder.Append('\u200A');
            }

            builder.Append(ch);
        }

        return builder.ToString();
    }

    /// <summary>「源名 · 今日主推」kicker 的源名：只在「全部源」范围里出现。hub 条目 id 带「源id:」前缀。</summary>
    private static string? HeroSourceName(string heroId)
    {
        if (AppServices.Instance.Settings.LastSourceId != MainWindow.ScopeAll)
        {
            return null;
        }

        var colon = heroId.IndexOf(':');
        if (colon <= 0)
        {
            return null;
        }

        var sourceId = heroId[..colon];
        var name = AppServices.Instance.Connections.FirstOrDefault(c => c.Id == sourceId)?.Name
                   ?? AppServices.Instance.Settings.Sources.FirstOrDefault(s => s.Id == sourceId)?.Name;
        return string.IsNullOrEmpty(name) ? null : name;
    }

    /// <summary>
    /// 空态 / 无条目时收掉原名、kicker、徽章和动作按钮。
    /// 各空态分支必须自己收，否则冷启动走过空态就会留着上一帧的文案。
    /// </summary>
    private void HideHeroExtras()
    {
        HeroOriginal.Visibility = Visibility.Collapsed;
        HeroRatingPill.Visibility = Visibility.Collapsed;
        HeroBadgeRow.Visibility = Visibility.Collapsed;
        HeroKickerPill.Visibility = Visibility.Collapsed;
        HeroKicker.Text = "";
        HeroActions.Visibility = Visibility.Collapsed;
    }

    /// <summary>Hero 主按钮：有观看进度就「继续观看 · 第 N 集」，否则「播放」（同 mac）。</summary>
    private void UpdateHeroActions(HeroItem hero)
    {
        // 记录可能指向这个 hero（记录本身是它，或单集的季 / 剧集父级是它）。
        var resume = HeroResumeMatch.ResumeFor(_continueRecords.Values, hero.Id);
        if (resume is { EpisodeNumber: > 0 })
        {
            HeroPlayLabel.Text = $"继续观看 · 第 {resume.EpisodeNumber} 集";
        }
        else
        {
            HeroPlayLabel.Text = resume is null ? "播放" : "继续观看";
        }

        HeroActions.Visibility = Visibility.Visible;
    }

    private void UpdateDots()
    {
        HeroDots.ItemsSource = _heroPool
            .Select((_, i) => new HeroDot(i == _heroIndex))
            .ToList();

        // 空态分支（正在连接 / 源没连上）会把圆点和箭头收起来，
        // 数据回来后必须自己恢复可见，否则冷启动走过空态就再也看不到。
        var hasPool = _heroPool.Count > 0;
        HeroDots.Visibility = hasPool ? Visibility.Visible : Visibility.Collapsed;
        HeroPrev.Visibility = hasPool ? Visibility.Visible : Visibility.Collapsed;
        HeroNext.Visibility = hasPool ? Visibility.Visible : Visibility.Collapsed;
    }

    /// <summary>截图巡检用：把 Hero 左右箭头显示出来，确认位置和样式。</summary>
    public void PreviewHeroArrows() => FadeArrows(1);

    /// <summary>截图巡检用：滚到指定位置，看横幅下面几块。</summary>
    public void ScrollOverview(double offset) => OverviewRoot.ScrollToVerticalOffset(offset);

    /// <summary>滚动容器 / hero 高度（自检钩子用）：--scroll-burst 首页连拍
    /// 阈值穿越帧用（白线排查 / 复验）。</summary>
    public ScrollViewer ScrollForShot() => OverviewRoot;

    public double HeroHeightForShot() => HeroShell.Height;

    /// <summary>截图巡检用：把库内网格往下滚，触发自动加载。</summary>
    public void ScrollBrowse(double offset) => BrowseScroll.ScrollToVerticalOffset(offset);

    /// <summary>截图巡检用：打开网格第一张卡片的右键菜单（Popup 截图单独渲染）。</summary>
    public ContextMenu? OpenFirstCardMenu()
    {
        if (ItemGrid.ItemContainerGenerator.ContainerFromIndex(0) is not DependencyObject container)
        {
            return null;
        }

        var border = FindCard(container);
        if (border?.ContextMenu is null)
        {
            return null;
        }

        border.ContextMenu.PlacementTarget = border;
        border.ContextMenu.IsOpen = true;
        return border.ContextMenu;
    }

    /// <summary>截图巡检用：打开「继续观看」第一张卡片的右键菜单。</summary>
    public ContextMenu? OpenFirstContinueMenu()
    {
        if (ContinueRow.ItemContainerGenerator.ContainerFromIndex(0) is not DependencyObject container)
        {
            return null;
        }

        var border = FindCard(container);
        if (border?.ContextMenu is null)
        {
            return null;
        }

        border.ContextMenu.PlacementTarget = border;
        border.ContextMenu.IsOpen = true;
        return border.ContextMenu;
    }

    private static Border? FindCard(DependencyObject root)
    {
        if (root is Border { ContextMenu: not null } border)
        {
            return border;
        }

        for (var i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
        {
            if (FindCard(VisualTreeHelper.GetChild(root, i)) is { } found)
            {
                return found;
            }
        }

        return null;
    }

    /// <summary>截图巡检用：切到某个类别（all / tv / movie / genre / folder）。</summary>
    public void SelectCategoryForShot(string key)
    {
        var button = key.ToLowerInvariant() switch
        {
            "tv" => CatTv,
            "movie" => CatMovie,
            "folder" => CatFolder,
            "genre" => CatGenre,
            _ => CatAll,
        };
        button.IsChecked = true;
    }

    /// <summary>截图巡检用：选排序字段。</summary>
    public void SelectSortForShot(string field)
    {
        foreach (var item in SortBox.Items.OfType<ComboBoxItem>())
        {
            if (string.Equals(item.Tag as string, field, StringComparison.OrdinalIgnoreCase))
            {
                SortBox.SelectedItem = item;
                return;
            }
        }
    }

    private void StepHero(int delta)
    {
        _heroStepped = true;
        _ = ShowHeroAsync(_heroIndex + delta);

        // 手动翻页后重新计时，别刚看完就自动跳走。
        if (_heroPool.Count > 1)
        {
            _heroTimer.Stop();
            _heroTimer.Start();
        }
    }

    private void OnHeroPrev(object sender, RoutedEventArgs e) => StepHero(-1);

    private void OnHeroNext(object sender, RoutedEventArgs e) => StepHero(1);

    /// <summary>
    /// 截图巡检用：走「点右箭头」同一条路径翻一帧，返回当前帧标题与池子大小。
    /// 回归：全部源下详情补齐把池子换空，箭头点了没反应。
    /// </summary>
    public string StepHeroForShot(int delta = 1)
    {
        StepHero(delta);
        var title = _heroPool.Count > 0
            ? _heroPool[Math.Clamp(_heroIndex, 0, _heroPool.Count - 1)].Title
            : "(empty)";
        return $"pool={_heroPool.Count} index={_heroIndex} title={title}";
    }

    /// <summary>
    /// 截图巡检用：翻一帧并等背景图真正落定再返回。
    /// 同步版只换了文字，背景图要等下载 + 320ms 淡入，截图间隔不够就会拍到上一张。
    /// </summary>
    public async Task<string> StepHeroForShotAsync(int delta = 1)
    {
        if (_heroPool.Count == 0)
        {
            return "pool=0 index=0 title=(empty)";
        }

        // 走「点箭头」同一条路径，补齐只能原地合并（_heroStepped 由 StepHero 置位）。
        var count = _heroPool.Count;
        var target = (((_heroIndex + delta) % count) + count) % count;

        // 图片下载可能要十几秒，8 秒自动轮播会在等待期间自己往后跳，
        // 截图就对不上「点了 N 次」的预期。巡检期间停掉计时器。
        _heroTimer.Stop();
        await ShowHeroAsync(target).ConfigureAwait(true);

        var title = _heroPool[Math.Clamp(_heroIndex, 0, _heroPool.Count - 1)].Title;
        return $"pool={_heroPool.Count} index={_heroIndex} title={title}";
    }

    private void OnHeroEnter(object sender, MouseEventArgs e)
    {
        _heroTimer.Stop();
        FadeArrows(1);
    }

    private void OnHeroLeave(object sender, MouseEventArgs e)
    {
        FadeArrows(0);

        if (_heroPool.Count > 1)
        {
            _heroTimer.Start();
        }
    }

    private void FadeArrows(double to)
    {
        var animation = new DoubleAnimation(to, TimeSpan.FromMilliseconds(180));
        HeroPrev.BeginAnimation(OpacityProperty, animation);
        HeroNext.BeginAnimation(OpacityProperty, animation);
    }

    /// <summary>当前源名；顶部不显示（侧栏已经表达了），搜索空页提示里还会用。</summary>
    private string _sourceTitle = "媒体库";

    /// <summary>点 Hero 进影片详情，不直接播放——详情页再决定从哪一集开始。</summary>
    private void OnHeroClick(object sender, MouseButtonEventArgs e)
    {
        // 沉浸式顶栏之后，Hero 顶部 52px 落在窗口拖动带里（同 MainWindow
        // 的 CaptionDragHeight）：点那条带是拖窗口用的，别再顺手打开详情页；
        // 带以下的 hero 本体照旧。
        if (e.GetPosition(Window.GetWindow(this)).Y < 52)
        {
            return;
        }

        OpenHero();
    }

    private void OnHeroDetailClick(object sender, RoutedEventArgs e) => OpenHero();

    private void OpenHero()
    {
        if (_heroPool.Count == 0)
        {
            return;
        }

        NavigationService?.Navigate(new SeriesPage(_heroPool[_heroIndex].Id));
    }

    /// <summary>
    /// Hero 主按钮（同 mac heroPlay）：有进度直接续播；剧集没有进度时
    /// 落详情让人选集；电影 / 单文件直接起播。
    /// </summary>
    private async void OnHeroPlayClick(object sender, RoutedEventArgs e)
    {
        if (_heroPool.Count == 0)
        {
            return;
        }

        var hero = _heroPool[_heroIndex];
        // 记录可能挂在季 / 剧集父级上（Plex / Emby 的 itemId 是单集）：
        // 按父级匹配，命中的记录直接续播（PlayRecordAsync 自带选集拼装）。
        if (HeroResumeMatch.ResumeFor(_continueRecords.Values, hero.Id) is { } record)
        {
            await Playlists.PlayRecordAsync(Window.GetWindow(this), record);
            return;
        }

        // 核心把剧集叫 "series"（Emby / Plex / 本地都这样），只有旧数据写 "tv"。
        // 只认 "tv" 时，剧集 hero 会拿整部剧的 id 直接起播，Emby 报
        // 「Unable to cast Series to IHasMediaSources」。剧集一律先进详情选集。
        if (hero.Kind is "tv" or "series" or "season" or "folder")
        {
            OpenHero();
            return;
        }

        await PlayWindow.OpenAsync(Window.GetWindow(this), hero.Id);
    }

    /// <summary>
    /// 顶栏一直浮在内容上，Hero 顶上不垫任何压暗层（§3 顶栏契约：不做实底
    /// 也不垫渐变；可读性靠各控件自己的玻璃底）。收藏 / 搜索面板和库内网格
    /// 不需要顶栏。
    /// </summary>
    private void UpdateTopBar()
    {
        if (BrowseRoot.Visibility == Visibility.Visible ||
            MyMediaRoot.Visibility == Visibility.Visible || CatalogHost.Visibility == Visibility.Visible)
        {
            TopBar.Visibility = Visibility.Collapsed;
            // 库内网格 / 我的媒体清单模式没有 hero（只管 hero 概览）：
            // 顶栏底色维持原样常显，不参与滚动感知。
            _topBarBand.SetForced(true);
            return;
        }

        TopBar.Visibility = Visibility.Visible;
        TopBar.Background = Brushes.Transparent;
        // 回到 hero 概览：底色交还给滚动驱动（按当前偏移重判）。
        _topBarBand.SetForced(null);
    }

    private void OnOverviewScroll(object sender, ScrollChangedEventArgs e)
    {
        UpdateTopBar();
        UpdateHeroParallax();
    }

    /// <summary>回到媒体首页（点侧栏的服务器项时用）。</summary>
    public void SelectMediaTab()
    {
        bool leavingCatalog = CatalogHost.Content != null;
        CatalogHost.Content = null;
        CatalogHost.Visibility = Visibility.Collapsed;
        BrowseRoot.Visibility = Visibility.Collapsed;
        MyMediaRoot.Visibility = Visibility.Collapsed;
        OverviewPanel.Visibility = Visibility.Visible;
        UpdateTopBar();
        if (leavingCatalog && (!_loaded || _loadedSignature != ConnectionSignature()))
            _overviewTask = LoadOverviewAsync();

        if (_heroPool.Count > 1)
        {
            _heroTimer.Start();
        }
    }

    private async void OnLibraryClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is FrameworkElement { Tag: string id })
        {
            if (id.StartsWith("catalog:", StringComparison.Ordinal) &&
                long.TryParse(id["catalog:".Length..], out var libraryId))
            {
                var title = _libraryCards.FirstOrDefault(card => card.Id == id)?.Title;
                OpenCatalogLibrary(libraryId, title);
                return;
            }
            await ShowLibraryAsync(id).ConfigureAwait(true);
        }
    }

    private async void OnSectionMoreClick(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: SectionMoreAction action })
        {
            return;
        }

        if (action.IsLibrary)
        {
            await ShowLibraryAsync(action.Id, action.Title, action.SourceId).ConfigureAwait(true);
            return;
        }

        NavigationService?.Navigate(new SeriesPage(action.Id));
    }

    private void OnContinueMoreClick(object sender, RoutedEventArgs e) =>
        RecordsRequested?.Invoke();

    // —— 我的媒体：管理面板 ——

    private void OnManageLibrariesClick(object sender, RoutedEventArgs e)
    {
        RebuildManagePanel();
        ManagePanel.Visibility = Visibility.Visible;
    }

    private void OnAllHiddenClick(object sender, MouseButtonEventArgs e) =>
        OnManageLibrariesClick(sender, e);

    private void OnCloseManageClick(object sender, RoutedEventArgs e) =>
        ManagePanel.Visibility = Visibility.Collapsed;

    private void RebuildManagePanel()
    {
        var resolved = HomeLibraryConfig.ResolveGrouped(
            _libraries, AppServices.Instance.Settings.HomeLibraries);
        _resolvedLibraries = resolved;

        var multiSource = resolved
            .Select(r => r.Library.SourceId)
            .Distinct(StringComparer.Ordinal)
            .Count() > 1;

        var rows = new List<ManageRowItem>(resolved.Count);
        foreach (var item in resolved)
        {
            var peers = resolved
                .Where(r => !r.Hidden && r.Library.SourceId == item.Library.SourceId)
                .ToList();
            var index = peers.FindIndex(r => r.Library.Id == item.Library.Id);
            var title = item.Title;
            rows.Add(new ManageRowItem
            {
                Id = item.Library.Id,
                SourceId = item.Library.SourceId,
                Hidden = item.Hidden,
                Title = title,
                Subtitle = item.Hidden
                    ? (multiSource ? $"已隐藏 · {SourceNameFor(item.Library.SourceId)}" : "已隐藏")
                    : (multiSource ? SourceNameFor(item.Library.SourceId) : "在首页显示"),
                Initial = title.Length == 0
                    ? "?"
                    // 按字素簇取首字符：title[..1] 切 UTF-16 码元，emoji 会切出孤立代理位。
                    : new StringInfo(title).SubstringByTextElements(0, 1),
                Background = Palette.GradientFor(item.Library.Id + title),
                EyeText = item.Hidden ? "显示" : "隐藏",
            });
        }

        ManageRows.ItemsSource = rows;
        ManageEmpty.Visibility = rows.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        var hiddenCount = resolved.Count(r => r.Hidden);
        ManageSubtitle.Text = $"{_sourceTitle} · {resolved.Count} 个媒体库"
            + (hiddenCount > 0 ? $" · {hiddenCount} 个已隐藏" : "");
        LibrariesCount.Text = $"{_libraries.Count}";
        MyMediaMoreButton.Visibility = _libraries.Count > 0
            ? Visibility.Visible
            : Visibility.Collapsed;

        // 「恢复默认」只作用于当前源：全部源视图下置灰（看得到、点不了），
        // 杜绝意外的多源批量重置。
        var isAllScope = EffectivePageScope().SourceId == MainWindow.ScopeAll;
        ResetLibrariesButton.IsEnabled = !isAllScope;
        ResetLibrariesButton.ToolTip = isAllScope
            ? "请切换到单个源视图后操作"
            : "只恢复当前源的顺序与名称";
    }

    /// <summary>按库 id 取当前源的配置副本，改完归一化写回。</summary>
    private void MutateHomeLibraries(string libraryId, Action<List<HomeLibraryEntry>> mutate,
                                     bool reload)
    {
        var library = _libraries.FirstOrDefault(l => l.Id == libraryId);
        if (library is null)
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        var libs = _libraries.Where(l => l.SourceId == library.SourceId).ToList();
        settings.HomeLibraries.TryGetValue(library.SourceId, out var existing);
        var entries = HomeLibraryConfig.Normalize(libs, existing);
        mutate(entries);
        settings.HomeLibraries[library.SourceId] = HomeLibraryConfig.Normalize(libs, entries);
        settings.Save();
        SyncAutoRunner.ScheduleLocalChange();

        ApplyHomeLibraryConfig();
        RebuildManagePanel();
        if (reload)
        {
            RefreshHome();
        }
    }

    private void OnManageDragHandleDown(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: string id })
        {
            return;
        }

        _manageDragId = id;
        _manageDragStart = e.GetPosition(this);
        e.Handled = true;
    }

    private void OnManageDragHandleMove(object sender, MouseEventArgs e)
    {
        if (e.LeftButton != MouseButtonState.Pressed || _manageDragId is not { } id)
        {
            return;
        }

        var pos = e.GetPosition(this);
        if (Math.Abs(pos.X - _manageDragStart.X) < SystemParameters.MinimumHorizontalDragDistance &&
            Math.Abs(pos.Y - _manageDragStart.Y) < SystemParameters.MinimumVerticalDragDistance)
        {
            return;
        }

        _manageDragId = null;
        if (sender is DependencyObject source)
        {
            DragDrop.DoDragDrop(source, new DataObject(ManageDragFormat, id), DragDropEffects.Move);
        }
    }

    private void OnManageRowDragOver(object sender, DragEventArgs e)
    {
        if (e.Data.GetData(ManageDragFormat) is not string sourceId ||
            sender is not Border { DataContext: ManageRowItem target } border ||
            sourceId == target.Id ||
            target.Hidden ||
            !CanManageDrag(sourceId, target))
        {
            e.Effects = DragDropEffects.None;
            e.Handled = true;
            return;
        }

        e.Effects = DragDropEffects.Move;
        border.Background = TryFindResource("AccentSoftBrush") as Brush ?? Brushes.Transparent;
        border.BorderBrush = TryFindResource("AccentBrush") as Brush ?? Brushes.White;

        // 拖到列表上下边缘时跟着滚，库多的时候不用先滚再拖。
        if (ManageScroll.ViewportHeight > 0)
        {
            var y = e.GetPosition(ManageScroll).Y;
            if (y < 42)
            {
                ManageScroll.ScrollToVerticalOffset(ManageScroll.VerticalOffset - 18);
            }
            else if (y > ManageScroll.ViewportHeight - 42)
            {
                ManageScroll.ScrollToVerticalOffset(ManageScroll.VerticalOffset + 18);
            }
        }

        e.Handled = true;
    }

    private void OnManageRowDragLeave(object sender, DragEventArgs e)
    {
        if (sender is Border border)
        {
            ClearManageRowHighlight(border);
        }
    }

    private void OnManageRowDrop(object sender, DragEventArgs e)
    {
        if (sender is not Border { DataContext: ManageRowItem target } border)
        {
            return;
        }

        ClearManageRowHighlight(border);
        if (e.Data.GetData(ManageDragFormat) is not string sourceId ||
            sourceId == target.Id || target.Hidden ||
            !CanManageDrag(sourceId, target))
        {
            return;
        }

        // 落在行的上半部分 = 插到目标前面，下半部分 = 插到目标后面。
        var after = e.GetPosition(border).Y > border.ActualHeight / 2;
        MutateHomeLibraries(sourceId, entries =>
        {
            var from = entries.FindIndex(x => x.Id == sourceId);
            if (from < 0)
            {
                return;
            }

            var entry = entries[from];
            entries.RemoveAt(from);
            var to = entries.FindIndex(x => x.Id == target.Id);
            if (to < 0)
            {
                entries.Insert(Math.Min(from, entries.Count), entry);
                return;
            }

            if (after)
            {
                to++;
            }

            entries.Insert(Math.Clamp(to, 0, entries.Count), entry);
        }, reload: false);
        e.Handled = true;
    }

    private bool CanManageDrag(string sourceId, ManageRowItem target)
    {
        var source = _resolvedLibraries.FirstOrDefault(r => r.Library.Id == sourceId);
        if (source is null || source.Hidden || target.Hidden)
        {
            return false;
        }

        var sourceRow = (ManageRows.ItemsSource as List<ManageRowItem>)?
            .FirstOrDefault(r => r.Id == sourceId);
        return sourceRow is not null && !sourceRow.Hidden &&
               source.Library.SourceId == target.SourceId;
    }

    private void ClearManageRowHighlight(Border border)
    {
        border.ClearValue(Border.BackgroundProperty);
        border.ClearValue(Border.BorderBrushProperty);
    }

    private void OnManageToggleHidden(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string id })
        {
            return;
        }

        MutateHomeLibraries(id, entries =>
        {
            var index = entries.FindIndex(x => x.Id == id);
            if (index >= 0)
            {
                entries[index].Hidden = !entries[index].Hidden;
            }
        }, reload: true);
    }

    private void OnManageRenameClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: string id })
        {
            return;
        }

        var item = _resolvedLibraries.FirstOrDefault(r => r.Library.Id == id);
        if (item is null)
        {
            return;
        }

        var alias = AppServices.Instance.Settings.HomeLibraries
            .GetValueOrDefault(item.Library.SourceId)?
            .FirstOrDefault(x => x.Id == id)?.Alias ?? "";
        var result = RenameLibraryDialog.Ask(Window.GetWindow(this), item.Title,
                                             MediaText.Clean(item.Library.Title), alias);
        if (result is null)
        {
            return;
        }

        MutateHomeLibraries(id, entries =>
        {
            var index = entries.FindIndex(x => x.Id == id);
            if (index >= 0)
            {
                entries[index].Alias = result;
            }
        }, reload: false);
    }

    private async void OnManageOpen(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string id })
        {
            return;
        }

        ManagePanel.Visibility = Visibility.Collapsed;
        await ShowLibraryAsync(id).ConfigureAwait(true);
    }

    private void OnResetLibrariesClick(object sender, RoutedEventArgs e)
    {
        // 双保险：按钮在全部源视图已置灰，这里再挡一道——恢复默认只作用于
        // 当前源，「全部源」视图下没有单一的当前源，不允许批量重置。
        var resetTargetId = EffectivePageScope().SourceId;
        if (resetTargetId is null || resetTargetId == MainWindow.ScopeAll ||
            AppServices.Instance.IsPrivateSource(resetTargetId) && !EffectivePageScope().IsPrivateSession)
        {
            return;
        }

        if (!ConfirmDialog.Ask(Window.GetWindow(this), "恢复默认？",
                "当前源的顺序、显示名都会回到服务器原名，隐藏的媒体库也会重新显示。其他源不受影响。",
                "恢复默认"))
        {
            return;
        }

        // 恢复默认只作用于 LastSourceId 对应的当前源：不遍历 _libraries——
        // 空源兜底（当前源连上但一个库都没有）时 _libraries 会保留全部源的库，
        // 遍历会把所有源的配置一起删掉，与「其他源不受影响」矛盾。
        var settings = AppServices.Instance.Settings;
        if (resetTargetId is string sourceId)
        {
            settings.HomeLibraries.Remove(sourceId);
        }

        settings.Save();
        SyncAutoRunner.ScheduleLocalChange();
        ApplyHomeLibraryConfig();
        RebuildManagePanel();
        RefreshHome();
    }

    /// 正在随机挑选：挡住连点（挑一条要等服务器拉页，几秒内重复点没意义）。
    private bool _shuffleBusy;

    /// <summary>随机播放：核心从库顶层随机挑一条可播条目，直接进播放窗。</summary>
    private async void OnLibraryShuffleClick(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string libraryId } btn) return;
        if (libraryId.StartsWith("catalog:", StringComparison.Ordinal)) return;
        if (_shuffleBusy) return;
        _shuffleBusy = true;
        btn.IsEnabled = false;
        // 挑选反馈：隐藏字形、换虚线环自转。拉页要几秒，没反馈用户会以为没点上；
        // 字形（交叉箭头）自转看起来是乱的，环才像「正在挑」（对齐 mac 的转圈）。
        var glyph = btn.Template?.FindName("Glyph", btn) as TextBlock;
        var ring = btn.Template?.FindName("Spin", btn) as System.Windows.Shapes.Ellipse;
        var turn = new RotateTransform();
        if (ring is not null)
        {
            ring.RenderTransformOrigin = new Point(0.5, 0.5);
            ring.RenderTransform = turn;
            turn.BeginAnimation(RotateTransform.AngleProperty, new DoubleAnimation(
                0, 360, TimeSpan.FromSeconds(0.9))
            {
                RepeatBehavior = RepeatBehavior.Forever,
            });
            ring.Visibility = Visibility.Visible;
        }
        if (glyph is not null) glyph.Visibility = Visibility.Collapsed;
        try
        {
            Trace($"shuffle click lib={libraryId}");
            var core = AppServices.Instance.Core;
            if (core is null) return;

            // 取数放后台线程：同步 FFI 会把 UI 冻住整个拉页过程。
            var pick = await Task.Run(() => core.ShufflePick(libraryId)).ConfigureAwait(true);
            if (!pick.Ok || pick.Data is null)
            {
                Trace($"随机播放失败：{pick.Error}");
                // 挑选阶段的失败要在状态行闪一下，不然用户只看到圆环悄悄停掉（mac 同场景有 toast）。
                FlashStatus(pick.Error ?? "随机播放失败");
                return;
            }
            Trace($"shuffle picked id={pick.Data.Id}");
            await PlayWindow.OpenAsync(Window.GetWindow(this), pick.Data.Id).ConfigureAwait(true);
        }
        finally
        {
            turn.BeginAnimation(RotateTransform.AngleProperty, null);
            if (ring is not null) ring.Visibility = Visibility.Collapsed;
            if (glyph is not null) glyph.Visibility = Visibility.Visible;
            btn.IsEnabled = true;
            _shuffleBusy = false;
        }
    }

    private void OnBackToOverview(object sender, RoutedEventArgs e)
    {
        BrowseRoot.Visibility = Visibility.Collapsed;

        // 从库卡清单点进来的库，返回先回清单，保持来回路径一致。
        if (_browseFromMyMedia)
        {
            _browseFromMyMedia = false;
            ShowMyMedia(keepScroll: true);
            return;
        }

        MyMediaRoot.Visibility = Visibility.Collapsed;
        OverviewPanel.Visibility = Visibility.Visible;
        UpdateTopBar();

        if (_heroPool.Count > 1)
        {
            _heroTimer.Start();
        }
    }

    /// <summary>「我的媒体 ›」：整页库卡清单。</summary>
    private void OnMyMediaClick(object sender, RoutedEventArgs e) => ShowMyMedia();

    private void ShowMyMedia(bool keepScroll = false)
    {
        _heroTimer.Stop();
        OverviewPanel.Visibility = Visibility.Collapsed;
        BrowseRoot.Visibility = Visibility.Collapsed;
        MyMediaRoot.Visibility = Visibility.Visible;
        MyMediaCards.ItemsSource = _libraryCards;
        UpdateMyMediaEmpty();
        if (!keepScroll)
        {
            MyMediaScroll.ScrollToTop();
        }

        UpdateTopBar();
    }

    private void OnBackFromMyMedia(object sender, RoutedEventArgs e)
    {
        MyMediaRoot.Visibility = Visibility.Collapsed;
        OverviewPanel.Visibility = Visibility.Visible;
        UpdateTopBar();

        if (_heroPool.Count > 1)
        {
            _heroTimer.Start();
        }
    }

    // —— 库内网格（原视图） ——

    private async Task ShowLibraryAsync(string libraryId, string? title = null, string? sourceId = null)
    {
        var library = _libraries.FirstOrDefault(l =>
            l.Id == libraryId &&
            (sourceId is null || string.Equals(l.SourceId, sourceId, StringComparison.Ordinal)));
        var virtualList = library is null;
        if (library is null)
        {
            // 显式 list 可以指向未枚举成真实库的不透明 ID。只在这里传上下文，
            // 不把虚拟列表塞进 _libraries，避免污染首页、隐藏设置和库缓存。
            if (string.IsNullOrWhiteSpace(sourceId))
            {
                return;
            }

            var virtualTitle = string.IsNullOrWhiteSpace(title) ? libraryId : title!;
            library = new MediaLibraryDto(libraryId, virtualTitle, sourceId!, null, "custom");
        }

        if (library.Category == "cloud")
        {
            var source = AppServices.Instance.Settings.Sources.FirstOrDefault(s => s.Id == library.SourceId);
            if (source is not null)
                OpenCloudBrowser(CloudCatalog.Root(source));
            else
                FlashStatus("网盘账号不可用，请重新连接");
            return;
        }

        var chips = virtualList
            ? new List<LibraryChip> { new(library.Id, library.Title, true) }
            : _visibleLibraries
                .Select(l => new LibraryChip(l.Id, DisplayTitle(l.Id), l.Id == libraryId))
                .ToList();
        LibraryBar.ItemsSource = chips;
        LibraryScroll.Visibility = !virtualList && chips.Count > 1
            ? Visibility.Visible
            : Visibility.Collapsed;

        _browseFromMyMedia = MyMediaRoot.Visibility == Visibility.Visible;
        _heroTimer.Stop();
        OverviewPanel.Visibility = Visibility.Collapsed;
        MyMediaRoot.Visibility = Visibility.Collapsed;
        BrowseRoot.Visibility = Visibility.Visible;
        UpdateTopBar();

        var displayTitle = virtualList ? library.Title : DisplayTitle(library.Id);
        _libraryId = library.Id;
        _libraryTitle = displayTitle;
        _librarySourceId = library.SourceId;
        BrowseTitle.Text = displayTitle;
        _stack.Clear();
        _genres.Clear();
        _activeGenre = null;
        GenreBar.ItemsSource = null;

        await LoadAsync(library.Id, displayTitle, children: false).ConfigureAwait(true);
    }

    private async void OnChipClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not Border { Tag: string id })
        {
            return;
        }

        var chips = LibraryBar.ItemsSource as List<LibraryChip>;
        if (chips is null)
        {
            return;
        }

        foreach (var chip in chips)
        {
            chip.Active = chip.Id == id;
        }

        // LibraryChip 不是 INotifyPropertyChanged，重新赋值刷新选中态。
        LibraryBar.ItemsSource = null;
        LibraryBar.ItemsSource = chips;

        var active = chips.FirstOrDefault(c => c.Id == id);
        _libraryId = id;
        _libraryTitle = active?.Title ?? "";
        if (chips.Count > 1)
        {
            _librarySourceId = _libraries.FirstOrDefault(l => l.Id == id)?.SourceId ?? _librarySourceId;
        }
        BrowseTitle.Text = _libraryTitle;
        _stack.Clear();
        _genres.Clear();
        _activeGenre = null;
        GenreBar.ItemsSource = null;
        await LoadAsync(_libraryId, _libraryTitle, children: false).ConfigureAwait(true);
    }

    /// <summary>
    /// 「继续观看」卡片点画面空白处 → 进详情页。
    /// 底部那条（进度条 + 时间）走 OnContinuePlayClick 续播。
    /// </summary>
    private void OnContinueBodyClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: string id } || string.IsNullOrEmpty(id))
        {
            return;
        }

        // 单集 / 季记录优先跳它所在的季 / 剧（详情页再上溯整部剧并选中这一季），
        // 电影等其余记录取它自己（parentId 是所在库 / 目录，跟过去会进目录浏览器），
        // 判定收在 ContinueDetailTarget.For 里，与记录页同口径。
        var target = id;
        string? resume = null;
        if (_continueRecords.TryGetValue(id, out var record))
        {
            target = ContinueDetailTarget.For(record);
            // 上溯到季 / 剧时把那一集带上，详情页优先选中它；
            // 取自己的记录（电影等）没有集可选。
            resume = record.EpisodeNumber is > 0 && target != id ? id : null;
        }

        NavigationService?.Navigate(new SeriesPage(target, 0, resume));
    }

    /// <summary>「继续观看」卡片点底部进度条 / 时间那一条 → 续播。</summary>
    private async void OnContinuePlayClick(object sender, MouseButtonEventArgs e)
    {
        // 别让事件继续冒泡到外层的 OnContinueBodyClick。
        e.Handled = true;

        if (sender is not FrameworkElement { Tag: string id } || string.IsNullOrEmpty(id))
        {
            return;
        }

        if (_continueRecords.TryGetValue(id, out var record))
        {
            await Playlists.PlayRecordAsync(Window.GetWindow(this), record);
        }
    }

    /// <summary>进入一个目录层：压栈（栈顶 = 当前层）并加载它的子项。</summary>
    private async Task EnterFolderAsync(string id, string title)
    {
        _stack.Add((id, title));
        await LoadAsync(id, title, children: true).ConfigureAwait(true);
    }

    /// <summary>截图巡检用：进第一个库的第一个目录、再进一层子目录，返回面包屑文本（M-8 回归）。</summary>
    public async Task<string?> EnterTwoFoldersForShotAsync()
    {
        if (!AppServices.Instance.IsConnected)
        {
            return null;
        }
        var library = _libraries.FirstOrDefault();
        if (library is null)
        {
            return null;
        }
        await ShowLibraryAsync(library.Id);
        await Task.Delay(1500);
        var first = _allCards.FirstOrDefault(
            item => item.Kind.Equals("folder", StringComparison.OrdinalIgnoreCase));
        if (first is null)
        {
            return null;
        }
        await EnterFolderAsync(first.Id, first.Title);
        await Task.Delay(1500);
        var second = _allCards.FirstOrDefault(
            item => item.Kind.Equals("folder", StringComparison.OrdinalIgnoreCase));
        if (second is not null)
        {
            await EnterFolderAsync(second.Id, second.Title);
            await Task.Delay(800);
        }
        return BreadcrumbText.Text;
    }

    private async void OnCardClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: string id } || string.IsNullOrEmpty(id))
        {
            return;
        }

        // 网盘 / 文件浏览器：目录卡片进下一层，视频卡片直接起播。
        // 只在浏览视图里生效：首页 / 搜索的卡片共用这个处理器，而 _allCards
        // 是上一次浏览留下的旧表——不加守卫，首页点卡片可能被旧条目
        // 引进错误的层。
        if (BrowseRoot.Visibility == Visibility.Visible)
        {
            var entryCard = _allCards.FirstOrDefault(item => item.Id == id);
            if (entryCard?.Kind.Equals("folder", StringComparison.OrdinalIgnoreCase) == true)
            {
                // 压入「进入的」这一层（栈顶 = 当前层）：返回时弹掉当前层，
                // 回到下面一层。压「离开的层」会让返回跳层。
                await EnterFolderAsync(id, entryCard.Title);
                return;
            }
            if (entryCard?.Kind.Equals("video", StringComparison.OrdinalIgnoreCase) == true
                && IsCloudItem(id))
            {
                await PlayWindow.OpenAsync(Window.GetWindow(this), id).ConfigureAwait(true);
                return;
            }
        }

        // 网格卡片、库分组海报、搜索结果、继续观看卡片共用这个处理器。
        // 按卡片类型判断，不能按 id 查「是否在继续观看里」——搜索同一部片
        // 时也会命中，结果点搜索结果就变成直接起播了。
        if (sender is FrameworkElement { DataContext: RecordCard card })
        {
            // 续播：单集记录要带上它那一季的选集，否则播完没有下一集。
            if (_continueRecords.TryGetValue(card.ItemId, out var record))
            {
                await Playlists.PlayRecordAsync(Window.GetWindow(this), record);
                return;
            }

            await PlayWindow.OpenAsync(Window.GetWindow(this), card.ItemId);
            return;
        }

        NavigationService?.Navigate(new SeriesPage(id));
    }

    // —— 卡片右键菜单 ——

    /// <summary>菜单项挂在卡片 Border 上，卡片的 Tag 就是条目 id。</summary>
    private static string? MenuItemId(object? sender)
    {
        if (sender is not MenuItem item)
        {
            return null;
        }

        var menu = item.Parent as ContextMenu
            ?? ItemsControl.ItemsControlFromItemContainer(item) as ContextMenu;
        return (menu?.PlacementTarget as FrameworkElement)?.Tag as string;
    }

    /// <summary>收藏 / 观看状态都是网络写操作，放后台线程，失败在状态行说。</summary>
    private async Task<bool> RunWriteAsync(Func<MediaCore, ApiResult<bool>> action)
    {
        var core = AppServices.Instance.Core;
        if (core is null)
        {
            return false;
        }

        var result = await Task.Run(() => action(core)).ConfigureAwait(true);
        if (result.Ok)
        {
            return true;
        }

        FlashStatus(result.Error ?? "操作失败");
        return false;
    }

    private async void OnMenuFavorite(object sender, RoutedEventArgs e)
    {
        if (MenuItemId(sender) is not { Length: > 0 } id)
        {
            return;
        }

        if (await RunWriteAsync(core => core.SetFavorite(id, true)).ConfigureAwait(true))
        {
            FlashStatus("已添加到收藏夹");
        }
    }

    private async void OnMenuWatched(object sender, RoutedEventArgs e)
    {
        if (MenuItemId(sender) is not { Length: > 0 } id)
        {
            return;
        }

        if (!await RunWriteAsync(core => core.SetWatched(id, true)).ConfigureAwait(true))
        {
            return;
        }

        // 看完了就不再出现在「继续观看」。
        RemoveContinueCard(id);
        // 角标就地更新：首页行 / 库内 Grid 里同 Id 的卡片立刻显示「已看」
        //（分辨率角标让位），不必等重拉。失败路径在上面已 return，不动卡片。
        MarkWatchedOnCards(id);
        FlashStatus("已标记为已观看");
    }

    private async void OnMenuUnwatched(object sender, RoutedEventArgs e)
    {
        if (MenuItemId(sender) is not { Length: > 0 } id)
        {
            return;
        }

        if (await RunWriteAsync(core => core.SetWatched(id, false)).ConfigureAwait(true))
        {
            FlashStatus("已标记为未观看");
        }
    }

    private async void OnMenuRemoveRecord(object sender, RoutedEventArgs e)
    {
        if (MenuItemId(sender) is not { Length: > 0 } id)
        {
            return;
        }

        if (!await RunWriteAsync(core => core.RemovePlayRecord(id)).ConfigureAwait(true))
        {
            return;
        }

        RemoveContinueCard(id);
        FlashStatus("已移除观看记录");
    }

    private async void OnMenuPlay(object sender, RoutedEventArgs e)
    {
        if (MenuItemId(sender) is not { Length: > 0 } id)
        {
            return;
        }

        // 继续观看卡片走续播（带选集），其余照样直接播。
        if (_continueRecords.TryGetValue(id, out var record))
        {
            await Playlists.PlayRecordAsync(Window.GetWindow(this), record);
            return;
        }

        await PlayWindow.OpenAsync(Window.GetWindow(this), id);
    }

    private void RemoveContinueCard(string id)
    {
        var card = _continueCards.FirstOrDefault(c => c.ItemId == id);
        if (card is null)
        {
            return;
        }

        _continueCards.Remove(card);
        ContinueEmpty.Visibility = _continueCards.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        ContinueCount.Text = _continueCards.Count == 0 ? "" : $"全部 {_continueCards.Count} 个";
        ContinueMoreButton.Visibility = _continueCards.Count == 0
            ? Visibility.Collapsed
            : Visibility.Visible;
    }

    /// <summary>
    /// 右键「标记为已观看」成功后就地更新角标：按 Id 找首页行 / 库内 Grid 里的
    /// 卡片，置已看状态（「已看」角标显示、分辨率角标隐藏）。卡片实例是同一份，
    /// 基类 INotifyPropertyChanged 直接驱动 UI，不必等重拉。只遍历这两处装配
    /// （角标范围严格限定首页行与库内 Grid），其它列表不在此更新。
    /// </summary>
    private void MarkWatchedOnCards(string id)
    {
        foreach (var section in _sections)
        {
            foreach (var card in section.Items)
            {
                if (card.Id == id)
                {
                    card.IsWatched = true;
                }
            }
        }

        foreach (var card in _allCards)
        {
            if (card.Id == id)
            {
                card.IsWatched = true;
            }
        }
    }

    /// <summary>操作结果只在状态行闪一下，不打断列表和滚动位置。</summary>
    private async void FlashStatus(string message)
    {
        if (BrowseRoot.Visibility == Visibility.Visible)
        {
            BrowseStatus.Text = message;
            await Task.Delay(4000).ConfigureAwait(true);
            if (BrowseStatus.Text == message)
            {
                UpdateBrowseStatus();
            }
            return;
        }

        if (OverviewPanel.Visibility == Visibility.Visible)
        {
            StatusText.Text = message;
            await Task.Delay(4000).ConfigureAwait(true);
            if (StatusText.Text == message)
            {
                StatusText.Text = "";
            }
        }
    }

    private async void OnBackClick(object sender, MouseButtonEventArgs e)
    {
        if (_stack.Count == 0)
        {
            return;
        }

        _stack.RemoveAt(_stack.Count - 1);

        if (_stack.Count == 0)
        {
            await LoadAsync(_libraryId!, _libraryTitle, children: false).ConfigureAwait(true);
            return;
        }

        var parent = _stack[^1];
        await LoadAsync(parent.Id, parent.Title, children: true).ConfigureAwait(true);
    }

    private async Task LoadAsync(string parentId, string title, bool children)
    {
        if (!AppServices.Instance.IsConnected)
        {
            return;
        }

        var version = ResetBrowse();
        _parentId = parentId;
        _childrenMode = children;
        // 标题跟随当前层：进目录 / 返回 / 切库都靠这一行刷新顶栏与面包屑，
        // 以前 title 参数收而不发，面包屑停在库名、文件夹名永远不出现。
        BrowseTitle.Text = title;
        UpdateBreadcrumb();

        await PrepareCustomFiltersAsync(parentId, children).ConfigureAwait(true);
        if (CategoryKey == "genre")
        {
            await EnsureGenresAsync().ConfigureAwait(true);
        }

        if (version == _browseVersion)
        {
            _hasMore = true;
        }
        await LoadPageAsync(version).ConfigureAwait(true);
    }

    /// <summary>换类别 / 排序后从头拉第一页。</summary>
    private async Task ReloadBrowseAsync()
    {
        var version = ResetBrowse();
        if (!_childrenMode && _parentId is not null)
        {
            // 上游筛选变化会改变下游可选项；在取列表前刷新定义，旧请求用版本号失效。
            await PrepareCustomFiltersAsync(_parentId, _childrenMode).ConfigureAwait(true);
        }
        if (version == _browseVersion)
        {
            _hasMore = true;
        }
        await LoadPageAsync(version).ConfigureAwait(true);
    }

    private int ResetBrowse()
    {
        var version = ++_browseVersion;
        _page = 1;
        _nextCursor = null;
        _cursorPaging = false;
        _hasMore = false;
        _loadingPage = false;
        _retryAfter = DateTime.MinValue;
        _pageRetries = 0;
        _firstPageCount = 0;
        _allCards = new List<ItemCard>();
        _visible.Clear();
        _knownTotal = null;
        BrowseStatus.Text = "正在加载…";
        BrowseFooter.Text = "";
        ItemGrid.ItemsSource = _visible;
        return version;
    }

    /// <summary>
    /// 从详情返回时只重拉第一页并原地替换。筛选条件、分页和滚动位置都不动。
    ///
    /// 以前把已加载的每一页都重拉一遍：飞牛一页 1.3 秒，翻过 3 页就要等 4 秒。
    /// 更深页的进度晚一点刷新没关系，滚到那儿会重新取。
    /// </summary>
    private async Task RefreshBrowseAsync()
    {
        if (_parentId is null || _page <= 0 || AppServices.Instance.Core is not { } core)
        {
            return;
        }

        var version = ++_browseVersion;
        var parentId = _parentId;
        var children = _childrenMode;
        var query = BuildQuery();
        var hadMultiplePages = _allCards.Count > _firstPageCount;
        var preserveEndCursor = hadMultiplePages && _cursorPaging;
        var offset = BrowseScroll.VerticalOffset;

        // 清空 / 重建列表时 ScrollViewer 的 extent 会短暂变小，看起来像「滚到了底」。
        // 用 _loadingPage 挡住 OnBrowseScroll 的自动续页，别多拉一页。
        _loadingPage = true;
        try
        {
            var result = await Task.Run(() => children
                ? core.Children(parentId, 1, PageSize, query)
                : core.Items(parentId, 1, PageSize, query)).ConfigureAwait(true);

            if (version != _browseVersion)
            {
                return;
            }

            if (!result.Ok || result.Data is null)
            {
                // 刷新失败就保持原来的列表，返回详情不该弹错 / 清空。
                return;
            }

            var first = result.Data.Items.Select(i => ToCard(i, showWatchedBadge: true)).ToList();
            var fresh = new List<ItemCard>(_allCards);
            var replacesAll = fresh.Count <= first.Count;
            if (replacesAll)
            {
                fresh = first;
            }
            else
            {
                // 第一页变短时只替换上次第一页那一段，多出来的旧尾巴一起删掉，
                // 否则旧第一页末尾的条目会留在列表里成幽灵卡。
                fresh.RemoveRange(0, Math.Min(_firstPageCount, fresh.Count));
                fresh.InsertRange(0, first);
            }
            _firstPageCount = first.Count;

            _allCards = fresh;
            _knownTotal = result.Data.KnownTotal;
            var known = _knownTotal;
            if (preserveEndCursor && !replacesAll)
            {
                // 后续页还在界面上：续页只能接着末页游标，不能用刚刷新的第一页覆盖。
                _hasMore = _hasMore && fresh.Count < MaxBrowseCards &&
                           (!known.HasValue || fresh.Count < known.Value);
            }
            else
            {
                _nextCursor = result.Data.NextCursor;
                _cursorPaging = result.Data.NextCursor is not null;
                _hasMore = fresh.Count > 0 && result.Data.More &&
                           (!known.HasValue || fresh.Count < known.Value) &&
                           fresh.Count < MaxBrowseCards;
            }
            _visible.Clear();
            AppendVisible(fresh);
            UpdateBrowseStatus();
            BrowseFooter.Text = _hasMore ? "" : _allCards.Count > 0 ? "已全部加载" : "";

            // 列表重建后先让 ScrollViewer 量出新高度，再把位置放回去。
            await Dispatcher.InvokeAsync(() =>
            {
                BrowseScroll.UpdateLayout();
                BrowseScroll.ScrollToVerticalOffset(offset);
            }, DispatcherPriority.Loaded);

            // 只给这一页补海报（有缓存的直接命中）。
            await FillMissingPostersAsync(first).ConfigureAwait(true);
            BrowseContentChanged?.Invoke();
        }
        finally
        {
            if (version == _browseVersion)
            {
                _loadingPage = false;
            }
        }
    }

    /// <summary>
    /// 从详情页回到首页时就地重拉各库第一页（网格视图走 RefreshBrowseAsync）：
    /// 只换每个库一行的条目，Hero / 继续观看 / 库卡 / 滚动位置都不动。
    /// 失败保留旧数据（对齐 RefreshBrowseAsync 的容错）：单库失败留该库旧快照，
    /// 全部失败整页不动。
    /// </summary>
    private async Task RefreshHomeRowsAsync()
    {
        // 整页加载正在跑：它本来就会重拉全部，这轮跳过。
        if (_loading || AppServices.Instance.Core is not { } core)
        {
            return;
        }

        var version = _loadVersion;
        if (_customHomeSourceId is { } customSourceId)
        {
            await RefreshCustomHomeAsync(core, customSourceId, version).ConfigureAwait(true);
            return;
        }

        var libraries = _visibleLibraries.Where(l => l.Category != "cloud").ToList();
        if (libraries.Count == 0)
        {
            return;
        }

        // 与首屏同款查询：按添加时间倒序，每库一页（PreviewPerLibrary 条）。
        var addedQuery = new ListQuery { Sort = "added", Descending = true };

        (MediaLibraryDto Library, ApiResult<PagedDto<MediaItemDto>> Page)[] pages;
        try
        {
            pages = await Task.WhenAll(libraries.Select(library => Task.Run(() =>
            {
                var page = core.Items(library.Id, 1, PreviewPerLibrary, addedQuery);
                return (Library: library, Page: page);
            }))).ConfigureAwait(true);
        }
        catch (ObjectDisposedException)
        {
            // 刷新途中点了「重新连接」：旧核心已释放，这轮作废。
            return;
        }

        // 刷新期间连接状态变了或整页重载过了：这轮结果作废。
        if (version != _loadVersion || !IsVisible)
        {
            return;
        }

        var freshById = pages
            .Where(p => p.Page.Ok && p.Page.Data is not null)
            .ToDictionary(p => p.Library.Id, p => p, StringComparer.Ordinal);

        // 全部失败：旧数据原样保留，不弹错。
        if (freshById.Count == 0)
        {
            return;
        }

        // 失败保留旧数据：这次没拉回来的库沿用旧快照；只认当前可见的库，
        // 上次全量加载之后被隐藏的不再画回来。
        var visibleIds = libraries.Select(l => l.Id).ToHashSet(StringComparer.Ordinal);
        var merged = _lastSnapshots
            .Where(p => visibleIds.Contains(p.Library.Id))
            .Select(old => freshById.TryGetValue(old.Library.Id, out var fresh)
                ? new LibrarySnapshot
                {
                    Library = old.Library,
                    Items = fresh.Page.Data!.Items,
                    Total = fresh.Page.Data.KnownTotal,
                }
                : old)
            .ToList();

        // 上次全量加载部分失败时 _lastSnapshots 缺的库，这次拉回来了就补上。
        foreach (var (id, fresh) in freshById)
        {
            if (merged.All(m => m.Library.Id != id))
            {
                merged.Add(new LibrarySnapshot
                {
                    Library = fresh.Library,
                    Items = fresh.Page.Data!.Items,
                    Total = fresh.Page.Data.KnownTotal,
                });
            }
        }

        _lastSnapshots = merged;
        var sections = BuildSections(merged, _resolvedLibraries);
        ApplySections(sections);

        // 新卡片都是渐变占位：补海报（PosterLoader 有内存 / 磁盘缓存，多数直接命中）。
        var all = sections.SelectMany(s => s.Items).ToList();
        await Task.WhenAll(all.Select(c => c.ApplyPosterAsync(c.PosterPath))).ConfigureAwait(true);
    }

    /// <summary>拉下一页并追加到列表末尾；滚到底由 OnBrowseScroll 触发。</summary>
    private async Task LoadPageAsync(int version)
    {
        if (version != _browseVersion || _loadingPage || !_hasMore ||
            _parentId is null || !AppServices.Instance.IsConnected)
        {
            return;
        }

        if (DateTime.UtcNow < _retryAfter)
        {
            return;
        }

        _loadingPage = true;
        // 首屏由状态行说「正在加载」，页脚只在后面续页时出现。
        BrowseFooter.Text = _allCards.Count > 0 ? "正在加载…" : "";
        Trace($"load page {_page} v{version} cat={CategoryKey}");

        var page = _page;
        var parentId = _parentId;
        var children = _childrenMode;
        var query = BuildQuery() with { Cursor = _nextCursor };
        var requestCursor = query.Cursor;
        var core = AppServices.Instance.Core!;

        try
        {
            var result = await Task.Run(() => children
                ? core.Children(parentId, page, PageSize, query)
                : core.Items(parentId, page, PageSize, query)).ConfigureAwait(true);

            if (version != _browseVersion)
            {
                return;
            }

            if (!result.Ok || result.Data is null)
            {
                _retryAfter = DateTime.UtcNow.AddSeconds(3);
                BrowseFooter.Text = "加载失败：" + (result.Error ?? "未知错误") + "（稍后自动重试）";
                BrowseStatus.Text = "加载失败";
                // 空列表时没有滚动，滚到底的自动续页触发不了：
                // 这里主动重试几次，别让用户卡在「0 条」上。
                ScheduleRetry(version);
                return;
            }

            _pageRetries = 0;

            var cards = result.Data.Items.Select(i => ToCard(i, showWatchedBadge: true)).ToList();
            Trace($"page {page} ok n={cards.Count} total={result.Data.KnownTotal?.ToString() ?? "?"} more={result.Data.More}");
            if (page == 1)
            {
                _firstPageCount = cards.Count;
            }
            _nextCursor = result.Data.NextCursor;
            _cursorPaging = _cursorPaging || requestCursor is not null || _nextCursor is not null;
            _page = page + 1;
            _knownTotal = result.Data.KnownTotal;
            _allCards.AddRange(cards);

            // 卡片布局已虚拟化（VirtualizingPosterPanel 只排视口内行），
            // 但容器仍全量生成、可视化树节点数不降。到上限就停，
            // 剩下的让用户用顶栏搜索找。
            _hasMore = cards.Count > 0 && result.Data.More && _allCards.Count < MaxBrowseCards;
            var hitCap = _allCards.Count >= MaxBrowseCards &&
                         (_knownTotal is null || _knownTotal > MaxBrowseCards);

            AppendVisible(cards);
            UpdateBrowseStatus();
            BrowseFooter.Text = _hasMore
                ? ""
                : hitCap
                    ? $"已显示前 {MaxBrowseCards} 条，其余内容用顶栏搜索查找"
                    : _allCards.Count > 0 ? "已全部加载" : "";

            await FillMissingPostersAsync(cards).ConfigureAwait(true);
            BrowseContentChanged?.Invoke();
        }
        finally
        {
            if (version == _browseVersion)
            {
                _loadingPage = false;
            }
        }
    }

    /// <summary>滚到离底 700px 就续下一页，不再让用户点按钮。</summary>
    private void OnBrowseScroll(object sender, ScrollChangedEventArgs e)
    {
        if (BrowseRoot.Visibility != Visibility.Visible || !_hasMore || _loadingPage)
        {
            return;
        }

        if (e.ExtentHeight - (e.VerticalOffset + e.ViewportHeight) < 700)
        {
            _ = LoadPageAsync(_browseVersion);
        }
    }

    /// <summary>空列表时没有滚动可等：失败后延迟自动重试（最多 3 次）。</summary>
    private void ScheduleRetry(int version)
    {
        if (_pageRetries >= 3)
        {
            return;
        }

        _pageRetries++;
        _ = Task.Run(async () =>
        {
            await Task.Delay(3000).ConfigureAwait(false);
            await Dispatcher.InvokeAsync(() =>
            {
                if (version == _browseVersion && BrowseRoot.Visibility == Visibility.Visible)
                {
                    _ = LoadPageAsync(version);
                }
            });
        });
    }

    /// <summary>目录列表里「查过详情但没有封面」的条目也会被反复翻到，记下来别再打服务端。</summary>
    private static readonly Dictionary<string, string?> DetailPosterCache = new();
    private const int DetailPosterCacheMax = 2000;

    /// <summary>缓存属于哪个 core：重连后是另一个实例，旧结果不能再用。</summary>
    private static MediaCore? DetailPosterCacheCore;

    /// <summary>
    /// 未刮削的目录（Directory）列表项不带封面，需要单独取一次详情拿第一张图。
    /// 并发限制在 8 个，避免一页 60 个请求把服务端打满。
    /// </summary>
    private static async Task FillMissingPostersAsync(List<ItemCard> cards)
    {
        var core = AppServices.Instance.Core;
        if (core is null)
        {
            return;
        }

        lock (DetailPosterCache)
        {
            if (!ReferenceEquals(core, DetailPosterCacheCore))
            {
                DetailPosterCache.Clear();
                DetailPosterCacheCore = core;
            }
        }

        var pending = new List<ItemCard>();
        foreach (var card in cards.Where(c => c.PosterPath is null && !c.IsPlayable))
        {
            string? cached;
            bool known;
            lock (DetailPosterCache)
            {
                known = DetailPosterCache.TryGetValue(card.Id, out cached);
            }

            if (!known)
            {
                pending.Add(card);
                continue;
            }

            // 查过确实没有封面：留在原样（显示占位图），不再请求。
            if (!string.IsNullOrWhiteSpace(cached))
            {
                await card.ApplyPosterAsync(cached).ConfigureAwait(true);
            }
        }

        using var gate = new SemaphoreSlim(8);

        await Task.WhenAll(pending.Select(async card =>
        {
            await gate.WaitAsync().ConfigureAwait(true);
            try
            {
                var detail = await Task.Run(() => core.ItemDetail(card.Id)).ConfigureAwait(true);
                if (!detail.Ok)
                {
                    // 失败不写缓存：下次翻到还能重试。
                    return;
                }

                var poster = detail.Data?.PosterPath;
                lock (DetailPosterCache)
                {
                    if (DetailPosterCache.Count >= DetailPosterCacheMax)
                    {
                        DetailPosterCache.Clear();
                    }

                    DetailPosterCache[card.Id] = poster;
                }

                if (!string.IsNullOrWhiteSpace(poster))
                {
                    await card.ApplyPosterAsync(poster).ConfigureAwait(true);
                }
            }
            catch (Exception)
            {
                // 一张封面失败不影响列表。
            }
            finally
            {
                gate.Release();
            }
        }));

        await Task.WhenAll(cards.Where(c => c.PosterPath is not null)
            .Select(c => c.ApplyPosterAsync(c.PosterPath)));
    }

    private void AppendVisible(IEnumerable<ItemCard> cards)
    {
        foreach (var card in cards)
        {
            _visible.Add(card);
        }
    }

    private void UpdateBrowseStatus()
    {
        if (_knownTotal is int total)
        {
            BrowseStatus.Text = $"{_libraryTitle} · 共 {total} 条" +
                                (_allCards.Count < total ? $" · 已加载 {_allCards.Count}" : "");
        }
        else
        {
            BrowseStatus.Text = $"{_libraryTitle} · 已加载 {_allCards.Count} 条" +
                                (_hasMore ? " · 还有更多" : "");
        }
    }

    // —— 类别 / 排序 / 风格 ——

    private string CategoryKey =>
        CatTv.IsChecked == true ? "tv"
        : CatMovie.IsChecked == true ? "movie"
        : CatFolder.IsChecked == true ? "folder"
        : CatGenre.IsChecked == true ? "genre"
        : "all";

    private ListQuery BuildQuery() => new()
    {
        Kinds = CategoryKey switch
        {
            "tv" => new List<string> { "tv" },
            "movie" => new List<string> { "movie" },
            "folder" => new List<string> { "folder" },
            _ => new List<string>(),
        },
        Genre = CategoryKey == "genre" ? _activeGenre : null,
        Sort = _sortField,
        Descending = _sortDescending,
        Filters = !_childrenMode && _customFilterScope is not null
            ? new Dictionary<string, JsonElement>(_customFilterValues)
            : new Dictionary<string, JsonElement>(),
    };

    private string? CustomSourceIdForLibrary(string libraryId)
    {
        var sourceId = _libraries.FirstOrDefault(l => l.Id == libraryId)?.SourceId;
        // 虚拟列表没有可查的 MediaLibraryDto；当前网格的源上下文由 ShowLibraryAsync 传入。
        if (string.Equals(libraryId, _libraryId, StringComparison.Ordinal) &&
            _librarySourceId is not null)
        {
            sourceId = _librarySourceId;
        }

        return sourceId is not null && string.Equals(
            SourceKind(sourceId), "custom", StringComparison.OrdinalIgnoreCase)
            ? sourceId
            : null;
    }

    private async Task PrepareCustomFiltersAsync(string parentId, bool children)
    {
        // scopeId 必须是核心可路由的限定 ID（虚拟列表的 moreId 也是如此），
        // 不能自行拼成 sourceId|parentId；保留原有「仅根网格」筛选行为。
        var sourceId = !children && string.Equals(parentId, _libraryId, StringComparison.Ordinal)
            ? CustomSourceIdForLibrary(parentId)
            : null;
        var scope = sourceId is null ? null : sourceId + "|" + parentId + "|" + CategoryKey;
        if (children)
        {
            // 进目录只暂停根网格筛选，保留选择供返回时继续使用，并使旧请求失效。
            _customFiltersLoadedFor = null;
            _customFilterVersion++;
            CustomFiltersPanel.Visibility = Visibility.Collapsed;
            return;
        }

        if (scope is null)
        {
            // 只有离开自定义源根网格才清理；进目录已在上面返回。
            if (_customFilterScope is not null)
            {
                _customFilterScope = null;
                _customFiltersLoadedFor = null;
                _customFilters = new List<FilterDefinitionDto>();
                _customFilterValues.Clear();
                _customFilterVersion++;
                RenderCustomFilters();
            }
            return;
        }

        if (!string.Equals(_customFilterScope, scope, StringComparison.Ordinal))
        {
            _customFilterScope = scope;
            _customFiltersLoadedFor = null;
            _customFilters = new List<FilterDefinitionDto>();
            _customFilterValues.Clear();
            _customFilterVersion++;
            RenderCustomFilters();
        }

        if (AppServices.Instance.Core is not { } core)
        {
            return;
        }

        // 只有上游键变化才重取定义；下游自身选择只重拉列表，避免无谓往返。
        var requestKey = scope + "|" + UpstreamCustomFilterFingerprint();
        if (_customFiltersLoadedFor == requestKey)
        {
            return;
        }

        _customFiltersLoadedFor = requestKey;
        var requestVersion = ++_customFilterVersion;
        var query = BuildQuery();
        ApiResult<List<FilterDefinitionDto>> result;
        try
        {
            result = await Task.Run(() => core.CustomFilters(sourceId!, parentId, query))
                .ConfigureAwait(true);
        }
        catch (Exception ex) when (ex is ObjectDisposedException or DllNotFoundException
            or BadImageFormatException or EntryPointNotFoundException)
        {
            // 核心旧版本没有新入口、或重连时核心已释放：筛选能力缺失不阻断浏览。
            if (requestVersion == _customFilterVersion)
            {
                _customFiltersLoadedFor = null;
            }
            return;
        }

        if (requestVersion != _customFilterVersion || scope != _customFilterScope ||
            requestKey != _customFiltersLoadedFor)
        {
            return;
        }

        if (result.Ok && result.Data is not null)
        {
            _customFilters = result.Data;
            PruneCustomFilterSelections();
        }
        // 失败、空定义都只影响筛选面板，列表仍按当前条件加载。
        RenderCustomFilters();
    }

    private string UpstreamCustomFilterFingerprint()
    {
        var upstreamKeys = _customFilters
            .Where(filter => filter.DependsOn is not null)
            .Select(filter => filter.DependsOn!)
            .ToHashSet(StringComparer.Ordinal);
        return string.Join(",", _customFilterValues
            .Where(pair => upstreamKeys.Contains(pair.Key))
            .OrderBy(pair => pair.Key, StringComparer.Ordinal)
            .Select(pair => pair.Key + "=" + pair.Value.GetRawText()));
    }

    private void PruneCustomFilterSelections()
    {
        var keys = _customFilters.Select(filter => filter.Key).ToHashSet(StringComparer.Ordinal);
        foreach (var key in _customFilterValues.Keys.Where(key => !keys.Contains(key)).ToList())
        {
            _customFilterValues.Remove(key);
        }

        var changed = true;
        while (changed)
        {
            changed = false;
            foreach (var filter in _customFilters)
            {
                if (filter.DependsOn is not null &&
                    !_customFilterValues.ContainsKey(filter.DependsOn) &&
                    _customFilterValues.Remove(filter.Key))
                {
                    changed = true;
                }
            }
        }
    }

    private List<string> SelectedCustomFilterValues(string key)
    {
        var values = new List<string>();
        if (!_customFilterValues.TryGetValue(key, out var value))
        {
            return values;
        }

        if (value.ValueKind == JsonValueKind.String)
        {
            if (value.GetString() is { } text)
            {
                values.Add(text);
            }
        }
        else if (value.ValueKind == JsonValueKind.Array)
        {
            foreach (var item in value.EnumerateArray())
            {
                if (item.ValueKind == JsonValueKind.String && item.GetString() is { } text)
                {
                    values.Add(text);
                }
            }
        }
        return values;
    }

    private void SelectCustomFilter(FilterDefinitionDto definition, string value)
    {
        var current = SelectedCustomFilterValues(definition.Key);
        JsonElement? nextValue;
        if (string.Equals(definition.Type, "multi", StringComparison.OrdinalIgnoreCase))
        {
            if (!current.Remove(value))
            {
                current.Add(value);
            }
            nextValue = current.Count == 0 ? null : JsonSerializer.SerializeToElement(current);
        }
        else
        {
            nextValue = current.Count == 1 && current[0] == value
                ? null
                : JsonSerializer.SerializeToElement(value);
        }

        if (nextValue is { } selected)
        {
            _customFilterValues[definition.Key] = selected;
        }
        else
        {
            _customFilterValues.Remove(definition.Key);
        }

        // 上游只要变化，整条下游链都失效；visited 防止错误定义形成循环。
        var pending = new Queue<string>();
        var visited = new HashSet<string> { definition.Key };
        pending.Enqueue(definition.Key);
        while (pending.Count > 0)
        {
            var parent = pending.Dequeue();
            foreach (var child in _customFilters.Where(f => f.DependsOn == parent))
            {
                if (!visited.Add(child.Key))
                {
                    continue;
                }
                _customFilterValues.Remove(child.Key);
                pending.Enqueue(child.Key);
            }
        }
        _nextCursor = null;
    }

    private void RenderCustomFilters()
    {
        CustomFiltersPanel.Children.Clear();
        var any = false;
        foreach (var definition in _customFilters)
        {
            if (definition.DependsOn is { } dependency &&
                !_customFilterValues.ContainsKey(dependency))
            {
                continue;
            }

            any = true;
            var group = new StackPanel { Margin = new Thickness(0, 0, 0, 8) };
            var label = new TextBlock
            {
                Text = string.IsNullOrWhiteSpace(definition.Label) ? definition.Key : definition.Label,
                Margin = new Thickness(0, 0, 0, 4),
            };
            label.SetResourceReference(TextBlock.FontSizeProperty, "TokenTypeCaption");
            label.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            group.Children.Add(label);

            var options = new WrapPanel();
            var selected = SelectedCustomFilterValues(definition.Key);
            foreach (var option in definition.Options)
            {
                var active = selected.Contains(option.Value);
                var chip = new Border
                {
                    Tag = new CustomFilterChip(definition, option.Value),
                    Cursor = Cursors.Hand,
                    CornerRadius = new CornerRadius(9),
                    Padding = new Thickness(12, 6, 12, 6),
                    Margin = new Thickness(0, 0, 8, 6),
                };
                chip.SetResourceReference(Border.BackgroundProperty,
                    active ? "AccentSoftBrush" : "SurfaceBrush");
                chip.MouseLeftButtonUp += OnCustomFilterClick;
                var text = new TextBlock
                {
                    Text = string.IsNullOrWhiteSpace(option.Label) ? option.Value : option.Label,
                    FontSize = 13.5,
                };
                text.SetResourceReference(TextBlock.ForegroundProperty,
                    active ? "AccentInkBrush" : "MutedBrush");
                chip.Child = text;
                options.Children.Add(chip);
            }
            group.Children.Add(options);
            CustomFiltersPanel.Children.Add(group);
        }
        CustomFiltersPanel.Visibility = any ? Visibility.Visible : Visibility.Collapsed;
    }

    private async void OnCustomFilterClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not Border { Tag: CustomFilterChip chip })
        {
            return;
        }

        SelectCustomFilter(chip.Definition, chip.Value);
        RenderCustomFilters();
        await ReloadBrowseAsync().ConfigureAwait(true);
    }

    private async void OnCategoryChanged(object sender, RoutedEventArgs e)
    {
        if (BrowseRoot is null || BrowseRoot.Visibility != Visibility.Visible)
        {
            return;
        }

        GenreScroll.Visibility = CategoryKey == "genre"
            ? Visibility.Visible
            : Visibility.Collapsed;

        if (CategoryKey == "genre")
        {
            await EnsureGenresAsync().ConfigureAwait(true);
        }

        await ReloadBrowseAsync().ConfigureAwait(true);
    }

    private async Task EnsureGenresAsync()
    {
        if (_genres.Count > 0 || _libraryId is null)
        {
            RenderGenres();
            return;
        }

        var core = AppServices.Instance.Core;
        if (core is null)
        {
            return;
        }

        var result = await Task.Run(() => core.Genres(_libraryId)).ConfigureAwait(true);
        Trace($"genres scope={_libraryId} ok={result.Ok} n={result.Data?.Count} err={result.Error}");
        if (!result.Ok || result.Data is null)
        {
            RenderGenres();
            return;
        }

        _genres = result.Data;
        if (_activeGenre is null || _genres.All(g => g.Id != _activeGenre))
        {
            _activeGenre = _genres.FirstOrDefault()?.Id;
        }

        RenderGenres();
    }

    private void RenderGenres()
    {
        GenreBar.ItemsSource = _genres
            .Select(g => new GenreChip(g.Id, GenreLabel(g.Title), g.Id == _activeGenre))
            .ToList();
    }

    /// <summary>飞牛返回的是 TMDB 的英文风格名，界面上用中文。详情页 genre 行共用。</summary>
    internal static string GenreLabel(string title) => title switch
    {
        "Action" => "动作",
        "Adventure" => "冒险",
        "Animation" => "动画",
        "Comedy" => "喜剧",
        "Crime" => "犯罪",
        "Documentary" => "纪录",
        "Drama" => "剧情",
        "Family" => "家庭",
        "Fantasy" => "奇幻",
        "History" => "历史",
        "Horror" => "恐怖",
        "Music" => "音乐",
        "Mystery" => "悬疑",
        "Romance" => "爱情",
        "Science Fiction" => "科幻",
        "TV Movie" => "电视电影",
        "Thriller" => "惊悚",
        "War" => "战争",
        "War & Politics" => "战争与政治",
        "Western" => "西部",
        "Action & Adventure" => "动作冒险",
        "Sci-Fi & Fantasy" => "科幻奇幻",
        "Kids" => "儿童",
        "News" => "新闻",
        "Reality" => "真人秀",
        "Soap" => "肥皂剧",
        "Talk" => "脱口秀",
        "Sports" => "体育",
        "Finance" => "财经",
        "Education" => "教育",
        "Lifestyle" => "生活",
        "Local" => "本地",
        "Others" => "其他",
        _ => title,
    };

    private async void OnGenreClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not Border { Tag: string id } || id == _activeGenre)
        {
            return;
        }

        _activeGenre = id;
        RenderGenres();
        await ReloadBrowseAsync().ConfigureAwait(true);
    }

    private async void OnSortChanged(object sender, SelectionChangedEventArgs e)
    {
        if (SortBox.SelectedItem is not ComboBoxItem { Tag: string field })
        {
            return;
        }

        if (field != _sortField)
        {
            _sortField = field;
            // 名称默认升序，其它字段默认把最新的 / 最高分放前面。
            _sortDescending = field != "name";
            UpdateSortIcon();
        }

        if (BrowseRoot is { Visibility: Visibility.Visible })
        {
            await ReloadBrowseAsync().ConfigureAwait(true);
        }
    }

    private async void OnSortDirClick(object sender, RoutedEventArgs e)
    {
        _sortDescending = !_sortDescending;
        UpdateSortIcon();

        if (BrowseRoot is { Visibility: Visibility.Visible })
        {
            await ReloadBrowseAsync().ConfigureAwait(true);
        }
    }

    private void UpdateSortIcon()
    {
        // E74A 向上（升序），E74B 向下（降序）。
        SortDirIcon.Text = _sortDescending ? "\uE74B" : "\uE74A";
        SortDirButton.ToolTip = _sortDescending ? "当前降序，点击改升序" : "当前升序，点击改降序";
    }

    private void UpdateBreadcrumb()
    {
        var inFolder = _childrenMode && _stack.Count > 0;
        Breadcrumb.Visibility = inFolder ? Visibility.Visible : Visibility.Collapsed;

        if (inFolder)
        {
            // _stack 就是进入的路径（栈顶 = 当前层，LoadAsync 已把 BrowseTitle
            // 同步成栈顶标题）：整链接在库名后面就是完整路径。
            var trail = string.Join("  ›  ", _stack.Select(s => s.Title));
            BreadcrumbText.Text = string.IsNullOrEmpty(trail)
                ? $"{_libraryTitle}"
                : $"{_libraryTitle}  ›  {trail}";
        }
    }

    /// <summary>条目 id 的源前缀 → 这个源是不是网盘。</summary>
    private static bool IsCloudItem(string qualifiedId)
    {
        var sourceId = qualifiedId.Split(':', 2)[0];
        return AppServices.Instance.Settings.Sources.Any(source =>
            source.Id == sourceId && source.Kind is "p115" or "quark");
    }

    // —— 横向滚动 ——

    private void OnScrollLeft(object sender, RoutedEventArgs e) => ScrollRow(sender, -ScrollStep);

    private void OnScrollRight(object sender, RoutedEventArgs e) => ScrollRow(sender, ScrollStep);

    private static void ScrollRow(object sender, double delta)
    {
        if (FindRow(sender) is { } row)
        {
            Animate(row, row.HorizontalOffset + delta);
        }
    }

    /// <summary>横向行统一用平滑滚动，动画实现见 <see cref="SmoothScroll"/>。</summary>
    private static void Animate(ScrollViewer row, double target) =>
        SmoothScroll.ScrollBy(row, target - row.HorizontalOffset);

    private static ScrollViewer? FindRow(object sender)
    {
        if (sender is Button { Tag: ScrollViewer tagged })
        {
            return tagged;
        }

        if (sender is not DependencyObject node)
        {
            return null;
        }

        for (var parent = VisualTreeHelper.GetParent(node); parent is not null;
             parent = VisualTreeHelper.GetParent(parent))
        {
            if (parent is ScrollViewer scroll)
            {
                return scroll;
            }

            if (parent is Panel panel &&
                panel.Children.OfType<ScrollViewer>().FirstOrDefault() is { } inner)
            {
                return inner;
            }
        }

        return null;
    }

    // —— 数据装配 ——

    /// <summary>
    /// 列表条目 → 卡片。showWatchedBadge 只给首页每库行与库内 Grid 传 true
    /// （角标范围严格限定这两处）；其它装配路径保持默认 false，不出角标。
    /// </summary>
    private static ItemCard ToCard(MediaItemDto item, bool showWatchedBadge = false)
    {
        var resolution = DisplayResolution.Readable(item.Resolution);
        var showBadge = AppServices.Instance.Settings.ShowResolution &&
                        !string.IsNullOrEmpty(resolution);

        var card = new ItemCard
        {
            Id = item.Id,
            Kind = item.Kind,
            Title = MediaText.Clean(item.Title),
            Sub = MediaText.Describe(item),
            Badge = showBadge ? resolution! : "",
            ResolutionVisibility = showBadge ? Visibility.Visible : Visibility.Collapsed,
            // 只认 Some(true)：源不支持 / 未看都是 null 或 false，一律不显示。
            IsWatched = showWatchedBadge && item.IsWatched == true,
            PosterPath = item.PosterPath,
            Initial = Palette.InitialOf(item.Title),
        };
        card.UseGradient(item.Id + item.Title);
        return card;
    }

    private static RecordCard ToRecordCard(PlayRecordDto record)
    {
        var progress = record.DurationSeconds <= 0
            ? 0
            : Math.Clamp((double)record.PositionSeconds / record.DurationSeconds, 0, 1);

        var title = MediaText.RecordTitle(record);
        var card = new RecordCard
        {
            ItemId = record.ItemId,
            Title = title,
            // 副标题和 mac 的 `ContinueCard.recordSub` 一致：季集号 + 剩余时间，
            // 只给百分比看不出是哪一集，也判断不出还要看多久。
            Sub = MediaText.RecordSub(record),
            Time = MediaText.Duration(record.DurationSeconds),
            // 进度条按卡片全宽铺满（core continue_card_width = 300）：以前写死
            // 248 是旧卡宽，导致进度条永远只到 83% 就停，和 mac / Android 不一致。
            BarWidth = Math.Max(0, 300 * progress),
            PosterPath = record.PosterPath,
            BackdropPath = record.BackdropPath,
            Initial = Palette.InitialOf(title),
        };
        card.UseGradient(record.ItemId + title);
        return card;
    }

    private sealed record CustomFilterChip(FilterDefinitionDto Definition, string Value);

    private sealed class GenreChip
    {
        public GenreChip(string id, string title, bool active)
        {
            Id = id;
            Title = title;
            Active = active;
        }

        public string Id { get; }

        public string Title { get; }

        public bool Active { get; }
    }

    private sealed class LibraryChip
    {
        public LibraryChip(string id, string title, bool active)
        {
            Id = id;
            Title = title;
            Active = active;
        }

        public string Id { get; }

        public string Title { get; }

        public bool Active { get; set; }
    }

    private sealed class ItemCard : CardVisual
    {
        public string Id { get; init; } = "";
        public string Kind { get; init; } = "";
        public string Title { get; init; } = "";
        public string Sub { get; init; } = "";
        public string Badge { get; init; } = "";
        public string Initial { get; init; } = "";
        public string? PosterPath { get; init; }

        /// <summary>分辨率角标本该不该显示（「显示分辨率」设置开 + 有条目分辨率）；
        /// 已看时让位给「已看」角标，由 <see cref="BadgeVisibility"/> 汇总。</summary>
        public Visibility ResolutionVisibility { get; init; } = Visibility.Collapsed;

        private bool _watched;

        /// <summary>已看状态。右键「标记为已观看」成功后就地置位（基类
        /// INotifyPropertyChanged）：「已看」角标出现、分辨率角标隐藏，不重拉列表。</summary>
        public bool IsWatched
        {
            get => _watched;
            set
            {
                if (_watched == value)
                {
                    return;
                }

                _watched = value;
                Raise(nameof(IsWatched));
                Raise(nameof(WatchedVisibility));
                Raise(nameof(BadgeVisibility));
            }
        }

        /// <summary>「已看」角标可见性：随 IsWatched 联动。</summary>
        public Visibility WatchedVisibility => _watched ? Visibility.Visible : Visibility.Collapsed;

        /// <summary>分辨率角标可见性：未看 且 设置开 且 有分辨率才显示；
        /// 已看时收起——右上角同一时刻只显示一个角标。</summary>
        public Visibility BadgeVisibility => _watched ? Visibility.Collapsed : ResolutionVisibility;

        public bool IsPlayable => MediaText.IsPlayable(Kind);
    }

    private sealed class RecordCard : CardVisual
    {
        /// <summary>248×140 横卡：v3 图居中 + 模糊铺底（同 mac ContinueCard）。</summary>
        protected override double? AmbientAspect => 248.0 / 140;

        public string ItemId { get; init; } = "";
        public string Title { get; init; } = "";
        public string Sub { get; init; } = "";
        public string Time { get; init; } = "";
        public string Initial { get; init; } = "";
        public string? PosterPath { get; init; }
        /// <summary>横版剧照：优先用它铺满卡面（mac 同源）。</summary>
        public string? BackdropPath { get; init; }
        public double BarWidth { get; init; }
    }

    /// <summary>「我的媒体」管理面板的一行。</summary>
    private sealed class ManageRowItem
    {
        public string Id { get; init; } = "";
        public string SourceId { get; init; } = "";
        public bool Hidden { get; init; }
        public string Title { get; init; } = "";
        public string Subtitle { get; init; } = "";
        public string Initial { get; init; } = "";
        public Brush Background { get; init; } = Brushes.DimGray;
        public string EyeText { get; init; } = "";
    }

    private sealed class LibraryCardItem : CardVisual
    {
        public string Id { get; init; } = "";
        public string? SourceId { get; init; }
        public string Title { get; init; } = "";
        /// <summary>卡片下方的来源名：只在「全部源」里重名时才有字，空串也占位。</summary>
        public string SourceLabel { get; init; } = "";
        public string Initial { get; init; } = "";

        /// <summary>库自己的封面（Emby 的库图、Plex 的 section art）；空时退回三张海报拼图。</summary>
        public string? PosterPath { get; init; }

        private bool _generated;
        private bool _hasCover;
        // 标题已移到卡片下方：用 Hidden 而不是 Collapsed 保留占位，
        // 异步生成的封面到达时行高不跳（与 Android alpha=0、macOS opacity=0 同口径）。
        public Visibility TitleVisibility => _generated ? Visibility.Hidden : Visibility.Visible;
        // 已拿到单张封面（库封面 / Plex 回退图）后不再叠三张海报，
        // 否则回退图会被拼图盖住。
        public Visibility CollageVisibility => _generated || _hasCover || !string.IsNullOrWhiteSpace(PosterPath)
            ? Visibility.Collapsed : Visibility.Visible;

        public void ApplyGeneratedCover(BitmapSource bitmap)
        {
            ApplyBitmap(bitmap);
            _generated = true;
            _hasCover = true;
            Raise(nameof(TitleVisibility));
            Raise(nameof(CollageVisibility));
        }

        public void ApplyLibraryCover(BitmapSource bitmap)
        {
            ApplyBitmap(bitmap);
            _generated = false;
            _hasCover = true;
            Raise(nameof(TitleVisibility));
            Raise(nameof(CollageVisibility));
        }

        /// <summary>最近入库的三张海报，没凑齐时按实际张数分栏。</summary>
        public ObservableCollection<LibraryArt> Arts { get; } = new();

        public int ArtColumns => Math.Max(1, Arts.Count);

        private Visibility _shuffleVisibility = Visibility.Collapsed;

        /// <summary>设置「媒体库随机播放」开了才显示右下角的随机播放按钮。
        /// 页面 KeepAlive、卡片不重建，设置页改开关后靠这个通知就地刷新。</summary>
        public Visibility ShuffleVisibility
        {
            get => _shuffleVisibility;
            set
            {
                _shuffleVisibility = value;
                Raise(nameof(ShuffleVisibility));
            }
        }
    }

    private sealed class LibraryArt : CardVisual
    {
        public string Initial { get; init; } = "";
        public string? Path { get; init; }
    }

    /// <summary>Hero 轮播的一条。record：补海报时用 `with` 改单个字段。</summary>
    private sealed record HeroItem
    {
        public string Id { get; init; } = "";
        public string Kind { get; init; } = "";
        public string Title { get; init; } = "";
        /// <summary>原名（《Coward》这种）：参考图版式里副标题位置显示。</summary>
        public string? OriginalTitle { get; init; }
        public string Meta { get; init; } = "";
        public string Overview { get; init; } = "";
        public List<string> Chips { get; init; } = new();
        /// <summary>评分（0 = 没有）：hero 徽章行单独显示，不再写进 Meta。</summary>
        public double Rating { get; init; }
        /// <summary>海报：没有横版图时当虚化底图用。</summary>
        public string? PosterPath { get; init; }
        /// <summary>横幅氛围底用的横版图；没有就渲染时回退到海报虚化。</summary>
        public string? BackdropPath { get; init; }
    }

    private sealed class HeroDot
    {
        public HeroDot(bool active) => Fill =
            (Application.Current?.TryFindResource(active ? "DotActiveBrush" : "DotIdleBrush") as Brush)
            ?? Brushes.Gray;

        public Brush Fill { get; }
    }

    private sealed class HomeSnapshot
    {
        public string SourceId { get; set; } = "";
        public List<LibrarySnapshot> Pages { get; set; } = new();
        public List<MediaDetailDto> Heroes { get; set; } = new();
        public List<PlayRecordDto> Records { get; set; } = new();
        public long SavedAt { get; set; }

        /// <summary>
        /// Hero 字段语义的版本。改 Hero 的存法就要 +1，旧快照直接丢：
        /// 2（2026-12-01）posterPath 只存海报（以前存的是横版图）；
        /// 3（2026-12-01）详情补齐改成合并，之前写下的快照里海报可能已被弄丢。
        /// </summary>
        public int HeroFormat { get; set; }
        public const int HeroFormatCurrent = 3;
    }

    private sealed class LibrarySnapshot
    {
        public MediaLibraryDto Library { get; set; } = null!;
        public List<MediaItemDto> Items { get; set; } = new();
        /// <summary>核心给的可展示总数；未知（负数 / 占位）为 null，不画成 0。</summary>
        public int? Total { get; set; }
    }

    /// <summary>栏目「更多」的分派结果：构建栏目时确定，点击时不再猜类型。</summary>
    private sealed record SectionMoreAction(
        string Id, bool IsLibrary, string? Title = null, string? SourceId = null);

    private sealed class LibrarySection
    {
        public string Id { get; init; } = "";
        public string Title { get; init; } = "";
        public SectionMoreAction? MoreAction { get; init; }
        public Visibility MoreVisibility => MoreAction is null
            ? Visibility.Collapsed
            : Visibility.Visible;
        public string CountLabel { get; init; } = "";
        public ObservableCollection<ItemCard> Items { get; init; } = new();
    }
}
