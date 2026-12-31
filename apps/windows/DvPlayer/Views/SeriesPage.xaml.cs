using System;
using System.Collections.Generic;
using System.Collections.ObjectModel;
using System.IO;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Threading;
using DvPlayer.Controls;
using DvPlayer.Player;
using DvPlayer.Services;

namespace DvPlayer.Views;

/// <summary>
/// 剧集 / 电影详情页。
///
/// 数据来源分两种，界面完全一样：
/// - 刮削好的剧集：TV → Season → Episode，每集自带集号和时长；
/// - 没刮削的目录（Directory → Video）：从文件名里解析 SxxExx。
/// </summary>
public partial class SeriesPage : Page, ITopBarScrollAware
{
    private const double TileWidth = 296;

    /// <summary>集列表一页取多少集。飞牛 `/item/list` 基本随 page_size 线性变慢。</summary>
    private const int EpisodePageSize = 80;

    /// <summary>详情对应的条目 id；从「继续观看」进来时可能是季，加载前会上溯成整部剧。</summary>
    private string _itemId;
    private readonly int _initialSeason;
    /// <summary>上溯前的季 id：切到整部剧后用它选中用户正在看的那一季。</summary>
    private string? _parentSeasonId;
    private bool _parentResolved;
    /// <summary>首页 / 观看记录带来的那一集，进来优先选中它；匹配到后清空。</summary>
    private string? _resumeItemId;
    /// <summary>整部剧跨季连续列表；Emby 递归一次取全，其它源退回一季一页。</summary>
    private bool _crossSeason;
    private readonly ObservableCollection<EpisodeTile> _episodeTiles = new();
    private readonly HashSet<int> _episodeNumbers = new();
    private readonly HashSet<string> _episodeIds = new();
    private MediaDetailDto? _detail;

    /// <summary>媒体信息里可点的轨道卡（音频 / 字幕），自检时按真实点击路由触发。</summary>
    private readonly List<(bool IsSubtitle, int Index, Border Card)> _trackCards = new();

    /// <summary>当前集列表的原始条目（缓存、补页都靠它）。</summary>
    private List<MediaItemDto> _episodeItems = new();

    /// <summary>季列表的原始条目；缓存命中时用它重建季按钮。</summary>
    private List<MediaItemDto> _seasonItems = new();

    private List<PersonDto> _people = new();

    /// <summary>集列表属于谁（季 id，未刮削目录就是条目自己）；切季时靠它停掉补页。</summary>
    private string? _episodesParentId;

    /// <summary>这一季已加载 / 已知总集数（未知总数时是已加载数的下界，仅用于分段和停止条件）。</summary>
    private int _episodeTotal;
    /// <summary>核心是否明确给了下一集页（自定义源拿不到总数时靠它续页）。</summary>
    private bool _episodesMore;
    /// <summary>自定义源 v2 的不透明续页游标；普通源始终为 null，按数字页码翻。</summary>
    private string? _nextCursor;
    /// <summary>集列表下一个实际数字页码；游标分页也保留它，供缓存恢复和旧源回退。</summary>
    private int _episodesNextPage = 2;
    /// <summary>当前 _episodeTotal 是否是真实总数；未知时界面显示“已加载 N 集”。</summary>
    private bool _episodeTotalKnown = true;

    /// <summary>当前视口 / 续播所在的季与集号，用来同步季选择器和区间高亮。</summary>
    private int _activeSeason;
    private int _activeEpisode;

    /// <summary>点过快捷选集段：高亮跟着点的那段走（季号 0 也是有效季）；没点过跟续播点。</summary>
    private bool _rangePicked;
    private readonly List<EpisodeRangeChip> _rangeChips = new();

    /// <summary>当前选中的区间（选中段后，下方数字按钮行按它铺）；null = 还没选段。</summary>
    private EpisodeRangeChip? _selectedRange;

    /// <summary>
    /// 再点一次已选中的段把数字行收起来了：区间高亮仍停在 <see cref="_collapsedRange"/> 上，
    /// 滚动 / 点集卡不会自动把数字行铺回来；直到用户另点分段或数字按钮 / 点别的段展开。
    /// </summary>
    private EpisodeRangeChip? _collapsedRange;

    /// <summary>选中区间下方那排数字按钮的数据。</summary>
    private readonly List<EpisodeNumberButton> _rangeNumbers = new();

    /// <summary>补页和「跳段」共用：同一时间只拉一页，别两边各拉一遍。</summary>
    private readonly SemaphoreSlim _fillGate = new(1, 1);

    /// <summary>
    /// 当前选中的集：媒体信息 / 轨道偏好 / 播放按钮的目标，也是双击起播的目标。
    /// 初始 = 续播集，没有则第 1 集；单击集卡切换它（<see cref="SelectEpisode"/>），
    /// 双击才播放（<see cref="OnEpisodeClick"/>）。
    /// </summary>
    private string? _playTargetId;
    /// <summary>续播集在全剧列表里的序号（滚动 / 区间用）。</summary>
    private int _resumeNumber;
    /// <summary>续播集在本季里的集号（标题 / 播放按钮 / 跨源匹配用）。</summary>
    private int _resumeEpisode;
    private int _resumeSeason;
    /// <summary>续播集的条目 id：跨源进度按它合并；选中集不是它时不套用。</summary>
    private string? _resumeTargetId;
    /// <summary>用户已单击选中过某一集：后台补页 / 续播挑选不再抢选中。</summary>
    private bool _episodePicked;

    /// <summary>进详情后已经自动滚到续播集：只做一次。</summary>
    private bool _didAutoScrollResume;
    private string? _currentSeasonId;
    private bool _episodesAreFlat;

    /// <summary>
    /// 集列表是否加载完成：补页循环自然退出（短页 / 空页 / 失败兜底 /
    /// 本页无新条目）或「首页即全量、补页未启动」时置位。段按钮只在完成后构建，
    /// 长剧加载期间不出段按钮、段边界也不随批次变；任何整页重渲染都重置回未完成。
    /// EnsureEpisodesAsync 是完成后的补充取数，不会把标志重置回去。
    /// </summary>
    private bool _episodesLoadComplete;

    /// <summary>
    /// 等补全选集的播放窗：补页未完成时起播，窗口拿到的只是部分列表；
    /// 补页完成（<see cref="OnEpisodesLoadComplete"/>）后把全量列表补进去。
    /// </summary>
    private PlayWindow? _playlistPlayer;

    /// <summary>起播时传给播放窗的选集属于哪个加载周期（_episodesParentId）；切了季 / 条目就不再补，免得把别的列表塞进窗口。</summary>
    private string? _playlistParentId;

    /// <summary>季选择用的列表（按钮弹出菜单，不再是一排胶囊）。</summary>
    private List<SeasonChip> _seasons = new();

    /// <summary>媒体信息按条目缓存，切季回来不用重新请求。</summary>
    private readonly Dictionary<string, MediaInfoDto?> _mediaInfoCache = new();

    /// <summary>续播点（秒），按条目缓存。详情页的播放按钮上要显示它。</summary>
    private readonly Dictionary<string, long> _resumeCache = new();

    /// <summary>
    /// 顶栏底色滚动感知：hero（HeroRoot，最小 470 的大图 + 标题区）
    /// 滚过一大半才让外壳显顶栏半透明底色，滚回顶部再淡出融进大图。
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

    /// <summary>片长（秒），按条目缓存；跨源合并进度时换算位置用。</summary>
    private readonly Dictionary<string, long> _durationCache = new();

    /// <summary>详情页「资源」的原始行：剧集容器用它换源浏览，电影 / 单集放精确版本。</summary>
    private List<ItemSourceDto> _sourceRows = new();

    /// <summary>当前目标（电影 / 选中集）的精确版本行：ItemId 已是可直接播放的资源。</summary>
    private List<ItemSourceDto> _versionRows = new();
    private string? _versionTargetId;
    private ItemSourceDto? _pickedVersion;
    private readonly Dictionary<string, List<ItemSourceDto>> _versionCache = new();
    /// <summary>版本查询代次：切集后旧回包直接丢弃。</summary>
    private int _versionSeq;
    /// <summary>这次打开版本菜单是「点播放但先问」：选完直接起播。</summary>
    private bool _playAfterVersionPick;

    /// <summary>起播位置覆盖：null = 用这份资源自己的续播点，0 = 重头播。</summary>
    private long? _mergedStart;

    /// <summary>Trakt 整片进度（0–1，仅电影）：别的设备看得更多时补续播点。</summary>
    private double? _traktProgress;

    /// <summary>其它源里同一集的最大进度（0–1）：剧集跨源合并用。</summary>
    private double? _crossEpisodeProgress;

    /// <summary>跨源同集进度查询代次：切季 / 重载后在飞的旧查询直接作废。</summary>
    private int _crossEpisodeSeq;

    /// <summary>当前一轮跨源同集探测的取消源：切集 / 重载时取消，避免旧探测继续发请求。</summary>
    private CancellationTokenSource? _crossEpisodeCts;

    private MediaInfoDto? _tracks;
    private long _resumeSeconds;
    private bool _watched;
    private bool _favorite;

    private bool _mediaInfoLoading;

    /// <summary>取媒体信息期间又换了目标：结束后用这个 id 补跑一次。</summary>
    private string? _mediaInfoPending;

    /// <summary>本地实际有几季（服务器可能只刮到第一季）。</summary>
    private int _localSeasonCount;

    /// <summary>本地实际有几个文件；未刮削目录的标题写着「76集」，但可能只有 53 个。</summary>
    private int _localEpisodeCount;

    /// <param name="initialSeason">默认显示第几季（0 起，脚本截图用）。</param>
    /// <param name="resumeItemId">首页 / 观看记录带来的那一集，进来优先选中它。</param>
    public SeriesPage(string itemId, int initialSeason = 0, string? resumeItemId = null)
    {
        _itemId = itemId;
        _initialSeason = Math.Max(0, initialSeason);
        _resumeItemId = resumeItemId;
        InitializeComponent();
        // 顶栏底色滚动感知：hero 滚过一大半（阈值见
        // TopBarScrollBand.ThresholdRatio）就让外壳淡入顶栏半透明底色。
        // hero 高度取 HeroRoot 实际高度（MinHeight 470，随内容可能更高）；
        // 没布局出来时算 0，视为停在顶部、不显底色。
        _topBarBand = new TopBarScrollBand(PageScroll, () => HeroRoot.ActualHeight);
        _topBarBand.Attach();
        EpisodeScroller.ScrollChanged += OnEpisodeScroll;
        Loaded += OnLoaded;
        ThemeService.Changed += OnThemeChanged;
        PageScroll.SizeChanged += (_, _) =>
        {
            UpdateBackdropHeight();
            // 窗口改尺寸 hero 高度也会变：阈值跟着重判。
            _topBarBand.Reevaluate();
        };
        Unloaded += (_, _) => ThemeService.Changed -= OnThemeChanged;
        KeyDown += OnKeyDown;
    }

    /// <summary>hero 上现在有没有图（有的话文字用白字，浅色再补黑纱）。</summary>
    private bool _heroOnImage;
    /// <summary>当前详情图的主色，切主题时按深浅重算氛围 wash 用。</summary>
    private Color? _ambientColor;

    /// <summary>背景图代号：每次背景变更请求递增；晚到的旧代号图直接丢弃（快速连点季用）。</summary>
    private int _heroImageSeq;

    /// <summary>当前已上屏或正在加载的背景路径；派生出同一路径直接跳过（加载失败重置为 null 可重试）。</summary>
    private string? _heroImagePath;

    /// <summary>背景图交叉淡化时长（毫秒），与 macOS 详情页 0.6s 氛围 wash 同量级。</summary>
    private const int HeroFadeMs = 500;

    private void OnThemeChanged()
    {
        SetHeroInk(_heroOnImage);
        if (_ambientColor is not null)
        {
            DetailWash.Background = BuildAmbientWash(_ambientColor.Value);
        }
    }

    /// <summary>
    /// 详情图主色写进整页氛围玻璃：深色压一档、浅色衬暖白，底部不淡到透明
    /// （和 AmbientTint 的整页 wash 同一原则，别在页底露大块中性黑）。
    /// </summary>
    private static Brush BuildAmbientWash(Color c)
    {
        // 氛围光是这张图映出的主色，得看得见：只给 0.16 的 wash 在浅色底上
        // 几乎读不出色相，滚过去就是一片中性灰。顶部给足、底部也留一档，
        // 整页都有色；正文文字叠在这层之上，浅底深字仍可读。
        double high = ThemeService.IsLight ? 0.30 : 0.40;
        double low = ThemeService.IsLight ? 0.22 : 0.30;
        var brush = new LinearGradientBrush
        {
            StartPoint = new Point(0, 0),
            EndPoint = new Point(0, 1),
        };
        brush.GradientStops.Add(new GradientStop(WithAlpha(c, high), 0));
        brush.GradientStops.Add(new GradientStop(WithAlpha(c, low), 0.5));
        brush.GradientStops.Add(new GradientStop(WithAlpha(c, low * 0.85), 1));
        brush.Freeze();
        return brush;
    }

    private static Color WithAlpha(Color c, double alpha) =>
        Color.FromArgb((byte)(Math.Clamp(alpha, 0, 1) * 255), c.R, c.G, c.B);

    /// <summary>
    /// 有横版图 / 海报兜底时，hero 上的文字一律白色，压在图上才读得清；
    /// 没有图时回到主题字色（浅色下深字，深色下白字）。和 macOS 的 `heroInk` 同一套。
    /// </summary>
    private void SetHeroInk(bool onImage)
    {
        _heroOnImage = onImage;
        // 压暗层深浅两套都要：HeroScrimBrush 现在只负责把底边淡到页面底色。
        DetailInkVeil.Visibility = onImage ? Visibility.Visible : Visibility.Collapsed;

        if (onImage)
        {
            TitleText.Foreground = Brushes.White;
            OriginalTitleText.Foreground = White(0xE6);
            RatingText.Foreground = White(0xFF);
            MetaText.Foreground = White(0xE6);
            OverviewText.Foreground = White(0xEB);
            GenreText.Foreground = White(0xF2);
        }
        else
        {
            DetailClear.SetResourceReference(Border.BackgroundProperty, "SurfaceBrush");
            DetailBlur.Visibility = Visibility.Collapsed;
            // 没有图就没有同源氛围：整页玻璃层一起收掉，回到纯色底。
            DetailGlass.Visibility = Visibility.Collapsed;
            DetailWash.Visibility = Visibility.Collapsed;
            _ambientColor = null;
            TitleText.SetResourceReference(TextBlock.ForegroundProperty, "TextBrush");
            OriginalTitleText.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
            RatingText.SetResourceReference(TextBlock.ForegroundProperty, "AccentInkBrush");
            MetaText.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            OverviewText.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            GenreText.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
        }

        BuildTags();
    }

    private static SolidColorBrush White(byte alpha) =>
        new(Color.FromArgb(alpha, 0xFF, 0xFF, 0xFF));

    /// <summary>截图巡检用：往下滚一段，把集行露出来。</summary>
    public void ScrollByForShot(double offset) => PageScroll.ScrollToVerticalOffset(offset);

    /// <summary>滚动容器 / hero 高度（自检钩子用）：--scroll-burst 连拍阈值
    /// 穿越帧、按几何定位顶栏带用（白线排查）。</summary>
    public ScrollViewer ScrollForShot() => PageScroll;

    public double HeroHeightForShot() => HeroRoot.ActualHeight;

    /// <summary>截图巡检用：点「1-30 / 31-60 …」里某一段，验证会滚到那一段。</summary>
    public Task ClickRangeForShotAsync(int from) =>
        _rangeChips.FirstOrDefault(c => c.From == from) is { } chip
            ? JumpToRangeAsync(chip)
            : Task.CompletedTask;

    /// <summary>截图巡检用：点选中区间下方某个数字按钮（按本季集号）。</summary>
    public Task ClickRangeNumberForShotAsync(int episode) =>
        _rangeNumbers.FirstOrDefault(b => b.Episode == episode) is { } button
            ? ClickRangeNumberAsync(button)
            : Task.CompletedTask;

    /// <summary>截图巡检用：选中区间下方当前铺出的数字。</summary>
    public IReadOnlyList<int> RangeNumbersForShot() =>
        _rangeNumbers.Select(b => b.Episode).ToList();

    /// <summary>截图巡检用：把选集行滚到某一季某一集（跨季边界核对用）。</summary>
    public bool JumpToEpisodeForShot(int season, int episode)
    {
        var tile = _episodeTiles.FirstOrDefault(t =>
            t.SeasonNumber == season && t.EpisodeNumber == episode);
        if (tile is null)
        {
            return false;
        }

        ScrollEpisodeRowTo(tile.Number);
        return true;
    }

    /// <summary>
    /// 截图巡检用：对集卡发一次 MouseLeftButtonUp（和真实鼠标走同一条点击路由，
    /// 单击 = 选中）。集还没铺出来时返回 false，调用方可以重试。
    /// 双击起播见 <see cref="DoubleClickEpisodeForShotAsync"/>（ClickCount 只读，
    /// 模拟不了双击的第二下 down，播放段直接走双击分支调的同一个 PlayAndWaitAsync）。
    /// </summary>
    public bool ClickEpisodeForShot(int season, int episode)
    {
        var tile = _episodeTiles.FirstOrDefault(t =>
            t.SeasonNumber == season && t.EpisodeNumber == episode);
        if (tile is null)
        {
            return false;
        }

        ScrollEpisodeRowTo(tile.Number);
        EpisodeList.UpdateLayout();

        if (FindEpisodeCard(tile) is not { } card)
        {
            Trace.Write($"shot episode click failed: card not found S{season}E{episode:00}");
            return false;
        }

        card.RaiseEvent(new MouseButtonEventArgs(Mouse.PrimaryDevice, Environment.TickCount,
            MouseButton.Left)
        {
            RoutedEvent = UIElement.MouseLeftButtonUpEvent,
        });
        Trace.Write($"shot episode click S{season}E{episode:00}");
        return true;
    }

    /// <summary>
    /// 截图巡检用：模拟双击某一集——先发单击（选中），再走和双击同一个
    /// <see cref="PlayAndWaitAsync"/> 起播，播几秒自动关窗，等页面刷新完才返回。
    /// 用来验证「双击起播」和「播完回详情，选中跟刚播的那集」。
    /// </summary>
    public async Task<bool> DoubleClickEpisodeForShotAsync(
        int season, int episode, double closeAfterSeconds)
    {
        var tile = _episodeTiles.FirstOrDefault(t =>
            t.SeasonNumber == season && t.EpisodeNumber == episode);
        if (tile is null)
        {
            return false;
        }

        ScrollEpisodeRowTo(tile.Number);
        EpisodeList.UpdateLayout();
        await Task.Delay(300);

        // 双击的第一下：选中。
        if (!ClickEpisodeForShot(season, episode))
        {
            return false;
        }

        await Task.Delay(200);

        // 双击的第二下：起播（和真实双击同一条 PlayAndWaitAsync，含截图自动关窗）。
        Trace.Write($"shot episode double play S{season}E{episode:00}");
        await PlayAndWaitAsync(tile.Id, null, closeAfterSeconds).ConfigureAwait(true);
        return true;
    }

    /// <summary>按 id 找到集卡模板的根节点（挂点击处理的那一层）。</summary>
    private FrameworkElement? FindEpisodeCard(EpisodeTile tile)
    {
        var index = _episodeTiles.IndexOf(tile);
        if (index < 0)
        {
            return null;
        }

        EpisodeList.UpdateLayout();
        if (EpisodeList.ItemContainerGenerator.ContainerFromIndex(index)
                is not DependencyObject container)
        {
            return null;
        }

        return FindTaggedDescendant(container, tile.Id);
    }

    private static FrameworkElement? FindTaggedDescendant(DependencyObject root, string id)
    {
        for (var i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
        {
            var child = VisualTreeHelper.GetChild(root, i);
            if (child is FrameworkElement element && Equals(element.Tag, id))
            {
                return element;
            }

            if (FindTaggedDescendant(child, id) is { } found)
            {
                return found;
            }
        }

        return null;
    }

    /// <summary>截图巡检用：取第 N 个有 id 的演职人员（默认第一个）。</summary>
    public (string Id, string Name)? FirstPersonForShot(int index = 0)
    {
        if (CastList.ItemsSource is not List<CastCard> cards)
        {
            return null;
        }

        var withId = cards.Where(c => !string.IsNullOrEmpty(c.PersonId)).ToList();
        return index >= 0 && index < withId.Count ? (withId[index].PersonId, withId[index].Name) : null;
    }

    /// <summary>截图巡检用：点一下集行的右箭头（验证平滑滚动动画）。</summary>
    public void ScrollEpisodeRowForShot() => SmoothScroll.ScrollBy(EpisodeScroller, 640);

    /// <summary>截图巡检用：把横向行两侧的箭头强制显示（截不到鼠标悬停）。</summary>
    public void ShowRowArrowsForShot()
    {
        Button[] arrows =
        {
            EpisodeLeftButton, EpisodeRightButton,
            CastLeftButton, CastRightButton,
            MediaInfoLeftButton, MediaInfoRightButton,
        };

        foreach (var arrow in arrows)
        {
            arrow.Visibility = Visibility.Visible;
        }
    }

    /// <summary>这次集列表是加载失败，还是真的没有子项（失败时容器 id 不可播）。</summary>
    private string? _episodesError;

    /// <summary>截图巡检用：滚到底，看「链接 / 媒体信息」两块。</summary>
    public void ScrollToMediaInfoForShot() => PageScroll.ScrollToEnd();

    /// <summary>
    /// 截图巡检用：走「详情页 → 播放 → 关窗 → 回详情」这条真实路径。
    /// 和点「播放」按钮完全一样（同一个 <see cref="PlayAndWaitAsync"/>），
    /// 所以会触发 <see cref="RefreshAfterPlaybackAsync"/>。
    /// </summary>
    public async Task PlayForShotAsync(double? startSeconds, double? closeAfterSeconds)
    {
        if (string.IsNullOrEmpty(_playTargetId))
        {
            Trace.Write("series play shot skipped: 没有可播条目");
            return;
        }

        await PlayAndWaitAsync(_playTargetId, startSeconds, closeAfterSeconds)
            .ConfigureAwait(true);
        Trace.Write($"series play shot done resume={_mergedStart} target={_playTargetId}");
    }

    /// <summary>
    /// 出详情转场会把本页换亲进覆盖层继续淡出；换亲会重新触发 Loaded，
    /// 而本页数据早已就绪，置位后 OnLoaded 跳过这次多余的重载。
    /// </summary>
    internal bool SuppressReload { get; set; }

    private async void OnLoaded(object sender, RoutedEventArgs e)
    {
        if (SuppressReload)
        {
            SuppressReload = false;
            return;
        }

        UpdateBackdropHeight();
        await LoadDetailPageAsync().ConfigureAwait(true);
    }

    /// <summary>
    /// 图片区高度取视口高，不写死像素——不同分辨率 / 缩放下观感一致。
    /// 布局未完成（高 0）时退回页面高度，避免首帧只有 470。
    /// </summary>
    private void UpdateBackdropHeight()
    {
        var viewport = PageScroll.ActualHeight;
        if (double.IsNaN(viewport) || viewport <= 0)
        {
            viewport = ActualHeight;
        }
        DetailBackdrop.Height = double.IsNaN(viewport) || viewport <= 0 ? 470 : viewport;
    }

    /// <summary>
    /// 拉详情、季、集。播放回来会再走一遍（缓存已失效），
    /// <paramref name="preferredSeasonId"/> 用来保留用户正在看的那一季。
    /// </summary>
    private async Task LoadDetailPageAsync(string? preferredSeasonId = null)
    {
        // 重开 / 播放回来刷新：跨源与 Trakt 进度清掉等新数据到了再合并，
        // 还在飞的跨源同集查询也一并作废；资源行也清掉，免得拿旧条目的
        // 行去探测 / 合并。
        _traktProgress = null;
        _crossEpisodeProgress = null;
        _crossEpisodeSeq++;
        _crossEpisodeCts?.Cancel();
        _crossEpisodeCts = null;
        _sourceRows = new();

        var core = AppServices.Instance.Core;
        if (core is null)
        {
            LoadingText.Visibility = Visibility.Collapsed;
            StatusText.Text = "未连接媒体源。";
            return;
        }

        LoadingText.Visibility = Visibility.Visible;

        // 两分钟内回到同一部片：上次的结果直接用，不再等 /item/list。
        if (DetailCache.Get(_itemId) is { } cached)
        {
            // 缓存里可能是「季」（以前从记录点进来存下的）：同样要上溯。
            if (await TryResolveSeriesAsync(core, cached.Detail).ConfigureAwait(true))
            {
                await LoadDetailPageAsync(_parentSeasonId).ConfigureAwait(true);
                return;
            }

            // 入口要的是另一季，缓存里却是这一季的集：不能拿来铺，重新拉。
            if (!cached.CrossSeason &&
                preferredSeasonId is { Length: > 0 } wanted &&
                cached.SeasonId != wanted)
            {
                Trace.Write($"detail cache season mismatch id={_itemId} " +
                            $"want={wanted} have={cached.SeasonId}");
            }
            else
            {
                Trace.Write($"detail cache hit id={_itemId}");
                await ApplySnapshotAsync(cached, preferredSeasonId).ConfigureAwait(true);
                _ = LoadSourcesAsync();
                _ = LoadTraktProgressAsync();
                return;
            }
        }

        StatusText.Text = string.Empty;

        var clock = System.Diagnostics.Stopwatch.StartNew();
        var detail = await Task.Run(() => core.ItemDetail(_itemId)).ConfigureAwait(true);
        var detailMs = clock.ElapsedMilliseconds;
        if (detail.Ok)
        {
            _detail = detail.Data;
        }

        // 「继续观看」的记录只有季 id（飞牛只给 parent_guid），进到的是季详情：
        // 和搜索进剧集详情对不上（没有季切换条、不跨季合并）。上溯到整部剧，
        // 并把这一季作为默认选中项，行为就和从搜索点进来一致了。
        if (detail.Ok && await TryResolveSeriesAsync(core, detail.Data).ConfigureAwait(true))
        {
            await LoadDetailPageAsync(_parentSeasonId).ConfigureAwait(true);
            return;
        }

        // 详情一到就先铺头部：背景图、标题、按钮不用等下面那两次 /item/list。
        RenderHeader();
        _ = LoadPeopleAsync();
        _ = LoadSourcesAsync();
        _ = LoadTraktProgressAsync();

        clock.Restart();
        // 电影 / 单集 / 视频没有「子项」。Emby 对 Movie 的 ParentId 查询回 404
        // （「找不到所请求的项目」），以前这个错误被当成「选集读取失败」，
        // 顺手把播放目标清空，底部报错、播放按钮也跟着禁用了。
        ApiResult<PagedDto<MediaItemDto>>? children = null;
        if (!IsLeafKind(_detail?.Kind))
        {
            children = await Task.Run(() => core.Children(_itemId, 1, EpisodePageSize))
                .ConfigureAwait(true);
        }

        var listed = children.GetValueOrDefault();
        var hasChildren = children.HasValue;
        var kids = hasChildren && listed.Ok
            ? listed.Data?.Items ?? new List<MediaItemDto>()
            : new List<MediaItemDto>();
        _episodesError = hasChildren && !listed.Ok ? listed.Error ?? "未知错误" : null;
        var childData = hasChildren && listed.Ok ? listed.Data : null;
        var childTotal = childData?.KnownTotal ?? kids.Count;
        var childMore = childData?.More == true;

        Trace.Write($"detail id={_itemId} ok={detail.Ok} title={_detail?.Title} " +
                    $"backdrop={_detail?.BackdropPath is not null} poster={_detail?.PosterPath is not null} " +
                    $"seasons={_detail?.SeasonCount} eps={_detail?.LocalEpisodeCount} " +
                    $"children={kids.Count}/{childTotal} detailMs={detailMs} childrenMs={clock.ElapsedMilliseconds}" +
                    (detail.Ok ? "" : $" err={detail.Error}"));

        var seasons = kids.Where(SeasonPageCollector.IsSeason).ToList();
        if (seasons.Count > 0 && childData is not null &&
            (childMore || !string.IsNullOrEmpty(childData.NextCursor)))
        {
            // 季分页有自己的游标和页码，不能污染后面的跨季/单季集游标。
            var collected = await CollectSeasonPagesAsync(core, _itemId, childData).ConfigureAwait(true);
            if (!collected.Complete)
            {
                Trace.Write($"seasons incomplete id={_itemId} stop={collected.StopReason} " +
                            $"pages={collected.PageCount} seasons={collected.Seasons.Count}");
                // 不把已收集的部分季渲染成完整季表，也不写进详情缓存。
                _episodesError = "季列表未完整加载，请刷新重试";
                _localSeasonCount = 0;
                _localEpisodeCount = 0;
                _crossSeason = false;
                _seasonItems = new List<MediaItemDto>();
                _seasons = new List<SeasonChip>();
                _currentSeasonId = null;
                _episodesParentId = null;
                _nextCursor = null;
                _episodesNextPage = 2;
                UpdateSeasonPicker();
                await RenderEpisodesAsync(new List<MediaItemDto>(), 0, totalKnown: false)
                    .ConfigureAwait(true);
                return;
            }

            seasons = collected.Seasons.ToList();
        }

        // 只有收集结束（或首页明确没有下一页）才排序并选择默认季。
        seasons = seasons.OrderBy(k => k.SeasonNumber ?? 0).ToList();
        _localSeasonCount = seasons.Count;

        // 未刮削目录：子项就是每一集，文件数才是真实集数。
        if (seasons.Count == 0 && kids.Count > 0)
        {
            _localEpisodeCount = childTotal;
        }

        if (seasons.Count > 0)
        {
            // 剧集：先季，再集。刷新时回到用户正在看的那一季。
            var preferred = preferredSeasonId is not null
                ? seasons.FindIndex(s => s.Id == preferredSeasonId)
                : -1;
            var start = preferred >= 0
                ? preferred
                : Math.Min(_initialSeason, seasons.Count - 1);
            _seasonItems = seasons;

            _seasons = seasons
                .Select((s, i) => new SeasonChip(
                    s.Id,
                    string.IsNullOrWhiteSpace(s.Title) ? $"第 {s.SeasonNumber ?? i + 1} 季" : s.Title,
                    i == start,
                    s.SeasonNumber ?? i + 1))
                .ToList();

            _currentSeasonId = seasons[start].Id;
            UpdateSeasonPicker();

            // 进入也跟随初始选中季：首帧仍是剧级图（RenderHeader 已铺），
            // 初始季有自己的横版图时在这里交叉淡化过去；没有就跳过，背景不动。
            ApplyBackgroundAsync();

            // Emby 支持按季 → 集号递归列出整部剧：一屏连续铺 S1E25 → S2E1。
            // 别的源不认这组参数（仍返回季列表），检测不到单集就退回旧的一季一页。
            var all = await Task.Run(() =>
                    core.Children(_itemId, 1, EpisodePageSize, CrossSeasonQuery()))
                .ConfigureAwait(true);

            // 网络抖动时整剧查询偶尔会失败；失败一次就重试，别悄悄退回单季。
            if (!all.Ok)
            {
                Trace.Write($"cross season retry id={_itemId} err={all.Error}");
                await Task.Delay(250).ConfigureAwait(true);
                all = await Task.Run(() =>
                        core.Children(_itemId, 1, EpisodePageSize, CrossSeasonQuery()))
                    .ConfigureAwait(true);
            }

            var allItems = all.Ok
                ? all.Data?.Items ?? new List<MediaItemDto>()
                : new List<MediaItemDto>();
            var allData = all.Ok ? all.Data : null;
            var allTotal = allData?.KnownTotal ?? allItems.Count;
            var allMore = allData?.More == true;

            if (all.Ok && allItems.Any(k => k.Kind == "episode"))
            {
                Trace.Write($"cross season id={_itemId} ok={all.Ok} " +
                            $"seasons={seasons.Count} eps={allItems.Count} total={allData?.KnownTotal?.ToString() ?? "?"} " +
                            $"more={allMore} maxProgress={allItems.Select(i => i.Progress).DefaultIfEmpty(0).Max():P0}");
                _crossSeason = true;
                _episodesAreFlat = false;
                _episodesError = null;
                _episodesParentId = _itemId;
                _nextCursor = allData?.NextCursor;
                _episodesNextPage = 2;
                await RenderEpisodesAsync(allItems, allTotal, allData?.KnownTotal is not null, allMore).ConfigureAwait(true);

                if (allMore && allItems.Count > 0)
                {
                    _ = FillEpisodesAsync(_itemId, _episodesNextPage);
                }
                else
                {
                    // 首页即全量、补页未启动：加载完成。
                    OnEpisodesLoadComplete();
                }

                return;
            }

            Trace.Write($"cross season unavailable id={_itemId} ok={all.Ok} " +
                        $"err={all.Error} n={allItems.Count} " +
                        $"kinds={string.Join(',', allItems.Select(i => i.Kind).Distinct())}");
            await LoadSeasonAsync(seasons[start].Id).ConfigureAwait(true);
            return;
        }

        // 电影 / 未刮削目录 / 单集：子项直接就是可播的条目。
        _episodesAreFlat = true;
        // 这一分支也要记归属：点「1-30 / 31-60」靠它判断，漏了就会高亮变了但不滚；
        // 后台补页的循环条件也用它。缓存恢复那条路径一直是设的，所以以前只在这条路径上坏。
        _episodesParentId = _itemId;
        _nextCursor = childData?.NextCursor;
        _episodesNextPage = 2;
        await RenderEpisodesAsync(kids, childTotal, childData?.KnownTotal is not null, childMore).ConfigureAwait(true);

        if (childMore && kids.Count > 0)
        {
            _ = FillEpisodesAsync(_itemId, _episodesNextPage);
        }
        else
        {
            // 首页即全量、补页未启动：加载完成。
            OnEpisodesLoadComplete();
        }
    }

    /// <summary>
    /// 「继续观看」的记录只有季 id（飞牛只给 parent_guid），进到的是季详情；
    /// 搜索进来的是剧集详情，两者本该一致。这里把季上溯成整部剧，并把这一季
    /// 记下来当作默认选中项。只在第一次进来时做，避免来回重入。
    /// </summary>
    private async Task<bool> TryResolveSeriesAsync(MediaCore core, MediaDetailDto? detail)
    {
        if (_parentResolved)
        {
            return false;
        }

        var kind = detail?.Kind?.ToLowerInvariant();
        if (kind is not ("season" or "episode"))
        {
            // 本来就是剧 / 电影 / 目录：不用再试。
            _parentResolved = true;
            return false;
        }

        var parent = detail?.ParentId;
        if (string.IsNullOrWhiteSpace(parent) || parent == _itemId)
        {
            return false;
        }

        // 只有父级真的是剧集才切：单集的父级是季，再上溯一层才到剧。
        var parentDetail = await Task.Run(() => core.ItemDetail(parent!)).ConfigureAwait(true);
        if (!parentDetail.Ok || parentDetail.Data is not { } resolved)
        {
            // 父级临时查不到：先不置位，下次刷新还能再试。
            return false;
        }

        var parentKind = resolved.Kind?.ToLowerInvariant();
        if (parentKind is "season" && resolved.ParentId is { Length: > 0 } seriesId)
        {
            _parentResolved = true;
            _parentSeasonId = parent;
            _itemId = seriesId;
            Trace.Write($"detail up {kind} {parent} -> series {seriesId}");
            return true;
        }
        if (parentKind is "series" or "tv" or "folder")
        {
            // 季详情：上溯后选中原来那一季；单集直接挂剧时没有季。
            _parentResolved = true;
            _parentSeasonId = kind == "season" ? _itemId : null;
            _itemId = parent!;
            Trace.Write($"detail up {kind} -> {parentKind} {parent}");
            return true;
        }

        return false;
    }

    private async Task<SeasonPageCollector> CollectSeasonPagesAsync(
        MediaCore core, string parentId, PagedDto<MediaItemDto> firstPage)
    {
        var collector = new SeasonPageCollector(firstPage);
        while (collector.CanContinue)
        {
            var requestCursor = collector.NextCursor;
            var page = collector.NextPage;
            ListQuery? query = requestCursor is null ? null : new ListQuery { Cursor = requestCursor };
            try
            {
                var result = await Task.Run(() => core.Children(parentId, page, EpisodePageSize, query))
                    .ConfigureAwait(true);
                collector.AddPage(result, requestCursor);
            }
            catch (Exception ex)
            {
                Trace.Write($"seasons page error id={parentId} page={page} err={ex.Message}");
                collector.AddPage(ApiResult<PagedDto<MediaItemDto>>.Fail(ex.Message), requestCursor);
            }
        }

        return collector;
    }

    /// <summary>缓存命中：把上次的详情、演职、季、集直接铺回去。</summary>
    private async Task ApplySnapshotAsync(DetailSnapshot snapshot, string? preferredSeasonId = null)
    {
        _episodesError = null;
        _detail = snapshot.Detail;
        _localSeasonCount = snapshot.LocalSeasonCount;
        _localEpisodeCount = snapshot.LocalEpisodeCount;
        _crossSeason = snapshot.CrossSeason;
        _episodesAreFlat = snapshot.Seasons.Count == 0;

        var seasonId = snapshot.SeasonId;
        if (snapshot.Seasons.Count > 0)
        {
            // 入口带来的季优先；没有就用缓存里上次停的那一季。
            var start = preferredSeasonId is { Length: > 0 } wanted
                ? snapshot.Seasons.FindIndex(s => s.Id == wanted)
                : -1;
            if (start < 0)
            {
                start = Math.Max(0, snapshot.Seasons.FindIndex(s => s.Id == snapshot.SeasonId));
            }

            seasonId = snapshot.Seasons[start].Id;
            _currentSeasonId = seasonId;
            _seasonItems = snapshot.Seasons;
            _seasons = snapshot.Seasons
                .Select((s, i) => new SeasonChip(
                    s.Id,
                    string.IsNullOrWhiteSpace(s.Title) ? $"第 {s.SeasonNumber ?? i + 1} 季" : s.Title,
                    i == start,
                    s.SeasonNumber ?? i + 1))
                .ToList();
            UpdateSeasonPicker();
        }

        _episodesParentId = snapshot.CrossSeason ? _itemId : seasonId ?? _itemId;
        // 在 RenderEpisodesAsync 写缓存前恢复游标和实际下一页；旧快照没有这些字段时按数字页回退。
        var restoredCursor = EpisodePageCursor.Restore(
            snapshot.EpisodesNextCursor,
            snapshot.EpisodesNextPage,
            snapshot.Episodes.Count,
            EpisodePageSize);
        _nextCursor = restoredCursor.NextCursor;
        _episodesNextPage = restoredCursor.NextPage;

        RenderHeader();
        ApplyPeople(snapshot.People);
        await RenderEpisodesAsync(snapshot.Episodes, snapshot.EpisodesTotal,
            snapshot.EpisodesTotalKnown, snapshot.EpisodesMore).ConfigureAwait(true);

        // 上次可能只补到一半（用户提前离开），接着往下补。
        if (snapshot.EpisodesMore ||
            (snapshot.EpisodesTotalKnown && snapshot.Episodes.Count < snapshot.EpisodesTotal))
        {
            _ = FillEpisodesAsync(_episodesParentId ?? _itemId, _episodesNextPage);
        }
        else
        {
            // 缓存里就是全量、补页未启动：加载完成。
            OnEpisodesLoadComplete();
        }
    }

    private async Task LoadSeasonAsync(string seasonId)
    {
        var core = AppServices.Instance.Core;
        if (core is null)
        {
            return;
        }

        _currentSeasonId = seasonId;
        _crossSeason = false;
        // 背景跟着显式切季走：季有自己的横版图才换；没有季图时派生回剧级
        // 现状，与已上屏的同路径，直接跳过，背景不动 wash 也不跳。
        ApplyBackgroundAsync();
        LoadingText.Visibility = Visibility.Visible;
        await LoadEpisodesAsync(seasonId).ConfigureAwait(true);
    }

    /// <summary>
    /// 集列表先取一页铺出来，剩下的后台补。
    /// 一季七十几集时整表要等 2–3 秒，首屏只等一页。
    /// </summary>
    private async Task LoadEpisodesAsync(string parentId)
    {
        var core = AppServices.Instance.Core;
        if (core is null)
        {
            return;
        }

        _episodesParentId = parentId;
        _nextCursor = null;
        _episodesNextPage = 2;
        _activeSeason = 0;
        _activeEpisode = 0;
        _rangePicked = false;
        _collapsedRange = null;

        var clock = System.Diagnostics.Stopwatch.StartNew();
        var query = _crossSeason ? CrossSeasonQuery() : null;
        var result = await Task.Run(() => core.Children(parentId, 1, EpisodePageSize, query))
            .ConfigureAwait(true);

        // 等待期间切了季：这一页是旧季的，晚到不能再覆盖新季（也不能写进详情缓存）。
        if (_episodesParentId != parentId)
        {
            return;
        }

        var items = result.Ok
            ? result.Data?.Items ?? new List<MediaItemDto>()
            : new List<MediaItemDto>();
        _episodesError = result.Ok ? null : result.Error ?? "未知错误";
        var firstData = result.Ok ? result.Data : null;
        var total = firstData?.KnownTotal ?? items.Count;
        var totalKnown = firstData?.KnownTotal is not null;
        var more = firstData?.More == true;
        if (result.Ok)
        {
            _nextCursor = firstData?.NextCursor;
        }

        Trace.Write($"episodes first parent={parentId} ok={result.Ok} n={items.Count} " +
                    $"total={firstData?.KnownTotal?.ToString() ?? "?"} more={more} " +
                    $"cursor={_nextCursor is not null} ms={clock.ElapsedMilliseconds}");

        await RenderEpisodesAsync(items, total, totalKnown, more).ConfigureAwait(true);

        if (result.Ok && more && items.Count > 0)
        {
            _ = FillEpisodesAsync(parentId, _episodesNextPage);
        }
        else
        {
            // 首页即全量，或取数失败（错误已显示在状态行）：加载完成，
            // 段按钮按已有数据兜底出现。
            OnEpisodesLoadComplete();
        }
    }

    /// <summary>后台按页把剩下的集补进来；切了季就停。</summary>
    private async Task FillEpisodesAsync(string parentId, int page)
    {
        await _fillGate.WaitAsync().ConfigureAwait(true);
        try
        {
            for (var next = page; _episodesParentId == parentId; next++)
            {
                if (!await LoadEpisodePageAsync(parentId, next).ConfigureAwait(true))
                {
                    break;
                }
            }

            // 补页循环自然退出（短页 / 空页 / 失败 / 本页无新条目）——
            // 加载完成，段按钮 / 续播定位 / 播放窗补选集都在这里一次性收尾。
            // 中途切了季的话新季有自己的加载周期，别碰标志。
            if (_episodesParentId == parentId)
            {
                OnEpisodesLoadComplete();
            }
        }
        finally
        {
            _fillGate.Release();
        }
    }

    /// <summary>拉一页挂到列表后面；返回是否还有下一页。</summary>
    private async Task<bool> LoadEpisodePageAsync(string parentId, int page)
    {
        var core = AppServices.Instance.Core;
        if (core is null)
        {
            return false;
        }

        var baseQuery = _crossSeason ? CrossSeasonQuery() : new ListQuery();
        var requestCursor = _nextCursor;
        var query = baseQuery with { Cursor = requestCursor };
        var result = await Task.Run(() => core.Children(parentId, page, EpisodePageSize, query))
            .ConfigureAwait(true);
        var items = result.Ok
            ? result.Data?.Items ?? new List<MediaItemDto>()
            : new List<MediaItemDto>();

        if (_episodesParentId != parentId || items.Count == 0)
        {
            return false;
        }

        if (result.Ok && result.Data is { } data)
        {
            // 游标原样续传；服务器返回重复游标说明分页没有进展，
            // 可诊断地停止，别原地空转。
            if (requestCursor is not null && data.NextCursor == requestCursor)
            {
                Trace.Write($"episodes cursor stalled parent={parentId} page={page} " +
                            $"cursor={requestCursor}");
                _episodesMore = false;
                _nextCursor = null;
                return false;
            }

            _episodesNextPage = page + 1;
            if (data.KnownTotal is int knownTotal)
            {
                _episodeTotalKnown = true;
                _episodeTotal = Math.Max(_episodeTotal, knownTotal);
            }

            _episodesMore = data.More;
            _nextCursor = data.NextCursor;
        }

        var added = await AppendEpisodesAsync(items).ConfigureAwait(true);
        SaveCache();

        // 止损守卫：服务器分页不稳、重复返回同一满页时（合并去重后
        // 没有新条目），沿用 JumpToRangeAsync 的既有口径——本页没有新东西就停，
        // 别原地空转：每转一圈重建一次分段、重写一次缓存，循环永不停止。
        if (!added)
        {
            return false;
        }

        return result.Ok && result.Data?.More == true;
    }

    /// <summary>跳段时把目标段拉出来（后台补页跑着就先等它，别重复请求同一页）。</summary>
    private async Task EnsureEpisodesAsync(string parentId, int need)
    {
        await _fillGate.WaitAsync().ConfigureAwait(true);
        try
        {
            var next = _episodesNextPage;
            while (_episodesParentId == parentId && _episodeTiles.Count < need)
            {
                if (!await LoadEpisodePageAsync(parentId, next).ConfigureAwait(true))
                {
                    return;
                }

                next++;
            }
        }
        finally
        {
            _fillGate.Release();
        }
    }

    private async Task RenderEpisodesAsync(
        List<MediaItemDto> items, int total, bool totalKnown = true, bool more = false)
    {
        try
        {
            await RenderEpisodesCoreAsync(items, total, totalKnown, more).ConfigureAwait(true);
        }
        catch (Exception ex)
        {
            Trace.Write($"render episodes err {ex}");
            LoadingText.Visibility = Visibility.Collapsed;
            StatusText.Text = "读取剧集失败：" + ex.Message;
        }
    }

    private async Task RenderEpisodesCoreAsync(
        List<MediaItemDto> items, int total, bool totalKnown, bool more)
    {
        // 任何整页重渲染（首载 / 缓存命中 / 切季 / 播放回来刷新）
        // 都回到「未完成」——段按钮等补页收尾（OnEpisodesLoadComplete）再建。
        _episodesLoadComplete = false;

        // 集列表一到，剧集区的「正在读取…」就该让位给内容。
        LoadingText.Visibility = Visibility.Collapsed;
        _episodeItems = items.ToList();
        _episodeTotalKnown = totalKnown;
        _episodesMore = more;
        _episodeTotal = Math.Max(total, _episodeItems.Count);
        _episodeTiles.Clear();
        _episodeNumbers.Clear();
        _episodeIds.Clear();

        var fresh = AddEpisodeTiles(_episodeItems);
        EpisodeList.ItemsSource = _episodeTiles;
        EpisodeList.Visibility = _episodeTiles.Count > 0 ? Visibility.Visible : Visibility.Collapsed;

        // 首页 / 观看记录带来的那一集优先，哪怕进度是 0%；否则照旧找看到一半的集。
        // 阈值和 macOS 一致：≥99.5% 算看完，既不续播也不画进度条。
        EpisodeTile? resume = null;
        if (_resumeItemId is { Length: > 0 } wanted)
        {
            resume = _episodeTiles.FirstOrDefault(t => t.Id == wanted);
            if (resume is not null)
            {
                _resumeItemId = null;
            }
        }

        resume ??= _episodeTiles.FirstOrDefault(t => t.Progress is > 0.01 and < 0.995);

        // 换季 / 重渲染：自动定位重新来一次。
        _didAutoScrollResume = false;

        if (_episodeTiles.Count > 0)
        {
            // 初始选中：续播集优先，没有就第 1 集；选中的集高亮，
            // 媒体信息 / 播放按钮 / 轨道偏好都跟着它走。
            _episodePicked = false;
            var selected = resume ?? _episodeTiles[0];
            _playTargetId = selected.Id;
            MarkActiveEpisode(selected);
            // 「标记已看」钮态跟初始选中集（续播集 / 第 1 集）走。
            UpdateStateButtons();
            _resumeNumber = resume?.Number ?? 0;
            _resumeEpisode = resume?.EpisodeNumber ?? 0;
            _resumeSeason = resume?.SeasonNumber ?? 0;
            _resumeTargetId = resume?.Id;

            if (_crossSeason)
            {
                _activeSeason = _resumeSeason > 0 ? _resumeSeason : _episodeTiles[0].SeasonNumber;
                _activeEpisode = _resumeSeason == _activeSeason ? _resumeEpisode : 0;
                SetActiveSeason(_activeSeason);
            }
            else
            {
                _activeSeason = _resumeSeason;
                _activeEpisode = _resumeEpisode;
            }

            EpisodeSection.Visibility = Visibility.Visible;
            UpdateEpisodeCountText();

            // 整页渲染不建段——加载期间段按钮不出现（先把上一季 /
            // 上一次的旧段收掉，免得切季时残留），补页收尾时一次性建全量段。
            HideRangeChips();

            // 未刮削目录没有季，按钮就退化成一行静态标题。
            if (_seasons.Count == 0)
            {
                SeasonPickerText.Text = "全部剧集";
                SeasonPicker.IsEnabled = false;
                SeasonPickerChevron.Visibility = Visibility.Collapsed;
            }
            StatusText.Text = string.Empty;
            UpdatePlayButton();
            // 时长口径跟选中集：集列表到了就按选中集自己的片长刷 meta 行。
            UpdateMetaLine();
            // 续播定位（滚动）不在这儿做——延到补页收尾
            // （OnEpisodesLoadComplete）只滚一次，加载期间视口不被拽走。
            // 选中态（上面的 MarkActiveEpisode / 播放按钮 / meta 行）保持即时。
        }
        else
        {
            // 没有子项：电影或单集，直接播自己。
            SeasonPickerText.Text = "全部剧集";
            SeasonPicker.IsEnabled = false;
            _resumeNumber = 0;
            _resumeEpisode = 0;
            _resumeSeason = 0;
            _resumeTargetId = null;
            _activeSeason = 0;
            _activeEpisode = 0;
            _rangePicked = false;
            _collapsedRange = null;
            EpisodeSection.Visibility = Visibility.Collapsed;

            if (_episodesError is not null)
            {
                // 加载失败不能画成「没有内容」：容器 id 不能播，按钮禁用并说清原因。
                _playTargetId = null;
                StatusText.Text = "读取剧集失败：" + _episodesError + "（点刷新重试）";
            }
            else
            {
                _playTargetId = _itemId;
                StatusText.Text = string.Empty;
            }

            UpdatePlayButton();
            // 集列表空（电影 / 单集）：没有选中集，「标记已看」钮回条目级状态。
            UpdateStateButtons();
        }

        LinksSection.Visibility = Visibility.Visible;
        TmdbButton.Visibility = string.IsNullOrWhiteSpace(_detail?.TmdbId)
            ? Visibility.Collapsed
            : Visibility.Visible;
        ImdbButton.Visibility = string.IsNullOrWhiteSpace(_detail?.ImdbId)
            ? Visibility.Collapsed
            : Visibility.Visible;

        // 快照不等海报：集列表 / 选中集 / 状态已定，先把详情缓存写上，
        // 海报（含慢图）在后台铺，别让它们拖住缓存落盘和详情后的后台请求。
        // 集列表这次没读出来就别写缓存：缓存里只有空列表、没有错误标记，
        // 下次命中会把「加载失败」当成「没有子项」，播放按钮又会指向容器 id。
        if (_episodesError is null)
        {
            SaveCache();
        }

        _ = LoadMediaInfoAsync();

        // 集列表到了（含切季 / 播放回来重铺）：跨源同集进度按新的选中集重算。
        _ = LoadCrossEpisodeProgressAsync();

        await Task.WhenAll(fresh.Select(t => t.ApplyPosterAsync(t.PosterPath)));
    }

    /// <summary>
    /// 按「季 → 集号」排到正确位置；服务器漏集号时用没被占用的最小号码补。
    ///
    /// 不能只比集号：没刮出「季」这一层时（Emby 里 Series 直接挂 804 个 Episode），
    /// 每季的第 1 集集号都是 1，只按集号排就会变成 S1E01、S2E01、S3E01…
    /// 所以顺序键是（季号, 集号）两段，行内序号 Number 最后统一重排。
    /// </summary>
    private List<EpisodeTile> AddEpisodeTiles(List<MediaItemDto> items)
    {
        var fresh = new List<EpisodeTile>();

        foreach (var item in items)
        {
            if (!_episodeIds.Add(item.Id))
            {
                continue;
            }

            var season = item.SeasonNumber ?? CurrentSeasonNumber();
            var episode = EpisodeNumberOf(item);
            string badge;

            if (_crossSeason)
            {
                if (episode is not > 0)
                {
                    episode = _episodeTiles
                        .Where(t => t.SeasonNumber == season)
                        .Select(t => t.EpisodeNumber)
                        .DefaultIfEmpty(0)
                        .Max() + 1;
                }

                badge = season > 0 ? $"S{season}E{episode:00}" : $"E{episode:00}";
            }
            else
            {
                if (episode is not > 0)
                {
                    var candidate = 1;
                    while (_episodeNumbers.Contains(candidate))
                    {
                        candidate++;
                    }
                    episode = candidate;
                }

                _episodeNumbers.Add(episode.Value);
                badge = season > 0 ? $"S{season}E{episode:00}" : $"E{episode:00}";
            }

            var localEpisode = episode.Value;
            // 「已看」口径（两端同一条）：服务器标记（Emby / 飞牛 watched），
            // 或播放记录进度 ≥ 99.5%（和「看完不画进度条 / 不续播」同一阈值；
            // duration 缺失时核心给 progress=0，不算已看）。
            var watched = item.IsWatched == true || item.Progress >= 0.995;
            var tile = new EpisodeTile
            {
                SeasonNumber = season,
                EpisodeNumber = localEpisode,
                Id = item.Id,
                Title = EpisodeTitle(item, localEpisode),
                Badge = badge,
                Duration = FormatDuration(item.RuntimeSeconds),
                RuntimeSeconds = item.RuntimeSeconds ?? 0,
                Resolution = item.Resolution,
                PosterPath = item.PosterPath,
                Initial = Palette.InitialOf(item.Title ?? ""),
                Progress = item.Progress,
                // 进度条左右各缩进 4px，可用宽度要跟着减。
                ProgressWidth = Math.Max(0, (TileWidth - 8) * Math.Clamp(item.Progress, 0, 1)),
                // 看完的集不再画进度条：整条满格看着像一直没看完。
                ProgressVisibility = item.Progress is > 0.01 and < 0.995
                    ? Visibility.Visible
                    : Visibility.Collapsed,
                IsWatched = watched,
            };
            tile.UseGradient(tile.Id + tile.Title);

            // 插到（季, 集）该在的位置。补页时新集可能落在任何一段，
            // 只追加会把 S2 的集排到 S1 后面去。
            var index = _episodeTiles.Count;
            while (index > 0 && CompareEpisodes(_episodeTiles[index - 1], tile) > 0)
            {
                index--;
            }
            _episodeTiles.Insert(index, tile);
            fresh.Add(tile);
        }

        // 序号按插入后的真实顺序重排：跨季时它就是全剧序号。
        for (var i = 0; i < _episodeTiles.Count; i++)
        {
            _episodeTiles[i].Number = i + 1;
        }

        return fresh;
    }

    /// <summary>选集行排序键：季号在前、集号在后；没季号的目录按 0 处理。</summary>
    private static int CompareEpisodes(EpisodeTile left, EpisodeTile right)
    {
        var bySeason = left.SeasonNumber.CompareTo(right.SeasonNumber);
        return bySeason != 0 ? bySeason : left.EpisodeNumber.CompareTo(right.EpisodeNumber);
    }

    /// <summary>
    /// 后台补的一页：只加新卡片，不整表重建。
    /// 返回值 = 这一页有没有带来新集（止损守卫靠它决定还补不补）。
    /// </summary>
    private async Task<bool> AppendEpisodesAsync(List<MediaItemDto> items)
    {
        // 分批合并去重（与 tiles 同口径）：分页不稳时同一份条目可能跨页重复返回，
        // 先按 Id 过滤再合并，否则 _episodeItems 虚高（「共 N 集」偏大、多翻页）。
        // _episodeIds 取快照：AddEpisodeTiles 会把这一页的 Id 写进去，
        // 过滤只和「合并前」的状态比，不能互相干扰。
        var seen = new HashSet<string>(_episodeIds);
        var freshItems = new List<MediaItemDto>();
        EpisodeMerge.MergeById(freshItems, items, seen);

        _episodeItems.AddRange(freshItems);
        _episodeTotal = Math.Max(_episodeTotal, _episodeItems.Count);

        var fresh = AddEpisodeTiles(freshItems);
        UpdateEpisodeCountText();
        // 加载期间不重建段按钮（补页收尾时一次性建全量）；
        // 完成后的补充取数（EnsureEpisodesAsync）照旧随批重建。
        if (_episodesLoadComplete)
        {
            BuildRangeChips();
        }
        Trace.Write($"episodes append n={fresh.Count} rows={_episodeTiles.Count}/{_episodeTotal}");

        // 首页 / 记录带来的那一集可能正好落在后面这页里，找到就优先。
        EpisodeTile? resume = null;
        var foundRequested = false;
        if (_resumeItemId is { Length: > 0 } wanted)
        {
            resume = _episodeTiles.FirstOrDefault(t => t.Id == wanted);
            if (resume is not null)
            {
                _resumeItemId = null;
                foundRequested = true;
            }
        }

        // 已经有续播点（包括首页带来的 0% 集）时，补页不能把它改成别的集。
        if (resume is null && _resumeNumber <= 0)
        {
            resume = _episodeTiles.FirstOrDefault(t => t.Progress is > 0.01 and < 0.995);
        }

        // 用户已经单击选中过某一集时，晚到的续播集不再抢选中。
        if (resume is not null && !_episodePicked)
        {
            _playTargetId = resume.Id;
            _resumeTargetId = resume.Id;
            _resumeNumber = resume.Number;
            _resumeEpisode = resume.EpisodeNumber;
            _resumeSeason = resume.SeasonNumber;
            _activeSeason = resume.SeasonNumber > 0 ? resume.SeasonNumber : _activeSeason;
            _activeEpisode = resume.EpisodeNumber;
            MarkActiveEpisode(resume);
            if (_crossSeason)
            {
                SetActiveSeason(_activeSeason);
            }
            // 同上，加载期间不重建段按钮。
            if (_episodesLoadComplete)
            {
                BuildRangeChips();
            }
            // 这里只改选中态（播哪一集：播放按钮 / 高亮 / meta 行，
            // 保持即时）；滚动定位延到补页收尾（OnEpisodesLoadComplete）只滚一次，
            // 加载期间视口不被续播集拽走。
            UpdatePlayButton();
            // 续播集晚到（在后面分页里）：跨源同集进度按它重算。
            _ = LoadCrossEpisodeProgressAsync();

            // 续修：加载完后有时不滚到待播集——完成事件
            // 已经跑过、续播集才晚到（补页循环提前退出 / 完成后补充取数）——旧代码
            // 的 append 也在这里滚；滚动收敛到收尾唯一调用后，晚到的集错过那一次
            // 机会，视口停在顶部。只在已完成时补滚；加载期间仍延到收尾。
            if (_episodesLoadComplete)
            {
                // 入口点名的那一集晚到：即使已按别的续播点滚过一次，也要滚到它
                // （基线语义）。
                if (foundRequested)
                {
                    _didAutoScrollResume = false;
                }
                AutoScrollToResume();
            }
        }

        await Task.WhenAll(fresh.Select(t => t.ApplyPosterAsync(t.PosterPath)));
        return fresh.Count > 0;
    }

    // —— 快捷选集：不足 20 集不分段；够长时每季按集数动态切 3–10 段，不跨季累加 ——

    /// <summary>集数行：未知总数时只报已加载数量，不把下界画成“共 N 集”。</summary>
    private void UpdateEpisodeCountText()
    {
        if (!_episodeTotalKnown)
        {
            EpisodeCountText.Text = $"已加载 {_episodeItems.Count} 集";
            return;
        }

        EpisodeCountText.Text = _crossSeason
            ? $"共 {_episodeTotal} 集"
            : $"{_episodeTotal} 集";
    }

    /// <summary>
    /// 本季不足 20 集不铺区间；够长时按集数决定段数：约 100 集一段，
    /// 最少 3 段、最多 10 段。每个区间都用本季集号，不把上一季的集数加进来。
    /// </summary>
    private void BuildRangeChips()
    {
        _rangeChips.Clear();

        var ranges = EpisodeRanges.Build(
            _episodeTiles.Select(t => (t.SeasonNumber, t.EpisodeNumber)));

        foreach (var range in ranges)
        {
            _rangeChips.Add(new EpisodeRangeChip(
                range.Season,
                range.From,
                range.To,
                IsActiveRange(range.Season, range.From, range.To)));
        }

        // 没手动点段、也没收起：高亮段 = 当前集所在段，数字行跟 _selectedRange 走。
        var previous = _selectedRange;
        var wasCollapsed = _collapsedRange is not null;
        var target = _collapsedRange is not null || _rangeChips.Count == 0
            ? null
            : _rangePicked && previous is { } wanted
                ? _rangeChips.FirstOrDefault(c =>
                    c.SeasonNumber == wanted.SeasonNumber &&
                    c.From == wanted.From &&
                    c.To == wanted.To)
                : _rangeChips.FirstOrDefault(c => c.Active);

        var unchanged = wasCollapsed == (_collapsedRange is not null) &&
                        previous is { } old && target is { } next &&
                        old.SeasonNumber == next.SeasonNumber &&
                        old.From == next.From &&
                        old.To == next.To;

        RangeRow.Visibility = _rangeChips.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        RangeRow.ItemsSource = null;
        RangeRow.ItemsSource = _rangeChips;

        if (unchanged && target is not null)
        {
            RefreshRangeNumberActive();
        }
        else
        {
            _selectedRange = target;
            BuildRangeNumbers();
        }
    }

    /// <summary>只刷数字按钮的当前集高亮，不重建整行。</summary>
    private void RefreshRangeNumberActive()
    {
        if (_selectedRange is not { } selected)
        {
            // 手动收起 / 清掉了数字行：保留
            if (RangeNumberRow.Visibility != Visibility.Collapsed)
            {
                HideRangeNumbers();
            }
            return;
        }

        // 只有当前集落在这段（同季）才点亮它，否则都不点亮（和 BuildRangeNumbers 同口径）。
        // 点数字按钮会先把当前集同步成那一集再刷。
        var currentEpisode = _activeSeason == selected.SeasonNumber &&
                             _activeEpisode >= selected.From &&
                             _activeEpisode <= selected.To
            ? _activeEpisode
            : -1;

        var changed = false;
        for (var i = 0; i < _rangeNumbers.Count; i++)
        {
            var want = _rangeNumbers[i].Season == selected.SeasonNumber &&
                       _rangeNumbers[i].Episode == currentEpisode;
            if (_rangeNumbers[i].Active != want)
            {
                _rangeNumbers[i] = _rangeNumbers[i] with { Active = want };
                changed = true;
            }
        }

        if (!changed)
        {
            return;
        }

        RangeNumberRow.ItemsSource = null;
        RangeNumberRow.ItemsSource = _rangeNumbers;
    }

    /// <summary>按当前选中的区间重铺下方数字按钮。没选段（整季不足 20 集 / 还没选）就收起来。</summary>
    private void BuildRangeNumbers()
    {
        _rangeNumbers.Clear();

        if (_selectedRange is { } range)
        {
            // 当前集落在这段（同季）才点亮；高亮被锁在别的段时数字行没有点亮项。
            var active = _activeSeason == range.SeasonNumber &&
                         _activeEpisode >= range.From &&
                         _activeEpisode <= range.To
                ? _activeEpisode
                : 0;
            _rangeNumbers.AddRange(EpisodeRangeNumbers.Build(
                _episodeTiles.Select(t => (t.SeasonNumber, t.EpisodeNumber)),
                new EpisodeRange(range.SeasonNumber, range.From, range.To),
                active));
        }

        RangeNumberRow.Visibility = _rangeNumbers.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        RangeNumberRow.ItemsSource = null;
        RangeNumberRow.ItemsSource = _rangeNumbers;
    }

    /// <summary>收掉段按钮行：整页重渲染时先清掉旧段，完成后才重建。</summary>
    private void HideRangeChips()
    {
        _rangeChips.Clear();
        _rangePicked = false;
        _selectedRange = null;
        _collapsedRange = null;
        RangeRow.ItemsSource = null;
        RangeRow.Visibility = Visibility.Collapsed;
        HideRangeNumbers();
    }

    private void HideRangeNumbers()
    {
        _rangeNumbers.Clear();
        RangeNumberRow.ItemsSource = null;
        RangeNumberRow.Visibility = Visibility.Collapsed;
    }

    private bool IsActiveRange(int seasonNumber, int from, int to)
    {
        // 手动收起后高亮仍停在收起的那一段（数字行收着，高亮不跟着点集卡 / 滚动跑）；
        // 点段期间高亮停在点的那段；其余情况跟当前集
        // （_activeSeason / _activeEpisode，点数字按钮、滚动、点集卡都会更新它）。
        if (_collapsedRange is { } collapsed)
        {
            return seasonNumber == collapsed.SeasonNumber &&
                   collapsed.From >= from && collapsed.From <= to;
        }

        if (_rangePicked && _selectedRange is { } picked)
        {
            return seasonNumber == picked.SeasonNumber &&
                   picked.From >= from && picked.From <= to;
        }

        var season = _activeSeason > 0 ? _activeSeason : _resumeSeason;
        var episode = _activeSeason > 0 ? _activeEpisode : _resumeEpisode;
        return season == seasonNumber && episode >= from && episode <= to;
    }

    private async void OnRangeClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: EpisodeRangeChip chip })
        {
            return;
        }

        // 再点已选中的段 = 收起；再点已收起的段 = 展开（不跳走、不重置当前集）。
        if (_collapsedRange is { } collapsed && SameRange(collapsed, chip))
        {
            e.Handled = true;
            _collapsedRange = null;
            _selectedRange = _rangeChips.FirstOrDefault(c => SameRange(c, chip));
            _rangePicked = true;
            RefreshRangeSelection();
            BuildRangeNumbers();
            return;
        }

        // 再点已展开的段 = 收起数字按钮行；高亮仍停在这段（IsActiveRange 跟 _collapsedRange），
        // 直到用户另点数字按钮 / 点别的段展开，不会被滚动或点集卡悄悄铺回来。
        // 收起不改写 _activeSeason / _activeEpisode：当前集不变，后续同步比较仍按真实当前集算。
        if (_collapsedRange is null && _selectedRange is { } picked && SameRange(picked, chip))
        {
            e.Handled = true;
            _collapsedRange = chip;
            _selectedRange = null;
            RefreshRangeSelection();
            HideRangeNumbers();
            return;
        }

        e.Handled = true;
        await JumpToRangeAsync(chip).ConfigureAwait(true);
    }

    private static bool SameRange(EpisodeRangeChip a, EpisodeRangeChip b) =>
        a.SeasonNumber == b.SeasonNumber && a.From == b.From && a.To == b.To;

    /// <summary>
    /// 重刷区间行各段的选中高亮：改 Active，有变化才换 ItemsSource 重建模板（DataTrigger 重算）。
    /// </summary>
    private void RefreshRangeSelection()
    {
        var changed = false;
        foreach (var chip in _rangeChips)
        {
            var active = IsActiveRange(chip.SeasonNumber, chip.From, chip.To);
            if (chip.Active != active)
            {
                chip.Active = active;
                changed = true;
            }
        }

        if (!changed)
        {
            return;
        }

        // 只重置区间行的 DataContext 没用了：改过 Active 的 chip 对象和容器
        // 绑的是同一份数据，换回也没用；直接换 ItemsSource 重建区间行高亮。
        RangeRow.ItemsSource = null;
        RangeRow.ItemsSource = _rangeChips;
    }

    /// <summary>点数字按钮：选中那一段，滚到这一集，刷数字行高亮。</summary>
    private void OnRangeNumberClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: EpisodeNumberButton button })
        {
            return;
        }

        e.Handled = true;
        _ = ClickRangeNumberAsync(button);
    }

    private Task ClickRangeNumberAsync(EpisodeNumberButton button)
    {
        _selectedRange = _rangeChips.FirstOrDefault(c =>
            c.SeasonNumber == button.Season &&
            button.Episode >= c.From && button.Episode <= c.To);
        _activeSeason = button.Season;
        _activeEpisode = button.Episode;
        _rangePicked = true;
        _collapsedRange = null;
        RefreshRangeSelection();
        BuildRangeNumbers();
        return JumpToEpisodeNumberAsync(button.Season, button.Episode);
    }

    /// <summary>滚到这一季这一集；还没拉到的页先补出来。</summary>
    private async Task JumpToEpisodeNumberAsync(int season, int episode)
    {
        var found = await FindEpisodeTileAsync(season, episode, e => e == episode)
            .ConfigureAwait(true);
        if (found is not null)
        {
            ScrollEpisodeRowTo(found.Number);
        }
    }

    /// <summary>滚到这一季这一段的第 1 集；还没拉到的页先补出来。</summary>
    private async Task JumpToRangeAsync(EpisodeRangeChip chip)
    {
        _activeSeason = chip.SeasonNumber;
        _activeEpisode = chip.From;
        _rangePicked = true;
        _collapsedRange = null;
        _selectedRange = chip;
        BuildRangeChips();
        RefreshRangeSelection();

        var target = await FindEpisodeTileAsync(chip.SeasonNumber, chip.From,
            e => e >= chip.From).ConfigureAwait(true);
        if (target is not null)
        {
            ScrollEpisodeRowTo(target.Number);
        }
    }

    /// <summary>
    /// 在集列表里找本季满足条件的最靠前那一集；没拉到就按页补，服务器 total 偏大 /
    /// 返回重复页时 tiles 不再增长就停（别原地空转）。
    /// </summary>
    private async Task<EpisodeTile?> FindEpisodeTileAsync(
        int season, int episode, Func<int, bool> matches)
    {
        var parentId = _episodesParentId;
        if (string.IsNullOrEmpty(parentId))
        {
            return null;
        }

        EpisodeTile? target = _episodeTiles.FirstOrDefault(t =>
            t.SeasonNumber == season && matches(t.EpisodeNumber));

        while (target is null && _episodesParentId == parentId &&
               (_episodesMore || _episodeTiles.Count < _episodeTotal))
        {
            var before = _episodeTiles.Count;
            StatusText.Text = $"正在加载 S{season}E{episode:00}…";
            var need = _episodeTotalKnown
                ? Math.Min(_episodeTotal, _episodeTiles.Count + EpisodePageSize)
                : _episodeTiles.Count + EpisodePageSize;
            await EnsureEpisodesAsync(parentId, need).ConfigureAwait(true);
            if (_episodesParentId != parentId)
            {
                return null;
            }

            target = _episodeTiles.FirstOrDefault(t =>
                t.SeasonNumber == season && matches(t.EpisodeNumber));

            if (target is null && _episodeTiles.Count == before)
            {
                break;
            }
        }

        StatusText.Text = string.Empty;
        return target;
    }

    /// <summary>把选中的那一集标成 active（其余取消），集卡描边跟着选中走。</summary>
    private void MarkActiveEpisode(EpisodeTile? selected)
    {
        foreach (var tile in _episodeTiles)
        {
            tile.IsActive = selected is not null && ReferenceEquals(tile, selected);
        }
    }

    /// <summary>
    /// 进来后自动把续播集滚到选集行最左边，只做一次：
    /// 之后用户自己滚到别处，不能被补页 / 刷新拽回来。
    /// 调用点：补页收尾（<see cref="OnEpisodesLoadComplete"/>）+ 完成后晚到
    /// 续播集补滚（<see cref="AppendEpisodesAsync"/>）。
    /// </summary>
    private void AutoScrollToResume()
    {
        if (_didAutoScrollResume || _resumeNumber <= 0)
        {
            return;
        }

        // Number 是排序后的行号，补页 / 重渲染会重排：加载早期缓存的行号可能
        // 已过期（NAS 分页首批只回抽样集时，续播集的行号会偏小）。滚动时按
        // 稳定的集 id 重新定位行号，找不到才退回缓存值。
        var number = _resumeNumber;
        if (_resumeTargetId is { Length: > 0 } resumeId)
        {
            var target = _episodeTiles.FirstOrDefault(t => t.Id == resumeId);
            if (target is not null)
            {
                number = target.Number;
            }
        }

        _didAutoScrollResume = true;
        Dispatcher.InvokeAsync(() =>
        {
            ScrollEpisodeRowTo(number);
            Trace.Write($"auto scroll resume #{number} S{_resumeSeason}E{_resumeEpisode}");
        }, DispatcherPriority.Loaded);
    }

    /// <summary>
    /// 集列表加载完成（唯一收尾点）：补页循环所有正常出口
    /// （短页 / 空页 / 失败兜底 / 本页无新条目）与「首页即全量、补页未启动」
    /// 分支都到这里。段按钮在这一次性建全量，续播定位只滚一次，播放窗补选集。
    /// 完成判定以「补页循环自然退出」为事件源；count vs total 只作日志——
    /// total 不可全信（缺省退化为集数、也可能偏大）。
    /// </summary>
    private void OnEpisodesLoadComplete()
    {
        if (_episodesLoadComplete)
        {
            return;
        }

        _episodesLoadComplete = true;
        Trace.Write($"episodes load complete rows={_episodeTiles.Count}/{_episodeTotal}");
        BuildRangeChips();
        AutoScrollToResume();
        SupplyPlayerPlaylist();
    }

    /// <summary>
    /// 给播放窗补选集：补页未完成时起播，窗口拿到的只是部分列表；
    /// 加载完成后把全量列表补进去。起播后切了季 / 换了条目（加载周期变了）就不动
    /// 窗口的列表，免得把不相干的集塞进去。
    /// </summary>
    private void SupplyPlayerPlaylist()
    {
        var player = _playlistPlayer;
        var parentId = _playlistParentId;
        _playlistPlayer = null;
        _playlistParentId = null;

        if (player is not { IsAlive: true } || string.IsNullOrEmpty(parentId))
        {
            return;
        }

        if (_episodesParentId != parentId)
        {
            Trace.Write("playlist refresh skipped: 播放期间切了季 / 条目");
            return;
        }

        var playlist = BuildPlaylist();
        player.UpdatePlaylist(playlist);
        Trace.Write($"playlist refreshed from detail n={playlist.Count}");
    }

    /// <summary>把某一集滚到横向选集行的最左边。</summary>
    private void ScrollEpisodeRowTo(int number)
    {
        if (_episodeTiles.Count == 0)
        {
            return;
        }

        EpisodeList.UpdateLayout();

        var index = -1;
        for (var i = 0; i < _episodeTiles.Count; i++)
        {
            if (_episodeTiles[i].Number >= number)
            {
                index = i;
                break;
            }
        }

        if (index < 0)
        {
            index = _episodeTiles.Count - 1;
        }

        // 卡片按集号插好、宽度固定：容器还没生成时用等宽估算兜底。
        var offset = index * (TileWidth + 18);
        if (EpisodeList.ItemContainerGenerator.ContainerFromIndex(index) is FrameworkElement card)
        {
            var point = card.TransformToAncestor(EpisodeScroller).Transform(new Point(0, 0));
            offset = EpisodeScroller.HorizontalOffset + point.X;
        }

        Trace.Write($"range scroll n={number} idx={index} tiles={_episodeTiles.Count} " +
                    $"offset={offset:0} cur={EpisodeScroller.HorizontalOffset:0} " +
                    $"scrollable={EpisodeScroller.ScrollableWidth:0}");
        EpisodeScroller.ScrollToHorizontalOffset(Math.Max(0, offset));
    }

    /// <summary>把当前状态写回缓存；收藏 / 标记看过会主动 drop。</summary>
    private void SaveCache()
    {
        if (_detail is null)
        {
            return;
        }

        DetailCache.Put(_itemId, new DetailSnapshot(
            _detail,
            _people.ToList(),
            _seasonItems.ToList(),
            _currentSeasonId,
            _episodeItems.ToList(),
            _episodeTotal,
            _crossSeason,
            _localSeasonCount,
            _localEpisodeCount,
            DateTime.UtcNow,
            _episodesMore,
            _episodeTotalKnown,
            EpisodesNextCursor: _nextCursor,
            EpisodesNextPage: _episodesNextPage));
    }

    private void RenderHeader()
    {
        // 换片 / 重进页面先按无图配色画，等背景图下载完再切白字。
        SetHeroInk(false);

        var title = MediaText.Clean(_detail?.Title);

        TitleText.Text = title;
        _watched = _detail?.IsWatched ?? false;
        _favorite = _detail?.IsFavorite ?? false;
        UpdateStateButtons();

        var original = MediaText.Clean(_detail?.OriginalTitle);
        if (original != title && original != "(未命名)")
        {
            OriginalTitleText.Text = original;
            OriginalTitleText.Visibility = Visibility.Visible;
        }
        else
        {
            OriginalTitleText.Visibility = Visibility.Collapsed;
        }

        if (_detail?.Rating is > 0)
        {
            RatingText.Text = $"★ {_detail.Rating:0.0}";
            RatingText.Visibility = Visibility.Visible;
        }
        else
        {
            RatingText.Visibility = Visibility.Collapsed;
        }

        UpdateMetaLine();

        if (!string.IsNullOrWhiteSpace(_detail?.Overview))
        {
            OverviewText.Text = _detail.Overview;
            OverviewText.Visibility = Visibility.Visible;
        }
        else
        {
            OverviewText.Visibility = Visibility.Collapsed;
        }

        BuildTags();
        UpdateGenreLine();

        // 背景图走同一套鉴权下载；派生口径（选中季横版图 ?? 剧级现状）
        // 与切季、缓存重进共用，单一背景路径。
        ApplyBackgroundAsync();
    }

    /// <summary>
    /// 详情页背景派生 + 换图：背景 = 选中季 backdropPath ?? 剧级现状
    /// （见 <see cref="DetailBackground"/>）。派生结果与已上屏 / 在加载的同路径
    /// 直接跳过——不重载、不淡化、不递增代号，wash 也不跳；否则递增代号加载新图。
    /// 旧图保持到新图就绪后交叉淡化；快速连点季时晚到的旧季图由代号守卫丢弃。
    /// </summary>
    private void ApplyBackgroundAsync()
    {
        var (path, width) = DetailBackground.Resolve(_detail, _seasonItems, _currentSeasonId);
        if (string.IsNullOrWhiteSpace(path))
        {
            return;
        }

        // 同路径已上屏或正在加载：跳过。加载失败会把 _heroImagePath 重置为
        // null，下次派生同路径还能重试；在加载时再递增代号只会把在途图丢成
        // stale（进入详情时初始季跟随派生出同路径就是这形态），白绕一圈。
        if (string.Equals(path, _heroImagePath, StringComparison.Ordinal))
        {
            return;
        }

        // 新请求接管：进行中的淡化覆盖层直接丢弃，旧图（最后落定的一张）
        // 保持到新图就绪，不让两张图在覆盖层上打架。
        CancelHeroFade();
        _heroImagePath = path;
        var seq = ++_heroImageSeq;
        Trace.Write($"hero bg seq={seq} path={path}");
        _ = ApplyHeroImageAsync(path, width, seq);
    }

    /// <summary>丢弃进行中的交叉淡化覆盖层：淡到一半的图不上屏，等新一轮淡化。</summary>
    private void CancelHeroFade()
    {
        DetailNext.BeginAnimation(UIElement.OpacityProperty, null);
        DetailNext.Opacity = 0;
        DetailNext.Visibility = Visibility.Collapsed;
        DetailWashNext.BeginAnimation(UIElement.OpacityProperty, null);
        DetailWashNext.Opacity = 0;
        DetailWashNext.Visibility = Visibility.Collapsed;
    }

    private async Task ApplyHeroImageAsync(string path, int decodeWidth, int seq)
    {
        var bitmap = await PosterLoader.LoadAsync(path, decodeWidth).ConfigureAwait(true);
        if (bitmap is null)
        {
            // 加载失败：不占「当前已上屏」的位置，后面的刷新还能重试；
            // 代号已变说明更新的请求接管了，别动它的状态。
            if (_heroImageSeq == seq && string.Equals(_heroImagePath, path, StringComparison.Ordinal))
            {
                _heroImagePath = null;
            }
            return;
        }

        // 代号守卫：快速连点季时旧季的晚到图直接丢弃，画面只认最新一次请求
        // （与集列表 _episodesParentId 的晚到丢弃同一模式）。
        if (_heroImageSeq != seq)
        {
            Trace.Write($"hero bg stale seq={seq} cur={_heroImageSeq} path={path}");
            return;
        }

        // 图片区按宽度铺满、顶部对齐（AlignmentY=Top）：最上面显示全，
        // 多出来的高度从底部裁掉。清晰层和模糊层同几何，交叉淡化不错位。
        var clear = new ImageBrush(bitmap)
        {
            Stretch = Stretch.UniformToFill,
            AlignmentY = AlignmentY.Top,
        };
        var blur = new ImageBrush(bitmap)
        {
            Stretch = Stretch.UniformToFill,
            AlignmentY = AlignmentY.Top,
        };

        // 主色 wash：采样同一张图，wash 与背景永远同源。
        var tint = AmbientTint.Sample(bitmap);
        var wash = tint is { } c ? BuildAmbientWash(c) : null;
        _ambientColor = tint;

        // 首张图（没有旧图可保持）或动画关闭（自检 / 系统减少动效）：直接切换。
        if (!_heroOnImage || !PageTransitions.AnimationsEnabled)
        {
            DetailClear.Background = clear;
            DetailBlur.Background = blur;
            DetailBlur.Visibility = Visibility.Visible;
            DetailGlass.Visibility = Visibility.Visible;
            DetailWash.Background = wash;
            DetailWash.Visibility = tint is null ? Visibility.Collapsed : Visibility.Visible;
            SetHeroInk(true);
            return;
        }

        // 有旧图：旧图保持到此刻，新图铺上覆盖层整层淡入（wash 同时间轴淡化）；
        // 淡入完成落回旧层、覆盖层收起。
        DetailBlurNext.Background = blur;
        DetailClearNext.Background = clear;
        DetailNext.Opacity = 0;
        DetailNext.Visibility = Visibility.Visible;

        if (wash is not null)
        {
            DetailWashNext.Background = wash;
            DetailWashNext.Opacity = 0;
            DetailWashNext.Visibility = Visibility.Visible;
        }

        var duration = TimeSpan.FromMilliseconds(HeroFadeMs);
        var fade = new DoubleAnimation(0, 1, duration)
        {
            EasingFunction = PageTransitions.CreateEase(),
        };
        fade.Completed += (_, _) => SettleHeroFade(seq, clear, blur, wash);
        DetailNext.BeginAnimation(UIElement.OpacityProperty, fade);

        if (wash is not null)
        {
            DetailWashNext.BeginAnimation(UIElement.OpacityProperty,
                new DoubleAnimation(0, 1, duration) { EasingFunction = PageTransitions.CreateEase() });
        }
    }

    /// <summary>
    /// 交叉淡化完成：新图 / 新 wash 落回旧层，覆盖层收起。
    /// 代号已变（更新的请求接管）就什么都不做——由新请求自己的淡化收尾。
    /// </summary>
    private void SettleHeroFade(int seq, ImageBrush clear, ImageBrush blur, Brush? wash)
    {
        if (_heroImageSeq != seq)
        {
            return;
        }

        DetailClear.Background = clear;
        DetailBlur.Background = blur;
        DetailNext.BeginAnimation(UIElement.OpacityProperty, null);
        DetailNext.Opacity = 0;
        DetailNext.Visibility = Visibility.Collapsed;

        DetailWash.Background = wash;
        DetailWash.Visibility = wash is null ? Visibility.Collapsed : Visibility.Visible;
        DetailWashNext.BeginAnimation(UIElement.OpacityProperty, null);
        DetailWashNext.Opacity = 0;
        DetailWashNext.Visibility = Visibility.Collapsed;

        Trace.Write($"hero bg settled seq={seq}");
    }

    /// <summary>标题下的 meta 行重画；时长跟着选中集走，切集后要重写。</summary>
    private void UpdateMetaLine()
    {
        MetaText.Text = BuildMeta();
        MetaText.Visibility = string.IsNullOrEmpty(MetaText.Text)
            ? Visibility.Collapsed
            : Visibility.Visible;
    }

    private string BuildMeta()
    {
        var parts = new List<string>();

        // 剧集用选中集自己的片长（children 里每集都带），电影用详情片长。
        // 系列级时长和单集时长可能差很多（短剧、特辑），口径和播放器统一。
        long? seconds = _detail?.RuntimeSeconds;
        if (_episodeTiles.Count > 0 && _playTargetId is { } selectedId &&
            _episodeTiles.FirstOrDefault(t => t.Id == selectedId)
                is { RuntimeSeconds: > 0 } selected)
        {
            seconds = selected.RuntimeSeconds;
        }

        if (seconds is > 0)
        {
            parts.Add(FormatRuntime(seconds.Value));
        }

        if (_detail?.ReleaseDate is { Length: >= 4 } date)
        {
            parts.Add(date);
        }

        parts.Add(_detail?.Kind == "series" ? "剧集" : "电影");

        // 只报本地有的季：显示 10 季却只能点开 1 季会让人以为数据丢了。
        var seasons = _localSeasonCount > 0 ? _localSeasonCount : _detail?.LocalSeasonCount ?? 0;
        if (seasons > 1)
        {
            parts.Add($"{seasons} 季");
        }

        var episodes = _localEpisodeCount is > 0
            ? _localEpisodeCount
            : _detail?.LocalEpisodeCount ?? _detail?.EpisodeCount;
        if (episodes is > 0)
        {
            parts.Add($"{episodes} 集");
        }

        if (_detail?.Status is { Length: > 0 } status && status != "1")
        {
            parts.Add(status == "Returning Series" ? "连载中" : "已完结");
        }

        return string.Join("  ·  ", parts);
    }

    /// <summary>
    /// genre 行：点分隔、TMDB 英文名映射中文（和库页风格 chips 共用
    /// <see cref="LibrariesPage.GenreLabel"/>）；源没给 genres 时整行收起，
    /// 不留空行 / 占位。前景色不在这里管：由 SetHeroInk 按有无背景图统一
    /// 上墨（图上白字 / 页底弱化色），技术徽标同一套。
    /// </summary>
    private void UpdateGenreLine()
    {
        var genres = _detail?.Genres;
        if (genres is { Length: > 0 })
        {
            GenreText.Text = string.Join(" · ", genres.Select(LibrariesPage.GenreLabel));
            GenreText.Visibility = Visibility.Visible;
        }
        else
        {
            GenreText.Text = null;
            GenreText.Visibility = Visibility.Collapsed;
        }
    }

    private void BuildTags()
    {
        var tags = new List<string>();

        if (!string.IsNullOrWhiteSpace(DisplayResolution.Readable(_detail?.Resolution)))
        {
            tags.Add(DisplayResolution.Readable(_detail?.Resolution)!);
        }

        if (!string.IsNullOrWhiteSpace(_detail?.ColorRange))
        {
            tags.Add(_detail.ColorRange!);
        }

        if (!string.IsNullOrWhiteSpace(_detail?.AudioType))
        {
            tags.Add(_detail.AudioType!);
        }

        TagBar.Children.Clear();
        foreach (var tag in tags)
        {
            var text = new TextBlock { Text = tag, FontSize = 11.5 };
            if (_heroOnImage)
            {
                text.Foreground = White(0xF2);
            }
            else
            {
                text.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            }

            var border = new Border
            {
                CornerRadius = new CornerRadius(6),
                Padding = new Thickness(8, 3, 8, 3),
                Margin = new Thickness(0, 0, 6, 0),
                Child = text,
            };
            if (_heroOnImage)
            {
                // 压在图上的标签用白 20% 底，和 macOS 的 Chip 一样。
                border.Background = White(0x33);
            }
            else
            {
                border.SetResourceReference(Border.BackgroundProperty, "ChipBrush");
            }

            TagBar.Children.Add(border);
        }

        TagBar.Visibility = tags.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
    }

    /// <summary>
    /// 续播点取「当前这份精确资源自己的进度」与跨源 / Trakt 进度里较长的那条
    /// （与 macOS DetailPage.applyMergedResume 同语义）：
    /// - 电影 / 单视频：其它资源卡的进度、Trakt 整片进度里取最大；
    /// - 剧集：只比「同一集」——别的源里同季同集号的进度（整剧进度是最近
    ///   一集的比例，直接比会跳错），且只在选中的就是续播集时套用
    ///   （<see cref="_resumeTargetId"/>，与 macOS 同语义）。
    /// 只在另一条明显更大（&gt;1%）时覆盖；≥99.5% 视为看完，从头播。
    /// 换到别的源播放时片长可能略有出入，用当前源的时长换算秒数。
    /// </summary>
    private void ApplyMergedResume()
    {
        var id = PlayItemId;
        var ownSeconds = id is not null && _resumeCache.TryGetValue(id, out var cached) ? cached : 0;
        var duration = id is not null && _durationCache.TryGetValue(id, out var cachedDuration)
            ? cachedDuration
            : 0;
        var kind = _detail?.Kind?.ToLowerInvariant() ?? "";
        var isMovie = kind is "movie" or "video";
        var isSeries = kind is "series" or "tv" or "season" or "folder";

        // 飞牛的播放源不给片长（duration=0）：电影退到详情，剧集退到选中集自己的片长。
        if (duration <= 0 && isSeries)
        {
            duration = _episodeTiles.FirstOrDefault(t => t.Id == _playTargetId)
                ?.RuntimeSeconds ?? 0;
        }
        if (duration <= 0)
        {
            duration = _detail?.RuntimeSeconds ?? 0;
        }

        // 记录停在片尾 = 已看完：这一次从 0 起，别让 mpv 一加载就 EOF。
        if (ownSeconds >= 5 && duration > 0 && (double)ownSeconds / duration >= 0.995)
        {
            _mergedStart = 0;
            _resumeSeconds = 0;
            return;
        }

        var best = 0d;
        if (isMovie)
        {
            // 同一部片在其它源 / Trakt 上看得更多。
            best = Math.Max(_sourceRows.Count > 0 ? _sourceRows.Max(row => row.Progress) : 0,
                _traktProgress ?? 0);
        }
        else if (isSeries && _playTargetId == _resumeTargetId)
        {
            // 剧集只比「同一集」，且选中的就是续播集才套用跨源位置。
            best = _crossEpisodeProgress ?? 0;
        }

        var (mergedStart, resumeSeconds) = ResumeMerge.Resolve(ownSeconds, duration, best);
        _mergedStart = mergedStart;
        _resumeSeconds = resumeSeconds;

        // 有跨源 / Trakt 进度参与时才记日志：核对合并结果用。
        if (duration > 0 && best > 0)
        {
            var own = (double)ownSeconds / duration;
            Trace.Write(mergedStart is { } seconds && seconds > 0
                ? $"resume merge best={best:P0} -> {seconds}s（本源 {own:P0}）"
                : best >= ResumeMerge.FinishedProgress
                    ? $"resume merge best={best:P0} 已看完，从头播"
                    : $"resume merge 用本源 {ownSeconds}s（本源 {own:P0}，其它 {best:P0}，差不足 1%）");
        }
    }

    /// <summary>
    /// Trakt 的 playback 进度：电影在别的设备 / 别的源看过更多时，用它补续播点。
    /// 匹配走 TMDB / IMDb id，没有才按片名 + 年份；拿不到就当作没有。
    /// 只有电影（与 macOS 一致）：剧集没有整片百分比，跨设备续播走跨源同集合并。
    /// </summary>
    private async Task LoadTraktProgressAsync()
    {
        if (_detail?.Kind?.ToLowerInvariant() != "movie")
        {
            return;
        }

        var client = TraktClient.Shared;
        if (!client.IsConfigured || !client.IsLoggedIn)
        {
            return;
        }

        var detail = _detail;
        try
        {
            var match = await client.MatchAsync(MediaText.Clean(detail.Title), DetailYear(),
                series: false, tmdbId: detail.TmdbId, imdbId: detail.ImdbId)
                .ConfigureAwait(true);
            if (match is null)
            {
                Trace.Write($"trakt resume 跳过：没匹配到《{detail.Title}》");
                return;
            }

            // 请求期间详情可能已换成另一部片：旧匹配结果不写进新页面。
            if (!ReferenceEquals(_detail, detail))
            {
                return;
            }

            var progress = await client.PlaybackProgressAsync(match, null, null)
                .ConfigureAwait(true);
            if (!ReferenceEquals(_detail, detail))
            {
                return;
            }

            _traktProgress = progress;
            if (progress is { } value)
            {
                Trace.Write($"trakt resume {match.Title} {value:P0}");
                ApplyMergedResume();
                UpdatePlayButton();
            }
            else
            {
                Trace.Write($"trakt resume {match.Title} 没有记录");
            }
        }
        catch (Exception ex)
        {
            Trace.Write($"trakt resume 失败：{ex.Message}");
        }
    }

    /// <summary>
    /// 「资源」一到就按最新资源行重算续播点：电影 / 单视频直接拿资源进度
    /// （与 Trakt）取最大；剧集还要去别的源找同一集（跨源同集合并）。
    /// </summary>
    private async Task ApplySourceProgressAsync()
    {
        var kind = _detail?.Kind?.ToLowerInvariant() ?? "";
        if (kind is "movie" or "video")
        {
            ApplyMergedResume();
            UpdatePlayButton();
            return;
        }

        await LoadCrossEpisodeProgressAsync().ConfigureAwait(true);
    }

    /// <summary>
    /// 剧集按「同一集」跨源合并：在别的源里找同季同集号的集，读它的位置，
    /// 取最大。只对续播集合并（与 macOS 同语义）：选中集不是续播集就不套用。
    /// 只认 1%–99.5%：另一源已看完的集不拿来覆盖，免得把这一集从 0 重播。
    /// </summary>
    private async Task LoadCrossEpisodeProgressAsync()
    {
        // 代次先加并取消旧一轮探测：切季 / 重载后还在飞的旧查询直接作废，
        // 不再把候选源的 children / playSource 全部发完。
        var seq = ++_crossEpisodeSeq;
        _crossEpisodeCts?.Cancel();
        var cts = new CancellationTokenSource();
        _crossEpisodeCts = cts;
        var token = cts.Token;
        var tile = _episodeTiles.FirstOrDefault(t => t.Id == _playTargetId);
        if (tile is null || _playTargetId != _resumeTargetId || _sourceRows.Count <= 1)
        {
            _crossEpisodeProgress = null;
            return;
        }

        var season = tile.SeasonNumber;
        var number = tile.EpisodeNumber;
        var current = PlayItemId;
        double? best = null;

        try
        {
            // 各候选源并行探测同集进度：以前逐源串行 children(+playSource)，
            // 源多时耗时线性叠加。
            var probes = await Task.WhenAll(_sourceRows
                    .Where(row => row.ItemId != _itemId && row.ItemId != current)
                    .Select(row => EpisodeProgressAsync(row.ItemId, season, number, token)))
                .ConfigureAwait(true);
            if (seq != _crossEpisodeSeq)
            {
                return;
            }
            foreach (var probe in probes)
            {
                if (probe is { } progress)
                {
                    best = Math.Max(best ?? 0, progress);
                }
            }
        }
        catch (OperationCanceledException)
        {
            return;
        }
        catch (Exception ex)
        {
            Trace.Write($"cross source episode progress failed: {ex.Message}");
            return;
        }

        if (seq != _crossEpisodeSeq)
        {
            return;
        }

        _crossEpisodeProgress = best;
        Trace.Write(best is { } value
            ? $"跨源同集 E{number} 最大进度 {value:P0}"
            : $"跨源同集 E{number} 没找到");
        ApplyMergedResume();
        UpdatePlayButton();
    }

    /// <summary>
    /// 另一个源的同一部剧里找同季同集号的那一集，返回它的播放进度（0–1）。
    /// 只认 1%–99.5%：另一源已看完的集不拿来覆盖，免得把这一集从 0 重播。
    /// </summary>
    private static async Task<double?> EpisodeProgressAsync(string sourceItemId, int season,
        int number, CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        if (AppServices.Instance.Core is not { } core)
        {
            return null;
        }

        var first = await Task.Run(() => core.Children(sourceItemId, 1, 300), token)
            .ConfigureAwait(true);
        token.ThrowIfCancellationRequested();
        var kids = first.Ok ? first.Data?.Items ?? new List<MediaItemDto>()
                            : new List<MediaItemDto>();

        MediaItemDto? episode = null;
        if (kids.Any(SeasonPageCollector.IsSeason))
        {
            var seasonItem = kids.FirstOrDefault(k => (k.SeasonNumber ?? 0) == season);
            if (seasonItem is not null)
            {
                token.ThrowIfCancellationRequested();
                var paged = await Task.Run(() => core.Children(seasonItem.Id, 1, 600), token)
                    .ConfigureAwait(true);
                token.ThrowIfCancellationRequested();
                var items = paged.Ok ? paged.Data?.Items ?? new List<MediaItemDto>()
                                     : new List<MediaItemDto>();
                // 集号优先；未刮削目录里常没有集号，按顺序补第 N 集。
                episode = items.FirstOrDefault(i => (i.EpisodeNumber ?? 0) == number);
                if (episode is null && number >= 1 && number <= items.Count)
                {
                    episode = items[number - 1];
                }
            }
        }
        else
        {
            episode = kids.FirstOrDefault(i => (i.EpisodeNumber ?? 0) == number);
            if (episode is null && number >= 1 && number <= kids.Count)
            {
                episode = kids[number - 1];
            }
        }

        if (episode is null)
        {
            return null;
        }

        // 网盘条目的直链只在用户明确点播放时解析；跨源进度用索引里的进度字段。
        if (VersionPrefs.IsCloudItem(episode.Id))
        {
            return episode.Progress is > 0.01 and < 0.995 ? episode.Progress : null;
        }

        token.ThrowIfCancellationRequested();
        var play = await Task.Run(() => core.PlaySource(episode.Id), token).ConfigureAwait(true);
        token.ThrowIfCancellationRequested();
        if (!play.Ok || play.Data is not { } source)
        {
            return null;
        }

        // 飞牛等源播放源不给片长，退到条目的片长。
        var duration = source.DurationSeconds > 0
            ? source.DurationSeconds
            : episode.RuntimeSeconds ?? 0;
        if (duration <= 0)
        {
            return null;
        }

        var progress = (double)source.PositionSeconds / duration;
        return progress is > 0.01 and < 0.995 ? progress : null;
    }

    /// <summary>当前要播的精确条目：用户选过别的版本时用它，否则就是选中集 / 条目本身。</summary>
    private string? PlayItemId =>
        _pickedVersion is { Available: true } picked &&
        _versionTargetId is { Length: > 0 } target && target == VersionTargetId
            ? picked.ItemId
            : _playTargetId;

    /// <summary>版本归属的条目：电影是它自己，剧集是当前选中的那一集。</summary>
    private string? VersionTargetId => _playTargetId ?? _itemId;

    private string VersionScope() => VersionScopeFor(_playTargetId ?? _itemId);

    private string VersionScopeFor(string target)
    {
        var tile = _episodeTiles.FirstOrDefault(t => t.Id == target);
        return VersionPrefs.Scope(_detail?.Kind, _detail?.TmdbId, _detail?.ImdbId,
            _detail?.Title, DetailYear(), tile?.SeasonNumber, tile?.EpisodeNumber);
    }

    /// <summary>把某个目标的精确版本行装进状态：保留用户这次已经明确选过的那一版。</summary>
    private void ApplyVersionRows(string target, List<ItemSourceDto> rows)
    {
        if (target != _versionTargetId)
        {
            _versionTargetId = target;
            _pickedVersion = null;
        }

        var keep = _pickedVersion is { } picked
            ? rows.FirstOrDefault(row => row.ItemId == picked.ItemId)
            : null;
        if (keep is not null)
        {
            _pickedVersion = keep.ItemId == target ? null : keep;
        }
        else
        {
            var pick = VersionPrefs.Resolve(rows, VersionScope(), target, _resumeItemId);
            _pickedVersion = pick.Row.ItemId == target ? null : pick.Row;
            Trace.Write($"version pick {pick.Reason} id={pick.Row.ItemId} ask={pick.Ask}");
        }

        _versionRows = rows;
        var playId = PlayItemId;
        _resumeSeconds = playId is not null && _resumeCache.TryGetValue(playId, out var resume)
            ? resume
            : 0;
        _mergedStart = null;
    }

    /// <summary>
    /// 取「选中集」的精确版本行：先查当前源的这一行，其它来源随后补进同一份列表。
    /// 只按选中集查询，不逐格探测；结果是这一集自己的资源行。
    /// </summary>
    private async Task LoadVersionsAsync(string target)
    {
        if (string.IsNullOrEmpty(target))
        {
            return;
        }

        _versionTargetId = target;
        _pickedVersion = null;
        _versionRows = _versionCache.TryGetValue(target, out var cached)
            ? cached
            : new List<ItemSourceDto>();
        UpdateVersionUi();

        var core = AppServices.Instance.Core;
        if (core is null || _versionCache.ContainsKey(target))
        {
            return;
        }

        var seq = ++_versionSeq;
        var quick = await Task.Run(() => core.ItemSources(target, true)).ConfigureAwait(true);
        if (seq != _versionSeq || _playTargetId != target)
        {
            return;
        }

        var filteredQuick = PrivacySourceRules.FilterVersions(
            quick.Data ?? new List<ItemSourceDto>(), target,
            AppServices.Instance.Settings.PrivacySources, LivePrivateSessionId());
        if (quick.Ok && filteredQuick.Count > 0)
        {
            var quickRows = filteredQuick;
            ApplyVersionRows(target, quickRows);
            UpdateVersionUi();
            if (IsLeafKind(_detail?.Kind))
            {
                RenderSources(quickRows);
            }
        }

        var full = await Task.Run(() => core.ItemSources(target)).ConfigureAwait(true);
        if (seq != _versionSeq || _playTargetId != target)
        {
            return;
        }

        if (!full.Ok || full.Data is null)
        {
            return;
        }

        var filteredFull = PrivacySourceRules.FilterVersions(
            full.Data, target, AppServices.Instance.Settings.PrivacySources, LivePrivateSessionId());
        if (filteredFull.Count == 0)
        {
            return;
        }

        _versionCache[target] = filteredFull;
        ApplyVersionRows(target, filteredFull);
        UpdateVersionUi();
        if (IsLeafKind(_detail?.Kind))
        {
            _sourceRows = filteredFull;
            RenderSources(filteredFull);
        }

        _ = LoadMediaInfoAsync();
    }

    private string? LivePrivateSessionId() =>
        (Window.GetWindow(this) as MainWindow)?.privateScopeId
        ?? (Application.Current?.MainWindow as MainWindow)?.privateScopeId;

    /// <summary>用户明确选了某一版：记住它，续播点跟着这份资源自己的实际进度走。</summary>
    private void SelectVersion(ItemSourceDto row)
    {
        if (!row.Available)
        {
            return;
        }

        _pickedVersion = row.ItemId == VersionTargetId ? null : row;
        VersionPrefs.Remember(VersionScope(), row);
        _resumeSeconds = _resumeCache.TryGetValue(row.ItemId, out var resume) ? resume : 0;
        _mergedStart = null;
        UpdatePlayButton();
        UpdateVersionUi();
        UpdateMetaLine();
        _ = LoadMediaInfoAsync();
        Trace.Write($"version select id={row.ItemId} source={row.SourceId} label={row.Label}");
    }

    /// <summary>版本按钮显隐 / 使能：只有一个可用资源时不制造空菜单。</summary>
    private void UpdateVersionUi()
    {
        var rows = _versionTargetId is { Length: > 0 } target && target == VersionTargetId
            ? _versionRows
            : new List<ItemSourceDto>();
        var available = rows.Count(row => row.Available);
        VersionButton.Visibility = available > 1 ? Visibility.Visible : Visibility.Collapsed;
        VersionButton.IsEnabled = available > 1;
    }

    private void OnVersionClick(object sender, RoutedEventArgs e)
    {
        _playAfterVersionPick = false;
        OpenVersionMenu();
    }

    /// <summary>主题化的版本菜单；不可用项保留展示但不可点，当前项打勾。</summary>
    private void OpenVersionMenu()
    {
        if (_versionRows.Count == 0 || _versionTargetId != VersionTargetId)
        {
            return;
        }

        var menu = new ContextMenu
        {
            Style = (Style)FindResource("DarkContextMenu"),
            PlacementTarget = VersionButton,
            Placement = PlacementMode.Bottom,
        };

        var current = PlayItemId;
        foreach (var row in _versionRows)
        {
            var label = string.IsNullOrWhiteSpace(row.Label) ? DisplayResolution.Readable(row.Resolution) : row.Label;
            var progress = row.Progress is > 0.01 and < 0.995 ? $"  {row.Progress:P0}" : "";
            var header = string.IsNullOrWhiteSpace(label)
                ? row.SourceName + progress
                : $"{row.SourceName}  {label}{progress}";
            if (!row.Available)
            {
                header += "  （不可用）";
            }

            var item = new MenuItem
            {
                Header = header,
                Style = (Style)FindResource("DarkMenuItem"),
                Tag = row.ItemId,
                IsEnabled = row.Available,
                ToolTip = row.Available ? null : row.Label,
            };

            if (row.ItemId == current)
            {
                item.Icon = new TextBlock
                {
                    Text = "\uE73E",
                    FontFamily = (FontFamily)FindResource("IconFont"),
                    FontSize = 12,
                    Foreground = (Brush)FindResource("AccentInkBrush"),
                    HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center,
                };
            }

            item.Click += OnVersionMenuClick;
            menu.Items.Add(item);
        }

        if (menu.Items.Count > 0)
        {
            CloudCatalog.MenuSeparator(menu);
        }
        CloudCatalog.MenuCommand(menu, "版本偏好…", () =>
        {
            OpenVersionPreferences();
            return Task.CompletedTask;
        }, "\uE713");

        menu.IsOpen = true;
    }

    /// <summary>默认版本策略与优先来源。所有值只写本机的 version-prefs.json。</summary>
    private void OpenVersionPreferences()
    {
        var panel = new StackPanel();
        Window? dialog = null;
        void Reopen()
        {
            dialog?.Close();
            Dispatcher.BeginInvoke(new Action(OpenVersionPreferences));
        }
        var intro = CloudCatalog.Muted("同一部片有多个版本时，默认怎么选。继续观看里已有确切进度的那份资源始终优先。", 12.5);
        intro.TextWrapping = TextWrapping.Wrap;
        intro.TextTrimming = TextTrimming.None;
        panel.Children.Add(intro);

        void AddChoice(string title, string hint, VersionMode mode, bool selected)
        {
            var label = CloudCatalog.Label((selected ? "✓ " : "") + title, 13.5, selected ? "AccentInkBrush" : "TextBrush", true);
            var detail = CloudCatalog.Faint(hint, 12);
            detail.Margin = new Thickness(18, 2, 0, 0);
            var body = new StackPanel();
            body.Children.Add(label);
            body.Children.Add(detail);
            var button = CloudCatalog.ActionButton(body, () =>
            {
                VersionPrefs.Mode = mode;
                Reopen();
                return Task.CompletedTask;
            });
            button.HorizontalContentAlignment = HorizontalAlignment.Left;
            button.Margin = new Thickness(0, 10, 0, 0);
            button.Padding = new Thickness(12, 8, 12, 8);
            panel.Children.Add(button);
        }

        panel.Children.Add(CloudCatalog.SectionText("默认选择"));
        AddChoice("自动选择", "当前来源 / 上次选过的版本优先。", VersionMode.Auto, VersionPrefs.Mode == VersionMode.Auto);
        AddChoice("优先指定来源", "有多个版本时先选下面指定的来源。", VersionMode.PreferSource, VersionPrefs.Mode == VersionMode.PreferSource);
        AddChoice("每次询问", "有多个候选时先打开版本菜单再播放。", VersionMode.Ask, VersionPrefs.Mode == VersionMode.Ask);

        panel.Children.Add(CloudCatalog.SectionText("优先来源"));
        var sources = AppServices.Instance.NormalSources.Where(s => s.Kind is not ("local" or "strm")).ToList();
        if (sources.Count == 0)
        {
            panel.Children.Add(CloudCatalog.Faint("还没有服务器或网盘账号。", 12));
        }
        foreach (var source in sources)
        {
            var selected = VersionPrefs.PreferredSourceId == source.Id;
            var label = CloudCatalog.Label((selected ? "✓ " : "") + source.Name, 13, selected ? "AccentInkBrush" : "TextBrush");
            var row = CloudCatalog.ActionButton(label, () =>
            {
                VersionPrefs.PreferredSourceId = source.Id;
                Reopen();
                return Task.CompletedTask;
            });
            row.HorizontalContentAlignment = HorizontalAlignment.Left;
            row.Padding = new Thickness(12, 6, 12, 6);
            row.Margin = new Thickness(0, 6, 0, 0);
            panel.Children.Add(row);
        }

        dialog = CloudCatalog.Dialog(this, "版本偏好", panel, 520);
        dialog.ShowDialog();
        UpdateVersionUi();
    }

    private async void OnVersionMenuClick(object sender, RoutedEventArgs e)
    {
        if (sender is not MenuItem { Tag: string id })
        {
            return;
        }

        var row = _versionRows.FirstOrDefault(item => item.ItemId == id);
        if (row is not { Available: true })
        {
            return;
        }

        SelectVersion(row);
        if (!_playAfterVersionPick)
        {
            return;
        }

        _playAfterVersionPick = false;
        await PlayAndWaitAsync(PlayItemId ?? id,
            _mergedStart is { } merged ? merged : null).ConfigureAwait(true);
    }

    /// <summary>双击集卡时按缓存给这一集挑一个默认版本；没有缓存就直接播这一集本身。</summary>
    private string PlayIdFor(string target)
    {
        if (!_versionCache.TryGetValue(target, out var rows) || rows.Count == 0)
        {
            return target;
        }

        var pick = VersionPrefs.Resolve(rows, VersionScopeFor(target), target, null);
        return pick.Row.Available ? pick.Row.ItemId : target;
    }

    private void UpdatePlayButton()
    {
        PlayButton.IsEnabled = !string.IsNullOrEmpty(_playTargetId);

        RestartButton.IsEnabled = !string.IsNullOrEmpty(_playTargetId);

        // 按钮标出当前选中的集（和集卡的高亮描边对得上）；
        // 时间紧跟在后面（`播放 S1E18 01:53`）。
        var tile = _episodeTiles.FirstOrDefault(t => t.Id == _playTargetId);
        var text = tile is not null
            ? tile.SeasonNumber > 0
                ? $"播放 S{tile.SeasonNumber}E{tile.EpisodeNumber:00}"
                : $"播放 第 {tile.EpisodeNumber} 集"
            : _episodesAreFlat ? "播放" : "从第 1 集开始";

        // 有进度就把时间也显示出来。
        if (_resumeSeconds >= 5)
        {
            text += $"  {Clock(_resumeSeconds)}";
        }

        PlayButtonText.Text = text;
        RestartButton.ToolTip = _resumeSeconds >= 5
            ? $"重头看（上次看到 {Clock(_resumeSeconds)}）"
            : "重头看";
    }

    /// <summary>
    /// 播放在顶栏拼「剧名 E01」用的剧名：只有剧集容器才给。
    /// 电影 / 单集返回 null，否则顶栏会出现「文件夹名 E01」。
    /// </summary>
    private string? SeriesTitleForPlayer() =>
        _detail?.Kind?.ToLowerInvariant() is "series" or "season" or "tv" or "folder"
            ? MediaText.Clean(_detail?.Title)
            : null;

    /// <summary>没有「子项」的条目：电影、单集、视频、频道。目录和合集仍是容器。</summary>
    private static bool IsLeafKind(string? kind) =>
        kind?.ToLowerInvariant() is "movie" or "video" or "episode" or "channel";

    /// <summary>
    /// 当前选中的集卡：集列表非空时总有一张（初始 = 续播集 / 第 1 集，之后
    /// 跟单击选中走）；电影 / 单集没有集列表，返回 null。
    /// </summary>
    private EpisodeTile? SelectedEpisodeTile => _episodeTiles.FirstOrDefault(t => t.IsActive);

    /// <summary>
    /// 「标记已看」钮的已看态跟选中集走：有选中集时跟那一集（与集卡「已看」
    /// 角标同判据）；电影 / 单集没有选中集，退回条目级 IsWatched。不跟的话
    /// 改选已看集后卡片有角标、钮却停在未标记态。
    /// </summary>
    private bool CurrentWatchedState => SelectedEpisodeTile?.IsWatched ?? _watched;

    /// <summary>已观看 / 收藏的图标状态：亮起 = 已标记。</summary>
    private void UpdateStateButtons()
    {
        // 图标亮起 = 已标记；文字跟着变，按钮含义一眼能看懂。
        // 已看态跟选中集走（CurrentWatchedState），不再只认条目级 _watched。
        var watched = CurrentWatchedState;
        WatchedGlyph.SetResourceReference(TextBlock.ForegroundProperty, watched ? "AccentInkBrush" : "TextBrush");
        WatchedLabel.Text = watched ? "标记为未观看" : "标记为已观看";
        WatchedButton.ToolTip = WatchedLabel.Text;

        FavoriteGlyph.SetResourceReference(TextBlock.ForegroundProperty, _favorite ? "AccentInkBrush" : "TextBrush");
        FavoriteLabel.Text = _favorite ? "已收藏" : "加入收藏";
        FavoriteButton.ToolTip = _favorite ? "取消收藏" : "加入收藏";
    }

    private static string Clock(double seconds)
    {
        var time = TimeSpan.FromSeconds(Math.Max(0, seconds));
        return time.TotalHours >= 1
            ? $"{(int)time.TotalHours}:{time.Minutes:00}:{time.Seconds:00}"
            : $"{time.Minutes:00}:{time.Seconds:00}";
    }

    /// <summary>当前这集的播放列表，播放页右侧的「选集」用它。</summary>
    private List<PlayEpisode> BuildPlaylist()
    {
        if (EpisodeList.ItemsSource is not IList<EpisodeTile> tiles || tiles.Count == 0)
        {
            return new List<PlayEpisode>();
        }

        var next = EpisodeContinuation.AfterSeason(_detail?.NextItemId,
            _episodesMore || (!_crossSeason && _seasonItems.Count > 1 && _currentSeasonId != _seasonItems[^1].Id),
            tiles.Count, _episodeTotal);
        return tiles
            .Select((t, index) => new PlayEpisode(
                t.Id,
                t.Badge,
                string.Join(" · ", new[] { t.Resolution, t.Duration }
                    .Where(part => !string.IsNullOrWhiteSpace(part))),
                t.PosterPath,
                MediaText.Clean(t.Title),
                t.SeasonNumber,
                t.EpisodeNumber,
                AbsoluteEpisode(t),
                t.IsWatched) { NextItemId = index == tiles.Count - 1 ? next : null })
            .ToList();
    }

    /// <summary>
    /// 这一集在整部剧里的第几集。弹弹play 里有些作品是一整部连续编号
    /// （遮天 196 话），库里却按季拆开：这时不能拿季内集号去搜。
    /// 各季集数不全（服务器没给）就返回 null，让匹配退回按季。
    /// </summary>
    private int? AbsoluteEpisode(EpisodeTile tile)
    {
        if (tile.SeasonNumber <= 0 || tile.EpisodeNumber <= 0)
        {
            return null;
        }

        var before = _seasonItems
            .Where(s => (s.SeasonNumber ?? 0) > 0 && (s.SeasonNumber ?? 0) < tile.SeasonNumber)
            .ToList();
        if (before.Count == 0)
        {
            return tile.EpisodeNumber;
        }

        var counts = before
            .Select(s => s.LocalEpisodeCount ?? s.EpisodeCount)
            .ToList();
        return counts.Any(count => count is not > 0)
            ? null
            : counts.Sum(count => count!.Value) + tile.EpisodeNumber;
    }

    /// <summary>详情页的按钮组：重头看 / 已观看 / 收藏 / 音轨 / 字幕。</summary>
    private async void OnRestartClick(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrEmpty(_playTargetId))
        {
            return;
        }

        await PlayAndWaitAsync(PlayItemId ?? _playTargetId, 0).ConfigureAwait(true);
    }

    private async void OnWatchedClick(object sender, RoutedEventArgs e)
    {
        // 目标跟选中集走：有选中集就标记 / 取消那一集（和按钮态、集卡角标
        // 同一对象）；电影 / 单集没有选中集才标条目本身。
        var tile = SelectedEpisodeTile;
        var pageId = _itemId;
        var id = tile?.Id ?? _itemId;
        var next = !CurrentWatchedState;
        var watchedBefore = CurrentWatchedState;

        // 先改 UI 是为了点下去立刻有反馈：有选中集翻集卡的已看态（角标和钮
        // 一起跟），电影 / 单集翻条目级状态。失败要改回来，不能让按钮显示
        // 一个服务端并不存在的状态。
        if (tile is not null)
        {
            tile.ApplyWatched(next);
        }
        else
        {
            _watched = next;
        }
        UpdateStateButtons();
        DetailCache.Drop(pageId);

        if (AppServices.Instance.Core is not { } core)
        {
            return;
        }

        var result = await Task.Run(() => core.SetWatched(id, next)).ConfigureAwait(true);
        if (!result.Ok && _itemId == pageId)
        {
            if (tile is not null)
            {
                tile.ApplyWatched(watchedBefore);
            }
            else
            {
                _watched = watchedBefore;
            }
            UpdateStateButtons();
            StatusText.Text = "标记失败：" + (result.Error ?? "未知错误");
        }
    }

    /// <summary>
    /// Trakt：评分 / 收藏 / 待看。选中状态要查一次 Trakt（评分 / 收藏 / 待看
    /// 各拉一份全量缓存），所以菜单在点击之后异步拼出来。
    /// </summary>
    private async void OnTraktClick(object sender, RoutedEventArgs e)
    {
        if (sender is Button button)
        {
            await ShowTraktMenuAsync(button);
        }
    }

    /// <summary>回归截图：和点 Trakt 按钮一样拼菜单并返回；没连接 / 没匹配到就是 null。</summary>
    internal Task<ContextMenu?> OpenTraktMenuForShotAsync() => ShowTraktMenuAsync(TraktButton);

    private async Task<ContextMenu?> ShowTraktMenuAsync(Button button)
    {
        var client = TraktClient.Shared;
        if (!client.IsConfigured || !client.IsLoggedIn)
        {
            StatusText.Text = client.IsConfigured
                ? "先在「设置 → Trakt」里连接账号"
                : "这个构建没有 Trakt 凭据：在「设置 → Trakt」里填 Client ID / Secret";
            return null;
        }

        if (_detail is not { } detail)
        {
            return null;
        }

        var title = MediaText.Clean(detail.Title);
        int? year = null;
        if (detail.ReleaseDate is { Length: >= 4 } date && int.TryParse(date[..4], out var parsed))
        {
            year = parsed;
        }

        var series = detail.Kind is "series" or "tv" or "season" or "episode";

        StatusText.Text = "正在查询 Trakt…";
        TraktMatch? found;
        try
        {
            found = await client.MatchAsync(title, year, series,
                detail.TmdbId, detail.ImdbId).ConfigureAwait(true);
        }
        catch (Exception ex)
        {
            StatusText.Text = "Trakt：" + ex.Message;
            return null;
        }

        if (found is null)
        {
            StatusText.Text = $"Trakt 上没有找到「{title}」";
            return null;
        }

        var match = found;
        int? rating = null;
        var watch = false;
        var collection = false;
        try
        {
            rating = await client.RatingAsync(match.Kind, match.TraktId).ConfigureAwait(true);
            watch = await client.IsInWatchlistAsync(match.Kind, match.TraktId).ConfigureAwait(true);
            collection = await client.IsInCollectionAsync(match.Kind, match.TraktId).ConfigureAwait(true);
        }
        catch (Exception ex)
        {
            StatusText.Text = "Trakt：" + ex.Message;
        }

        StatusText.Text = match.Year is { } matchYear
            ? $"{match.Title}（{matchYear}）"
            : match.Title;

        var menu = new ContextMenu
        {
            Style = (Style)FindResource("DarkContextMenu"),
            PlacementTarget = button,
        };

        var ratingItem = new MenuItem
        {
            Header = rating is null ? "评分" : $"评分：{rating} / 10",
            Style = (Style)FindResource("DarkMenuItem"),
        };
        for (var value = 1; value <= 10; value++)
        {
            var score = value;
            var item = new MenuItem
            {
                Header = $"{score} 分",
                Style = (Style)FindResource("DarkMenuItem"),
                IsCheckable = true,
                IsChecked = rating == score,
            };
            item.Click += async (_, _) => await SetTraktRatingAsync(match, score);
            ratingItem.Items.Add(item);
        }

        if (rating is not null)
        {
            ratingItem.Items.Add(new Separator
            {
                Style = (Style)FindResource("DarkMenuSeparator"),
            });
            var clear = new MenuItem
            {
                Header = "清除评分",
                Style = (Style)FindResource("DarkMenuItem"),
            };
            clear.Click += async (_, _) => await SetTraktRatingAsync(match, null);
            ratingItem.Items.Add(clear);
        }

        menu.Items.Add(ratingItem);

        var watchItem = new MenuItem
        {
            Header = watch ? "移出 Trakt 待看" : "加入 Trakt 待看",
            Style = (Style)FindResource("DarkMenuItem"),
        };
        watchItem.Click += async (_, _) =>
        {
            try
            {
                await client.SetWatchlistAsync(!watch, match.Kind, match.TraktId);
                StatusText.Text = watch ? "已从 Trakt 待看移除" : "已加入 Trakt 待看";
            }
            catch (Exception ex)
            {
                StatusText.Text = "Trakt：" + ex.Message;
            }
        };
        menu.Items.Add(watchItem);

        var collectionItem = new MenuItem
        {
            Header = collection ? "移出 Trakt 收藏" : "加入 Trakt 收藏",
            Style = (Style)FindResource("DarkMenuItem"),
        };
        collectionItem.Click += async (_, _) =>
        {
            try
            {
                await client.SetCollectionAsync(!collection, match.Kind, match.TraktId);
                StatusText.Text = collection ? "已从 Trakt 收藏移除" : "已加入 Trakt 收藏";
            }
            catch (Exception ex)
            {
                StatusText.Text = "Trakt：" + ex.Message;
            }
        };
        menu.Items.Add(collectionItem);

        if (match.WebUrl is { } webUrl)
        {
            menu.Items.Add(new Separator
            {
                Style = (Style)FindResource("DarkMenuSeparator"),
            });
            var open = new MenuItem
            {
                Header = "在 Trakt 打开",
                Style = (Style)FindResource("DarkMenuItem"),
            };
            open.Click += (_, _) =>
            {
                try
                {
                    System.Diagnostics.Process.Start(
                        new System.Diagnostics.ProcessStartInfo(webUrl) { UseShellExecute = true });
                }
                catch (Exception)
                {
                    // 打不开浏览器不影响。
                }
            };
            menu.Items.Add(open);
        }

        menu.IsOpen = true;
        return menu;
    }

    private async Task SetTraktRatingAsync(TraktMatch match, int? value)
    {
        try
        {
            await TraktClient.Shared.SetRatingAsync(value, match.Kind, match.TraktId);
            StatusText.Text = value is null ? "已清除 Trakt 评分" : $"Trakt 评分：{value} 分";
        }
        catch (Exception ex)
        {
            StatusText.Text = "Trakt：" + ex.Message;
        }
    }

    /// <summary>详情页条目的首播年份：Trakt 搜索用来避免重拍版挂错。</summary>
    private int? DetailYear() =>
        _detail?.ReleaseDate is { Length: >= 4 } date && int.TryParse(date[..4], out var year)
            ? year
            : null;

    private async void OnFavoriteClick(object sender, RoutedEventArgs e)
    {
        var next = !_favorite;
        var id = _itemId;
        _favorite = next;
        UpdateStateButtons();
        DetailCache.Drop(id);

        if (AppServices.Instance.Core is not { } core)
        {
            return;
        }

        var result = await Task.Run(() => core.SetFavorite(id, next)).ConfigureAwait(true);
        if (!result.Ok && _itemId == id)
        {
            _favorite = !next;
            UpdateStateButtons();
            StatusText.Text = "收藏失败：" + (result.Error ?? "未知错误");
        }
    }

    private void OnAudioClick(object sender, RoutedEventArgs e)
    {
        var audios = _tracks?.Audios ?? new List<AudioInfoDto>();
        if (audios.Count == 0)
        {
            return;
        }

        var selected = TrackPrefs.Audio(_playTargetId ?? _itemId)
            ?? Math.Max(0, audios.FindIndex(a => a.IsDefault));

        var choices = audios
            .Select((a, i) => (
                Label: string.Join("  ", new[]
                    {
                        a.Title,
                        a.Language,
                        a.Codec,
                        a.Channels is > 0 ? $"{a.Channels}ch" : null,
                        a.SampleRate is > 0 ? $"{a.SampleRate}Hz" : null,
                        a.BitRate is > 0 ? $"{a.BitRate / 1000}kbps" : null,
                    }
                    .Where(part => !string.IsNullOrWhiteSpace(part))),
                Selected: i == selected,
                Value: i))
            .ToList();

        ShowChoiceMenu(AudioButton, choices, value => SelectAudioTrack(value));
    }

    private void OnSubtitleClick(object sender, RoutedEventArgs e)
    {
        var subs = _tracks?.Subtitles ?? new List<SubtitleInfoDto>();
        if (subs.Count == 0)
        {
            return;
        }

        var key = _playTargetId ?? _itemId;

        // 手动选过听手动；没选过优先中文字幕（没有中文再看服务器默认轨）。
        var selected = TrackPrefs.ResolveSubtitle(key, subs);

        var choices = new List<(string Label, bool Selected, int Value)>
        {
            ("关闭字幕", selected == TrackPrefs.SubtitleOff, TrackPrefs.SubtitleOff),
        };

        // 「语言 · 标题」，编码 / 容器标签不进菜单；外挂轨补一个「外挂」。
        var labels = TrackPrefs.SubtitleLabels(subs);
        choices.AddRange(subs.Select((s, i) => (
            Label: string.Join("  ", new[] { labels[i], s.IsExternal ? "外挂" : null }
                .Where(part => !string.IsNullOrWhiteSpace(part))),
            Selected: i == selected,
            Value: i)));

        ShowChoiceMenu(SubtitleButton, choices, value => SelectSubtitleTrack(value));
    }

    private void ShowChoiceMenu(
        Button anchor,
        IEnumerable<(string Label, bool Selected, int Value)> choices,
        Action<int> pick)
    {
        var menu = new ContextMenu
        {
            Style = (Style)FindResource("DarkContextMenu"),
            PlacementTarget = anchor,
            Placement = PlacementMode.Top,
            IsOpen = true,
        };

        foreach (var choice in choices)
        {
            var item = new MenuItem
            {
                Header = string.IsNullOrWhiteSpace(choice.Label) ? "未命名" : choice.Label,
                Style = (Style)FindResource("DarkMenuItem"),
            };

            if (choice.Selected)
            {
                item.Icon = new TextBlock
                {
                    Text = "\uE73E",
                    FontFamily = (FontFamily)FindResource("IconFont"),
                    FontSize = 12,
                    Foreground = (Brush)FindResource("AccentInkBrush"),
                };
            }

            var value = choice.Value;
            item.Click += (_, _) => pick(value);
            menu.Items.Add(item);
        }
    }

    /// <summary>多音轨 / 有字幕时才显示对应按钮，并把当前选择写进提示。</summary>
    private void UpdateTrackButtons(MediaInfoDto? info)
    {
        _tracks = info;
        var audios = info?.Audios ?? new List<AudioInfoDto>();
        var subs = info?.Subtitles ?? new List<SubtitleInfoDto>();

        AudioButton.Visibility = audios.Count > 1 ? Visibility.Visible : Visibility.Collapsed;
        SubtitleButton.Visibility = subs.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        AudioButton.IsEnabled = info is not null;
        SubtitleButton.IsEnabled = info is not null;

        if (audios.Count > 1)
        {
            var index = TrackPrefs.Audio(PlayItemId ?? _itemId)
                ?? Math.Max(0, audios.FindIndex(a => a.IsDefault));
            var audio = audios[Math.Min(index, audios.Count - 1)];
            var name = audio.Language ?? audio.Title ?? audio.Codec ?? "默认";
            AudioLabel.Text = "音轨：" + name;
            AudioButton.ToolTip = AudioLabel.Text;
        }

        if (subs.Count > 0)
        {
            var index = TrackPrefs.ResolveSubtitle(PlayItemId ?? _itemId, subs);
            var subtitle = index == TrackPrefs.SubtitleOff ? null : subs.ElementAtOrDefault(index);
            SubtitleLabel.Text = subtitle is null
                ? "字幕：关"
                : "字幕：" + TrackPrefs.SubtitleName(subtitle);
            SubtitleButton.ToolTip = subtitle is null ? "选择字幕" : "更换字幕";
        }
    }

    private async void OnPlayClick(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrEmpty(PlayItemId))
        {
            return;
        }

        // 多个候选 + 「每次询问」：原记录的确切资源优先，其余先挑一版再播。
        if (_versionTargetId == VersionTargetId &&
            _versionRows.Count(row => row.Available) > 1 &&
            VersionPrefs.Resolve(_versionRows, VersionScope(), PlayItemId, _resumeItemId, _pickedVersion).Ask)
        {
            _playAfterVersionPick = true;
            OpenVersionMenu();
            return;
        }

        await PlayAndWaitAsync(PlayItemId,
            _mergedStart is { } merged ? merged : null).ConfigureAwait(true);
    }

    /// <summary>
    /// 集卡按下：双击的第二下 = 播放这一集。
    /// ClickCount 只有 down 事件带（up 事件不带，见 WPF MouseDevice /
    /// UIElement 的按钮事件拆分），所以双击要在 down 上认；
    /// 单击的第一下 ClickCount=1，什么都不做，等抬起时选中。
    /// </summary>
    private async void OnEpisodeDown(object sender, System.Windows.Input.MouseButtonEventArgs e)
    {
        if (e.ClickCount < 2)
        {
            return;
        }

        if (sender is not FrameworkElement { Tag: string id } || string.IsNullOrEmpty(id))
        {
            return;
        }

        Trace.Write($"episode double click play id={id}");
        // 双击的第一下已经选中过，这里再调一次只是兜底。
        SelectEpisode(id);
        await PlayAndWaitAsync(PlayIdFor(id), null).ConfigureAwait(true);
    }

    /// <summary>
    /// 集卡抬起：单击 = 选中（高亮，媒体信息 / 播放按钮 / 轨道偏好跟着切）。
    /// 播放不在这里发生（双击才播）。
    /// </summary>
    private void OnEpisodeClick(object sender, System.Windows.Input.MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: string id } || string.IsNullOrEmpty(id))
        {
            return;
        }

        SelectEpisode(id);
    }

    /// <summary>
    /// 选中某一集：集卡高亮，媒体信息重取这集的、播放按钮和轨道偏好跟着切。
    /// 播放不在这里发生（双击才播）。
    /// </summary>
    private void SelectEpisode(string id)
    {
        if (string.IsNullOrEmpty(id) || _playTargetId == id)
        {
            return;
        }

        _episodePicked = true;
        _playTargetId = id;
        var tile = _episodeTiles.FirstOrDefault(t => t.Id == id);
        MarkActiveEpisode(tile);

        // 「标记已看」钮态跟选中集走：换选后按新选中集的已看态刷新。
        UpdateStateButtons();

        // 区间 chip / 季选择器的高亮也跟着选中集走；不同步的话跨季
        // 选中别季集后高亮还停在续播 / 点段位置，和新交互对不上。
        SyncActivePosition(tile);

        // 先把旧集的续播点清掉，新集的 bundle 回来后再算（ApplyMergedResume）。
        _resumeSeconds = _resumeCache.TryGetValue(id, out var own) ? own : 0;
        _mergedStart = null;
        UpdatePlayButton();
        UpdateMetaLine();

        // 选中集的精确版本行：先查当前源的这一集，其它来源随后补。
        _ = LoadVersionsAsync(id);

        // 重取选中集的媒体信息；请求途中又选了别的集，
        // LoadMediaInfoAsync 里的 pending 机制会记最新目标补跑，旧回包不覆盖。
        _ = LoadMediaInfoAsync();
    }

    /// <summary>打开播放窗口，等它真的关掉再刷新：起播那一刻服务端还没收到新进度。</summary>
    private async Task PlayAndWaitAsync(string itemId, double? startSeconds,
        double? closeAfterSeconds = null)
    {
        Trace.Write($"series play open item={itemId}");

        var player = await PlayWindow.OpenAsync(
            Window.GetWindow(this), itemId, startSeconds, BuildPlaylist(),
            SeriesTitleForPlayer(), seriesYear: DetailYear(),
            seriesTmdbId: _detail?.TmdbId,
            seriesImdbId: _detail?.ImdbId).ConfigureAwait(true);

        if (player is not null)
        {
            // 补页未完成时起播，窗口拿到的只是部分列表——记下来，
            // 补页完成（OnEpisodesLoadComplete）时把全量选集补进去。
            if (!_episodesLoadComplete && !string.IsNullOrEmpty(_episodesParentId))
            {
                _playlistPlayer = player;
                _playlistParentId = _episodesParentId;
            }

            // 截图巡检用：播几秒自动关窗，走完「关窗 → 回写 → 回详情刷新」。
            if (closeAfterSeconds is > 0)
            {
                _ = Task.Delay(TimeSpan.FromSeconds(closeAfterSeconds.Value))
                    .ContinueWith(_ => Dispatcher.Invoke(() => player.Close()),
                        TaskScheduler.Default);
            }

            await player.WaitForCloseAsync().ConfigureAwait(true);
            Trace.Write($"series play closed item={itemId}");

            // 窗口已关：没补出去的选集不用再等。
            if (ReferenceEquals(_playlistPlayer, player))
            {
                _playlistPlayer = null;
                _playlistParentId = null;
            }
        }

        await RefreshAfterPlaybackAsync(itemId).ConfigureAwait(true);
    }

    /// <summary>
    /// 播放窗口关闭后刷新本页：服务端已经改了续播点 / 已观看状态，
    /// 不清缓存的话「继续观看」还指向播放前那一集。
    /// </summary>
    /// <param name="playedItemId">
    /// 刚刚播放的那一集。进度回写有延迟，刷新时它可能还是 0%；
    /// 用它作优先选中项，避免页面退回第一集。
    /// </param>
    private async Task RefreshAfterPlaybackAsync(string? playedItemId = null)
    {
        if (!IsLoaded)
        {
            return;
        }

        if (!string.IsNullOrEmpty(playedItemId))
        {
            _resumeItemId = playedItemId;
            Trace.Write($"resume after play item={playedItemId}");
        }

        DetailCache.Drop(_itemId);
        _mediaInfoCache.Clear();
        _resumeCache.Clear();
        _durationCache.Clear();
        _versionCache.Clear();
        _versionSeq++;
        await LoadDetailPageAsync(_currentSeasonId).ConfigureAwait(true);
    }

    // —— 季选择 ——

    private void UpdateSeasonPicker()
    {
        var chip = _seasons.FirstOrDefault(c => c.Active) ?? _seasons.FirstOrDefault();
        SeasonPickerText.Text = chip?.Title ?? "剧集";
        SeasonPicker.Visibility = _seasons.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        SeasonPicker.IsEnabled = _seasons.Count > 1;
        SeasonPickerChevron.Visibility = _seasons.Count > 1
            ? Visibility.Visible
            : Visibility.Collapsed;
    }

    /// <summary>Emby 的整剧递归查询：只要单集，按季 → 集号排。</summary>
    private static ListQuery CrossSeasonQuery() => new()
    {
        Kinds = { "episode" },
        Sort = "episode",
        Recursive = true,
    };

    /// <summary>当前季选择器对应的季号；没分季时返回 0。</summary>
    private int CurrentSeasonNumber()
    {
        var chip = _seasons.FirstOrDefault(c => c.Active);
        if (chip is not null && chip.SeasonNumber > 0)
        {
            return chip.SeasonNumber;
        }

        return _seasonItems.FirstOrDefault(s => s.Id == _currentSeasonId)?.SeasonNumber ?? 0;
    }

    private void OnSeasonPickerClick(object sender, RoutedEventArgs e)
    {
        if (_seasons.Count <= 1)
        {
            return;
        }

        BuildSeasonMenu().IsOpen = true;
    }

    /// <summary>截图巡检用：把季菜单打开（Popup 抓不到整窗，单独渲染）。</summary>
    public ContextMenu? OpenSeasonMenuForShot()
    {
        if (_seasons.Count == 0)
        {
            return null;
        }

        var menu = BuildSeasonMenu();
        menu.IsOpen = true;
        menu.UpdateLayout();
        return menu;
    }

    private ContextMenu BuildSeasonMenu()
    {
        var menu = new ContextMenu
        {
            Style = (Style)FindResource("DarkContextMenu"),
            PlacementTarget = SeasonPicker,
            Placement = PlacementMode.Bottom,
        };

        foreach (var chip in _seasons)
        {
            var item = new MenuItem
            {
                Header = chip.Title,
                Style = (Style)FindResource("DarkMenuItem"),
                Tag = chip.Id,
            };

            if (chip.Active)
            {
                item.Icon = new TextBlock
                {
                    Text = "\uE73E",
                    FontFamily = (FontFamily)FindResource("IconFont"),
                    FontSize = 12,
                    Foreground = (Brush)FindResource("AccentInkBrush"),
                    HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center,
                };
            }

            item.Click += OnSeasonMenuClick;
            menu.Items.Add(item);
        }

        return menu;
    }

    private async void OnSeasonMenuClick(object sender, RoutedEventArgs e)
    {
        if (sender is not MenuItem { Tag: string id })
        {
            return;
        }

        await SelectSeasonAsync(id).ConfigureAwait(true);
    }

    /// <summary>
    /// 选中某一季（季菜单点击，自检钩子也走这里）：非跨季重新拉这一季的集；
    /// 跨季只滚动不重载。两条路都在这里跟随背景——只在点击的季有自己的
    /// 横版图时换图；滚动同步（<see cref="SetActiveSeason"/>）不经过这里，
    /// 背景不随滚动连环跳。
    /// </summary>
    private async Task SelectSeasonAsync(string id)
    {
        var chip = _seasons.FirstOrDefault(c => c.Id == id);
        if (chip is null)
        {
            return;
        }

        if (!_crossSeason)
        {
            // 非 Emby / 老的一季一页路径：仍然重新加载这一季。
            if (id == _currentSeasonId)
            {
                return;
            }

            SetActiveSeason(chip.SeasonNumber);
            EpisodeScroller.ScrollToLeftEnd();
            await LoadSeasonAsync(id).ConfigureAwait(true);
            return;
        }

        // 跨季连续列表：菜单只负责滚到该季第一集，不重新加载。
        SetActiveSeason(chip.SeasonNumber);
        ApplyBackgroundAsync();
        await ScrollToSeasonAsync(chip).ConfigureAwait(true);
    }

    /// <summary>
    /// 自检钩子：按真实点击的同一入口切季（不等集列表加载完，快速连点就是
    /// 这个形态），供 --pick-season 连点验证背景守卫与最终态。
    /// </summary>
    public void PickSeasonForShot(int seasonNumber)
    {
        var chip = _seasons.FirstOrDefault(c => c.SeasonNumber == seasonNumber);
        if (chip is null)
        {
            return;
        }

        _ = SelectSeasonAsync(chip.Id);
    }

    /// <summary>把季选择器切到某一季（菜单点击 / 横向滚动同步都走这里）。</summary>
    private void SetActiveSeason(int seasonNumber)
    {
        if (seasonNumber <= 0)
        {
            return;
        }

        var active = _seasons.FirstOrDefault(c => c.SeasonNumber == seasonNumber);
        if (active is null)
        {
            return;
        }

        var changed = _seasons.Any(c => c.Active && c.Id != active.Id);
        foreach (var chip in _seasons)
        {
            chip.Active = ReferenceEquals(chip, active);
        }

        _currentSeasonId = active.Id;
        if (changed || SeasonPickerText.Text != active.Title)
        {
            UpdateSeasonPicker();
        }
    }

    /// <summary>滚到某一季第一集；还没加载到就按页补出来。</summary>
    private async Task ScrollToSeasonAsync(SeasonChip chip)
    {
        var ordinal = FirstOrdinalOfSeason(chip.SeasonNumber);
        if (ordinal <= 0 && _crossSeason)
        {
            StatusText.Text = $"正在加载{chip.Title}…";
            while (ordinal <= 0 && (_episodesMore || _episodeTiles.Count < _episodeTotal))
            {
                var before = _episodeTiles.Count;
                var need = _episodeTotalKnown
                    ? Math.Min(_episodeTotal, _episodeTiles.Count + EpisodePageSize)
                    : _episodeTiles.Count + EpisodePageSize;
                await EnsureEpisodesAsync(_itemId, need).ConfigureAwait(true);
                ordinal = FirstOrdinalOfSeason(chip.SeasonNumber);
                if (_episodesParentId != _itemId)
                {
                    return;
                }

                // 服务器 total 偏大 / 返回重复页时 tiles 不再增长，别原地空转。
                if (ordinal <= 0 && _episodeTiles.Count == before)
                {
                    break;
                }
            }

            StatusText.Text = string.Empty;
        }

        if (ordinal > 0)
        {
            ScrollEpisodeRowTo(ordinal);
        }
    }

    /// <summary>某一季第一集在全剧行里的序号；还没加载到就是 0。</summary>
    private int FirstOrdinalOfSeason(int seasonNumber) =>
        _episodeTiles.FirstOrDefault(t => t.SeasonNumber == seasonNumber)?.Number ?? 0;

    /// <summary>横向滚动时，季选择器和区间高亮跟着视口中线所在集卡切换。</summary>
    private void OnEpisodeScroll(object sender, ScrollChangedEventArgs e)
    {
        if (_episodeTiles.Count == 0 || EpisodeScroller.ViewportWidth <= 0)
        {
            return;
        }

        var step = TileWidth + 18;
        var center = EpisodeScroller.HorizontalOffset + EpisodeScroller.ViewportWidth / 2;
        var index = (int)Math.Round((center - step / 2) / step);
        index = Math.Clamp(index, 0, _episodeTiles.Count - 1);

        SyncActivePosition(_episodeTiles[index]);
    }

    /// <summary>
    /// 当前集变了（横向滚动 / 集卡单击共用）：季选择器的高亮同步到 tile 所在的季。
    /// 没手动锁定时区间高亮与数字行都跟当前集所在段（换段重建高亮与数字行）。
    /// 手动点段锁定期间：同段滚动只换数字按钮的当前集高亮（区间高亮停在点的段）；
    /// 滚到别段或跨段点集卡则解除点段锁定、换回当前集所在段。
    /// 手动收起段期间：区间高亮停在收起段、数字行不自动弹回来，只同步季选择器。
    /// </summary>
    private void SyncActivePosition(EpisodeTile? tile)
    {
        if (tile is null || tile.SeasonNumber <= 0)
        {
            return;
        }

        var seasonChanged = tile.SeasonNumber != _activeSeason;
        if (!seasonChanged && tile.EpisodeNumber == _activeEpisode)
        {
            return;
        }

        _activeSeason = tile.SeasonNumber;
        _activeEpisode = tile.EpisodeNumber;

        if (seasonChanged && _crossSeason && _seasons.Count > 1)
        {
            SetActiveSeason(tile.SeasonNumber);
        }

        if (_rangeChips.Count > 0)
        {
            if (_collapsedRange is not null)
            {
                // 收起期间：区间高亮停在收起段、数字行不弹；只有季选择器跟着当前集走。
                return;
            }
            else if (!_rangePicked)
            {
                // 没手动锁定时区间高亮 = 当前集所在段（IsActiveRange 按 _activeEpisode 算），
                // 数字行跟 _selectedRange 走：换段重建高亮与数字行，同段只刷数字高亮。
                var nextChip = _rangeChips.FirstOrDefault(c =>
                    c.SeasonNumber == tile.SeasonNumber &&
                    tile.EpisodeNumber >= c.From && tile.EpisodeNumber <= c.To);
                if (!ReferenceEquals(_selectedRange, nextChip))
                {
                    _selectedRange = nextChip;
                    RefreshRangeSelection();
                    BuildRangeNumbers();
                }
                else
                {
                    RefreshRangeNumberActive();
                }
            }
            else
            {
        // 手动点段后滚动到同段内别的集：只换数字按钮的当前集高亮；点数字按钮也会从
        // ClickRangeNumberAsync 同步 _activeEpisode 后走到这里。
        var selected = _selectedRange;
        if (selected is not null &&
            selected.SeasonNumber == tile.SeasonNumber &&
            tile.EpisodeNumber >= selected.From &&
            tile.EpisodeNumber <= selected.To)
        {
            RefreshRangeNumberActive();
        }
        else
        {
            // 滚到别段 / 跨段点集卡：解除手动锁定，高亮回当前集所在段，数字行换当前段。
            _rangePicked = false;
            _selectedRange = _rangeChips.FirstOrDefault(c =>
                c.SeasonNumber == tile.SeasonNumber &&
                tile.EpisodeNumber >= c.From && tile.EpisodeNumber <= c.To);
            RefreshRangeSelection();
            BuildRangeNumbers();
        }
            }
        }
    }

    // —— 集横向行 ——

    // 都走 SmoothScroll：和媒体库页的横向行用同一段缓出动画。
    private void OnEpisodeScrollLeft(object sender, RoutedEventArgs e) =>
        SmoothScroll.ScrollBy(EpisodeScroller, -640);

    private void OnEpisodeScrollRight(object sender, RoutedEventArgs e) =>
        SmoothScroll.ScrollBy(EpisodeScroller, 640);

    private void OnCastScrollLeft(object sender, RoutedEventArgs e) =>
        SmoothScroll.ScrollBy(CastScroller, -640);

    private void OnCastScrollRight(object sender, RoutedEventArgs e) =>
        SmoothScroll.ScrollBy(CastScroller, 640);

    private void OnMediaInfoScrollLeft(object sender, RoutedEventArgs e) =>
        SmoothScroll.ScrollBy(MediaInfoScroller, -720);

    private void OnMediaInfoScrollRight(object sender, RoutedEventArgs e) =>
        SmoothScroll.ScrollBy(MediaInfoScroller, 720);

    // —— 资源（同一部片的多个来源）——

    /// <summary>
    /// 详情页「资源」：核心用详情标题跨源找回同一部片，去重规则和搜索一样。
    /// 电影 / 单集的行就是精确版本；剧集容器仍然用于换源浏览。
    /// </summary>
    private async Task LoadSourcesAsync()
    {
        var core = AppServices.Instance.Core;
        if (core is null)
        {
            return;
        }

        var result = await Task.Run(() => core.ItemSources(_itemId)).ConfigureAwait(true);
        if (!result.Ok || result.Data is null)
        {
            SourcesSection.Visibility = Visibility.Collapsed;
            return;
        }

        var rows = PrivacySourceRules.FilterVersions(
            result.Data, _itemId, AppServices.Instance.Settings.PrivacySources, LivePrivateSessionId());
        if (rows.Count == 0)
        {
            SourcesSection.Visibility = Visibility.Collapsed;
            return;
        }
        _sourceRows = rows;

        if (IsLeafKind(_detail?.Kind))
        {
            _versionCache[_itemId] = rows;
            ApplyVersionRows(_itemId, rows);
            UpdateVersionUi();
        }

        RenderSources(rows);
        Trace.Write($"sources id={_itemId} count={rows.Count}");

        // 「资源」一到就能判断别的源有没有看得更多；剧集要再找同一集。
        _ = ApplySourceProgressAsync();
    }

    /// <summary>「资源」行：当前 / 不可用标签、分辨率 chip（缺省退版本标签）、这一份资源的精确进度。</summary>
    private void RenderSources(List<ItemSourceDto> rows)
    {
        var current = PlayItemId;
        var bestId = rows.FirstOrDefault(row => row.Available)?.ItemId;
        SourcesList.ItemsSource = rows.Select(row =>
        {
            var active = row.ItemId == current;
            var badge = !row.Available
                ? "不可用"
                : active
                    ? "当前"
                    : row.ItemId == bestId ? "推荐" : "";
            // 下行左侧 chip：分辨率优先，缺省退版本标签（网盘文件名等）。
            var chip = DisplayResolution.Readable(row.Resolution);
            if (string.IsNullOrWhiteSpace(chip))
            {
                chip = string.IsNullOrWhiteSpace(row.Label) ? null : row.Label;
            }

            return new SourceCardView
            {
                Id = row.ItemId,
                Name = row.SourceName,
                Chip = chip ?? "",
                ChipVisibility = string.IsNullOrWhiteSpace(chip)
                    ? Visibility.Collapsed
                    : Visibility.Visible,
                Progress = row.Progress is > 0.01 and < 0.995
                    ? $"看过 {row.Progress:P0}"
                    : row.Progress >= 0.995 ? "已看完" : "未看",
                Badge = badge,
                BadgeVisibility = badge.Length > 0 ? Visibility.Visible : Visibility.Collapsed,
                BadgeBrush = (System.Windows.Media.Brush)FindResource(
                    active ? "AccentInkBrush" : row.Available ? "MutedBrush" : "FaintBrush"),
                BadgeBackground = (System.Windows.Media.Brush)FindResource(
                    active ? "AccentSoftBrush" : "ChipBrush"),
                BorderBrush = (System.Windows.Media.Brush)FindResource(
                    active ? "AccentInkBrush" : "LineBrush"),
                BorderThickness = new Thickness(active ? 1.5 : 1),
                ToolTip = row.Available ? null : row.Label,
            };
        }).ToList();

        // 只有一张卡时左右箭头没意义，藏起来。
        var scrollable = rows.Count > 1;
        SourcesLeftButton.Visibility = scrollable ? Visibility.Visible : Visibility.Collapsed;
        SourcesRightButton.Visibility = scrollable ? Visibility.Visible : Visibility.Collapsed;

        SourcesCount.Text = rows.Count > 1 ? $"已找到 {rows.Count} 个资源" : "";
        SourcesSection.Visibility = Visibility.Visible;
    }

    private void OnSourceClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: string id } || string.IsNullOrWhiteSpace(id))
        {
            return;
        }

        // 电影 / 视频 / 单集：点哪张卡就选哪一版，不跳详情、也不自动起播。
        if (IsLeafKind(_detail?.Kind))
        {
            var row = _versionRows.FirstOrDefault(item => item.ItemId == id)
                      ?? _sourceRows.FirstOrDefault(item => item.ItemId == id);
            if (row is { Available: true })
            {
                SelectVersion(row);
            }
            return;
        }

        // 剧集容器：卡片是「别的源里的这部剧」，仍然进那个源的详情。
        if (id == _itemId)
        {
            return;
        }

        NavigationService?.Navigate(new SeriesPage(id));
    }


    private void OnSourcesScrollLeft(object sender, RoutedEventArgs e) =>
        SmoothScroll.ScrollBy(SourcesScroller, -520);

    private void OnSourcesScrollRight(object sender, RoutedEventArgs e) =>
        SmoothScroll.ScrollBy(SourcesScroller, 520);

    /// <summary>资源卡片：源名 + 标记（上行），分辨率 chip（缺省退版本标签）+ 进度（下行），当前源描边。</summary>
    private sealed record SourceCardView
    {
    public required string Id { get; init; }
    public required string Name { get; init; }
    public required string Chip { get; init; }
        public required Visibility ChipVisibility { get; init; }
        public required string? ToolTip { get; init; }
        public required string Progress { get; init; }
        public required string Badge { get; init; }
        public required Visibility BadgeVisibility { get; init; }
        public required System.Windows.Media.Brush BadgeBrush { get; init; }
        public required System.Windows.Media.Brush BadgeBackground { get; init; }
        public required System.Windows.Media.Brush BorderBrush { get; init; }
        public required Thickness BorderThickness { get; init; }
    }

    // —— 链接 ——

    private void OnTmdbClick(object sender, MouseButtonEventArgs e)
    {
        if (_detail is not { } detail || string.IsNullOrWhiteSpace(detail.TmdbId))
        {
            return;
        }

        var isSeries = detail.Kind is "series" or "tv" or "season" or "episode";
        var url = $"https://www.themoviedb.org/{(isSeries ? "tv" : "movie")}/" +
                  detail.TmdbId.Trim();
        OpenExternal(url);
    }

    private void OnImdbClick(object sender, MouseButtonEventArgs e)
    {
        if (_detail is not { } detail || string.IsNullOrWhiteSpace(detail.ImdbId))
        {
            return;
        }

        OpenExternal($"https://www.imdb.com/title/{detail.ImdbId.Trim()}/");
    }

    private static void OpenExternal(string url)
    {
        System.Diagnostics.Process.Start(
            new System.Diagnostics.ProcessStartInfo(url) { UseShellExecute = true });
    }

    private void OnDoubanClick(object sender, MouseButtonEventArgs e)
    {
        var title = MediaText.Clean(_detail?.Title);
        if (string.IsNullOrWhiteSpace(title) || title == "(未命名)")
        {
            return;
        }

        var url = "https://search.douban.com/movie/subject_search?search_text=" +
                  Uri.EscapeDataString(title);
        System.Diagnostics.Process.Start(
            new System.Diagnostics.ProcessStartInfo(url) { UseShellExecute = true });
    }

    // —— 演职人员 ——

    private async Task LoadPeopleAsync()
    {
        if (AppServices.Instance.Core is not { } core)
        {
            return;
        }

        var result = await Task.Run(() => core.People(_itemId)).ConfigureAwait(true);
        var people = result.Ok ? result.Data ?? new List<PersonDto>() : new List<PersonDto>();
        Trace.Write($"people id={_itemId} ok={result.Ok} n={people.Count} err={result.Error}");

        ApplyPeople(people);
    }

    /// <summary>演职人员上屏；缓存命中时也走这里，网络请求只在上面的方法里。</summary>
    private void ApplyPeople(List<PersonDto> people)
    {
        _people = people;

        if (people.Count == 0)
        {
            CastSection.Visibility = Visibility.Collapsed;
            return;
        }

        var cards = people.Select(person => new CastCard
        {
            PersonId = person.Id,
            Name = person.Name,
            Role = person.Role ?? "",
            Job = person.Job ?? "",
            PosterPath = person.ImagePath,
            Initial = Palette.InitialOf(person.Name),
        }).ToList();

        foreach (var card in cards)
        {
            card.UseGradient(card.Name);
        }

        CastList.ItemsSource = cards;
        CastSection.Visibility = Visibility.Visible;

        _ = Task.WhenAll(cards.Select(c => c.ApplyPosterAsync(c.PosterPath)));
    }

    // —— 媒体信息 ——

    private async Task LoadMediaInfoAsync()
    {
        var id = PlayItemId;
        if (string.IsNullOrEmpty(id) || AppServices.Instance.Core is not { } core)
        {
            return;
        }

        // 网盘：详情页不取直链、不探远程；点播放时核心才解析这一份资源，
        // 续播点也由那时返回的播放源给出。
        if (VersionPrefs.IsCloudItem(id))
        {
            if (PlayItemId == id)
            {
                UpdateTrackButtons(null);
                UpdateVersionUi();
            }
            return;
        }

        // 上一次还在取：记下最新目标，等它结束后补跑。
        // 直接丢弃会让切季后的新季媒体信息 / 续播时间永远停在上一季。
        if (_mediaInfoLoading)
        {
            _mediaInfoPending = id;
            return;
        }

        if (!_mediaInfoCache.TryGetValue(id, out var info))
        {
            _mediaInfoLoading = true;
            try
            {
                // 媒体信息（轨道清单）和播放源（续播点）一次取全：核心里两者
                // 读的是同一份数据（飞牛 `/play/info` + `/stream`），比分开取少一轮。
                var bundle = await Task.Run(() => core.MediaBundle(id)).ConfigureAwait(true);

                var playCandidate = bundle.Ok ? bundle.Data?.Play : null;
                var bundleSourceId = PrivacySourceRules.SourceIdOfItem(playCandidate?.ItemId ?? id);
                var livePrivateId = LivePrivateSessionId();
                var bundleAllowed = !AppServices.Instance.IsPrivateSource(bundleSourceId) ||
                    (livePrivateId is not null && bundleSourceId == livePrivateId &&
                     PrivacySourceRules.SourceIdOfItem(id) == livePrivateId);
                info = bundleAllowed ? bundle.Data?.Info : null;
                var play = bundleAllowed ? playCandidate : null;
                _mediaInfoCache[id] = info;
                _resumeCache[id] = play?.PositionSeconds ?? 0;
                _durationCache[id] = play?.DurationSeconds ?? 0;

                Trace.Write($"media bundle id={id} ok={bundle.Ok} err={bundle.Error} " +
                            $"video={info?.Video is not null} audios={info?.Audios.Count} " +
                            $"subs={info?.Subtitles.Count} resume={_resumeCache[id]}");
            }
            finally
            {
                _mediaInfoLoading = false;
            }
        }

        // 读的过程中切了季，就等新的那次请求。
        if (PlayItemId == id)
        {
            _resumeSeconds = _resumeCache.TryGetValue(id, out var resume) ? resume : 0;
            ApplyMergedResume();
            UpdatePlayButton();
            UpdateVersionUi();
            UpdateTrackButtons(info);
            RenderMediaInfo(info);
            UpdateLocation(info);
        }

        // 等待期间又换了目标：用最新目标补跑一次（只补一次，pending 随即清空）。
        var pending = _mediaInfoPending;
        _mediaInfoPending = null;
        if (pending is not null && pending != id)
        {
            await LoadMediaInfoAsync().ConfigureAwait(true);
        }
    }

    /// <summary>
    /// 详情页「文件信息」：电影 / 单集给完整文件路径 + 文件大小 + 添加日期；
    /// 剧集 / 季的「位置」是目录，大小 / 日期不显示（拿某一集的数据会误导）。
    /// 飞牛、Emby 和本地源都走 `MediaInfo`。
    /// </summary>
    private void UpdateLocation(MediaInfoDto? info)
    {
        var path = info?.Path?.Trim();
        if (string.IsNullOrEmpty(path))
        {
            LocationSection.Visibility = Visibility.Collapsed;
            LocationText.Text = string.Empty;
            FileSizeText.Text = string.Empty;
            FileAddedText.Text = string.Empty;
            return;
        }

        var kind = (_detail?.Kind ?? string.Empty).ToLowerInvariant();
        var isFile = kind is "movie" or "video" or "episode";
        if (!isFile)
        {
            path = DirectoryOf(path);
        }

        // WPF 的 TextWrapping 不会在长路径（没有空格）里断行，分隔符后补零宽空格。
        LocationText.Text = path.Replace("/", "/\u200B").Replace("\\", "\\\u200B");
        LocationSection.Visibility = Visibility.Visible;

        var size = isFile ? info?.SizeBytes : null;
        FileSizeText.Text = size is > 0 ? FormatFileSize(size.Value) : string.Empty;
        FileSizeRow.Visibility = string.IsNullOrEmpty(FileSizeText.Text)
            ? Visibility.Collapsed
            : Visibility.Visible;

        var added = isFile ? info?.AddedAt : null;
        FileAddedText.Text = added is > 0
            ? DateTimeOffset.FromUnixTimeSeconds(added.Value).LocalDateTime.ToString("yyyy-MM-dd")
            : string.Empty;
        FileAddedRow.Visibility = string.IsNullOrEmpty(FileAddedText.Text)
            ? Visibility.Collapsed
            : Visibility.Visible;

        Trace.Write($"fileinfo kind={kind} raw={info?.Path ?? "-"} shown={path} " +
                    $"size={size?.ToString() ?? "-"} added={added?.ToString() ?? "-"}");
    }

    /// <summary>字节 → `49.7 GB`（1024 进制，和资源管理器一致）。</summary>
    private static string FormatFileSize(long bytes)
    {
        string[] units = { "B", "KB", "MB", "GB", "TB" };
        double value = bytes;
        var unit = 0;
        while (value >= 1024 && unit < units.Length - 1)
        {
            value /= 1024;
            unit++;
        }
        return unit == 0 ? $"{value:0} {units[unit]}" : $"{value:0.0} {units[unit]}";
    }

    /// <summary>
    /// 取目录：NAS 的 POSIX 路径保持 `/`（Windows 的 `Path.GetDirectoryName`
    /// 会把分隔符全换成 `\`，显示成 `\vol02\...`），本地 Windows 路径才交给 `Path`。
    /// </summary>
    private static string DirectoryOf(string path)
    {
        if (path.StartsWith('/'))
        {
            var trimmed = path.TrimEnd('/');
            var slash = trimmed.LastIndexOf('/');
            return slash > 0 ? trimmed[..slash] : path;
        }

        var directory = Path.GetDirectoryName(path);
        return string.IsNullOrEmpty(directory) ? path : directory;
    }

    private void RenderMediaInfo(MediaInfoDto? info)
    {
        MediaInfoPanel.Children.Clear();
        _trackCards.Clear();

        if (info?.Video is { } video)
        {
            var rows = new List<(string Key, string Value)>
            {
                ("标题", video.Title ?? ""),
                ("编码", video.Codec ?? ""),
                ("分辨率", video.Width is > 0 && video.Height is > 0
                    ? $"{video.Width} x {video.Height}"
                    : ""),
                ("帧率", video.FrameRate is > 0 ? $"{video.FrameRate:0.##} fps" : ""),
                ("比特率", FormatBitRate(video.BitRate)),
                ("动态范围", video.ColorRange ?? (video.DolbyVision ? "DV" : "")),
                ("配置", video.Profile ?? ""),
                ("等级", video.Level is { } level ? level.ToString("0.###") : ""),
                ("长宽比", video.AspectRatio ?? ""),
                ("交错", video.Interlaced is { } interlaced ? (interlaced ? "是" : "否") : ""),
                ("位深", video.BitDepth is > 0 ? $"{video.BitDepth} bit" : ""),
                ("像素格式", video.PixelFormat ?? ""),
            };

            MediaInfoPanel.Children.Add(BuildInfoCard("\uE714", "视频", rows));
        }

        // 每条音轨一张卡：当前轨打勾，点卡片直接切过去（同时联动顶部的音轨按钮）。
        var audios = info?.Audios ?? new List<AudioInfoDto>();

        for (var i = 0; i < audios.Count; i++)
        {
            var audio = audios[i];
            var rows = new List<(string Key, string Value)>
            {
                ("标题", audio.Title ?? ""),
                ("语言", audio.Language ?? "--"),
                ("编码", audio.Codec ?? ""),
                ("配置", audio.Profile ?? ""),
                ("布局", audio.Layout ?? ""),
                ("声道", audio.Channels is > 0 ? $"{audio.Channels} ch" : ""),
                ("采样率", audio.SampleRate is > 0 ? $"{audio.SampleRate} Hz" : ""),
                ("比特率", FormatBitRate(audio.BitRate)),
                ("默认", audio.IsDefault ? "是" : "否"),
                ("外部", audio.IsExternal ? "是" : "否"),
            };

            var index = i;
            var card = BuildInfoCard(
                "\uE8D6",
                "音频",
                rows,
                index == AudioIndex(audios),
                onPick: () => SelectAudioTrack(index));
            MediaInfoPanel.Children.Add(card);
            _trackCards.Add((false, index, card));
        }

        // 每条字幕一张卡，当前选中的打勾（和详情页字幕按钮同一套解析规则）。
        var subtitles = info?.Subtitles ?? new List<SubtitleInfoDto>();
        if (subtitles.Count > 0)
        {
            var current = TrackPrefs.ResolveSubtitle(_playTargetId ?? _itemId, subtitles);

            for (var i = 0; i < subtitles.Count; i++)
            {
                var subtitle = subtitles[i];
                var rows = new List<(string Key, string Value)>
                {
                    ("语言", subtitle.Language ?? "--"),
                    ("标题", subtitle.Title ?? ""),
                    ("编码", subtitle.Codec ?? ""),
                    ("格式", subtitle.Format ?? ""),
                    ("图形字幕", subtitle.IsBitmap ? "是" : "否"),
                    ("外部", subtitle.IsExternal ? "是" : "否"),
                    ("默认", subtitle.IsDefault ? "是" : "否"),
                };

                var index = i;
                var card = BuildInfoCard(
                    string.Empty,
                    TrackPrefs.SubtitleName(subtitle, i + 1),
                    rows,
                    index == current,
                    SubtitleGlyph(),
                    () => SelectSubtitleTrack(index));
                MediaInfoPanel.Children.Add(card);
                _trackCards.Add((true, index, card));
            }
        }

        // 标题带上选中集的集号：信息属于哪一集一眼可见（电影没有集号就不带）。
        var selectedTile = _episodeTiles.FirstOrDefault(t => t.Id == _playTargetId);
        MediaInfoTitle.Text = MediaInfoPanel.Children.Count == 0
            ? "媒体信息"
            : selectedTile is not null
                ? $"媒体信息 · {selectedTile.Badge} · {MediaInfoPanel.Children.Count} 条轨道"
                : $"媒体信息 · {MediaInfoPanel.Children.Count} 条轨道";

        MediaInfoSection.Visibility = MediaInfoPanel.Children.Count > 0
            ? Visibility.Visible
            : Visibility.Collapsed;
    }

    /// <summary>切音轨：卡片点击和顶部菜单都走这里，勾选与按钮文案一起更新。</summary>
    private void SelectAudioTrack(int index)
    {
        if (_tracks is not { } info || index < 0 || index >= info.Audios.Count)
        {
            return;
        }

        TrackPrefs.SetAudio(_playTargetId ?? _itemId, index);
        UpdateTrackButtons(info);
        RenderMediaInfo(info);
    }

    /// <summary>切字幕：单选，点哪条就只勾哪条。</summary>
    private void SelectSubtitleTrack(int index)
    {
        if (_tracks is not { } info || index < 0 || index >= info.Subtitles.Count)
        {
            return;
        }

        TrackPrefs.SetSubtitle(_playTargetId ?? _itemId, index);
        UpdateTrackButtons(info);
        RenderMediaInfo(info);
    }

    /// <summary>
    /// 截图巡检用：对轨道卡发一次真实的 `MouseLeftButtonUp`（走点击绑定的那条路），
    /// 验证卡片确实可点、单选、以及和顶部按钮联动。
    /// </summary>
    public bool PickTrackForShot(string kind, int index)
    {
        var isSubtitle = kind != "audio";
        var entry = _trackCards.FirstOrDefault(t => t.IsSubtitle == isSubtitle && t.Index == index);
        if (entry.Card is not { } card)
        {
            return false;
        }

        try
        {
            card.RaiseEvent(new MouseButtonEventArgs(Mouse.PrimaryDevice, Environment.TickCount,
                MouseButton.Left)
            {
                RoutedEvent = UIElement.MouseLeftButtonUpEvent,
            });
            return true;
        }
        catch (Exception ex)
        {
            Trace.Write($"pick track raise failed {ex.Message}");
            return false;
        }
    }

    /// <summary>截图巡检用：把媒体信息横向行滚一段，好让右边的卡片进画面。</summary>
    public void ScrollMediaInfoForShot(double offset) => SmoothScroll.ScrollBy(MediaInfoScroller, offset);

    /// <summary>当前音轨下标：手动选过听手动，否则服务器默认轨，再不行第一条。</summary>
    private int AudioIndex(List<AudioInfoDto> audios)
    {
        if (audios.Count == 0)
        {
            return -1;
        }

        if (TrackPrefs.Audio(_playTargetId ?? _itemId) is { } chosen
            && chosen >= 0 && chosen < audios.Count)
        {
            return chosen;
        }

        var standard = audios.FindIndex(a => a.IsDefault);
        return standard >= 0 ? standard : 0;
    }

    /// <summary>字幕卡的小图标：和动作按钮一样画「方框 + 两条字幕条」。</summary>
    private FrameworkElement SubtitleGlyph()
    {
        var stroke = (Brush)FindResource("MutedBrush");
        var canvas = new Canvas { Width = 20, Height = 18 };

        var frame = new System.Windows.Shapes.Rectangle
        {
            Width = 18,
            Height = 14,
            RadiusX = 3.5,
            RadiusY = 3.5,
            Stroke = stroke,
            StrokeThickness = 1.6,
        };
        Canvas.SetLeft(frame, 1);
        Canvas.SetTop(frame, 2);
        canvas.Children.Add(frame);

        for (var i = 0; i < 2; i++)
        {
            var bar = new System.Windows.Shapes.Rectangle
            {
                Width = i == 0 ? 6.4 : 3.4,
                Height = 3.2,
                RadiusX = 1.2,
                RadiusY = 1.2,
                Fill = stroke,
            };
            Canvas.SetLeft(bar, i == 0 ? 4.2 : 12.4);
            Canvas.SetTop(bar, 10);
            canvas.Children.Add(bar);
        }

        return new Viewbox
        {
            Width = 17,
            Height = 15,
            VerticalAlignment = VerticalAlignment.Center,
            Child = canvas,
        };
    }

    /// <summary>一张「视频 / 音频」卡：标题 + 键值行，空值整行跳过。</summary>
    private Border BuildInfoCard(
        string icon,
        string title,
        IEnumerable<(string Key, string Value)> rows,
        bool active = false,
        FrameworkElement? iconVisual = null,
        Action? onPick = null)
    {
        var body = new StackPanel();

        var header = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 0, 0, 6) };

        if (iconVisual is not null)
        {
            iconVisual.Margin = new Thickness(0, 0, 10, 0);
            header.Children.Add(iconVisual);
        }
        else
        {
            header.Children.Add(new TextBlock
            {
                Text = icon,
                FontFamily = (FontFamily)FindResource("IconFont"),
                FontSize = 14,
                Foreground = (Brush)FindResource("MutedBrush"),
                VerticalAlignment = VerticalAlignment.Center,
                Margin = new Thickness(0, 0, 10, 0),
            });
        }
        header.Children.Add(new TextBlock
        {
            Text = title,
            FontSize = 14.5,
            FontWeight = FontWeights.SemiBold,
            Foreground = (Brush)FindResource("TextBrush"),
            VerticalAlignment = VerticalAlignment.Center,
        });

        if (active)
        {
            header.Children.Add(new TextBlock
            {
                Text = "\uE73E",
                FontFamily = (FontFamily)FindResource("IconFont"),
                FontSize = 12,
                Foreground = (Brush)FindResource("TextBrush"),
                VerticalAlignment = VerticalAlignment.Center,
                Margin = new Thickness(10, 0, 0, 0),
            });
        }

        body.Children.Add(header);

        foreach (var (key, value) in rows)
        {
            if (string.IsNullOrWhiteSpace(value))
            {
                continue;
            }

            var line = new Grid { Margin = new Thickness(0, 7, 0, 0) };
            line.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            line.ColumnDefinitions.Add(new ColumnDefinition
            {
                Width = new GridLength(1, GridUnitType.Star),
            });

            var keyText = new TextBlock
            {
                Text = key,
                FontSize = 12.5,
                Foreground = (Brush)FindResource("MutedBrush"),
                MinWidth = 84,
                VerticalAlignment = VerticalAlignment.Center,
            };
            Grid.SetColumn(keyText, 0);
            line.Children.Add(keyText);

            var valueText = new TextBlock
            {
                Text = value,
                FontSize = 12.5,
                Foreground = (Brush)FindResource("TextBrush"),
                HorizontalAlignment = HorizontalAlignment.Right,
                TextTrimming = TextTrimming.CharacterEllipsis,
                VerticalAlignment = VerticalAlignment.Center,
            };
            Grid.SetColumn(valueText, 1);
            line.Children.Add(valueText);

            body.Children.Add(line);
        }

        var card = new Border
        {
            // 半透明压色：让背后的氛围光透上来，不是一块全黑 / 全白。
            Background = (Brush)FindResource("InfoCardBrush"),
            CornerRadius = new CornerRadius(12),
            Padding = new Thickness(18, 16, 18, 16),
            Margin = new Thickness(0, 0, 18, 18),
            Width = 320,
            HorizontalAlignment = HorizontalAlignment.Left,
            Child = body,
        };

        if (onPick is not null)
        {
            // 整张卡都能点：改一下背景告诉用户这是可选中的。
            card.Cursor = Cursors.Hand;
            card.MouseLeftButtonUp += (_, e) =>
            {
                onPick();
                e.Handled = true;
            };
            card.MouseEnter += (_, _) => card.Background = (Brush)FindResource("InfoCardHoverBrush");
            card.MouseLeave += (_, _) => card.Background = (Brush)FindResource("InfoCardBrush");
        }

        return card;
    }

    private static string FormatBitRate(long? bits) => bits is > 0
        ? bits >= 1_000_000
            ? $"{bits.Value / 1_000_000.0:0.##} Mbps"
            : $"{bits.Value / 1000.0:0.##} Kbps"
        : "";

    private void OnBackClick(object sender, RoutedEventArgs e)
    {
        if (NavigationService?.CanGoBack == true)
        {
            NavigationService.GoBack();
        }
    }

    private void OnKeyDown(object sender, System.Windows.Input.KeyEventArgs e)
    {
        if (e.Key == System.Windows.Input.Key.Escape)
        {
            OnBackClick(sender, e);
            e.Handled = true;
        }
    }

    /// <summary>
    /// 集号：核心已经解析好（服务器的 episode_number 优先，没有就从文件名认），
    /// 这里只在最后兜底按顺序编号。
    /// </summary>
    private static int? EpisodeNumberOf(MediaItemDto item) => item.EpisodeNumber;

    /// <summary>文件名当标题没用，显示「第 N 集」；刮削好的单集保留自己的名字。</summary>
    private static string EpisodeTitle(MediaItemDto item, int number)
    {
        var raw = (item.Title ?? string.Empty).Trim();
        if (raw.Length == 0 || MediaText.LooksLikeFileName(raw))
        {
            return $"第 {number} 集";
        }
        if (!string.IsNullOrWhiteSpace(item.ParentTitle) &&
            string.Equals(raw, item.ParentTitle.Trim(), StringComparison.OrdinalIgnoreCase))
        {
            return $"第 {number} 集";
        }
        return MediaText.TrimExtension(raw);
    }

    /// <summary>「1 小时 38 分钟」这种长时长，详情页顶部用。</summary>
    private static string FormatRuntime(long seconds) => MediaText.Runtime(seconds);

    private static string FormatDuration(long? seconds) => seconds is > 0
        ? TimeSpan.FromSeconds(seconds.Value).ToString(seconds >= 3600 ? @"h\:mm\:ss" : @"m\:ss")
        : "";

    /// <summary>「S2 1-100」这种快捷选集段的按钮数据；区间按季各算各的。</summary>
    private sealed class EpisodeRangeChip
    {
        public EpisodeRangeChip(int seasonNumber, int from, int to, bool active)
        {
            SeasonNumber = seasonNumber;
            From = from;
            To = to;
            Active = active;
            Title = seasonNumber > 0 ? $"S{seasonNumber} {from}-{to}" : $"{from}-{to}";
        }

        public int SeasonNumber { get; }
        public int From { get; }
        public int To { get; }
        public string Title { get; }
        public bool Active { get; set; }
    }

    private sealed class SeasonChip
    {
        public SeasonChip(string id, string title, bool active, int seasonNumber)
        {
            Id = id;
            Title = title;
            Active = active;
            SeasonNumber = seasonNumber;
        }

        public string Id { get; }
        public string Title { get; }
        public bool Active { get; set; }
        /// <summary>服务器给的季号；跨季列表按它同步选择器。0 表示未知。</summary>
        public int SeasonNumber { get; }
    }

    /// <summary>点头像进这个人的作品页。</summary>
    private void OnCastClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: string id } || string.IsNullOrEmpty(id))
        {
            return;
        }

        var name = (sender as FrameworkElement)?.DataContext is CastCard card
            ? card.Name
            : "演职人员";

        NavigationService?.Navigate(new PersonPage(id, name));
    }

    private sealed class CastCard : CardVisual
    {
        public string PersonId { get; init; } = "";
        public string Name { get; init; } = "";
        public string Role { get; init; } = "";
        public string Job { get; init; } = "";
        public string Initial { get; init; } = "";
        public string? PosterPath { get; init; }

        public Visibility RoleVisibility => string.IsNullOrWhiteSpace(Role)
            ? Visibility.Collapsed
            : Visibility.Visible;

        public Visibility JobVisibility => string.IsNullOrWhiteSpace(Job)
            ? Visibility.Collapsed
            : Visibility.Visible;
    }

    private sealed class EpisodeTile : CardVisual
    {
        private bool _isActive;

        /// <summary>选中的集：描边 + 集号强调色，和播放按钮的集号对应。</summary>
        public bool IsActive
        {
            get => _isActive;
            set
            {
                if (_isActive == value)
                {
                    return;
                }

                _isActive = value;
                Raise(nameof(IsActive));
            }
        }

        /// <summary>在整行里的序号（1 起）：滚动、跳段都按它定位。</summary>
        public int Number { get; set; }
        /// <summary>这一集自己的季号（0 表示未分季目录）。</summary>
        public int SeasonNumber { get; init; }
        /// <summary>这一集在本季里的集号；标题和续播显示用。</summary>
        public int EpisodeNumber { get; init; }
        public string Id { get; init; } = "";
        public string Title { get; init; } = "";
        public string Badge { get; init; } = "";
        public string Duration { get; init; } = "";

        /// <summary>这一集的片长（秒）；飞牛播放源不给 duration 时用它换算。</summary>
        public long RuntimeSeconds { get; init; }
        public string? Resolution { get; init; }
        public string Initial { get; init; } = "";
        public string? PosterPath { get; init; }

        private double _progress;

        /// <summary>这一集的观看进度（0–1）。</summary>
        public double Progress
        {
            get => _progress;
            set
            {
                _progress = value;
                Raise(nameof(Progress));
            }
        }

        private double _progressWidth;

        /// <summary>细进度条的宽度（px）。</summary>
        public double ProgressWidth
        {
            get => _progressWidth;
            set
            {
                _progressWidth = value;
                Raise(nameof(ProgressWidth));
            }
        }

        private Visibility _progressVisibility = Visibility.Collapsed;

        /// <summary>细进度条可见性：没开始（≤1%）和已看完（≥99.5%）都不画。</summary>
        public Visibility ProgressVisibility
        {
            get => _progressVisibility;
            set
            {
                _progressVisibility = value;
                Raise(nameof(ProgressVisibility));
            }
        }

        private bool _isWatched;

        /// <summary>
        /// 已看状态（服务器标记 Emby / 飞牛 watched，或进度 ≥ 99.5%）；起播时
        /// 跟着选集带进播放窗，播放窗画同一个角标。详情页「标记已看」钮落地后
        /// 就地置位（基类 INotifyPropertyChanged）：「已看」角标跟着钮一起变，
        /// 不重拉集列表。
        /// </summary>
        public bool IsWatched
        {
            get => _isWatched;
            set
            {
                if (_isWatched == value)
                {
                    return;
                }

                _isWatched = value;
                Raise(nameof(IsWatched));
                Raise(nameof(WatchedVisibility));
            }
        }

        /// <summary>「已看」角标可见性：随 IsWatched 联动。</summary>
        public Visibility WatchedVisibility => _isWatched ? Visibility.Visible : Visibility.Collapsed;

        /// <summary>
        /// 详情页「标记已看」钮落地后就地翻这一集的已看态：角标跟着钮变；
        /// 标记时进度条按看完收起（看完的集不画进度条，由角标表达），取消时
        /// 归零——核心的取消已看就是进度归零，留着旧值会让卡片看着还在看。
        /// </summary>
        public void ApplyWatched(bool watched)
        {
            IsWatched = watched;
            Progress = watched ? 1 : 0;
            ProgressWidth = Math.Max(0, (TileWidth - 8) * (watched ? 1 : 0));
            ProgressVisibility = Visibility.Collapsed;
        }
    }
}
