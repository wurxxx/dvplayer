using System.IO;
using System.Net.Http;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Threading;
using DvPlayer.Dialogs;
using DvPlayer.Player;
using DvPlayer.Services;

namespace DvPlayer.Views;

/// <summary>播放页右侧「选集」里的一集。</summary>
/// <param name="Season">季号；弹幕按季匹配用。</param>
/// <param name="Number">季内集号。</param>
/// <param name="Absolute">整部剧里的第几集（连续编号的作品用；不知道就是 null）。</param>
/// <param name="Watched">服务器标记已看（Emby / 飞牛 watched 透传）；选集列表画「已看」角标，和详情页同一条口径。</param>
public sealed record PlayEpisode(
    string Id,
    string Badge,
    string Meta,
    string? PosterPath,
    string? Title = null,
    int? Season = null,
    int? Number = null,
    int? Absolute = null,
    bool Watched = false)
{
    internal string? NextItemId { get; init; }
}

/// <summary>弹幕匹配要的「剧名 + 季 + 集」：选集里没有时从媒体库补出来。</summary>
public sealed record DanmakuTarget(
    string? Series,
    int? Season,
    int? Episode,
    int? Absolute);

/// <summary>
/// 播放窗口：逐像素透明的浮层控制条，视频在下层的
/// <see cref="PlayerSurfaceWindow"/> 里。
///
/// 为什么要分两个窗口：WPF 的 <see cref="MpvHost"/> 是 HwndHost，原生子窗口
/// 永远压在同一个窗口的 WPF 内容上面，控制条画在自己窗口里根本看不见
/// （airspace）。所以视频沉底，这个窗口只画浮层，两者保持同一矩形。
///
/// 单击画面切换控件显隐、1 秒内双击暂停 / 播放、滚轮调音量都在这一层处理，
/// 键盘焦点也在这里。
/// </summary>
public partial class PlayWindow : Window
{
    /// <summary>每隔几秒回写一次进度。</summary>
    private const int ReportEverySeconds = 10;

    private double? _startSeconds;
    /// <summary>上报地板：服务端续播点只增不减，从头看 / 回退不洗掉大位置。</summary>
    private readonly PlaybackReportFloor _reportFloor = new();
    private readonly IMpvEngine _mpv = MpvBackend.Create();

    private readonly DispatcherTimer _ticker = new() { Interval = TimeSpan.FromSeconds(1) };
    private readonly DispatcherTimer _hideTimer = new() { Interval = TimeSpan.FromSeconds(3) };
    /// <summary>音量落盘去抖：拖动时不要每帧写配置。</summary>
    private readonly DispatcherTimer _volumeSaveTimer =
        new() { Interval = TimeSpan.FromMilliseconds(500) };

    /// <summary>字幕字号 / 位置落盘去抖：拖滑块时不要每帧写配置。</summary>
    private readonly DispatcherTimer _subtitleStyleSaveTimer =
        new() { Interval = TimeSpan.FromMilliseconds(500) };

    /// <summary>字幕样式面板的滑杆正在按设置回填：别把回填当成用户改动。</summary>
    private bool _subtitleStyleSyncing = true;

    /// <summary>弹幕区域滑杆正在按设置回填：别把回填当成用户改动。</summary>
    private bool _danmakuPanelSyncing;

    /// <summary>
    /// 弹幕面板的 XAML 已加载完。加载期间给 Slider 设 Minimum 会把 Value
    /// 从 0 夹到 Minimum 并触发 ValueChanged，那时后面的控件字段还是 null，
    /// 处理函数必须直接返回，否则播放窗构造阶段就空引用。
    /// </summary>
    private bool _danmakuPanelReady;

    /// <summary>弹幕区域落盘去抖：拖滑块时不要每帧写配置。</summary>
    private readonly DispatcherTimer _danmakuAreaSaveTimer =
        new() { Interval = TimeSpan.FromMilliseconds(300) };

    /// <summary>
    /// 拖窗口时别指望鼠标事件：窗口会跟着鼠标跑，跨窗口的移动/抬起容易丢。
    /// 改成每 15ms 直接读光标和左键状态，拖动和改大小都稳。
    /// </summary>
    private readonly DispatcherTimer _dragTimer = new() { Interval = TimeSpan.FromMilliseconds(15) };

    private readonly List<PlayEpisode> _playlist;
    private bool _continuedToNewItem;
    private string? _seriesTitle;

    private IntPtr _hwnd;
    private bool _started;
    private bool _closed;
    /// <summary>淡出交还在跑：第一次关窗被拦下去播淡出，淡出期间再关直接真关。</summary>
    private bool _closeFadeRunning;
    /// <summary>退出旁路：应用整体退出时关播放窗不走淡出（见 ForceCloseAllForExit）。</summary>
    private static bool _bypassCloseFade;
    /// <summary>关窗信号：详情页等它完成再刷新，否则刷新发生在起播那一刻。</summary>
    private readonly TaskCompletionSource _closedSignal =
        new(TaskCreationOptions.RunContinuationsAsynchronously);
    /// <summary>切集的代次：后点的那一次赢，先发出的慢请求回来时直接丢弃。</summary>
    private int _switchSeq;
    /// <summary>错误面板点「重试」正在跑：别连点重复解析 / 重复起 mpv。</summary>
    private bool _retrying;
    private IMpvControl? _ipc;
    private int _session;

    private string _itemId;
    private PlaySourceDto _current;

    /// <summary>蓝光原盘：进度存本地、不查媒体信息、不拼选集，mpv 要带 --bluray-device。</summary>
    private readonly bool _isLocalDisc;
    private readonly string? _discIsoPath;
    /// <summary>原盘的标题表：右侧「选集」面板里逐个标题切换。</summary>
    private readonly IReadOnlyList<BluRayTitle> _discTitles;
    private readonly string? _discDisplayName;

    /// <summary>从媒体库点开的本地原盘：条目在核心里，进度要回写核心。</summary>
    private readonly string? _coreItemId;

    /// <summary>
    /// 这次起的是盘内菜单（`bd://` + `--disc-menu`）：键鼠要转发给 mpv 的
    /// `discnav`，播放页自己的快捷键（空格 / 方向键 / 回车）先让路。
    /// 菜单点完按钮，mpv 自己切到正片，`disc-menu-active` 变 false 后恢复。
    /// </summary>
    private bool _discMenu;
    private bool _discMenuKeyForward;

    /// <summary>
    /// 这次播的是 DVD 镜像（`dvdnav://` + `--dvd-device`）：盘自己的 DVD 菜单，
    /// 键鼠转发 / 控件收放和蓝光一致；没有 mpls 标题可绑定，菜单收起后不换条目 id。
    /// </summary>
    private bool _dvdNav;

    private MediaInfoDto? _mediaInfo;
    /// <summary>媒体信息请求已经结束（成功与否），字幕自动选择不用再等它。</summary>
    private bool _mediaInfoLoaded;
    /// <summary>已经记录过的选中字幕，避免每次 track-list 都刷一行日志。</summary>
    private int _loggedSubtitle = -1;
    private readonly List<MpvTrack> _audioTracks = new();
    private readonly List<MpvTrack> _subtitleTracks = new();
    /// <summary>辅字幕（双语）的轨道 id：-1 = 关。占 mpv 的 `secondary-sid`。</summary>
    private int _secondarySubtitleId = -1;
    /// <summary>主字幕轨道 id：-1 = 关。mpv 的 `track.Selected` 在切换后不会立刻刷新，本地记一份。</summary>
    private int _primarySubtitleId = -1;
    /// <summary>音轨 / 字幕各自套用一次。字幕轨常常比音轨晚到，不能合并成一个标志。</summary>
    private bool _audioPrefsApplied;
    private bool _subtitlePrefsApplied;
    /// <summary>辅字幕在主字幕定下后恢复一次；轨道还没齐时可以等下一次 track-list。</summary>
    private bool _secondaryPrefsApplied;
    /// <summary>播放页改字幕样式：去抖后写「按影片覆盖」，同时记住属于哪一部。</summary>
    private TrackPrefs.TrackSubtitleStyle? _pendingSubtitleStyle;
    private string? _subtitleStyleItemId;

    /// <summary>当前文件同目录的外挂字幕；按路径给 mpv 轨道补语言 / 标题。</summary>
    private List<SidecarSubtitle> _sidecars = new();
    /// <summary>这一份文件的外挂字幕已经 sub-add 过。</summary>
    private bool _sidecarsAdded;
    /// <summary>上一次记进日志的外挂轨道签名，避免每次 track-list 都刷一行。</summary>
    private string _loggedSidecars = "";
    /// <summary>服务端（Emby / Jellyfin）给的外挂字幕：下载回本地再交给 mpv。</summary>
    private List<SubtitleTrackDto> _serverSubs = new();
    /// <summary>还有几张服务端字幕没下载完。</summary>
    private int _pendingServerSubs;
    /// <summary>换集 / 重试时丢掉上一轮的字幕下载回调。</summary>
    private int _serverSubToken;
    /// <summary>mpv 的 path 事件已经到过（文件已加载，可以 sub-add）。</summary>
    private bool _pathSeen;

    private double _position;
    private double _duration;
    /// <summary>demuxer 缓存到的位置（秒）；没有缓存信息时等于当前位置。</summary>
    private double _bufferedPosition;
    /// <summary>当前文件的章节快照（mpv chapter-list）；空 = 无章节，章节按钮藏起来。</summary>
    private List<ChapterMark> _chapters = new();

    /// <summary>
    /// 章节列表的行模型；章节面板打开时才构建（null = 面板没开过）。
    /// 播放位置变化时 <see cref="UpdateChapterSelection"/> 刷高亮。
    /// </summary>
    private List<ChapterRow>? _chapterRows;

    /// <summary>mpv 报的 DV profile（0 = 不是 DV）与输出传递函数（pq / hlg / bt.1886）。</summary>
    private int _dvProfile;
    /// <summary>P7 的增强层类型："fel" / "mel"；还没探到就只标 DV P7。</summary>
    private string? _dvElType;
    private bool _doviProbeStarted;
    /// <summary>按条目缓存 FEL / MEL：切回来不再重复读码流。</summary>
    private static readonly Dictionary<string, string> DoviCache = new();
    private string _transfer = "";
    /// <summary>mpv 报的视频编码；原盘没有服务端媒体信息，chips 靠它。</summary>
    private string _videoCodec = "";
    private double _videoFps;
    private double _videoBitrate;

    // —— 音频输出 / HDR 直通 ——
    private List<(string Name, string Description)> _audioDevices = new();
    private string _audioDevice = "";
    private bool _audioPassthrough;
    private bool _hdrPassthrough;
    /// <summary>HDR → SDR 的亮度参考（nits）；0 = 自动（跟随系统）。</summary>
    private int _hdrPeakNits;

    /// <summary>本次起播的续播点与起播时刻：用来认出「一开就播完」的假片尾。</summary>
    private double _launchStart;
    /// <summary>首帧判定基准：起播点；片头跳过后改到跳到的位置。</summary>
    private double _openingBase;
    private DateTime _launchAt = DateTime.UtcNow;
    private bool _seeking;
    private bool _volumeDragging;
    private bool _paused;
    /// <summary>当前是否已阻止关屏 / 睡眠。只在状态变化时操作系统 API。</summary>
    private bool _sleepBlocked;
    private bool _eof;
    /// 早 EOF 自动重载次数（CDN 截断兜底；每轮加载只重试一次）。
    private int _earlyEofRetries;
    private int _sinceReport;
    private bool _chromeVisible = true;

    /// <summary>
    /// 控制条整体（全量显示 / 隐藏）的透明度目标：0 / 1。
    ///
    /// 鼠标在画面上移动会不停叫 <see cref="ShowChrome"/>：目标没变时不能再起一次
    /// 180ms 淡入，否则缓动曲线被反复拉回起点，看起来一顿一顿（尤其是淡入）。
    /// </summary>
    private double _chromeTargetOpacity = 1;

    /// <summary>
    /// 三个分区各自（Top / Right / Bottom）的透明度目标。隐藏状态下鼠标移动到某区时，
    /// 只有该区目标变 1；全量显示 / 隐藏时三个一起变。
    /// </summary>
    private readonly double[] _partTargetOpacity = { 1, 1, 1 };

    /// <summary>隐藏状态下当前被鼠标位置唤出的分区（None = 鼠标在空白区）。</summary>
    private ChromePart _chromeHoverParts;

    /// <summary>自检用：淡入 / 淡出真正起了几次、被去重跳过几次。</summary>
    private int _chromeFadeStarts;
    private int _chromeFadeSkips;

    /// <summary>自检用：右侧面板的尺寸重排在跟下一帧，一次勾选只排一次。</summary>
    private bool _sidePanelLayoutQueued;

    /// <summary>浮层按钮自己的 ToolTip 实例：控制条隐藏时要主动关掉，Popup 不跟 Opacity 走。</summary>
    private readonly List<ToolTip> _chromeToolTips = new();

    /// <summary>首帧已经到了：控制条这时才允许出现。打开 / 切集期间黑底盖着。</summary>
    private bool _ready;

    /// <summary>
    /// 起播时 mpv 是暂停的（`--pause=yes`），等首帧到了再放开：
    /// 音频比首帧早约 0.5 秒，直接播就成了「声音先出、画面晚一秒」。
    /// </summary>
    private static readonly bool PauseUntilFirstFrame =
        Environment.GetEnvironmentVariable("DVPLAYER_MPV_HEADLESS") != "1";

    /// <summary>这一轮起播的暂停还没放开（首帧 / 超时 / 用户操作三选一）。</summary>
    private bool _openingPaused;
    private DispatcherTimer? _openingGate;

    /// <summary>
    /// IPC 还没连上时就请求过放开起播暂停（命令发不出去）。连上后只在这种
    /// 情况下补发；正常起播仍等 vo-configured / 首帧，别让声音抢在画面前面。
    /// </summary>
    private bool _openingReleasePending;

    /// <summary>
    /// 巡检用：假装首帧一直没来（`DVPLAYER_OPENING_HOLD=1`）。
    /// 慢网络挡不了，靠这个验证遮罩会一直不透明。
    /// </summary>
    private static readonly bool OpeningHold =
        Environment.GetEnvironmentVariable("DVPLAYER_OPENING_HOLD") == "1";

    /// <summary>巡检用：出画后强制显示「正在缓冲…」状态（`DVPLAYER_BUFFERING_HOLD=1`）。</summary>
    private static readonly bool BufferingHold =
        Environment.GetEnvironmentVariable("DVPLAYER_BUFFERING_HOLD") == "1";

    /// <summary>mpv 在等缓存（`paused-for-cache`）。出画后在播放窗中间显示一个小状态。</summary>
    private bool _buffering;
    private CancellationTokenSource? _bufferingCts;
    private bool _hardwareDecode = true;
    private bool _muted;
    private double _speed = 1;

    // —— 画面比例 / 定时关闭 / 片头片尾 / 弹幕 / 在线字幕 ——
    private PlayerAspect _aspect = PlayerAspect.Fit;
    private bool _compactChrome;

    /// <summary>最近一次 mpv 报的缓存 / 下载速度（MB/s），窄窗切回宽窗时按它恢复显示。</summary>
    private double _cacheSpeed;
    private double _videoAspect;
    private int _videoWidth;
    private int _videoHeight;
    private bool _fitApplied;
    private double _fittedAspect;
    private SkipMarker _markers = new();
    private string _markerKey = "";
    private DateTime? _sleepDeadline;
    private bool _sleepAtEof;
    private double? _pendingIntroSkip;
    /// <summary>弹幕显示状态唯一来源：覆盖层属性由它投影，窗口不再另存排版副本。</summary>
    private readonly DanmakuDisplayState _danmakuDisplay = new();
    /// <summary>弹幕覆盖层的位置采样（位置 + 墙钟锚点）。</summary>
    private DanmakuPositionSample _danmakuSample = new(0, 0, false, 1);
    /// <summary>进度条 / 进度文本节流：mpv 位置约 24Hz，文本按秒变、进度条 10Hz 足够。</summary>
    private const double SeekBarsIntervalMs = 100;
    private double _lastSeekBarsAtMs = double.NegativeInfinity;
    private int _lastPositionTextSecond = -1;
    private int _danmakuCount;
    /// <summary>本集运行时开关：只影响这次播放，不写设置页总开关。</summary>
    private bool _danmakuEnabled = true;
    /// <summary>弹幕设置（总开关 / 显示 / 源 / 关键词）：设置页与播放页面板共用一份。</summary>
    private DanmakuSettings _danmakuSettings = new();
    /// <summary>实际是否显示 = 设置页总开关 &amp;&amp; 本集开关。</summary>
    private bool DanmakuOn => _danmakuSettings.IsVisible(_danmakuEnabled);
    /// <summary>加载状态 / 失败原因，面板里显示。</summary>
    private string? _danmakuStatus;
    /// <summary>这份弹幕是不是本地导入的（导入后改设置只重排，不重新联网覆盖）。</summary>
    private bool _danmakuImported;
    private CancellationTokenSource? _danmakuSearchCts;
    /// <summary>播放地址里已知的时长（秒）：判断「短视频不自动加载」。</summary>
    private double _sourceDurationSeconds;

    /// <summary>
    /// 写回弹幕设置：改显示项只重排；换源 / 换简繁会清掉旧弹幕重新联网。
    /// 设置页与播放页面板都走这里（设置页只调 <see cref="ApplyDanmakuSettings"/>）。
    /// </summary>
    public void UpdateDanmakuSettings(DanmakuSettings next, bool debounceSave = false)
    {
        var normalized = next.Normalized();
        var old = _danmakuSettings;
        _danmakuSettings = normalized;
        var appSettings = AppServices.Instance.Settings;
        appSettings.Danmaku = normalized;
        SaveDanmakuSettings(debounceSave);
        RefreshDanmakuPanel();

        if (old.Enabled != normalized.Enabled)
        {
            ApplyDanmakuMasterState();
            return;
        }

        // 换源 / 换简繁：已经拿到的弹幕是按旧参数取的，作废重取。
        // 本集开关关着时也要清缓存，否则重新打开会拿旧源的弹幕重排。
        if (old.ActiveSourceUrl != normalized.ActiveSourceUrl || old.Convert != normalized.Convert)
        {
            _danmakuCommentsCache.Clear();
            _danmakuEpisodeId = 0;
            _danmakuImported = false;
            if (DanmakuOn)
            {
                _ = LoadDanmakuAsync(manual: true);
            }

            return;
        }

        if (!DanmakuOn)
        {
            return;
        }

        ScheduleDanmakuReload();
    }

    private void PersistDanmakuSettings()
    {
        var settings = AppServices.Instance.Settings;
        settings.Danmaku = _danmakuSettings;
        settings.Save();
    }

    /// <summary>收起面板时用；状态为 null 时清空提示。</summary>
    private void SetDanmakuStatus(string? text)
    {
        _danmakuStatus = text;
        if (_danmakuPanelReady && DanmakuStatusText is not null)
        {
            DanmakuStatusText.Text = text ?? "";
        }
    }
    // —— Trakt 观看记录 ——
    private readonly bool _traktEnabled;
    /// <summary>剧名对应的首播年份（详情页带下来），同名重拍版靠它区分。</summary>
    private int? _seriesYear;
    /// <summary>整部片 / 整部剧的 TMDB、IMDb id：Trakt 用 id 精确匹配，不受译名影响。</summary>
    private string? _seriesTmdbId;
    private string? _seriesImdbId;
    /// idle / playing / paused / stopped
    private string _traktState = "idle";
    private TraktMatch? _traktMatch;
    /// <summary>串行发送：start / pause / stop 必须按顺序到达 Trakt。</summary>
    private readonly object _traktLock = new();
    private Task _traktChain = Task.CompletedTask;
    /// <summary>库页 / 继续观看直接起播时详情页没带年份 / id，这里补一次并记住。</summary>
    private readonly object _traktMetaLock = new();
    private Task<TraktMeta?>? _traktMetaTask;
    private CancellationTokenSource? _danmakuCts;
    private bool _danmakuNoticeShown;

    /// <summary>
    /// 最近解析过的弹幕，按 episodeId 缓存：改区域时只重生成 ASS，不再联网拉全量。
    /// 最多留几集，免得连续切集一直堆内存。
    /// </summary>
    private const int DanmakuCacheLimit = 8;
    private readonly Dictionary<int, List<DanmakuComment>> _danmakuCommentsCache = new();
    private int _danmakuEpisodeId;
    /// <summary>这一次是按「剧名 + 季 + 集」匹配的（而不是按剧场版）：选集晚到时据此重试一次。</summary>
    private bool _danmakuByEpisode;
    /// <summary>区域重载：ASS 生成 / 写盘在线程池，写完回 UI 线程换轨。</summary>
    private CancellationTokenSource? _danmakuReloadCts;
    /// <summary>拖区域滑杆时去抖：停手约 350ms 才重建一次 ASS。</summary>
    private readonly DispatcherTimer _danmakuReloadTimer =
        new() { Interval = TimeSpan.FromMilliseconds(350) };
    private readonly List<SubtitleResult> _subtitleResults = new();
    private bool _subtitleSearching;
    private CancellationTokenSource? _subtitleCts;

    /// <summary>视频层，跟这个窗口保持同一矩形。</summary>
    private PlayerSurfaceWindow? _surface;

    /// <summary>画中画的浮层窗口（置顶 / 关闭按钮 + 拖动），跟着视频层的矩形走。</summary>
    private PipOverlayWindow? _pipOverlay;
    /// <summary>画中画开着：视频层在屏幕角落，主窗是黑底控制壳。</summary>
    private bool _pipOpen;

    /// <summary>任务栏的 ITaskbarList2：全屏时告诉系统让任务栏让位。</summary>
    private ITaskbarList2? _taskbar;

    private bool _fullscreen;
    /// <summary>播放窗置顶（右上角图钉），跨会话保留在设置里。</summary>
    private bool _alwaysOnTop;
    private bool _maximized;
    private Rect _windowedBounds;
    private Rect _maximizedFrom;
    private Window? _mainWindow;
    private bool _windowPlaced;

    private Point _pressPoint;
    private bool _pressInTopBar;
    private bool _dragMoved;

    /// <summary>手动拖动 / 改大小的状态（分层窗口用不了系统的非客户区行为）。</summary>
    private DragKind _drag = DragKind.None;
    private Point _dragOrigin;
    private Rect _dragBounds;
    private const double TopBarHeight = 48;

    /// <summary>隐藏后分区唤出的触发区：顶部 / 底部各留一点容差，右侧按中间带宽度。</summary>
    private const double ChromeHoverTopSlop = 16;
    private const double ChromeHoverBottomSlop = 16;
    private const double ChromeHoverRightWidth = 96;

    /// <summary>
    /// 壳控件分组：隐藏后鼠标移动到对应区域只唤出该组。
    /// 顶部 = 渐变 + 片名 / 状态 + 窗口按钮，右侧 = 截图 / 选集，底部 = 控制条。
    /// </summary>
    [Flags]
    private enum ChromePart
    {
        None = 0,
        Top = 1,
        Right = 2,
        Bottom = 4,
        All = Top | Right | Bottom,
    }

    private enum DragKind
    {
        None,
        Move,
        Left,
        Right,
        Top,
        Bottom,
        TopLeft,
        TopRight,
        BottomLeft,
        BottomRight,
    }

    /// <summary>
    /// 画面点击判定：1 秒内第二下才算「双击」（暂停 / 播放），单击切换控件显隐。
    /// 系统双击间隔默认 500ms，比产品要的窄，所以自己记时间戳，不用 ClickCount。
    /// </summary>
    private const int SurfaceDoubleClickMs = 1000;
    private long _lastSurfaceClickTick;
    private Point _lastSurfaceClickPoint;

    /// <summary>
    /// 单击隐藏控件的延迟执行时长：单击后先等双击窗口过期再收控件，期间来了
    /// 第二下就算双击（播放 / 暂停），取消这次隐藏——单击不能抢在双击前面，
    /// 否则「慢双击」会先收控件再暂停。必须大于 <see cref="SurfaceDoubleClickMs"/>。
    /// </summary>
    private const int SurfaceChromeHideDelayMs = SurfaceDoubleClickMs + 150;
    private DispatcherTimer? _chromeHideGate;

    /// <summary>
    /// 控件是单击藏起来的（区别于闲置到点自动隐藏）：藏起后鼠标移动只在
    /// 顶部 / 右侧 / 底部触发区里分区唤出对应控件，不再整屏唤出；下一次点击画面 /
    /// 按键才恢复全量显示。
    /// </summary>
    private bool _chromeSleeping;

    public PlayWindow(
        PlaySourceDto source,
        double? startSeconds = null,
        List<PlayEpisode>? playlist = null,
        string? seriesTitle = null,
        bool localDisc = false,
        string? discIsoPath = null,
        string? coreItemId = null,
        IReadOnlyList<BluRayTitle>? discTitles = null,
        string? discDisplayName = null,
        int? seriesYear = null,
        string? seriesTmdbId = null,
        string? seriesImdbId = null)
    {
        _current = source;
        _startSeconds = startSeconds;
        _playlist = playlist ?? new List<PlayEpisode>();
        _seriesTitle = seriesTitle;
        _seriesYear = seriesYear;
        _seriesTmdbId = CleanId(seriesTmdbId);
        _seriesImdbId = CleanId(seriesImdbId);
        _itemId = source.ItemId;
        _isLocalDisc = localDisc;
        _discIsoPath = discIsoPath;
        _coreItemId = coreItemId;
        _discTitles = discTitles ?? Array.Empty<BluRayTitle>();
        _discDisplayName = discDisplayName;

        var settings = AppServices.Instance.Settings;
        _aspect = PlayerAspectExtensions.Parse(settings.VideoAspect);
        _danmakuSettings = settings.EffectiveDanmaku;
        _danmakuEnabled = true;
        _sourceDurationSeconds = source.DurationSeconds;
        _traktEnabled = settings.TraktEnabled ?? true;
        _audioPassthrough = settings.AudioPassthrough;
        _hdrPassthrough = settings.HdrPassthrough;
        _hdrPeakNits = settings.HdrPeakNits;
        _audioDevice = settings.AudioDevice ?? "";
        _alwaysOnTop = settings.AlwaysOnTop;
        ResetMarkerKey();

        InitializeComponent();
        _danmakuPanelReady = true;
        // 覆盖层渲染只认自己的 Plan 属性：显示状态一变就同步投影并踢一帧重画。
        _danmakuDisplay.Changed += SyncDanmakuOverlay;

        // 播放窗固定深色，但强调色跟设置走：按深色那套把当前主题色派生到本地资源。
        ThemeService.ApplyAccentTo(Resources);
        ThemeService.Changed += OnThemeAccentChanged;

        ApplySourceToUi(source);
        SyncDanmakuButton();
        // 浮层按钮的提示换成可关闭的实例：控制条隐藏时它们不能留在 Popup 层。
        InstallChromeToolTips();
        SyncSubtitleStylePanel();
        DurationText.Text = Format(source.DurationSeconds);

        // 起播音量：默认 60%，用上次在播放窗 / 设置里调过的值。
        Volume.Value = Math.Clamp(settings.PlaybackVolume, 0, 100);

        _surface = new PlayerSurfaceWindow();
        _surface.Host.HostReady += OnHostReady;
        // 视频窗在前台时按键发给它，转发到浮层按同一套快捷键处理。
        _surface.KeyEvent += (_, e) => OnKeyDown(this, e);
        Loaded += OnLoaded;
        Closing += OnClosing;
        Activated += OnPlayWindowActivated;
        // 详情页要等播放窗口真的关掉再刷新（见 SeriesPage.RefreshAfterPlaybackAsync）。
        Closed += (_, _) =>
        {
            // 关窗前把还没到落盘时刻的样式 / 弹幕区域改动补上。
            SaveSubtitleStyle();
            if (_danmakuAreaSaveTimer.IsEnabled)
            {
                _danmakuAreaSaveTimer.Stop();
                AppServices.Instance.Settings.Save();
            }
            ThemeService.Changed -= OnThemeAccentChanged;
            NextEpisodePrefetch.Clear();
            _closedSignal.TrySetResult();
        };

        // 进度条 / 音量条的点按只能挂在根节点上：点在滑块的模板 Border 上时，
        // 挂在 Slider 自己身上的预览事件收不到（MouseLeftButtonDown 是按元素重抛的）。
        Root.PreviewMouseDown += OnSliderPreviewMouseDown;
        Root.PreviewMouseMove += OnSliderPreviewMouseMove;
        Root.PreviewMouseUp += OnSliderPreviewMouseUp;
        // 鼠标捕获被系统抢走（Alt+Tab / 弹窗）时收不到 MouseUp：
        // 按「松手」收尾，否则 _seeking / _volumeDragging 一直为 true，
        // 控制条永远不自动隐藏、进度条也不再跟播放走。
        Root.AddHandler(
            Mouse.LostMouseCaptureEvent,
            new MouseEventHandler(OnSliderLostCapture),
            handledEventsToo: true);
        // 拇指直接拖动（不经过 Preview 点按）时进度条 / 时间文本也要跟手：
        // 旧实现靠 24Hz time-pos 回调顺手 UpdateSeekBars，节流后不能依赖它。
        Seek.ValueChanged += OnSeekValueChanged;

        // 进度条悬停预览：只跟鼠标在 18px 轨道上的位置；点按 / 拖动仍走上面那套。
        SeekHost.MouseMove += OnSeekHoverMove;
        SeekHost.MouseLeave += OnSeekHoverLeave;
        SeekHost.SizeChanged += OnSeekHoverSizeChanged;

        _ticker.Tick += OnTick;
        _hideTimer.Tick += OnHideTick;
        _volumeSaveTimer.Tick += OnVolumeSaveTick;
        _subtitleStyleSaveTimer.Tick += OnSubtitleStyleSaveTick;
        _danmakuAreaSaveTimer.Tick += OnDanmakuAreaSaveTick;
        _danmakuReloadTimer.Tick += OnDanmakuReloadTick;
        _dragTimer.Tick += OnDragTick;
        _ticker.Start();
        ResetHideTimer();

        RenderPlaylist();
        ShowOpeningCover();
    }

    /// <summary>命令行参数：`--flag value`。</summary>
    private static string? ArgAfter(string flag)
    {
        var args = Environment.GetCommandLineArgs();
        var index = Array.IndexOf(args, flag);
        return index >= 0 && index + 1 < args.Length ? args[index + 1] : null;
    }

    /// <summary>开窗闸门：同一时刻只允许一次。</summary>
    private static int _openGate;

    /// <summary>上一次开窗成功的时刻，用来吞掉连点里的后几下。</summary>
    private static DateTime _lastOpenAt = DateTime.MinValue;

    /// <summary>
    /// 打开播放窗口。窗口先出来（播放器壳 + 加载胶囊），再去解析播放源：
    /// 取地址慢的时候用户也能马上看到「进了播放页、正在加载」，不会以为没点上而连点开出一堆播放器。
    /// 失败时黑底上显示原因，不抛异常。
    /// </summary>
    /// <param name="startSeconds">null = 按服务器给的续播点（受「从上次位置继续」开关门控）；
    /// 0 = 重头看；&gt;0 = 显式起播点（「继续观看」类续播入口传记录位置，不受开关门控）。</param>
    /// <param name="playlist">剧集的选集列表；电影传 null（可以之后再补）。</param>
    /// <param name="hintTitle">播放源还没解析出来时，加载页先显示的名字。</param>
    public static async Task<PlayWindow?> OpenAsync(
        Window? owner,
        string itemId,
        double? startSeconds = null,
        List<PlayEpisode>? playlist = null,
        string? seriesTitle = null,
        int? seriesYear = null,
        string? hintTitle = null,
        bool silentFailure = false,
        string? seriesTmdbId = null,
        string? seriesImdbId = null)
    {
        // 连点保护：正在开的时候只接一次；刚开完的 800ms 也当连点。
        if (Interlocked.CompareExchange(ref _openGate, 1, 0) != 0 ||
            DateTime.UtcNow - _lastOpenAt < TimeSpan.FromMilliseconds(800))
        {
            Trace.Write($"play open ignored item={itemId}");
            return null;
        }

        var clock = System.Diagnostics.Stopwatch.StartNew();
        Trace.Write($"play open start item={itemId}");

        PlayWindow? window = null;
        var shown = false;
        try
        {
            window = new PlayWindow(Placeholder(itemId), startSeconds, playlist, seriesTitle,
                seriesYear: seriesYear, seriesTmdbId: seriesTmdbId,
                seriesImdbId: seriesImdbId);
            window._started = true; // 还是占位源，OnLoaded 先别启 mpv

            var hint = hintTitle ?? window.DisplayTitle(window._current);
            if (IsRealTitle(hint))
            {
                window.TopTitle.Text = hint;
            }

            // 淡入：浮层是透明窗口，硬出现会像一块悬空的控制条。
            // 要在 AttachSurface 之前置 0：那里会先把浮层 Show 出来摆位置。
            // 转场关闭（自检运行 / 系统动画效果关闭）时直接显示，不淡入。
            var animate = PageTransitions.AnimationsEnabled;
            if (animate)
            {
                window.Opacity = 0;
            }
            window.AttachSurface(owner);
            window.Show();
            shown = true;
            if (animate)
            {
                window.BeginAnimation(OpacityProperty, new DoubleAnimation(
                    1, TimeSpan.FromMilliseconds(PageTransitions.DurationMs))
                {
                    EasingFunction = new QuadraticEase { EasingMode = EasingMode.EaseOut },
                });
            }
            Trace.Write($"play open shown item={itemId} ms={clock.ElapsedMilliseconds}");

            // 截图巡检：`--play-opening-shot <png>` 在窗口刚出现、还没出画时从桌面抓一张，
            // 确认打开阶段是不透明黑底，而不是透出桌面。
            if (ArgAfter("--play-opening-shot") is { Length: > 0 } openingShot)
            {
                _ = window.Dispatcher.BeginInvoke(async () =>
                {
                    await Task.Delay(150);
                    // 渲染浮层自己：无头会话里桌面截图是白的，看不出黑底。
                    Services.UiCapture.Save(window, openingShot, flattenOnBlack: true);
                });
            }

            var (source, error) = await Playback.ResolveAsync(itemId).ConfigureAwait(true);
            Trace.Write($"play open resolved item={itemId} ok={source is not null} " +
                        $"ms={clock.ElapsedMilliseconds}");
            if (source is null)
            {
                // 不关窗：黑底上直接写原因，用户可以点「重试」再取一次地址。
                // 真的不想留（后台补选集之类）才走 silentFailure。
                if (silentFailure)
                {
                    var failed = window;
                    window = null;
                    failed.Close();
                    return null;
                }

                Trace.Write($"play open failed item={itemId} err={error ?? "-"}");
                window.ShowError(error ?? "取播放地址失败");
                return window;
            }

            // 等地址的这几秒里用户可能已经把窗口关了，别对着死 hwnd 起 mpv。
            if (window._closed)
            {
                return null;
            }

            // 本地文件夹源里的 ISO：条目在媒体库里，播放要先读原盘标题。
            if (source.Disc)
            {
                Trace.Write($"play open disc item={itemId} iso={source.Url}");
                var placeholder = window;
                window = null;
                placeholder.Close();
                return await OpenDiscAsync(owner, source.Url,
                    startOverride: source.PositionSeconds > 0 ? source.PositionSeconds : null,
                    coreItemId: source.ItemId);
            }

            window.BeginPlayback(source, startSeconds);
            return window;
        }
        catch (Exception ex)
        {
            Trace.Write("play open failed: " + ex.Message);
            if (shown && window is not null && !silentFailure)
            {
                // 窗口已经出来了：不关，把原因留在黑底上，重试按钮还能用。
                window.ShowError(ex.Message);
                return window;
            }

            window?.Close();
            if (!silentFailure)
            {
                ConfirmDialog.Alert(owner, "无法播放", ex.Message);
            }
            return null;
        }
        finally
        {
            _lastOpenAt = DateTime.UtcNow;
            Interlocked.Exchange(ref _openGate, 0);
        }
    }

    /// <summary>
    /// 读原盘标题并开播放窗。`titleNumber` 非空时直接播那一个（自检用）；
    /// 否则单标题直接播、多标题才弹标题选择框。
    /// </summary>
    public static async Task<PlayWindow?> OpenDiscAsync(
        Window? owner,
        string isoPath,
        int? titleNumber = null,
        double? startOverride = null,
        string? coreItemId = null,
        bool silent = false)
    {
        // BDMV 目录统一上跳到含 BDMV 的那一层；ISO 原样用。
        isoPath = BluRayDisc.DevicePath(isoPath);
        if (!BluRayDisc.IsDiscPath(isoPath))
        {
            if (!silent)
            {
                ConfirmDialog.Alert(owner, "无法打开原盘",
                    "找不到 ISO 文件或蓝光目录：" + isoPath);
            }

            return null;
        }

        var (probe, error) = await BluRayDisc.ProbeAsync(isoPath);
        Trace.Write($"disc probe iso={Path.GetFileName(isoPath)} " +
                    $"titles={probe?.Titles.Count ?? 0} err={error ?? "-"}");

        if (probe is null)
        {
            // 蓝光读不到标题：可能是 DVD 镜像（VIDEO_TS 结构）。
            // Windows 的 mpv 带 libdvdnav，直接用 dvdnav 进 DVD 菜单。
            if (await DvdDisc.ProbeAsync(isoPath))
            {
                Trace.Write($"disc is dvd iso={Path.GetFileName(isoPath)}");
                return OpenDvd(owner, isoPath, coreItemId);
            }

            if (!silent)
            {
                ConfirmDialog.Alert(owner, "无法打开原盘",
                    error ?? "读不到原盘标题，也不是可播放的 DVD 镜像。");
            }

            return null;
        }

        var title = titleNumber is { } wanted
            ? probe.Titles.FirstOrDefault(item => item.TitleNumber == wanted)
            : null;

        // 从媒体库点开的原盘：HDMV 盘直接进盘里的菜单（libbluray HDMV 导航 +
        // mpv 的 IG overlay 渲染）。菜单里选完标题，mpv 自己切，壳不用重开播放器。
        // BD-J 盘点菜单只会剩菜单背景（mpv 没有 BD-J 支持），直接播正片。
        // 自检（silent）和 `--play-iso-title` 指定了标题时仍直接播指定标题，
        // 回归脚本不用点菜单。
        if (title is null && !silent && !probe.IsBDJ)
        {
            return OpenDiscMenu(owner, isoPath, probe, coreItemId);
        }

        if (probe.IsBDJ)
        {
            Trace.Write($"disc is bdj, play default title " +
                        $"iso={Path.GetFileName(isoPath)}");
        }

        title ??= DefaultDiscTitle(probe);
        if (title is null)
        {
            if (!silent)
            {
                ConfirmDialog.Alert(owner, "无法打开原盘", "这张盘没有可播放的标题。");
            }

            return null;
        }

        Trace.Write($"disc default title={title.TitleNumber} mpls={title.Mpls} " +
                    $"dur={title.DurationSeconds:0} of {probe.Titles.Count}");
        return OpenIso(owner, isoPath, title, probe, startOverride, coreItemId);
    }

    /// <summary>没指定标题时播哪个：最长的正片；没有正片就最长的标题。</summary>
    private static BluRayTitle? DefaultDiscTitle(BluRayProbe probe)
    {
        var features = probe.Titles.Where(probe.IsFeature).ToList();
        return (features.Count > 0 ? features : probe.Titles.ToList())
            .OrderByDescending(item => item.DurationSeconds)
            .ThenBy(item => item.TitleNumber)
            .FirstOrDefault();
    }

    /// <summary>原盘标题的条目 id：每个标题各存一份本地进度。</summary>
    public static string DiscItemId(string isoPath, BluRayTitle title) =>
        $"iso:{BluRayDisc.Label(isoPath)}:mpls{title.Mpls}";

    /// <summary>
    /// 盘内菜单的播放源：URL 是 `bd://`（不带 mpls），mpv 加 `--disc-menu`
    /// 后进 libbluray 的 HDMV 导航，菜单画面由 mpv 自己画。
    /// </summary>
    public static PlaySourceDto DiscMenuSource(string isoPath, string display, double duration) => new(
        $"iso:{BluRayDisc.Label(isoPath)}:menu",
        display,
        "bd://",
        new List<HttpHeaderDto>(),
        true,
        false,
        string.Empty,
        null,
        null,
        null,
        0L,
        (long)Math.Max(0, duration),
        null,
        null,
        null,
        null,
        false,
        null,
        null,
        new List<AudioTrackDto>(),
        new List<SubtitleTrackDto>());

    /// <summary>拼一个原盘标题的播放源（URL 是 `bd://mpls/&lt;n&gt;`）。</summary>
    public static PlaySourceDto DiscSource(string isoPath, BluRayTitle title, string display,
        double start = 0) => new(
        DiscItemId(isoPath, title),
        $"{display} · 标题 {title.TitleNumber}",
        $"bd://mpls/{title.Mpls}",
        new List<HttpHeaderDto>(),
        true,
        false,
        string.Empty,
        null,
        null,
        null,
        (long)Math.Max(0, start),
        (long)Math.Max(0, title.DurationSeconds),
        null,
        null,
        null,
        null,
        false,
        null,
        null,
        new List<AudioTrackDto>(),
        new List<SubtitleTrackDto>());

    /// <summary>右侧「选集」面板里的原盘标题：正片在前（长的先），花絮按标题号。</summary>
    public static List<PlayEpisode> DiscPlaylist(string isoPath, BluRayProbe probe)
    {
        var features = probe.Titles
            .Where(probe.IsFeature)
            .OrderByDescending(item => item.DurationSeconds)
            .ToList();
        var extras = probe.Titles
            .Where(item => !probe.IsFeature(item))
            .OrderBy(item => item.TitleNumber)
            .ToList();
        var display = string.IsNullOrWhiteSpace(probe.DiscName)
            ? BluRayDisc.Label(isoPath)
            : probe.DiscName!;

        return features.Concat(extras)
            .Select(item => new PlayEpisode(
                DiscItemId(isoPath, item),
                $"标题 {item.TitleNumber}",
                $"{(probe.IsFeature(item) ? "正片" : "花絮")} · {item.DurationLabel}",
                null,
                $"{display} · 标题 {item.TitleNumber}"))
            .ToList();
    }

    /// <summary>
    /// 打开原盘的盘内菜单：URL 是 `bd://`，mpv 带 `--disc-menu` 进 libbluray
    /// 的 HDMV 导航，菜单（背景 + 按钮高亮）由 mpv 的 IG overlay 渲染。
    /// 点按钮后 mpv 自己切标题，壳不用重新起播放器。
    /// </summary>
    public static PlayWindow OpenDiscMenu(
        Window? owner,
        string isoPath,
        BluRayProbe probe,
        string? coreItemId = null)
    {
        var display = string.IsNullOrWhiteSpace(probe.DiscName)
            ? BluRayDisc.Label(isoPath)
            : probe.DiscName!;
        var duration = probe.Titles.Count > 0
            ? probe.Titles.Max(item => item.DurationSeconds)
            : 0;

        var source = DiscMenuSource(isoPath, display, duration);
        var playlist = probe.Titles.Count > 1 ? DiscPlaylist(isoPath, probe) : null;

        Trace.Write($"disc menu open iso={Path.GetFileName(isoPath)} " +
                    $"titles={probe.Titles.Count} hdmv=true");

        var window = new PlayWindow(source, 0, playlist, null,
            localDisc: true, discIsoPath: isoPath, coreItemId: coreItemId,
            discTitles: probe.Titles, discDisplayName: display);
        window._started = true;
        window.AttachSurface(owner);
        window.Show();
        window.BeginPlayback(source, 0);
        return window;
    }

    /// <summary>
    /// 直播直链：和本地文件一样「窗口先出来，再起 mpv」，不经过媒体库。
    /// </summary>
    public static PlayWindow OpenLive(Window? owner, PlaySourceDto source)
    {
        var window = new PlayWindow(source, 0);
        window._started = true;
        window.AttachSurface(owner);
        window.Show();
        window.BeginPlayback(source, 0);
        return window;
    }

    /// <summary>
    /// 直接播一个本地文件（不进媒体库）：自检 / 排障用。
    /// 字幕、音轨这些和片源无关的能力，用一条造出来的样片验最省事。
    /// </summary>
    public static PlayWindow OpenFile(Window? owner, string path, double start = 0)
    {
        var source = new PlaySourceDto(
            $"file:{path}",
            Path.GetFileNameWithoutExtension(path),
            path,
            new List<HttpHeaderDto>(),
            true,
            false,
            string.Empty,
            null,
            null,
            null,
            (long)Math.Max(0, start),
            0L,
            null,
            null,
            null,
            null,
            false,
            null,
            null,
            new List<AudioTrackDto>(),
            new List<SubtitleTrackDto>());

        Trace.Write($"file open {Path.GetFileName(path)} start={start:0}");

        var window = new PlayWindow(source, start);
        window._started = true;
        window.AttachSurface(owner);
        window.Show();
        window.BeginPlayback(source, start);
        return window;
    }

    /// <summary>
    /// 打开 DVD 镜像：URL 是 `dvdnav://`，mpv 用 `--dvd-device=<iso>` 读盘，
    /// `--disc-menu` 进盘自己的 DVD 菜单。菜单 / 键鼠转发和蓝光完全同一条路。
    /// </summary>
    public static PlayWindow OpenDvd(
        Window? owner,
        string isoPath,
        string? coreItemId = null,
        string? displayName = null,
        double start = 0)
    {
        var name = BluRayDisc.Label(isoPath);
        var display = string.IsNullOrWhiteSpace(displayName) ? name : displayName!;
        var source = new PlaySourceDto(
            $"iso:{name}:dvd",
            display,
            "dvdnav://",
            new List<HttpHeaderDto>(),
            true,
            false,
            string.Empty,
            null,
            null,
            null,
            (long)Math.Max(0, start),
            0L,
            null,
            null,
            null,
            null,
            false,
            null,
            null,
            new List<AudioTrackDto>(),
            new List<SubtitleTrackDto>());

        Trace.Write($"dvd open iso={Path.GetFileName(isoPath)} start={start:0}");

        var window = new PlayWindow(source, start > 0 ? start : 0, null, null,
            localDisc: true, discIsoPath: isoPath, coreItemId: coreItemId,
            discDisplayName: display);
        window._started = true;
        window.AttachSurface(owner);
        window.Show();
        window.BeginPlayback(source, start > 0 ? start : 0);
        return window;
    }

    /// <summary>
    /// 播一个蓝光原盘标题。原盘不经过媒体库核心：直接拼一个本地播放源，
    /// URL 是 `bd://mpls/<n>`，mpv 靠 `--bluray-device=<iso>` 读盘。
    /// </summary>
    public static PlayWindow OpenIso(
        Window? owner,
        string isoPath,
        BluRayTitle title,
        BluRayProbe? probe = null,
        double? startOverride = null,
        string? coreItemId = null)
    {
        var name = BluRayDisc.Label(isoPath);
        var display = string.IsNullOrWhiteSpace(probe?.DiscName) ? name : probe!.DiscName!;
        var start = startOverride ??
            (coreItemId is null ? LocalProgress.Get(DiscItemId(isoPath, title)) : 0);
        var source = DiscSource(isoPath, title, display, start);
        var playlist = probe is { Titles.Count: > 1 } ? DiscPlaylist(isoPath, probe) : null;

        Trace.Write($"disc open iso={Path.GetFileName(isoPath)} title={title.TitleNumber} " +
                    $"mpls={title.Mpls} dur={title.DurationSeconds:0} resume={start:0} " +
                    $"titles={playlist?.Count ?? 1}");

        var window = new PlayWindow(source, start > 0 ? start : 0, playlist, null,
            localDisc: true, discIsoPath: isoPath, coreItemId: coreItemId,
            discTitles: probe?.Titles, discDisplayName: display);
        // 先用占位状态挡住 Show() 触发的 OnLoaded，BeginPlayback 再正式起 mpv。
        window._started = true;
        window.AttachSurface(owner);
        window.Show();
        window.BeginPlayback(source, start > 0 ? start : 0);
        return window;
    }

    /// <summary>占位播放源：窗口先出来，真实地址解析出来后由 <see cref="BeginPlayback"/> 换掉。</summary>
    private static PlaySourceDto Placeholder(string itemId) => new(
        itemId,
        string.Empty,
        string.Empty,
        new List<HttpHeaderDto>(),
        false,
        false,
        string.Empty,
        null,
        null,
        null,
        0,
        0,
        null,
        null,
        null,
        null,
        false,
        null,
        null,
        new List<AudioTrackDto>(),
        new List<SubtitleTrackDto>());

    /// <summary>真实播放源到了：换掉占位数据并真正起播。</summary>
    public void BeginPlayback(PlaySourceDto source, double? startSeconds)
    {
        if (_closed)
        {
            return;
        }

        _current = source;
        _itemId = source.ItemId;
        _startSeconds = startSeconds;
        // 上报地板：重置为起播这一刻的服务端位置。本次会话的上报不会低于它——
        // 从头看 / 回退后关窗，不会把更大的已有续播点洗成小位置。
        _reportFloor.Reset(source.PositionSeconds);
        _eof = false;
        _earlyEofRetries = 0;
        _started = false;

        ApplySourceToUi(source);
        DurationText.Text = Format(source.DurationSeconds);
        Seek.Maximum = Math.Max(1, source.DurationSeconds);
        UpdatePlaylistSelection();

        LoadingStatus.Text = "正在加载…";
        LoadingPanel.Visibility = Visibility.Visible;
        StartMpv();
    }

    /// <summary>窗口还开着吗：后台补选集时先看一眼，别往已关的窗口里塞控件。</summary>
    public bool IsAlive => !_closed;

    /// <summary>窗口关闭后完成：调用方用它等播放结束，再刷详情 / 拉新进度。</summary>
    public Task WaitForCloseAsync() => _closedSignal.Task;

    /// <summary>当前条目 id（原盘是 `iso:...`），自检写标记 / 日志用。</summary>
    public string ItemId => _itemId;

    /// <summary>选集晚一点才拼好时补进来（续播入口不再为了列集而卡住开窗）。</summary>
    public void SetPlaylist(List<PlayEpisode> playlist, string? seriesTitle, bool partial = false)
    {
        if (_closed)
        {
            return;
        }

        // 旧详情页或续播记录的选集可能在跨季后才返回。
        if (_continuedToNewItem && !playlist.Any(item => item.Id == _itemId)) return;

        _playlist.Clear();
        _playlist.AddRange(playlist);
        _seriesTitle = seriesTitle;
        ResetMarkerKey();

        RenderPlaylist();
        UpdateChips();
        UpdatePlaylistSelection();
        ApplySourceToUi(_current);

        // 选集只取到一部分（服务端中途失败 / 触顶）：明说，
        // 否则用户会以为后面的集不存在。
        if (partial)
        {
            ShowToast("选集没取全：服务器只返回了一部分");
        }

        // 续播入口的选集是晚到的：开窗时只有剧名没有集号，弹幕走的是「剧场版」
        // 那条路（或者直接放弃）。现在知道是哪一集了，重来一次。
        if (DanmakuOn && !_danmakuByEpisode && EpisodeNumber() is not null)
        {
            _ = LoadDanmakuAsync();
        }

        // 列表晚到时选集面板恰好开着，就定位到当前集（对齐 macOS
        // PlayerView 的 onAppear / onChange 双定位）。记录路径下列表到达时面板
        // 通常还没开（按钮此前是隐藏的），这里是空操作。
        if (EpisodePanel.Visibility == Visibility.Visible)
        {
            ScrollPlaylistToCurrent();
        }
    }

    /// <summary>
    /// 详情页补页完成：把全量选集补进来——补页未完成时起播，
    /// 开窗只拿到了一页列表。复用 <see cref="SetPlaylist"/> 的渲染 / 选中 / 定位路径。
    /// 世代号防覆盖：用户正在面板内切集时（<see cref="SwitchToAsync"/> 在跑），
    /// 列表是换集所需全集的超集、渲染按当前 <c>_itemId</c> 标选中，两者不冲突；
    /// 更新期间世代若变了，切集完成后会自己刷选中和定位，这里不再追加动作。
    /// </summary>
    public void UpdatePlaylist(List<PlayEpisode> playlist)
    {
        if (_closed || _isLocalDisc || playlist.Count == 0)
        {
            return;
        }

        var seq = _switchSeq;
        SetPlaylist(playlist, _seriesTitle);

        if (seq != _switchSeq)
        {
            Trace.Write($"playlist updated during switch seq={seq}->{_switchSeq}");
            return;
        }

        Trace.Write($"playlist updated n={playlist.Count}");
    }

    private void ApplySourceToUi(PlaySourceDto source)
    {
        var title = DisplayTitle(source);
        Title = "DV Player — " + title;
        TopTitle.Text = title;

        // 任务栏里那个窗口是视频层，标题跟着片名走。
        if (_surface is not null)
        {
            _surface.Title = Title;
        }
    }

    /// <summary>
    /// 顶栏片名。飞牛给单集时常常没有 title，这时用「剧名 + 集号」拼，
    /// 比「正在播放」有信息量；刮削占位的「（未命名）」也当成没有。
    /// </summary>
    private string DisplayTitle(PlaySourceDto source)
    {
        var episode = _playlist.FirstOrDefault(e => e.Id == source.ItemId);

        if (!string.IsNullOrWhiteSpace(_seriesTitle) && episode is not null)
        {
            return $"{_seriesTitle}  {episode.Badge}";
        }

        if (IsRealTitle(source.Title))
        {
            return source.Title!;
        }

        if (IsRealTitle(episode?.Title))
        {
            return episode!.Title!;
        }

        return episode?.Badge ?? "正在播放";
    }

    /// <summary>刮削失败时飞牛会写「（未命名）」，这种标题不算数。</summary>
    private static bool IsRealTitle(string? title) =>
        !string.IsNullOrWhiteSpace(title) &&
        !title.Contains("未命名", StringComparison.Ordinal) &&
        !title.Contains("未知", StringComparison.Ordinal);

    private void OnHostReady(object? sender, IntPtr hwnd)
    {
        _hwnd = hwnd;
        if (IsLoaded)
        {
            StartMpv();
        }
    }

    /// <summary>
    /// 先把视频层显示出来，再让浮层认视频层当 Owner：「视频 ← 浮层」是一条
    /// 固定的所有权链，浮层永远在视频上面，z 序不用抢。任务栏里露出来的是
    /// 视频窗口（缩略图有画面），浮层不进任务栏。
    ///
    /// 注意**不要**让视频层认主窗口当 Owner：那样最小化媒体库会把正在看的
    /// 播放窗口一起收进任务栏。库和播放器是两个独立窗口，最小化库就该继续看；
    /// 只有当主窗口关掉（整个应用退出）时，才把播放器一起关掉。
    /// </summary>
    public void AttachSurface(Window? owner)
    {
        if (_surface is null)
        {
            return;
        }

        _surface.Title = Title;
        // 视频层跟着浮层一起淡入接管；转场关闭时直接显示。
        var animate = PageTransitions.AnimationsEnabled;
        if (animate)
        {
            _surface.Opacity = 0;
        }
        _surface.Show();
        if (animate)
        {
            _surface.BeginAnimation(OpacityProperty, new DoubleAnimation(
                1, TimeSpan.FromMilliseconds(PageTransitions.DurationMs))
            {
                EasingFunction = new QuadraticEase { EasingMode = EasingMode.EaseOut },
            });
        }
        _surface.Activated += OnSurfaceActivated;
        _surface.StateChanged += OnSurfaceStateChanged;
        Owner = _surface;

        // 主窗口关掉就跟着关（否则 App 会以为还有窗口活着而不退出）。
        _mainWindow = owner;
        if (_mainWindow is not null)
        {
            _mainWindow.Closed += OnMainWindowClosed;
        }

        HealWindowPair();
        ApplyAlwaysOnTop();
    }

    private void OnMainWindowClosed(object? sender, EventArgs e) => Close();

    private void OnSurfaceStateChanged(object? sender, EventArgs e) => HealWindowPair();

    /// <summary>
    /// 视频层和浮层必须同进同出：视频层收进任务栏时浮层也要藏起来，
    /// 视频层回来时浮层再跟着显示。否则最小化后桌面上只剩一条控制条。
    /// </summary>
    private void HealWindowPair()
    {
        if (_surface is null)
        {
            return;
        }

        var surfaceGone = _surface.WindowState == WindowState.Minimized || !_surface.IsVisible;

        if (surfaceGone)
        {
            if (IsVisible)
            {
                Hide();
            }

            return;
        }

        // 画中画开着时主窗是故意收起的（控制壳搬进悬浮窗悬停层），别「治愈」
        // 回可见 / 激活：那会把大黑壳带回来，还会把它顶到小窗上面。
        if (_pipOpen)
        {
            return;
        }

        if (!IsVisible)
        {
            Show();
            SyncSurface();
            Activate();
            ShowChrome();
        }
    }

    /// <summary>从任务栏点回来时激活的是视频窗，把键盘焦点还给浮层。</summary>
    private void OnSurfaceActivated(object? sender, EventArgs e)
    {
        Dispatcher.BeginInvoke(() =>
        {
            HealWindowPair();

            if (IsVisible && !IsActive)
            {
                Activate();
            }
        });
    }

    /// <summary>设置里换了主题色：播放窗固定深色，按深色那套重新派生（在播也能变）。</summary>
    private void OnThemeAccentChanged() => ThemeService.ApplyAccentTo(Resources);

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        if (_surface is null)
        {
            return;
        }

        SyncSurface();

        if (_hwnd != IntPtr.Zero)
        {
            StartMpv();
        }
    }

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);

        if (!_windowPlaced)
        {
            _windowPlaced = true;
            PlaceInitialWindow();
        }

        LocationChanged += (_, _) => SyncSurface();
        SizeChanged += (_, _) =>
        {
            SyncSurface();
            UpdateChromeLayout();
            // 面板限高要用底部控制条的真实位置，等这一轮布局排完再算
            // （见 QueueSidePanelResize）。
            QueueSidePanelResize();
            UpdateSeekBars();
        };

        // chips 换行 / 窄窗紧凑模式都会改胶囊高度：控制条一变，右侧面板就得重新让位。
        ChromeGlass.SizeChanged += (_, _) => QueueSidePanelResize();
    }

    // —— 窗口尺寸 / 全屏 / 视频层同步 ——

    /// <summary>默认开成 16:9 的窗口，屏幕放不下就缩到九成高。</summary>
    private void PlaceInitialWindow()
    {
        var area = MonitorBounds();
        var width = Math.Min(1600, area.Width * 0.8);
        var height = width * 9 / 16;

        if (height > area.Height * 0.9)
        {
            height = area.Height * 0.9;
            width = height * 16 / 9;
        }

        var bounds = new Rect(
            area.Left + (area.Width - width) / 2,
            area.Top + (area.Height - height) / 2,
            width,
            height);

        ApplyBounds(bounds);
        _windowedBounds = bounds;
        SyncSurface();
    }

    /// <summary>
    /// 窗口窄（竖屏短剧）时不摆两行：只留传输 + 进度 + 「更多」，
    /// 静音 / 音量 / 音轨 / 字幕 / 倍速 / 全屏都收进「更多」菜单，
    /// 控制条保持一行，别把画面压出一块。
    /// </summary>
    private void UpdateChromeLayout()
    {
        var compact = Width > 0 && Width < 700;
        if (compact == _compactChrome)
        {
            return;
        }

        _compactChrome = compact;

        var tools = compact ? Visibility.Collapsed : Visibility.Visible;
        MuteButton.Visibility = tools;
        Volume.Visibility = tools;
        AudioButton.Visibility = tools;
        SubtitleButton.Visibility = tools;
        SyncDanmakuButton();
        SpeedButton.Visibility = tools;
        FullscreenButton.Visibility = tools;

        // 窄窗左右各收一点边，给进度条多留几十像素。
        // 现在控制条外面套了一层玻璃胶囊，边距要设在胶囊上（ChromeStack 只留固定内边距）。
        ChromeGlass.Margin = compact
            ? new Thickness(16, 0, 16, 14)
            : new Thickness(24, 0, 24, 18);
        PositionText.Width = compact ? 46 : 58;
        DurationText.Width = compact ? 52 : 66;

        // 窄窗里把速度文本收掉：窗口按钮已经是系统尺寸，片名不能再被它挤。
        // 离开窄窗按记下的速度恢复，不等下一次 cache-speed——暂停 / 本地缓存时
        // mpv 不推这个属性，否则速度文本会一直不回来。
        SpeedText.Visibility = !compact && _cacheSpeed >= 0.05
            ? Visibility.Visible
            : Visibility.Collapsed;

        // 紧凑模式的胶囊底边距变了（18 → 14），左侧面板要让的高度跟着变。
        QueueSidePanelResize();
    }

    /// <summary>
    /// 右侧面板的尺寸重排推迟到这一轮布局结束（Loaded 优先级早于渲染）：
    /// 面板限高要量 ChromeGlass 的真实位置，窗口 SizeChanged 触发时子元素还停在
    /// 上一轮的坐标上，直接算会差一个窗口高度差。
    /// </summary>
    private void QueueSidePanelResize()
    {
        if (_sidePanelLayoutQueued)
        {
            return;
        }

        _sidePanelLayoutQueued = true;
        Dispatcher.BeginInvoke(DispatcherPriority.Loaded, () =>
        {
            _sidePanelLayoutQueued = false;
            UpdateSidePanelSizes();
        });
    }

    private void UpdateSidePanelSizes()
    {
        UpdateEpisodePanelSize();
        UpdateSubtitleStylePanelSize();
        UpdateDanmakuPanelSize();
        UpdateMediaInfoPanelSize();
    }

    /// <summary>底部控制条胶囊的上沿（窗口坐标）。布局还没量过时退回窗口高度。</summary>
    private double ChromeTop => ChromeGlass.ActualHeight > 0 && ActualHeight > 0
        ? ChromeGlass.TranslatePoint(new Point(0, 0), this).Y
        : ActualHeight;

    /// <summary>
    /// 右侧面板跟着窗口走：竖屏窗口夹宽；矮窗口限高，而且**不能压到底部控制条**。
    ///
    /// 面板默认垂直居中。窗口矮到「居中时的底边会碰到控制条」时，改成贴着控制条
    /// 上沿往上摆，用满中间那块高度（列表 / 设置自己滚）。控制条高度不是常数
    /// （chips 换行、窄窗紧凑模式都会变），所以量 ChromeGlass 的真实位置，不写死。
    /// </summary>
    private void ApplySidePanelBounds(Border panel, double preferredHeight, double maxWidth)
    {
        var width = ActualWidth > 0 ? ActualWidth : Width;
        var height = ActualHeight > 0 ? ActualHeight : Height;

        // 构造时窗口还没量过，Width/Height 是 NaN：保持 XAML 里的默认值，
        // 等 SizeChanged / ChromeGlass.SizeChanged 再按真实尺寸算。
        if (!double.IsFinite(width) || !double.IsFinite(height) || width <= 0 || height <= 0)
        {
            return;
        }

        // 右边 74 留给截图 / 选集按钮，左边至少留 12，别贴着画面边缘。
        panel.Width = Math.Clamp(width - 74 - 12, 280, maxWidth);

        const double gap = 12;
        var inset = height >= 640 ? 40 : 16;
        var chromeTop = ChromeTop;

        // 居中放得下：底边 = 窗口中线 + 高度 / 2，只要还在控制条上面就保持居中。
        if (2 * (chromeTop - gap) - height >= preferredHeight)
        {
            panel.VerticalAlignment = VerticalAlignment.Center;
            panel.Margin = new Thickness(0, 0, 74, 0);
            panel.MaxHeight = preferredHeight;
            return;
        }

        // 放不下：贴着控制条上沿，占满中间可用高度，内容自己滚动。
        panel.VerticalAlignment = VerticalAlignment.Bottom;
        panel.Margin = new Thickness(0, 0, 74, Math.Max(0, height - chromeTop + gap));
        panel.MaxHeight = Math.Clamp(chromeTop - inset - gap, 160, preferredHeight);
    }

    /// <summary>选集面板：宽度 / 高度跟着窗口，缩略图也跟着宽度缩。</summary>
    private void UpdateEpisodePanelSize()
    {
        ApplySidePanelBounds(EpisodePanel, 580, 380);

        // 面板窄的时候缩略图跟着缩，别把标题 / 时长挤没。
        var thumb = EpisodePanel.Width < 340 ? 100.0 : 132.0;
        var thumbHeight = Math.Round(thumb * 74 / 132);
        if (EpisodeList.ItemsSource is List<EpisodeRow> rows)
        {
            foreach (var row in rows)
            {
                row.SetThumb(thumb, thumbHeight);
            }
        }
    }

    /// <summary>字幕样式面板跟选集面板一样夹宽 / 限高，还要给底部控制条让位。</summary>
    private void UpdateSubtitleStylePanelSize() => ApplySidePanelBounds(SubtitleStylePanel, 580, 380);

    /// <summary>媒体信息面板：内容是文本，同样不能压到底部控制条。</summary>
    private void UpdateMediaInfoPanelSize() => ApplySidePanelBounds(MediaInfoPanel, 520, 380);

    private void ApplyBounds(Rect bounds)
    {
        Left = bounds.Left;
        Top = bounds.Top;
        Width = bounds.Width;
        Height = bounds.Height;
    }

    /// <summary>视频层始终铺满浮层窗口的客户区。</summary>
    private void SyncSurface()
    {
        if (_surface is null)
        {
            return;
        }

        // 画中画开着时视频层在屏幕角落，不跟浮层矩形（浮层移动 / 缩放 /
        // 全屏切换都不该把小窗拽走）。
        if (_pipOpen)
        {
            return;
        }

        if (Math.Abs(_surface.Left - Left) > 0.5 || Math.Abs(_surface.Top - Top) > 0.5)
        {
            _surface.Left = Left;
            _surface.Top = Top;
        }

        if (Math.Abs(_surface.Width - Width) > 0.5 || Math.Abs(_surface.Height - Height) > 0.5)
        {
            _surface.Width = Math.Max(1, Width);
            _surface.Height = Math.Max(1, Height);
        }
    }

    private void ToggleFullscreen()
    {
        if (_fullscreen)
        {
            ExitFullscreen();
        }
        else
        {
            EnterFullscreen();
        }
    }

    private void EnterFullscreen()
    {
        if (_fullscreen)
        {
            return;
        }

        // 进全屏先把画中画收掉：悬浮窗会盖在全屏画面上，视频面回主窗。
        if (_pipOpen)
        {
            ClosePip();
        }

        // 从「打开阶段最大化」进全屏时，当前 bounds 是铺满工作区的尺寸：还原目标要
        // 回到最大化之前那次的大小，否则退出全屏会停在铺满工作区、标记却是未最大化
        // （非 fit 比例时 FitWindowToVideo 不会重算，这个尺寸就留下了）。
        _windowedBounds = _maximized && _maximizedFrom.Width > 320
            ? _maximizedFrom
            : new Rect(Left, Top, Width, Height);
        _fullscreen = true;
        _maximized = false;
        ApplyBounds(MonitorBounds());
        SyncSurface();
        ApplyAlwaysOnTop();
        MarkFullscreenWindow(true);
        SetCaptionButtonsVisible(false);
        UpdatePipButton();
        UpdateFullscreenGlyph();
        ShowChrome();
        Trace.Write($"fullscreen on bounds={Left:0},{Top:0} {Width:0}x{Height:0} " +
                    $"topmost={Topmost} surface={_surface?.Topmost}");
    }

    private void ExitFullscreen()
    {
        if (!_fullscreen)
        {
            return;
        }

        _fullscreen = false;
        MarkFullscreenWindow(false);
        ApplyBounds(_windowedBounds.Width > 320 ? _windowedBounds : MonitorLessRect());
        _fitApplied = false;
        FitWindowToVideo();
        ApplyAlwaysOnTop();
        SetCaptionButtonsVisible(true);
        UpdatePipButton();
        UpdateFullscreenGlyph();
        ShowChrome();
    }

    /// <summary>
    /// 告诉系统这个窗口进入全屏：任务栏和通知会让位。只靠置顶不够——
    /// 窗口没拿到前台时任务栏仍压在它上面。
    /// </summary>
    private void MarkFullscreenWindow(bool fullscreen)
    {
        try
        {
            _taskbar ??= (ITaskbarList2)new TaskbarList();
            _taskbar.HrInit();
            var hwnd = _surface is null
                ? new WindowInteropHelper(this).Handle
                : new WindowInteropHelper(_surface).Handle;
            _taskbar.MarkFullscreenWindow(hwnd, fullscreen);
        }
        catch (Exception ex)
        {
            Trace.Write($"mark fullscreen={fullscreen} failed: {ex.Message}");
        }
    }

    /// <summary>
    /// 全屏时把右上角的最小化 / 最大化 / 关闭收掉：真正的全屏里不该有窗口按钮。
    /// 退出全屏用 Esc / F11，或底部控制条的全屏按钮。
    /// </summary>
    private void SetCaptionButtonsVisible(bool visible)
    {
        var mode = visible ? Visibility.Visible : Visibility.Collapsed;
        PinButton.Visibility = mode;
        MinimizeButton.Visibility = mode;
        MaximizeButton.Visibility = mode;
        CloseCaptionButton.Visibility = mode;
    }

    /// <summary>窗口置顶（右上角图钉）：和 macOS 播放页一样，切到别的 App 也盖在上面。</summary>
    private void OnPinClick(object sender, RoutedEventArgs e)
    {
        _alwaysOnTop = !_alwaysOnTop;
        ApplyAlwaysOnTop();

        var settings = AppServices.Instance.Settings;
        settings.AlwaysOnTop = _alwaysOnTop;
        settings.Save();

        ShowChrome();
    }

    /// <summary>置顶要同时落在视频层和浮层上：它们是两个独立窗口，只设一层会露馅。</summary>
    private void ApplyAlwaysOnTop()
    {
        // 全屏时强制置顶：普通窗口盖不住任务栏，置顶才能真正铺满整块屏幕。
        var topmost = _alwaysOnTop || _fullscreen;
        Topmost = topmost;
        if (_surface is not null)
        {
            _surface.Topmost = topmost;
        }

        PinGlyph.Foreground = _alwaysOnTop
            ? (Brush)FindResource("AccentBrush")
            : new SolidColorBrush(Color.FromArgb(0xF2, 0xFF, 0xFF, 0xFF));
        PinButton.ToolTip = _alwaysOnTop ? "取消置顶" : "窗口置顶";
        Trace.Write($"always on top {(_alwaysOnTop ? "on" : "off")} " +
                    $"fullscreen={_fullscreen} topmost={Topmost} surface={_surface?.Topmost}");
    }

    // —— 画中画 ——

    /// <summary>右侧 PiP 按钮。</summary>
    private void OnPipClick(object sender, RoutedEventArgs e) => TogglePip();

    /// <summary>自检入口（--play-pip-shot）：开画中画。</summary>
    internal void OpenPipForTest() => OpenPip();

    // —— 自检：悬浮窗悬停控件行（--play-pip-shot）——

    /// <summary>自检入口：直接触发控件行按钮 Click（合成输入到不了 WPF
    /// 点击链，与 ShowHoverForShot 同一思路）。</summary>
    internal void TapPipControlForShot(string which) => _pipOverlay?.TapForShot(which);

    /// <summary>自检入口：截浮层悬停形态（WPF 树渲染，锁屏下也能用）。</summary>
    internal void CapturePipOverlayForShot(string path) => _pipOverlay?.CaptureForShot(path);

    /// <summary>巡检用：当前播放位置（切集自检验「悬浮窗内继续播」）。</summary>
    internal double PositionForShot => _position;

    /// <summary>自检入口：注入剧集列表并同步浮层切集钮可见性（剧集态悬停形态）。
    /// 真实播放路径的选集来自媒体库；本地直开自检要手动注入才有剧集态。</summary>
    internal void AttachEpisodePlaylistForShot(List<PlayEpisode> episodes)
    {
        _playlist.Clear();
        _playlist.AddRange(episodes);
        _pipOverlay?.SetEpisodeControls(_playlist.Count > 1);
    }

    /// <summary>自检入口：切集动作 override——`shot:` 前缀的 id 返回本地直连
    /// source（绕开核心取地址；真实播放路径不感知这条缝）。</summary>
    internal void EnableEpisodeSwitchOverrideForShot(string localPath)
    {
        _episodeSwitchOverrideForShot = id =>
        {
            if (!id.StartsWith("shot:", StringComparison.Ordinal) || localPath.Length == 0)
            {
                return Task.FromResult<PlaySourceDto?>(null);
            }

            var source = new PlaySourceDto(
                id, "第二集", localPath,
                new List<HttpHeaderDto>(),
                true, false, string.Empty,
                null, null, null,
                0, 0,
                null, null, null, null,
                false, null, null,
                new List<AudioTrackDto>(), new List<SubtitleTrackDto>());
            return Task.FromResult<PlaySourceDto?>(source);
        };
    }

    private Func<string, Task<PlaySourceDto?>>? _episodeSwitchOverrideForShot;

    /// <summary>
    /// 画中画开关（右侧按钮 / 快捷键 P）：视频层搬进屏幕工作区右下角的
    /// 悬浮窗，主窗变黑底控制壳。
    ///
    /// 不用搬 HWND：视频本来就在单独的 <see cref="PlayerSurfaceWindow"/> 里
    /// （airspace 决定的双层结构），改它的矩形就行——mpv 子窗口的尺寸 /
    /// DPI 跟随走的是现成的 WM_SIZE 机制。
    /// </summary>
    private void TogglePip()
    {
        if (_closed)
        {
            return;
        }

        if (_pipOpen)
        {
            ClosePip();
        }
        else
        {
            OpenPip();
        }
    }

    private void OpenPip()
    {
        // 全屏中不开：悬浮窗会盖在全屏画面上（全屏切换时也会先收画中画）。
        if (_pipOpen || _surface is null || _fullscreen)
        {
            return;
        }

        _pipOpen = true;

        var work = WorkAreaBounds();
        var (width, height) = PipGeometry.Size(work.Width, work.Height, _videoAspect);
        var (x, y) = PipGeometry.OriginBottomRight(
            work.Left, work.Top, work.Right, work.Bottom, width, height);

        // 视频层进角落，默认置顶（每次打开都是，不持久化）。
        _surface.Topmost = true;
        _surface.Left = x;
        _surface.Top = y;
        _surface.Width = width;
        _surface.Height = height;

        // 浮层跟视频层走：按钮 / 拖动画在这一层（视频层是原生子窗口，
        // WPF 内容盖不上去）。
        _pipOverlay = new PipOverlayWindow
        {
            Surface = _surface,
            Left = x,
            Top = y,
            Width = width,
            Height = height,
        };
        // owned window：永远盖在视频层上，视频层最小化 / 关闭时跟着藏 / 关。
        _pipOverlay.Owner = _surface;
        _pipOverlay.PinToggled += (_, _) => TogglePipPin();
        // 恢复到大窗：视频层回主窗矩形、主窗回前台，播放继续。
        _pipOverlay.RestoreRequested += (_, _) => ClosePip();
        // 关闭：真正停止播放——和主窗关闭按钮同一会话出口（进度回写 +
        // mpv 释放），悬浮窗 / 视频层在关窗回调里一起收掉。
        _pipOverlay.StopRequested += (_, _) => Close();
        _pipOverlay.SeekRequested += ratio => SeekPipToRatio(ratio);
        // 悬停控件行：切集 / 播放暂停 / 快进快退全走主窗同一出口
        // （JumpEpisode / TogglePause / SeekBy），不另起路径。
        _pipOverlay.PrevEpisodeRequested += (_, _) => JumpEpisode(-1);
        _pipOverlay.NextEpisodeRequested += (_, _) => JumpEpisode(1);
        _pipOverlay.TogglePauseRequested += (_, _) => TogglePause();
        _pipOverlay.SeekDeltaRequested += delta => SeekBy(delta);
        _surface.LocationChanged += OnPipSurfaceMoved;
        _surface.SizeChanged += OnPipSurfaceResized;
        _pipOverlay.Show();
        // 剧集态（选集 > 1）才有左右切集钮；字形跟当前暂停态。
        _pipOverlay.SetEpisodeControls(_playlist.Count > 1);
        _pipOverlay.SetPaused(_paused);
        _pipOverlay.SetTitle(_current.Title);

        // 主窗变控制壳：浮层窗口本来透明，视频搬走后露出桌面，铺不透明黑底
        // （控制条照常画在上面）。
        Background = Brushes.Black;

        // 弹幕收掉：弹幕层在主窗浮层上，对不上小窗的画面。
        DanmakuOverlay.Visibility = Visibility.Collapsed;

        UpdatePipButton();
        ShowChrome();

        // Z 序收口：浮层 > 视频层 > 主窗。主窗同在 topmost 带里时（置顶开着、
        // 自检抢前台），带内比的是最后谁被提过——主窗一旦压在视频层上面，
        // 黑壳会盖住小窗朝主窗那一角的画面。这里把视频层和浮层显式推回
        // topmost 带顶（不抢焦点）。
        RaisePipAboveMain();

        // 主窗收起：画中画期间不留大黑壳（控制收进悬浮窗悬停层）。
        // 关画中画时主窗跟着回来（ClosePip）。主窗被视频层 owned 的反向
        // 关系不受影响：浮层 owned 的是视频层。
        Hide();

        Trace.Write($"pip open bounds={x:0},{y:0} {width:0}x{height:0} " +
                    $"work={work.Left:0},{work.Top:0} {work.Width:0}x{work.Height:0} aspect={_videoAspect:0.###}");
    }

    /// <summary>
    /// 收画中画（恢复到大窗）：视频层回主窗矩形、主窗回前台（原位原尺寸），
    /// 播放继续。真正停止播放走 <see cref="Close"/>，不在这条路径上。
    /// </summary>
    private void ClosePip()
    {
        if (!_pipOpen)
        {
            return;
        }

        _pipOpen = false;
        if (_surface is not null)
        {
            _surface.LocationChanged -= OnPipSurfaceMoved;
            _surface.SizeChanged -= OnPipSurfaceResized;
        }
        _pipOverlay?.Close();
        _pipOverlay = null;

        // 视频层回主窗矩形，置顶态回主窗的图钉状态。
        SyncSurface();
        ApplyAlwaysOnTop();
        Background = Brushes.Transparent;
        DanmakuOverlay.Visibility = Visibility.Visible;
        UpdatePipButton();
        // 开画中画时主窗收起了：关的时候跟着回来（全屏路径紧接着接管全屏态）。
        if (!_closed)
        {
            Show();
        }
        Trace.Write("pip closed");
    }

    private void OnPipSurfaceMoved(object? sender, EventArgs e) => MirrorPipOverlay();

    private void OnPipSurfaceResized(object? sender, SizeChangedEventArgs e) => MirrorPipOverlay();

    /// <summary>浮层始终跟视频层的矩形：拖动时视频层是本体（HTCAPTION 拖它），浮层追。</summary>
    private void MirrorPipOverlay()
    {
        if (_pipOverlay is null || _surface is null)
        {
            return;
        }

        if (Math.Abs(_pipOverlay.Left - _surface.Left) > 0.5 ||
            Math.Abs(_pipOverlay.Top - _surface.Top) > 0.5)
        {
            _pipOverlay.Left = _surface.Left;
            _pipOverlay.Top = _surface.Top;
        }

        if (Math.Abs(_pipOverlay.Width - _surface.Width) > 0.5 ||
            Math.Abs(_pipOverlay.Height - _surface.Height) > 0.5)
        {
            _pipOverlay.Width = Math.Max(1, _surface.Width);
            _pipOverlay.Height = Math.Max(1, _surface.Height);
        }
    }

    /// <summary>悬浮窗上的图钉：切视频层置顶（浮层恒置顶，保证按钮总可见）。</summary>
    private void TogglePipPin()
    {
        if (!_pipOpen || _surface is null)
        {
            return;
        }

        _surface.Topmost = !_surface.Topmost;
        _pipOverlay?.SetPinned(_surface.Topmost);
        Trace.Write($"pip pin={_surface.Topmost}");
    }

    /// <summary>把视频层和浮层推回 topmost 带顶（不抢焦点）。</summary>
    private void RaisePipAboveMain()
    {
        if (_surface is { } surface)
        {
            RaiseToTopNoActivate(new WindowInteropHelper(surface).Handle);
        }
        if (_pipOverlay is { } overlay)
        {
            RaiseToTopNoActivate(new WindowInteropHelper(overlay).Handle);
        }
    }

    /// <summary>
    /// 主窗被激活（用户点主窗 / 激活逻辑抢前台）时 Windows 会把它提到所在
    /// 带顶：画中画开着且主窗置顶时，黑壳会盖住小窗朝主窗那一角。开着就
    /// 把视频层和浮层推回去——和 macOS 悬浮窗 .floating 层级同一个契约。
    /// </summary>
    private void OnPlayWindowActivated(object? sender, EventArgs e)
    {
        if (_pipOpen)
        {
            RaisePipAboveMain();
        }
    }

    /// <summary>自检入口（--play-pip-shot）：截图前再收一次 Z 序。</summary>
    internal void RaisePipForShot() => RaisePipAboveMain();

    /// <summary>悬浮窗进度条跳转：和主窗进度条同一条通道（time-pos）。</summary>
    private void SeekPipToRatio(double ratio)
    {
        if (_ipc is null || _duration <= 0)
        {
            return;
        }
        var target = Math.Clamp(ratio * _duration, 0, _duration);
        _ipc.Command("set_property", "time-pos", target);
        _position = target;
        Trace.Write($"pip seek ratio={ratio:0.###} -> {target:0.0}");
    }

    /// <summary>PiP 按钮态：全屏中收掉；开着时提示语换成「关闭画中画」。</summary>
    private void UpdatePipButton()
    {
        PipButton.Visibility = _fullscreen ? Visibility.Collapsed : Visibility.Visible;
        PipButton.ToolTip = _pipOpen ? "关闭画中画" : "画中画";
    }

    // —— 自检：悬停收敛（--play-pip-shot）——

    /// <summary>自检入口（--play-pip-shot）：系统鼠标移进浮层中心 / 移开。
    /// SetCursorPos 只定位光标、不产生鼠标移动事件，补一次 1px 的相对
    /// 移动才能触发 WPF 的 MouseEnter / MouseLeave（按钮淡入 / 淡出）。</summary>
    internal void HoverPipForShot(bool over)
    {
        var hwnd = over
            ? (_pipOverlay is { } overlay ? new WindowInteropHelper(overlay).Handle : IntPtr.Zero)
            : new WindowInteropHelper(this).Handle;
        if (hwnd == IntPtr.Zero || !GetWindowRect(hwnd, out var r))
        {
            return;
        }

        // 矩形已按 over 选好（浮层 / 主窗），取中心即可。
        var target = new Point((r.Left + r.Right) / 2, (r.Top + r.Bottom) / 2);

        SetCursorPos((int)target.X, (int)target.Y);
        NudgeMouse();
        SetCursorPos((int)target.X, (int)target.Y);
        NudgeMouse();
        // 诊断：光标到底落在哪、它下面是哪个窗口——合成移动没到浮层的话，
        // 悬停事件链就只能在真鼠标上验（enter / leave 的 trace 在不在日志里）。
        GetCursorPos(out var cur);
        var under = WindowFromPoint(cur);
        Trace.Write($"hover probe over={over} cursor={cur.X},{cur.Y} under={under} " +
                    $"overlay={(_pipOverlay is { } o ? new WindowInteropHelper(o).Handle : IntPtr.Zero)} " +
                    $"surface={(_surface is { } s ? new WindowInteropHelper(s).Handle : IntPtr.Zero)}");
        if (over)
        {
            // 兜底：直接走 MouseEnter 同一条入口，截图至少能实证悬停态 UI
            // （按钮 + 进度条淡入、点按命中），事件链靠上面的 probe 日志定性。
            _pipOverlay?.ShowHoverForShot();
        }
        else
        {
            // 对称兜底：MouseLeave 在合成输入下同样不触发，直接走淡出入口，
            // unhover 截图才能实证按钮 / 进度条收起。
            _pipOverlay?.HideHoverForShot();
        }
        Trace.Write($"hover pip over={over} target={target.X},{target.Y}");
    }

    private const uint MOUSEEVENTF_MOVE = 0x0001;
    private const uint INPUT_MOUSE = 0;

    [StructLayout(LayoutKind.Sequential)]
    private struct MOUSEINPUT
    {
        public int dx;
        public int dy;
        public uint mouseData;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct INPUT
    {
        public uint type;
        public MOUSEINPUT U;
    }

    [DllImport("user32.dll")]
    private static extern uint SendInput(uint cInputs, INPUT[] pInputs, int cbSize);

    private static void NudgeMouse()
    {
        var input = new INPUT
        {
            type = INPUT_MOUSE,
            U = { dwFlags = MOUSEEVENTF_MOVE, dx = 1, dy = 1 }
        };
        SendInput(1, new[] { input }, Marshal.SizeOf<INPUT>());
    }

    /// <summary>
    /// 自检入口（--play-pip-shot）：截图同一时刻打 Win32 层真相——三个窗口的
    /// 物理矩形 / 可见性 / 置顶样式，外加 EnumWindows 列本进程全部可见顶层窗口。
    /// 桌面截图两张 MD5 相同时分不清「窗口没动」还是「抓图冻结」，rect 日志
    /// 和截图时间戳对得上就能定位。
    /// </summary>
    internal void LogPipWindowTruth(string stage)
    {
        void LogOne(string name, Window? w)
        {
            if (w is null)
            {
                Trace.Write($"truth[{stage}] {name}=null");
                return;
            }

            var hwnd = new WindowInteropHelper(w).Handle;
            if (hwnd == IntPtr.Zero || !GetWindowRect(hwnd, out var r))
            {
                Trace.Write($"truth[{stage}] {name} hwnd={hwnd} visible={w.IsVisible} " +
                            $"wpf=({w.Left:0},{w.Top:0} {w.Width:0}x{w.Height:0})");
                return;
            }

            Trace.Write($"truth[{stage}] {name} hwnd={hwnd} " +
                        $"rect={r.Left},{r.Top} {r.Right - r.Left}x{r.Bottom - r.Top} " +
                        $"visible={IsWindowVisible(hwnd)} topmost={(GetWindowLong(hwnd, GWL_EXSTYLE) & WS_EX_TOPMOST) != 0} " +
                        $"wpf=({w.Left:0},{w.Top:0} {w.Width:0}x{w.Height:0}) state={w.WindowState}");
        }

        LogOne("main", this);
        LogOne("surface", _surface);
        LogOne("overlay", _pipOverlay);

        var pid = GetCurrentProcessIdForShot();
        var lines = new System.Text.StringBuilder();
        EnumWindows((hwnd, _) =>
        {
            GetWindowThreadProcessIdForShot(hwnd, out var wpid);
            if (wpid != pid || !IsWindowVisible(hwnd))
            {
                return true;
            }

            GetWindowRect(hwnd, out var r);
            var title = new System.Text.StringBuilder(256);
            GetWindowText(hwnd, title, title.Capacity);
            var klass = new System.Text.StringBuilder(64);
            GetClassName(hwnd, klass, klass.Capacity);
            lines.AppendLine($"  hwnd={hwnd} rect={r.Left},{r.Top} {r.Right - r.Left}x{r.Bottom - r.Top} " +
                             $"topmost={(GetWindowLong(hwnd, GWL_EXSTYLE) & WS_EX_TOPMOST) != 0} " +
                             $"class={klass} title={title}");
            return true;
        }, IntPtr.Zero);
        Trace.Write($"truth[{stage}] enum visible windows of pid={pid}:\n{lines.ToString().TrimEnd()}");
    }

    private const int GWL_EXSTYLE = -20;
    private const int WS_EX_TOPMOST = 0x00000008;

    private const uint SWP_NOSIZE = 0x0001;
    private const uint SWP_NOMOVE = 0x0002;
    private const uint SWP_NOACTIVATE = 0x0010;

    [DllImport("user32.dll")]
    private static extern bool SetWindowPos(IntPtr hWnd, IntPtr hWndInsertAfter, int x, int y, int cx, int cy, uint uFlags);

    /// <summary>把窗口推进 topmost 带顶部（-1 = HWND_TOPMOST），不抢焦点。</summary>
    private static void RaiseToTopNoActivate(IntPtr hwnd)
    {
        if (hwnd != IntPtr.Zero)
        {
            SetWindowPos(hwnd, new IntPtr(-1), 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE);
        }
    }

    private delegate bool EnumWindowsProc(IntPtr hwnd, IntPtr lParam);

    [DllImport("user32.dll")]
    private static extern bool EnumWindows(EnumWindowsProc proc, IntPtr lParam);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetWindowText(IntPtr hwnd, System.Text.StringBuilder text, int max);

    [DllImport("user32.dll")]
    private static extern int GetWindowLong(IntPtr hwnd, int index);

    [DllImport("kernel32.dll", EntryPoint = "GetCurrentProcessId")]
    private static extern uint GetCurrentProcessIdForShot();

    [DllImport("user32.dll", EntryPoint = "GetWindowThreadProcessId")]
    private static extern uint GetWindowThreadProcessIdForShot(IntPtr hwnd, out uint processId);

    private void OnMinimizeClick(object sender, RoutedEventArgs e)
    {
        if (_surface is null)
        {
            WindowState = WindowState.Minimized;
            return;
        }

        // 两层一起收：只收视频层的话，透明浮层会留在桌面上飘着。
        Hide();
        _surface.WindowState = WindowState.Minimized;
    }

    private void OnMaximizeClick(object sender, RoutedEventArgs e)
    {
        // 出画后「最大化」就是真正的全屏（铺满整块屏幕、盖住任务栏），
        // 和底部全屏按钮同一条路径；还在打开黑底时只铺满工作区。
        if (_ready)
        {
            ToggleFullscreen();
            return;
        }

        ToggleMaximize();
    }

    /// <summary>最大化 = 铺满工作区（不含任务栏），和全屏不是一回事。</summary>
    private void ToggleMaximize()
    {
        if (_fullscreen)
        {
            ExitFullscreen();
            return;
        }

        if (_maximized)
        {
            _maximized = false;
            ApplyBounds(_maximizedFrom.Width > 320 ? _maximizedFrom : MonitorLessRect());
            _fitApplied = false;
            FitWindowToVideo();
        }
        else
        {
            _maximizedFrom = new Rect(Left, Top, Width, Height);
            _maximized = true;
            ApplyBounds(WorkAreaBounds());
        }

        UpdateMaximizeGlyph();
        ShowChrome();
    }

    private void UpdateMaximizeGlyph()
    {
        // E922 = 最大化，E923 = 还原。
        MaximizeGlyph.Text = _maximized || _fullscreen ? "\uE923" : "\uE922";
        MaximizeButton.ToolTip = _maximized || _fullscreen
            ? (_fullscreen && !_maximized ? "退出全屏（回车 / Esc）" : "还原窗口")
            : "最大化（回车进全屏）";
    }

    /// <summary>当前显示器的工作区（去掉任务栏），换算成 DIP。</summary>
    private Rect WorkAreaBounds()
    {
        var handle = new WindowInteropHelper(this).Handle;
        var monitor = MonitorFromWindow(handle == IntPtr.Zero ? IntPtr.Zero : handle, 2);
        var info = new MONITORINFO { cbSize = Marshal.SizeOf<MONITORINFO>() };

        if (monitor == IntPtr.Zero || !GetMonitorInfo(monitor, ref info))
        {
            return new Rect(0, 0, SystemParameters.WorkArea.Width, SystemParameters.WorkArea.Height);
        }

        var dpi = VisualTreeHelper.GetDpi(this);
        var scaleX = dpi.DpiScaleX <= 0 ? 1 : dpi.DpiScaleX;
        var scaleY = dpi.DpiScaleY <= 0 ? 1 : dpi.DpiScaleY;

        return new Rect(
            info.rcWork.Left / scaleX,
            info.rcWork.Top / scaleY,
            (info.rcWork.Right - info.rcWork.Left) / scaleX,
            (info.rcWork.Bottom - info.rcWork.Top) / scaleY);
    }

    private void UpdateFullscreenGlyph()
    {
        // E740 = 进全屏，E73F = 退出全屏。
        FullscreenGlyph.Text = _fullscreen ? "\uE73F" : "\uE740";
        FullscreenButton.ToolTip = _fullscreen
            ? "退出全屏（F11 / 回车 / Esc）"
            : "全屏（F11 / 回车）";

        UpdateMaximizeGlyph();
    }

    private Rect MonitorLessRect()
    {
        var area = MonitorBounds();
        return new Rect(
            area.Left + area.Width * 0.06,
            area.Top + area.Height * 0.06,
            area.Width * 0.88,
            area.Height * 0.88);
    }

    /// <summary>当前窗口所在显示器的整块区域（含任务栏），换算成 DIP。</summary>
    private Rect MonitorBounds()
    {
        var handle = new WindowInteropHelper(this).Handle;
        var monitor = MonitorFromWindow(handle == IntPtr.Zero ? IntPtr.Zero : handle, 1);
        var info = new MONITORINFO { cbSize = Marshal.SizeOf<MONITORINFO>() };

        if (monitor == IntPtr.Zero || !GetMonitorInfo(monitor, ref info))
        {
            return new Rect(0, 0, SystemParameters.PrimaryScreenWidth, SystemParameters.PrimaryScreenHeight);
        }

        var dpi = VisualTreeHelper.GetDpi(this);
        var scaleX = dpi.DpiScaleX <= 0 ? 1 : dpi.DpiScaleX;
        var scaleY = dpi.DpiScaleY <= 0 ? 1 : dpi.DpiScaleY;

        return new Rect(
            info.rcMonitor.Left / scaleX,
            info.rcMonitor.Top / scaleY,
            (info.rcMonitor.Right - info.rcMonitor.Left) / scaleX,
            (info.rcMonitor.Bottom - info.rcMonitor.Top) / scaleY);
    }

    // —— 画面上的鼠标：单击切换控件显隐、1 秒内双击暂停、滚轮音量 ——

    private void OnSurfaceMouseDown(object sender, MouseButtonEventArgs e)
    {
        if (e.ChangedButton != MouseButton.Left)
        {
            return;
        }

        // 打开 / 切集阶段（黑底）：双击最大化还是走系统 ClickCount，1 秒那套
        // 只给「暂停」用；出画后的单击 / 双击在 MouseUp 里按时间戳判。
        if (!_ready && e.ClickCount == 2)
        {
            OnSurfaceDoubleClick();
            e.Handled = true;
            return;
        }

        var point = e.GetPosition(this);

        // 四边 8px：按住改窗口大小（分层窗口不吃系统的 WM_NCHITTEST，自己算）。
        // 盘内菜单期间整块画面都归菜单，贴边 / 顶部也是菜单按钮。
        if (!_fullscreen && !_discMenuKeyForward)
        {
            var edge = HitEdge(point);
            if (edge != DragKind.None)
            {
                BeginDrag(edge, e);
                e.Handled = true;
                return;
            }
        }

        _pressPoint = point;

        // 还没出画：黑底上整块都能拖窗口，单击只是选窗口，不切换暂停。
        if (!_fullscreen && !_ready)
        {
            _pressInTopBar = true;
            BeginDrag(DragKind.Move, e);
            e.Handled = true;
            return;
        }

        // 顶栏那一行按住就是拖窗口，松手也不算「点了画面」。
        if (!_fullscreen && !_discMenuKeyForward && point.Y <= TopBarHeight)
        {
            _pressInTopBar = true;
            BeginDrag(DragKind.Move, e);
            e.Handled = true;
            return;
        }

        _pressInTopBar = false;
    }

    /// <summary>
    /// 画面双击（1 秒内两下）：出画后暂停 / 播放；打开 / 切集阶段（黑底 + 顶栏）
    /// 按 Windows 习惯最大化 / 还原。双击不再切全屏——全屏走全屏按钮 / F11 / 回车。
    /// </summary>
    private void OnSurfaceDoubleClick()
    {
        // 盘内菜单里双击就是连点两次按钮，别顺带切暂停。
        if (_discMenuKeyForward)
        {
            return;
        }

        if (!_ready)
        {
            ToggleMaximize();
            return;
        }

        TogglePause();
        ShowChrome();
    }

    private void OnSurfaceMouseUp(object sender, MouseButtonEventArgs e)
    {
        if (e.ChangedButton != MouseButton.Left)
        {
            return;
        }

        if (_drag != DragKind.None)
        {
            EndDrag();
            return;
        }

        if (_pressInTopBar)
        {
            return;
        }

        // 盘内菜单里只可能是点按钮：菜单期间窗口不能拖、画面也不能暂停，
        // 所以按下 / 抬起之间动了多少都算一次点击（鼠标手一抖不该吞掉点击）。
        if (!_discMenuKeyForward)
        {
            var delta = e.GetPosition(this) - _pressPoint;
            if (Math.Abs(delta.X) > 4 || Math.Abs(delta.Y) > 4)
            {
                return;
            }
        }

        // 盘内菜单：单击是在点菜单按钮，不是「暂停画面」。
        if (_discMenuKeyForward)
        {
            ForwardDiscClick(e.GetPosition(this));
            e.Handled = true;
            return;
        }

        // 点在控制条 / 顶栏 / 右侧面板的空白上：交给它们自己的命中区，
        // 不当成「点画面」，否则点面板会把它自己关掉。
        if (IsChromeSurfaceSource(e.OriginalSource))
        {
            return;
        }

        var point = e.GetPosition(this);
        HandleSurfaceClickUp(point);
        e.Handled = true;
    }

    /// <summary>
    /// 一次「点画面」的判定（MouseUp 已排除拖动 / 顶栏 / 盘内菜单 / 浮层来源）：
    /// 1 秒内两下算双击（播放 / 暂停，并取消还没执行的单击隐藏）；单击切换控件
    /// 显隐——隐藏延迟到双击窗口过期再执行，慢双击也不会被单击抢先收掉控件。
    /// 真实 MouseUp 与巡检探针共用这一条路径。
    /// </summary>
    private void HandleSurfaceClickUp(Point point)
    {
        var tick = Environment.TickCount64;
        var isDoubleClick =
            tick - _lastSurfaceClickTick <= SurfaceDoubleClickMs &&
            Math.Abs(point.X - _lastSurfaceClickPoint.X) <= 16 &&
            Math.Abs(point.Y - _lastSurfaceClickPoint.Y) <= 16;

        if (isDoubleClick)
        {
            _lastSurfaceClickTick = 0;
            // 第二下坐实双击：取消待执行的单击隐藏，控件不能被单击抢先收掉。
            CancelSurfaceChromeHide();
            _chromeSleeping = false;
            OnSurfaceDoubleClick(); // 出画后暂停 / 播放；黑底阶段最大化 / 还原
            return;
        }

        // 单击空白：收掉开着的菜单和右侧面板，不切暂停。暂停要 1 秒内双击。
        _lastSurfaceClickTick = tick;
        _lastSurfaceClickPoint = point;
        CloseOpenMenu();

        CloseSidePanels();

        if (_chromeSleeping)
        {
            // 控件是上一次单击藏起来的（鼠标移动只按位置分区唤出）：这次点击就是
            // 显式交互，全量唤出控件并恢复鼠标移动全量唤出。
            _chromeSleeping = false;
            ShowChrome();
        }
        else if (!_chromeVisible)
        {
            // 控件闲置 / 分区藏起：这次点击全量唤出。
            ShowChrome();
        }
        else
        {
            // 控件正显示：延迟到双击窗口过期再隐藏——期间来了第二下就算双击
            // （播放 / 暂停），隐藏会被取消，单击不会抢在双击前面。
            ScheduleSurfaceChromeHide();
        }
    }

    /// <summary>
    /// 排一次「单击隐藏控件」：<see cref="SurfaceChromeHideDelayMs"/> 后执行，
    /// 期间双击来了就取消。延迟必须盖住双击窗口，见常量注释。
    /// </summary>
    private void ScheduleSurfaceChromeHide()
    {
        _chromeHideGate ??= new DispatcherTimer
        {
            Interval = TimeSpan.FromMilliseconds(SurfaceChromeHideDelayMs),
        };
        _chromeHideGate.Stop();
        _chromeHideGate.Tick -= OnSurfaceChromeHideGate;
        _chromeHideGate.Tick += OnSurfaceChromeHideGate;
        _chromeHideGate.Start();
    }

    private void CancelSurfaceChromeHide() => _chromeHideGate?.Stop();

    private void OnSurfaceChromeHideGate(object? sender, EventArgs e)
    {
        _chromeHideGate?.Stop();

        // 等待期间用户开始操作控件 / 面板（鼠标停在浮层上、正在拖动、菜单开着）：
        // 不收，交给闲置计时器按它自己的规则处理。
        if (ChromeInteractionActive)
        {
            return;
        }

        CloseOpenMenu();
        CloseSidePanels();

        _hideTimer.Stop();
        _chromeVisible = false;
        AnimateChrome(0);
        // 单击藏起：之后鼠标移动只按位置分区唤出（顶部 / 右侧 / 底部），
        // 不再整屏唤出；下一次点击画面 / 按键恢复全量显示。
        _chromeSleeping = true;
    }

    /// <summary>
    /// 这次抬起是不是落在控制条 / 顶栏 / 右侧面板里（含它们的子元素）。面板自己的
    /// 空白处点一下不该被当成「点画面」而把面板收掉。
    /// </summary>
    private bool IsChromeSurfaceSource(object original)
    {
        var node = original as DependencyObject;
        while (node is not null)
        {
            if (node == Chrome || node == TopBar || node == RightActions ||
                node == EpisodePanel || node == ChapterPanel ||
                node == MediaInfoPanel || node == SubtitleStylePanel ||
                node == DanmakuPanel)
            {
                return true;
            }

            node = node is Visual
                ? VisualTreeHelper.GetParent(node)
                : LogicalTreeHelper.GetParent(node);
        }

        return false;
    }

    private void BeginDrag(DragKind kind, MouseEventArgs e)
    {
        _drag = kind;
        _dragOrigin = ScreenPoint();
        _dragBounds = new Rect(Left, Top, Width, Height);
        _dragMoved = false;
        _dragTimer.Start();
    }

    private void EndDrag()
    {
        Trace.Write($"drag end {_drag} moved={_dragMoved} bounds={Left:0},{Top:0},{ActualWidth:0}x{ActualHeight:0}");
        _dragTimer.Stop();
        _drag = DragKind.None;
        _pressInTopBar = false;
    }

    private void OnDragTick(object? sender, EventArgs e)
    {
        if (_drag == DragKind.None)
        {
            _dragTimer.Stop();
            return;
        }

        if ((GetAsyncKeyState(VK_LBUTTON) & 0x8000) == 0)
        {
            EndDrag();
            return;
        }

        ApplyDrag();
    }

    private void ApplyDrag()
    {
        var now = ScreenPoint();
        var dx = now.X - _dragOrigin.X;
        var dy = now.Y - _dragOrigin.Y;

        if (!_dragMoved && Math.Abs(dx) < 3 && Math.Abs(dy) < 3)
        {
            return;
        }

        _dragMoved = true;

        const double minWidth = 480;
        const double minHeight = 270;
        var b = _dragBounds;

        switch (_drag)
        {
            case DragKind.Move:
                b = new Rect(b.X + dx, b.Y + dy, b.Width, b.Height);
                break;

            case DragKind.Left:
            {
                var width = Math.Max(minWidth, b.Width - dx);
                b = new Rect(b.Right - width, b.Y, width, b.Height);
                break;
            }

            case DragKind.Right:
                b = new Rect(b.X, b.Y, Math.Max(minWidth, b.Width + dx), b.Height);
                break;

            case DragKind.Top:
            {
                var height = Math.Max(minHeight, b.Height - dy);
                b = new Rect(b.X, b.Bottom - height, b.Width, height);
                break;
            }

            case DragKind.Bottom:
                b = new Rect(b.X, b.Y, b.Width, Math.Max(minHeight, b.Height + dy));
                break;

            case DragKind.TopLeft:
            {
                var width = Math.Max(minWidth, b.Width - dx);
                var height = Math.Max(minHeight, b.Height - dy);
                b = new Rect(b.Right - width, b.Bottom - height, width, height);
                break;
            }

            case DragKind.TopRight:
            {
                var height = Math.Max(minHeight, b.Height - dy);
                b = new Rect(b.X, b.Bottom - height, Math.Max(minWidth, b.Width + dx), height);
                break;
            }

            case DragKind.BottomLeft:
            {
                var width = Math.Max(minWidth, b.Width - dx);
                b = new Rect(b.Right - width, b.Y, width, Math.Max(minHeight, b.Height + dy));
                break;
            }

            case DragKind.BottomRight:
                b = new Rect(
                    b.X, b.Y,
                    Math.Max(minWidth, b.Width + dx),
                    Math.Max(minHeight, b.Height + dy));
                break;
        }

        ApplyBounds(new Rect(
            Math.Round(b.X), Math.Round(b.Y), Math.Round(b.Width), Math.Round(b.Height)));
    }

    /// <summary>鼠标在哪个边上（8px 以内）；拖动中或全屏时不算。</summary>
    private DragKind HitEdge(Point point)
    {
        if (_fullscreen || _drag != DragKind.None)
        {
            return DragKind.None;
        }

        const double grip = 8;
        var left = point.X <= grip;
        var right = point.X >= ActualWidth - grip;
        var top = point.Y <= grip;
        var bottom = point.Y >= ActualHeight - grip;

        return (left, right, top, bottom) switch
        {
            (true, _, true, _) => DragKind.TopLeft,
            (_, true, true, _) => DragKind.TopRight,
            (true, _, _, true) => DragKind.BottomLeft,
            (_, true, _, true) => DragKind.BottomRight,
            (true, _, _, _) => DragKind.Left,
            (_, true, _, _) => DragKind.Right,
            (_, _, true, _) => DragKind.Top,
            (_, _, _, true) => DragKind.Bottom,
            _ => DragKind.None,
        };
    }

    /// <summary>光标位置（屏幕物理像素）换算成 DIP，拖窗口时以它为准。</summary>
    private Point ScreenPoint()
    {
        if (!GetCursorPos(out var point))
        {
            return new Point(Left, Top);
        }

        var dpi = VisualTreeHelper.GetDpi(this);
        return new Point(
            point.X / (dpi.DpiScaleX <= 0 ? 1 : dpi.DpiScaleX),
            point.Y / (dpi.DpiScaleY <= 0 ? 1 : dpi.DpiScaleY));
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct POINT
    {
        public int X;
        public int Y;
    }

    [DllImport("user32.dll")]
    private static extern bool GetCursorPos(out POINT point);


    private void OnSurfaceWheel(object sender, MouseWheelEventArgs e)
    {
        ChangeVolume(e.Delta > 0 ? 2 : -2);
        ShowChrome();
        e.Handled = true;
    }

    private void OnFullscreenClick(object sender, RoutedEventArgs e) => ToggleFullscreen();

    private void StartMpv()
    {
        if (_started || _hwnd == IntPtr.Zero)
        {
            return;
        }

        _started = true;
        Launch(_current, _startSeconds);
    }

    /// <summary>
    /// 日志里不能出现凭据：Emby 的直链带 `api_key=`，URL 里也可能有 userinfo。
    /// 只保留 scheme://host/path。
    /// </summary>
    private static string RedactUrl(string url)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) ||
            (uri.Scheme != Uri.UriSchemeHttp && uri.Scheme != Uri.UriSchemeHttps))
        {
            return url;
        }

        // GetComponents(SchemeAndServer|Path) 只要 scheme/host/port/path，
        // 天然不带 userinfo 和 query。
        return uri.GetComponents(
            UriComponents.SchemeAndServer | UriComponents.Path, UriFormat.UriEscaped);
    }

    private void Launch(PlaySourceDto source, double? startSeconds)
    {
        // 关闭流程已经开始：任何重试/延迟调用都不该再拉 mpv 起来。
        if (_closed)
        {
            return;
        }
        var launch = Playback.ToLaunch(source, startSeconds);
        // 盘内菜单：URL 是 `bd://`（不带 mpls）才算，必须在拼 ExtraArgs 之前定。
        _discMenu = _isLocalDisc && source.Url.StartsWith("bd://", StringComparison.OrdinalIgnoreCase)
                    && !source.Url.Contains("mpls/", StringComparison.OrdinalIgnoreCase);
        // DVD 镜像：`dvdnav://`，mpv 用 `--dvd-device` 打开盘自己的 DVD 菜单。
        _dvdNav = _isLocalDisc && source.Url.StartsWith("dvdnav://", StringComparison.OrdinalIgnoreCase);
        _discMenuKeyForward = _discMenu || _dvdNav;
        _discMenuSeen = false;
        // 起播时 mpv 会先推一次 `disc-menu-active=false`（属性初值），
        // 那时菜单还没画出来，不能因此把转发关掉（见 OnDiscMenuActiveChanged）。

        if (_isLocalDisc)
        {
            var extra = new List<string>();
            if (_discIsoPath is { Length: > 0 } isoPath)
            {
                if (_dvdNav)
                {
                    // DVD：libdvdnav 自己读 ISO，不用挂成盘符。
                    extra.Add($"--dvd-device={isoPath}");
                    extra.Add("--disc-menu");
                    extra.Add("--input-default-bindings=yes");
                    extra.Add("--input-vo-keyboard=yes");
                }
                else
                {
                    extra.Add($"--bluray-device={isoPath}");
                    // 盘内菜单：libbluray 的 HDMV 导航 + mpv 自己的 IG overlay 渲染
                    // （`discnav` 命令驱动）。菜单里选完，mpv 自己切到正片。
                    if (_discMenu)
                    {
                        extra.Add("--disc-menu");
                        // 快捷键要留给 discnav：上下左右 / 回车都是菜单导航，
                        // 壳自己的 OnKeyDown 会在这期间让路（见 _discMenuKeyForward）。
                        extra.Add("--input-default-bindings=yes");
                        extra.Add("--input-vo-keyboard=yes");
                    }
                }
            }

            launch = launch with
            {
                IsDisc = true,
                ExtraArgs = extra,
            };
        }
        // 同目录外挂字幕：mpv 只认完全相同的文件名，片名是字幕名前缀时
        // （`Movie.2024.srt` ↔ `Movie.2024.1080p.mkv`）要自己找。
        _sidecars = _isLocalDisc
            ? new List<SidecarSubtitle>()
            : SidecarSubtitles.Find(source.Url);
        _sidecarsAdded = false;
        _loggedSidecars = "";
        _pathSeen = false;
        // 新文件的章节还没到：先清掉上一集的章节，章节按钮跟着藏起来。
        _chapters = new();
        _chapterRows = null;
        UpdateChapterButton();
        if (ChapterPanel.Visibility == Visibility.Visible)
        {
            ChapterPanel.Visibility = Visibility.Collapsed;
        }
        if (_sidecars.Count > 0)
        {
            Trace.Write("sidecar subs " + _sidecars.Count + ": " + string.Join(", ",
                _sidecars.Select(item =>
                    $"{item.Language ?? "-"}:{Path.GetFileName(item.Path)}")));
        }

        // 服务端外挂字幕：视频在服务器上，客户端拿不到目录，只能按接口给的
        // 地址下载回本地再 `sub-add`。内嵌字幕不需要（在视频流里）。
        _serverSubs = _isLocalDisc
            ? new List<SubtitleTrackDto>()
            : (source.SubtitleStreams ?? new List<SubtitleTrackDto>())
                .Where(item => item.IsExternal && !string.IsNullOrEmpty(item.Url))
                .ToList();
        _pendingServerSubs = _serverSubs.Count;
        var serverToken = ++_serverSubToken;
        if (_serverSubs.Count > 0)
        {
            Trace.Write("server subs " + _serverSubs.Count + ": " + string.Join(", ",
                _serverSubs.Select(item =>
                    $"{item.Language ?? "-"}:{item.Codec ?? "-"}:{item.Guid}")));
            _ = DownloadServerSubtitlesAsync(source, _serverSubs.ToList(), serverToken);
        }

        _launchStart = launch.StartSeconds;
        _openingBase = launch.StartSeconds;
        _launchAt = DateTime.UtcNow;
        _pendingIntroSkip = null;
        _danmakuCount = 0;
        _danmakuDisplay.Clear();
        _danmakuSample = default;
        _danmakuEpisodeId = 0;
        _danmakuReloadTimer.Stop();
        _danmakuReloadCts?.Cancel();
        _videoAspect = 0;
        _videoWidth = 0;
        _videoHeight = 0;
        _fitApplied = false;
        _bufferedPosition = 0;
        _dvProfile = 0;
        _dvElType = null;
        _doviProbeStarted = false;
        _transfer = "";
        _videoCodec = "";
        _videoFps = 0;
        _videoBitrate = 0;
        UpdateSeekBars();
        SkipOutroButton.Visibility = Visibility.Collapsed;
        ShowOpeningCover();

        // 起播点落在片头里才跳；续播点已经在片头后面就不动。
        if (_markers.IntroEnd is { } intro && intro > 1)
        {
            var total = source.DurationSeconds > 0 ? source.DurationSeconds : _duration;
            if ((total <= 0 || intro < total - 1) && launch.StartSeconds < intro - 0.5)
            {
                _pendingIntroSkip = intro;
            }
        }

        Trace.Write($"mpv start url={RedactUrl(launch.Url)} headers={launch.Headers?.Count ?? 0} " +
                    $"start={launch.StartSeconds} resume={source.PositionSeconds} " +
                    $"aspect={_aspect.Key()} introSkip={_pendingIntroSkip?.ToString("0") ?? "-"} " +
                    $"buffer={MpvBackend.BufferSizeMb}MiB");

        try
        {
            _audioPrefsApplied = false;
            _subtitlePrefsApplied = false;
            _secondaryPrefsApplied = false;
            _openingPaused = PauseUntilFirstFrame;
            _openingReleasePending = false;
            _mpv.Start(_hwnd, launch);

            // mpv 的子窗口是异步建出来的：先试一次，再补一次。
            _surface?.Host.AttachMpvChild();
            _ = Task.Delay(800).ContinueWith(_ => Dispatcher.BeginInvoke(() =>
                _surface?.Host.AttachMpvChild()));
        }
        catch (Exception ex)
        {
            Trace.Write("mpv start failed: " + ex.Message);
            // MpvProcess.Start 在 Stop 之前就做存在性检查并抛异常（文件被删/挂载掉线），
            // 这时上一集的 mpv 还活着，而 _ipc 已置 null：不停掉的话声音继续放且壳控制不了。
            _mpv.Stop();
            ShowError(ex.Message);
            return;
        }

        // 首帧一直不来（慢网络 / 解码卡住）就放开播放，宁可声画不同步也别卡住。
        // 12 秒而不是 4 秒：一个 1.6 MB 的 HLS 分片在慢 CDN 上能下 6 秒，4 秒就把
        // 还在正常下载的起播判死，用户看到的是「点开就退」。
        _openingGate?.Stop();
        if (_openingPaused)
        {
            _openingGate = new DispatcherTimer { Interval = TimeSpan.FromSeconds(12) };
            _openingGate.Tick += (_, _) =>
            {
                _openingGate?.Stop();
                ReleaseOpeningPause("timeout");
            };
            _openingGate.Start();
        }

        _ = AttachIpcAsync();
        if (!_isLocalDisc)
        {
            _ = LoadMediaInfoAsync(source.ItemId);
        }
    }

    private async Task AttachIpcAsync()
    {
        var session = ++_session;
        var ready = _mpv.ControlReady;
        var ipc = _mpv.Control;
        if (ready is null || ipc is null)
        {
            return;
        }

        if (!await ready.ConfigureAwait(true) || session != _session)
        {
            if (session != _session)
            {
                return;
            }

            // 起播时 mpv 停在第一帧，控制通道没连上就没人能放开它：
            // 与其留个永远不动的黑屏，不如报错让用户重试。
            Trace.Write("ipc connect failed");
            _mpv.Stop();
            ShowError("播放器控制通道没连上，请重试。");
            return;
        }

        _ipc = ipc;

        // 超时兜底可能在 IPC 连上前就请求放开（那时命令发不出去），只在这种
        // 确实请求过的情况下补发。正常起播仍要等 vo-configured / 首帧——
        // 这里无条件 unpause 会让声音抢在画面前面（--pause=yes 就是为了防这个）。
        if (_openingReleasePending)
        {
            ReleaseOpeningPause("ipc-ready");
        }

        // 两个后端起播时都只带了全局样式；按影片覆盖通过同一条 IPC 再推一次。
        ApplySubtitleStyleForItem();

        ipc.PropertyChanged += (name, value) =>
        {
            if (session == _session)
            {
                OnMpvProperty(session, name, value);
            }
        };

        ipc.Disconnected += () => Dispatcher.BeginInvoke(() =>
        {
            if (session != _session || _eof)
            {
                return;
            }

            Close();
        });

        foreach (var name in new[]
                 {
                     "time-pos", "duration", "path", "pause", "volume", "mute", "eof-reached",
                     "track-list", "cache-speed", "speed", "hwdec",
                     "width", "height", "video-params/aspect", "demuxer-cache-time",
                     "audio-device-list", "audio-device", "audio-spdif",
                     "target-colorspace-hint", "current-tracks/video", "video-params",
                     "vo-configured", "video-frame-info", "estimated-vf-fps", "video-bitrate",
                     "paused-for-cache", "disc-menu-active", "sid", "secondary-sid",
                     // 章节快照：注册即推一次当前值，文件加载完（FILE_LOADED）
                     // mpv 会对所有订阅属性做值比对再推一次——章节不可变，
                     // 一次快照就够；无章节推空数组，天然降级。
                     "chapter-list",
                 })
        {
            ipc.Observe(name);
        }

        // 换集 / 片尾倒回都会重启 mpv，声音和倍速得自己带过去。
        ipc.Command("set_property", "volume", (int)Math.Round(Volume.Value));
        if (_speed > 0 && Math.Abs(_speed - 1) > 0.001)
        {
            ipc.Command("set_property", "speed", _speed);
        }

        if (_muted)
        {
            ipc.Command("set_property", "mute", true);
        }

        ApplyAspect();
        _ = LoadDanmakuAsync();
    }

    private void OnMpvProperty(int session, string name, JsonElement value)
    {
        Dispatcher.BeginInvoke(() =>
        {
            // 上一集排队的回调可能在新一集 Launch 之后才跑到：预取命中时切集
            // 是同步完成的，旧集的 time-pos / video-frame-info 会把新集的
            // _ready 提前置 true、并以 _ipc is null 请求放开暂停。按会话丢弃。
            if (session != _session)
            {
                return;
            }

            switch (name)
            {
                case "time-pos" when value.ValueKind == JsonValueKind.Number:
                    _position = value.GetDouble();
                    // 小误差在几百毫秒内渐进吸收，不再每 41ms 把弹幕位置直接拉一下；
                    // seek / 回跳 / 误差过大由 Follow 内部硬重锚。
                    _danmakuSample = _danmakuSample.Follow(_position, _paused, _lastSpeed);
                    DanmakuOverlay.Sample = _danmakuSample;
                    // 播放中由帧时钟重画，这里不再重复 Invalidate；暂停时不走帧时钟，需要主动踢一脚。
                    if (_paused)
                    {
                        DanmakuOverlay.Refresh();
                    }
                    // 首帧判定看播放位置有没有真的往前走：慢网络下 mpv 会先报续播点
                    // （或者 0），但一帧都还没出来，这时收黑底就会透出桌面。
                    if (!_ready && !OpeningHold && _position > _openingBase + 0.5)
                    {
                        FinishOpening("position");
                    }
                    TraktStartIfNeeded();
                    UpdatePositionUi(throttle: true);
                    // 画中画开着时主窗已收起，进度只看悬浮窗的进度条。
                    if (_pipOpen && _pipOverlay is { } pipOverlay)
                    {
                        pipOverlay.SetProgress(_position, _duration);
                    }
                    ApplyPendingIntroSkip();
                    UpdateOutroPrompt();
                    MaybePrefetchNextEpisode();
                    break;

                case "duration" when value.ValueKind == JsonValueKind.Number:
                    _duration = value.GetDouble();
                    if (_duration > 0)
                    {
                        Seek.Maximum = _duration;
                        DurationText.Text = Format(_duration);
                        UpdateSeekBars();
                    }
                    break;

                case "demuxer-cache-time":
                    _bufferedPosition = value.ValueKind == JsonValueKind.Number
                        ? value.GetDouble()
                        : 0;
                    UpdateSeekBars(throttle: true);
                    break;

                case "audio-device-list" when value.ValueKind == JsonValueKind.Array:
                    _audioDevices = value.EnumerateArray()
                        .Select(device => (
                            Name: device.TryGetProperty("name", out var name)
                                ? name.GetString() ?? ""
                                : "",
                            Description: device.TryGetProperty("description", out var desc)
                                ? desc.GetString() ?? ""
                                : ""))
                        .Where(device => device.Name.Length > 0)
                        .ToList();
                    break;

                case "audio-device" when value.ValueKind == JsonValueKind.String:
                    _audioDevice = value.GetString() ?? "";
                    break;

                case "audio-spdif" when value.ValueKind == JsonValueKind.String:
                    _audioPassthrough = !string.IsNullOrWhiteSpace(value.GetString());
                    break;

                case "target-colorspace-hint" when value.ValueKind is JsonValueKind.True or JsonValueKind.False:
                    _hdrPassthrough = value.GetBoolean();
                    break;

                case "current-tracks/video" when value.ValueKind == JsonValueKind.Object:
                    // mpv 只在轨道对象里给 DV profile，没有 FEL/MEL（那要侧路解析 RPU）。
                    // 8.1 这类带小数的值按四舍五入取整，裸 GetInt32 会抛。
                    _dvProfile = Int(value, "dolby-vision-profile") ?? 0;
                    _videoCodec = Str(value, "codec") ?? "";
                    UpdateChips();
                    ProbeDolbyVisionIfNeeded();
                    break;

                case "estimated-vf-fps" when value.ValueKind == JsonValueKind.Number:
                    _videoFps = value.GetDouble();
                    UpdateChips();
                    break;

                case "video-bitrate" when value.ValueKind == JsonValueKind.Number:
                    _videoBitrate = value.GetDouble();
                    UpdateChips();
                    break;

                case "vo-configured" when value.ValueKind is JsonValueKind.True or JsonValueKind.False:
                    // 起播时 mpv 是暂停的，VO 就绪后再放开：声音不会抢在画面前面。
                    if (value.GetBoolean() && !_ready && !OpeningHold)
                    {
                        ReleaseOpeningPause("vo-ready");
                    }
                    break;

                case "video-frame-info" when value.ValueKind == JsonValueKind.Object:
                    // 这个属性只有 VO 真正拿到一帧后才出现，比等 time-pos 走 0.5 秒
                    // 早约半秒。放开暂停后它和声音几乎同时到，正好收黑底。
                    if (!_ready && !OpeningHold)
                    {
                        FinishOpening("first-frame");
                    }
                    break;

                case "video-params" when value.ValueKind == JsonValueKind.Object:
                    // mpv 把传递函数放在 gamma 里（pq / hlg / bt.1886），没有 transfer 字段。
                    _transfer =
                        value.TryGetProperty("gamma", out var gamma) &&
                        gamma.ValueKind == JsonValueKind.String
                            ? gamma.GetString() ?? ""
                            : value.TryGetProperty("transfer", out var transfer) &&
                              transfer.ValueKind == JsonValueKind.String
                                ? transfer.GetString() ?? ""
                                : "";
                    UpdateChips();
                    break;

                case "disc-menu-active":
                    // 盘内菜单的显示 / 收起：收起后把快捷键还给壳。
                    OnDiscMenuActiveChanged(value.ValueKind == JsonValueKind.True);
                    break;

                case "pause" when value.ValueKind is JsonValueKind.True or JsonValueKind.False:
                    _paused = value.GetBoolean();
                    // 弹幕锚点跟着暂停 / 恢复重采样：冻结在当前媒体时间，恢复时不回跳。
                    _danmakuSample = _danmakuSample.Restamp(_paused, null);
                    DanmakuOverlay.Sample = _danmakuSample;
                    DanmakuOverlay.Refresh();
                    PlayPauseGlyph.Text = _paused ? "\uE768" : "\uE769";
                    TraktPauseOrResume(_paused);
                    RefreshSleepBlocker();
                    break;

                case "paused-for-cache" when value.ValueKind is JsonValueKind.True or JsonValueKind.False:
                    SetBuffering(value.GetBoolean());
                    break;

                case "mute" when value.ValueKind is JsonValueKind.True or JsonValueKind.False:
                    _muted = value.GetBoolean();
                    TopMuteGlyph.Visibility = _muted ? Visibility.Visible : Visibility.Collapsed;
                    break;

                case "cache-speed" when value.ValueKind == JsonValueKind.Number:
                    // 刚起播或本地缓存时速度是 0，这时候没必要显示。
                    var megaBytes = value.GetDouble() / 1024 / 1024;
                    SpeedText.Text = $"{megaBytes:0.0} MB/s";
                    _cacheSpeed = megaBytes;
                    // 窄窗不显示：四个系统尺寸的窗口按钮已经很占地方。
                    var showSpeed = megaBytes >= 0.05 && !_compactChrome;
                    if (showSpeed != (SpeedText.Visibility == Visibility.Visible))
                    {
                        // 只在显示状态变化时记一行，不然每秒一条会把 player.log 刷满。
                        Trace.Write($"cache speed {(showSpeed ? "show" : "hide")} {megaBytes:0.00} MB/s");
                    }

                    SpeedText.Visibility = showSpeed
                        ? Visibility.Visible
                        : Visibility.Collapsed;
                    break;

                case "speed" when value.ValueKind == JsonValueKind.Number:
                    _lastSpeed = value.GetDouble();
                    _speed = _lastSpeed;
                    // 倍速变化重采样：外推按新倍速走。
                    _danmakuSample = _danmakuSample.Restamp(null, _lastSpeed);
                    DanmakuOverlay.Sample = _danmakuSample;
                    DanmakuOverlay.Refresh();
                    SpeedGlyph.Text = $"{_lastSpeed:0.##}×";
                    break;

                case "hwdec" when value.ValueKind == JsonValueKind.String:
                    _hardwareDecode = value.GetString() is not ("no" or "");
                    UpdateChips();
                    break;

                case "width" when value.ValueKind == JsonValueKind.Number:
                    // 这个分支的 value 本身就是数字，不能按「对象属性」去取。
                    if (value.TryGetInt32(out var width))
                    {
                        _videoWidth = width;
                        UpdateVideoAspect();
                    }
                    break;

                case "height" when value.ValueKind == JsonValueKind.Number:
                    if (value.TryGetInt32(out var height))
                    {
                        _videoHeight = height;
                        UpdateVideoAspect();
                    }
                    break;

                case "video-params/aspect" when value.ValueKind == JsonValueKind.Number:
                    // 旋转过的视频（1920x1080 + rotate=90）宽高是编码尺寸，
                    // 这个属性才是 mpv 实际显示的宽高比。
                    SetVideoAspect(value.GetDouble());
                    break;

                case "track-list":
                    ParseTracks(value);
                    break;

                // 主字幕 id 以 mpv 的 `sid` 为准：`track-list` 里的 `selected`
                // 会把辅字幕也算进去（双字幕时两条都是 selected）。
                case "sid":
                    _primarySubtitleId = TrackIdFrom(value);
                    _loggedSubtitle = -2;
                    break;

                case "secondary-sid":
                    if (TrackIdFrom(value) <= 0 && _secondarySubtitleId >= 0)
                    {
                        // 槽位被 mpv 自己清了（换集 / 弹幕让位），状态跟着走。
                        _secondarySubtitleId = -1;
                    }
                    break;

                case "path":
                    // 文件加载完才加同目录字幕：连上管道就加会被 mpv 丢掉。
                    if (value.ValueKind == JsonValueKind.String &&
                        !string.IsNullOrEmpty(value.GetString()))
                    {
                        _pathSeen = true;
                        AddSidecarSubtitlesOnce();
                    }

                    break;

                case "chapter-list":
                    // 章节快照（文件加载完 mpv 会值比对重推）；无章节是空数组，
                    // 解析出来就是空清单，章节按钮藏起来，交互与现状一致。
                    _chapters = Chapters.Parse(value);
                    UpdateChapterButton();
                    if (ChapterPanel.Visibility == Visibility.Visible)
                    {
                        RenderChapterList();
                        ScrollChapterListToCurrent();
                    }

                    if (_chapters.Count > 0)
                    {
                        Trace.Write($"chapters={_chapters.Count}");
                    }

                    break;

                case "eof-reached" when value.ValueKind is JsonValueKind.True or JsonValueKind.False:
                    _eof = value.GetBoolean();
                    RefreshSleepBlocker();
                    if (_eof)
                    {
                        HandleEof();
                    }
                    break;
            }
        });
    }

    private void HandleEof()
    {
        // 起播几秒内就 EOF、且从没拿到时长：多半是源站拒了请求（豆瓣 CDN
        // 对非浏览器 UA 回 418 之类），不是真播完。留在窗口上报错让用户
        // 重试，别让用户看到「点开就闪退」。
        var instant = (DateTime.UtcNow - _launchAt).TotalSeconds < 3;
        if (instant && _duration <= 0)
        {
            Trace.Write("eof before duration known -> error");
            _mpv.Stop();
            ShowError("播放失败：视频源拒绝了播放请求，请重试。");
            return;
        }

        // 续播点正好停在片尾（「已看完」的记录）：mpv 一加载就 EOF，
        // 这时候不该当成播完 —— 电影会当场关窗、剧集会立刻跳下一集。
        // 从头放一遍才是用户点开这部片的本意。
        if (instant && _launchStart > 0 && _duration > 0 && _launchStart >= _duration - 2)
        {
            Trace.Write($"eof at resume point start={_launchStart:0} dur={_duration:0} -> restart");
            _eof = false;
            _ipc = null;
            _position = 0;
            Seek.Value = 0;
            Launch(_current, 0);
            return;
        }

        // 早 EOF（CDN 截断 / 源站抽风）：远没播到片尾就断了，同一地址从断点
        // 重载一次——临时链接几分钟内有效，多半能接上；再断就按播完处理。
        if (!instant && _earlyEofRetries < 1 && _duration > 0
            && _position < _duration - 5 && !string.IsNullOrEmpty(_current?.Url))
        {
            _earlyEofRetries++;
            Trace.Write($"early eof pos={_position:0.0} dur={_duration:0.0} -> reload");
            _eof = false;
            Launch(_current, _position);
            return;
        }

        // 播完也要给服务端一个 Stopped，位置写片尾（Emby 会顺手标已看完）。
        ReportProgress(EffectiveDuration, EffectiveDuration, stopped: true);
        // Trakt：播完按 100% 报，才会记成已看。
        TraktStop(100);

        if (_sleepAtEof)
        {
            _sleepAtEof = false;
            Trace.Write("sleep at end of episode -> close");
            Close();
            return;
        }

        _ = AdvanceOrCloseAsync();
    }

    /// <summary>
    /// 本集快播完时把下一集的地址取好并预热连接（设置 → 播放 →「预加载下一集」）。
    /// time-pos 每次都调，由 <see cref="NextEpisodePrefetch"/> 自己保证同一集只跑一份。
    /// </summary>
    private void MaybePrefetchNextEpisode()
    {
        if (_isLocalDisc || _eof || _sleepAtEof || _closed || _playlist.Count == 0)
        {
            return;
        }

        if (!AppServices.Instance.Settings.PrefetchNextEpisode)
        {
            return;
        }

        var total = EffectiveDuration;
        if (total <= 0 || _position <= 0)
        {
            return;
        }

        // 自检：DVPLAYER_PREFETCH_TEST=1 时把阈值放大，起播就触发预取。
        var lead = Environment.GetEnvironmentVariable("DVPLAYER_PREFETCH_TEST") == "1"
            ? 1_000_000
            : NextEpisodePrefetch.LeadSeconds;

        // 设了「跳过片尾曲」的片尾开始时间：到点就会跳到末尾接下一集，
        // 本集的实际剩余时长要按片尾起点算，不能按整片长。
        var endPoint = total;
        var hasOutro = false;
        if (_markers.OutroStart is { } outro && outro > 1 && outro < total - 1)
        {
            endPoint = outro;
            hasOutro = true;
        }

        var remaining = endPoint - _position;
        if (remaining > lead)
        {
            return;
        }

        // 没有片尾标记时保留「起播前 3 秒不预取」的保护；有标记且已经播进
        // 片尾，说明马上就会跳走，这时立刻取。
        if (!hasOutro && remaining < 3)
        {
            return;
        }

        var index = _playlist.FindIndex(episode => episode.Id == _itemId);
        if (index < 0 || index + 1 >= _playlist.Count)
        {
            return;
        }

        var next = _playlist[index + 1].Id;
        if (NextEpisodePrefetch.Prefetch(next))
        {
            Trace.Write($"[Prefetch] trigger item={Short(next)} pos={_position:0} " +
                        $"total={total:0} end={endPoint:0} remaining={remaining:0}");
        }
    }

    private static string Short(string itemId) =>
        itemId[..Math.Min(8, itemId.Length)];

    /// <summary>
    /// 优先接当前列表的下一集；列表结束后才尝试源指定的续作。
    /// </summary>
    private async Task AdvanceOrCloseAsync()
    {
        // 原盘的标题是正片 / 花絮，不是剧集：播完这一段就收工，
        // 不自动跳到下一个标题。想换标题在右侧面板里点。
        if (_isLocalDisc)
        {
            Trace.Write($"eof disc {_itemId} -> close (titles={_playlist.Count})");
            Close();
            return;
        }

        var index = _playlist.FindIndex(episode => episode.Id == _itemId);
        if (index >= 0 && index + 1 < _playlist.Count)
        {
            Trace.Write($"eof {_itemId} -> next {_playlist[index + 1].Id}");
            await SwitchToAsync(_playlist[index + 1].Id);
            return;
        }

        if (AppServices.Instance.Core is { } core && Playlists.IsCustomItem(_itemId))
        {
            var seq = _switchSeq;
            var itemId = _itemId;
            var next = index >= 0 ? _playlist[index].NextItemId : null;
            if (string.IsNullOrWhiteSpace(next))
            {
                var result = await Task.Run(() => core.ItemDetail(itemId));
                if (_closed || _closeFadeRunning || !_eof || seq != _switchSeq) return;
                // 查询详情时，后台补页可能已经带回了同一季的下一集。
                index = _playlist.FindIndex(episode => episode.Id == itemId);
                if (index >= 0 && index + 1 < _playlist.Count)
                {
                    await SwitchToAsync(_playlist[index + 1].Id);
                    return;
                }

                if (!result.Ok) Trace.Write("continuation detail unavailable");
                next = result.Data?.NextItemId ?? (index >= 0 ? _playlist[index].NextItemId : null);
            }

            if (!string.IsNullOrWhiteSpace(next) && next != itemId && !_playlist.Any(e => e.Id == next))
            {
                await SwitchToAsync(next, continuation: true);
                return;
            }
        }

        Trace.Write($"eof {_itemId} -> close (playlist={_playlist.Count})");
        Close();
    }

    private async Task LoadContinuationPlaylistAsync(string itemId, int seq)
    {
        if (AppServices.Instance.Core is not { } core) return;
        var detail = await Task.Run(() => core.ItemDetail(itemId));
        if (_closed || _closeFadeRunning || seq != _switchSeq || !detail.Ok ||
            detail.Data?.ParentId is not { Length: > 0 } parentId) return;

        var playlist = await Playlists.LoadAsync(core, parentId);
        if (_closed || _closeFadeRunning || seq != _switchSeq) return;
        SetPlaylist(playlist.Items, playlist.Title, partial: !playlist.Complete);
    }

    /// <summary>mpv 的轨道清单：音轨 / 字幕菜单和「按详情页的选择播放」都读它。</summary>
    /// <summary>安全读取字符串属性：mpv 在某些情况下给 null / 别的类型，裸 GetString 会抛。</summary>
    private static string? Str(JsonElement obj, string name) =>
        obj.ValueKind == JsonValueKind.Object &&
        obj.TryGetProperty(name, out var element) && element.ValueKind == JsonValueKind.String
            ? element.GetString()
            : null;

    /// <summary>安全读取整数属性；8.1 这种带小数的数字按四舍五入取整。</summary>
    private static int? Int(JsonElement obj, string name) =>
        obj.ValueKind == JsonValueKind.Object &&
        obj.TryGetProperty(name, out var element) && element.ValueKind == JsonValueKind.Number
            ? element.TryGetInt32(out var exact)
                ? exact
                : element.TryGetDouble(out var approx) ? (int)Math.Round(approx) : null
            : null;

    /// <summary>mpv 属性里的轨道 id（数字，或 "no" 表示关）。</summary>
    private static int TrackIdFrom(JsonElement value)
    {
        if (value.ValueKind == JsonValueKind.Number && value.TryGetInt32(out var id))
        {
            return id;
        }

        return -1;
    }

    /// <summary>
    /// 服务端外挂字幕：按接口地址逐张下载到缓存，再交给 mpv。
    /// 失败只记日志，不挡视频起播。
    /// </summary>
    private async Task DownloadServerSubtitlesAsync(PlaySourceDto source,
        List<SubtitleTrackDto> tracks, int token)
    {
        foreach (var track in tracks)
        {
            var path = await DownloadServerSubtitleAsync(track, source);
            await Dispatcher.InvokeAsync(() =>
            {
                if (token != _serverSubToken || _closed)
                {
                    return;
                }

                _pendingServerSubs = Math.Max(0, _pendingServerSubs - 1);
                if (!string.IsNullOrEmpty(path))
                {
                    // 服务端只给 `chs` / `cht`，菜单上补一个能区分的简体 / 繁体。
                    var label = track.Language?.ToLowerInvariant() switch
                    {
                        "chs" => "简体",
                        "cht" => "繁体",
                        _ => null,
                    };
                    _sidecars.Add(new SidecarSubtitle(path, track.Language, label));
                    if (_pathSeen)
                    {
                        _ipc?.Command("sub-add", path.Replace('\\', '/'), "auto");
                    }

                    Trace.Write($"server subtitle {Path.GetFileName(path)} " +
                                $"lang={track.Language ?? "-"}");
                }

                ApplyTrackPrefs();
            });
        }
    }

    private static async Task<string?> DownloadServerSubtitleAsync(
        SubtitleTrackDto track, PlaySourceDto source)
    {
        if (string.IsNullOrEmpty(track.Url))
        {
            return null;
        }

        using var handler = new HttpClientHandler();
        if (!string.IsNullOrEmpty(source.Proxy))
        {
            handler.Proxy = new System.Net.WebProxy(
                source.Proxy.Contains("://", StringComparison.Ordinal)
                    ? source.Proxy
                    : "http://" + source.Proxy);
            handler.UseProxy = true;
        }

        using var http = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(20) };
        using var request = new HttpRequestMessage(HttpMethod.Get, track.Url);
        foreach (var header in source.Headers)
        {
            request.Headers.TryAddWithoutValidation(header.Name, header.Value);
        }

        try
        {
            using var response = await http.SendAsync(request);
            if (!response.IsSuccessStatusCode)
            {
                Trace.Write($"server subtitle failed {(int)response.StatusCode} " +
                            $"guid={track.Guid}");
                return null;
            }

            var data = await response.Content.ReadAsByteArrayAsync();
            if (data.Length == 0)
            {
                return null;
            }

            var ext = Path.GetExtension(new Uri(track.Url).AbsolutePath).TrimStart('.');
            if (string.IsNullOrEmpty(ext))
            {
                ext = "srt";
            }

            var folder = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "dvplayer", "cache", "subtitles");
            Directory.CreateDirectory(folder);
            var name = string.Concat($"server-{source.ItemId}-{track.Guid}".Select(ch =>
                char.IsLetterOrDigit(ch) || ch is '.' or '-' or '_' ? ch : '_'));
            var path = Path.Combine(folder, $"{name}.{ext}");
            await File.WriteAllBytesAsync(path, data);
            return path;
        }
        catch (Exception error)
        {
            Trace.Write("server subtitle error " + error.Message);
            return null;
        }
    }

    /// <summary>
    /// 同目录外挂字幕交给 mpv：`sub-add` 必须在文件加载后发，
    /// 太早（刚连上控制通道）会被静默丢掉。
    /// </summary>
    private void AddSidecarSubtitlesOnce()
    {
        if (_sidecarsAdded || _sidecars.Count == 0)
        {
            return;
        }

        _sidecarsAdded = true;
        foreach (var sub in _sidecars)
        {
            _ipc?.Command("sub-add", sub.Path.Replace('\\', '/'), "auto");
        }
    }

    private void ParseTracks(JsonElement value)
    {
        if (value.ValueKind != JsonValueKind.Array)
        {
            return;
        }

        _audioTracks.Clear();
        _subtitleTracks.Clear();

        var subtitles = new List<MpvTrack>();

        foreach (var track in value.EnumerateArray())
        {
            var type = Str(track, "type");
            if (type is not ("audio" or "sub"))
            {
                continue;
            }

            var external = Str(track, "external-filename");
            var item = new MpvTrack(
                Int(track, "id") ?? 0,
                type,
                Str(track, "lang"),
                Str(track, "title"),
                Str(track, "codec"),
                Int(track, "demux-channel-count"),
                track.TryGetProperty("selected", out var selected) &&
                selected.ValueKind == JsonValueKind.True,
                external,
                // 内核轨的外挂标记（mpv `external`）：与 macOS / Android 同一信息源。
                track.TryGetProperty("external", out var externalFlag) &&
                externalFlag.ValueKind == JsonValueKind.True);

            // 外挂字幕的语言写在我们找到的那条记录里（mpv 只会从文件名猜，
            // `Movie.chs.srt` 这种它认不出）。认不出语言时标题写「外挂」，
            // 别把文件名里的 `eng.srt` 当成标题。
            if (type == "sub" && external is { Length: > 0 })
            {
                var sidecar = _sidecars.FirstOrDefault(candidate =>
                    SidecarSubtitles.SamePath(candidate.Path, external));
                if (sidecar is not null)
                {
                    item = new MpvTrack(item.Id, item.Type, sidecar.Language,
                        sidecar.Title ?? (sidecar.Language is null ? "外挂" : ""),
                        item.Codec, item.Channels, item.Selected, item.ExternalFilename,
                        item.IsExternal);
                }
            }

            if (type == "audio")
            {
                _audioTracks.Add(item);
            }
            else
            {
                subtitles.Add(item);
            }
        }

        // 弹幕走 UI 覆盖层，不再挂 mpv 字幕轨：字幕菜单里不会出现弹幕。
        _subtitleTracks.AddRange(subtitles);

        // 主字幕以 `sid` 为准；`track-list` 的 `selected` 在双字幕时会把辅字幕也算进来。
        // 只在 `sid` 还没有值（或那条轨已经不在了）时才用它兜底。
        if (!_subtitleTracks.Any(t => t.Id == _primarySubtitleId))
        {
            _primarySubtitleId = _subtitleTracks.FirstOrDefault(t => t.Selected)?.Id ?? -1;
        }

        // 辅字幕那条轨不在了（换集 / 重新加载字幕）：清掉状态，别让菜单勾着一个幽灵。
        if (_secondarySubtitleId >= 0 && !_subtitleTracks.Any(t => t.Id == _secondarySubtitleId))
        {
            _secondarySubtitleId = -1;
        }

        // 有一条字幕被选中时记一笔，用来确认自动选字幕真的生效。
        if (_subtitleTracks.FirstOrDefault(t => t.Id == _primarySubtitleId) is { } chosen &&
            chosen.Id != _loggedSubtitle)
        {
            _loggedSubtitle = chosen.Id;
            Trace.Write($"subtitle selected id={chosen.Id} lang={chosen.Language} " +
                        $"title={chosen.Title}");
        }

        // 外挂轨的语言 / 标题是壳补的：记一行方便回归（菜单标签由同一份数据得出）。
        var sidecars = string.Join(";", _subtitleTracks
            .Where(track => track.ExternalFilename is { Length: > 0 })
            .Select(track =>
                $"{track.Id}|{track.Language ?? "-"}|{track.Title ?? "-"}"));
        if (sidecars.Length > 0 && sidecars != _loggedSidecars)
        {
            _loggedSidecars = sidecars;
            Trace.Write("sidecar tracks " + sidecars);
        }

        // 每次轨道清单更新都试一次，内部按音轨 / 字幕各自只套用一次。
        // 外挂字幕常比音轨晚到，字幕没出现时不能把「已套用」标记掉。
        ApplyTrackPrefs();
    }

    /// <summary>详情页选了音轨 / 字幕，起播后立刻切过去。</summary>
    private void ApplyTrackPrefs()
    {
        if (_ipc is null)
        {
            return;
        }

        if (!_audioPrefsApplied && _audioTracks.Count > 0)
        {
            _audioPrefsApplied = true;
            var audioPref = TrackPrefs.AudioPref(_itemId);
            if (audioPref.Index >= 0 && MatchAudioTrack(audioPref) is { } audio)
            {
                _ipc.Command("set_property", "aid", audio.Id);
            }
        }

        if (!_subtitlePrefsApplied)
        {
            ApplyPrimaryTrackPrefs();
        }

        // 主字幕定下来后再恢复辅字幕；用同一条让位 / 样式逻辑，别另写一套。
        if (_subtitlePrefsApplied)
        {
            RestoreSecondarySubtitlePref();
        }
    }

    /// <summary>音轨：下标还在就照下标，轨序变了用落盘的语言重新认。</summary>
    private MpvTrack? MatchAudioTrack(TrackPrefs.TrackIdentity pref)
    {
        var indexed = pref.Index >= 0 && pref.Index < _audioTracks.Count
            ? _audioTracks[pref.Index]
            : null;
        if (indexed is not null && SameLanguage(pref.Language, indexed.Language))
        {
            return indexed;
        }

        if (!string.IsNullOrWhiteSpace(pref.Language))
        {
            var byLanguage = _audioTracks.FirstOrDefault(track =>
                SameLanguage(pref.Language, track.Language));
            if (byLanguage is not null)
            {
                return byLanguage;
            }
        }

        return indexed;
    }

    /// <summary>
    /// 字幕轨的稳定身份：mpv 没给语言 / 标题时借服务端媒体信息补，
    /// 和字幕菜单里显示的那套保持一致（原盘 remux 常常只有容器标题）。
    /// </summary>
    private (string? Language, string? Title) SubtitleIdentity(int index)
    {
        if (index < 0 || index >= _subtitleTracks.Count)
        {
            return (null, null);
        }

        var track = _subtitleTracks[index];
        var language = track.Language;
        var title = track.Title;
        if (_mediaInfo?.Subtitles is { } server && index < server.Count)
        {
            if (TrackPrefs.LanguageName(language) is null)
            {
                language = server[index].Language;
            }

            if (TrackPrefs.IsCodecLabel(title))
            {
                title = server[index].Title;
            }
        }

        return (language, title);
    }

    /// <summary>语言码 / 中文名都算同一条（chs / zh-CN / 中文 → 中文）。</summary>
    private static bool SameLanguage(string? wanted, string? actual)
    {
        if (string.IsNullOrWhiteSpace(wanted) || string.IsNullOrWhiteSpace(actual))
        {
            return false;
        }

        if (string.Equals(wanted.Trim(), actual.Trim(), StringComparison.OrdinalIgnoreCase))
        {
            return true;
        }

        var wantedName = TrackPrefs.LanguageName(wanted);
        return wantedName is not null &&
               string.Equals(wantedName, TrackPrefs.LanguageName(actual),
                   StringComparison.OrdinalIgnoreCase);
    }

    /// <summary>按「语言 + 标题」找同一条轨；下标只在认不出来时兜底。</summary>
    private MpvTrack? MatchSubtitleTrack(TrackPrefs.TrackIdentity pref, int fallbackIndex)
    {
        var wantedTitle = TrackPrefs.CleanTitle(pref.Title);
        MpvTrack? best = null;
        var bestScore = -1.0;

        for (var i = 0; i < _subtitleTracks.Count; i++)
        {
            var (language, title) = SubtitleIdentity(i);
            var score = 0.0;
            if (!string.IsNullOrWhiteSpace(pref.Language) && SameLanguage(pref.Language, language))
            {
                score += 2;
            }

            if (wantedTitle is not null &&
                string.Equals(TrackPrefs.CleanTitle(title), wantedTitle,
                    StringComparison.OrdinalIgnoreCase))
            {
                score += 1;
            }

            // 同分时信落盘的下标；光有下标（没身份）不算匹配。
            if (i == fallbackIndex)
            {
                score += 0.5;
            }

            if (score > bestScore)
            {
                bestScore = score;
                best = _subtitleTracks[i];
            }
        }

        if (bestScore >= 1)
        {
            return best;
        }

        return fallbackIndex >= 0 && fallbackIndex < _subtitleTracks.Count
            ? _subtitleTracks[fallbackIndex]
            : null;
    }

    /// <summary>主字幕：沿用原来的自动选择规则，只是手动那条改用稳定身份认轨。</summary>
    private void ApplyPrimaryTrackPrefs()
    {
        // 明确选了「关闭」：不依赖字幕轨，直接关。
        var saved = TrackPrefs.Subtitle(_itemId);
        if (saved == TrackPrefs.SubtitleOff)
        {
            _subtitlePrefsApplied = true;
            _ipc!.Command("set_property", "sid", "no");
            return;
        }

        // 服务端外挂字幕还在下载：等它们进来再选，别先选到内嵌轨。
        if (_pendingServerSubs > 0)
        {
            return;
        }

        // 字幕轨还没出现（外挂字幕 / 原盘字幕索引较慢）：等下一次轨道清单。
        if (_subtitleTracks.Count == 0)
        {
            return;
        }

        // 同目录外挂字幕还没加完：等它们进来再选，别先选到内嵌轨。
        if (_sidecars.Count > 0 && _sidecars.Any(sub =>
                !_subtitleTracks.Any(track =>
                    SidecarSubtitles.SamePath(sub.Path, track.ExternalFilename))))
        {
            return;
        }

        // 用户手动选过的主字幕优先：下面「有语言就简体优先」是兜底，
        // 不能反过来把按影片记住的那一集盖掉。
        if (saved is { } manual)
        {
            _subtitlePrefsApplied = true;
            var pref = TrackPrefs.PrimarySubtitlePref(_itemId);
            var match = MatchSubtitleTrack(pref, manual);
            var sid = match is not null ? match.Id : SubtitleSid(manual);
            SetPrimarySubtitle(sid);
            Trace.Write($"subtitle saved index={manual} sid={sid} " +
                        $"lang={pref.Language ?? "-"} title={pref.Title ?? "-"}");
            return;
        }

        // 服务端字幕表的下标和 mpv 轨顺序可能不同（外挂字幕常排在最后），
        // 直接按下标会选错轨。轨上有语言时先按 mpv 轨选（外挂的简体 / 繁体
        // 是壳按 `chs` / `cht` 补的），轨上没语言再回退服务器表。
        if (_subtitleTracks.Any(t => !string.IsNullOrEmpty(t.Language) ||
                                     !string.IsNullOrEmpty(t.Title)))
        {
            var mpvDefault = _subtitleTracks.FirstOrDefault(t => t.Id == _primarySubtitleId)
                             ?? _subtitleTracks.FirstOrDefault(t => t.Selected);
            var mpvSimplified = _subtitleTracks.FirstOrDefault(t =>
                TrackPrefs.IsSimplified(t.Language, t.Title));
            var mpvTraditional = _subtitleTracks.FirstOrDefault(t =>
                TrackPrefs.IsTraditional(t.Language, t.Title));
            var mpvChinese = _subtitleTracks.FirstOrDefault(t =>
                TrackPrefs.IsChinese(t.Language, t.Title));
            var mpvChosen = mpvSimplified ?? mpvTraditional ?? mpvChinese ?? mpvDefault;
            if (mpvChosen is not null)
            {
                _subtitlePrefsApplied = true;
                SetPrimarySubtitle(mpvChosen.Id);
                Trace.Write($"subtitle resolve mpv id={mpvChosen.Id} " +
                            $"lang={mpvChosen.Language ?? "-"} " +
                            $"title={mpvChosen.Title ?? "-"}");
                return;
            }
        }

        // 没手动选时，自动选择要读服务器的字幕表；媒体信息还在路上就先等，
        // 否则会把「已套用」标记掉，等表到了也不再选。
        var server = _mediaInfo?.Subtitles;
        if (saved is null && server is null && !_mediaInfoLoaded && !_isLocalDisc)
        {
            return;
        }

        _subtitlePrefsApplied = true;

        // 没手动选：和详情页同一套规则（简体优先 / 中文 / 默认）。
        // 原盘 remux 的 mpv 轨常常只报 `HDMV PGS_SUBTITLE`、语言为空，
        // 光按 mpv 的 lang 猜不到中文，得借服务器的字幕表（ffprobe 读到语言）。
        if (server is { Count: > 0 })
        {
            var index = TrackPrefs.ResolveSubtitle(_itemId, server);
            Trace.Write($"subtitle resolve index={index} server={server.Count} " +
                        $"mpv={_subtitleTracks.Count}");
            if (index != TrackPrefs.SubtitleOff)
            {
                SetPrimarySubtitle(SubtitleSid(index));
                return;
            }
        }

        // 服务器也没给出可识别的字幕：mpv 自己带了语言信息就选中文兜底。
        if (_subtitleTracks.FirstOrDefault(t => TrackPrefs.IsChinese(t.Language, t.Title))
                 is { } chinese)
        {
            SetPrimarySubtitle(chinese.Id);
            Trace.Write($"subtitle auto zh id={chinese.Id} lang={chinese.Language} " +
                        $"title={chinese.Title}");
        }
    }

    /// <summary>
    /// 主字幕套完后恢复辅字幕：只恢复用户明确选过的（off / unset 都不动）；
    /// 按语言 + 标题认轨，轨还没到就等下一次 track-list，同轨直接放弃。
    /// </summary>
    private void RestoreSecondarySubtitlePref()
    {
        if (_secondaryPrefsApplied || _ipc is null)
        {
            return;
        }

        var pref = TrackPrefs.SecondarySubtitlePref(_itemId);
        if (!pref.IsOn)
        {
            _secondaryPrefsApplied = true;
            return;
        }

        var match = MatchSubtitleTrack(pref, pref.Index);
        if (match is null)
        {
            return;
        }

        _secondaryPrefsApplied = true;
        if (match.Id == _primarySubtitleId)
        {
            // 主辅同轨是持久冲突（不只是轨道还没到），别每次 track-list 都重试。
            return;
        }

        SelectSecondarySubtitle(match.Id, record: false);
        Trace.Write($"secondary restored id={match.Id} lang={pref.Language ?? "-"} " +
                    $"title={pref.Title ?? "-"}");
    }

    /// <summary>
    /// 服务器字幕表的下标 → mpv 的 sid。轨序一致时直接用下标；
    /// 数量不同（比如弹幕 ASS 混进来）时按语言 / 标题找，找不到就让 mpv 自己选。
    /// </summary>
    private object SubtitleSid(int index)
    {
        if (index >= 0 && index < _subtitleTracks.Count)
        {
            return _subtitleTracks[index].Id;
        }

        if (_mediaInfo?.Subtitles is { } server && index >= 0 && index < server.Count)
        {
            var wanted = server[index];
            var match = _subtitleTracks.FirstOrDefault(t =>
                wanted.Language is not null &&
                string.Equals(t.Language, wanted.Language, StringComparison.OrdinalIgnoreCase));
            if (match is not null)
            {
                return match.Id;
            }
        }

        return "auto";
    }

    private void UpdatePositionUi(bool throttle = false)
    {
        if (!_seeking)
        {
            var second = (int)Math.Floor(Math.Max(0, _position));
            if (!throttle || second != _lastPositionTextSecond)
            {
                _lastPositionTextSecond = second;
                PositionText.Text = Format(_position);
            }

            if (!throttle || SeekBarsDue())
            {
                Seek.Value = Math.Clamp(_position, 0, Seek.Maximum);
                UpdateSeekBars();
            }
        }
        else if (!throttle)
        {
            UpdateSeekBars();
        }

        // 章节面板开着时高亮跟着播放位置走（行模型自己判重，没换章不重绘）。
        UpdateChapterSelection();
    }

    /// <summary>进度条宽度更新节流到期：同一时刻的 time-pos / demuxer-cache-time 合并成一次。</summary>
    private bool SeekBarsDue()
    {
        var now = DanmakuPositionSample.NowMs();
        if (now - _lastSeekBarsAtMs < SeekBarsIntervalMs)
        {
            return false;
        }

        _lastSeekBarsAtMs = now;
        return true;
    }

    /// <summary>
    /// 进度条三层：已观看（主色）/ 已缓冲（亮白）/ 未观看（暗白）。
    /// 宽度按像素算，和 Slider 的轨道对齐。
    /// </summary>
    private void UpdateSeekBars(bool throttle = false)
    {
        if (throttle && !SeekBarsDue())
        {
            return;
        }

        _lastSeekBarsAtMs = DanmakuPositionSample.NowMs();
        var width = SeekHost.ActualWidth;
        var max = Seek.Maximum;
        if (width <= 0 || max <= 0)
        {
            if (SeekPlayedBar.Width != 0)
            {
                SeekPlayedBar.Width = 0;
            }

            if (SeekBufferedBar.Width != 0)
            {
                SeekBufferedBar.Width = 0;
            }

            HideSeekHover();
            return;
        }

        var played = _seeking ? Seek.Value : _position;
        var playedWidth = Math.Clamp(width * (played / max), 0, width);
        if (Math.Abs(SeekPlayedBar.Width - playedWidth) > 0.01)
        {
            SeekPlayedBar.Width = playedWidth;
        }

        // 缓存位置有时比当前进度还靠后（刚 seek 回来），至少画到已观看那。
        var buffered = Math.Max(_bufferedPosition, played);
        var bufferedWidth = Math.Clamp(width * (buffered / max), 0, width);
        if (Math.Abs(SeekBufferedBar.Width - bufferedWidth) > 0.01)
        {
            SeekBufferedBar.Width = bufferedWidth;
        }
    }

    /// <summary>
    /// 跳到章节起点（章节面板点一行）。走 <c>set_property chapter</c>（0 基章号，
    /// INT64 节点已实证）；JSON IPC 的 <c>set chapter &lt;整数&gt;</c> 有参数类型坑，
    /// 勿用。位置先按章起点摆好，mpv 的 time-pos 回调随后跟上。
    /// </summary>
    private void JumpToChapter(int index)
    {
        var chapter = _chapters.FirstOrDefault(item => item.Index == index);
        if (chapter is null || _ipc is null)
        {
            return;
        }

        _ipc.Command("set_property", "chapter", index);
        _position = Math.Clamp(chapter.StartSeconds, 0, Seek.Maximum);
        Trace.Write($"chapter jump {index} title={chapter.Title} -> {_position:0.0}");
        UpdatePositionUi();
    }

    /// <summary>
    /// mpv 有时迟迟不给 duration（网络流要等索引），而服务端本来就知道片长，
    /// 所以优先用 mpv 的，拿不到就退回播放源里的值。
    /// </summary>
    private double EffectiveDuration => _duration > 0 ? _duration : _current.DurationSeconds;

    /// <summary>
    /// 媒体库的片回写核心；原盘核心不认识，存到本地续播文件里。
    /// </summary>
    private void ReportProgress(
        double position, double duration, bool stopped = false, bool wait = false)
    {
        // 自检用的本地文件（`file:` 前缀）不是媒体库条目：服务端没这条记录，
        // 也别往本地进度里塞假条目。
        if (_itemId.StartsWith("file:", StringComparison.Ordinal))
        {
            return;
        }

        // 服务端续播点只增不减（取较晚者）：本次播放位置低于地板（起播那一刻的
        // 服务端位置）时就报地板本身——从头看 / 回退后关窗，不会把更大的已有
        // 续播点洗成小位置（丢失不可逆）。「移除记录 / 标记未看」走各自的核心
        // 接口，不受这里影响。
        var clamped = _reportFloor.Clamp(position);
        if (clamped != position)
        {
            Trace.Write($"report clamp item={_itemId[..Math.Min(8, _itemId.Length)]} " +
                        $"raw={position:F0} floor={clamped:F0}");
            position = clamped;
        }

        // 媒体库里的本地条目：进度仍然写核心，只是影片本身要走原盘流程。
        if (!string.IsNullOrEmpty(_coreItemId))
        {
            var task = Playback.Report(_coreItemId!, position, duration, stopped);
            // 关窗最多等 0.8s：等太久窗口看起来像卡死，丢一次上报还能靠播放中的周期上报补。
            if (wait) task.Wait(800);
            return;
        }

        if (!_isLocalDisc)
        {
            var task = Playback.Report(_itemId, position, duration, stopped);
            if (wait) task.Wait(800);
            return;
        }

        if (duration > 0 && position >= duration - 1)
        {
            LocalProgress.Clear(_itemId);
        }
        else if (position > 0)
        {
            LocalProgress.Save(_itemId, position, duration);
        }
    }

    private void OnTick(object? sender, EventArgs e)
    {
        HealWindowPair();
        CheckSleep();

        if (++_sinceReport < ReportEverySeconds || _position <= 0)
        {
            return;
        }

        _sinceReport = 0;
        ReportProgress(_position, EffectiveDuration);
    }

    // —— 媒体信息 / 规格标签 ——

    private async Task LoadMediaInfoAsync(string itemId)
    {
        if (AppServices.Instance.Core is not { } core)
        {
            return;
        }

        try
        {
            var result = await Task.Run(() => core.MediaInfo(itemId)).ConfigureAwait(true);
            if (itemId != _itemId)
            {
                return;
            }

            _mediaInfo = result.Ok ? result.Data : null;
        }
        catch (Exception ex)
        {
            // 核心在重连时被释放、或媒体信息解析失败：这一集当作没有规格信息，
            // 但不能把「已加载」标志卡死（否则字幕自动选择永远不生效）。
            Trace.Write("media info failed: " + ex.Message);
            if (itemId != _itemId)
            {
                return;
            }

            _mediaInfo = null;
        }

        _mediaInfoLoaded = true;

        try
        {
            UpdateChips();
            UpdateMediaInfoText();

            // 字幕的自动选择要读服务器的语言表，媒体信息晚到就再套一次。
            ApplyTrackPrefs();
        }
        catch (Exception ex)
        {
            Trace.Write("media info apply failed: " + ex.Message);
        }
    }

    /// <summary>
    /// 实际输出的动态范围：DV P5/P7/P8 → HDR10（PQ）→ HLG → SDR。
    /// 和 ARCHITECTURE §2.2 的「源格式 → 实际输出」对齐；mpv 没回报时返回 null。
    /// </summary>
    /// <summary>
    /// mpv 只给 P7 主层；增强层是 FEL 还是 MEL 要读码流的 RPU。
    /// 异步做，失败就算了（徽标退回「DV P7」）。
    /// </summary>
    private void ProbeDolbyVisionIfNeeded()
    {
        if (_dvProfile != 7 || _doviProbeStarted)
        {
            return;
        }

        // 原盘的 URL 是 bd://，没有可直接读的码流。
        if (_current.Url.StartsWith("bd://", StringComparison.OrdinalIgnoreCase))
        {
            return;
        }

        _doviProbeStarted = true;

        if (DoviCache.TryGetValue(_itemId, out var cached))
        {
            _dvElType = cached;
            UpdateChips();
            return;
        }

        var core = AppServices.Instance.Core;
        if (core is null)
        {
            return;
        }

        var item = _itemId;
        var url = _current.Url;
        var headers = _current.Headers;
        var proxy = _current.Proxy;

        _ = Task.Run(() =>
        {
            var result = core.ProbeDovi(url, headers, proxy);
            if (!result.Ok || result.Data is null)
            {
                Trace.Write($"dovi probe {item} skipped: {result.Error}");
                return;
            }

            var probe = result.Data;
            Dispatcher.BeginInvoke(() =>
            {
                if (_itemId != item || _dvProfile != 7)
                {
                    return;
                }

                _dvElType = probe.ElType;
                DoviCache[item] = probe.ElType;
                Trace.Write($"dovi probe {item} profile={probe.Profile} " +
                            $"el={probe.ElType.ToUpperInvariant()}");
                UpdateChips();
            });
        });
    }

    private string? OutputRange()
    {
        if (_dvProfile > 0)
        {
            if (_dvProfile == 7 && _dvElType is { Length: > 0 } elType)
            {
                return $"DV P7 ({elType.ToUpperInvariant()})";
            }

            return $"DV P{_dvProfile}";
        }

        return _transfer switch
        {
            "pq" => "HDR10",
            "hlg" => "HLG",
            "bt.1886" or "srgb" or "bt.709" => "SDR",
            "" => null,
            _ => "SDR",
        };
    }

    private void UpdateChips()
    {
        ChipsRow.Children.Clear();

        var video = _mediaInfo?.Video;
        var chips = new List<string>();

        if (_hardwareDecode)
        {
            chips.Add("HW");
        }

        if (video?.Codec is { Length: > 0 } codec)
        {
            chips.Add(codec);
        }
        else if (_videoCodec is { Length: > 0 } mpvCodec)
        {
            chips.Add(mpvCodec.ToUpperInvariant());
        }
        else if (_current.VideoCodec is { Length: > 0 } sourceCodec)
        {
            chips.Add(sourceCodec.ToUpperInvariant());
        }

        // 动态范围用 mpv 的实际输出（DV 源经 tone map 后就不一定是 DV 了），
        // mpv 还没回报时退回服务端刮削的值。
        var range = OutputRange() ?? video?.ColorRange ?? _current.ColorRange;
        if (!string.IsNullOrWhiteSpace(range))
        {
            chips.Add(range);
        }

        if (video?.Height is { } height && height > 0)
        {
            chips.Add($"{height}p");
        }
        else if (_videoHeight > 0)
        {
            // 原盘没有服务端媒体信息，分辨率直接取 mpv 解出来的画面。
            chips.Add($"{_videoHeight}p");
        }
        else if (!string.IsNullOrWhiteSpace(DisplayResolution.Readable(_current.Resolution)))
        {
            chips.Add(DisplayResolution.Readable(_current.Resolution)!);
        }

        if (video?.FrameRate is { } fps && fps > 0)
        {
            chips.Add($"{fps:0}FPS");
        }
        else if (_videoFps > 0)
        {
            chips.Add($"{_videoFps:0}FPS");
        }

        if (video?.BitRate is { } bitRate && bitRate > 0)
        {
            chips.Add($"{bitRate / 1_000_000.0:0.0}mbps");
        }
        else if (_videoBitrate > 0)
        {
            chips.Add($"{_videoBitrate / 1_000_000.0:0.0}mbps");
        }

        if (_aspect != PlayerAspect.Fit)
        {
            chips.Add(_aspect.Label());
        }

        if (SleepLabel() is { } sleep)
        {
            chips.Add($"定时 {sleep}");
        }

        if (DanmakuActive)
        {
            chips.Add(_danmakuCount > 0 ? $"弹幕 {_danmakuCount}" : "弹幕");
        }
        else if (_secondarySubtitleId >= 0)
        {
            chips.Add("双语");
        }

        foreach (var chip in chips)
        {
            ChipsRow.Children.Add(new Border
            {
                Background = new SolidColorBrush(Color.FromArgb(0x66, 0, 0, 0)),
                CornerRadius = new CornerRadius(6),
                Padding = new Thickness(7, 2, 7, 3),
                Margin = new Thickness(0, 0, 7, 0),
                Child = new TextBlock
                {
                    Text = chip,
                    FontSize = 11.5,
                    Foreground = new SolidColorBrush(Color.FromArgb(0xE6, 0xFF, 0xFF, 0xFF)),
                },
            });
        }

        // 媒体信息面板读的是同一套回退值：开着就同步重建（探测值是 mpv
        // 异步报的，面板要跟着刷新，不必等关掉重开）。
        if (MediaInfoPanel.Visibility == Visibility.Visible)
        {
            UpdateMediaInfoText();
        }
    }

    private void UpdateMediaInfoText()
    {
        var lines = new List<string>();

        void Add(string key, string? value)
        {
            if (!string.IsNullOrWhiteSpace(value))
            {
                lines.Add($"{key}   {value}");
            }
        }

        Add("标题", DisplayTitle(_current));
        Add("直链", _current.IsDirect ? "是" : "服务端转码");
        Add("时长", Format(EffectiveDuration));
        Add("硬解码", _hardwareDecode ? "开" : "关");

        // 视频区块逐字段回退（与规格行 UpdateChips 同口径）：服务端有值用服务
        // 端的，缺的字段回退 mpv 探测值（本地文件 / 原盘没有服务端媒体信息），
        // 都没有就不画该行（本面板的占位语义：空行省略，不写「未提供」）。
        var video = _mediaInfo?.Video;
        var codec = video?.Codec;
        if (string.IsNullOrWhiteSpace(codec) && _videoCodec.Length > 0)
        {
            codec = _videoCodec.ToUpperInvariant();
        }
        var resolution = video is { Width: > 0, Height: > 0 }
            ? $"{video.Width} × {video.Height}"
            : _videoWidth > 0 && _videoHeight > 0
                ? $"{_videoWidth} × {_videoHeight}"
                : null;
        var frameRate = video?.FrameRate is { } serverFps && serverFps > 0
            ? $"{serverFps:0.##} fps"
            : _videoFps > 0 ? $"{_videoFps:0.##} fps" : null;
        var bitRate = video?.BitRate is { } serverRate && serverRate > 0
            ? $"{serverRate / 1_000_000.0:0.0} mbps"
            : _videoBitrate > 0 ? $"{_videoBitrate / 1_000_000.0:0.0} mbps" : null;
        var colorRange = video?.ColorRange
            ?? (video?.DolbyVision == true ? "Dolby Vision" : null)
            ?? OutputRange();
        var bitDepth = video?.BitDepth is { } depth && depth > 0 ? $"{depth} bit" : null;
        if (codec is not null || resolution is not null || frameRate is not null ||
            bitRate is not null || colorRange is not null || bitDepth is not null)
        {
            lines.Add("");
            lines.Add("视频");
            Add("编码", codec);
            Add("分辨率", resolution);
            Add("帧率", frameRate);
            Add("比特率", bitRate);
            Add("动态范围", colorRange);
            Add("位深", bitDepth);
        }

        var audios = _mediaInfo?.Audios ?? new List<AudioInfoDto>();
        if (audios.Count > 0)
        {
            lines.Add("");
            lines.Add("音轨");
            for (var i = 0; i < audios.Count; i++)
            {
                var audio = audios[i];
                var parts = new[]
                    {
                        audio.Language,
                        audio.Codec,
                        audio.Channels is > 0 ? $"{audio.Channels} ch" : null,
                        audio.SampleRate is > 0 ? $"{audio.SampleRate} Hz" : null,
                        audio.BitRate is > 0 ? $"{audio.BitRate / 1000} kbps" : null,
                        audio.IsDefault ? "默认" : null,
                    }
                    .Where(part => !string.IsNullOrWhiteSpace(part));

                lines.Add($"{i + 1}.  " + string.Join("  ", parts));
            }
        }

        var subtitles = _mediaInfo?.Subtitles ?? new List<SubtitleInfoDto>();
        if (subtitles.Count > 0)
        {
            lines.Add("");
            lines.Add("字幕");
            for (var i = 0; i < subtitles.Count; i++)
            {
                var sub = subtitles[i];
                var parts = new[]
                    {
                        sub.Language,
                        sub.Title,
                        sub.Codec,
                        sub.IsBitmap ? "图形" : null,
                        sub.IsExternal ? "外挂" : null,
                    }
                    .Where(part => !string.IsNullOrWhiteSpace(part));

                lines.Add($"{i + 1}.  " + string.Join("  ", parts));
            }
        }

        MediaInfoText.Text = string.Join(Environment.NewLine, lines);
    }

    // —— 控制条 ——

    private void OnPlayPauseClick(object sender, RoutedEventArgs e) => TogglePause();

    private void TogglePause()
    {
        if (_ipc is null)
        {
            return;
        }

        // 起播阶段用户自己按了暂停键：别让首帧回调再改一次状态。
        _openingPaused = false;
        _openingReleasePending = false;
        _openingGate?.Stop();

        _paused = !_paused;
        _ipc.Command("set_property", "pause", _paused);
        PlayPauseGlyph.Text = _paused ? "\uE768" : "\uE769";
        // 悬浮窗悬停控件行的字形跟着切（同一暂停态，两处显示一致）。
        _pipOverlay?.SetPaused(_paused);
    }

    /// <summary>巡检用：当前是不是暂停。</summary>
    public bool PausedForShot => _paused;

    /// <summary>巡检用：浮层 / 视频层在系统层面是否可见（不受 owner 影响）。</summary>
    public bool IsShownForShot
    {
        get
        {
            var overlay = IsWindowVisible(new WindowInteropHelper(this).Handle);
            var surface = _surface is not null &&
                          IsWindowVisible(new WindowInteropHelper(_surface).Handle);
            return overlay || surface;
        }
    }

    private void OnPrevEpisodeClick(object sender, RoutedEventArgs e) => JumpEpisode(-1);

    private void OnNextEpisodeClick(object sender, RoutedEventArgs e) => JumpEpisode(1);

    /// <summary>选集里前后跳一集；到头了就给个提示，不做静默失败。</summary>
    private void JumpEpisode(int delta)
    {
        if (_playlist.Count == 0)
        {
            ShowToast(_isLocalDisc ? "这条没有标题" : "这条没有选集");
            return;
        }

        var index = _playlist.FindIndex(episode => episode.Id == _itemId);
        if (index < 0)
        {
            return;
        }

        var target = index + delta;
        if (target < 0)
        {
            ShowToast(_isLocalDisc ? "已经是第一个标题" : "已经是第一集");
            return;
        }

        if (target >= _playlist.Count)
        {
            ShowToast(_isLocalDisc ? "已经是最后一个标题" : "已经是最后一集");
            return;
        }

        _ = SwitchToAsync(_playlist[target].Id);
    }

    /// <summary>
    /// Shift 是否按着。`Keyboard.Modifiers` 是 WPF 自己维护的状态，注入的
    /// Shift（keybd_event / SendInput 只发 VK 不带扫描码）有时追不到，再兜一层
    /// 系统键盘状态；真人按 Shift 两条都是真的。
    /// </summary>
    private static bool ShiftHeld =>
        Keyboard.Modifiers.HasFlag(ModifierKeys.Shift) ||
        (GetAsyncKeyState(VK_SHIFT) & 0x8000) != 0;

    private void SeekBy(double delta)
    {
        if (_ipc is null || _duration <= 0)
        {
            return;
        }

        var target = Math.Clamp(_position + delta, 0, _duration);
        _ipc.Command("set_property", "time-pos", target);
        Trace.Write($"seek {delta:+0;-0} {_position:0.0} -> {target:0.0}");
        _position = target;
        UpdatePositionUi();
    }

    private void OnSeekDragStarted(object sender, RoutedEventArgs e)
    {
        _seeking = true;
        HideSeekHover();
    }

    /// <summary>拖动进度条期间（点按或拇指）只跟手更新 UI，松手才真的 seek。</summary>
    private void OnSeekValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (!_seeking)
        {
            return;
        }

        PositionText.Text = Format(e.NewValue);
        UpdateSeekBars();
    }

    private void OnSeekDragCompleted(object sender, RoutedEventArgs e)
    {
        CommitSeek();
    }

    private void CommitSeek()
    {
        _seeking = false;
        HideSeekHover();
        _position = Seek.Value;
        UpdateSeekBars();
        if (_ipc is not null)
        {
            _ipc.Command("set_property", "time-pos", Seek.Value);
        }

        UpdatePositionUi();
    }

    // —— 进度条 / 音量条：点在轨道上直接跳过去，不用非得抓住那个小圆点 ——

    /// <summary>正在按着轨道拖的那个滑块（null = 没有）。</summary>
    private Slider? _clickSlider;

    private void OnSliderPreviewMouseDown(object sender, MouseButtonEventArgs e)
    {
        // 控制条藏着（自动隐藏 / 盘内菜单）时不该响应鼠标。SliderAt 是按几何
        // 范围算的，不看 IsHitTestVisible：盘内菜单的按钮就压在这一行上，
        // 点 PLAY / CHAPTERS / SETUP 会先被进度条吃掉（还会顺手跳进度）。
        if (!Chrome.IsHitTestVisible)
        {
            return;
        }

        if (e.ChangedButton != MouseButton.Left ||
            SliderAt(e) is not { } slider ||
            IsThumbHit(e.OriginalSource as DependencyObject))
        {
            // 不在滑块上，或者点在圆点上（交给 Slider 自己的拖动）
            return;
        }

        if (ReferenceEquals(slider, Seek) && Seek.Maximum <= 0)
        {
            return;
        }

        _clickSlider = slider;
        if (ReferenceEquals(slider, Seek))
        {
            _seeking = true;
            HideSeekHover();
        }

        slider.CaptureMouse();
        ApplySliderPoint(slider, e.GetPosition(slider).X);
        e.Handled = true;
    }

    private void OnSliderPreviewMouseMove(object sender, MouseEventArgs e)
    {
        if (_clickSlider is null)
        {
            return;
        }

        ApplySliderPoint(_clickSlider, e.GetPosition(_clickSlider).X);
        e.Handled = true;
    }

    private void OnSliderPreviewMouseUp(object sender, MouseButtonEventArgs e)
    {
        if (e.ChangedButton != MouseButton.Left || _clickSlider is null)
        {
            return;
        }

        FinishSlider();
        e.Handled = true;
    }

    /// <summary>鼠标捕获丢失：当成松手处理，别把拖动状态留在那儿。</summary>
    private void OnSliderLostCapture(object sender, MouseEventArgs e)
    {
        if (_clickSlider is null)
        {
            return;
        }

        FinishSlider();
    }

    /// <summary>结束一次「点轨道拖动」：seek 或音量都在这收尾。</summary>
    private void FinishSlider()
    {
        var slider = _clickSlider;
        _clickSlider = null;

        if (slider is null)
        {
            return;
        }

        if (slider.IsMouseCaptured)
        {
            slider.ReleaseMouseCapture();
        }

        if (ReferenceEquals(slider, Seek))
        {
            CommitSeek();
        }
        else if (ReferenceEquals(slider, Volume))
        {
            _volumeDragging = false;
            if (_ipc is not null)
            {
                _ipc.Command("set_property", "volume", (int)Math.Round(Volume.Value));
            }
        }
    }

    /// <summary>把点击位置换算成滑块值；进度条拖动时只动 UI，松手才 seek。</summary>
    private void ApplySliderPoint(Slider slider, double x)
    {
        var width = slider.ActualWidth;
        if (width <= 0)
        {
            return;
        }

        var ratio = Math.Clamp(x / width, 0, 1);
        slider.Value = slider.Minimum + ratio * (slider.Maximum - slider.Minimum);

        if (ReferenceEquals(slider, Seek))
        {
            PositionText.Text = Format(slider.Value);
            UpdateSeekBars();
        }
        else if (ReferenceEquals(slider, Volume) && _ipc is not null)
        {
            // 音量便宜，按住拖也实时跟手
            _ipc.Command("set_property", "volume", (int)Math.Round(slider.Value));
        }
    }

    // —— 进度条悬停预览：竖线标位置，上方浮出该点时间 ——

    private void OnSeekHoverMove(object sender, MouseEventArgs e)
    {
        // 拖动时 PositionText 已经跟手，别再叠一个预览；控制条藏着 / 盘内菜单
        // 也不该冒出来（几何上 SeekHost 还在，但用户看不见）。
        if (_seeking || _clickSlider is not null || !_ready || !_chromeVisible ||
            _discMenuKeyForward)
        {
            HideSeekHover();
            return;
        }

        UpdateSeekHover(e.GetPosition(SeekHost).X);
    }

    private void OnSeekHoverLeave(object sender, MouseEventArgs e) => HideSeekHover();

    private void OnSeekHoverSizeChanged(object sender, SizeChangedEventArgs e) => HideSeekHover();

    /// <summary>
    /// 把鼠标在轨道上的 x 换算成时间：竖线落在光标处，时间胶囊居中在竖线上方；
    /// 贴左右边时胶囊夹在轨道内，不越出进度条。
    /// </summary>
    private void UpdateSeekHover(double x)
    {
        var width = SeekHost.ActualWidth;
        var max = Seek.Maximum;
        if (width <= 0 || max <= 0)
        {
            HideSeekHover();
            return;
        }

        var ratio = Math.Clamp(x / width, 0, 1);
        SeekHoverTime.Text = Format(ratio * max);

        SeekHoverPill.Measure(new Size(double.PositiveInfinity, double.PositiveInfinity));
        var pillWidth = SeekHoverPill.DesiredSize.Width;
        var pillHeight = SeekHoverPill.DesiredSize.Height;
        var center = width * ratio;

        Canvas.SetLeft(SeekHoverPill,
            Math.Clamp(center - pillWidth / 2, 0, Math.Max(0, width - pillWidth)));
        Canvas.SetTop(SeekHoverPill, -pillHeight - 6);

        Canvas.SetLeft(SeekHoverLine, Math.Round(center) - SeekHoverLine.Width / 2);
        Canvas.SetTop(SeekHoverLine, 0);

        SeekHoverLayer.Visibility = Visibility.Visible;
    }

    private void HideSeekHover()
    {
        if (SeekHoverLayer.Visibility != Visibility.Collapsed)
        {
            SeekHoverLayer.Visibility = Visibility.Collapsed;
        }
    }

    /// <summary>
    /// 这次点击落在哪个滑块上。先看点击源（点在滑块模板里），
    /// 再按坐标兜底：分层窗口上偶尔拿到的源是底下的浮层，这时只靠源会漏。
    /// </summary>
    private Slider? SliderAt(MouseEventArgs e)
    {
        if (FindSlider(e.OriginalSource as DependencyObject) is { } fromSource)
        {
            return fromSource;
        }

        foreach (var slider in new[] { Seek, Volume })
        {
            var point = e.GetPosition(slider);
            if (point.X >= 0 && point.Y >= 0 &&
                point.X <= slider.ActualWidth && point.Y <= slider.ActualHeight)
            {
                return slider;
            }
        }

        return null;
    }

    /// <summary>从点击源往上找滑块；不在滑块里就返回 null。</summary>
    private static Slider? FindSlider(DependencyObject? source)
    {
        while (source is not null)
        {
            if (source is Slider slider)
            {
                return slider;
            }

            source = VisualTreeHelper.GetParent(source);
        }

        return null;
    }

    private static bool IsThumbHit(DependencyObject? source)
    {
        while (source is not null)
        {
            if (source is Thumb)
            {
                return true;
            }

            source = VisualTreeHelper.GetParent(source);
        }

        return false;
    }

    private void OnVolumeDragStarted(object sender, RoutedEventArgs e)
    {
        _volumeDragging = true;
    }

    private void OnVolumeDragCompleted(object sender, DragCompletedEventArgs e)
    {
        // 只有 DragStarted 时：松手后这个标志一直为 true，控制条永远不会自动隐藏。
        _volumeDragging = false;

        // 拖动中最后一个事件可能没发出去，松手时补一次最终值。
        if (_ipc is not null)
        {
            _ipc.Command("set_property", "volume", (int)Math.Round(Volume.Value));
        }
    }

    private void OnVolumeChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (_volumeDragging && _ipc is not null)
        {
            _ipc.Command("set_property", "volume", (int)Math.Round(e.NewValue));
        }

        // 记录用户最后调到的音量：停手 500ms 写一次配置。
        _volumeSaveTimer.Stop();
        _volumeSaveTimer.Start();

        Volume.ValueChanged -= OnVolumeChanged;
        Volume.Value = e.NewValue;
        Volume.ValueChanged += OnVolumeChanged;
    }

    private void OnVolumeSaveTick(object? sender, EventArgs e) => SavePlaybackVolume();

    /// <summary>把当前音量写回设置，下次起播用它。值没变就不写盘。</summary>
    private void SavePlaybackVolume()
    {
        _volumeSaveTimer.Stop();
        var value = (int)Math.Round(Volume.Value);
        var settings = AppServices.Instance.Settings;
        if (settings.PlaybackVolume == value)
        {
            return;
        }

        settings.PlaybackVolume = value;
        settings.Save();
    }

    /// <summary>设置页改了默认音量：正在播的这个窗口立刻跟着变。</summary>
    public void ApplyVolumeFromSettings()
    {
        var value = Math.Clamp(AppServices.Instance.Settings.PlaybackVolume, 0, 100);
        if (Math.Abs(Volume.Value - value) < 0.5)
        {
            return;
        }

        Volume.Value = value;
        _ipc?.Command("set_property", "volume", value);
    }

    // —— 字幕样式（字号 / 位置）——

    /// <summary>设置页改了全局样式：正在播的这个窗口跟着变，但有按影片覆盖时仍以覆盖为准。</summary>
    public void ApplySubtitleStyleFromSettings()
    {
        SyncSubtitleStylePanel();
        PushSubtitleStyle(CurrentSubtitleStyle());
    }

    private void OnSubtitleStyleSaveTick(object? sender, EventArgs e) => SaveSubtitleStyle();

    /// <summary>把播放页改的四项写进「按影片覆盖」（拖滑块去抖，停手再写）。</summary>
    private void SaveSubtitleStyle()
    {
        _subtitleStyleSaveTimer.Stop();
        if (_pendingSubtitleStyle is { } style && _subtitleStyleItemId is { } itemId)
        {
            TrackPrefs.SetSubtitleStyle(itemId, style);
            _pendingSubtitleStyle = null;
            _subtitleStyleItemId = null;
        }
    }

    /// <summary>全局设置 + 当前影片覆盖，四项合并后的最终样式。</summary>
    private (double Scale, double Position, double Ratio, double SecondaryPosition)
        CurrentStyleValues()
    {
        var style = AppServices.Instance.Settings.EffectiveSubtitleStyle;
        var pref = TrackPrefs.SubtitleStyle(_itemId);
        return (
            pref?.Scale ?? style.Size,
            pref?.Position ?? style.Position,
            pref?.SecondaryRatio ?? style.SecondaryRatio,
            pref?.SecondaryPosition ?? style.SecondaryPosition);
    }

    private SubtitleStyleSettings CurrentSubtitleStyle()
    {
        var (scale, position, ratio, secondaryPosition) = CurrentStyleValues();
        return SubtitleStyleSettings.From(AppServices.Instance.Settings.EffectiveSubtitleStyle)
            .With(scale, position, ratio, secondaryPosition);
    }

    /// <summary>两个后端起播时只有全局值，这里把按影片覆盖补上（都走同一条 IPC）。</summary>
    private void ApplySubtitleStyleForItem()
    {
        if (TrackPrefs.SubtitleStyle(_itemId) is null)
        {
            return;
        }

        PushSubtitleStyle(CurrentSubtitleStyle());
        Trace.Write($"subtitle style override applied item={Short(_itemId)}");
    }

    private void OnSubtitleStyleChanged(
        object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        UpdateSubtitleStyleLabels();
        if (_subtitleStyleSyncing)
        {
            return;
        }

        // 播放页只改这部影片的覆盖，不再改全局设置（设置页才写全局）。
        var scale = Math.Clamp(MainSubtitleScaleSlider.Value, 0.6, 1.6);
        var position = Math.Clamp(MainSubtitlePositionSlider.Value, 0, 100);
        var ratio = Math.Clamp(SecondarySubtitleRatioSlider.Value, 0.4, 1.2);
        var secondaryPosition = Math.Clamp(SecondarySubtitlePositionSlider.Value, 0, 100);
        _pendingSubtitleStyle = new TrackPrefs.TrackSubtitleStyle(
            scale, position, ratio, secondaryPosition);
        _subtitleStyleItemId = _itemId;

        PushSubtitleStyle(SubtitleStyleSettings.From(AppServices.Instance.Settings.EffectiveSubtitleStyle)
            .With(scale, position, ratio, secondaryPosition));
        _subtitleStyleSaveTimer.Stop();
        _subtitleStyleSaveTimer.Start();
    }

    /// <summary>把当前样式推给 mpv，立刻生效。</summary>
    private void PushSubtitleStyle(SubtitleStyleSettings style)
    {
        foreach (var (name, value) in style.MainOptions())
        {
            _ipc?.Command("set_property", name, value);
        }

        foreach (var (name, value) in style.SecondaryOptions())
        {
            _ipc?.Command("set_property", name, value);
        }
    }

    /// <summary>用全局值 + 按影片覆盖回填面板滑杆（不触发用户改动）。</summary>
    private void SyncSubtitleStylePanel()
    {
        var (scale, position, ratio, secondaryPosition) = CurrentStyleValues();

        _subtitleStyleSyncing = true;
        try
        {
            MainSubtitleScaleSlider.Value = scale;
            MainSubtitlePositionSlider.Value = position;
            SecondarySubtitleRatioSlider.Value = ratio;
            SecondarySubtitlePositionSlider.Value = secondaryPosition;
        }
        finally
        {
            _subtitleStyleSyncing = false;
        }

        UpdateSubtitleStyleLabels();
    }

    private void UpdateSubtitleStyleLabels()
    {
        if (MainSubtitleScaleText is null || MainSubtitlePositionText is null ||
            SecondarySubtitleRatioText is null || SecondarySubtitlePositionText is null)
        {
            return;
        }

        MainSubtitleScaleText.Text =
            $"{Math.Round(MainSubtitleScaleSlider.Value * 100)}%";
        MainSubtitlePositionText.Text =
            $"{Math.Round(MainSubtitlePositionSlider.Value)}";
        SecondarySubtitleRatioText.Text =
            $"{Math.Round(SecondarySubtitleRatioSlider.Value * 100)}%";
        SecondarySubtitlePositionText.Text =
            $"{Math.Round(SecondarySubtitlePositionSlider.Value)}";
    }

    private void ToggleSubtitleStyle()
    {
        CloseOpenMenu();
        EpisodePanel.Visibility = Visibility.Collapsed;
        ChapterPanel.Visibility = Visibility.Collapsed;
        MediaInfoPanel.Visibility = Visibility.Collapsed;
        DanmakuPanel.Visibility = Visibility.Collapsed;

        var show = SubtitleStylePanel.Visibility != Visibility.Visible;
        if (show)
        {
            UpdateSubtitleStylePanelSize();
            SyncSubtitleStylePanel();
        }

        SubtitleStylePanel.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
        ShowChrome();
    }

    private void OnCloseSubtitleStyleClick(object sender, RoutedEventArgs e) =>
        SubtitleStylePanel.Visibility = Visibility.Collapsed;

    private void OnResetSubtitleStyleClick(object sender, RoutedEventArgs e)
    {
        // 清掉按影片覆盖，回到全局设置；全局值仍由设置页负责。
        _pendingSubtitleStyle = null;
        _subtitleStyleItemId = null;
        _subtitleStyleSaveTimer.Stop();
        TrackPrefs.ClearSubtitleStyle(_itemId);

        SyncSubtitleStylePanel();
        PushSubtitleStyle(CurrentSubtitleStyle());
        ShowToast("字幕样式已恢复默认");
    }

    private void OnMuteClick(object sender, RoutedEventArgs e) => ToggleMute();

    private void ToggleMute() => _ipc?.Command("cycle", "mute");

    // —— 音轨 / 字幕 / 速度 / 更多 ——

    private void OnAudioClick(object sender, RoutedEventArgs e)
    {
        if (OpenAudioMenu() is null)
        {
            ShowToast("这个文件只有一条音轨");
        }
    }

    private void OnSubtitleClick(object sender, RoutedEventArgs e) => OpenSubtitleMenu();

    private ContextMenu? OpenAudioMenu(FrameworkElement? anchor = null)
    {
        if (_audioTracks.Count == 0)
        {
            return null;
        }

        return OpenMenu(anchor ?? AudioButton, AudioEntries());
    }

    private List<MenuEntry> AudioEntries()
    {
        var choices = _audioTracks
            .Select(track => MenuEntry.Item(
                // 「语言 · 标题 · 编码 · 声道」；外挂轨末尾补「外挂」，与详情页字幕菜单
                // 同一惯例，对齐 Android / macOS 内核轨菜单的外挂标记。
                string.Join("  ", new[] { track.Describe(), track.IsExternal ? "外挂" : null }
                    .Where(part => !string.IsNullOrWhiteSpace(part))),
                track.Selected,
                () => SelectAudio(track.Id)))
            .ToList();

        choices.Add(MenuEntry.Item("禁用", !_audioTracks.Any(t => t.Selected),
            () => SelectAudio("no")));
        return choices;
    }

    private void SelectAudio(object id)
    {
        _ipc?.Command("set_property", "aid", id);
        if (id is int index)
        {
            var position = _audioTracks.FindIndex(t => t.Id == index);
            if (position >= 0)
            {
                var language = _audioTracks[position].Language;
                if (TrackPrefs.LanguageName(language) is null &&
                    _mediaInfo?.Audios is { } audios && position < audios.Count)
                {
                    language = audios[position].Language;
                }

                TrackPrefs.SetAudio(_itemId, position, language);
            }
        }
    }

    private ContextMenu OpenSubtitleMenu(FrameworkElement? anchor = null) =>
        OpenMenu(anchor ?? SubtitleButton, SubtitleEntries());

    /// <summary>
    /// 字幕菜单：主字幕列表 + 「辅字幕」子菜单。所有层级都挂在同一棵菜单树上，
    /// 不再另开 ContextMenu。辅字幕走 mpv 的 `secondary-sid`，和主字幕同时显示，
    /// 字号 / 位置按设置里的字幕样式；同一轨不能选两次，列表里剔掉主字幕。
    /// </summary>
    private List<MenuEntry> SubtitleEntries()
    {
        // 主字幕只认 `sid`：双字幕时 `track-list` 会把主、辅两条都标成 selected。
        var anySelected = _primarySubtitleId > 0;
        var choices = new List<MenuEntry>
        {
            MenuEntry.Item("关闭字幕", !anySelected, TurnSubtitlesOff),
        };

        var tracks = _subtitleTracks.Select(t => (t.Language, t.Title)).ToList();

        // 原盘 / remux 的 mpv 轨常常只给 `HDMV PGS_SUBTITLE` 这种容器标题、语言为空；
        // 服务器的媒体信息里如果有 ffprobe 读到的语言，按轨序补回来（只补缺的）。
        var serverSubtitles = _mediaInfo?.Subtitles;
        if (serverSubtitles is not null)
        {
            for (var i = 0; i < tracks.Count && i < serverSubtitles.Count; i++)
            {
                var language = tracks[i].Language;
                var title = tracks[i].Title;
                if (TrackPrefs.LanguageName(language) is null)
                {
                    language = serverSubtitles[i].Language;
                }

                if (TrackPrefs.IsCodecLabel(title))
                {
                    title = serverSubtitles[i].Title;
                }

                tracks[i] = (language, title);
            }
        }

        Trace.Write("submenu mpv=" + string.Join(";", _subtitleTracks.Select(t =>
            $"{t.Language ?? "-"}|{t.Title ?? "-"}|{t.Codec ?? "-"}")));
        Trace.Write("submenu server=" + string.Join(";", (serverSubtitles ?? new List<SubtitleInfoDto>())
            .Select(s => $"{s.Language ?? "-"}|{s.Title ?? "-"}|{s.Codec ?? "-"}")));

        // 菜单只写「语言 · 标题」，没有标题的轨不再露编码，重名的追加序号。
        var labels = TrackPrefs.SubtitleLabels(tracks);

        for (var i = 0; i < _subtitleTracks.Count; i++)
        {
            var track = _subtitleTracks[i];
            var position = i;
            choices.Add(MenuEntry.Item(labels[i], track.Id == _primarySubtitleId,
                () => SelectSubtitle(position)));
        }

        Trace.Write("submenu labels=" + string.Join(";", labels));

        // 辅字幕子菜单：只在有其它轨可选时才出现。
        var primaryIndex = _subtitleTracks.FindIndex(t => t.Id == _primarySubtitleId);
        var candidates = _subtitleTracks
            .Select((track, index) => (track, index))
            .Where(pair => pair.index != primaryIndex)
            .ToList();

        if (_subtitleTracks.Count > 1)
        {
            choices.Add(MenuEntry.Separator);

            var secondary = new List<MenuEntry>
            {
                MenuEntry.Item("关闭辅字幕", _secondarySubtitleId < 0,
                    () => SelectSecondarySubtitle(-1)),
            };

            foreach (var (track, index) in candidates)
            {
                var id = track.Id;
                var label = index < labels.Length ? labels[index] : track.Describe();
                secondary.Add(MenuEntry.Item(label, _secondarySubtitleId == id,
                    () => SelectSecondarySubtitle(id)));
            }

            choices.Add(MenuEntry.Submenu("辅字幕", _secondarySubtitleId >= 0, secondary));
        }

        // 字号 / 位置：播放中随时调，改完立刻生效。
        choices.Add(MenuEntry.Separator);
        choices.Add(MenuEntry.Item("字幕样式…", false, ToggleSubtitleStyle));

        return choices;
    }

    /// <summary>菜单项：选中态用主色勾，样式跟 OpenMenu 里的一致。</summary>
    private MenuItem BuildMenuItem(string label, bool selected, Action? action)
    {
        var item = new MenuItem
        {
            Header = label,
            Style = (Style)FindResource("PlayMenuItem"),
        };

        if (selected)
        {
            item.Icon = new TextBlock
            {
                Text = "\uE73E",
                FontFamily = (FontFamily)FindResource("IconFont"),
                FontSize = 12,
                Foreground = (Brush)FindResource("AccentBrush"),
            };
        }

        if (action is not null)
        {
            item.Click += (_, _) => action();
        }

        return item;
    }

    /// <summary>
    /// 选辅字幕（双语）：<paramref name="id"/> &lt; 0 = 关闭。
    /// 弹幕走 UI 覆盖层，不再占 mpv 字幕槽：辅字幕和弹幕互不影响。
    /// <paramref name="record"/> = false 用于主字幕让位 / 起播恢复：别把程序性动作记成用户关闭。
    /// </summary>
    private void SelectSecondarySubtitle(int id, bool record = true)
    {
        // 同一轨当辅字幕没意义（同一句话叠两层）。
        if (id >= 0 && id == _primarySubtitleId)
        {
            return;
        }

        if (id < 0)
        {
            if (record)
            {
                TrackPrefs.SetSecondarySubtitle(_itemId, TrackPrefs.SubtitleOff, null, null);
            }

            _secondarySubtitleId = -1;
            _ipc?.Command("set_property", "secondary-sid", "no");
            ResetSecondarySubtitleStyle();
            return;
        }

        if (record)
        {
            var index = _subtitleTracks.FindIndex(track => track.Id == id);
            if (index >= 0)
            {
                var identity = SubtitleIdentity(index);
                TrackPrefs.SetSecondarySubtitle(
                    _itemId, index, identity.Language, identity.Title);
            }
        }

        // 弹幕走 UI 覆盖层，不再占 `secondary-sid`：辅字幕和弹幕互不影响。
        _secondarySubtitleId = id;
        // 内嵌 ASS / PGS 只在 override 不是 no 时才吃 scale / pos；
        // SRT 转出来的 ASS 本来就强制覆盖，改这个不影响。
        // 先摆好样式再挂轨，免得先按脚本原样闪一帧。
        // 字号 / 位置读「全局 + 按影片覆盖」：默认主字幕 100% / 100、辅字幕 80% / 90。
        var style = CurrentSubtitleStyle();
        _ipc?.Command("set_property", "secondary-sub-ass-override", "scale");
        _ipc?.Command("set_property", "secondary-sub-scale",
            SubtitleStyleSettings.Format(style.SecondaryScale));
        _ipc?.Command("set_property", "secondary-sub-pos",
            SubtitleStyleSettings.Format(style.SecondaryPosition));
        _ipc?.Command("set_property", "secondary-sub-visibility", "yes");
        _ipc?.Command("set_property", "secondary-sid", id);
        Trace.Write($"secondary subtitle id={id} scale={style.SecondaryScale:0.###} " +
                    $"pos={style.SecondaryPosition:0.###}");
    }

    /// <summary>
    /// 把 `secondary-sid` 槽的字号 / 位置 / 样式覆盖还原成 mpv 默认。
    /// 弹幕 ASS 要占槽时用：辅字幕留下的字号 / 位置和 scale 覆盖不能带过去。
    /// </summary>
    private void ResetSecondarySubtitleStyle()
    {
        _ipc?.Command("set_property", "secondary-sub-ass-override", "no");
        _ipc?.Command("set_property", "secondary-sub-scale", "1");
        _ipc?.Command("set_property", "secondary-sub-pos", "100");
    }

    /// <summary>
    /// 自动选主字幕（偏好 / 服务器表 / 中文兜底都走这里）。
    /// 和手动选一样，选中的轨不能同时又当辅字幕——否则同一句话会叠两层。
    /// </summary>
    private void SetPrimarySubtitle(object sid)
    {
        // 让位同样要在设 `sid` 之前：mpv 不接受把已被 `secondary-sid`
        // 选中的轨再设成主字幕，命令会被静默拒绝。
        if (sid is int target && _secondarySubtitleId == target)
        {
            SelectSecondarySubtitle(-1, record: false);
        }

        _ipc?.Command("set_property", "sid", sid);
        if (sid is not int id)
        {
            // "auto"：具体是哪条轨等 mpv 的 `sid` 事件回报。
            return;
        }

        _primarySubtitleId = id;
    }

    private void TurnSubtitlesOff()
    {
        _ipc?.Command("set_property", "sid", "no");
        _primarySubtitleId = -1;
        TrackPrefs.SetSubtitle(_itemId, TrackPrefs.SubtitleOff, null, null);
    }

    private void SelectSubtitle(int index, bool record = true)
    {
        if (index < 0 || index >= _subtitleTracks.Count)
        {
            return;
        }

        var id = _subtitleTracks[index].Id;

        // 让位必须在设主字幕之前：mpv 会拒绝把已被 `secondary-sid` 选中的轨
        // 再设成 `sid`（"Track N is already selected"），命令静默无效，
        // 结果就是主字幕没切过去、辅字幕还消失了。
        if (_secondarySubtitleId == id)
        {
            SelectSecondarySubtitle(-1, record: false);
        }

        _ipc?.Command("set_property", "sid", id);
        _primarySubtitleId = id;
        if (record)
        {
            var identity = SubtitleIdentity(index);
            TrackPrefs.SetSubtitle(_itemId, index, identity.Language, identity.Title);
        }
    }

    private void OnSpeedClick(object sender, RoutedEventArgs e) => OpenSpeedMenu();

    private void OpenSpeedMenu(FrameworkElement? anchor = null) =>
        OpenMenu(anchor ?? SpeedButton, SpeedEntries());

    private List<MenuEntry> SpeedEntries()
    {
        double[] speeds = { 0.5, 0.75, 1, 1.25, 1.5, 1.75, 2, 2.5, 3 };
        var current = Math.Round(_lastSpeed, 2);

        return speeds
            .Select(speed => MenuEntry.Item(
                speed == 1 ? "正常（1.0×）" : $"{speed:0.##}×",
                Math.Abs(speed - current) < 0.01,
                () => SetSpeed(speed)))
            .ToList();
    }

    // —— 音频输出 / HDR ——

    private string AudioOutputLabel()
    {
        var device = _audioDevices.FirstOrDefault(item => item.Name == _audioDevice);
        var label = device.Description is { Length: > 0 }
            ? device.Description
            : _audioDevice is { Length: > 0 } ? _audioDevice : "系统默认";

        if (_audioPassthrough)
        {
            label += " · 直通";
        }

        if (_hdrPassthrough)
        {
            label += " · HDR";
        }

        return label;
    }

    private ContextMenu? OpenAudioOutputMenu(FrameworkElement? anchor = null) =>
        OpenMenu(anchor ?? MoreButton, AudioOutputEntries());

    private List<MenuEntry> AudioOutputEntries()
    {
        var choices = new List<MenuEntry>();

        if (_audioDevices.Count == 0)
        {
            choices.Add(MenuEntry.Item("还没读到音频设备，稍后再试", false, NoOp));
        }

        foreach (var device in _audioDevices)
        {
            var name = device.Name;
            var label = device.Description is { Length: > 0 } ? device.Description : name;
            choices.Add(MenuEntry.Item(label, name == _audioDevice,
                () => SetAudioDevice(name)));
        }

        choices.Add(MenuEntry.Separator);
        choices.Add(MenuEntry.Item(_audioPassthrough ? "音频直通：开" : "音频直通：关",
            _audioPassthrough, ToggleAudioPassthrough));
        choices.Add(MenuEntry.Item(_hdrPassthrough ? "HDR 直通：开" : "HDR 直通：关",
            _hdrPassthrough, ToggleHdrPassthrough));
        choices.Add(MenuEntry.Submenu($"HDR 亮度参考（{HdrPeakLabel()}）", _hdrPeakNits > 0,
            HdrPeakEntries()));

        return choices;
    }

    /// <summary>自检：打开「音频输出」菜单，截完再关。</summary>
    public ContextMenu? OpenAudioOutputForShot() => OpenAudioOutputMenu(MoreButton);

    /// <summary>自检：切一次音频直通 + HDR 直通，走完整的 set_property + 落盘。</summary>
    public string ToggleAudioOutputForShot()
    {
        ToggleAudioPassthrough();
        ToggleHdrPassthrough();
        return $"passthrough={_audioPassthrough} hdr={_hdrPassthrough} " +
               $"device={(_audioDevice.Length > 0 ? _audioDevice : "-")}";
    }

    private void SetAudioDevice(string name)
    {
        _ipc?.Command("set_property", "audio-device", name);

        var settings = AppServices.Instance.Settings;
        settings.AudioDevice = name;
        settings.Save();
        ShowToast($"音频输出：{AudioOutputLabel()}");
    }

    private void ToggleAudioPassthrough()
    {
        var enabled = !_audioPassthrough;
        _audioPassthrough = enabled;
        _ipc?.Command("set_property", "audio-spdif",
            enabled ? "ac3,eac3,dts,dts-hd,truehd" : "");

        var settings = AppServices.Instance.Settings;
        settings.AudioPassthrough = enabled;
        settings.Save();
        ShowToast(enabled ? "音频直通：开" : "音频直通：关");
    }

    private void ToggleHdrPassthrough()
    {
        var enabled = !_hdrPassthrough;
        _hdrPassthrough = enabled;
        _ipc?.Command("set_property", "target-colorspace-hint", enabled);

        var settings = AppServices.Instance.Settings;
        settings.HdrPassthrough = enabled;
        settings.Save();
        ShowToast(enabled ? "HDR 直通：开（系统要开 HDR）" : "HDR 直通：关");
    }

    private string HdrPeakLabel() => _hdrPeakNits <= 0 ? "自动" : $"{_hdrPeakNits} nit";

    /// <summary>HDR 亮度参考：和上两级同一棵菜单树，不再单独开 ContextMenu。</summary>
    private List<MenuEntry> HdrPeakEntries()
    {
        var choices = new List<MenuEntry>
        {
            MenuEntry.Item("自动（跟随系统）", _hdrPeakNits <= 0, () => SetHdrPeakNits(0)),
            MenuEntry.Separator,
        };

        foreach (var nits in new[] { 60, 80, 100, 120, 150, 180, 200 })
        {
            var value = nits;
            choices.Add(MenuEntry.Item($"{value} nit", _hdrPeakNits == value,
                () => SetHdrPeakNits(value)));
        }

        return choices;
    }

    private void SetHdrPeakNits(int nits)
    {
        _hdrPeakNits = Math.Clamp(nits, 0, 400);
        _ipc?.Command("set_property", "target-peak",
            _hdrPeakNits > 0 ? (object)_hdrPeakNits : "auto");

        var settings = AppServices.Instance.Settings;
        settings.HdrPeakNits = _hdrPeakNits;
        settings.Save();

        ShowToast(_hdrPeakNits <= 0
            ? "HDR 亮度参考：自动（跟随系统）"
            : $"HDR 亮度参考：{_hdrPeakNits} nit");
    }

    /// <summary>自检：切一次亮度参考并落盘。</summary>
    public string SetHdrPeakForShot(int nits)
    {
        SetHdrPeakNits(nits);
        return $"hdrPeak={_hdrPeakNits}";
    }

    /// <summary>设置页改了「HDR 亮度参考」：同步到已经开着的播放窗口。</summary>
    public void ApplyHdrPeakFromSettings()
    {
        var nits = AppServices.Instance.Settings.HdrPeakNits;
        if (nits == _hdrPeakNits)
        {
            return;
        }

        _hdrPeakNits = nits;
        _ipc?.Command("set_property", "target-peak", nits > 0 ? (object)nits : "auto");
    }

    private double _lastSpeed = 1;

    private void SetSpeed(double speed)
    {
        _lastSpeed = speed;
        SpeedGlyph.Text = $"{speed:0.##}×";
        _ipc?.Command("set_property", "speed", speed);
    }

    private void OnMoreClick(object sender, RoutedEventArgs e) => OpenMoreMenu();

    private void OnDanmakuClick(object sender, RoutedEventArgs e) => ToggleDanmakuFromControl();

    /// <summary>控制条 / 窄窗更多菜单里的弹幕开关：关→开才弹设置面板，边看边调。</summary>
    private void ToggleDanmakuFromControl()
    {
        var turningOn = !DanmakuOn;
        SetDanmaku(turningOn);
        if (turningOn && DanmakuOn)
        {
            ShowDanmakuPanel();
        }
    }

    /// <summary>弹幕按钮跟着实际显示状态走；总开关关闭时按钮整个隐藏。</summary>
    private void SyncDanmakuButton()
    {
        var on = DanmakuOn;
        DanmakuGlyph.Foreground = on
            ? (Brush)FindResource("AccentBrush")
            : new SolidColorBrush(Color.FromArgb(0xF2, 0xFF, 0xFF, 0xFF));
        var danmakuTipText = on ? "弹幕：开" : "弹幕：关";
        if (DanmakuButton.ToolTip is ToolTip danmakuTip)
        {
            // InstallChromeToolTips 换成实例后只改内容，别把实例换回字符串。
            danmakuTip.Content = danmakuTipText;
        }
        else
        {
            ToolTipService.SetToolTip(DanmakuButton, danmakuTipText);
        }
        DanmakuButton.Visibility = _danmakuSettings.Enabled && !_compactChrome
            ? Visibility.Visible
            : Visibility.Collapsed;
    }

    private ContextMenu OpenMoreMenu()
    {
        var choices = new List<MenuEntry>();

        var index = _playlist.FindIndex(episode => episode.Id == _itemId);
        if (index >= 0 && index + 1 < _playlist.Count)
        {
            var next = _playlist[index + 1];
            var nextLabel = _isLocalDisc ? "下一个标题" : "下一集";
            choices.Add(MenuEntry.Item($"{nextLabel}：{next.Badge}", false,
                () => _ = SwitchToAsync(next.Id)));
        }

        choices.Add(MenuEntry.Separator);
        choices.Add(MenuEntry.Submenu($"画面比例（{_aspect.Label()}）", _aspect != PlayerAspect.Fit,
            AspectEntries()));
        choices.Add(MenuEntry.Submenu(
            SleepLabel() is { } sleep ? $"定时关闭（{sleep}）" : "定时关闭",
            _sleepDeadline is not null || _sleepAtEof,
            SleepEntries()));

        // 弹幕开关平时在控制条上（字幕后面），只有窄窗收进「更多」时才列在这里。
        if (_compactChrome && _danmakuSettings.Enabled)
        {
            choices.Add(MenuEntry.Item(DanmakuOn ? "弹幕：开" : "弹幕：关", DanmakuOn,
                ToggleDanmakuFromControl));
        }

        choices.Add(MenuEntry.Separator);

        if (_markers.IntroEnd is { } intro)
        {
            choices.Add(MenuEntry.Item($"清除片头标记（{Format(intro)}）", false, ClearIntro));
        }
        else
        {
            choices.Add(MenuEntry.Item("把当前位置设为片头结束", false, MarkIntroEnd));
        }

        if (_markers.OutroStart is { } outro)
        {
            choices.Add(MenuEntry.Item($"清除片尾标记（{Format(outro)}）", false, ClearOutro));
        }
        else
        {
            choices.Add(MenuEntry.Item("把当前位置设为片尾开始", false, MarkOutroStart));
        }

        if (!_markers.IsEmpty)
        {
            choices.Add(MenuEntry.Item("清除本剧全部标记", false, ClearMarkers));
        }

        choices.Add(MenuEntry.Item("搜索字幕…", false, () => _ = SearchSubtitlesAsync()));
        choices.Add(MenuEntry.Item("字幕样式…", false, ToggleSubtitleStyle));
        if (_danmakuSettings.Enabled)
        {
            choices.Add(MenuEntry.Item("弹幕设置…", false, ToggleDanmakuPanel));
        }

        choices.Add(MenuEntry.Submenu($"音频输出（{AudioOutputLabel()}）", false,
            AudioOutputEntries()));

        // 窄窗口控制条只留传输 + 进度，这些工具都收到这里。都是同一棵菜单树里的
        // 下一级，不再点一次就把「更多」换成一个新 ContextMenu。
        if (_compactChrome)
        {
            choices.Add(MenuEntry.Separator);
            choices.Add(MenuEntry.Item(_muted ? "取消静音" : "静音", _muted, ToggleMute));
            choices.Add(MenuEntry.Item("音量 +10", false, () => ChangeVolume(10)));
            choices.Add(MenuEntry.Item("音量 −10", false, () => ChangeVolume(-10)));
            choices.Add(_audioTracks.Count > 0
                ? MenuEntry.Submenu("音轨", false, AudioEntries())
                : MenuEntry.Item("音轨（还没读到音轨）", false, NoOp));
            choices.Add(MenuEntry.Submenu("字幕", false, SubtitleEntries()));
            choices.Add(MenuEntry.Submenu("倍速", false, SpeedEntries()));
        }

        choices.Add(MenuEntry.Separator);
        choices.Add(MenuEntry.Item(_fullscreen ? "退出全屏（回车）" : "全屏（回车）", _fullscreen, ToggleFullscreen));
        choices.Add(MenuEntry.Item(
            _hardwareDecode ? "硬解码：开（HW / GPU）" : "硬解码：关（软解）",
            _hardwareDecode,
            ToggleHardwareDecode));
        choices.Add(MenuEntry.Item("媒体信息", MediaInfoPanel.Visibility == Visibility.Visible,
            ToggleMediaInfo));
        choices.Add(MenuEntry.Item("打开日志目录", false, OpenLogFolder));

        return OpenMenu(MoreButton, choices);
    }

    private static void NoOp()
    {
    }

    /// <summary>画面比例选项（「更多」里是下一级菜单；自检也能单独开出来截图）。</summary>
    private List<MenuEntry> AspectEntries()
    {
        var choices = new List<MenuEntry>();
        foreach (var mode in Enum.GetValues<PlayerAspect>())
        {
            var value = mode;
            choices.Add(MenuEntry.Item(value.Label(), _aspect == value, () => SetAspect(value)));
        }

        return choices;
    }

    private List<MenuEntry> SleepEntries()
    {
        var choices = new List<MenuEntry>
        {
            MenuEntry.Item("不定时", _sleepDeadline is null && !_sleepAtEof, CancelSleep),
            MenuEntry.Separator,
        };

        foreach (var minutes in new[] { 15, 30, 45, 60, 90 })
        {
            var value = minutes;
            var selected = _sleepDeadline is { } deadline &&
                           Math.Abs((deadline - DateTime.Now).TotalMinutes - value) < 1;
            choices.Add(MenuEntry.Item($"{value} 分钟后", selected, () => SetSleep(value)));
        }

        choices.Add(MenuEntry.Separator);
        choices.Add(MenuEntry.Item("本集结束后", _sleepAtEof, SetSleepEndOfEpisode));

        return choices;
    }

    private ContextMenu OpenAspectMenu() => OpenMenu(MoreButton, AspectEntries());

    private ContextMenu OpenSleepMenu() => OpenMenu(MoreButton, SleepEntries());

    private void ToggleHardwareDecode()
    {
        _hardwareDecode = !_hardwareDecode;
        _ipc?.Command("set_property", "hwdec", _hardwareDecode ? "auto-safe" : "no");
        UpdateChips();
        UpdateMediaInfoText();
    }

    private void ToggleMediaInfo()
    {
        CloseOpenMenu();
        EpisodePanel.Visibility = Visibility.Collapsed;
        ChapterPanel.Visibility = Visibility.Collapsed;
        SubtitleStylePanel.Visibility = Visibility.Collapsed;
        DanmakuPanel.Visibility = Visibility.Collapsed;

        var show = MediaInfoPanel.Visibility != Visibility.Visible;
        if (show)
        {
            UpdateMediaInfoPanelSize();
            UpdateMediaInfoText();
        }

        MediaInfoPanel.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
        ShowChrome();
    }

    private void OnCloseMediaInfoClick(object sender, RoutedEventArgs e) =>
        MediaInfoPanel.Visibility = Visibility.Collapsed;

    private void OpenLogFolder()
    {
        try
        {
            System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo
            {
                FileName = Path.GetDirectoryName(MpvBackend.LogPath)!,
                UseShellExecute = true,
            });
        }
        catch (Exception ex)
        {
            Trace.Write("open log folder failed: " + ex.Message);
        }
    }

    /// <summary>
    /// 壳菜单的一项：普通项 / 分隔线 / 带下一级菜单的项。所有层级都挂在同一棵
    /// MenuItem 树上（走模板里的 PART_Popup），不再用「再开一个 ContextMenu」
    /// 画二级菜单——旧菜单要等这次点击处理完才关，同步开新的会同时冒出两个。
    /// </summary>
    private sealed record MenuEntry(
        string Label,
        bool Selected,
        Action? Action,
        List<MenuEntry>? Children)
    {
        public static MenuEntry Separator { get; } = new("-", false, null, null);

        public static MenuEntry Item(string label, bool selected, Action action) =>
            new(label, selected, action, null);

        public static MenuEntry Submenu(string label, bool selected, List<MenuEntry> children) =>
            new(label, selected, null, children);
    }

    private ContextMenu OpenMenu(FrameworkElement anchor, IEnumerable<MenuEntry> entries)
    {
        var menu = new ContextMenu
        {
            Style = (Style)FindResource("PlayContextMenu"),
            PlacementTarget = anchor,
            Placement = PlacementMode.Top,
        };

        FillMenu(menu.Items, entries);
        return ShowMenu(menu);
    }

    /// <summary>把一批菜单项填进菜单 / 子菜单，层级递归同一套。</summary>
    private void FillMenu(ItemCollection items, IEnumerable<MenuEntry> entries)
    {
        foreach (var entry in entries)
        {
            if (ReferenceEquals(entry, MenuEntry.Separator))
            {
                items.Add(new Separator
                {
                    Style = (Style)FindResource("PlayMenuSeparator"),
                });
                continue;
            }

            var item = BuildMenuItem(entry.Label, entry.Selected, entry.Action);
            if (entry.Children is { } children && children.Count > 0)
            {
                FillMenu(item.Items, children);
            }

            items.Add(item);
        }
    }

    /// <summary>
    /// 统一开壳菜单：同一时间只留一个。先把旧菜单收干净，等这一轮鼠标 / 菜单
    /// 事件走完再开新的；菜单项里点出下一级时，旧 ContextMenu 要等 Click 处理完
    /// 才真的关，同步开新的会两个一起显示。
    /// </summary>
    private ContextMenu ShowMenu(ContextMenu menu)
    {
        // 同一时间只留一层浮层：开菜单就把右侧面板收掉（反过来开面板也收菜单）。
        CloseSidePanels();
        CloseOpenMenu();
        _openMenu = menu;
        menu.Closed += (_, _) =>
        {
            if (ReferenceEquals(_openMenu, menu))
            {
                _openMenu = null;
            }

            // 菜单被点外面 / 点菜单项关掉时，焦点跟着 Popup 走了：前台收回浮层，
            // 否则随后按 Esc / 回车（全屏切换）会落在主窗口上，播放窗收不到。
            RestorePlaybackFocus();
        };

        // 菜单 Popup 是独立窗口：焦点落在菜单项上时按键不会冒泡到浮层窗口的
        // PreviewKeyDown，Esc 只关 Popup、到不了 OnKeyDown，全屏就退不掉。
        // 所以菜单开着时在这里接管 Esc / F11 / 回车：
        // - Esc：先收菜单，下一次 Esc 才退全屏 / 关窗；
        // - F11 / 回车：收菜单并切全屏（菜单开着按回车不误触菜单项）。
        menu.PreviewKeyDown += (_, e) => OnOpenMenuKeyDown(menu, e);

        _pendingMenuOpen = Dispatcher.BeginInvoke(DispatcherPriority.Input, new Action(() =>
        {
            if (!ReferenceEquals(_openMenu, menu))
            {
                return;
            }

            _pendingMenuOpen = null;
            menu.IsOpen = true;
        }));

        return menu;
    }

    /// <summary>收起当前菜单，并取消还没开出来的下一个。</summary>
    private void CloseOpenMenu()
    {
        _pendingMenuOpen?.Abort();
        _pendingMenuOpen = null;

        var menu = _openMenu;
        _openMenu = null;
        if (menu is { IsOpen: true })
        {
            menu.IsOpen = false;
        }
    }

    /// <summary>
    /// 壳菜单（Popup）开着时的快捷键。Popup 是独立窗口，焦点在菜单项上时
    /// 按键到不了浮层窗口的 PreviewKeyDown，这里补上，免得 Esc / 回车全屏失灵。
    /// Esc：菜单开着时第一下只收菜单（和右侧面板一致）；菜单收了再按才退全屏 / 关窗。
    /// F11 / 回车：收菜单并切全屏（菜单开着按回车不误触菜单项）。
    /// </summary>
    private void OnOpenMenuKeyDown(ContextMenu menu, KeyEventArgs e)
    {
        var key = ResolveKey(e);
        if (key is not (Key.Escape or Key.F11 or Key.Enter))
        {
            return;
        }

        e.Handled = true;

        switch (key)
        {
            case Key.Escape:
                // 菜单开着时第一下只收菜单（和右侧面板一致）；收完焦点回浮层，
                // 下一次 Esc 才退全屏 / 关窗（走浮层自己的 OnKeyDown）。
                CloseOpenMenu();
                RestorePlaybackFocus();
                break;

            case Key.F11:
            case Key.Enter:
                CloseOpenMenu();
                ToggleFullscreen();
                RestorePlaybackFocus();
                break;
        }
    }

    /// <summary>
    /// Esc 的最后一层：全屏中先退全屏（不关窗），本来就不在全屏才关窗。
    /// 顶部最大化 / 底部全屏按钮进的全屏都标记在 <c>_fullscreen</c> 上，
    /// 这里无需再问窗口状态。
    /// </summary>
    private void ExitFullscreenOrClose()
    {
        if (_fullscreen)
        {
            ExitFullscreen();
        }
        else
        {
            Close();
        }
    }

    /// <summary>当前打开的壳菜单（字幕 / 音轨 / 倍速…），没开就是 null。</summary>
    private ContextMenu? _openMenu;

    /// <summary>
    /// 菜单 / Popup 关掉后把前台和键盘焦点收回播放浮层（焦点在视频层就拉回浮层）。
    /// 菜单项点完也会走到这里：Popup 抢走的焦点不还回来，下一次 Esc / 回车会
    /// 落到主窗口上，播放窗的快捷键就全哑了。
    /// </summary>
    private void RestorePlaybackFocus()
    {
        Dispatcher.BeginInvoke(DispatcherPriority.Input, new Action(() =>
        {
            if (_closed || !IsVisible)
            {
                return;
            }

            var surfaceActive = _surface is not null && _surface.IsActive;
            if (!IsActive && !surfaceActive)
            {
                Activate();
            }

            if (IsActive)
            {
                ParkChromeFocus();
            }
        }));
    }

    /// <summary>排在这一轮输入事件之后才打开的菜单（见 <see cref="ShowMenu"/>）。</summary>
    private DispatcherOperation? _pendingMenuOpen;

    private async void ShowToast(string message)
    {
        ToastText.Text = message;
        ToastText.Visibility = Visibility.Visible;
        await Task.Delay(1800).ConfigureAwait(true);
        ToastText.Visibility = Visibility.Collapsed;
    }

    // —— 画面比例 / 定时关闭 / 片头片尾 / 弹幕 / 在线字幕 ——

    private bool DanmakuActive => DanmakuOn && _danmakuDisplay.HasPlan;

    /// <summary>标记按剧记；电影没有剧名，就用条目 id（只对这部片生效）。</summary>
    private void ResetMarkerKey()
    {
        _markerKey = string.IsNullOrWhiteSpace(_seriesTitle) ? _itemId : _seriesTitle!;
        _markers = SkipMarkers.Get(_markerKey);
    }

    private void UpdateVideoAspect()
    {
        if (_videoWidth <= 0 || _videoHeight <= 0)
        {
            return;
        }

        SetVideoAspect((double)_videoWidth / _videoHeight);
    }

    private void SetVideoAspect(double aspect)
    {
        if (aspect is <= 0.05 or > 20 || double.IsNaN(aspect))
        {
            return;
        }

        if (Math.Abs(aspect - _videoAspect) < 0.001)
        {
            return;
        }

        _videoAspect = aspect;
        _fitApplied = false;
        // 弹幕覆盖层按视频比例算内容矩形（黑边 / 裁切）。
        DanmakuOverlay.VideoAspect = _videoAspect;
        DanmakuOverlay.Refresh();
        FitWindowToVideo();
    }

    /// <summary>
    /// 适应窗口 = 窗口跟着视频的宽高比走（竖屏短剧就是竖窗口），
    /// 画面正好铺满客户区，不留左右 / 上下黑边。只有「适应窗口」这样做，
    /// 填充 / 拉伸 / 强制比例都是改画面、不动窗口。
    /// </summary>
    private void FitWindowToVideo()
    {
        if (_videoAspect <= 0 || _aspect != PlayerAspect.Fit || _fullscreen || _maximized)
        {
            return;
        }

        if (_fitApplied && Math.Abs(_fittedAspect - _videoAspect) < 0.001)
        {
            return;
        }

        var area = WorkAreaBounds();
        var height = Math.Min(Height > 0 ? Height : area.Height * 0.75, area.Height * 0.85);
        var width = height * _videoAspect;

        var maxWidth = area.Width * 0.95;
        if (width > maxWidth)
        {
            width = maxWidth;
            height = width / _videoAspect;
        }

        // 竖屏窗口太窄的话控制条挤成一团，给一个可用的最小宽度。
        const double minWidth = 420;
        if (width < minWidth)
        {
            width = minWidth;
            height = width / _videoAspect;
        }

        var maxHeight = area.Height * 0.95;
        if (height > maxHeight)
        {
            height = maxHeight;
            width = height * _videoAspect;
        }

        // 以当前窗口中心为中心缩放，再夹进工作区（别缩到屏幕外）。
        var centerX = Left + Width / 2;
        var centerY = Top + Height / 2;
        var left = Math.Clamp(centerX - width / 2, area.Left, Math.Max(area.Left, area.Right - width));
        var top = Math.Clamp(centerY - height / 2, area.Top, Math.Max(area.Top, area.Bottom - height));

        _fitApplied = true;
        _fittedAspect = _videoAspect;

        var bounds = new Rect(left, top, width, height);
        ApplyBounds(bounds);
        _windowedBounds = bounds;
        SyncSurface();

        Trace.Write($"fit window video={_videoWidth}x{_videoHeight} aspect={_videoAspect:0.###} " +
                    $"bounds={width:0}x{height:0} at {left:0},{top:0}");
    }

    private void ApplyAspect()
    {
        if (_ipc is null)
        {
            return;
        }

        var (keepAspect, panscan, aspectOverride) = _aspect.ToMpv();
        _ipc.Command("set_property", "keepaspect", keepAspect ? "yes" : "no");
        _ipc.Command("set_property", "panscan", panscan);
        // video-aspect-override 是逐文件的，换集后要重新套一次。
        _ipc.Command("set_property", "video-aspect-override", aspectOverride);
        // 弹幕覆盖层按同一个比例算内容矩形。
        DanmakuOverlay.Aspect = _aspect;
        DanmakuOverlay.Refresh();
        Trace.Write($"aspect {_aspect.Key()} keep={keepAspect} panscan={panscan:0.00} " +
                    $"override={aspectOverride}");
    }

    private void SetAspect(PlayerAspect mode)
    {
        _aspect = mode;
        ApplyAspect();

        if (mode == PlayerAspect.Fit)
        {
            _fitApplied = false;
            FitWindowToVideo();
        }

        var settings = AppServices.Instance.Settings;
        settings.VideoAspect = mode.Key();
        settings.Save();

        ShowToast(mode.Label());
        UpdateChips();
        ShowChrome();
    }

    /// <summary>起播点落在片头里才跳；续播点已经在片头后面就不动。</summary>
    private void ApplyPendingIntroSkip()
    {
        if (_pendingIntroSkip is not { } intro)
        {
            return;
        }

        // time-pos 第一帧可能就是 0，等真正出画再判断。
        if (_position <= 0.2)
        {
            return;
        }

        if (_position >= intro - 0.5)
        {
            _pendingIntroSkip = null;
            return;
        }

        _pendingIntroSkip = null;
        _ipc?.Command("set_property", "time-pos", intro);
        _position = intro;
        // 片头跳过算一次大跳转，首帧判定从跳到的位置重新算。
        _openingBase = intro;
        UpdatePositionUi();
        Trace.Write($"skip intro -> {(int)intro}");
        ShowToast("已跳过片头");
    }

    /// <summary>进度进了片尾区间就浮出按钮，退回去再收起来。</summary>
    private void UpdateOutroPrompt()
    {
        var show = false;
        if (_markers.OutroStart is { } outro && outro > 1)
        {
            var duration = EffectiveDuration;
            if (duration > 0)
            {
                show = _position >= outro && _position < duration - 1;
            }
        }

        var visible = SkipOutroButton.Visibility == Visibility.Visible;
        if (visible != show)
        {
            SkipOutroButton.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
            Trace.Write($"outro prompt {show} pos={(int)_position}");
        }
    }

    /// <summary>跳到片尾末尾，让 mpv 走正常的 EOF：接下一集或关窗。</summary>
    private void OnSkipOutroClick(object sender, RoutedEventArgs e) => SkipOutroNow();

    private void SkipOutroNow()
    {
        SkipOutroButton.Visibility = Visibility.Collapsed;

        var duration = EffectiveDuration;
        if (duration <= 1)
        {
            return;
        }

        var target = Math.Max(0, duration - 0.4);
        _ipc?.Command("set_property", "time-pos", target);
        _position = target;
        UpdatePositionUi();
        ShowToast("跳过片尾");
    }

    private void MarkIntroEnd()
    {
        if (_position <= 1)
        {
            ShowToast("先播一会儿再标记");
            return;
        }

        _markers.IntroEnd = _position;
        SkipMarkers.Save(_markerKey, _markers);
        Trace.Write($"mark intro end {(int)_position} key={_markerKey}");
        ShowToast($"片头结束：{Format(_position)}");
        UpdateChips();
        ShowChrome();
    }

    private void ClearIntro()
    {
        _markers.IntroEnd = null;
        SkipMarkers.Save(_markerKey, _markers);
        Trace.Write($"clear intro key={_markerKey}");
        ShowToast("已清除片头标记");
        UpdateChips();
        ShowChrome();
    }

    private void MarkOutroStart()
    {
        if (_position <= 1)
        {
            ShowToast("先播一会儿再标记");
            return;
        }

        _markers.OutroStart = _position;
        SkipMarkers.Save(_markerKey, _markers);
        Trace.Write($"mark outro start {(int)_position} key={_markerKey}");
        ShowToast($"片尾开始：{Format(_position)}");
        UpdateChips();
        ShowChrome();
    }

    private void ClearOutro()
    {
        _markers.OutroStart = null;
        SkipMarkers.Save(_markerKey, _markers);
        Trace.Write($"clear outro key={_markerKey}");
        ShowToast("已清除片尾标记");
        SkipOutroButton.Visibility = Visibility.Collapsed;
        UpdateChips();
        ShowChrome();
    }

    private void ClearMarkers()
    {
        _markers = new SkipMarker();
        SkipMarkers.Save(_markerKey, _markers);
        Trace.Write($"clear markers key={_markerKey}");
        ShowToast("已清除本剧标记");
        SkipOutroButton.Visibility = Visibility.Collapsed;
        UpdateChips();
        ShowChrome();
    }

    private void SetSleep(double minutes)
    {
        _sleepAtEof = false;
        _sleepDeadline = DateTime.Now.AddMinutes(Math.Max(1 / 60.0, minutes));
        var seconds = Math.Max(1, (int)Math.Round(minutes * 60));
        Trace.Write($"sleep set {seconds}s");
        ShowToast(seconds >= 60 ? $"{seconds / 60} 分钟后关闭" : $"{seconds} 秒后关闭");
        UpdateChips();
        ShowChrome();
    }

    private void SetSleepEndOfEpisode()
    {
        _sleepDeadline = null;
        _sleepAtEof = true;
        Trace.Write("sleep at end of episode");
        ShowToast("本集结束后关闭");
        UpdateChips();
        ShowChrome();
    }

    private void CancelSleep()
    {
        _sleepDeadline = null;
        _sleepAtEof = false;
        Trace.Write("sleep cancelled");
        ShowToast("已取消定时关闭");
        UpdateChips();
        ShowChrome();
    }

    /// <summary>菜单里显示的剩余时间；没设定时就是 null。</summary>
    private string? SleepLabel()
    {
        if (_sleepAtEof)
        {
            return "本集结束后";
        }

        if (_sleepDeadline is not { } deadline)
        {
            return null;
        }

        var remaining = Math.Max(0, (int)Math.Round((deadline - DateTime.Now).TotalSeconds));
        return $"{remaining / 60}:{remaining % 60:00}";
    }

    private void CheckSleep()
    {
        if (_sleepDeadline is not { } deadline || DateTime.Now < deadline)
        {
            return;
        }

        _sleepDeadline = null;
        Trace.Write($"sleep fired pos={(int)_position}");
        ShowToast("定时关闭");

        // 和 macOS 一样先提示一下再关，别让窗口凭空消失。
        var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(800) };
        timer.Tick += (_, _) =>
        {
            timer.Stop();
            if (!_closed)
            {
                Close();
            }
        };
        timer.Start();
    }

    /// <summary>选集里这一集的集号（`E02` / `S01E02` 取末尾数字）。</summary>
    private int? EpisodeNumber()
    {
        var episode = _playlist.FirstOrDefault(e => e.Id == _itemId);
        if (episode is null)
        {
            return null;
        }

        // 详情页拼选集时已经算好了，直接用；没有才从角标里取。
        if (episode.Number is > 0)
        {
            return episode.Number;
        }

        var digits = new string(episode.Badge.Reverse().TakeWhile(char.IsDigit).Reverse().ToArray());
        return int.TryParse(digits, out var number) ? number : null;
    }

    /// <summary>季号从选集角标（`S01E02`）里取；电影没有季。</summary>
    private int? SeasonNumber()
    {
        var episode = _playlist.FirstOrDefault(e => e.Id == _itemId);
        if (episode?.Season is > 0)
        {
            return episode.Season;
        }

        var badge = episode?.Badge;
        if (badge is null || !badge.StartsWith('S'))
        {
            return null;
        }

        var e = badge.IndexOf('E');
        if (e <= 1)
        {
            return null;
        }

        return int.TryParse(badge[1..e], out var number) ? number : null;
    }

    /// <summary>整部剧里的第几集（详情页按各季集数算好传进来；不知道就是 null）。</summary>
    private int? AbsoluteEpisodeNumber()
    {
        var episode = _playlist.FirstOrDefault(e => e.Id == _itemId);
        return episode?.Absolute is > 0 ? episode.Absolute : null;
    }

    /// <summary>
    /// 开关本集弹幕：只影响这次播放，不写设置页总开关。
    /// 再次打开时优先用内存里的原弹幕重排，不重新联网。
    /// </summary>
    private void SetDanmaku(bool enabled)
    {
        _danmakuEnabled = enabled;

        if (DanmakuOn)
        {
            Trace.Write("danmaku enabled");
            if (_danmakuEpisodeId > 0 &&
                _danmakuCommentsCache.TryGetValue(_danmakuEpisodeId, out var cached))
            {
                // 关掉时排版已撤，再开用内存里的原弹幕按当前设置重排，不再联网。
                _ = ReloadDanmakuAsync(cached);
            }
            else
            {
                _ = LoadDanmakuAsync(manual: true);
            }
        }
        else
        {
            Trace.Write("danmaku disabled");
            _danmakuCts?.Cancel();
            _danmakuReloadCts?.Cancel();
            _danmakuReloadTimer.Stop();
            // 覆盖层是纯 UI：关掉就把排版撤了，mpv 那边没有要拆的轨。
            _danmakuDisplay.Clear();
        }

        ShowToast(DanmakuOn ? "弹幕：开" : "弹幕：关");
        UpdateChips();
        SyncDanmakuButton();
        RefreshDanmakuPanel();
        ShowChrome();
    }

    /// <summary>设置页总开关变化：停止 / 恢复加载，不改本集开关。</summary>
    private void ApplyDanmakuMasterState()
    {
        if (!_danmakuSettings.Enabled)
        {
            _danmakuCts?.Cancel();
            _danmakuReloadCts?.Cancel();
            _danmakuReloadTimer.Stop();
            _danmakuDisplay.Clear();
            SetDanmakuStatus(null);
            DanmakuPanel.Visibility = Visibility.Collapsed;
        }
        else if (_danmakuEnabled)
        {
            if (_danmakuEpisodeId > 0 &&
                _danmakuCommentsCache.TryGetValue(_danmakuEpisodeId, out var cached))
            {
                _ = ReloadDanmakuAsync(cached);
            }
            else
            {
                _ = LoadDanmakuAsync(manual: true);
            }
        }

        UpdateChips();
        SyncDanmakuButton();
        RefreshDanmakuPanel();
        ShowChrome();
    }

    // —— Trakt 观看记录 ——

    /// <summary>真正出画 5 秒后才算开始看：加载慢、拖进度都不该报 scrobble。</summary>
    private void TraktStartIfNeeded()
    {
        // 自检用的本地文件不是真实条目，别拿文件名去 Trakt 搜。
        if (!_traktEnabled || _traktState != "idle" || _paused || _eof ||
            _itemId.StartsWith("file:", StringComparison.Ordinal) ||
            _position <= 5 || EffectiveDuration <= 1)
        {
            return;
        }

        _traktState = "playing";
        TraktScrobble("start");
    }

    private void TraktPauseOrResume(bool paused)
    {
        if (paused)
        {
            if (_traktState != "playing")
            {
                return;
            }

            _traktState = "paused";
            TraktScrobble("pause");
            return;
        }

        if (_traktState == "paused")
        {
            _traktState = "playing";
            TraktScrobble("start");
        }
        else
        {
            TraktStartIfNeeded();
        }
    }

    private void TraktStop(double? progressOverride = null)
    {
        if (_traktState != "playing" && _traktState != "paused")
        {
            return;
        }

        _traktState = "stopped";
        TraktScrobble("stop", progressOverride);
    }

    /// <summary>切集 / 停止后重新开始计时；同一部剧的匹配结果可以复用，不重搜。</summary>
    private void TraktResetForNextItem()
    {
        if (_traktState is "playing" or "paused")
        {
            TraktStop();
        }

        _traktState = "idle";
    }

    private void TraktScrobble(string action, double? progressOverride = null)
    {
        // 详情页起播带的是剧名 / 片名；库页、继续观看直接起播时没有剧名，
        // 电影退回条目自己的标题，否则进度永远不上报。
        var series = !string.IsNullOrWhiteSpace(_seriesTitle)
            ? _seriesTitle!
            : MediaText.Clean(_current.Title);
        if (!_traktEnabled || string.IsNullOrWhiteSpace(series))
        {
            return;
        }

        var episode = EpisodeNumber();
        var season = SeasonNumber();
        var year = _seriesYear;
        var isSeries = episode is not null;
        var ratio = EffectiveDuration > 1 ? _position / EffectiveDuration * 100 : 0;
        var progress = progressOverride ?? Math.Clamp(ratio, 0.1, 100);
        var known = _traktMatch;

        // 串行发送：start / pause / stop 必须按顺序到 Trakt。
        // 并发时先发的 stop 可能比 start 先到，进度就被后到的 start 覆盖了。
        lock (_traktLock)
        {
            _traktChain = _traktChain
                .ContinueWith(_ => SendTraktAsync(action, series, isSeries, season, episode,
                        year, progress, known),
                    CancellationToken.None, TaskContinuationOptions.DenyChildAttach,
                    TaskScheduler.Default)
                .Unwrap();
        }
    }

    private async Task SendTraktAsync(string action, string series, bool isSeries, int? season,
        int? episode, int? year, double progress, TraktMatch? known)
    {
        try
        {
            var client = TraktClient.Shared;
            if (!client.IsLoggedIn)
            {
                return;
            }

            // 详情页带下来的 id 优先；没有（库页 / 继续观看直接起播）就用条目
            // 详情补一次 id 和年份。中文片名在 Trakt 上显示成原名，只靠标题
            // 匹配不上（「千与千寻」→ Spirited Away）。
            var matchYear = year;
            var tmdb = _seriesTmdbId;
            var imdb = _seriesImdbId;
            if (!isSeries && (tmdb is null || imdb is null || matchYear is null))
            {
                var meta = await TraktMetaAsync().ConfigureAwait(false);
                matchYear ??= meta?.Year;
                tmdb ??= meta?.Tmdb;
                imdb ??= meta?.Imdb;
            }

            TraktMatch? match;
            if (known is not null)
            {
                match = known;
            }
            else
            {
                match = await client.MatchAsync(series, matchYear, isSeries, tmdb, imdb)
                    .ConfigureAwait(false);
                if (match is not null)
                {
                    _traktMatch = match;
                }
            }

            if (match is null)
            {
                Trace.Write($"trakt skipped: 没匹配到 {series}");
                return;
            }

            await client.ScrobbleAsync(action, match, season, episode, progress)
                .ConfigureAwait(false);
            Trace.Write($"trakt {action} {match.Title} {progress:0}%");
        }
        catch (Exception ex)
        {
            Trace.Write($"trakt {action} failed: {ex.Message}");
        }
    }

    /// <summary>详情里能拿到的 Trakt 匹配信息：年份 + TMDB / IMDb id。</summary>
    private sealed record TraktMeta(int? Year, string? Tmdb, string? Imdb);

    /// <summary>
    /// 从库页 / 继续观看直接起播的电影没带年份 / id：用条目详情补一次并缓存，
    /// 否则中文片名在 Trakt 上没有年份可用，匹配不上。
    /// </summary>
    private Task<TraktMeta?> TraktMetaAsync()
    {
        lock (_traktMetaLock)
        {
            return _traktMetaTask ??= LookupTraktMetaAsync();
        }
    }

    private async Task<TraktMeta?> LookupTraktMetaAsync()
    {
        if (AppServices.Instance.Core is not { } core || string.IsNullOrWhiteSpace(_itemId))
        {
            return null;
        }

        try
        {
            var detail = await Task.Run(() => core.ItemDetail(_itemId)).ConfigureAwait(false);
            if (!detail.Ok || detail.Data is not { } data)
            {
                return null;
            }

            int? year = null;
            if (!string.IsNullOrWhiteSpace(data.ReleaseDate) && data.ReleaseDate.Length >= 4 &&
                int.TryParse(data.ReleaseDate[..4], out var parsed))
            {
                year = parsed;
            }

            return new TraktMeta(year, CleanId(data.TmdbId), CleanId(data.ImdbId));
        }
        catch (Exception)
        {
            // 取不到就按「没有年份 / id」匹配，不影响播放。
        }

        return null;
    }

    private static string? CleanId(string? value)
    {
        var trimmed = value?.Trim();
        return string.IsNullOrEmpty(trimmed) ? null : trimmed;
    }

    /// <summary>
    /// 按「剧名 + 集号」去弹弹play 找弹幕，写成 ASS 交给 mpv 当第二字幕。
    /// 没配置 AppId / AppSecret 就安静跳过（日志里留一行），不打扰观看。
    /// </summary>
    private async Task LoadDanmakuAsync(bool manual = false)
    {
        _danmakuCts?.Cancel();
        _danmakuReloadCts?.Cancel();
        _danmakuReloadTimer.Stop();

        if (!DanmakuOn)
        {
            return;
        }

        // 「短视频不自动加载」只拦自动加载；手动开开关 / 搜索 / 导入不受影响。
        var duration = Math.Max(_duration, _sourceDurationSeconds);
        if (!manual && _danmakuSettings.SkipsShortVideo(duration))
        {
            SetDanmakuStatus("视频不足 10 分钟，未自动加载弹幕");
            return;
        }

        if (_danmakuImported &&
            _danmakuCommentsCache.TryGetValue(_danmakuEpisodeId, out var imported))
        {
            _ = ReloadDanmakuAsync(imported);
            return;
        }

        var access = DanmakuAccessPolicy.Resolve(
            _danmakuSettings, DanmakuCredential.AppId, DanmakuCredential.AppSecret);
        if (access is null)
        {
            Trace.Write("danmaku skipped: 这个构建没有内置弹幕凭据");
            if (!_danmakuNoticeShown)
            {
                _danmakuNoticeShown = true;
                ShowToast("这个构建没有内置弹幕凭据");
            }

            return;
        }

        var (appId, secret) = access.Value;

        var item = _itemId;
        var cts = new CancellationTokenSource();
        _danmakuCts = cts;

        var series = _seriesTitle;
        var season = SeasonNumber();
        var episode = EpisodeNumber();
        var absolute = AbsoluteEpisodeNumber();

        // 库页直接起播没有选集，续播的选集又晚到：从库里补出剧名和季集号。
        if (string.IsNullOrWhiteSpace(series) || episode is null)
        {
            if (await ResolveDanmakuTargetAsync(item, series).ConfigureAwait(true) is { } target)
            {
                if (cts.IsCancellationRequested || _closed || _itemId != item)
                {
                    return;
                }

                Trace.Write($"danmaku target from library series={target.Series} " +
                            $"S={target.Season?.ToString() ?? "-"} " +
                            $"E={target.Episode?.ToString() ?? "-"} " +
                            $"abs={target.Absolute?.ToString() ?? "-"} item={item}");
                series ??= target.Series;
                season ??= target.Season;
                episode ??= target.Episode;
                absolute ??= target.Absolute;
            }
        }

        if (string.IsNullOrWhiteSpace(series))
        {
            Trace.Write("danmaku skipped: 没有剧名");
            return;
        }

        // 记下这一次是不是按季集匹配：选集晚到时 SetPlaylist 靠它决定要不要重来一次。
        _danmakuByEpisode = episode is not null;
        if (episode is null)
        {
            // 电影 / 没有 SxxExx 的条目：按片名去库里找剧场版。
            Trace.Write($"danmaku 没有集号，按剧场版查找 series={series}");
        }

        try
        {
            DanmakuMatch? match = null;
            int episodeId;
            if (episode is { } number)
            {
                match = await DanmakuService.Shared
                    .MatchEpisodeAsync(series!, season, number, absolute, _seriesYear,
                        _danmakuSettings, appId, secret, cts.Token)
                    .ConfigureAwait(true);
                episodeId = match.EpisodeId;
            }
            else
            {
                episodeId = await DanmakuService.Shared
                    .MovieEpisodeIdAsync(series!, _seriesYear, _danmakuSettings, appId,
                        secret, cts.Token)
                    .ConfigureAwait(true);
            }

            // 只在日志里记「用了什么名字、落到哪一集」：之前挂了整季都看不出来。
            Trace.Write($"danmaku match series={series} S={season?.ToString() ?? "-"} " +
                        $"E={episode?.ToString() ?? "-"} abs={absolute?.ToString() ?? "-"} => " +
                        (match is null
                            ? $"movie episodeId={episodeId}"
                            : $"anime={match.AnimeTitle} ep={match.EpisodeTitle} episodeId={episodeId}"));

            var comments = await DanmakuService.Shared
                .CommentsAsync(episodeId, _danmakuSettings, appId, secret, cts.Token)
                .ConfigureAwait(true);

            if (cts.IsCancellationRequested || _closed || _itemId != item)
            {
                return;
            }

            // 记住原始弹幕：改区域时只重生成 ASS，不再联网拉全量。
            _danmakuEpisodeId = episodeId;
            _danmakuImported = false;
            _danmakuCommentsCache[episodeId] = comments;
            if (_danmakuCommentsCache.Count > DanmakuCacheLimit)
            {
                _danmakuCommentsCache.Remove(_danmakuCommentsCache.Keys.First());
            }

            // 排版丢到线程池：上千条排序 / 分道不该卡 UI。
            var layout = _danmakuSettings;
            var plan = await Task.Run(
                    () => DanmakuAss.Plan(comments, layout))
                .ConfigureAwait(true);
            if (cts.IsCancellationRequested || _closed || _itemId != item)
            {
                return;
            }

            AttachDanmaku(plan, comments.Count);

            Trace.Write($"danmaku loaded {comments.Count} item={item} " +
                        $"episodeId={episodeId} area={layout.AreaPercent} " +
                        $"source={layout.ActiveSourceName}");
            UpdateChips();
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception ex)
        {
            if (_closed || _itemId != item)
            {
                return;
            }

            Trace.Write($"danmaku failed: {ex.Message} item={item}");
            SetDanmakuStatus(ex.Message);
            ShowToast(ex.Message);
        }
    }

    /// <summary>
    /// 弹幕匹配要的「剧名 + 季 + 集」。选集里没有（库页直接起播）或者选集还没到
    /// （续播）时，从条目详情和父级补一次；取不到就返回 null，照老路按剧场版找。
    /// </summary>
    private async Task<DanmakuTarget?> ResolveDanmakuTargetAsync(string itemId, string? series)
    {
        if (AppServices.Instance.Core is not { } core ||
            itemId.StartsWith("file:", StringComparison.Ordinal) ||
            itemId.StartsWith("iso:", StringComparison.Ordinal))
        {
            return null;
        }

        try
        {
            var detail = await Task.Run(() => core.ItemDetail(itemId)).ConfigureAwait(true);
            if (!detail.Ok || detail.Data is not { } data)
            {
                return null;
            }

            var title = MediaText.Clean(data.Title);
            if (!string.Equals(data.Kind, "episode", StringComparison.OrdinalIgnoreCase))
            {
                // 电影 / 单个视频：详情里的标题就是片名。
                // 剧 / 季本身不能播，别拿它的名字去搜。
                if (string.Equals(data.Kind, "series", StringComparison.OrdinalIgnoreCase) ||
                    string.Equals(data.Kind, "season", StringComparison.OrdinalIgnoreCase))
                {
                    return null;
                }

                return string.IsNullOrWhiteSpace(series) && !string.IsNullOrWhiteSpace(title)
                    ? new DanmakuTarget(title, null, null, null)
                    : null;
            }

            var seasonId = PrefixedId(itemId, data.ParentId);
            if (seasonId is null)
            {
                return null;
            }

            // 上一级是季：再上一级是剧集。从剧集这一层列集，能顺带拿到剧名和
            // 这一季前面各季的集数（绝对集号只在剧集这一层算得出来）。
            var seasonDetail = await Task.Run(() => core.ItemDetail(seasonId)).ConfigureAwait(true);
            var seriesId = seasonDetail.Ok
                ? PrefixedId(seasonId, seasonDetail.Data?.ParentId)
                : null;

            var (items, name, _) = seriesId is not null
                ? await Playlists.LoadAsync(core, seriesId, null, null, seasonId)
                    .ConfigureAwait(true)
                : await Playlists.LoadAsync(core, seasonId).ConfigureAwait(true);
            if (seriesId is null)
            {
                // 只有季这一层时拿到的是季名（「Season 2」），不能当剧名去搜。
                name = series;
            }

            var target = items.FirstOrDefault(episode => episode.Id == itemId)
                         ?? items.FirstOrDefault(episode => IdTail(episode.Id) == IdTail(itemId));
            if (target is null)
            {
                return null;
            }

            return new DanmakuTarget(name ?? series, target.Season, target.Number, target.Absolute);
        }
        catch (Exception ex)
        {
            Trace.Write($"danmaku target failed: {ex.Message} item={itemId}");
            return null;
        }
    }

    /// <summary>父级 id 有时是裸 guid：补上当前条目 id 里的「源:」前缀。</summary>
    private static string? PrefixedId(string itemId, string? parentId)
    {
        if (string.IsNullOrWhiteSpace(parentId))
        {
            return null;
        }

        if (parentId.Contains(':'))
        {
            return parentId;
        }

        var colon = itemId.IndexOf(':');
        return colon > 0 ? itemId[..(colon + 1)] + parentId : parentId;
    }

    /// <summary>id 冒号后面的部分：库里给的 id 和选集里的 id 前缀写法有时不一致。</summary>
    private static string IdTail(string id)
    {
        var colon = id.IndexOf(':');
        return colon >= 0 ? id[(colon + 1)..] : id;
    }

    /// <summary>首次挂弹幕：把排版交给覆盖层，下一帧就画。</summary>
    private void AttachDanmaku(DanmakuPlan plan, int count)
    {
        _danmakuDisplay.Attach(plan);
        _danmakuCount = count;
        Trace.Write($"danmaku attached events={plan.Events.Count}");
    }

    /// <summary>区域变了：覆盖层直接换排版。</summary>
    private void SwapDanmakuTrack(DanmakuPlan plan)
    {
        _danmakuDisplay.Attach(plan);

        Trace.Write($"danmaku reloaded events={plan.Events.Count}");
        UpdateChips();
    }

    /// <summary>
    /// 显示状态变化 → 覆盖层：覆盖层渲染只认它自己的 Plan 属性，这里把唯一
    /// 状态源投影过去并踢一帧重画。窗口与覆盖层因此永远是同一份排版，
    /// 不会再出现「只清了窗口字段、覆盖层照画旧排版」的关闭失效。
    /// </summary>
    private void SyncDanmakuOverlay()
    {
        DanmakuOverlay.Plan = _danmakuDisplay.Plan;
        DanmakuOverlay.Refresh();
    }

    /// <summary>
    /// 用内存里的原弹幕按当前区域 / 字号 / 速度重生成 ASS（不联网），写完回 UI 线程换轨。
    /// </summary>
    private async Task ReloadDanmakuAsync(List<DanmakuComment> comments)
    {
        if (!DanmakuOn || _ipc is null)
        {
            return;
        }

        _danmakuReloadCts?.Cancel();
        var cts = new CancellationTokenSource();
        _danmakuReloadCts = cts;

        var item = _itemId;
        var episodeId = _danmakuEpisodeId;
        var layout = _danmakuSettings;
        try
        {
            var plan = await Task.Run(
                () => DanmakuAss.Plan(comments, layout), cts.Token)
                .ConfigureAwait(true);
            if (cts.IsCancellationRequested || _closed || _itemId != item || !DanmakuOn)
            {
                return;
            }

            SwapDanmakuTrack(plan);
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception ex)
        {
            if (!_closed && _itemId == item)
            {
                Trace.Write($"danmaku reload failed: {ex.Message}");
            }
        }
    }

    /// <summary>面板跟字幕样式面板一样夹宽 / 限高，窄窗和矮窗口都不被切掉，也不压控制条。</summary>
    private void UpdateDanmakuPanelSize() => ApplySidePanelBounds(DanmakuPanel, 580, 400);

    /// <summary>关→开弹幕时自动弹出；同时只留一个右侧面板。</summary>
    private void ShowDanmakuPanel()
    {
        if (!_danmakuSettings.Enabled)
        {
            return;
        }

        CloseOpenMenu();
        EpisodePanel.Visibility = Visibility.Collapsed;
        ChapterPanel.Visibility = Visibility.Collapsed;
        MediaInfoPanel.Visibility = Visibility.Collapsed;
        SubtitleStylePanel.Visibility = Visibility.Collapsed;

        UpdateDanmakuPanelSize();
        RefreshDanmakuPanel();
        DanmakuPanel.Visibility = Visibility.Visible;
        ShowChrome();
    }

    /// <summary>「更多」菜单里的弹幕设置入口：再点一次收起。</summary>
    private void ToggleDanmakuPanel()
    {
        if (DanmakuPanel.Visibility == Visibility.Visible)
        {
            DanmakuPanel.Visibility = Visibility.Collapsed;
            ShowChrome();
            return;
        }

        ShowDanmakuPanel();
    }

    private void OnCloseDanmakuPanelClick(object sender, RoutedEventArgs e) =>
        DanmakuPanel.Visibility = Visibility.Collapsed;

    /// <summary>面板顶部的本集开关：只影响这次播放，不写设置页总开关。</summary>
    private void OnDanmakuPanelSwitchChanged(object sender, RoutedEventArgs e)
    {
        if (!_danmakuPanelReady || _danmakuPanelSyncing)
        {
            return;
        }

        SetDanmaku(DanmakuPanelSwitch.IsChecked == true);
    }

    /// <summary>用当前设置回填源 / 字体 / 类型 / 关键词 / 加减行（不触发用户改动）。</summary>
    private void RefreshDanmakuPanel()
    {
        if (!_danmakuPanelReady || DanmakuSourceBox is null || DanmakuFontBox is null ||
            DanmakuShowFloatingSwitch is null || DanmakuShowTopSwitch is null ||
            DanmakuShowBottomSwitch is null || DanmakuStatusText is null)
        {
            return;
        }

        _danmakuPanelSyncing = true;
        try
        {
            var settings = _danmakuSettings;
            DanmakuPanelSwitch.IsChecked = _danmakuEnabled;
            DanmakuStatusText.Text = _danmakuStatus ?? "";

            DanmakuSourceBox.Items.Clear();
            foreach (var source in settings.Sources)
            {
                DanmakuSourceBox.Items.Add(new ComboBoxItem
                {
                    Content = source.Name,
                    Tag = source.Url,
                });
            }

            for (var index = 0; index < DanmakuSourceBox.Items.Count; index++)
            {
                if (DanmakuSourceBox.Items[index] is ComboBoxItem item &&
                    (item.Tag as string) == settings.ActiveSourceUrl)
                {
                    DanmakuSourceBox.SelectedIndex = index;
                    break;
                }
            }

            DanmakuFontBox.SelectedIndex = settings.Font == DanmakuFont.Serif ? 1 : 0;
            DanmakuShowFloatingSwitch.IsChecked = settings.ShowFloating;
            DanmakuShowTopSwitch.IsChecked = settings.ShowTop;
            DanmakuShowBottomSwitch.IsChecked = settings.ShowBottom;
            DanmakuMergeSwitch.IsChecked = settings.MergeDuplicates;
            BuildDanmakuSteppers();
            BuildDanmakuKeywords();
        }
        finally
        {
            _danmakuPanelSyncing = false;
        }
    }

    /// <summary>显示设置的加减行：每项可加减、可单独重置（值回默认时隐藏重置）。</summary>
    private void BuildDanmakuSteppers()
    {
        if (DanmakuSteppersPanel is null)
        {
            return;
        }

        DanmakuSteppersPanel.Children.Clear();
        var settings = _danmakuSettings;
        AddStepper("延迟", value => value.DelaySeconds,
            (value, next) => value.DelaySeconds = next, DanmakuSettings.MinDelay,
            DanmakuSettings.MaxDelay, DanmakuSettings.StepDelay, 0,
            $"{settings.DelaySeconds} 秒");
        AddStepper("字号", value => value.FontPercent,
            (value, next) => value.FontPercent = next, DanmakuSettings.MinFont,
            DanmakuSettings.MaxFont, DanmakuSettings.StepFont, 100,
            $"{settings.FontPercent}%");
        AddStepper("描边", value => value.StrokeWidth,
            (value, next) => value.StrokeWidth = next, DanmakuSettings.MinStroke,
            DanmakuSettings.MaxStroke, DanmakuSettings.StepStroke, 2,
            settings.StrokeWidth == 0 ? "无" : settings.StrokeWidth.ToString());
        AddStepper("行距", value => value.LineSpacingPercent,
            (value, next) => value.LineSpacingPercent = next, DanmakuSettings.MinLineSpacing,
            DanmakuSettings.MaxLineSpacing, DanmakuSettings.StepLineSpacing, 100,
            $"{settings.LineSpacingPercent}%");
        AddStepper("速度", value => value.SpeedPercent,
            (value, next) => value.SpeedPercent = next, DanmakuSettings.MinSpeed,
            DanmakuSettings.MaxSpeed, DanmakuSettings.StepSpeed, 100,
            $"{settings.SpeedPercent}%");
        AddStepper("不透明度", value => value.OpacityPercent,
            (value, next) => value.OpacityPercent = next, DanmakuSettings.MinOpacity,
            DanmakuSettings.MaxOpacity, DanmakuSettings.StepOpacity, 100,
            $"{settings.OpacityPercent}%");
        AddStepper("显示区域", value => value.AreaPercent,
            (value, next) => value.AreaPercent = next, DanmakuSettings.MinArea,
            DanmakuSettings.MaxArea, DanmakuSettings.StepArea, 50,
            settings.AreaPercent == 100 ? "全屏" : $"{settings.AreaPercent}%");
        AddStepper("行数", value => value.Lanes,
            (value, next) => value.Lanes = next, 0, DanmakuSettings.MaxLanes,
            DanmakuSettings.StepLanes, 0,
            settings.Lanes == 0 ? "自动" : $"{settings.Lanes} 行");
    }

    private void AddStepper(string title, Func<DanmakuSettings, int> get,
        Action<DanmakuSettings, int> set, int min, int max, int step, int defaultValue,
        string text)
    {
        var row = new Grid { Margin = new Thickness(0, 2, 0, 2) };
        row.ColumnDefinitions.Add(new ColumnDefinition());
        for (var i = 0; i < 4; i++)
        {
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        }

        row.Children.Add(new TextBlock
        {
            Text = title,
            FontSize = (double)FindResource("TokenTypeCaption"),
            Foreground = (Brush)FindResource("TextBrush"),
            VerticalAlignment = VerticalAlignment.Center,
        });

        var current = get(_danmakuSettings);
        var minus = new Button
        {
            Content = "−",
            Style = (Style)FindResource("GhostButton"),
            Padding = new Thickness(6, 1, 6, 1),
            FontSize = (double)FindResource("TokenTypeCaption"),
            MinWidth = 26,
            VerticalAlignment = VerticalAlignment.Center,
            IsEnabled = current > min,
        };
        Grid.SetColumn(minus, 1);
        row.Children.Add(minus);

        var valueText = new TextBlock
        {
            Text = text,
            FontSize = 11.5,
            Foreground = (Brush)FindResource("FaintBrush"),
            Width = 62,
            TextAlignment = TextAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
        };
        Grid.SetColumn(valueText, 2);
        row.Children.Add(valueText);

        var plus = new Button
        {
            Content = "+",
            Style = (Style)FindResource("GhostButton"),
            Padding = new Thickness(6, 1, 6, 1),
            FontSize = (double)FindResource("TokenTypeCaption"),
            MinWidth = 26,
            VerticalAlignment = VerticalAlignment.Center,
            IsEnabled = current < max,
        };
        Grid.SetColumn(plus, 3);
        row.Children.Add(plus);

        var reset = new Button
        {
            Content = "↺",
            Style = (Style)FindResource("GhostButton"),
            Padding = new Thickness(4, 1, 4, 1),
            FontSize = 11,
            Margin = new Thickness(4, 0, 0, 0),
            VerticalAlignment = VerticalAlignment.Center,
            ToolTip = "恢复默认",
            Visibility = current == defaultValue ? Visibility.Collapsed : Visibility.Visible,
        };
        Grid.SetColumn(reset, 4);
        row.Children.Add(reset);

        DanmakuSteppersPanel.Children.Add(row);

        void Change(int delta)
        {
            var now = get(_danmakuSettings);
            var target = Math.Clamp(now + delta, min, max);
            UpdateDanmakuSettings(_danmakuSettings.Clone(value => set(value, target)),
                debounceSave: true);
        }

        minus.Click += (_, _) => Change(-step);
        plus.Click += (_, _) => Change(step);
        reset.Click += (_, _) => UpdateDanmakuSettings(
            _danmakuSettings.Clone(value => set(value, defaultValue)));
    }

    private void BuildDanmakuKeywords()
    {
        if (DanmakuKeywordPanel is null)
        {
            return;
        }

        DanmakuKeywordPanel.Children.Clear();
        foreach (var word in _danmakuSettings.BlockKeywords)
        {
            var chip = new Button
            {
                Content = $"{word}  ×",
                Tag = word,
                Style = (Style)FindResource("GhostButton"),
                Padding = new Thickness(8, 3, 8, 3),
                FontSize = 11.5,
                Margin = new Thickness(0, 0, 6, 6),
            };
            chip.Click += OnDanmakuKeywordDeleteClick;
            DanmakuKeywordPanel.Children.Add(chip);
        }
    }

    private void OnDanmakuSourceChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_danmakuPanelSyncing || DanmakuSourceBox.SelectedItem is not ComboBoxItem item ||
            item.Tag is not string url)
        {
            return;
        }

        UpdateDanmakuSettings(_danmakuSettings.Clone(value => value.SourceUrl = url));
    }

    private void OnDanmakuFontChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_danmakuPanelSyncing || DanmakuFontBox.SelectedItem is not ComboBoxItem item)
        {
            return;
        }

        var font = (item.Tag as string) == "serif" ? DanmakuFont.Serif : DanmakuFont.System;
        UpdateDanmakuSettings(_danmakuSettings.Clone(value => value.Font = font));
    }

    private void OnDanmakuTypeChanged(object sender, RoutedEventArgs e)
    {
        if (_danmakuPanelSyncing ||
            DanmakuShowFloatingSwitch is null || DanmakuShowTopSwitch is null ||
            DanmakuShowBottomSwitch is null || DanmakuMergeSwitch is null)
        {
            return;
        }

        UpdateDanmakuSettings(_danmakuSettings.Clone(value =>
        {
            value.ShowFloating = DanmakuShowFloatingSwitch.IsChecked == true;
            value.ShowTop = DanmakuShowTopSwitch.IsChecked == true;
            value.ShowBottom = DanmakuShowBottomSwitch.IsChecked == true;
            value.MergeDuplicates = DanmakuMergeSwitch.IsChecked == true;
        }));
    }

    private void OnDanmakuKeywordAddClick(object sender, RoutedEventArgs e)
    {
        if (DanmakuKeywordBox is null)
        {
            return;
        }

        var next = _danmakuSettings.AddingKeyword(DanmakuKeywordBox.Text);
        if (next != _danmakuSettings)
        {
            UpdateDanmakuSettings(next);
        }

        DanmakuKeywordBox.Text = "";
    }

    private void OnDanmakuKeywordDeleteClick(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string word })
        {
            return;
        }

        UpdateDanmakuSettings(_danmakuSettings.Clone(value =>
            value.BlockKeywords = value.BlockKeywords.Where(item => item != word).ToList()));
    }

    /// <summary>手动搜索：结果点一条就换上来；成功才记搜索记录。</summary>
    private async void OnDanmakuSearchClick(object sender, RoutedEventArgs e)
    {
        var title = DanmakuSearchTitleBox.Text.Trim();
        if (title.Length == 0)
        {
            DanmakuSearchHint.Text = "先填片名";
            return;
        }

        if (!_danmakuSettings.Enabled)
        {
            return;
        }

        var access = DanmakuAccessPolicy.Resolve(
            _danmakuSettings, DanmakuCredential.AppId, DanmakuCredential.AppSecret);
        if (access is null)
        {
            DanmakuSearchHint.Text = "这个构建没有内置弹幕凭据";
            return;
        }

        var (appId, secret) = access.Value;
        var episode = ParseOptionalInt(DanmakuSearchEpisodeBox);
        var year = ParseOptionalInt(DanmakuSearchYearBox);
        _danmakuSearchCts?.Cancel();
        var cts = new CancellationTokenSource();
        _danmakuSearchCts = cts;
        DanmakuSearchHint.Text = "搜索中…";
        DanmakuSearchResultsPanel.Children.Clear();

        try
        {
            var results = await DanmakuService.Shared.SearchResultsAsync(title, episode, year,
                _danmakuSettings, appId, secret, cts.Token).ConfigureAwait(true);
            if (cts.IsCancellationRequested || _closed)
            {
                return;
            }

            DanmakuSearchHint.Text = results.Count == 0
                ? "没有搜到结果"
                : $"共 {results.Count} 条，点一条换上";
            foreach (var result in results)
            {
                var button = new Button
                {
                    Content = new TextBlock
                    {
                        Text = result.AnimeTitle
                               + (result.Year is { } found ? $" · {found}" : "")
                               + "   " + result.EpisodeTitle,
                        FontSize = 11.5,
                        TextTrimming = TextTrimming.CharacterEllipsis,
                    },
                    Tag = result,
                    Style = (Style)FindResource("GhostButton"),
                    HorizontalContentAlignment = HorizontalAlignment.Left,
                    Padding = new Thickness(8, 5, 8, 5),
                    Margin = new Thickness(0, 0, 0, 4),
                };
                button.Click += OnDanmakuSearchResultClick;
                DanmakuSearchResultsPanel.Children.Add(button);
            }

            if (_danmakuSettings.SaveHistory)
            {
                _danmakuSettings = _danmakuSettings
                    .AddingHistory(new DanmakuHistoryEntry(title, episode, year)).Normalized();
                PersistDanmakuSettings();
            }
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception ex)
        {
            DanmakuSearchHint.Text = ex.Message;
        }
    }

    private async void OnDanmakuSearchResultClick(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: DanmakuSearchResult result })
        {
            return;
        }

        if (!_danmakuSettings.Enabled)
        {
            return;
        }

        var access = DanmakuAccessPolicy.Resolve(
            _danmakuSettings, DanmakuCredential.AppId, DanmakuCredential.AppSecret);
        if (access is null)
        {
            SetDanmakuStatus("这个构建没有内置弹幕凭据");
            return;
        }

        var (appId, secret) = access.Value;
        _danmakuEnabled = true;
        _danmakuCts?.Cancel();
        var cts = new CancellationTokenSource();
        _danmakuCts = cts;
        SetDanmakuStatus("加载弹幕…");
        try
        {
            var comments = await DanmakuService.Shared
                .CommentsAsync(result.EpisodeId, _danmakuSettings, appId, secret, cts.Token)
                .ConfigureAwait(true);
            if (cts.IsCancellationRequested || _closed || _ipc is null)
            {
                return;
            }

            _danmakuEpisodeId = result.EpisodeId;
            _danmakuImported = false;
            _danmakuCommentsCache[result.EpisodeId] = comments;
            var layout = _danmakuSettings;
            var plan = await Task.Run(
                () => DanmakuAss.Plan(comments, layout)).ConfigureAwait(true);
            if (cts.IsCancellationRequested || _closed)
            {
                return;
            }

            AttachDanmaku(plan, comments.Count);
            SyncDanmakuButton();
            SetDanmakuStatus($"弹幕 {comments.Count}");
            if (_danmakuSettings.SaveHistory)
            {
                _danmakuSettings = _danmakuSettings.AddingHistory(
                    new DanmakuHistoryEntry(result.AnimeTitle, Year: result.Year,
                        EpisodeId: result.EpisodeId)).Normalized();
                PersistDanmakuSettings();
            }

            UpdateChips();
            RefreshDanmakuPanel();
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception ex)
        {
            Trace.Write($"danmaku search result failed: {ex.Message}");
            SetDanmakuStatus(ex.Message);
        }
    }

    /// <summary>导入本地 xml / json / ass：只影响本次播放，不写设置、不联网。</summary>
    private async void OnDanmakuImportClick(object sender, RoutedEventArgs e)
    {
        var dialog = new Microsoft.Win32.OpenFileDialog
        {
            Title = "导入弹幕文件",
            Filter = "弹幕文件|*.xml;*.json;*.ass;*.ssa|所有文件|*.*",
            CheckFileExists = true,
        };
        if (dialog.ShowDialog(this) != true)
        {
            return;
        }

        try
        {
            var info = new FileInfo(dialog.FileName);
            if (info.Length > DanmakuImport.MaxBytes)
            {
                ShowToast("文件超过 20 MB，未导入");
                return;
            }

            if (!_danmakuSettings.Enabled)
            {
                return;
            }

            var bytes = await File.ReadAllBytesAsync(dialog.FileName);
            var comments = await Task.Run(() => DanmakuImport.Parse(dialog.FileName, bytes));
            // 导入后直接显示：只打开本集开关，不写设置页总开关。
            _danmakuEnabled = true;
            SyncDanmakuButton();

            _danmakuEpisodeId = 0;
            _danmakuImported = true;
            _danmakuCommentsCache[0] = comments;
            var layout = _danmakuSettings;
            var plan = await Task.Run(() => DanmakuAss.Plan(comments, layout));
            AttachDanmaku(plan, comments.Count);
            SetDanmakuStatus($"导入 {comments.Count} 条");
            UpdateChips();
            RefreshDanmakuPanel();
            ShowToast($"已导入 {comments.Count} 条弹幕");
        }
        catch (Exception ex)
        {
            Trace.Write($"danmaku import failed: {ex.Message}");
            SetDanmakuStatus(ex.Message);
            ShowToast(ex.Message);
        }
    }

    /// <summary>只把显示类设置恢复默认，不动开关 / 源 / 搜索记录 / 关键词。</summary>
    private void OnDanmakuResetClick(object sender, RoutedEventArgs e)
    {
        var defaults = new DanmakuSettings();
        UpdateDanmakuSettings(_danmakuSettings.Clone(value =>
        {
            value.AreaPercent = defaults.AreaPercent;
            value.FontPercent = defaults.FontPercent;
            value.SpeedPercent = defaults.SpeedPercent;
            value.OpacityPercent = defaults.OpacityPercent;
            value.StrokeWidth = defaults.StrokeWidth;
            value.LineSpacingPercent = defaults.LineSpacingPercent;
            value.DelaySeconds = defaults.DelaySeconds;
            value.Lanes = defaults.Lanes;
            value.Font = defaults.Font;
            value.ShowFloating = defaults.ShowFloating;
            value.ShowTop = defaults.ShowTop;
            value.ShowBottom = defaults.ShowBottom;
            value.FixedToScroll = defaults.FixedToScroll;
            value.MergeDuplicates = defaults.MergeDuplicates;
        }));
    }

    private static int? ParseOptionalInt(TextBox box)
        => int.TryParse(box.Text.Trim(), out var value) ? value : null;

    private void SetDanmakuArea(int percent, bool debounceSave = false)
        => UpdateDanmakuSettings(_danmakuSettings.Clone(value =>
                value.AreaPercent = Math.Clamp(percent, DanmakuSettings.MinArea,
                    DanmakuSettings.MaxArea)),
            debounceSave);

    private void SetDanmakuFont(int percent, bool debounceSave = false)
        => UpdateDanmakuSettings(_danmakuSettings.Clone(value =>
                value.FontPercent = Math.Clamp(percent, DanmakuSettings.MinFont,
                    DanmakuSettings.MaxFont)),
            debounceSave);

    private void SetDanmakuSpeed(int percent, bool debounceSave = false)
        => UpdateDanmakuSettings(_danmakuSettings.Clone(value =>
                value.SpeedPercent = Math.Clamp(percent, DanmakuSettings.MinSpeed,
                    DanmakuSettings.MaxSpeed)),
            debounceSave);

    private void SaveDanmakuSettings(bool debounceSave)
    {
        if (debounceSave)
        {
            _danmakuAreaSaveTimer.Stop();
            _danmakuAreaSaveTimer.Start();
        }
        else
        {
            _danmakuAreaSaveTimer.Stop();
            AppServices.Instance.Settings.Save();
        }
    }

    private void OnDanmakuAreaSaveTick(object? sender, EventArgs e)
    {
        _danmakuAreaSaveTimer.Stop();
        AppServices.Instance.Settings.Save();
    }

    /// <summary>
    /// 设置页改了弹幕设置：同步总开关 / 显示项到这里，再按需重载 ASS。
    /// 总开关关闭时停止加载并隐藏入口；打开时按本集开关决定是否恢复。
    /// 只改外观时做 350ms 去抖，连续加减不会每帧都重新生成 ASS，也不会重新联网。
    /// </summary>
    public void ApplyDanmakuSettings()
    {
        var master = AppServices.Instance.Settings.EffectiveDanmaku;
        var masterChanged = master.Enabled != _danmakuSettings.Enabled;
        var sourceChanged = master.ActiveSourceUrl != _danmakuSettings.ActiveSourceUrl
                            || master.Convert != _danmakuSettings.Convert;
        _danmakuSettings = master;
        if (sourceChanged)
        {
            _danmakuCommentsCache.Clear();
            _danmakuEpisodeId = 0;
            _danmakuImported = false;
        }

        RefreshDanmakuPanel();

        if (masterChanged)
        {
            ApplyDanmakuMasterState();
            return;
        }

        if (sourceChanged)
        {
            if (DanmakuOn)
            {
                _ = LoadDanmakuAsync(manual: true);
            }

            return;
        }

        ScheduleDanmakuReload();
    }

    private void ScheduleDanmakuReload()
    {
        if (!DanmakuOn || !_danmakuCommentsCache.ContainsKey(_danmakuEpisodeId))
        {
            return;
        }

        _danmakuReloadTimer.Stop();
        _danmakuReloadTimer.Start();
    }

    private void OnDanmakuReloadTick(object? sender, EventArgs e)
    {
        _danmakuReloadTimer.Stop();
        if (!DanmakuOn ||
            !_danmakuCommentsCache.TryGetValue(_danmakuEpisodeId, out var comments))
        {
            return;
        }

        _ = ReloadDanmakuAsync(comments);
    }

    /// <summary>搜索当前这一集的在线字幕（OpenSubtitles）。</summary>
    private async Task SearchSubtitlesAsync()
    {
        if (_subtitleSearching)
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        var apiKey = settings.OpenSubtitlesApiKey;
        if (string.IsNullOrWhiteSpace(apiKey))
        {
            ShowToast("字幕搜索需要先在「设置 → 弹幕 / 字幕」里填 OpenSubtitles API Key");
            Trace.Write("subtitles skipped: 未配置 openSubtitlesApiKey");
            return;
        }

        _subtitleSearching = true;
        _subtitleCts?.Cancel();
        _subtitleCts = new CancellationTokenSource();
        var token = _subtitleCts.Token;
        _subtitleResults.Clear();
        ShowToast("正在搜索字幕…");

        var query = string.IsNullOrWhiteSpace(_seriesTitle) ? _current.Title : _seriesTitle!;
        var season = SeasonNumber();
        var episode = EpisodeNumber();
        Trace.Write($"subtitles search {query} S{season?.ToString() ?? "-"}E{episode?.ToString() ?? "-"}");

        try
        {
            var results = await OpenSubtitlesService.Shared.SearchAsync(
                query, season, episode, apiKey!,
                settings.OpenSubtitlesUsername, settings.OpenSubtitlesPassword,
                settings.SubtitleLanguages ?? "zh-cn,zh-tw,en", token).ConfigureAwait(true);

            if (token.IsCancellationRequested || _closed)
            {
                return;
            }

            _subtitleResults.Clear();
            _subtitleResults.AddRange(results);
            Trace.Write($"subtitles results={results.Count}");
            OpenSubtitleResultsMenu();
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception ex)
        {
            if (_closed)
            {
                return;
            }

            Trace.Write($"subtitles search failed: {ex.Message}");
            ShowToast(ex.Message);
        }
        finally
        {
            _subtitleSearching = false;
        }
    }

    private void OpenSubtitleResultsMenu()
    {
        if (_subtitleResults.Count == 0)
        {
            ShowToast("没搜到字幕");
            return;
        }

        var choices = new List<MenuEntry>();
        foreach (var result in _subtitleResults.Take(20))
        {
            var value = result;
            choices.Add(MenuEntry.Item(value.Detail, false,
                () => _ = DownloadSubtitleAsync(value)));
        }

        OpenMenu(MoreButton, choices);
    }

    /// <summary>下载并挂上主字幕；已经挂着的弹幕再绑回去，别被顶掉。</summary>
    private async Task DownloadSubtitleAsync(SubtitleResult result)
    {
        var settings = AppServices.Instance.Settings;
        var apiKey = settings.OpenSubtitlesApiKey;
        if (string.IsNullOrWhiteSpace(apiKey))
        {
            ShowToast("字幕搜索需要先在「设置 → 弹幕 / 字幕」里填 OpenSubtitles API Key");
            return;
        }

        ShowToast("正在下载字幕…");
        try
        {
            _subtitleCts ??= new CancellationTokenSource();
            var path = await OpenSubtitlesService.Shared.DownloadAsync(
                result, apiKey!, settings.OpenSubtitlesUsername,
                settings.OpenSubtitlesPassword, _subtitleCts.Token).ConfigureAwait(true);

            if (_closed)
            {
                return;
            }

            _ipc?.Command("sub-add", path.Replace('\\', '/'), "select");

            ShowToast($"字幕已加载：{result.LanguageLabel}");
            Trace.Write($"subtitles applied {result.LanguageLabel} {Path.GetFileName(path)}");
            UpdateChips();
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception ex)
        {
            Trace.Write($"subtitles download failed: {ex.Message}");
            ShowToast(ex.Message);
        }
    }

    // —— 截图 ——

    private void OnShotClick(object sender, RoutedEventArgs e) => TakeScreenshot();

    /// <summary>自检：让 mpv 把当前解码帧写成 PNG（不依赖桌面能不能截屏）。</summary>
    public bool SaveVideoFrameForShot(string file)
    {
        if (_ipc is null || string.IsNullOrWhiteSpace(file))
        {
            return false;
        }

        try
        {
            var folder = Path.GetDirectoryName(file);
            if (!string.IsNullOrWhiteSpace(folder))
            {
                Directory.CreateDirectory(folder);
            }

            _ipc.Command("screenshot-to-file", file.Replace('\\', '/'), "video");
            Trace.Write("frame " + file);
            return true;
        }
        catch (Exception ex)
        {
            Trace.Write("frame failed: " + ex.Message);
            return false;
        }
    }

    private void TakeScreenshot()
    {
        if (_ipc is null)
        {
            return;
        }

        try
        {
            var folder = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.MyPictures), "DVPlayer");
            Directory.CreateDirectory(folder);

            var name = string.Join("_", (_current.Title ?? "截图")
                .Split(Path.GetInvalidFileNameChars(), StringSplitOptions.RemoveEmptyEntries));
            var file = Path.Combine(folder, $"{name}_{DateTime.Now:yyyyMMdd_HHmmss}.png");

            // mpv 的路径参数用正斜杠，省得反斜杠被当成转义。
            _ipc.Command("screenshot-to-file", file.Replace('\\', '/'), "video");
            Trace.Write("screenshot " + file);
        }
        catch (Exception ex)
        {
            Trace.Write("screenshot failed: " + ex.Message);
        }
    }

    // —— 选集 ——

    private void RenderPlaylist()
    {
        EpisodesButton.Visibility = _playlist.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        if (_playlist.Count == 0)
        {
            return;
        }

        EpisodePanelTitle.Text = _isLocalDisc ? "标题" : "选集";
        EpisodePanelMeta.Text = _isLocalDisc
            ? $"{_playlist.Count} 个标题"
            : $"{_playlist.Count} 集";
        EpisodesButton.ToolTip = _isLocalDisc ? "标题" : "选集";

        var rows = _playlist.Select(episode =>
        {
            var row = new EpisodeRow
            {
                Id = episode.Id,
                Badge = episode.Badge,
                Meta = episode.Meta,
                PosterPath = episode.PosterPath,
                Initial = Palette.InitialOf(episode.Badge),
                IsWatched = episode.Watched,
                IsSelected = episode.Id == _itemId,
            };
            row.UseGradient(episode.Id + episode.Badge);
            return row;
        }).ToList();

        EpisodeList.ItemsSource = rows;
        _ = Task.WhenAll(rows.Select(row => row.ApplyPosterAsync(row.PosterPath)));
        UpdateEpisodePanelSize();
    }

    private void UpdatePlaylistSelection()
    {
        if (EpisodeList.ItemsSource is not List<EpisodeRow> rows)
        {
            return;
        }

        foreach (var row in rows)
        {
            row.IsSelected = row.Id == _itemId;
        }
    }

    private void OnEpisodesClick(object sender, RoutedEventArgs e)
    {
        CloseOpenMenu();
        ChapterPanel.Visibility = Visibility.Collapsed;
        MediaInfoPanel.Visibility = Visibility.Collapsed;
        SubtitleStylePanel.Visibility = Visibility.Collapsed;
        DanmakuPanel.Visibility = Visibility.Collapsed;
        UpdateEpisodePanelSize();
        EpisodePanel.Visibility = EpisodePanel.Visibility == Visibility.Visible
            ? Visibility.Collapsed
            : Visibility.Visible;

        if (EpisodePanel.Visibility == Visibility.Visible)
        {
            ScrollPlaylistToCurrent();
        }

        Trace.Write($"episodes panel={EpisodePanel.Visibility} n={_playlist.Count} " +
                    $"rows={EpisodeList.Items.Count}");
        ShowChrome();
    }

    private void ScrollPlaylistToCurrent()
    {
        if (EpisodeList.ItemsSource is not List<EpisodeRow> rows)
        {
            return;
        }

        var index = rows.FindIndex(row => row.Id == _itemId);
        if (index < 0)
        {
            return;
        }

        // 放到列表中间附近，前后都能看到。
        Dispatcher.BeginInvoke(DispatcherPriority.Loaded, () =>
        {
            if (EpisodeList.ItemContainerGenerator.ContainerFromIndex(index) is FrameworkElement container)
            {
                container.BringIntoView();
            }
        });
    }

    // —— 章节 ——

    /// <summary>
    /// 章节按钮可见性：有章节才出现（无章节的文件不摆点了是空面板的按钮，
    /// 和选集按钮同一约定）；角标同步章数。
    /// </summary>
    private void UpdateChapterButton()
    {
        ChapterButton.Visibility = _chapters.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        ChapterCountText.Text = _chapters.Count.ToString();
        ChapterButton.ToolTip = _chapters.Count > 0 ? $"章节（{_chapters.Count}）" : "章节";
    }

    /// <summary>章节面板尺寸：和选集面板同一套夹宽 / 限高规则。</summary>
    private void UpdateChapterPanelSize() => ApplySidePanelBounds(ChapterPanel, 580, 380);

    /// <summary>渲染章节列表：一行一章（起点时间 + 标题），正在播的章高亮。</summary>
    private void RenderChapterList()
    {
        ChapterPanelMeta.Text = $"共 {_chapters.Count} 章";

        var current = Chapters.CurrentIndex(_chapters, _position);
        var rows = _chapters.Select(chapter => new ChapterRow
        {
            Index = chapter.Index,
            Time = Format(chapter.StartSeconds),
            Title = Chapters.DisplayTitle(chapter),
            IsSelected = chapter.Index == current,
        }).ToList();

        ChapterList.ItemsSource = rows;
        _chapterRows = rows;
    }

    /// <summary>播放位置变化时跟着刷高亮（行模型判重，没换章不重绘）。</summary>
    private void UpdateChapterSelection()
    {
        if (_chapterRows is null)
        {
            return;
        }

        var current = Chapters.CurrentIndex(_chapters, _position);
        foreach (var row in _chapterRows)
        {
            row.IsSelected = row.Index == current;
        }
    }

    private void ScrollChapterListToCurrent()
    {
        if (_chapterRows is null)
        {
            return;
        }

        var current = Chapters.CurrentIndex(_chapters, _position);
        var index = current is { } value
            ? _chapterRows.FindIndex(row => row.Index == value)
            : -1;
        if (index < 0)
        {
            return;
        }

        // 放到列表中间附近，前后都能看到（和选集列表同一约定）。
        Dispatcher.BeginInvoke(DispatcherPriority.Loaded, () =>
        {
            if (ChapterList.ItemContainerGenerator.ContainerFromIndex(index) is FrameworkElement container)
            {
                container.BringIntoView();
            }
        });
    }

    /// <summary>章节按钮：开合章节面板（和选集按钮互斥）。</summary>
    private void OnChaptersClick(object sender, RoutedEventArgs e)
    {
        CloseOpenMenu();
        EpisodePanel.Visibility = Visibility.Collapsed;
        MediaInfoPanel.Visibility = Visibility.Collapsed;
        SubtitleStylePanel.Visibility = Visibility.Collapsed;
        DanmakuPanel.Visibility = Visibility.Collapsed;
        UpdateChapterPanelSize();
        ChapterPanel.Visibility = ChapterPanel.Visibility == Visibility.Visible
            ? Visibility.Collapsed
            : Visibility.Visible;

        if (ChapterPanel.Visibility == Visibility.Visible)
        {
            RenderChapterList();
            ScrollChapterListToCurrent();
        }

        Trace.Write($"chapters panel={ChapterPanel.Visibility} n={_chapters.Count}");
        ShowChrome();
    }

    private void OnChapterPick(object sender, MouseButtonEventArgs e)
    {
        if (sender is FrameworkElement { Tag: int index })
        {
            PickChapterByIndex(index);
        }
    }

    /// <summary>
    /// 章节列表行点按的统一入口（鼠标事件和自检探针都走这里）：
    /// 收面板、跳该章起点。
    /// </summary>
    private void PickChapterByIndex(int index)
    {
        ChapterPanel.Visibility = Visibility.Collapsed;
        JumpToChapter(index);
    }

    private async void OnEpisodePick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: string id } || string.IsNullOrEmpty(id) ||
            id == _itemId)
        {
            return;
        }

        await SwitchToAsync(id).ConfigureAwait(true);
    }

    /// <summary>
    /// 自检用：等价于点选集面板里第 index 行（换集 + 起播）。
    /// `--play-episode N` 走这条，验证续播带进来的选集真的能换集。
    /// </summary>
    public async Task<bool> PickEpisodeForSelfTest(int index)
    {
        if (index < 0 || index >= _playlist.Count)
        {
            return false;
        }

        await SwitchToAsync(_playlist[index].Id).ConfigureAwait(true);
        return true;
    }

    /// <summary>切集：重新取播放源，在同一个窗口里重启 mpv，UI 状态跟着重置。</summary>
    private async Task SwitchToAsync(string itemId, bool continuation = false)
    {
        // 换集前把这一集的 Trakt scrobble 收掉，新集从头计时。
        TraktResetForNextItem();

        PlaySourceDto? source;
        string? error = null;
        // 这一集从哪里起播：网络集一律 0；侧栏直开的原盘切标题用它自己的本地进度。
        var startSeconds = 0d;
        var seq = ++_switchSeq;

        if (_isLocalDisc && _discIsoPath is { Length: > 0 } isoPath)
        {
            // 原盘标题不查核心：换一条 bd://mpls 地址，mpv 继续读同一张盘。
            var discTitle = _discTitles.FirstOrDefault(item => DiscItemId(isoPath, item) == itemId);
            if (discTitle is null)
            {
                ShowToast("找不到这个标题");
                return;
            }

            // 切走之前把当前标题的进度记下，下次切回来还能续。
            ReportProgress(_position, EffectiveDuration);

            // 侧栏直开的原盘：每个标题各存一份本地进度，切回来接着看。
            // 媒体库条目（进度在核心）只有一个续播点，切标题从头开始。
            var resume = _coreItemId is null ? LocalProgress.Get(itemId) : 0;
            source = DiscSource(isoPath, discTitle, _discDisplayName ?? "", resume);
            startSeconds = resume;
        }
        else
        {
            // 自检缝：悬浮窗切集自检要绕开核心取地址（本地直开没有媒体源 id），
            // 置了 override 就走它，真实播放路径不感知。
            if (_episodeSwitchOverrideForShot is { } shotOverride)
            {
                source = await shotOverride(itemId).ConfigureAwait(true);
            }
            else
            {
                // 下一集可能已经预取过：直接用缓存，省掉一次取地址的往返。
                source = NextEpisodePrefetch.Take(itemId);
                if (source is not null)
                {
                    Trace.Write($"[Prefetch] hit item={Short(itemId)}");
                }
                else
                {
                    (source, error) = await Playback.ResolveAsync(itemId).ConfigureAwait(true);
                }
            }
        }

        // await 期间可能已经关窗，或用户又点了别的集：这一轮已经过期，丢弃结果。
        if (_closed || _closeFadeRunning || seq != _switchSeq || (continuation && !_eof))
        {
            return;
        }

        if (source is null)
        {
            ShowToast(error ?? "这一集打不开");
            return;
        }

        // 去抖还没落盘的样式属于上一集，切集前先补写，别记到新 itemId 上。
        SaveSubtitleStyle();
        _ipc = null;
        _current = source;
        _itemId = itemId;
        // 悬浮窗开着时左上角标题跟着切集走。
        _pipOverlay?.SetTitle(source.Title);
        if (continuation)
        {
            _continuedToNewItem = true;
            _playlist.Clear();
            _seriesTitle = _seriesTmdbId = _seriesImdbId = null;
            _seriesYear = null;
            ResetMarkerKey();
            EpisodePanel.Visibility = Visibility.Collapsed;
            EpisodeList.ItemsSource = null;
            RenderPlaylist();
        }
        // 切集 = 新条目：上报地板重置为新集起播这一刻的服务端位置。
        _reportFloor.Reset(source.PositionSeconds);
        _position = 0;
        _duration = 0;
        _bufferedPosition = 0;
        _eof = false;
        _audioPrefsApplied = false;
        _subtitlePrefsApplied = false;
        _secondaryPrefsApplied = false;
        _loggedSubtitle = -1;
        _audioTracks.Clear();
        _subtitleTracks.Clear();
        _mediaInfo = null;
        _mediaInfoLoaded = false;
        _sinceReport = 0;
        _pendingIntroSkip = null;
        _danmakuDisplay.Clear();
        _danmakuSample = default;
        _danmakuCount = 0;
        // 切到下一集：本集开关恢复为开，实际显示仍看设置页总开关。
        _danmakuEnabled = true;
        SyncDanmakuButton();
        _danmakuEpisodeId = 0;
        // 上一集导入的本地弹幕只属于那一集：清掉导入标记和哨兵缓存条目（键 0），
        // 否则新集的自动加载短路（_danmakuImported && cache[_danmakuEpisodeId]）
        // 和外观变更重载会命中 cache[0]，把上一集导入的文件重挂到新集。
        // 只移除哨兵条目、不整表 Clear()：「回看前几集」的跨集缓存复用要保留。
        _danmakuImported = false;
        _danmakuCommentsCache.Remove(0);
        _danmakuReloadTimer.Stop();
        _danmakuReloadCts?.Cancel();
        _secondarySubtitleId = -1;
        _primarySubtitleId = -1;
        _danmakuCts?.Cancel();
        SkipOutroButton.Visibility = Visibility.Collapsed;

        _seeking = false;
        Seek.Value = 0;
        Seek.Maximum = Math.Max(1, source.DurationSeconds);
        PositionText.Text = "00:00";
        DurationText.Text = Format(source.DurationSeconds);
        ChipsRow.Children.Clear();

        ApplySourceToUi(source);
        UpdatePlaylistSelection();
        // 换集跟随——选集面板开着时把视口滚到新当前集
        // （对齐 macOS onChange(of: session.itemId) → scrollTo）。
        ScrollPlaylistToCurrent();
        LoadingPanel.Visibility = Visibility.Visible;
        LoadingStatus.Text = "正在加载…";

        // 切集一律从头开始：服务器给的续播点是「上次看到哪」，
        // 已经看完的集会带着片尾位置回来，起播就立刻 EOF 跳到下一集。
        // 原盘切标题是例外：起播点来自上面算好的本地进度。
        _startSeconds = startSeconds;
        Launch(source, startSeconds);
        if (continuation) await LoadContinuationPlaylistAsync(itemId, seq);
    }

    /// <summary>
    /// 按当前状态决定要不要阻止关屏 / 睡眠。
    ///
    /// 只在**真正在播**时持有：
    /// - 暂停 → 释放，让系统按用户设置正常关屏（暂停了还亮着屏幕很怪）；
    /// - 播完（eof）→ 释放，已经没有内容了；
    /// - 关窗 → 释放。
    ///
    /// 两个必须注意的点：
    ///
    /// 1. <c>SetThreadExecutionState</c> 只作用于**调用它的线程**，而 mpv 的
    ///    property-change 是从读线程抛上来的（<see cref="OnMpvProperty"/> 没切
    ///    Dispatcher）。所以这里强制回 UI 线程，否则 Stop 清不掉。
    /// 2. 用一个「目标状态」而不是计数：mpv 会反复报 pause / eof，每次都 Start
    ///    会让计数只增不减，最后永远释放不掉。状态没变就什么都不做。
    /// </summary>
    private void RefreshSleepBlocker()
    {
        if (!Dispatcher.CheckAccess())
        {
            Dispatcher.BeginInvoke(RefreshSleepBlocker);
            return;
        }

        var want = _ready && !_paused && !_eof && !_closed;
        if (want == _sleepBlocked)
        {
            return;
        }

        _sleepBlocked = want;
        if (want)
        {
            SleepBlocker.Start();
        }
        else
        {
            SleepBlocker.Stop();
        }
    }

    private void OnCloseClick(object sender, RoutedEventArgs e) => Close();

    // —— 窗口 ——

    private void OnClosing(object? sender, System.ComponentModel.CancelEventArgs e)
    {
        // 淡出交还：第一次关窗先拦下来，浮层和视频层一起淡出，淡完再真关
        // （进度上报 / mpv 释放都留在第二遍走）。淡出期间再关窗直接真关，
        // 不叠第二次淡出。转场关闭（自检运行 / 系统动画效果关闭）或应用
        // 整体退出（ForceCloseAllForExit 置旁路）直接关——退出序列不能被
        // 淡出拦着，窗口清理和进程退出都等着这一步。
        if (!_closeFadeRunning && !_bypassCloseFade && PageTransitions.AnimationsEnabled)
        {
            _closeFadeRunning = true;
            e.Cancel = true;
            FadeOutBeforeClose();
            return;
        }

        _closed = true;
        // 关窗就恢复系统关屏 / 睡眠，别让状态跟着进程活到退出。
        if (_sleepBlocked)
        {
            _sleepBlocked = false;
            SleepBlocker.Stop();
        }
        _ticker.Stop();
        _hideTimer.Stop();
        _dragTimer.Stop();
        _volumeSaveTimer.Stop();
        _subtitleStyleSaveTimer.Stop();
        _danmakuReloadTimer.Stop();
        // 关窗时补存一次：500ms 去抖里的最后一次音量 / 字幕样式不能丢。
        SavePlaybackVolume();
        SaveSubtitleStyle();
        _openingGate?.Stop();

        if (!_eof && _position > 0)
        {
            // 关窗是「停止播放」：Emby 靠 Stopped 才写 UserData。
            // 窗口关完进程就退，这里等一下这次上报，别让它被一起带走。
            try
            {
                ReportProgress(_position, EffectiveDuration, stopped: true, wait: true);
            }
            catch (Exception ex)
            {
                // 上报失败/超时不能挡住后面的 Dispose，否则 mpv 和 IPC 会漏。
                Trace.Write("close report failed: " + ex.Message);
            }

            TraktStop();
        }

        _danmakuCts?.Cancel();
        _danmakuReloadCts?.Cancel();
        _subtitleCts?.Cancel();
        _ipc?.Dispose();
        _mpv.Dispose();

        if (_mainWindow is not null)
        {
            _mainWindow.Closed -= OnMainWindowClosed;
            _mainWindow = null;
        }

        // 画中画跟着主窗走：浮层先收掉；视频层马上在下面统一关，不用还原矩形。
        if (_pipOverlay is not null)
        {
            _pipOverlay.Close();
            _pipOverlay = null;
        }
        _pipOpen = false;

        if (_surface is not null)
        {
            _surface.Activated -= OnSurfaceActivated;
            _surface.StateChanged -= OnSurfaceStateChanged;
            _surface.Close();
            _surface = null;
        }
    }

    /// <summary>
    /// 应用整体退出（托盘「退出」）前调用：把所有播放窗直接关掉，不走
    /// 淡出交还。退出序列里窗口关闭被淡出拦着的话，mpv 清理和进程退出
    /// 都会被拖住；这里同步关完（进度上报 / 释放都在关窗回调里走），
    /// 调用方再 Shutdown 就是干净的。
    /// </summary>
    internal static void ForceCloseAllForExit()
    {
        _bypassCloseFade = true;
        try
        {
            foreach (var window in Application.Current.Windows.OfType<PlayWindow>().ToArray())
            {
                window.Close();
            }
        }
        finally
        {
            _bypassCloseFade = false;
        }
    }

    /// <summary>
    /// 淡出交还：浮层与视频层同曲线同时长淡出（和打开时的淡入接管一致），
    /// 两个窗口都淡完才真关。淡出期间播放不中断、输入不锁；被再次关窗打断
    /// 时第二遍关窗直接走真关，本方法的完成回调见 _closed 即跳过。
    /// 视频层是原生子窗口（airspace），淡出效果以实机为准；这里与既有
    /// 淡入接管用同一套窗口透明度机制，行为对称。
    /// </summary>
    private void FadeOutBeforeClose()
    {
        var duration = TimeSpan.FromMilliseconds(PageTransitions.DurationMs);
        var ease = new QuadraticEase { EasingMode = EasingMode.EaseOut };
        var remaining = _surface is null ? 1 : 2;

        void OnFadeFinished(object? sender, EventArgs e)
        {
            if (--remaining > 0 || _closed)
            {
                return;
            }

            Close();
        }

        var fade = new DoubleAnimation(0, duration) { EasingFunction = ease };
        fade.Completed += OnFadeFinished;
        BeginAnimation(OpacityProperty, fade);

        if (_surface is { } surface)
        {
            var surfaceFade = new DoubleAnimation(0, duration) { EasingFunction = ease };
            surfaceFade.Completed += OnFadeFinished;
            surface.BeginAnimation(OpacityProperty, surfaceFade);
        }

        Trace.Write("play close fade-out");
    }

    /// <summary>
    /// Windows 层的真实虚键码（WM_KEYDOWN / WM_SYSKEYDOWN 的 wParam）。
    /// 中文输入法激活时，WPF 的 <see cref="KeyEventArgs.Key"/> 常被报成
    /// <see cref="Key.ImeProcessed"/> / <see cref="Key.System"/>（Esc 取消输入法组合时
    /// 尤其如此），只看 e.Key 会把回车 / Esc / F11 漏掉。用虚键码兜底。
    /// </summary>
    private static int VirtualKeyOf(KeyEventArgs e) => e switch
    {
        { Key: Key.ImeProcessed } => KeyInterop.VirtualKeyFromKey(e.ImeProcessedKey),
        { Key: Key.System } => KeyInterop.VirtualKeyFromKey(e.SystemKey),
        _ => KeyInterop.VirtualKeyFromKey(e.Key),
    };

    /// <summary>把输入法 / 系统键解码到快捷键关心的那几个 <see cref="Key"/> 上。</summary>
    private static Key CanonicalKey(KeyEventArgs e) => VirtualKeyOf(e) switch
    {
        0x0D => Key.Enter, // VK_RETURN
        0x1B => Key.Escape, // VK_ESCAPE
        0x7A => Key.F11, // VK_F11
        0x09 => Key.Tab, // VK_TAB
        VK_LEFT => Key.Left,
        VK_RIGHT => Key.Right,
        0x26 => Key.Up, // VK_UP
        0x28 => Key.Down, // VK_DOWN
        0x20 => Key.Space, // VK_SPACE
        0x21 => Key.PageUp, // VK_PRIOR
        0x22 => Key.PageDown, // VK_NEXT
        0x4D => Key.M, // VK_M
        0x08 => Key.Back, // VK_BACK
        _ => e.Key,
    };

    /// <summary>
    /// 焦点在输入框 / 下拉框里时，按键归控件：弹幕面板里的搜索框输入「m」不能切静音，
    /// 回车不能切全屏；只有 Esc 例外（收面板）。和 macOS <c>isTextInput</c> 同一口径。
    /// </summary>
    private static bool IsTextInputFocused() => Keyboard.FocusedElement switch
    {
        TextBoxBase => true,
        ComboBox => true,
        _ => false,
    };

    /// <summary>
    /// 解码当前按键：输入法激活时 e.Key 可能只是 ImeProcessed / System，
    /// 所以以虚键码为准；虚键码不在快捷键表里时才回退 e.Key（输入法组合键等）。
    /// 用户在等桌面端快捷键时输入法常是激活态，这里漏一个键就会表现为
    /// 「按回车没反应 / Esc 退出全屏不动」。
    /// </summary>
    private static Key ResolveKey(KeyEventArgs e) => CanonicalKey(e);

    private void OnKeyDown(object sender, KeyEventArgs e)
    {
        var key = ResolveKey(e);

        // 盘内菜单：方向键 / 回车 / 鼠标都归 libbluray 的按钮导航，
        // 壳的快捷键（空格暂停、左右 seek、回车全屏）在这期间全部让路。
        // Esc 例外：不转发给盘内菜单，始终是壳的退出键（有面板 / 菜单先收它们，
        // 再退全屏，最后关窗），否则盘内菜单期间 Esc 退不了全屏也关不了窗。
        if (_discMenuKeyForward && ForwardDiscMenuKey(e, key))
        {
            return;
        }

        // 焦点在输入框 / 下拉框（弹幕搜索、自定义下拉等）：字符输入归控件，
        // 只有 Esc 例外——收面板；面板没收掉（焦点残留在已收起的控件上）时
        // 继续往下走 Esc 的退全屏 / 关窗，别被吞掉。和 macOS isTextInput 同一口径。
        if (IsTextInputFocused())
        {
            if (key != Key.Escape)
            {
                return;
            }

            if (CloseSidePanels())
            {
                RestorePlaybackFocus();
                e.Handled = true;
                return;
            }
        }

        // Ctrl / Alt 组合不是壳的快捷键：Alt+Enter 是系统菜单 / 窗口动作，不是全屏；
        // 输入法组合键里出来的 Alt+字母也别当成空格 / M。Shift 仍放行（←/→ 大步 seek）。
        // 输入法激活（ImeProcessed / System）时按键常带 Alt（输入法进程键），
        // 用户按的 Esc / 回车 / F11 解码后仍是全屏快捷键，放行；只拦 Alt+空格 / Alt+M
        // 这类字符键。
        var modifiers = Keyboard.Modifiers;
        if (modifiers.HasFlag(ModifierKeys.Control) || modifiers.HasFlag(ModifierKeys.Alt))
        {
            if (key is not (Key.Escape or Key.Enter or Key.F11))
            {
                return;
            }
        }

        switch (key)
        {
            case Key.Space:
                TogglePause();
                break;

            case Key.Left:
                SeekBy(ShiftHeld ? -30 : -10);
                break;

            case Key.Right:
                SeekBy(ShiftHeld ? 30 : 10);
                break;

            case Key.PageUp:
                JumpEpisode(-1);
                break;

            case Key.PageDown:
                JumpEpisode(1);
                break;

            case Key.Up:
                ChangeVolume(5);
                break;

            case Key.Down:
                ChangeVolume(-5);
                break;

            case Key.M:
                OnMuteClick(sender, e);
                break;

            case Key.P:
                // 画中画开关（和 macOS 播放页同一键）。
                TogglePip();
                break;

            case Key.Escape:
                if (CloseSidePanels())
                {
                    break;
                }

                if (_openMenu is { IsOpen: true } || _pendingMenuOpen is not null)
                {
                    CloseOpenMenu();
                    RestorePlaybackFocus();
                    break;
                }

                // 盘内菜单的 Esc 归壳退出（不转发给 discnav，见 ForwardDiscMenuKey）。
                // 底部全屏按钮 / 右上角最大化（出画后）走同一条路：全屏中按 Esc
                // 一定先退全屏；只有本来就不在全屏时才关窗。
                ExitFullscreenOrClose();
                break;

            case Key.Back:
                // 盘内菜单里 Backspace 仍当「上一级」转发（ForwardDiscMenuKey）；
                // 正常播放时不做事（别让误触 Backspace 退出全屏或关窗）。
                if (_discMenuKeyForward)
                {
                    ForwardDiscMenuKey(e, key);
                }

                return;

            case Key.F11:
                ToggleFullscreen();
                break;

            case Key.Enter:
                ToggleFullscreen();
                break;

            default:
                return;
        }

        e.Handled = true;
        // 按键是显式交互：解除单击隐藏带来的「鼠标移动不唤出」。
        _chromeSleeping = false;
        ShowChrome();
    }

    /// <summary>
    /// 把一次按键交给 mpv 的 `discnav`（libbluray 的 HDMV 按钮导航）。
    /// 返回 true 表示这次按键已经被菜单吃掉，壳不要再处理。
    /// </summary>
    private bool ForwardDiscMenuKey(KeyEventArgs e, Key key)
    {
        var action = key switch
        {
            Key.Up => "up",
            Key.Down => "down",
            Key.Left => "left",
            Key.Right => "right",
            Key.Enter => "select",
            Key.Back => "prev",
            _ => null,
        };

        if (action is null)
        {
            return false;
        }

        _ipc?.Command("discnav", action);
        e.Handled = true;
        ShowChrome();
        return true;
    }

    /// <summary>
    /// 菜单状态变了：`disc-menu-active` 由 mpv 在 IG overlay 显示 / 收起时通知。
    ///
    /// 起播那一刻 mpv 会先推一次 false（属性初始值），不能因此把转发关掉，
    /// 否则菜单还没画出来键盘就已经归壳了。所以只在**见过 true 之后**的
    /// false 才认作「菜单收起、切到正片了」。
    /// </summary>
    private void OnDiscMenuActiveChanged(bool active)
    {
        _discMenuActiveForShot = active;
        if (!_discMenu && !_dvdNav)
        {
            return;
        }

        if (active)
        {
            _discMenuSeen = true;
            _discMenuLeaveGate?.Stop();
            if (!_discMenuKeyForward)
            {
                _discMenuKeyForward = true;
                Trace.Write("disc menu active=true");
            }

            // 菜单出来了：壳的控件全收掉，只留盘自己的界面。
            _hideTimer.Stop();
            _chromeVisible = false;
            SetChromeOpacity(0);
            // 窗口按钮不属于壳的浮层：盘菜单里也要留着关窗 / 最小化 / 最大化，
            // 所以单独把四个按钮压回可见（命中测试在 RefreshChromeHitTest 里按
            // `_discMenuKeyForward` 保持打开）。
            SetCaptionButtonsOpacity(1);
            RefreshChromeHitTest();
            // 盘菜单接管画面：单击隐藏状态一并清掉，菜单收起后按正常状态恢复。
            CancelSurfaceChromeHide();
            _chromeSleeping = false;

            // 透明不等于点不到：WPF 里 Opacity=0 的元素照样参与命中测试。
            // 底部控制条就压在盘的菜单条上，点 CHAPTERS / SETUP 会命中
            // 看不见的字幕按钮，菜单反而收不到这次点击。
            // 已经弹出来的壳菜单（字幕 / 音轨）也收掉，菜单期间点不掉它。
            CloseOpenMenu();
            // 选集 / 媒体信息 / 字幕样式 / 弹幕面板会浮在菜单上，而且已经点不到，一起收掉。
            EpisodePanel.Visibility = Visibility.Collapsed;
            MediaInfoPanel.Visibility = Visibility.Collapsed;
            SubtitleStylePanel.Visibility = Visibility.Collapsed;
            DanmakuPanel.Visibility = Visibility.Collapsed;
            return;
        }

        if (!_discMenuSeen || !_discMenuKeyForward)
        {
            return;
        }

        // 菜单换页（一级 → 二级）时 mpv 会瞬间报一次 false 再报 true
        // （实测只隔 20～40ms）。这时不能恢复控制条，否则会闪一下。
        // 只有 false 持续一段时间，才算真的收起、进正片了。
        _discMenuLeaveGate ??= new DispatcherTimer
        {
            Interval = TimeSpan.FromMilliseconds(700),
        };
        _discMenuLeaveGate.Stop();
        _discMenuLeaveGate.Tick -= OnDiscMenuLeaveGate;
        _discMenuLeaveGate.Tick += OnDiscMenuLeaveGate;
        _discMenuLeaveGate.Start();
    }

    /// <summary>`disc-menu-active=false` 稳住了：菜单确实收起，正片开始。</summary>
    private void OnDiscMenuLeaveGate(object? sender, EventArgs e)
    {
        _discMenuLeaveGate?.Stop();
        if (!_discMenuKeyForward)
        {
            return;
        }

        _discMenuKeyForward = false;
        Trace.Write("disc menu active=false (菜单已收起)");
        ShowChrome();
        _ = BindPlayingDiscTitleAsync();
    }

    /// <summary>菜单收起去抖：换页时的瞬时 false 不算。</summary>
    private DispatcherTimer? _discMenuLeaveGate;

    /// <summary>
    /// 菜单收起后 mpv 已经切到正片：把当前条目 id 从 `iso:&lt;盘&gt;:menu`
    /// 换成这条正片的 `iso:&lt;盘&gt;:mpls&lt;N&gt;`，否则续播点会记在菜单上，
    /// 下次从菜单重开时按菜单时长（几分钟）去比，进度直接失效。
    ///
    /// 判定靠 mpv 的 `current-edition`：菜单期是「Disc Menu」那个 edition，
    /// 切到正片后变成该标题的 edition，和 `BluRayProbe` 里的编号对得上。
    /// </summary>
    private async Task BindPlayingDiscTitleAsync()
    {
        if (!_isLocalDisc || _discIsoPath is not { Length: > 0 } isoPath || _discTitles.Count == 0)
        {
            return;
        }

        try
        {
            // 切标题后 mpv 要重开 demuxer，`duration` 晚一点才更新。
            await Task.Delay(1500);
            var duration = _duration;
            if (duration <= 0)
            {
                return;
            }

            var matched = _discTitles
                .OrderBy(item => Math.Abs(item.DurationSeconds - duration))
                .FirstOrDefault();
            if (matched is null || Math.Abs(matched.DurationSeconds - duration) > 5)
            {
                Trace.Write($"disc title bind none dur={duration:0}");
                return;
            }

            var bound = DiscItemId(isoPath, matched);
            if (bound == _itemId)
            {
                return;
            }

            Trace.Write($"disc title bind {_itemId} -> {bound} " +
                        $"(mpls={matched.Mpls} dur={duration:0})");
            _itemId = bound;
        }
        catch (Exception ex)
        {
            Trace.Write("disc title bind failed: " + ex.Message);
        }
    }

    /// <summary>
    /// 菜单的鼠标坐标：mpv 的 `discnav` 要的是 0..1 相对**视频画面**，
    /// 不是整个窗口。窗口比例和视频不一样时左右 / 上下有黑边，直接除窗口
    /// 宽高会把按钮点偏（点 SHUSH CUT 落到别的按钮或空白）。
    /// </summary>
    private (double X, double Y) DiscPos(Point point)
    {
        var r = DiscRect();
        var x = Math.Clamp((point.X - r.X) / r.W, 0, 1);
        var y = Math.Clamp((point.Y - r.Y) / r.H, 0, 1);
        return (x, y);
    }

    /// <summary>
    /// 自检注入真实鼠标前把窗口挪进工作区：计划任务起的会话里窗口可能有一半
    /// 在屏幕外，注入的点击就落不到窗口上。
    /// </summary>
    public void EnsureOnScreenForShot()
    {
        var work = SystemParameters.WorkArea;
        var left = Math.Clamp(Left, work.Left, Math.Max(work.Left, work.Right - Width));
        var top = Math.Clamp(Top, work.Top, Math.Max(work.Top, work.Bottom - Height));
        Left = left;
        Top = top;
        if (_surface is not null)
        {
            _surface.Left = left;
            _surface.Top = top;
        }
    }

    /// <summary>
    /// 把窗口里的一个点换算成盘内菜单坐标并转发给 `discnav`。
    /// 真实点击和自检都走这里，避免两条路各算一遍。
    /// </summary>
    private void ForwardDiscClick(Point win)
    {
        var hit = DiscPos(win);
        Trace.Write($"disc click win={win.X:0.#},{win.Y:0.#} " +
                    $"size={ActualWidth:0}x{ActualHeight:0} -> {hit.X:0.###},{hit.Y:0.###}");
        _ipc?.Command("discnav", "mouse-click", hit.X, hit.Y);
    }

    /// <summary>视频画面在窗口里的矩形（去黑边）：宽、高、左偏移、上偏移。</summary>
    private (double W, double H, double X, double Y) DiscRect()
    {
        double w = Math.Max(1, ActualWidth);
        double h = Math.Max(1, ActualHeight);

        // Fill（panscan）和 Stretch 是铺满窗口，没有黑边。
        double aspect = _aspect switch
        {
            PlayerAspect.Fill or PlayerAspect.Stretch => w / h,
            PlayerAspect.Ratio16x9 => 16.0 / 9.0,
            PlayerAspect.Ratio4x3 => 4.0 / 3.0,
            _ => _videoAspect > 0.05 ? _videoAspect : 16.0 / 9.0,
        };

        double shownW = w;
        double shownH = w / aspect;
        if (shownH > h)
        {
            shownH = h;
            shownW = h * aspect;
        }

        return (shownW, shownH, (w - shownW) / 2, (h - shownH) / 2);
    }

    /// <summary>
    /// 自检：在**视频画面**归一化坐标处注入一次真实左键点击，走和用户一样的
    /// WPF 事件（含 `DiscPos` 的黑边换算）。无头会话里鼠标可能移不动，
    /// 需要可复现的结果时用 `--disc-menu-synth`。
    /// </summary>
    public void RealClickForShot(double nx, double ny)
    {
        EnsureOnScreenForShot();
        var r = DiscRect();
        var win = new Point(r.X + r.W * nx, r.Y + r.H * ny);
        var p = PointToScreen(win);
        Trace.Write($"disc realclick n={nx:0.###},{ny:0.###} screen={p.X:0},{p.Y:0}");
        SetCursorPos((int)Math.Round(p.X), (int)Math.Round(p.Y));
        mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0);
        mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0);
    }

    /// <summary>菜单至少显示过一次：之后的 `disc-menu-active=false` 才是真的收起。</summary>
    private bool _discMenuSeen;

    private void ChangeVolume(double delta)
    {
        var value = Math.Clamp(Volume.Value + delta, 0, 100);
        Volume.Value = value;
        _ipc?.Command("set_property", "volume", (int)Math.Round(value));
    }

    private void OnMouseMove(object sender, MouseEventArgs e)
    {
        if (_drag != DragKind.None)
        {
            return;
        }

        var point = e.GetPosition(this);

        // 盘内菜单：鼠标位置就是按钮高亮（libbluray 的 IG 命中），
        // 不给壳的控制条。坐标系是 0..1 的画面相对位置。
        if (_discMenuKeyForward)
        {
            var pos = DiscPos(point);
            _ipc?.Command("discnav", "mouse-move", pos.X, pos.Y);
            Cursor = Cursors.Arrow;
            return;
        }

        SurfaceMouseMoveWake(point);
        UpdateCursor(point);
    }

    /// <summary>
    /// 鼠标移动时的控件唤出：全量可见时重置隐藏计时；隐藏时按位置分区唤出
    /// （顶部 / 右侧 / 底部各自触发区），鼠标在中心空白区只恢复指针、不弹控件。
    /// 巡检探针与 OnMouseMove 共用。
    /// </summary>
    private void SurfaceMouseMoveWake(Point point)
    {
        if (_chromeVisible)
        {
            ShowChrome();
            return;
        }

        if (!_ready)
        {
            return;
        }

        UpdateChromeHover(point);
        ResetHideTimer();
    }

    /// <summary>隐藏状态下按鼠标位置只唤出命中的分区；离开触发区的那组淡出。</summary>
    private void UpdateChromeHover(Point point)
    {
        var part = DetectChromeHoverPart(point);
        if (part == _chromeHoverParts)
        {
            return;
        }

        _chromeHoverParts = part;
        foreach (var candidate in ChromeParts)
        {
            var show = (part & candidate) != 0;
            if (show)
            {
                AnimateChromePart(candidate, 1);
            }
            else if (_partTargetOpacity[PartIndex(candidate)] > 0.001)
            {
                AnimateChromePart(candidate, 0);
            }
        }
    }

    /// <summary>收起当前被鼠标位置唤出的分区（闲置到点 / 鼠标离开触发区）。</summary>
    private void HideChromeHoverParts()
    {
        if (_chromeHoverParts == ChromePart.None)
        {
            return;
        }

        _chromeHoverParts = ChromePart.None;
        foreach (var part in ChromeParts)
        {
            if (_partTargetOpacity[PartIndex(part)] > 0.001)
            {
                AnimateChromePart(part, 0);
            }
        }
    }

    /// <summary>
    /// 隐藏状态下鼠标落在哪个分区：顶部整宽一条（片名 + 窗口按钮），底部整宽一条
    /// （控制条胶囊上沿往上留容差），中间右侧一条（截图 / 选集）。顶部 / 底部优先，
    /// 所以右上角只会唤出顶部组，不会同时弹出右侧圆钮。
    /// </summary>
    private ChromePart DetectChromeHoverPart(Point point)
    {
        if (!_ready || _discMenuKeyForward)
        {
            return ChromePart.None;
        }

        var width = ActualWidth;
        var height = ActualHeight;
        if (width <= 0 || height <= 0)
        {
            return ChromePart.None;
        }

        var topZoneBottom = Math.Max(TopBarHeight, TopBar.ActualHeight) + ChromeHoverTopSlop;
        if (point.Y <= topZoneBottom)
        {
            return ChromePart.Top;
        }

        var chromeTop = ChromeTop;
        var bottomZoneTop = chromeTop > 0 && chromeTop < height
            ? chromeTop - ChromeHoverBottomSlop
            : height - 120;
        if (point.Y >= bottomZoneTop)
        {
            return ChromePart.Bottom;
        }

        var rightZoneWidth = Math.Max(ChromeHoverRightWidth, RightActions.ActualWidth + 48);
        if (point.X >= width - rightZoneWidth)
        {
            return ChromePart.Right;
        }

        return ChromePart.None;
    }

    /// <summary>
    /// 鼠标贴近四边就换成改大小的光标；移动时指针必须看得见（包括控件藏起后），
    /// 指针闲置到点由 OnHideTick 收起。打开 / 切集期间同样按位置显示箭头 / 改大小光标。
    /// </summary>
    private void UpdateCursor(Point point)
    {
        Cursor = HitEdge(point) switch
        {
            DragKind.Left or DragKind.Right => Cursors.SizeWE,
            DragKind.Top or DragKind.Bottom => Cursors.SizeNS,
            DragKind.TopLeft or DragKind.BottomRight => Cursors.SizeNWSE,
            DragKind.TopRight or DragKind.BottomLeft => Cursors.SizeNESW,
            _ => Cursors.Arrow,
        };
    }

    private void ShowChrome()
    {
        // 黑底还盖着（正在打开 / 切集）时别弹控制条。
        if (!_ready)
        {
            return;
        }

        // 盘内菜单在显示：菜单是盘自己的界面，壳的控制条 / 顶栏 / 右侧按钮
        // 叠上去就是两层 UI，鼠标还要用来点菜单按钮。
        if (_discMenuKeyForward)
        {
            return;
        }

        _chromeVisible = true;
        _chromeSleeping = false;
        _chromeHoverParts = ChromePart.None;
        AnimateChrome(1);
        // 打开遮罩里壳的透明度已经是 1，AnimateChrome(1) 会提前返回；_ready 刚变 true
        // 后必须在这里同步一次命中测试，否则壳画出来了却要等下一次显隐才能点。
        RefreshChromeHitTest();
        ResetHideTimer();
    }

    /// <summary>
    /// 整窗黑底 + 加载胶囊，同时把播放器壳（顶栏 / 右侧 / 底栏）亮出来：
    /// 打开 / 切集看起来就是进了播放页、画面还在加载。壳的命中测试仍由
    /// <see cref="RefreshChromeHitTest"/> 按 `_ready` 关着，只有窗口按钮可点。
    /// </summary>
    private void ShowOpeningCover()
    {
        _ready = false;
        _chromeVisible = false;
        _hideTimer.Stop();
        // 新一轮起播 / 切集：上一集的单击隐藏状态不带过来。
        CancelSurfaceChromeHide();
        _chromeSleeping = false;

        // 慢网络下 time-pos 会一直停在续播点，黑底要留到播放位置真的往前走。
        // 这里不设时限定时器：没出画就一直是「正在加载…」+ 转圈（Esc 可以关窗）。
        _buffering = false;
        _bufferingCts?.Cancel();
        BufferingPanel.BeginAnimation(OpacityProperty, null);
        BufferingPanel.Visibility = Visibility.Collapsed;
        // 上一集的下载速度不带进新一轮加载：显示由新会话的 cache-speed 重新驱动。
        _cacheSpeed = 0;
        SpeedText.Text = string.Empty;
        SpeedText.Visibility = Visibility.Collapsed;

        LoadingPanel.Visibility = Visibility.Visible;
        LoadingStatus.Text = "正在加载…";
        StartSpinner();

        OpeningCover.BeginAnimation(OpacityProperty, null);
        OpeningCover.Opacity = 1;
        OpeningCover.Visibility = Visibility.Visible;

        // 播放器壳整组亮出来（不仅是顶栏）：黑底上先摆好完整的播放页框架，
        // 首帧到了黑底淡出，壳不用再弹一次；打开阶段只有右上角窗口按钮能点。
        SetChromeOpacity(1);
        Cursor = Cursors.Arrow;
    }

    private void StartSpinner()
    {
        var spin = new DoubleAnimation(0, 360, TimeSpan.FromMilliseconds(900))
        {
            RepeatBehavior = RepeatBehavior.Forever,
        };
        SpinnerRotate.BeginAnimation(RotateTransform.AngleProperty, spin);
    }

    private void StopSpinner() =>
        SpinnerRotate.BeginAnimation(RotateTransform.AngleProperty, null);

    /// <summary>
    /// mpv 报「在等缓存」。打开阶段黑底自己写着「正在加载…」，不出这个状态；
    /// 出画后卡住才在播放窗中间浮一个小胶囊，画面和控制条都不盖掉。
    /// </summary>
    private void SetBuffering(bool value)
    {
        if (_buffering == value)
        {
            return;
        }

        _buffering = value;
        _bufferingCts?.Cancel();

        if (!value)
        {
            HideBuffering();
            return;
        }

        if (!_ready)
        {
            return;
        }

        // 拖动 / 切轨会短暂换一下缓存，只停不到 400ms 就不弹。
        var cts = new CancellationTokenSource();
        _bufferingCts = cts;
        _ = ShowBufferingAsync(cts.Token);
    }

    private async Task ShowBufferingAsync(CancellationToken token)
    {
        try
        {
            await Task.Delay(400, token);
        }
        catch (TaskCanceledException)
        {
            return;
        }

        if (!token.IsCancellationRequested && _buffering && _ready)
        {
            ShowBuffering();
        }
    }

    private void ShowBuffering()
    {
        BufferingPanel.BeginAnimation(OpacityProperty, null);
        BufferingPanel.Opacity = 1;
        BufferingPanel.Visibility = Visibility.Visible;

        var spin = new DoubleAnimation(0, 360, TimeSpan.FromMilliseconds(900))
        {
            RepeatBehavior = RepeatBehavior.Forever,
        };
        BufferingSpin.BeginAnimation(RotateTransform.AngleProperty, spin);
    }

    private void HideBuffering()
    {
        if (BufferingPanel.Visibility != Visibility.Visible)
        {
            return;
        }

        var fade = new DoubleAnimation(0, TimeSpan.FromMilliseconds(160))
        {
            EasingFunction = new QuadraticEase { EasingMode = EasingMode.EaseOut },
        };
        fade.Completed += (_, _) =>
        {
            if (_buffering)
            {
                return;
            }

            BufferingPanel.Visibility = Visibility.Collapsed;
            BufferingPanel.Opacity = 1;
            BufferingSpin.BeginAnimation(RotateTransform.AngleProperty, null);
        };
        BufferingPanel.BeginAnimation(OpacityProperty, fade);
    }

    /// <summary>放开起播时的暂停：声音和画面从这里一起开始。</summary>
    private void ReleaseOpeningPause(string reason)
    {
        if (!_openingPaused)
        {
            return;
        }

        // IPC 还没连上：命令发不出去，先记下来，等 AttachIpcAsync 连上后补发。
        // 只记 pending、不消费 _openingPaused，正常起播才不会被提前放开。
        if (_ipc is null)
        {
            _openingReleasePending = true;
            return;
        }

        _openingPaused = false;
        _openingReleasePending = false;
        _openingGate?.Stop();
        _ipc.Command("set_property", "pause", false);
        Trace.Write($"opening unpause reason={reason} " +
                    $"after={(DateTime.UtcNow - _launchAt).TotalSeconds:0.00}s");
    }

    /// <summary>首帧到了：黑底淡出，控制条淡入。</summary>
    private void FinishOpening(string reason = "ready")
    {
        if (_ready)
        {
            return;
        }

        _ready = true;
        _openingGate?.Stop();
        ReleaseOpeningPause(reason);
        Trace.Write($"opening finish reason={reason} pos={_position:0.0} " +
                    $"launch={_launchStart:0.0} " +
                    $"after={(DateTime.UtcNow - _launchAt).TotalSeconds:0.0}s");
        // 真正出画了才算在播：这时按当前 _paused / _eof 决定是否阻止关屏。
        // 不在这里补一次的话，起播时 _paused 可能还是上一集的值。
        RefreshSleepBlocker();
        StopSpinner();

        // 打开期间 mpv 就在等缓存：出画后直接把播放窗的缓冲状态亮出来。
        // 加载胶囊和缓冲胶囊同位：有缓冲状态时先把加载胶囊换掉，别叠两颗。
        if (_buffering)
        {
            LoadingPanel.Visibility = Visibility.Collapsed;
            ShowBuffering();
        }

        // 黑底连同加载胶囊一起淡出（180ms）：加载胶囊随黑底渐隐，不会先硬消失。
        var fade = new DoubleAnimation(0, TimeSpan.FromMilliseconds(180))
        {
            EasingFunction = new QuadraticEase { EasingMode = EasingMode.EaseOut },
        };
        fade.Completed += (_, _) =>
        {
            // 淡出期间又切集了：新一轮的黑底别被这次收掉。
            if (!_ready)
            {
                return;
            }

            OpeningCover.Visibility = Visibility.Collapsed;
            OpeningCover.Opacity = 1;
            LoadingPanel.Visibility = Visibility.Collapsed;
        };
        OpeningCover.BeginAnimation(OpacityProperty, fade);

        ShowChrome();

        if (BufferingHold)
        {
            _ = Dispatcher.BeginInvoke(() => SetBuffering(true));
        }
    }

    /// <summary>
    /// 壳控件的三个分区。隐藏后鼠标移动到对应区域只唤出对应组；全量显示 / 隐藏时
    /// 三组一起淡入 / 淡出。
    /// </summary>
    private static readonly ChromePart[] ChromeParts =
    {
        ChromePart.Top,
        ChromePart.Right,
        ChromePart.Bottom,
    };

    /// <summary>顶部组还包含右上角窗口按钮：隐藏时一起收，鼠标到顶部再一起出来。</summary>
    private FrameworkElement[] PartElements(ChromePart part) => part switch
    {
        ChromePart.Top => new FrameworkElement[]
        {
            TopScrim, TopInfo, TopStatus,
            PinButton, MinimizeButton, MaximizeButton, CloseCaptionButton,
        },
        ChromePart.Right => new FrameworkElement[] { RightActions },
        ChromePart.Bottom => new FrameworkElement[] { Chrome },
        _ => Array.Empty<FrameworkElement>(),
    };

    /// <summary>全部壳元素（SetChromeOpacity 直接压透明度时用）。</summary>
    private FrameworkElement[] AllChromeElements => new FrameworkElement[]
    {
        TopScrim, TopInfo, TopStatus, Chrome, RightActions,
        PinButton, MinimizeButton, MaximizeButton, CloseCaptionButton,
    };

    private static int PartIndex(ChromePart part) => part switch
    {
        ChromePart.Top => 0,
        ChromePart.Right => 1,
        ChromePart.Bottom => 2,
        _ => 0,
    };

    private bool IsPartShown(ChromePart part) =>
        _partTargetOpacity[PartIndex(part)] > 0.5;

    /// <summary>右上角窗口按钮单独压透明度（盘内菜单期间保持可见可点）。</summary>
    private void SetCaptionButtonsOpacity(double opacity)
    {
        foreach (var button in new[]
                 {
                     PinButton, MinimizeButton, MaximizeButton, CloseCaptionButton,
                 })
        {
            button.BeginAnimation(OpacityProperty, null);
            button.Opacity = opacity;
        }
    }

    private void AnimateChrome(double target)
    {
        var next = target > 0.5 ? 1 : 0;

        // 鼠标一动就叫 ShowChrome：目标没变时再起一次 180ms 淡入，缓动曲线会被
        // 反复拉回起点，显示控件时看起来一顿一顿。只有真的 0 ↔ 1 才重建动画。
        if (Math.Abs(_chromeTargetOpacity - next) < 0.001)
        {
            _chromeFadeSkips++;
            // 目标没变，但 _ready / 盘内菜单可能刚变过：命中测试仍要按当前状态刷新。
            RefreshChromeHitTest();
            return;
        }

        _chromeTargetOpacity = next;
        _chromeHoverParts = ChromePart.None;

        foreach (var part in ChromeParts)
        {
            AnimateChromePart(part, next);
        }

        // 鼠标点过控制条按钮（比如「下一集」）后按钮还留着键盘焦点，焦点环画在
        // AdornerLayer，不跟着 Chrome 的 Opacity 淡出；按钮的 ToolTip 又是独立
        // Popup，同样留在画面上。隐藏时把焦点停到 Root 上即可，不必关掉
        // FocusRing（Tab 导航还要用）。
        if (next <= 0)
        {
            // 悬停预览是状态清理、与前台无关：控制条隐藏就一并收起（非前台时用户
            // 也看不见，无副作用）。
            HideSeekHover();
            // 只在播放窗是前台窗口时才动焦点。控制条每次显示都会重置 3 秒隐藏
            // 计时器，用户点回主界面后计时器一到点就会走到这里；此时窗口已经不是
            // 前台，再去动焦点就是「没开置顶也跳到最上层」的根因——
            // `Keyboard.ClearFocus()` 是全局的，会把主界面 / 设置页输入框的焦点
            // 一起清掉；旧版直接 `Focus()` 窗口更糟，WPF 的 Window 是焦点域，
            // 会顺带激活窗口、提到最前。
            //
            // 在前台时停焦点是对的：清掉按钮上的焦点环和 ToolTip，又把键盘焦点
            // 留在 Root 上，左右键 / 空格等快捷键照常生效。
            if (IsActive)
            {
                ParkChromeFocus();
            }
        }

        // 盘内菜单期间光标要一直看得见：用户是靠它指菜单按钮的。
        Cursor = (next > 0 || !_ready || _discMenuKeyForward)
            ? Cursors.Arrow
            : Cursors.None;
    }

    /// <summary>
    /// 单个分区淡入 / 淡出：目标没变就跳过（鼠标在区内移动不会反复拉回缓动起点）；
    /// 淡出走完把透明度落成静态值，并同步该区的命中测试。
    /// </summary>
    private void AnimateChromePart(ChromePart part, double target)
    {
        var next = target > 0.5 ? 1 : 0;
        var index = PartIndex(part);
        if (Math.Abs(_partTargetOpacity[index] - next) < 0.001)
        {
            _chromeFadeSkips++;
            return;
        }

        _partTargetOpacity[index] = next;
        _chromeFadeStarts++;

        var elements = PartElements(part);
        var settled = false;
        var fade = new DoubleAnimation(next, TimeSpan.FromMilliseconds(180))
        {
            EasingFunction = new QuadraticEase { EasingMode = EasingMode.EaseOut },
        };
        fade.Completed += (_, _) =>
        {
            // 中途目标又被改了（比如鼠标很快划过两个分区）：旧动画的 Completed
            // 不能把静态值落成旧目标。
            if (settled || Math.Abs(_partTargetOpacity[index] - next) > 0.001)
            {
                return;
            }

            settled = true;
            foreach (var element in elements)
            {
                element.BeginAnimation(OpacityProperty, null);
                element.Opacity = next;
            }
        };

        foreach (var element in elements)
        {
            element.BeginAnimation(OpacityProperty, fade);
        }

        if (next <= 0)
        {
            if (part == ChromePart.Bottom)
            {
                HideSeekHover();
            }

            if (IsActive)
            {
                ParkChromeFocus();
            }
        }

        RefreshChromeHitTest();
    }

    /// <summary>
    /// 控制条隐藏时把键盘焦点停到 Root 上。
    ///
    /// 不能只 <see cref="Keyboard.ClearFocus"/>：FocusedElement 变成 null 后窗口收不到
    /// PreviewKeyDown，左右键 / 空格等快捷键全部失灵。也不能 <c>Focus()</c> 窗口本身：
    /// Window 是焦点域，会把焦点按 FocusManager 记住的逻辑焦点还给上次那个按钮。
    /// 按钮的焦点环画在 AdornerLayer、ToolTip 是独立 Popup，都不跟 Chrome 的
    /// Opacity 走，控制条透明后仍会留在画面上（「下一集（PageDown）」的琥珀色框
    /// 和提示就是这么来的）。Root 没有焦点环、没有提示，键事件照常冒泡到窗口。
    /// </summary>
    private void ParkChromeFocus()
    {
        // 提示（Popup）不跟控制条淡出：先关掉。焦点随后停到 Root，键盘焦点提示
        // 自己也会收掉；这里主要照顾鼠标悬停到提示框上、控制条仍会到点隐藏的情况。
        CloseChromeToolTips();
        Keyboard.ClearFocus();
        FocusManager.SetFocusedElement(this, Root);
        Keyboard.Focus(Root);
    }

    /// <summary>
    /// 把浮层里的字符串 ToolTip 换成 ToolTip 实例。
    ///
    /// WPF 按 ToolTip 属性自动建的提示拿不到引用，控制条 Opacity 到 0 后它留在
    /// 独立 Popup 层，鼠标停在提示框上时还能一直显示。换成实例后，
    /// <see cref="CloseChromeToolTips"/> 能在隐藏时把打开的提示一起关掉。
    /// </summary>
    private void InstallChromeToolTips()
    {
        foreach (var element in Descendants(Root))
        {
            if (ToolTipService.GetToolTip(element) is not string text)
            {
                continue;
            }

            var tip = new ToolTip { Content = text };
            ToolTipService.SetToolTip(element, tip);
            _chromeToolTips.Add(tip);
        }
    }

    private void CloseChromeToolTips()
    {
        foreach (var tip in _chromeToolTips)
        {
            if (tip.IsOpen)
            {
                tip.IsOpen = false;
            }
        }
    }

    private static IEnumerable<FrameworkElement> Descendants(DependencyObject root)
    {
        foreach (var child in LogicalTreeHelper.GetChildren(root).OfType<DependencyObject>())
        {
            if (child is FrameworkElement element)
            {
                yield return element;
            }

            foreach (var nested in Descendants(child))
            {
                yield return nested;
            }
        }
    }

    /// <summary>
    /// 按各分区当前是否显示来同步壳控件的命中测试：透明不等于点不到，不关掉
    /// 隐藏组的命中测试会出现「点画面底部反而弹出音轨 / 字幕菜单」，也会抢走盘内
    /// 菜单按钮的点击。
    ///
    /// 右上角窗口按钮例外：打开黑底 / 盘内菜单期间保持可点（否则全屏菜单里想关窗
    /// 只能按 Esc）；正常播放时跟顶部组一起显隐。
    /// </summary>
    private void RefreshChromeHitTest()
    {
        var shell = _ready && !_discMenuKeyForward;
        var topShown = IsPartShown(ChromePart.Top);
        var rightShown = IsPartShown(ChromePart.Right);
        var bottomShown = IsPartShown(ChromePart.Bottom);

        TopInfo.IsHitTestVisible = shell && topShown;
        TopStatus.IsHitTestVisible = shell && topShown;
        Chrome.IsHitTestVisible = shell && bottomShown;
        RightActions.IsHitTestVisible = shell && rightShown;

        var captionHit = !_ready || _discMenuKeyForward || (shell && topShown);
        PinButton.IsHitTestVisible = captionHit;
        MinimizeButton.IsHitTestVisible = captionHit;
        MaximizeButton.IsHitTestVisible = captionHit;
        CloseCaptionButton.IsHitTestVisible = captionHit;

        // 面板 / 跳过片尾只在全量控件可见时接受鼠标（原来跟 SetChromeHitTest 一起翻）。
        var panels = shell && _chromeVisible;
        EpisodePanel.IsHitTestVisible = panels;
        ChapterPanel.IsHitTestVisible = panels;
        MediaInfoPanel.IsHitTestVisible = panels;
        SubtitleStylePanel.IsHitTestVisible = panels;
        DanmakuPanel.IsHitTestVisible = panels;
        SkipOutroButton.IsHitTestVisible = panels;

        // 顶部渐变本来就只是装饰，任何时候都不拦点击。
        TopScrim.IsHitTestVisible = false;
    }

    private void SetChromeOpacity(double opacity)
    {
        if (opacity <= 0)
        {
            HideSeekHover();
        }
        // 直接压透明度时把目标同步掉，免得后面 ShowChrome 看到「目标已经是 1」
        // 就跳过淡入，停在 0 上一直不出现。
        var next = opacity <= 0 ? 0 : 1;
        _chromeTargetOpacity = next;
        _chromeHoverParts = ChromePart.None;
        for (var i = 0; i < _partTargetOpacity.Length; i++)
        {
            _partTargetOpacity[i] = next;
        }

        foreach (var element in AllChromeElements)
        {
            // 淡入 / 淡出的动画会 HoldEnd，直接改 Opacity 会被动画压住。
            element.BeginAnimation(OpacityProperty, null);
            element.Opacity = opacity;
        }

        // 打开遮罩 / 盘内菜单 / 错误面板也会直接把控制条压到 0：
        // 这条路径同样得把按钮焦点收走，否则焦点环和提示会留在黑底或画面上。
        if (opacity <= 0)
        {
            ParkChromeFocus();
        }

        RefreshChromeHitTest();

        Cursor = (opacity > 0 || !_ready || _discMenuKeyForward)
            ? Cursors.Arrow
            : Cursors.None;
    }

    private void ResetHideTimer()
    {
        _hideTimer.Stop();
        _hideTimer.Start();
    }

    private void OnHideTick(object? sender, EventArgs e)
    {
        _hideTimer.Stop();

        // 鼠标还停在控制条 / 顶栏 / 右侧按钮 / 右侧面板 / 壳的菜单上，或者正在拖：
        // 都算「还在操作」，计时器重置，什么都不收。
        if (ChromeInteractionActive)
        {
            ResetHideTimer();
            return;
        }

        if (!_chromeVisible)
        {
            // 控件本来藏着（单击隐藏 / 闲置隐藏 / 分区唤出中）：闲置到点只收掉
            // 被鼠标位置唤出的分区和指针，不重复走全量隐藏。
            HideChromeHoverParts();
            if (_ready && !_discMenuKeyForward)
            {
                Cursor = Cursors.None;
            }
            return;
        }

        // 真空闲了：壳的菜单和右侧面板跟控制条一起收。面板内容多，不参与淡出，
        // 直接收掉；控制条照常淡出。
        CloseOpenMenu();
        CloseSidePanels();

        _chromeVisible = false;
        AnimateChrome(0);
    }

    /// <summary>
    /// 这几种状态下控制条不收：正在拖动 / 点滑条 / 鼠标停在壳上任一处 / 菜单开着。
    /// </summary>
    private bool ChromeInteractionActive =>
        _drag != DragKind.None || _pressInTopBar || _clickSlider is not null ||
        _seeking || _volumeDragging ||
        Chrome.IsMouseOver || TopBar.IsMouseOver || RightActions.IsMouseOver ||
        SidePanelHovered() || MenuHovered();

    /// <summary>鼠标是否停在某个开着的右侧面板上（面板开着但鼠标在画面上不算）。</summary>
    private bool SidePanelHovered() =>
        (EpisodePanel.Visibility == Visibility.Visible && EpisodePanel.IsMouseOver) ||
        (ChapterPanel.Visibility == Visibility.Visible && ChapterPanel.IsMouseOver) ||
        (MediaInfoPanel.Visibility == Visibility.Visible && MediaInfoPanel.IsMouseOver) ||
        (SubtitleStylePanel.Visibility == Visibility.Visible && SubtitleStylePanel.IsMouseOver) ||
        (DanmakuPanel.Visibility == Visibility.Visible && DanmakuPanel.IsMouseOver);

    /// <summary>
    /// 鼠标是否停在壳的某个菜单上（含二级子菜单）。菜单是独立 Popup，而且开着时
    /// 持有鼠标捕获：Mouse.DirectlyOver / IsMouseOver 在 Popup 之外都会失真，
    /// 所以直接拿屏幕坐标比菜单位置。
    /// </summary>
    private bool MenuHovered()
    {
        if (_openMenu is not { IsOpen: true } menu)
        {
            return false;
        }

        if (CursorOverElement(menu))
        {
            return true;
        }

        // 二级子菜单展开着：那也是独立 Popup，指针多半在上面，按「在操作」算。
        return AnySubmenuOpen(menu.Items);
    }

    private static bool AnySubmenuOpen(ItemCollection items)
    {
        foreach (var item in items.OfType<MenuItem>())
        {
            if (item.IsSubmenuOpen || AnySubmenuOpen(item.Items))
            {
                return true;
            }
        }

        return false;
    }

    /// <summary>鼠标（物理像素）是否落在元素在屏幕上的矩形里。</summary>
    private static bool CursorOverElement(FrameworkElement element)
    {
        if (!GetCursorPos(out var cursor) ||
            element.ActualWidth <= 0 || element.ActualHeight <= 0)
        {
            return false;
        }

        // 菜单是独立 Popup：PointToScreen 会把窗口偏移多算一次，直接用窗口矩形。
        if (element is ContextMenu &&
            PresentationSource.FromVisual(element) is HwndSource source &&
            GetWindowRect(source.Handle, out var rect))
        {
            return cursor.X >= rect.Left && cursor.X <= rect.Right &&
                   cursor.Y >= rect.Top && cursor.Y <= rect.Bottom;
        }

        var topLeft = element.PointToScreen(new Point(0, 0));
        return cursor.X >= topLeft.X && cursor.X <= topLeft.X + element.ActualWidth &&
               cursor.Y >= topLeft.Y && cursor.Y <= topLeft.Y + element.ActualHeight;
    }

    /// <summary>收起右侧几个面板（空闲时跟着控制条一起收）。返回是否真的收了面板。</summary>
    private bool CloseSidePanels()
    {
        var any = EpisodePanel.Visibility == Visibility.Visible ||
                  ChapterPanel.Visibility == Visibility.Visible ||
                  MediaInfoPanel.Visibility == Visibility.Visible ||
                  SubtitleStylePanel.Visibility == Visibility.Visible ||
                  DanmakuPanel.Visibility == Visibility.Visible;

        EpisodePanel.Visibility = Visibility.Collapsed;
        ChapterPanel.Visibility = Visibility.Collapsed;
        MediaInfoPanel.Visibility = Visibility.Collapsed;
        SubtitleStylePanel.Visibility = Visibility.Collapsed;
        DanmakuPanel.Visibility = Visibility.Collapsed;
        return any;
    }

    private void ShowError(string message)
    {
        Trace.Write("play error shown: " + message);
        _ready = false;
        _buffering = false;
        _bufferingCts?.Cancel();
        HideBuffering();
        StopSpinner();
        OpeningCover.BeginAnimation(OpacityProperty, null);
        OpeningCover.Opacity = 1;
        OpeningCover.Visibility = Visibility.Visible;
        LoadingPanel.Visibility = Visibility.Collapsed;
        SetChromeOpacity(0);
        // 窗口按钮不属于壳的浮层：错误面板里也得能关窗 / 最小化 / 最大化。
        SetCaptionButtonsOpacity(1);
        RefreshChromeHitTest();
        Overlay.Visibility = Visibility.Collapsed;
        ErrorRetryButton.Visibility = _closed ? Visibility.Collapsed : Visibility.Visible;
        ErrorText.Text = message;
        ErrorPanel.Visibility = Visibility.Visible;

        // 错误面板是最后一道操作口：顶栏藏掉了，至少窗口还能关（Esc / 关闭按钮）。
        // 注意不能 Focus() 窗口本身：WPF 的 Window 是焦点域，会按 FocusManager 把
        // 逻辑焦点还给上次那个按钮（焦点环 / 键盘 ToolTip 会浮在黑底上）。
        // 和 HideChrome 同一条路：停在 Root 上，按键仍冒泡到 PreviewKeyDown。
        Cursor = Cursors.Arrow;
        ParkChromeFocus();
        Activate();
    }

    /// <summary>
    /// 错误面板的「重试」：占位源（还没取到地址）就重新向核心要一次，
    /// 已经有地址（mpv 启动失败）就在同一个源上重起 mpv。
    /// </summary>
    private async void OnErrorRetryClick(object sender, RoutedEventArgs e)
    {
        if (_retrying || _closed)
        {
            return;
        }

        _retrying = true;
        ErrorPanel.Visibility = Visibility.Collapsed;
        var retryItem = _itemId;
        var retrySeq = _switchSeq;
        Trace.Write($"play retry item={_itemId} hasUrl={!string.IsNullOrEmpty(_current.Url)}");

        try
        {
            Overlay.Visibility = Visibility.Visible;
            ShowOpeningCover();

            // 本地文件 / 原盘已拿到地址时直接重起 mpv；远程 / 自定义源的地址可能带
            // 短令牌，重试先重新 resolve，拿不到再退回手头的旧地址。
            var canRefresh = !_isLocalDisc &&
                !string.IsNullOrEmpty(_itemId) &&
                !_current.Url.StartsWith("file:", StringComparison.OrdinalIgnoreCase);
            if (!string.IsNullOrEmpty(_current.Url) && !canRefresh)
            {
                _ipc = null;
                _started = false;
                BeginPlayback(_current, _startSeconds);
                return;
            }

            var (source, error) = await Playback.ResolveAsync(_itemId).ConfigureAwait(true);

            // 重试期间关窗 / 切了别的集：这次结果已经过期，别把旧集拉回来。
            if (_closed || retrySeq != _switchSeq || _itemId != retryItem)
            {
                return;
            }

            if (source is null)
            {
                if (!string.IsNullOrEmpty(_current.Url))
                {
                    Trace.Write($"play retry refresh failed, falling back to cached url: {error}");
                    _ipc = null;
                    _started = false;
                    BeginPlayback(_current, _startSeconds);
                    return;
                }

                ShowError(error ?? "取播放地址失败");
                return;
            }

            // 这次才认出是原盘：换成原盘窗口（当前窗口的占位源没法带 --bluray-device）。
            if (source.Disc)
            {
                var iso = source.Url;
                var start = source.PositionSeconds > 0 ? source.PositionSeconds : (double?)null;
                var coreItemId = source.ItemId;
                Trace.Write($"play retry disc iso={iso}");
                Close();
                await OpenDiscAsync(null, iso, startOverride: start, coreItemId: coreItemId);
                return;
            }

            _ipc = null;
            _started = false;
            BeginPlayback(source, _startSeconds);
        }
        catch (Exception ex)
        {
            Trace.Write("play retry failed: " + ex.Message);
            ShowError(ex.Message);
        }
        finally
        {
            _retrying = false;
        }
    }

    private static string Format(double seconds)
    {
        var time = TimeSpan.FromSeconds(Math.Max(0, seconds));
        return time.TotalHours >= 1
            ? $"{(int)time.TotalHours}:{time.Minutes:00}:{time.Seconds:00}"
            : $"{time.Minutes:00}:{time.Seconds:00}";
    }

    // —— 截图巡检用的公开入口 ——

    /// <summary>截图巡检用：把浮层强制显示出来（不等首帧）。</summary>
    public void ShowChromeForShot()
    {
        _ready = true;
        CancelSurfaceChromeHide();
        _chromeVisible = true;
        _chromeSleeping = false;
        _chromeHoverParts = ChromePart.None;
        AnimateChrome(1);
        RefreshChromeHitTest();
        ResetHideTimer();
    }

    /// <summary>
    /// 巡检用：真实鼠标停到进度条 ratio 处，等 WPF 收到 MouseMove 后返回预览状态。
    /// 走 SetCursorPos 和手移动等价，验证的是事件链，不是直接改状态。
    /// </summary>
    public async Task<string> HoverSeekForShot(double ratio)
    {
        ratio = Math.Clamp(ratio, 0, 1);
        ShowChromeForShot();
        await Task.Delay(350);

        var width = SeekHost.ActualWidth;
        var target = PointToScreen(SeekHost.TranslatePoint(
            new Point(width * ratio, SeekHost.ActualHeight / 2), this));
        var away = PointToScreen(new Point(ActualWidth / 2, ActualHeight / 2));

        // 先离开轨道再进入：光标本来就在轨道上时直接设到同一点可能没有新事件。
        SetCursorPos((int)Math.Round(away.X), (int)Math.Round(away.Y));
        await Task.Delay(120);
        SetCursorPos((int)Math.Round(target.X), (int)Math.Round(target.Y));
        await Task.Delay(250);
        ShowChromeForShot();

        var shown = SeekHoverLayer.Visibility == Visibility.Visible;
        var local = new Point(width * ratio, SeekHost.ActualHeight / 2);
        var hit = SeekHost.InputHitTest(local);
        var state = $"visible={shown} text={SeekHoverTime.Text} " +
                    $"ratio={ratio:0.###} width={width:0.#} " +
                    $"lineX={Canvas.GetLeft(SeekHoverLine):0.#} " +
                    $"over={SeekHost.IsMouseOver} screen={target.X:0},{target.Y:0} " +
                    $"hit={hit?.GetType().Name ?? "null"}";
        Trace.Write("seek hover " + state);
        return state;
    }

    /// <summary>巡检用：光标移回画面中间，收起悬停预览，别影响后面的截图。</summary>
    public void ClearSeekHoverForShot()
    {
        var center = PointToScreen(new Point(ActualWidth / 2, ActualHeight / 2));
        SetCursorPos((int)center.X, (int)center.Y);
        HideSeekHover();
    }

    /// <summary>巡检用：走一遍全屏切换（和全屏按钮 / F11 同一条路径）。</summary>
    public void ToggleFullscreenForShot() => ToggleFullscreen();

    /// <summary>巡检用：点右上角的最大化按钮（出画后应该进真正的全屏）。</summary>
    public void ClickMaximizeForShot() =>
        MaximizeButton.RaiseEvent(new RoutedEventArgs(ButtonBase.ClickEvent));

    /// <summary>巡检用：等首帧出来（出画前最大化只铺满工作区，不算全屏）。</summary>
    public bool ReadyForShot => _ready;

    /// <summary>巡检用：把浮层抢到前台。</summary>
    public void BringToFrontForShot() =>
        ForceForegroundForShot(new WindowInteropHelper(this).Handle);

    /// <summary>
    /// 把指定窗口抢到前台。计划任务起的进程没有输入，SetForegroundWindow
    /// 会被前台锁挡住，只能临时挂到当前前台线程上。
    /// </summary>
    private static void ForceForegroundForShot(IntPtr hwnd)
    {
        var foreground = GetForegroundWindow();
        var from = GetWindowThreadProcessId(foreground, IntPtr.Zero);
        var mine = GetWindowThreadProcessId(hwnd, IntPtr.Zero);
        var attached = from != 0 && from != mine && AttachThreadInput(from, mine, true);
        try
        {
            SetForegroundWindow(hwnd);
        }
        finally
        {
            if (attached)
            {
                AttachThreadInput(from, mine, false);
            }
        }
    }

    /// <summary>
    /// 全屏巡检：任务栏贴着屏幕底边，取底边上方一个点看最上层窗口是不是我们。
    /// 桌面截图抓不到分层窗口，只能靠命中测试证明任务栏被盖住了。
    /// </summary>
    public string ProbeFullscreenCoverForShot()
    {
        var info = new MONITORINFO { cbSize = Marshal.SizeOf<MONITORINFO>() };
        var monitor = MonitorFromWindow(new WindowInteropHelper(this).Handle, 2);
        if (monitor == IntPtr.Zero || !GetMonitorInfo(monitor, ref info))
        {
            return "covered=unknown";
        }

        var point = new POINT
        {
            X = (info.rcMonitor.Left + info.rcMonitor.Right) / 2,
            Y = info.rcMonitor.Bottom - 6,
        };
        var under = GetAncestor(WindowFromPoint(point), 2);
        var surface = _surface is null ? IntPtr.Zero : new WindowInteropHelper(_surface).Handle;
        var overlay = new WindowInteropHelper(this).Handle;

        var bar = new APPBARDATA { cbSize = Marshal.SizeOf<APPBARDATA>() };
        var state = (int)SHAppBarMessage(4, ref bar); // ABM_GETSTATE
        var taskbar = (state & 1) != 0 ? "autohide" : (state & 2) != 0 ? "alwaysontop" : "normal";

        var className = new System.Text.StringBuilder(64);
        GetClassName(under, className, className.Capacity);
        var foreground = GetForegroundWindow();

        return $"covered={(under == surface || under == overlay)} taskbar={taskbar} " +
               $"under={under}({className}) foreground={foreground} " +
               $"surface={surface} overlay={overlay} point={point.X},{point.Y}";
    }

    /// <summary>巡检用：像点错误面板的「重试」一样再取一次地址。</summary>
    public void RetryForShot() =>
        ErrorRetryButton.RaiseEvent(new RoutedEventArgs(ButtonBase.ClickEvent));

    /// <summary>
    /// 巡检用：模拟鼠标停在窗口中间，返回此刻的光标名。
    /// 打开阶段光标不能是 None（看不见鼠标），应当是 Arrow。
    /// </summary>
    public string ProbeCursorForShot()
    {
        UpdateCursor(new Point(ActualWidth / 2, ActualHeight / 2));
        return $"{Cursor} ready={_ready} chrome={_chromeVisible} " +
               $"fullscreen={_fullscreen} maximized={_maximized} " +
               $"bounds={Left:0},{Top:0},{ActualWidth:0}x{ActualHeight:0}";
    }

    /// <summary>巡检用：打开遮罩上走一遍双击逻辑（和手点同一条路径）。</summary>
    public string ProbeOpeningDoubleClick()
    {
        OnSurfaceDoubleClick();
        return "dblclick " + ProbeCursorForShot();
    }

    /// <summary>
    /// 巡检用：用真实鼠标事件验证「双击暂停 / 单击隐藏控件 / 顶栏拖动 / 右边缘改大小」。
    /// 走 SendInput 那套消息，和手点等价；中间让出消息泵，不然拖动不会生效。
    /// <paramref name="shotDir"/> 非空时把单击隐藏 / 唤出各阶段截一张图。
    /// </summary>
    public async Task RunInputTestAsync(string? shotDir = null)
    {
        var before = new Rect(Left, Top, ActualWidth, ActualHeight);

        // 1) 1 秒内双击画面正中：应当暂停（单击只是延迟隐藏控件，不切暂停）
        MoveCursor(ActualWidth / 2, ActualHeight / 2);
        await Task.Delay(200);
        Click();
        await Task.Delay(120);
        Click();
        await Task.Delay(400);
        Trace.Write($"input test double-click paused={_paused}");

        // 2) 按住顶栏往右下拖 120x60
        var bar = ToScreen(ActualWidth / 2, 28);
        SetCursorPos((int)bar.X, (int)bar.Y);
        await Task.Delay(200);
        mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0);
        await Task.Delay(120);

        for (var i = 1; i <= 10; i++)
        {
            SetCursorPos((int)(bar.X + i * 12), (int)(bar.Y + i * 6));
            await Task.Delay(40);
        }

        mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0);
        await Task.Delay(400);
        Trace.Write($"input test drag {before.Left:0},{before.Top:0} -> {Left:0},{Top:0}");

        // 3) 拖右边缘往右 120
        var edge = ToScreen(ActualWidth - 5, ActualHeight / 2);
        var width = ActualWidth;
        SetCursorPos((int)edge.X, (int)edge.Y);
        await Task.Delay(200);
        mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0);
        await Task.Delay(120);

        for (var i = 1; i <= 10; i++)
        {
            SetCursorPos((int)(edge.X + i * 12), (int)edge.Y);
            await Task.Delay(40);
        }

        mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0);
        await Task.Delay(400);
        Trace.Write($"input test resize {width:0} -> {ActualWidth:0}");

        // 4) 点进度条 70% 处：应该直接跳过去（不用抓圆点）
        ShowChrome();
        await Task.Delay(400);
        var seekFrom = _position;
        var pick = Seek.TranslatePoint(
            new Point(Seek.ActualWidth * 0.7, Seek.ActualHeight / 2), this);
        var spot = PointToScreen(pick);
        SetCursorPos((int)spot.X, (int)spot.Y);
        await Task.Delay(300);
        Trace.Write($"input test seek {seekFrom:0} -> {_position:0} " +
                    $"(target {Seek.Maximum * 0.7:0})");

        // 5) 单击画面正中：等双击窗口过期后控件应隐藏；隐藏后鼠标移动只按位置
        //    分区唤出（中心空白不弹控件、指针恢复），再单击一下控件全量回来，
        //    且这一单击不切暂停。
        ShowChrome();
        await Task.Delay(400);
        MoveCursor(ActualWidth / 2, ActualHeight / 2);
        await Task.Delay(200);
        if (shotDir is not null)
        {
            UiCapture.SaveScreen(this, Path.Combine(shotDir, "single-click-before.png"));
        }
        Click();
        await Task.Delay(SurfaceChromeHideDelayMs + 500);
        Trace.Write($"input test single-click hide chrome={_chromeVisible} sleeping={_chromeSleeping}");
        if (shotDir is not null)
        {
            UiCapture.SaveScreen(this, Path.Combine(shotDir, "single-click-hidden.png"));
        }

        for (var i = 0; i < 6; i++)
        {
            MoveCursor(ActualWidth / 2 - 100 + i * 40, ActualHeight / 2);
            await Task.Delay(60);
        }
        Trace.Write($"input test hover-after-hide chrome={_chromeVisible} sleeping={_chromeSleeping} " +
                    $"hover={_chromeHoverParts} cursorHidden={Cursor == Cursors.None}");

        // 隐藏后按位置分区唤出：底部只亮底部组，右侧只亮右侧组，顶部只亮顶部组，
        // 回到中心空白全部收起；指针始终跟着鼠标出现。
        var bottomPick = ChromeGlass.TranslatePoint(
            new Point(ChromeGlass.ActualWidth / 2, ChromeGlass.ActualHeight / 2), this);
        MoveCursor(bottomPick.X, bottomPick.Y);
        await Task.Delay(260);
        Trace.Write($"input test hover-bottom chrome={_chromeVisible} sleeping={_chromeSleeping} " +
                    $"hover={_chromeHoverParts} top={_partTargetOpacity[0]:0} " +
                    $"right={_partTargetOpacity[1]:0} bottom={_partTargetOpacity[2]:0} " +
                    $"cursorHidden={Cursor == Cursors.None}");

        var rightPick = RightActions.TranslatePoint(
            new Point(RightActions.ActualWidth / 2, RightActions.ActualHeight / 2), this);
        MoveCursor(rightPick.X, rightPick.Y);
        await Task.Delay(260);
        Trace.Write($"input test hover-right chrome={_chromeVisible} sleeping={_chromeSleeping} " +
                    $"hover={_chromeHoverParts} top={_partTargetOpacity[0]:0} " +
                    $"right={_partTargetOpacity[1]:0} bottom={_partTargetOpacity[2]:0} " +
                    $"cursorHidden={Cursor == Cursors.None}");

        MoveCursor(ActualWidth / 2, 10);
        await Task.Delay(260);
        Trace.Write($"input test hover-top chrome={_chromeVisible} sleeping={_chromeSleeping} " +
                    $"hover={_chromeHoverParts} top={_partTargetOpacity[0]:0} " +
                    $"right={_partTargetOpacity[1]:0} bottom={_partTargetOpacity[2]:0} " +
                    $"cursorHidden={Cursor == Cursors.None}");

        MoveCursor(ActualWidth / 2, ActualHeight / 2);
        await Task.Delay(260);
        Trace.Write($"input test hover-leave chrome={_chromeVisible} sleeping={_chromeSleeping} " +
                    $"hover={_chromeHoverParts} top={_partTargetOpacity[0]:0} " +
                    $"right={_partTargetOpacity[1]:0} bottom={_partTargetOpacity[2]:0} " +
                    $"cursorHidden={Cursor == Cursors.None}");

        var pausedBeforeShow = _paused;
        Click();
        await Task.Delay(400);
        Trace.Write($"input test single-click show chrome={_chromeVisible} " +
                    $"sleeping={_chromeSleeping} pausedUnchanged={_paused == pausedBeforeShow}");
        if (shotDir is not null)
        {
            UiCapture.SaveScreen(this, Path.Combine(shotDir, "single-click-again.png"));
        }
    }

    /// <summary>
    /// 巡检用：不走 SendInput，直接调真实 MouseUp 同一条判定入口
    /// <see cref="HandleSurfaceClickUp"/>，验证单击隐藏 / 全量唤出、双击暂停、
    /// 隐藏后鼠标移动只按位置分区唤出（中心空白只恢复指针）、慢双击不被单击抢先
    /// 隐藏。控制台会话锁屏时合成鼠标事件进不来（--play-input 会全失败），
    /// 探针不受影响。
    /// </summary>
    public async Task RunSurfaceClickProbeAsync(string? shotDir = null)
    {
        for (var i = 0; i < 40 && !_ready; i++)
        {
            await Task.Delay(250);
        }

        var center = new Point(ActualWidth / 2, ActualHeight / 2);

        // 1) 单击：等双击窗口过期后控件应隐藏，且这一单击不切暂停。
        ShowChrome();
        await Task.Delay(300);
        var paused0 = _paused;
        _lastSurfaceClickTick = 0;
        HandleSurfaceClickUp(center);
        Trace.Write($"probe click-single scheduled chrome={_chromeVisible}");
        // 待隐藏期间鼠标轻微移动 / 移开（真实单击几乎都会发生）：不能把待执行的
        // 隐藏取消掉，否则单击永远不会收起控件。
        await Task.Delay(200);
        SurfaceMouseMoveWake(center);
        UpdateCursor(center);
        await Task.Delay(SurfaceChromeHideDelayMs + 200);
        Trace.Write($"probe single-click hide chrome={_chromeVisible} sleeping={_chromeSleeping} " +
                    $"pausedUnchanged={_paused == paused0}");
        if (shotDir is not null)
        {
            await Task.Delay(450); // 等 180ms 淡出走完再拍，不然拍到半透明
            UiCapture.Save(this, Path.Combine(shotDir, "probe-hidden.png"));
        }

        // 2) 隐藏后鼠标移动：不整屏唤出，指针必须回来；按位置只亮对应分区。
        SurfaceMouseMoveWake(center);
        UpdateCursor(center);
        Trace.Write($"probe hover-center chrome={_chromeVisible} sleeping={_chromeSleeping} " +
                    $"hover={_chromeHoverParts} top={_partTargetOpacity[0]:0} " +
                    $"right={_partTargetOpacity[1]:0} bottom={_partTargetOpacity[2]:0} " +
                    $"cursorHidden={Cursor == Cursors.None}");

        var bottomPick = ChromeGlass.TranslatePoint(
            new Point(ChromeGlass.ActualWidth / 2, ChromeGlass.ActualHeight / 2), this);
        SurfaceMouseMoveWake(bottomPick);
        UpdateCursor(bottomPick);
        await Task.Delay(220);
        Trace.Write($"probe hover-bottom chrome={_chromeVisible} sleeping={_chromeSleeping} " +
                    $"hover={_chromeHoverParts} top={_partTargetOpacity[0]:0} " +
                    $"right={_partTargetOpacity[1]:0} bottom={_partTargetOpacity[2]:0} " +
                    $"cursorHidden={Cursor == Cursors.None}");

        var rightPick = RightActions.TranslatePoint(
            new Point(RightActions.ActualWidth / 2, RightActions.ActualHeight / 2), this);
        SurfaceMouseMoveWake(rightPick);
        UpdateCursor(rightPick);
        await Task.Delay(220);
        Trace.Write($"probe hover-right chrome={_chromeVisible} sleeping={_chromeSleeping} " +
                    $"hover={_chromeHoverParts} top={_partTargetOpacity[0]:0} " +
                    $"right={_partTargetOpacity[1]:0} bottom={_partTargetOpacity[2]:0} " +
                    $"cursorHidden={Cursor == Cursors.None}");

        var topPick = new Point(ActualWidth / 2, 10);
        SurfaceMouseMoveWake(topPick);
        UpdateCursor(topPick);
        await Task.Delay(220);
        Trace.Write($"probe hover-top chrome={_chromeVisible} sleeping={_chromeSleeping} " +
                    $"hover={_chromeHoverParts} top={_partTargetOpacity[0]:0} " +
                    $"right={_partTargetOpacity[1]:0} bottom={_partTargetOpacity[2]:0} " +
                    $"cursorHidden={Cursor == Cursors.None}");

        SurfaceMouseMoveWake(center);
        UpdateCursor(center);
        await Task.Delay(220);
        Trace.Write($"probe hover-leave chrome={_chromeVisible} sleeping={_chromeSleeping} " +
                    $"hover={_chromeHoverParts} top={_partTargetOpacity[0]:0} " +
                    $"right={_partTargetOpacity[1]:0} bottom={_partTargetOpacity[2]:0} " +
                    $"cursorHidden={Cursor == Cursors.None}");

        // 3) 再单击：全量唤出控件，鼠标移动唤出恢复。
        _lastSurfaceClickTick = 0;
        HandleSurfaceClickUp(center);
        Trace.Write($"probe single-click show chrome={_chromeVisible} sleeping={_chromeSleeping} " +
                    $"pausedUnchanged={_paused == paused0}");
        SurfaceMouseMoveWake(center);
        if (shotDir is not null)
        {
            await Task.Delay(450); // 等淡入走完再拍
            UiCapture.Save(this, Path.Combine(shotDir, "probe-shown.png"));
        }

        // 4) 双击（间隔 120ms）：暂停 / 播放，控件保持显示。
        _lastSurfaceClickTick = 0;
        HandleSurfaceClickUp(center);
        await Task.Delay(120);
        HandleSurfaceClickUp(center);
        await Task.Delay(SurfaceChromeHideDelayMs + 200);
        Trace.Write($"probe double-click paused={_paused} chrome={_chromeVisible} " +
                    $"sleeping={_chromeSleeping}");

        // 5) 慢双击（间隔 600ms，仍在 1 秒窗口内）：第一下排的隐藏必须被取消，
        //    控件不能先被单击收掉，暂停照常生效。
        _lastSurfaceClickTick = 0;
        var paused1 = _paused;
        HandleSurfaceClickUp(center);
        await Task.Delay(600);
        HandleSurfaceClickUp(center);
        await Task.Delay(SurfaceChromeHideDelayMs + 200);
        Trace.Write($"probe slow-double-click paused={_paused} toggled={_paused != paused1} " +
                    $"chrome={_chromeVisible} sleeping={_chromeSleeping}");

        // 收尾：别把片子留在暂停态。
        if (_paused)
        {
            TogglePause();
        }
    }

    /// <summary>
    /// 巡检用：验证「章节按钮（有章节才出现、角标 = 章数）→ 章节面板（一行一章、
    /// 正在播的章高亮）→ 点行跳该章起点并收面板」。点行走和手点一样的统一入口
    /// （<see cref="PickChapterByIndex"/>）。无章节时只确认按钮藏起来。结果写 player.log。
    /// </summary>
    public async Task RunChapterProbeAsync(string? shotDir = null)
    {
        for (var i = 0; i < 40 && !_ready; i++)
        {
            await Task.Delay(250);
        }

        ShowChrome();
        await Task.Delay(600);
        if (shotDir is not null)
        {
            UiCapture.Save(this, Path.Combine(shotDir, "chapter-before.png"));
        }

        if (_chapters.Count == 0)
        {
            Trace.Write("chapter probe: no chapters, 按钮应藏起来 visible=" +
                        (ChapterButton.Visibility == Visibility.Visible));
            return;
        }

        // 按钮：有章节才出现，角标章数和快照一致。
        Trace.Write($"chapter probe button visible={ChapterButton.Visibility == Visibility.Visible} " +
                    $"count={ChapterCountText.Text}/{_chapters.Count}");

        // 开面板：一行一章，正在播的章高亮。
        OnChaptersClick(this, new RoutedEventArgs());
        await Task.Delay(300);
        var current = Chapters.CurrentIndex(_chapters, _position);
        Trace.Write($"chapter probe panel visible={ChapterPanel.Visibility == Visibility.Visible} " +
                    $"rows={ChapterList.Items.Count}/{_chapters.Count} " +
                    $"current={current?.ToString() ?? "-"}");
        if (shotDir is not null)
        {
            UiCapture.Save(this, Path.Combine(shotDir, "chapter-panel.png"));
        }

        // 挑离当前进度最远、又不是正在播的那一章点：跳转落点好验证。
        var candidates = _chapters.Where(chapter => chapter.Index != current).ToList();
        var target = (candidates.Count > 0 ? candidates : _chapters)
            .OrderByDescending(chapter => Math.Abs(chapter.StartSeconds - _position))
            .First();

        Trace.Write($"chapter probe pick {target.Index} title={target.Title} " +
                    $"expect={target.StartSeconds:0.0} pos0={_position:0.0}");
        PickChapterByIndex(target.Index);
        await Task.Delay(600);
        Trace.Write($"chapter probe after panel={ChapterPanel.Visibility} pos={_position:0.0} " +
                    $"expect≈{target.StartSeconds:0.0}");

        if (shotDir is not null)
        {
            UiCapture.Save(this, Path.Combine(shotDir, "chapter-after.png"));
        }
    }

    /// <summary>
    /// 巡检用：真实键盘事件验证左右键快进。用 PreviewKeyDown 以前，焦点在进度条
    /// 上时左右键会被 Slider 吃掉；这里先点一下进度条把焦点放到它上面，再发键。
    /// Shift + 左右 = ±30 秒，和 macOS 一致。
    /// </summary>
    public async Task RunKeyboardTestAsync()
    {
        Activate();
        await Task.Delay(400);

        // 先按一下进度条，把焦点放到 Slider 上：这正是以前左右键被吃掉的场景。
        ShowChrome();
        await Task.Delay(400);
        var pick = Seek.TranslatePoint(
            new Point(Seek.ActualWidth * 0.5, Seek.ActualHeight / 2), this);
        var spot = PointToScreen(pick);
        SetCursorPos((int)spot.X, (int)spot.Y);
        await Task.Delay(200);
        Click();
        await Task.Delay(600);
        Trace.Write($"key test seek focused pos={_position:0.0}");

        await SendKeyTestAsync(VK_RIGHT, "right");
        await SendKeyTestAsync(VK_LEFT, "left");

        // Shift 要先按下去、让消息泵跑一轮，再发右键：三次调用挤在一起时，
        // WPF 处理到右键时 Shift 已经抬起来了，`Keyboard.Modifiers` 看不到。
        keybd_event(VK_SHIFT, 0, 0, UIntPtr.Zero);
        await Task.Delay(150);
        await SendKeyTestAsync(VK_RIGHT, "shift-right");
        await Task.Delay(150);
        keybd_event(VK_SHIFT, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
    }

    /// <summary>
    /// 巡检用：真实键盘事件验证左右键快进。分别把浮层、视频层抢到前台再发键：
    /// 前者是正常路径，后者是任务栏激活视频层时的转发兜底。日志里的 fg
    /// 能看出按键最终落在哪层（OnSurfaceActivated 可能把浮层拉回前台）。
    /// </summary>
    public async Task RunSurfaceKeyTestAsync()
    {
        if (_surface is null)
        {
            return;
        }

        await Task.Delay(300);
        var overlay = new WindowInteropHelper(this).Handle;
        var surface = new WindowInteropHelper(_surface).Handle;

        // 浮层在前台：正常按键路径。
        ForceForegroundForShot(overlay);
        await Task.Delay(400);
        var before = _position;
        keybd_event(VK_RIGHT, 0, 0, UIntPtr.Zero);
        keybd_event(VK_RIGHT, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
        await Task.Delay(700);
        Trace.Write($"surface key test overlay fg={GetForegroundWindow()} " +
                    $"overlay={overlay} surface={surface} {before:0.0} -> {_position:0.0} " +
                    $"delta={_position - before:0.0}");

        // 视频层在前台：任务栏激活那层。先摘掉 OnSurfaceActivated，否则它会
        // 立刻把浮层拉回前台，测不到「视频层收键 → 转发」这条兜底。
        _surface.Activated -= OnSurfaceActivated;
        try
        {
            ForceForegroundForShot(surface);
            await Task.Delay(400);
            before = _position;
            keybd_event(VK_RIGHT, 0, 0, UIntPtr.Zero);
            keybd_event(VK_RIGHT, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
            await Task.Delay(700);
            Trace.Write($"surface key test surface fg={GetForegroundWindow()} " +
                        $"overlay={overlay} surface={surface} {before:0.0} -> {_position:0.0} " +
                        $"delta={_position - before:0.0}");
        }
        finally
        {
            _surface.Activated += OnSurfaceActivated;
        }
    }

    /// <summary>
    /// 巡检用：真实键盘事件验证全屏快捷键：
    /// 回车进全屏 → Esc 退全屏（不关窗）→ 回车进全屏 → 回车退全屏 → F11 进 / 退全屏；
    /// 面板开着时 Esc 先收面板不退全屏；菜单开着时 Esc 只收菜单；最后全屏中 Esc 退全屏、再 Esc 关窗。
    /// 结果写 player.log，供回归核对。
    /// </summary>
    public async Task RunFullscreenKeyTestAsync()
    {
        BringToFrontForShot();
        await Task.Delay(600);
        ShowChromeForShot();
        await Task.Delay(300);

        async Task TapAsync(int vk, string label)
        {
            keybd_event((byte)vk, 0, 0, UIntPtr.Zero);
            keybd_event((byte)vk, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
            await Task.Delay(700);
            Trace.Write($"fullscreen key {label} fullscreen={_fullscreen} closed={_closed} " +
                        $"shown={IsShownForShot} focus={Keyboard.FocusedElement?.GetType().Name ?? "null"}");
        }

        // 1) 回车 -> 全屏
        await TapAsync(0x0D, "enter-on");
        // 2) Esc -> 退全屏，窗口还在
        await TapAsync(0x1B, "esc-exit");
        // 3) 回车 -> 再进全屏
        await TapAsync(0x0D, "enter-on-2");
        // 4) 回车 -> 退出全屏
        await TapAsync(0x0D, "enter-off");
        // 5) F11 -> 进全屏
        await TapAsync(0x7A, "f11-on");
        // 6) F11 -> 退出全屏
        await TapAsync(0x7A, "f11-off");

        // 7) 面板开着时 Esc 只收面板，不退全屏；面板开着时回车仍能切全屏 / 退全屏
        await TapAsync(0x0D, "enter-on-3");
        ShowEpisodesForShot();
        await Task.Delay(400);
        Trace.Write($"fullscreen key panel-open episodes={EpisodePanel.Visibility} fullscreen={_fullscreen}");
        await TapAsync(0x0D, "panel-enter-off");
        Trace.Write($"fullscreen key panel-enter-off-check fullscreen={_fullscreen} " +
                    $"episodes={EpisodePanel.Visibility}");
        await TapAsync(0x0D, "panel-enter-on");
        Trace.Write($"fullscreen key panel-enter-on-check fullscreen={_fullscreen} " +
                    $"episodes={EpisodePanel.Visibility}");
        await TapAsync(0x1B, "esc-panel");
        Trace.Write($"fullscreen key panel-closed episodes={EpisodePanel.Visibility} fullscreen={_fullscreen}");

        // 7b) 弹幕搜索框聚焦时：回车 / Esc 不切全屏，Esc 只收面板
        OpenDanmakuPanelForShot();
        await Task.Delay(400);
        DanmakuSearchTitleBox.Focus();
        await Task.Delay(200);
        Trace.Write($"fullscreen key text-focus focused={Keyboard.FocusedElement is TextBoxBase} " +
                    $"fullscreen={_fullscreen} panel={DanmakuPanel.Visibility}");
        await TapAsync(0x0D, "text-enter");
        await TapAsync(0x1B, "text-esc");
        Trace.Write($"fullscreen key text-after fullscreen={_fullscreen} closed={_closed} " +
                    $"panel={DanmakuPanel.Visibility} focused={Keyboard.FocusedElement?.GetType().Name ?? "null"}");

        // 7c) 面板已收但焦点还残留在搜索框上：Esc 不能被输入框吞掉，要继续退全屏。
        // 先把弹幕面板重新打开再手动收起，模拟「面板关了但焦点还留在框里」。
        OpenDanmakuPanelForShot();
        await Task.Delay(300);
        DanmakuSearchTitleBox.Focus();
        await Task.Delay(200);
        DanmakuPanel.Visibility = Visibility.Collapsed;
        Trace.Write($"fullscreen key stale-focus focused={Keyboard.FocusedElement is TextBoxBase} " +
                    $"fullscreen={_fullscreen} panel={DanmakuPanel.Visibility}");
        await TapAsync(0x1B, "stale-esc");
        Trace.Write($"fullscreen key stale-after fullscreen={_fullscreen} closed={_closed}");

        // 回全屏，供后面菜单 / 最后两下 Esc 用
        await TapAsync(0x0D, "reenter-on");
        Trace.Write($"fullscreen key reenter-on-check fullscreen={_fullscreen} closed={_closed}");

        CloseSidePanels();
        ParkChromeFocus();
        await Task.Delay(200);

        // 8) 菜单开着时 Esc 只收菜单，不退全屏
        if (OpenMoreMenuForShot() is { } menu)
        {
            await Task.Delay(600);
            Trace.Write($"fullscreen key menu-open isOpen={menu.IsOpen} fullscreen={_fullscreen}");
            keybd_event(0x1B, 0, 0, UIntPtr.Zero);
            keybd_event(0x1B, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
            await Task.Delay(700);
            Trace.Write($"fullscreen key menu-esc isOpen={menu.IsOpen} fullscreen={_fullscreen} " +
                        $"openMenu={(_openMenu is not null)} shown={IsShownForShot}");
        }

        // 9) 全屏中 Esc -> 退全屏（不关窗）；再 Esc -> 关窗
        Trace.Write($"fullscreen key before-esc-exit fullscreen={_fullscreen} closed={_closed}");
        await TapAsync(0x1B, "after-esc-exit");
        await TapAsync(0x1B, "after-esc-close");
    }

    /// <summary>
    /// 巡检用：等控制条自动隐藏后再按右键，验证「窗口在前台但控制条已隐藏」时
    /// 快捷键是否还生效（AnimateChrome 隐藏时会 Keyboard.ClearFocus）。
    /// </summary>
    public async Task RunKeyHideTestAsync()
    {
        BringToFrontForShot();
        await Task.Delay(200);
        await Task.Delay(4500); // 控制条 3 秒后自动隐藏
        Trace.Write($"key-hide before focus={Keyboard.FocusedElement?.GetType().Name ?? "null"} " +
                    $"active={IsActive} chrome={_chromeVisible}");
        var before = _position;
        keybd_event(VK_RIGHT, 0, 0, UIntPtr.Zero);
        keybd_event(VK_RIGHT, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
        await Task.Delay(700);
        Trace.Write($"key-hide after {before:0.0} -> {_position:0.0} delta={_position - before:0.0} " +
                    $"focus={Keyboard.FocusedElement?.GetType().Name ?? "null"}");
    }

    /// <summary>
    /// 巡检用：模拟「点过下一集按钮」后等控制条自动隐藏，确认两件事：
    /// 1. 按钮的键盘焦点被收走（焦点环、键盘 ToolTip 不会留在画面上）；
    /// 2. 隐藏后右键仍然生效（焦点停在 Root 上，PreviewKeyDown 照常触发）。
    /// 截图隐藏前 / 隐藏后，隐藏后应看不到琥珀色焦点框和按钮提示。
    /// </summary>
    public async Task RunChromeFocusHideTestAsync(string dir)
    {
        for (var i = 0; i < 40 && !_ready; i++)
        {
            await Task.Delay(250);
        }

        BringToFrontForShot();
        await Task.Delay(500);
        ShowChrome();
        await Task.Delay(300);

        // 鼠标挪开：不然控制条上有 hover 提示，也永远不会自动隐藏。
        SetCursorPos(5, 5);
        await Task.Delay(200);

        // 用 Tab 走到“下一集”：只有键盘导航到按钮才会出焦点环（AppTheme 的 FocusRing
        // 注释里就写了“只有 Tab 到达时出现”），这和用户点过按钮再按键后的状态一致。
        PrevButton.Focus();
        for (var i = 0; i < 10 && !NextButton.IsKeyboardFocused; i++)
        {
            keybd_event(0x09, 0, 0, UIntPtr.Zero); // VK_TAB
            keybd_event(0x09, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
            await Task.Delay(150);
        }

        // Tab 过程花了不到 3 秒，但别赌计时器：重新亮一次控制条，拿一个完整的隐藏周期。
        ShowChrome();
        await Task.Delay(300);
        var nextTip = NextButton.ToolTip as ToolTip;
        if (nextTip is not null)
        {
            nextTip.PlacementTarget = NextButton;
            nextTip.Placement = PlacementMode.Top;
            nextTip.IsOpen = true;
        }

        await Task.Delay(300);
        Trace.Write($"focus-hide before nextKb={NextButton.IsKeyboardFocused} " +
                    $"focus={FocusName()} chrome={_chromeVisible} tipOpen={nextTip?.IsOpen}");
        UiCapture.Save(this, Path.Combine(dir, "before-hide.png"));
        UiCapture.SaveScreen(this, Path.Combine(dir, "before-hide-screen.png"));

        await Task.Delay(4500); // 控制条 3 秒后自动隐藏
        Trace.Write($"focus-hide after nextKb={NextButton.IsKeyboardFocused} " +
                    $"focus={FocusName()} chrome={_chromeVisible} tipOpen={nextTip?.IsOpen}");
        UiCapture.Save(this, Path.Combine(dir, "after-hide.png"));
        UiCapture.SaveScreen(this, Path.Combine(dir, "after-hide-screen.png"));

        var before = _position;
        keybd_event(VK_RIGHT, 0, 0, UIntPtr.Zero);
        keybd_event(VK_RIGHT, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
        await Task.Delay(700);
        Trace.Write($"focus-hide key {before:0.0} -> {_position:0.0} " +
                    $"delta={_position - before:0.0} focus={FocusName()}");
    }

    private static string FocusName()
    {
        var element = Keyboard.FocusedElement;
        if (element is FrameworkElement { Name.Length: > 0 } named)
        {
            return named.Name;
        }

        return element?.GetType().Name ?? "null";
    }

    private async Task SendKeyTestAsync(byte key, string label)
    {
        var before = _position;
        keybd_event(key, 0, 0, UIntPtr.Zero);
        keybd_event(key, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
        await Task.Delay(700);
        Trace.Write($"key test {label} {before:0.0} -> {_position:0.0} " +
                    $"delta={_position - before:0.0}");
    }

    /// <summary>
    /// 巡检用：真实鼠标点右上角图钉。置顶要同时落在浮层和视频层上，
    /// 状态写进设置，关掉播放再开还保持。
    /// </summary>
    public async Task RunPinTestAsync(string dir)
    {
        Activate();
        await Task.Delay(300);
        ShowChrome();
        await Task.Delay(500);

        var before = _alwaysOnTop;
        ClickPinForShot();
        await Task.Delay(700);
        Trace.Write($"pin test click1 {before} -> {_alwaysOnTop} " +
                    $"saved={AppServices.Instance.Settings.AlwaysOnTop}");
        ScreenshotForShot(Path.Combine(dir, "pin-on.png"));

        ClickPinForShot();
        await Task.Delay(900);
        Trace.Write($"pin test click2 -> {_alwaysOnTop} saved={AppServices.Instance.Settings.AlwaysOnTop}");

        // 最后留成置顶，供重启后检查「上次开着，下次开播放窗还是置顶」。
        ClickPinForShot();
        await Task.Delay(900);
        Trace.Write($"pin test click3 -> {_alwaysOnTop} saved={AppServices.Instance.Settings.AlwaysOnTop}");
        ScreenshotForShot(Path.Combine(dir, "pin-on-final.png"));
    }

    private void ClickPinForShot()
    {
        var pick = PinButton.TranslatePoint(
            new Point(PinButton.ActualWidth / 2, PinButton.ActualHeight / 2), this);
        var spot = PointToScreen(pick);
        SetCursorPos((int)spot.X, (int)spot.Y);
        Click();
    }

    private void MoveCursor(double x, double y)
    {
        var point = ToScreen(x, y);
        SetCursorPos((int)point.X, (int)point.Y);
    }

    private Point ToScreen(double x, double y) => PointToScreen(new Point(x, y));

    private void Click()
    {
        mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0);
        mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0);
    }

    private const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
    private const uint MOUSEEVENTF_LEFTUP = 0x0004;

    private const int VK_LBUTTON = 0x01;

    private const byte VK_SHIFT = 0x10;
    private const byte VK_LEFT = 0x25;
    private const byte VK_RIGHT = 0x27;
    private const uint KEYEVENTF_KEYUP = 0x0002;

    [DllImport("user32.dll")]
    private static extern short GetAsyncKeyState(int key);

    [DllImport("user32.dll")]
    private static extern void keybd_event(byte key, byte scan, uint flags, UIntPtr extra);

    [DllImport("user32.dll")]
    private static extern bool SetCursorPos(int x, int y);

    [DllImport("user32.dll")]
    private static extern bool GetWindowRect(IntPtr hwnd, out RECT rect);

    [DllImport("user32.dll")]
    private static extern void mouse_event(uint flags, uint dx, uint dy, uint data, int extra);

    /// <summary>
    /// 巡检用：最小化再还原，确认浮层不会留在桌面上；顺带验证主窗口最小化时也一样。
    /// 每一步都从桌面抓图，只有 Session 2 里才有真实画面。
    /// </summary>
    public async Task RunMinimizeTestAsync(string dir)
    {
        // 1) 真点一下右上角的最小化按钮（验证它没被顶栏拖动吃掉）
        ShowChrome();
        await Task.Delay(500);
        var button = MinimizeButton.TranslatePoint(
            new Point(MinimizeButton.ActualWidth / 2, MinimizeButton.ActualHeight / 2), this);
        var target = PointToScreen(button);
        SetCursorPos((int)target.X, (int)target.Y);
        await Task.Delay(250);
        Click();
        await Task.Delay(1800);
        Trace.Write($"min test after player minimize visible={IsVisible} " + DescribeBounds());
        UiCapture.SaveDesktop(Path.Combine(dir, "desktop-min.png"));

        // 2) 从任务栏还原
        if (_surface is not null)
        {
            _surface.WindowState = WindowState.Normal;
        }

        await Task.Delay(1800);
        Trace.Write("min test after restore " + DescribeBounds());
        UiCapture.SaveDesktop(Path.Combine(dir, "desktop-restore.png"));

        // 3) 最大化铺满工作区，再还原
        ToggleMaximize();
        await Task.Delay(1200);
        Trace.Write("min test after maximize " + DescribeBounds());
        UiCapture.SaveDesktop(Path.Combine(dir, "desktop-max.png"));
        ToggleMaximize();
        await Task.Delay(1200);

        // 4) 主窗口最小化：播放窗是独立窗口，应该继续在桌面上放着，不能跟着收起
        if (_mainWindow is not null)
        {
            _mainWindow.WindowState = WindowState.Minimized;
            await Task.Delay(1800);
            Trace.Write($"min test main minimized player visible={IsVisible} " + DescribeBounds());
            UiCapture.SaveDesktop(Path.Combine(dir, "desktop-main-min.png"));
            _mainWindow.WindowState = WindowState.Normal;
            await Task.Delay(1800);
            UiCapture.SaveDesktop(Path.Combine(dir, "desktop-main-restore.png"));
        }
    }

    /// <summary>截图巡检用：片尾行为（接下一集 / 回到开头）看这一行。</summary>
    public string DescribePlaybackState() =>
        $"item={_itemId} pos={_position:0} dur={EffectiveDuration:0} eof={_eof} " +
        $"paused={_paused} playlist={_playlist.Count} visible={IsVisible}";

    /// <summary>截图巡检用：打一行几何信息，排查两个窗口没对齐。</summary>
    public string DescribeBounds()
    {
        var play = new WindowInteropHelper(this).Handle;
        var surface = _surface is null ? IntPtr.Zero : new WindowInteropHelper(_surface).Handle;
        return $"play={Left:0},{Top:0},{ActualWidth:0}x{ActualHeight:0} hwnd={play} " +
               $"surface={_surface?.Left:0},{_surface?.Top:0},{_surface?.ActualWidth:0}x{_surface?.ActualHeight:0} hwnd={surface}";
    }

    /// <summary>截图巡检用：跳到片尾前几秒，验证自动接下一集。</summary>
    public void SkipToEndForShot(double secondsBefore = 4)
    {
        if (_ipc is null || EffectiveDuration <= 0)
        {
            return;
        }

        _ipc.Command("set_property", "time-pos", Math.Max(0, EffectiveDuration - secondsBefore));
    }

    /// <summary>
    /// 截图巡检用：窗口是逐像素透明的，RenderTargetBitmap 截出来背景是空的。
    /// 垫黑只影响壳自己（视频在另一个窗口，抓不到），所以要拍真实画面时再关掉。
    /// </summary>
    public void SetShotBackground(bool black) =>
        Root.Background = black
            ? Brushes.Black
            : new SolidColorBrush(Color.FromArgb(1, 0, 0, 0));

    /// <summary>截图巡检用：打开右侧选集面板。</summary>
    public void ShowEpisodesForShot() => OnEpisodesClick(this, new RoutedEventArgs());

    /// <summary>截图巡检用：右侧面板里有多少条（原盘标题 / 剧集集数）。</summary>
    public int EpisodeCount => _playlist.Count;

    /// <summary>截图巡检用：把窗口摆成指定大小（模拟竖屏短剧的窄窗口）。</summary>
    public void SetBoundsForShot(double width, double height)
    {
        var bounds = new Rect(Left, Top, Math.Max(320, width), Math.Max(240, height));
        ApplyBounds(bounds);
        _windowedBounds = bounds;
        SyncSurface();
        UpdateSidePanelSizes();
    }

    /// <summary>截图巡检用：当前播放源的标题。</summary>
    public string CurrentTitle => _current.Title;

    /// <summary>截图巡检用：选集面板的可见性、尺寸，以及有没有压到底部控制条。</summary>
    public string DescribeEpisodesPanel()
    {
        var top = EpisodePanel.TranslatePoint(new Point(0, 0), this).Y;
        var bottom = top + EpisodePanel.ActualHeight;
        return $"{EpisodePanel.Visibility} {EpisodePanel.ActualWidth:0}x{EpisodePanel.ActualHeight:0} " +
               $"top={top:0} bottom={bottom:0} chromeTop={ChromeTop:0} " +
               $"overlap={bottom > ChromeTop} rows={EpisodeList.Items.Count}";
    }

    /// <summary>截图巡检用：控制条 / 面板 / 菜单 / 淡入计数的当前状态。</summary>
    public string DescribeChromeForShot()
    {
        var top = SubtitleStylePanel.TranslatePoint(new Point(0, 0), this).Y;
        var bottom = top + SubtitleStylePanel.ActualHeight;
        var menuOpen = _openMenu is { IsOpen: true };
        var cursor = GetCursorPos(out var p) ? $"{p.X},{p.Y}" : "?";
        return $"visible={_chromeVisible} sleeping={_chromeSleeping} target={_chromeTargetOpacity:0} " +
               $"parts={_chromeHoverParts} top={_partTargetOpacity[0]:0} " +
               $"right={_partTargetOpacity[1]:0} bottom={_partTargetOpacity[2]:0} " +
               $"opacity={Chrome.Opacity:0.00} cursorHidden={Cursor == Cursors.None} " +
               $"fadeStart={_chromeFadeStarts} " +
               $"fadeSkip={_chromeFadeSkips} " +
               $"episodes={EpisodePanel.Visibility} media={MediaInfoPanel.Visibility} " +
               $"subtitle={SubtitleStylePanel.Visibility} danmaku={DanmakuPanel.Visibility} " +
               $"menuOpen={menuOpen} panelTop={top:0} panelBottom={bottom:0} " +
               $"chromeTop={ChromeTop:0} cursor={cursor} " +
               $"chromeOver={Chrome.IsMouseOver} topOver={TopBar.IsMouseOver} " +
               $"rightOver={RightActions.IsMouseOver} panelOver={SidePanelHovered()} " +
               $"menuOver={MenuHovered()}";
    }

    /// <summary>截图巡检用：把真实鼠标挪到窗口外，模拟「人不在操作」。</summary>
    public void ParkCursorAwayForShot() => SetCursorPos(5, 5);

    /// <summary>
    /// 截图巡检用：在画面上部偏左的空白处点一下 / 连着点两下（两下间隔 120ms，
    /// 在 1 秒窗口内）。走真实 SendInput，和手点同一条 MouseUp 路径。
    /// </summary>
    public async Task ClickSurfaceBlankForShotAsync(int clicks)
    {
        MoveCursor(ActualWidth * 0.25, ActualHeight * 0.25);
        await Task.Delay(200);
        for (var i = 0; i < clicks; i++)
        {
            Click();
            await Task.Delay(120);
        }
    }

    /// <summary>截图巡检用：把真实鼠标停到控制条中间（悬停加深 + 不许隐藏）。</summary>
    public void HoverChromeForShot() => HoverCenterForShot(ChromeGlass);

    /// <summary>截图巡检用：把真实鼠标停到一级字幕样式面板中间。</summary>
    public void HoverSubtitleStylePanelForShot() => HoverCenterForShot(SubtitleStylePanel);

    /// <summary>截图巡检用：把真实鼠标停到当前打开的壳菜单中间（含二级子菜单由用户自己看）。</summary>
    public void HoverOpenMenuForShot()
    {
        if (_openMenu is { IsOpen: true } menu)
        {
            HoverCenterForShot(menu);
        }
    }

    /// <summary>
    /// 截图巡检用：再次叫一次 ShowChrome，模拟鼠标连动若干次，验证淡入被去重。
    /// 返回淡入 / 跳过计数，正常应是 start 不涨、skip 每次 +1。
    /// </summary>
    public string RepeatShowChromeForShot(int times)
    {
        for (var i = 0; i < times; i++)
        {
            ShowChrome();
        }

        return DescribeChromeForShot();
    }

    private void HoverCenterForShot(FrameworkElement element)
    {
        if (!element.IsVisible || element.ActualWidth <= 0 || element.ActualHeight <= 0)
        {
            return;
        }

        // ContextMenu 在独立 Popup 里，PointToScreen 会把窗口偏移算两次，光标会
        // 落到菜单下面；直接拿 Popup 的窗口矩形（物理像素）。
        if (element is ContextMenu &&
            PresentationSource.FromVisual(element) is HwndSource source &&
            GetWindowRect(source.Handle, out var rect))
        {
            SetCursorPos((rect.Left + rect.Right) / 2, (rect.Top + rect.Bottom) / 2);
            return;
        }

        var p = element.PointToScreen(
            new Point(element.ActualWidth / 2, element.ActualHeight / 2));
        SetCursorPos((int)Math.Round(p.X), (int)Math.Round(p.Y));
    }

    /// <summary>截图巡检用：像点选集面板那样切到第 index 集（0 起）。</summary>
    public void PickEpisodeForShot(int index)
    {
        if (index >= 0 && index < _playlist.Count)
        {
            _ = SwitchToAsync(_playlist[index].Id);
        }
    }

    /// <summary>
    /// 截图巡检用：展开「更多」里按标题前缀找到的下一级菜单（画面比例 / 定时关闭 /
    /// 音频输出…）。这些层级现在都挂在同一个菜单树上，不该再开出第二个 ContextMenu。
    /// </summary>
    public string ExpandMoreSubmenuForShot(string headerPrefix)
    {
        if (_openMenu is not { IsOpen: true } menu)
        {
            return "menu=closed";
        }

        var item = menu.Items.OfType<MenuItem>().FirstOrDefault(item =>
            item.Items.Count > 0 &&
            (item.Header as string)?.StartsWith(headerPrefix, StringComparison.Ordinal) == true);
        if (item is null)
        {
            return $"submenu={headerPrefix} missing";
        }

        item.IsSubmenuOpen = true;
        return $"submenu={headerPrefix} items={item.Items.Count} " +
               $"open={item.IsSubmenuOpen} root={ReferenceEquals(_openMenu, menu)}";
    }

    /// <summary>截图巡检用：把开着的菜单（含展开的下一级）一起收掉。</summary>
    public void CloseMenusForShot() => CloseOpenMenu();

    /// <summary>截图巡检用：打开音频菜单（菜单是独立窗口，需要单独截）。</summary>
    public ContextMenu? OpenAudioMenuForShot() => OpenAudioMenu();

    /// <summary>截图巡检用：直接打开字幕菜单（验证「语言 · 标题」文案）。</summary>
    public ContextMenu? OpenSubtitleMenuForShot() => OpenSubtitleMenu();

    /// <summary>截图巡检：打开字幕菜单并把「辅字幕」二级菜单展开。</summary>
    public ContextMenu? OpenSecondarySubtitleMenuForShot()
    {
        var menu = OpenSubtitleMenuForShot();
        var secondary = menu?.Items.OfType<MenuItem>().FirstOrDefault(
            item => string.Equals(item.Header as string, "辅字幕", StringComparison.Ordinal));
        if (secondary is null)
        {
            Trace.Write("secondarymenu: 未找到「辅字幕」项");
            return menu;
        }

        // 菜单本身也是排在这一轮输入之后才开的（见 ShowMenu），子菜单要等它开了
        // 再展开，否则父菜单一开就把 IsSubmenuOpen 复位掉。
        Dispatcher.BeginInvoke(DispatcherPriority.Background, new Action(() =>
        {
            secondary.IsSubmenuOpen = true;
            Trace.Write($"secondarymenu request items={secondary.Items.Count}");
        }));
        return menu;
    }

    /// <summary>
    /// 自检：把已展开的「辅字幕」二级菜单截图。二级菜单在 Popup 的独立
    /// 窗口里，无交互桌面会话下 BitBlt 抓桌面只能是黑的（RDP / 服务会话），
    /// 这里直接渲染 Popup 的面板内容，确认子项真的画出来了。
    /// </summary>
    public string CaptureSecondarySubmenuForShot(string dir)
    {
        var secondary = _openMenu?.Items.OfType<MenuItem>().FirstOrDefault(
            item => string.Equals(item.Header as string, "辅字幕", StringComparison.Ordinal));
        if (secondary is null)
        {
            return "secondary=null";
        }

        secondary.ApplyTemplate();
        secondary.UpdateLayout();
        if (secondary.Template.FindName("PART_Popup", secondary) is not Popup popup)
        {
            return "popup=missing";
        }

        // 没有真实鼠标悬停时，ContextMenu 的状态机会把程序化展开的子菜单关掉。
        // 走 MenuItem 自己的键盘展开路径（真实用户按方向键时也走它）再抓图。
        if (!popup.IsOpen)
        {
            typeof(MenuItem)
                .GetMethod("OpenSubmenuWithKeyboard",
                    System.Reflection.BindingFlags.Instance |
                    System.Reflection.BindingFlags.NonPublic)
                ?.Invoke(secondary, null);
            secondary.UpdateLayout();
        }

        if (popup.Child is not FrameworkElement child)
        {
            return $"child=null open={popup.IsOpen}";
        }

        if (!popup.IsOpen)
        {
            // 无交互桌面下 Popup 窗口可能拒绝打开；面板本身已经建好，
            // 手动排版一次再渲染，仍然验证模板里的子项内容。
            child.Measure(new Size(double.PositiveInfinity, double.PositiveInfinity));
            child.Arrange(new Rect(new Point(0, 0), child.DesiredSize));
        }

        child.UpdateLayout();
        var labels = secondary.Items.OfType<MenuItem>()
            .Select(item => item.Header as string)
            .ToList();
        // 有子项的项应该显示右侧箭头（Role=SubmenuHeader 触发器）。
        var arrow = secondary.Template.FindName("SubmenuArrow", secondary) as FrameworkElement;
        var shot = Path.Combine(dir, "play-secondary-popup.png");
        UiCapture.Save(child, shot);
        return $"popup open={popup.IsOpen} " +
               $"size={child.ActualWidth:0}x{child.ActualHeight:0} " +
               $"arrow={(arrow?.Visibility.ToString() ?? "missing")} " +
               $"items={labels.Count} shot={File.Exists(shot)} " +
               $"labels={string.Join(";", labels)}";
    }

    /// <summary>
    /// 自检双字幕：把第一条非当前主字幕的轨挂成辅字幕，返回结果描述。
    /// 没有第二条轨时返回 null（片源只有一条字幕，验不了）。
    /// </summary>
    public string? SelectSecondarySubtitleForShot()
    {
        var candidate = _subtitleTracks.FirstOrDefault(t => t.Id != _primarySubtitleId);
        if (candidate is null)
        {
            Trace.Write($"bilingual: only {_subtitleTracks.Count} subtitle track(s), " +
                        $"primary={_primarySubtitleId}");
            return null;
        }

        // 巡检只验界面与让位，不写进「按影片」偏好。
        SelectSecondarySubtitle(candidate.Id, record: false);
        UpdateChips();
        return $"bilingual primary={_primarySubtitleId} secondary={_secondarySubtitleId} " +
               $"tracks={_subtitleTracks.Count}";
    }

    /// <summary>
    /// 自检：让 mpv 把当前画面（含字幕渲染）截成一张图。
    /// `screenshot-to-file ... window` 才是「所见即所得」，`video` 模式不带字幕。
    /// </summary>
    public bool SaveVideoFrameWithSubsForShot(string file)
    {
        if (_ipc is null || string.IsNullOrWhiteSpace(file))
        {
            return false;
        }

        try
        {
            var folder = Path.GetDirectoryName(file);
            if (!string.IsNullOrWhiteSpace(folder))
            {
                Directory.CreateDirectory(folder);
            }

            _ipc.Command("screenshot-to-file", file.Replace('\\', '/'), "window");
            Trace.Write("frame-with-subs " + file);
            return true;
        }
        catch (Exception ex)
        {
            Trace.Write("frame-with-subs failed: " + ex.Message);
            return false;
        }
    }

    /// <summary>自检用：关掉辅字幕，确认槽位释放。</summary>
    public string ClearSecondarySubtitleForShot()
    {
        // 巡检只验界面，不把「关闭辅字幕」记成用户偏好。
        SelectSecondarySubtitle(-1, record: false);
        UpdateChips();
        return $"bilingual cleared primary={_primarySubtitleId} " +
               $"secondary={_secondarySubtitleId} danmaku={DanmakuActive}";
    }

    /// <summary>
    /// 自检「后开的赢」：辅字幕占着槽时开弹幕，辅字幕应当让位。
    /// </summary>
    public string DanmakuTakesSlotForShot()
    {
        SetDanmaku(true);
        UpdateChips();
        return $"danmaku took slot primary={_primarySubtitleId} " +
               $"secondary={_secondarySubtitleId} danmaku={DanmakuActive}";
    }

    /// <summary>
    /// 自检：把当前辅字幕那条轨切成主字幕——验证让位先于设 `sid`
    /// （mpv 会拒绝已被 `secondary-sid` 选中的轨，命令静默无效）。
    /// </summary>
    public string PromoteSecondaryForShot()
    {
        var secondary = _secondarySubtitleId;
        var index = secondary >= 0
            ? _subtitleTracks.FindIndex(t => t.Id == secondary)
            : -1;
        if (index < 0)
        {
            return $"promote skipped secondary={secondary}";
        }

        // 巡检只验让位逻辑，不写进「按影片」偏好。
        SelectSubtitle(index, record: false);
        return $"promote secondary={secondary} primary={_primarySubtitleId} " +
               $"of {_subtitleTracks.Count}";
    }

    /// <summary>截图巡检用：打开「更多」菜单。</summary>
    public ContextMenu OpenMoreMenuForShot() => OpenMoreMenu();

    /// <summary>截图巡检用：打开「画面比例」二级菜单。</summary>
    public ContextMenu OpenAspectMenuForShot() => OpenAspectMenu();

    /// <summary>截图巡检用：打开「定时关闭」二级菜单。</summary>
    public ContextMenu OpenSleepMenuForShot() => OpenSleepMenu();

    // —— 五项功能的自检入口（--play-check） ——

    /// <summary>自检用：把五项功能的状态串成一行写日志。</summary>
    public string DescribeFeatureState()
    {
        var intro = _markers.IntroEnd is { } i ? ((int)i).ToString() : "-";
        var outro = _markers.OutroStart is { } o ? ((int)o).ToString() : "-";
        var danmaku = DanmakuActive ? $"覆盖层 {_danmakuDisplay.Plan!.Events.Count} 条" : "-";
        return $"aspect={_aspect.Key()} intro={intro} outro={outro} " +
               $"sleep={SleepLabel() ?? "-"} danmaku={danmaku} " +
               $"outroPrompt={SkipOutroButton.Visibility} pos={(int)_position} " +
               $"volume={(int)Math.Round(Volume.Value)} " +
               $"video={_videoWidth}x{_videoHeight} bounds={Width:0}x{Height:0} " +
               $"buffered={_bufferedPosition:0.0}";
    }

    /// <summary>自检：把音量调到指定百分比（和滑块走同一条路径，会落盘）。</summary>
    public void SetVolumeForShot(double percent)
    {
        var value = Math.Clamp(percent, 0, 100);
        Volume.Value = value;
        _ipc?.Command("set_property", "volume", (int)Math.Round(value));
    }

    public void SetAspectForShot(string key) => SetAspect(PlayerAspectExtensions.Parse(key));

    /// <summary>自检：盘内菜单是否在显示，以及快捷键当前是否让给菜单。</summary>
    public string DescribeDiscMenu()
    {
        return $"discMenu={_discMenu} forwarding={_discMenuKeyForward} " +
               $"url={_current.Url} pos={(int)_position} chrome={_chromeVisible} " +
               $"menuActive={_discMenuActiveForShot}";
    }

    /// <summary>自检用：最近一次收到的 `disc-menu-active`（null = 还没收到）。</summary>
    private bool? _discMenuActiveForShot;

    /// <summary>
    /// 自检：模拟鼠标在画面上移动（等价于用户晃鼠标），报告控制条有没有被叫出来。
    /// 盘内菜单期间它必须是 false，否则菜单上会叠一层壳的控制条。
    /// </summary>
    public string MouseMoveForShot()
    {
        var e = new MouseEventArgs(Mouse.PrimaryDevice, 0)
        {
            RoutedEvent = Mouse.MouseMoveEvent,
            Source = this,
        };
        OnMouseMove(this, e);
        return DescribeDiscMenu();
    }

    /// <summary>
    /// 自检：先把鼠标位置塞进 WPF 的输入状态（WM_MOUSEMOVE），再抛真实的
    /// 按下 / 抬起。这样 `e.GetPosition()` 和用户手动点完全一致，
    /// 可以验证「MouseDown/Up → DiscPos → discnav」整条路。
    /// </summary>
    public async Task SynthRealClickForShot(double wx, double wy)
    {
        // 自检窗口可能被别的程序压在下面，WPF 会认为鼠标不在自己身上，
        // 连 WM_MOUSEMOVE 都不收，坐标就全错。先提到最前。
        if (!Topmost)
        {
            Topmost = true;
            Activate();
            await Task.Delay(300);
        }

        var win = new Point(ActualWidth * wx, ActualHeight * wy);
        var dpi = VisualTreeHelper.GetDpi(this);
        var hwnd = new WindowInteropHelper(this).Handle;
        int cx = (int)Math.Round(win.X * dpi.DpiScaleX);
        int cy = (int)Math.Round(win.Y * dpi.DpiScaleY);
        var lp = (IntPtr)((cy << 16) | (cx & 0xFFFF));

        PostMessage(hwnd, 0x0200 /* WM_MOUSEMOVE */, IntPtr.Zero, lp);
        await Dispatcher.Yield(DispatcherPriority.Input);
        await Task.Delay(120);

        Trace.Write($"disc synth-real want={wx:0.###},{wy:0.###} " +
                    $"client={cx},{cy} got={Mouse.GetPosition(this)}");

        var down = new MouseButtonEventArgs(Mouse.PrimaryDevice, Environment.TickCount, MouseButton.Left)
        {
            RoutedEvent = UIElement.MouseLeftButtonDownEvent,
            Source = Root,
        };
        Root.RaiseEvent(down);

        await Task.Delay(80);

        var up = new MouseButtonEventArgs(Mouse.PrimaryDevice, Environment.TickCount, MouseButton.Left)
        {
            RoutedEvent = UIElement.MouseLeftButtonUpEvent,
            Source = Root,
        };
        Root.RaiseEvent(up);
    }

    /// <summary>
    /// 自检：用真正的窗口消息点一次（WM_MOUSEMOVE → WM_LBUTTONDOWN → WM_LBUTTONUP）。
    /// 这是 WPF 自己的鼠标输入通道：命中测试、输入状态、独立窗口（Popup /
    /// 菜单）抢鼠标都会按真实规则发生，比直接 RaiseEvent 更接近用户手点。
    /// </summary>
    public async Task PostClickForShot(double wx, double wy)
    {
        // 自检窗口可能被别的程序压在下面（计划任务会话里很常见），
        // WPF 认为鼠标不在自己身上就不处理按键消息。先提到最前。
        if (!Topmost)
        {
            Topmost = true;
            Activate();
            await Task.Delay(300);
        }

        var win = new Point(ActualWidth * wx, ActualHeight * wy);
        var dpi = VisualTreeHelper.GetDpi(this);
        var hwnd = new WindowInteropHelper(this).Handle;
        int cx = (int)Math.Round(win.X * dpi.DpiScaleX);
        int cy = (int)Math.Round(win.Y * dpi.DpiScaleY);
        var lp = (IntPtr)((cy << 16) | (cx & 0xFFFF));

        Trace.Write($"disc post mouse-move client={cx},{cy}");
        PostMessage(hwnd, 0x0200 /* WM_MOUSEMOVE */, IntPtr.Zero, lp);
        await Task.Delay(160);
        PostMessage(hwnd, 0x0201 /* WM_LBUTTONDOWN */, (IntPtr)1, lp);
        await Task.Delay(90);
        PostMessage(hwnd, 0x0202 /* WM_LBUTTONUP */, IntPtr.Zero, lp);
        await Task.Delay(160);
    }

    [DllImport("user32.dll")]
    private static extern bool PostMessage(IntPtr hwnd, uint msg, IntPtr wParam, IntPtr lParam);

    /// <summary>
    /// 自检：窗口归一化坐标处到底是谁在接鼠标。盘内菜单期间应该只剩
    /// Overlay / Root，不能是控制条里的按钮（透明度 0 也能点）。
    /// </summary>
    public string HitTestForShot(double wx, double wy)
    {
        // 必须用 InputHitTest：VisualTreeHelper.HitTest 不看 IsHitTestVisible，
        // 看不出「透明控件还会不会吃掉点击」。
        var current = InputHitTest(
            new Point(ActualWidth * wx, ActualHeight * wy)) as DependencyObject;
        var chain = new List<string>();
        while (current is not null && chain.Count < 6)
        {
            var name = current is FrameworkElement fe && !string.IsNullOrEmpty(fe.Name)
                ? "#" + fe.Name
                : string.Empty;
            chain.Add(current.GetType().Name + name);
            current = VisualTreeHelper.GetParent(current);
        }

        return $"chromeHit={Chrome.IsHitTestVisible} " + string.Join(" < ", chain);
    }

    /// <summary>巡检用：改片名（验证长标题在窄窗里被省略、不压到右上角窗口按钮）。</summary>
    public void SetTitleForShot(string title) => TopTitle.Text = title;

    /// <summary>巡检用：当前片名实际渲染宽度和右列按钮左边缘，核对有没有溢出。</summary>
    public string DescribeTitleLayout()
    {
        var titleRight = TopTitle.TranslatePoint(new Point(TopTitle.ActualWidth, 0), Root).X;
        var pinLeft = PinButton.TranslatePoint(new Point(0, 0), Root).X;
        return $"title={TopTitle.Text} titleWidth={TopTitle.ActualWidth:0} " +
               $"titleRight={titleRight:0} buttonsLeft={pinLeft:0} " +
               $"overflow={titleRight > pinLeft + 0.5}";
    }

    /// <summary>自检：改窗口尺寸（验证画面比例和窗口不一致时的坐标换算）。</summary>
    public void ResizeForShot(double width, double height)
    {
        Width = width;
        Height = height;
        UpdateLayout();
        SyncSurface();
        Trace.Write($"disc winsize {ActualWidth:0}x{ActualHeight:0}");
    }

    /// <summary>
    /// 自检：按窗口归一化坐标合成一次 WPF 左键按下 / 抬起（先移动真实光标），
    /// 走和用户完全一样的 `OnSurfaceMouseDown/Up` → `DiscPos` → `discnav`。
    /// 不受屏幕窗口堆叠影响。
    /// </summary>
    public void SynthClickWinForShot(double wx, double wy)
    {
        EnsureOnScreenForShot();
        var win = new Point(ActualWidth * wx, ActualHeight * wy);
        var p = PointToScreen(win);
        SetCursorPos((int)Math.Round(p.X), (int)Math.Round(p.Y));

        Trace.Write($"disc synth win={wx:0.###},{wy:0.###} screen={p.X:0},{p.Y:0} " +
                    $"size={ActualWidth:0}x{ActualHeight:0}");
        ForwardDiscClick(win);
    }

    /// <summary>
    /// 自检：直接把「视频画面归一化坐标」的鼠标移动 / 点击交给 discnav，
    /// 绕开窗口堆叠与 WPF 事件，单独验证 libbluray 的按钮命中。
    /// </summary>
    public void DiscMouseForShot(string kind, double nx, double ny)
    {
        _ipc?.Command("discnav", kind, nx, ny);
    }

    /// <summary>自检：把一个按键交给 discnav（等价于用户按方向键 / 回车）。</summary>
    public void DiscNavForShot(string action)
    {
        _ipc?.Command("discnav", action);
        Trace.Write($"disc menu key {action}");
    }

    /// <summary>
    /// 自检：让 mpv 自己截一帧（`screenshot-to-file`）。WPF 的 RenderTargetBitmap
    /// 抓不到 mpv 的子窗口，菜单 / 视频画面只能由 mpv 截。
    /// </summary>
    public void ScreenshotForShot(string path)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        // mpv 的截图命令不认 Windows 反斜杠，也不支持 --wid 的 window 模式；
        // 用正斜杠 + video，截图由 mpv 自己从解码帧生成，不依赖桌面会话。
        _ipc?.Command("screenshot-to-file", path.Replace('\\', '/'), "video");
        Trace.Write("shot " + Path.GetFileName(path));
    }

    /// <summary>
    /// 直播截图：同时请求精确路径和 screenshot-directory，后者由调用方回收
    /// mpv 自动命名的文件。部分 mpv 构建在 --wid 下只认其中一种。
    /// </summary>
    public void CaptureLiveFrame(string path)
    {
        var dir = Path.GetDirectoryName(path)!;
        _ipc?.Command("screenshot-to-file", path.Replace('\\', '/'));
        _ipc?.Command("set_property", "screenshot-directory", dir.Replace('\\', '/'));
        _ipc?.Command("screenshot", "video");
        Trace.Write("live shot request " + Path.GetFileName(path));
    }

    /// <summary>自检用：按秒设定时关闭（菜单里是分钟）。</summary>
    public void SetSleepSecondsForShot(double seconds) => SetSleep(seconds / 60.0);

    public void SearchSubtitlesForShot() => _ = SearchSubtitlesAsync();

    public void SkipOutroForShot() => SkipOutroNow();

    /// <summary>自检用：搜索 + 下载第一条字幕，走完整条链路。</summary>
    public async Task SubtitleRoundTripForShot()
    {
        await SearchSubtitlesAsync();
        if (_subtitleResults.Count == 0)
        {
            Trace.Write("subtitles round-trip: 没有结果");
            return;
        }

        await DownloadSubtitleAsync(_subtitleResults[0]);
    }

    /// <summary>
    /// 自检用：不带网络地跑一遍弹幕解析 + ASS 生成，确认滚动 / 顶部 / 底部三种都对。
    /// 真实接口要 AppId / AppSecret，远程机器上没有。
    /// </summary>
    public void TestDanmakuForShot()
    {
        const string xml =
            "<i><d p=\"1.5,1,25,16711680,0,0,0,0\">滚动弹幕</d>" +
            "<d p=\"2,5,25,255,0,0,0,0\">顶部弹幕</d>" +
            "<d p=\"3,4,25,16777215,0,0,0,0\">底部弹幕</d></i>";

        // v2 真实接口现在只回 JSON，`p` 是 time,mode,color,uid（没有字号）。
        // 只认 XML 的解析器在这里会得到 0 条，所以两种都要覆盖。
        const string json =
            "{\"count\":3,\"comments\":[" +
            "{\"p\":\"1.5,1,16711680,abc\",\"m\":\"JSON 滚动\"}," +
            "{\"p\":\"2,5,255,abc\",\"m\":\"JSON 顶部\"}," +
            "{\"p\":\"3,4,16777215,abc\",\"m\":\"JSON 底部\"}]}";

        var fromXml = DanmakuParser.Parse(xml);
        var fromJson = DanmakuParser.Parse(json);
        var comments = fromXml.Concat(fromJson).ToList();
        var ass = DanmakuAss.Build(comments, new DanmakuSettings { AreaPercent = 100 });
        var plan = DanmakuAss.Plan(comments, new DanmakuSettings { AreaPercent = 100 });

        // 区域只管可用高度：25% 区域下字号仍是基准 50，不再被缩成 24。
        var area25 = DanmakuAss.Build(comments, new DanmakuSettings { AreaPercent = 25 });
        var bigger = DanmakuAss.Build(comments,
            new DanmakuSettings { AreaPercent = 25, FontPercent = 150 });

        // 速度改成恒定像素速度：100% 平均约 9 秒一屏，50% 更慢，200% 更快。
        var slow = DanmakuAss.BuildDetailed(comments,
            new DanmakuSettings { AreaPercent = 100, SpeedPercent = 50 });
        var fast = DanmakuAss.BuildDetailed(comments,
            new DanmakuSettings { AreaPercent = 100, SpeedPercent = 200 });
        var slowScroll = slow.Stats.Events.First(item => !item.Fixed);
        var fastScroll = fast.Stats.Events.First(item => !item.Fixed);
        var slowDuration = slowScroll.End - slowScroll.Start;
        var fastDuration = fastScroll.End - fastScroll.Start;

        // 压力样例：同一秒滚动 + 顶部 + 底部混在一起，长短句都有。
        var stress = new List<DanmakuComment>();
        for (var i = 0; i < 30; i++)
        {
            var text = i % 4 == 0
                ? $"长一点的滚动弹幕第{i}条，用来验证同轨不会追尾"
                : $"短弹幕{i}";
            stress.Add(new DanmakuComment(10 + i * 0.05, 1, 25, 16777215, text));
        }

        for (var i = 0; i < 6; i++)
        {
            stress.Add(new DanmakuComment(10 + i * 0.1, 5, 25, 255, $"顶部{i}"));
            stress.Add(new DanmakuComment(10 + i * 0.1, 4, 25, 255, $"底部{i}"));
        }

        var stress25 = DanmakuAss.BuildDetailed(stress, new DanmakuSettings { AreaPercent = 25 });
        var stressFull = DanmakuAss.BuildDetailed(stress,
            new DanmakuSettings { AreaPercent = 100 });
        var overlap25 = CountDanmakuLaneOverlaps(stress25.Stats);
        var overlapFull = CountDanmakuLaneOverlaps(stressFull.Stats);

        // 按季匹配：搜「神墓」会拿到三个作品，S02E04 不能被第一季抢走。
        // 遮天这种单作品连续编号、库里按季拆的，要按整部剧的绝对集号。
        static string Work(string title, int firstId, int count) =>
            "{\"animeTitle\":\"" + title + "\",\"episodes\":[" +
            string.Join(",", Enumerable.Range(1, count).Select(n =>
                $"{{\"episodeId\":{firstId + n},\"episodeTitle\":\"第{n}话\"}}")) +
            "]}";

        var search = "{\"animes\":[" + string.Join(",", new[]
        {
            Work("神墓", 175220000, 16),
            Work("神墓 第二季", 188470000, 27),
            Work("神墓 第三季", 195230000, 52),
        }) + "]}";
        var s1 = DanmakuMatcher.Select(search, "神墓", 1, 4, null);
        var s2 = DanmakuMatcher.Select(search, "神墓", 2, 4, 83);
        var s3 = DanmakuMatcher.Select(search, "神墓", 3, 5, null);

        // 只有别的季的作品时不能硬取：第三季的 E05 会变成第二季的 E05。
        var s3WrongSeason = DanmakuMatcher.Select(
            "{\"animes\":[" + Work("神墓 第二季", 188470000, 27) + "]}", "神墓", 3, 5, null);

        // 搜「神墓 第三季」只回来了第一季：没季号也没绝对集号，不能当第三季用。
        var seasonNameOnly = DanmakuMatcher.Select(
            "{\"animes\":[" + Work("神墓", 175220000, 16) + "]}", "神墓 第三季", 3, 5, null);

        // 结果里混进别的作品时，只认和剧名对得上的那一个。
        var mixed = "{\"animes\":[" + Work("神墓 第二季", 188470000, 27) + "," +
                    Work("遮天", 180050000, 196) + "]}";
        var mixedPool = DanmakuMatcher.Select(mixed, "遮天", 2, 5, 57);

        var zhe = "{\"animes\":[" + Work("遮天", 180050000, 196) + "]}";
        var zheS2 = DanmakuMatcher.Select(zhe, "遮天", 2, 5, 57);

        // 显示设置：类型筛选 / 关键词 / 延迟 / 不透明度 / 描边 / 字体都写进 ASS。
        var display = new DanmakuSettings
        {
            AreaPercent = 100,
            OpacityPercent = 50,
            StrokeWidth = 4,
            Font = DanmakuFont.Serif,
            DelaySeconds = 3,
            ShowTop = false,
        };
        display.BlockKeywords.Add("屏蔽");
        var displayAss = DanmakuAss.Build(new List<DanmakuComment>
        {
            new(1, 5, 25, 0xFFFFFF, "顶部"),
            new(1, 1, 25, 0xFFFFFF, "屏蔽词"),
            new(2, 1, 25, 0xFFFFFF, "留下"),
        }, display);
        var displayOk = displayAss.Contains("SimSun", StringComparison.Ordinal) &&
                        displayAss.Contains("&H7FFFFFFF", StringComparison.Ordinal) &&
                        displayAss.Contains(",1,4,0,7,", StringComparison.Ordinal) &&
                        !displayAss.Contains("顶部", StringComparison.Ordinal) &&
                        !displayAss.Contains("屏蔽词", StringComparison.Ordinal) &&
                        displayAss.Contains("留下", StringComparison.Ordinal) &&
                        displayAss.Contains("0:00:05", StringComparison.Ordinal);

        // 覆盖层排版与 ASS 调试输出必须同源：事件数一致。
        var planOk = plan.Events.Count == ass.Split("Dialogue:").Length - 1 &&
                     plan.Events.Count > 0 &&
                     plan.Events.All(e => e.Size >= 20 && e.Size <= 100);

        // 插值口径（与 macOS / Android 同测试）：夹零 / 封顶 / 倍速。
        var interpOk = DanmakuInterpolation.ElapsedMs(1000, 999.5, 1) == 0 &&
                       Math.Abs(DanmakuInterpolation.ElapsedMs(1000, 1200, 1) - 200) < 0.001 &&
                       DanmakuInterpolation.ElapsedMs(1000, 6000, 1) == 400 &&
                       Math.Abs(DanmakuInterpolation.ElapsedMs(1000, 1200, 2) - 400) < 0.001;

        // 内容矩形：4:3 窗口放 16:9 视频，上下留黑边。
        var letterRect = DanmakuRect.Content(1440, 1080, PlayerAspect.Fit, 16.0 / 9.0);
        var rectOk = Math.Abs(letterRect.Width - 1440) < 0.001 &&
                     Math.Abs(letterRect.Height - 810) < 1 &&
                     Math.Abs(letterRect.OffsetY - 135) < 1;

        var valid = fromXml.Count == 3 &&
                    fromJson.Count == 3 &&
                    ass.Contains("Dialogue:", StringComparison.Ordinal) &&
                    ass.Contains("\\move(", StringComparison.Ordinal) &&
                    ass.Contains("\\an8", StringComparison.Ordinal) &&
                    ass.Contains("\\an2", StringComparison.Ordinal) &&
                    area25.Contains("\\fs50", StringComparison.Ordinal) &&
                    bigger.Contains("\\fs75", StringComparison.Ordinal) &&
                    slowDuration > fastDuration * 3.5 &&
                    stress25.Stats.Dropped > 0 &&
                    overlap25 == 0 &&
                    overlapFull == 0 &&
                    displayOk &&
                    DanmakuMatcher.SeasonOf("神墓 第二季") == 2 &&
                    s1?.EpisodeId == 175220004 &&
                    s2?.EpisodeId == 188470004 &&
                    s3?.EpisodeId == 195230005 &&
                    s3WrongSeason is null &&
                    seasonNameOnly is null &&
                    mixedPool?.EpisodeId == 180050057 &&
                    zheS2?.EpisodeId == 180050057 &&
                    planOk &&
                    interpOk &&
                    rectOk;

        Trace.Write($"danmaku self-test xml={fromXml.Count} json={fromJson.Count} " +
                    $"valid={valid} slow={slowDuration:0.0}s fast={fastDuration:0.0}s " +
                    $"stress25={stress25.Stats.Shown}/{stress25.Stats.Dropped} " +
                    $"overlap={overlap25}/{overlapFull} " +
                    $"match=S1:{s1?.EpisodeId}/S2:{s2?.EpisodeId}/S3:{s3?.EpisodeId}" +
                    $"/abs:{zheS2?.EpisodeId}/mixed:{mixedPool?.EpisodeId}" +
                    $"/wrongSeason:{(s3WrongSeason is null ? "null" : s3WrongSeason.EpisodeId.ToString())}" +
                    $"/seasonOnly:{(seasonNameOnly is null ? "null" : seasonNameOnly.EpisodeId.ToString())}" +
                    $" plan={plan.Events.Count}");
    }

    /// <summary>
    /// 自检：同一条轨道上不能有两条弹幕同时占着。
    /// 固定弹幕之间、固定与滚动之间时间不能重叠；滚动弹幕按恒定速度，
    /// 后一条进场时前一条的尾巴必须已经进屏，全程不会追尾。
    /// </summary>
    private static int CountDanmakuLaneOverlaps(DanmakuLayoutStats stats)
    {
        var overlaps = 0;
        foreach (var lane in stats.Events.GroupBy(item => item.Lane))
        {
            var events = lane.OrderBy(item => item.Start).ToList();
            for (var i = 0; i < events.Count; i++)
            {
                for (var j = i + 1; j < events.Count; j++)
                {
                    var first = events[i];
                    var second = events[j];
                    if (second.Start >= first.End)
                    {
                        continue;
                    }

                    if (first.Fixed || second.Fixed)
                    {
                        overlaps++;
                        continue;
                    }

                    // 恒定速度下两条之间的距离不变：后一条进场时
                    // 前一条的尾巴已经进屏，就不再会重叠。
                    if (first.TextWidth > first.Velocity * (second.Start - first.Start))
                    {
                        overlaps++;
                    }
                }
            }
        }

        return overlaps;
    }

    /// <summary>截图巡检用：直接打开媒体信息面板。</summary>
    public void ShowMediaInfoForShot()
    {
        EpisodePanel.Visibility = Visibility.Collapsed;
        ChapterPanel.Visibility = Visibility.Collapsed;
        SubtitleStylePanel.Visibility = Visibility.Collapsed;
        DanmakuPanel.Visibility = Visibility.Collapsed;
        MediaInfoPanel.Visibility = Visibility.Visible;
        UpdateMediaInfoText();
    }

    /// <summary>截图巡检用：按给定值设字幕样式（scale / position / 辅字幕比例 / 辅字幕位置）。</summary>
    public void SetSubtitleStyleForShot(
        double scale, double position, double ratio, double secondaryPosition)
    {
        var settings = AppServices.Instance.Settings;
        // 新配置以嵌套 subtitleStyle 为准：Save 时 EffectiveSubtitleStyle 会用
        // 嵌套值反向覆盖散字段，只写散字段的话第二次起巡检值会被旧样式顶掉。
        var style = settings.EffectiveSubtitleStyle;
        style.Size = Math.Clamp(scale, SubtitleStyle.MinSize, SubtitleStyle.MaxSize);
        style.Position = Math.Clamp(position, 0, 100);
        style.SecondaryRatio = Math.Clamp(
            ratio, SubtitleStyle.MinSecondaryRatio, SubtitleStyle.MaxSecondaryRatio);
        style.SecondaryPosition = Math.Clamp(secondaryPosition, 0, 100);
        settings.SubtitleStyle = style;
        settings.Save();

        SyncSubtitleStylePanel();
        PushSubtitleStyle(SubtitleStyleSettings.From(settings));
        Trace.Write($"subtitle style shot {style.Size:0.###}/" +
                    $"{style.Position:0.###}/" +
                    $"{style.SecondaryRatio:0.###}/" +
                    $"{style.SecondaryPosition:0.###}");
    }

    /// <summary>截图巡检用：直接打开字幕样式面板。</summary>
    public void ShowSubtitleStyleForShot()
    {
        EpisodePanel.Visibility = Visibility.Collapsed;
        ChapterPanel.Visibility = Visibility.Collapsed;
        MediaInfoPanel.Visibility = Visibility.Collapsed;
        DanmakuPanel.Visibility = Visibility.Collapsed;
        UpdateSubtitleStylePanelSize();
        SyncSubtitleStylePanel();
        SubtitleStylePanel.Visibility = Visibility.Visible;
        ShowChrome();
    }

    /// <summary>截图巡检用：直接打开弹幕设置面板。</summary>
    public void OpenDanmakuPanelForShot() => ShowDanmakuPanel();

    /// <summary>截图巡检用：只改区域，不动面板。</summary>
    public void SetDanmakuAreaForShot(int percent) => SetDanmakuArea(percent);

    /// <summary>截图巡检用：只改字号，不动面板。</summary>
    public void SetDanmakuFontForShot(int percent) => SetDanmakuFont(percent);

    /// <summary>截图巡检用：只改速度，不动面板。</summary>
    public void SetDanmakuSpeedForShot(int percent) => SetDanmakuSpeed(percent);

    [StructLayout(LayoutKind.Sequential)]
    private struct RECT
    {
        public int Left;
        public int Top;
        public int Right;
        public int Bottom;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct MONITORINFO
    {
        public int cbSize;
        public RECT rcMonitor;
        public RECT rcWork;
        public uint dwFlags;
    }

    [DllImport("user32.dll")]
    private static extern IntPtr MonitorFromWindow(IntPtr hwnd, uint flags);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern bool GetMonitorInfo(IntPtr monitor, ref MONITORINFO info);

    [StructLayout(LayoutKind.Sequential)]
    private struct APPBARDATA
    {
        public int cbSize;
        public IntPtr hWnd;
        public uint uCallbackMessage;
        public uint uEdge;
        public RECT rc;
        public IntPtr lParam;
    }

    [DllImport("shell32.dll")]
    private static extern IntPtr SHAppBarMessage(uint message, ref APPBARDATA data);

    [DllImport("user32.dll")]
    private static extern IntPtr WindowFromPoint(POINT point);

    [DllImport("user32.dll")]
    private static extern IntPtr GetAncestor(IntPtr hwnd, uint flags);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetClassName(IntPtr hwnd, System.Text.StringBuilder name, int max);

    [DllImport("user32.dll")]
    private static extern IntPtr GetForegroundWindow();

    [DllImport("user32.dll")]
    private static extern bool SetForegroundWindow(IntPtr hwnd);

    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(IntPtr hwnd, IntPtr processId);

    [DllImport("user32.dll")]
    private static extern bool AttachThreadInput(uint attach, uint attachTo, bool attachFlag);

    [DllImport("user32.dll")]
    private static extern bool IsWindowVisible(IntPtr hwnd);

    [ComImport]
    [Guid("56FDF344-FD6D-11D0-958A-006097C9A090")]
    [ClassInterface(ClassInterfaceType.None)]
    private class TaskbarList
    {
    }

    [ComImport]
    [Guid("602D4995-B13A-429B-A66E-1935E44F4317")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface ITaskbarList2
    {
        void HrInit();
        void AddTab(IntPtr hwnd);
        void DeleteTab(IntPtr hwnd);
        void ActivateTab(IntPtr hwnd);
        void SetActiveAlt(IntPtr hwnd);
        void MarkFullscreenWindow(IntPtr hwnd, [MarshalAs(UnmanagedType.Bool)] bool fullscreen);
    }
    private sealed class MpvTrack
    {
        public MpvTrack(int id, string type, string? language, string? title, string? codec,
            int? channels, bool selected, string? externalFilename = null, bool isExternal = false)
        {
            Id = id;
            Type = type;
            Language = language;
            Title = title;
            Codec = codec;
            Channels = channels;
            Selected = selected;
            ExternalFilename = externalFilename;
            IsExternal = isExternal;
        }

        public int Id { get; }
        public string Type { get; }
        public string? Language { get; }
        public string? Title { get; }
        public string? Codec { get; }
        public int? Channels { get; }
        public bool Selected { get; }
        /// <summary>外挂字幕文件路径；弹幕 ASS 靠它识别并排除。</summary>
        public string? ExternalFilename { get; }
        /// <summary>来自外挂文件（mpv `track-list` 的 `external`）；音轨菜单据此补「外挂」。</summary>
        public bool IsExternal { get; }

        /// <summary>菜单文案：语言 / 标题 / 编码 / 声道，缺的跳掉。</summary>
        public string Describe()
        {
            var parts = new[]
                {
                    Language,
                    Title,
                    Codec is null ? null : Codec.ToUpperInvariant(),
                    Channels is > 0 ? $"{Channels}ch" : null,
                }
                .Where(part => !string.IsNullOrWhiteSpace(part));

            var text = string.Join("  ", parts);
            return string.IsNullOrWhiteSpace(text) ? $"轨道 {Id}" : text;
        }
    }

    private sealed class EpisodeRow : CardVisual
    {
        private bool _selected;
        private double _thumbWidth = 132;
        private double _thumbHeight = 74;

        public string Id { get; init; } = "";
        public string Badge { get; init; } = "";
        public string Meta { get; init; } = "";
        public string Initial { get; init; } = "";
        public string? PosterPath { get; init; }

        /// <summary>服务器标记已看（和详情页选集卡同一条口径）。</summary>
        public bool IsWatched { get; init; }

        /// <summary>「已看」角标可见性：随 IsWatched 联动。</summary>
        public Visibility WatchedVisibility =>
            IsWatched ? Visibility.Visible : Visibility.Collapsed;

        /// <summary>缩略图尺寸：窄面板时由播放窗调小。</summary>
        public double ThumbWidth => _thumbWidth;
        public double ThumbHeight => _thumbHeight;

        public void SetThumb(double width, double height)
        {
            if (Math.Abs(_thumbWidth - width) < 0.5 && Math.Abs(_thumbHeight - height) < 0.5)
            {
                return;
            }

            _thumbWidth = width;
            _thumbHeight = height;
            Raise(nameof(ThumbWidth));
            Raise(nameof(ThumbHeight));
        }

        public bool IsSelected
        {
            get => _selected;
            set
            {
                if (_selected == value)
                {
                    return;
                }

                _selected = value;
                Raise(nameof(SelectedVisibility));
            }
        }

        public Visibility SelectedVisibility =>
            _selected ? Visibility.Visible : Visibility.Collapsed;
    }

    /// <summary>
    /// 章节面板的一行：起点时间（定宽列）+ 章节标题；正在播的章用主色 14%
    /// 淡底衬 + 主色时间高亮，不画描边框（与三端章节面板高亮同一套）。
    /// </summary>
    private sealed class ChapterRow : CardVisual
    {
        private bool _selected;

        /// <summary>0 基章号（和 `set_property chapter` 的参数同一个数）；行 Tag 绑它，点行跳章用。</summary>
        public int Index { get; init; }

        /// <summary>该章起点（Format 出来的 mm:ss / h:mm:ss）。</summary>
        public string Time { get; init; } = "";

        /// <summary>行标题：章节原标题（空白裁掉）；空了退回「第 N 章」。</summary>
        public string Title { get; init; } = "";

        /// <summary>正在播的章：主色淡底衬高亮。播放位置变化时由 UpdateChapterSelection 刷。</summary>
        public bool IsSelected
        {
            get => _selected;
            set
            {
                if (_selected == value)
                {
                    return;
                }

                _selected = value;
                Raise(nameof(IsSelected));
                Raise(nameof(TimeBrush));
                Raise(nameof(SelectedVisibility));
            }
        }

        /// <summary>高亮框可见性：随 IsSelected 联动。</summary>
        public Visibility SelectedVisibility =>
            _selected ? Visibility.Visible : Visibility.Collapsed;

        /// <summary>时间列颜色：正在播的章用主色，其余淡色（深浅主题下都看得清）。</summary>
        public Brush TimeBrush =>
            _selected
                ? Application.Current.TryFindResource("AccentBrush") as Brush ?? Brushes.White
                : Application.Current.TryFindResource("FaintBrush") as Brush ?? Brushes.Gray;
    }
}
