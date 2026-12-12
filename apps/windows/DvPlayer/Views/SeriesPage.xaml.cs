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

    /// <summary>这一季服务器说有多少集（首屏可能只拿到一页）。</summary>
    private int _episodeTotal;

    /// <summary>当前视口 / 续播所在的季与集号，用来同步季选择器和区间高亮。</summary>
    private int _activeSeason;
    private int _activeEpisode;

    /// <summary>点过快捷选集段：高亮跟着点的那段走（季号 0 也是有效季）；没点过跟续播点。</summary>
    private bool _rangePicked;
    private readonly List<EpisodeRangeChip> _rangeChips = new();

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
    /// 集列表是否加载完成（item 269 W2）：补页循环自然退出（短页 / 空页 / 失败兜底 /
    /// 本页无新条目）或「首页即全量、补页未启动」时置位。段按钮只在完成后构建，
    /// 长剧加载期间不出段按钮、段边界也不随批次变；任何整页重渲染都重置回未完成。
    /// EnsureEpisodesAsync 是完成后的补充取数，不会把标志重置回去。
    /// </summary>
    private bool _episodesLoadComplete;

    /// <summary>
    /// 等补全选集的播放窗（item 269 W5）：补页未完成时起播，窗口拿到的只是部分列表；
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
    /// 顶栏底色滚动感知（item 222）：hero（HeroRoot，最小 470 的大图 + 标题区）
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
    public bool SyncTopBarBackgroundState() => _topBarBand.Sync();

    /// <summary>片长（秒），按条目缓存；跨源合并进度时换算位置用。</summary>
    private readonly Dictionary<string, long> _durationCache = new();

    /// <summary>同一部片在其它源里的最大进度（0–1）。</summary>
    private double _sourcesMaxProgress;

    /// <summary>Trakt 上记的播放进度（0–1）；电影换设备 / 换源时用来补续播点。</summary>
    private double? _traktProgress;

    /// <summary>其它源「同一集」的最大进度（0–1）。剧集在「资源」里只有整剧进度。</summary>
    private double? _crossEpisodeProgress;

    /// <summary>详情页「资源」的原始行：找同集时要知道每个源的剧条目 id。</summary>
    private List<ItemSourceDto> _sourceRows = new();

    /// <summary>合并后要覆盖的起播位置：null = 用源自己的，0 = 别的源已看完（从头播）。</summary>
    private long? _mergedStart;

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
        // 顶栏底色滚动感知（item 222）：hero 滚过一大半（阈值见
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
            // 窗口改尺寸 hero 高度也会变：阈值跟着重判（item 222）。
            _topBarBand.Reevaluate();
        };
        Unloaded += (_, _) => ThemeService.Changed -= OnThemeChanged;
        KeyDown += OnKeyDown;
    }

    /// <summary>hero 上现在有没有图（有的话文字用白字，浅色再补黑纱）。</summary>
    private bool _heroOnImage;
    /// <summary>当前详情图的主色，切主题时按深浅重算氛围 wash 用。</summary>
    private Color? _ambientColor;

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
        }

        BuildTags();
    }

    private static SolidColorBrush White(byte alpha) =>
        new(Color.FromArgb(alpha, 0xFF, 0xFF, 0xFF));

    /// <summary>截图巡检用：往下滚一段，把集行露出来。</summary>
    public void ScrollByForShot(double offset) => PageScroll.ScrollToVerticalOffset(offset);

    /// <summary>滚动容器 / hero 高度（自检钩子用）：--scroll-burst 连拍阈值
    /// 穿越帧、按几何定位顶栏带用（item 261 白线排查）。</summary>
    public ScrollViewer ScrollForShot() => PageScroll;

    public double HeroHeightForShot() => HeroRoot.ActualHeight;

    /// <summary>截图巡检用：点「1-30 / 31-60 …」里某一段，验证会滚到那一段。</summary>
    public Task ClickRangeForShotAsync(int from) =>
        _rangeChips.FirstOrDefault(c => c.From == from) is { } chip
            ? JumpToRangeAsync(chip)
            : Task.CompletedTask;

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

    private async void OnLoaded(object sender, RoutedEventArgs e)
    {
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
        var childTotal = hasChildren && listed.Ok ? listed.Data?.Total ?? kids.Count : kids.Count;

        Trace.Write($"detail id={_itemId} ok={detail.Ok} title={_detail?.Title} " +
                    $"backdrop={_detail?.BackdropPath is not null} poster={_detail?.PosterPath is not null} " +
                    $"seasons={_detail?.SeasonCount} eps={_detail?.LocalEpisodeCount} " +
                    $"children={kids.Count}/{childTotal} detailMs={detailMs} childrenMs={clock.ElapsedMilliseconds}" +
                    (detail.Ok ? "" : $" err={detail.Error}"));

        var seasons = kids.Where(k => k.Kind == "season").OrderBy(k => k.SeasonNumber ?? 0).ToList();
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
            var allTotal = all.Ok ? all.Data?.Total ?? allItems.Count : allItems.Count;

            if (all.Ok && allItems.Any(k => k.Kind == "episode"))
            {
                Trace.Write($"cross season id={_itemId} ok={all.Ok} " +
                            $"seasons={seasons.Count} eps={allItems.Count}/{allTotal} " +
                            $"maxProgress={allItems.Select(i => i.Progress).DefaultIfEmpty(0).Max():P0}");
                _crossSeason = true;
                _episodesAreFlat = false;
                _episodesError = null;
                _episodesParentId = _itemId;
                await RenderEpisodesAsync(allItems, allTotal).ConfigureAwait(true);

                if (allItems.Count < allTotal)
                {
                    _ = FillEpisodesAsync(_itemId, 2);
                }
                else
                {
                    // 首页即全量、补页未启动：加载完成（item 269 W2）。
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
        await RenderEpisodesAsync(kids, childTotal).ConfigureAwait(true);

        if (kids.Count < childTotal)
        {
            _ = FillEpisodesAsync(_itemId, 2);
        }
        else
        {
            // 首页即全量、补页未启动：加载完成（item 269 W2）。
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

        RenderHeader();
        ApplyPeople(snapshot.People);
        await RenderEpisodesAsync(snapshot.Episodes, snapshot.EpisodesTotal).ConfigureAwait(true);

        // 上次可能只补到一半（用户提前离开），接着往下补。
        if (snapshot.Episodes.Count < snapshot.EpisodesTotal)
        {
            _ = FillEpisodesAsync(_episodesParentId ?? _itemId,
                Math.Max(2, snapshot.Episodes.Count / EpisodePageSize + 1));
        }
        else
        {
            // 缓存里就是全量、补页未启动：加载完成（item 269 W2）。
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
        _activeSeason = 0;
        _activeEpisode = 0;
        _rangePicked = false;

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
        var total = result.Ok ? result.Data?.Total ?? items.Count : items.Count;

        Trace.Write($"episodes first parent={parentId} ok={result.Ok} n={items.Count}/{total} " +
                    $"ms={clock.ElapsedMilliseconds}");

        await RenderEpisodesAsync(items, total).ConfigureAwait(true);

        if (result.Ok && items.Count < total)
        {
            _ = FillEpisodesAsync(parentId, 2);
        }
        else
        {
            // 首页即全量，或取数失败（错误已显示在状态行）：加载完成，
            // 段按钮按已有数据兜底出现（item 269 W2）。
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

            // item 269 W2：补页循环自然退出（短页 / 空页 / 失败 / 本页无新条目）——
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

        var query = _crossSeason ? CrossSeasonQuery() : null;
        var result = await Task.Run(() => core.Children(parentId, page, EpisodePageSize, query))
            .ConfigureAwait(true);
        var items = result.Ok
            ? result.Data?.Items ?? new List<MediaItemDto>()
            : new List<MediaItemDto>();

        if (_episodesParentId != parentId || items.Count == 0)
        {
            return false;
        }

        if (result.Ok && result.Data is { } data && data.Total > _episodeTotal)
        {
            _episodeTotal = data.Total;
        }

        var added = await AppendEpisodesAsync(items).ConfigureAwait(true);
        SaveCache();

        // item 269 W1 止损守卫：服务器分页不稳、重复返回同一满页时（合并去重后
        // 没有新条目），沿用 JumpToRangeAsync 的既有口径——本页没有新东西就停，
        // 别原地空转：每转一圈重建一次分段、重写一次缓存，循环永不停止。
        if (!added)
        {
            return false;
        }

        return items.Count >= EpisodePageSize && _episodeItems.Count < _episodeTotal;
    }

    /// <summary>跳段时把目标段拉出来（后台补页跑着就先等它，别重复请求同一页）。</summary>
    private async Task EnsureEpisodesAsync(string parentId, int need)
    {
        await _fillGate.WaitAsync().ConfigureAwait(true);
        try
        {
            var next = Math.Max(2, _episodeTiles.Count / EpisodePageSize + 1);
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

    private async Task RenderEpisodesAsync(List<MediaItemDto> items, int total)
    {
        try
        {
            await RenderEpisodesCoreAsync(items, total).ConfigureAwait(true);
        }
        catch (Exception ex)
        {
            Trace.Write($"render episodes err {ex}");
            LoadingText.Visibility = Visibility.Collapsed;
            StatusText.Text = "读取剧集失败：" + ex.Message;
        }
    }

    private async Task RenderEpisodesCoreAsync(List<MediaItemDto> items, int total)
    {
        // item 269 W2：任何整页重渲染（首载 / 缓存命中 / 切季 / 播放回来刷新）
        // 都回到「未完成」——段按钮等补页收尾（OnEpisodesLoadComplete）再建。
        _episodesLoadComplete = false;

        // 集列表一到，剧集区的「正在读取…」就该让位给内容。
        LoadingText.Visibility = Visibility.Collapsed;
        _episodeItems = items.ToList();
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
            EpisodeCountText.Text = _crossSeason
                ? $"共 {_episodeTotal} 集"
                : $"{_episodeTotal} 集";

            // item 269 W2：整页渲染不建段——加载期间段按钮不出现（先把上一季 /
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
            // item 269 W4：续播定位（滚动）不在这儿做——延到补页收尾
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
        }

        LinksSection.Visibility = Visibility.Visible;
        TmdbButton.Visibility = string.IsNullOrWhiteSpace(_detail?.TmdbId)
            ? Visibility.Collapsed
            : Visibility.Visible;
        ImdbButton.Visibility = string.IsNullOrWhiteSpace(_detail?.ImdbId)
            ? Visibility.Collapsed
            : Visibility.Visible;

        await Task.WhenAll(fresh.Select(t => t.ApplyPosterAsync(t.PosterPath)));
        _ = LoadMediaInfoAsync();

        // 集列表这次没读出来就别写缓存：缓存里只有空列表、没有错误标记，
        // 下次命中会把「加载失败」当成「没有子项」，播放按钮又会指向容器 id。
        if (_episodesError is null)
        {
            SaveCache();
        }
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
                WatchedVisibility = watched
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
    /// 返回值 = 这一页有没有带来新集（item 269 W1 止损守卫靠它决定还补不补）。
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
        EpisodeCountText.Text = _crossSeason
            ? $"共 {_episodeTotal} 集"
            : $"{_episodeTotal} 集";
        // item 269 W2：加载期间不重建段按钮（补页收尾时一次性建全量）；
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
            // item 269 W2：同上，加载期间不重建段按钮。
            if (_episodesLoadComplete)
            {
                BuildRangeChips();
            }
            // item 269 W4：这里只改选中态（播哪一集：播放按钮 / 高亮 / meta 行，
            // 保持即时）；滚动定位延到补页收尾（OnEpisodesLoadComplete）只滚一次，
            // 加载期间视口不被续播集拽走。
            UpdatePlayButton();

            // item 269 续修（Owner 验收：加载完后有时不滚到待播集）：完成事件
            // 已经跑过、续播集才晚到（补页循环提前退出 / 完成后补充取数）——旧代码
            // 的 append 也在这里滚；滚动收敛到收尾唯一调用后，晚到的集错过那一次
            // 机会，视口停在顶部。只在已完成时补滚；加载期间仍延到收尾（W4 不变）。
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

        RangeRow.Visibility = _rangeChips.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        RangeRow.ItemsSource = null;
        RangeRow.ItemsSource = _rangeChips;
    }

    /// <summary>收掉段按钮行：整页重渲染时先清掉旧段（item 269 W2），完成后才重建。</summary>
    private void HideRangeChips()
    {
        _rangeChips.Clear();
        RangeRow.ItemsSource = null;
        RangeRow.Visibility = Visibility.Collapsed;
    }

    private bool IsActiveRange(int seasonNumber, int from, int to)
    {
        // 点过段就用点的那段（季号 0 也有效）；没点过跟续播点所在的季。
        int season;
        int episode;
        if (_rangePicked)
        {
            season = _activeSeason;
            episode = _activeEpisode;
        }
        else
        {
            season = _activeSeason > 0 ? _activeSeason : _resumeSeason;
            episode = _activeSeason > 0 ? _activeEpisode : _resumeEpisode;
        }

        return season == seasonNumber && episode >= from && episode <= to;
    }

    private async void OnRangeClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: EpisodeRangeChip chip })
        {
            return;
        }

        e.Handled = true;
        await JumpToRangeAsync(chip).ConfigureAwait(true);
    }

    /// <summary>滚到这一季这一段的第 1 集；还没拉到的页先补出来。</summary>
    private async Task JumpToRangeAsync(EpisodeRangeChip chip)
    {
        _activeSeason = chip.SeasonNumber;
        _activeEpisode = chip.From;
        _rangePicked = true;
        BuildRangeChips();

        var parentId = _episodesParentId;
        if (string.IsNullOrEmpty(parentId))
        {
            return;
        }

        EpisodeTile? target = _episodeTiles.FirstOrDefault(t =>
            t.SeasonNumber == chip.SeasonNumber && t.EpisodeNumber >= chip.From);

        while (target is null && _episodesParentId == parentId &&
               _episodeTiles.Count < _episodeTotal)
        {
            var before = _episodeTiles.Count;
            StatusText.Text = $"正在加载 {chip.Title}…";
            var need = Math.Min(_episodeTotal, _episodeTiles.Count + EpisodePageSize);
            await EnsureEpisodesAsync(parentId, need).ConfigureAwait(true);
            if (_episodesParentId != parentId)
            {
                return;
            }

            target = _episodeTiles.FirstOrDefault(t =>
                t.SeasonNumber == chip.SeasonNumber && t.EpisodeNumber >= chip.From);

            // 服务器 total 偏大 / 返回重复页时 tiles 不再增长，别原地空转。
            if (target is null && _episodeTiles.Count == before)
            {
                break;
            }
        }

        StatusText.Text = string.Empty;
        if (target is not null)
        {
            ScrollEpisodeRowTo(target.Number);
        }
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
    /// 集列表加载完成（item 269 W2/W4/W5 的唯一收尾点）：补页循环所有正常出口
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
    /// 给播放窗补选集（item 269 W5）：补页未完成时起播，窗口拿到的只是部分列表；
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
            DateTime.UtcNow));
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

        // 背景图走同一套鉴权下载；没有横版图时用海报放大模糊兜底。
        if (!string.IsNullOrWhiteSpace(_detail?.BackdropPath))
        {
            _ = ApplyBackdropAsync(_detail.BackdropPath);
        }
        else if (!string.IsNullOrWhiteSpace(_detail?.PosterPath))
        {
            // 目录没有横版图：拿海报放大模糊当背景，总比一块死黑好看。
            _ = ApplyBlurAsync(_detail.PosterPath);
        }
    }

    /// <summary>
    /// 没有横版图：拿海报清晰铺满（裁掉的部分不影响观感）。
    /// macOS 也是 `backdropPath ?? posterPath` 直接铺，不做整块模糊。
    /// </summary>
    private Task ApplyBlurAsync(string path) => ApplyHeroImageAsync(path, 1280);

    private Task ApplyBackdropAsync(string path) => ApplyHeroImageAsync(path, 1920);

    private async Task ApplyHeroImageAsync(string path, int decodeWidth)
    {
        var bitmap = await PosterLoader.LoadAsync(path, decodeWidth).ConfigureAwait(true);
        if (bitmap is null)
        {
            return;
        }

        // 图片区按宽度铺满、顶部对齐（AlignmentY=Top）：最上面显示全，
        // 多出来的高度从底部裁掉。清晰层和模糊层同几何，交叉淡化不错位。
        DetailClear.Background = new ImageBrush(bitmap)
        {
            Stretch = Stretch.UniformToFill,
            AlignmentY = AlignmentY.Top,
        };

        DetailBlur.Background = new ImageBrush(bitmap)
        {
            Stretch = Stretch.UniformToFill,
            AlignmentY = AlignmentY.Top,
        };
        DetailBlur.Visibility = Visibility.Visible;
        DetailGlass.Visibility = Visibility.Visible;

        // 主色 wash：采样同一张图，写进页面级资源；不改全局页底。
        _ambientColor = AmbientTint.Sample(bitmap);
        DetailWash.Background = _ambientColor is { } c ? BuildAmbientWash(c) : null;
        DetailWash.Visibility = _ambientColor is null ? Visibility.Collapsed : Visibility.Visible;

        SetHeroInk(true);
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

    private void BuildTags()
    {
        var tags = new List<string>();

        if (!string.IsNullOrWhiteSpace(_detail?.Resolution))
        {
            tags.Add(_detail.Resolution!);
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
            var text = new TextBlock { Text = tag, FontSize = 12 };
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
                CornerRadius = new CornerRadius(5),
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
    /// 同一部片在别的源看过更多时，按进度取较长的那条续播。
    /// 只在片长可用、且另一条明显更大（>1%）时覆盖；≥99.5% 视为看完，从头播。
    /// 只对电影 / 视频合并：剧集在「资源」里的进度是整部剧最近一集的，换算当前集会跳错。
    /// </summary>
    private void ApplyMergedResume()
    {
        var ownSeconds = _resumeCache.TryGetValue(_playTargetId ?? "", out var cached) ? cached : 0;
        var duration = _durationCache.TryGetValue(_playTargetId ?? "", out var cachedDuration)
            ? cachedDuration
            : 0;
        var kind = _detail?.Kind?.ToLowerInvariant() ?? "";
        var isMovie = kind is "movie" or "video";
        var isSeries = kind is "series" or "tv" or "season" or "folder";

        // 飞牛的播放源不给片长（duration=0）：电影退到详情，剧集退到当前集。
        // 按季号 + 集号认集：Number 是全剧行号，和 _resumeEpisode 不是一个东西。
        if (duration <= 0 && isSeries && _resumeEpisode > 0)
        {
            duration = _episodeTiles.FirstOrDefault(t =>
                    t.EpisodeNumber == _resumeEpisode &&
                    (_resumeSeason <= 0 || t.SeasonNumber == _resumeSeason))
                ?.RuntimeSeconds ?? 0;
        }
        if (duration <= 0)
        {
            duration = _detail?.RuntimeSeconds ?? 0;
        }

        if (duration <= 0 || (!isMovie && !isSeries))
        {
            _mergedStart = null;
            _resumeSeconds = ownSeconds;
            return;
        }

        var own = (double)ownSeconds / duration;
        // 跨源进度是按续播集找的；选中集不是续播集时不套用，
        // 免得拿别的集的进度来起播这一集。
        var best = isMovie
            ? Math.Max(_sourcesMaxProgress, _traktProgress ?? 0)
            : _playTargetId == _resumeTargetId ? _crossEpisodeProgress ?? 0 : 0;

        if (best >= 0.995)
        {
            _mergedStart = 0;
            _resumeSeconds = 0;
            Trace.Write($"resume merge done {best:P0} -> play from start");
        }
        else if (best > own + 0.01)
        {
            var seconds = (long)Math.Round(duration * best);
            _mergedStart = seconds;
            _resumeSeconds = seconds;
            Trace.Write($"resume merge {best:P0} -> {seconds}s (own {own:P0})");
        }
        else
        {
            _mergedStart = null;
            _resumeSeconds = ownSeconds;
            if (own > 0 || best > 0)
            {
                var other = isSeries ? "same episode" : "best";
                Trace.Write($"resume keep own {ownSeconds}s (own {own:P0}, {other} {best:P0})");
            }
        }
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

    /// <summary>没有「子项」的条目：电影、单集、视频。目录（folder）仍是容器。</summary>
    private static bool IsLeafKind(string? kind) =>
        kind?.ToLowerInvariant() is "movie" or "video" or "episode";

    /// <summary>已观看 / 收藏的图标状态：亮起 = 已标记。</summary>
    private void UpdateStateButtons()
    {
        // 图标亮起 = 已标记；文字跟着变，按钮含义一眼能看懂。
        WatchedGlyph.SetResourceReference(TextBlock.ForegroundProperty, _watched ? "AccentInkBrush" : "TextBrush");
        WatchedLabel.Text = _watched ? "标记为未观看" : "标记为已观看";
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

        return tiles
            .Select(t => new PlayEpisode(
                t.Id,
                t.Badge,
                string.Join(" · ", new[] { t.Resolution, t.Duration }
                    .Where(part => !string.IsNullOrWhiteSpace(part))),
                t.PosterPath,
                MediaText.Clean(t.Title),
                t.SeasonNumber,
                t.EpisodeNumber,
                AbsoluteEpisode(t),
                t.IsWatched))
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

        await PlayAndWaitAsync(_playTargetId, 0).ConfigureAwait(true);
    }

    private async void OnWatchedClick(object sender, RoutedEventArgs e)
    {
        var next = !_watched;
        var id = _itemId;
        _watched = next;
        UpdateStateButtons();
        DetailCache.Drop(id);

        if (AppServices.Instance.Core is not { } core)
        {
            return;
        }

        // 先改 UI 是为了点下去立刻有反馈；失败要改回来，
        // 不能让按钮显示一个服务端并不存在的状态。
        var result = await Task.Run(() => core.SetWatched(id, next)).ConfigureAwait(true);
        if (!result.Ok && _itemId == id)
        {
            _watched = !next;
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

        var menu = new ContextMenu { PlacementTarget = button };

        var ratingItem = new MenuItem { Header = rating is null ? "评分" : $"评分：{rating} / 10" };
        for (var value = 1; value <= 10; value++)
        {
            var score = value;
            var item = new MenuItem
            {
                Header = $"{score} 分",
                IsCheckable = true,
                IsChecked = rating == score,
            };
            item.Click += async (_, _) => await SetTraktRatingAsync(match, score);
            ratingItem.Items.Add(item);
        }

        if (rating is not null)
        {
            ratingItem.Items.Add(new Separator());
            var clear = new MenuItem { Header = "清除评分" };
            clear.Click += async (_, _) => await SetTraktRatingAsync(match, null);
            ratingItem.Items.Add(clear);
        }

        menu.Items.Add(ratingItem);

        var watchItem = new MenuItem { Header = watch ? "移出 Trakt 待看" : "加入 Trakt 待看" };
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
            menu.Items.Add(new Separator());
            var open = new MenuItem { Header = "在 Trakt 打开" };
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
            var index = TrackPrefs.Audio(_playTargetId ?? _itemId)
                ?? Math.Max(0, audios.FindIndex(a => a.IsDefault));
            var audio = audios[Math.Min(index, audios.Count - 1)];
            var name = audio.Language ?? audio.Title ?? audio.Codec ?? "默认";
            AudioLabel.Text = "音轨：" + name;
            AudioButton.ToolTip = AudioLabel.Text;
        }

        if (subs.Count > 0)
        {
            var index = TrackPrefs.ResolveSubtitle(_playTargetId ?? _itemId, subs);
            var subtitle = index == TrackPrefs.SubtitleOff ? null : subs.ElementAtOrDefault(index);
            SubtitleLabel.Text = subtitle is null
                ? "字幕：关"
                : "字幕：" + TrackPrefs.SubtitleName(subtitle);
            SubtitleButton.ToolTip = subtitle is null ? "选择字幕" : "更换字幕";
        }
    }

    private async void OnPlayClick(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrEmpty(_playTargetId))
        {
            return;
        }

        await PlayAndWaitAsync(_playTargetId,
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
        await PlayAndWaitAsync(id, null).ConfigureAwait(true);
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

        // 区间 chip / 季选择器的高亮也跟着选中集走；不同步的话跨季
        // 选中别季集后高亮还停在续播 / 点段位置，和新交互对不上。
        SyncActivePosition(tile);

        // 先把旧集的续播点清掉，新集的 bundle 回来后再算（ApplyMergedResume）。
        _resumeSeconds = _resumeCache.TryGetValue(id, out var own) ? own : 0;
        _mergedStart = null;
        UpdatePlayButton();
        UpdateMetaLine();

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
            // item 269 W5：补页未完成时起播，窗口拿到的只是部分列表——记下来，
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
        await ScrollToSeasonAsync(chip).ConfigureAwait(true);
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
            while (ordinal <= 0 && _episodeTiles.Count < _episodeTotal)
            {
                var before = _episodeTiles.Count;
                var need = Math.Min(_episodeTotal, _episodeTiles.Count + EpisodePageSize);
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
    /// 区间 chip / 季选择器的高亮同步到某一集卡：横向滚动和单击选中共用，
    /// 让两处高亮跟同一个「当前位置」走，不与续播 / 点段位置脱节。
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
            var activeChip = _rangeChips.FirstOrDefault(c => c.Active);
            var nextChip = _rangeChips.FirstOrDefault(c =>
                c.SeasonNumber == tile.SeasonNumber &&
                tile.EpisodeNumber >= c.From && tile.EpisodeNumber <= c.To);
            if (!ReferenceEquals(activeChip, nextChip))
            {
                BuildRangeChips();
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
    /// 剧集按「同一集」跨源合并：在别的源里找同季同集号的集，读它的位置。
    /// 只认 1%–99.5%，另一源已看完的集不拿来覆盖，免得这一集从 0 重播。
    /// </summary>
    private async Task LoadCrossSourceEpisodeProgressAsync()
    {
        var core = AppServices.Instance.Core;

        if (core is null || _resumeEpisode <= 0 || _sourceRows.Count <= 1)
        {
            _crossEpisodeProgress = null;
            ApplyMergedResume();
            return;
        }

        var activeSeason = _seasons.FirstOrDefault(chip => chip.Active);
        var season = _seasonItems.FirstOrDefault(item => item.Id == activeSeason?.Id)
            ?.SeasonNumber ?? 0;

        double? best = null;
        foreach (var row in _sourceRows)
        {
            if (row.ItemId == _itemId || row.ItemId == _playTargetId)
            {
                continue;
            }

            var value = await EpisodeProgressAsync(core, row.ItemId, season, _resumeEpisode)
                .ConfigureAwait(true);
            if (value is { } found)
            {
                best = Math.Max(best ?? 0, found);
            }
        }

        _crossEpisodeProgress = best;
        if (best is { } progress)
        {
            Trace.Write($"cross episode E{_resumeEpisode} best={progress:P0}");
        }
        ApplyMergedResume();
    }

    /// <summary>在另一个源的同一部剧里找同季同集号的那一集，返回播放进度（0–1）。</summary>
    private static async Task<double?> EpisodeProgressAsync(MediaCore core, string sourceItemId,
        int season, int number)
    {
        try
        {
            var first = await Task.Run(() => core.Children(sourceItemId, 1, 300))
                .ConfigureAwait(false);
            var kids = first.Data?.Items ?? new List<MediaItemDto>();

            MediaItemDto? episode = null;
            var seasonItem = kids.FirstOrDefault(item => item.Kind == "season" &&
                (item.SeasonNumber ?? 0) == season);
            if (seasonItem is not null)
            {
                var episodes = await Task.Run(() => core.Children(seasonItem.Id, 1, 600))
                    .ConfigureAwait(false);
                var items = episodes.Data?.Items ?? new List<MediaItemDto>();
                // 集号优先；未刮削目录里常没有 episodeNumber，按顺序补第 N 集。
                episode = items.FirstOrDefault(item => (item.EpisodeNumber ?? 0) == number)
                    ?? (number >= 1 && number <= items.Count ? items[number - 1] : null);
            }
            else
            {
                episode = kids.FirstOrDefault(item => (item.EpisodeNumber ?? 0) == number)
                    ?? (number >= 1 && number <= kids.Count ? kids[number - 1] : null);
            }

            if (episode is null)
            {
                return null;
            }

            var play = await Task.Run(() => core.PlaySource(episode.Id)).ConfigureAwait(false);
            if (!play.Ok || play.Data is null)
            {
                return null;
            }

            // 飞牛等源播放源不给 duration，退到条目的片长。
            var duration = play.Data.DurationSeconds > 0
                ? play.Data.DurationSeconds
                : episode.RuntimeSeconds ?? 0;
            if (duration <= 0)
            {
                return null;
            }

            var progress = (double)play.Data.PositionSeconds / duration;
            return progress is > 0.01 and < 0.995 ? progress : null;
        }
        catch (Exception ex)
        {
            Trace.Write("cross episode failed: " + ex.Message);
            return null;
        }
    }

    /// <summary>
    /// Trakt 的 playback：电影在别的设备 / 别的源看过更多时，用它补续播点。
    /// 匹配走 TMDB / IMDb id，没有才按片名 + 年份；拿不到就当作没有。
    /// </summary>
    private async Task LoadTraktProgressAsync()
    {
        if (_detail is not { } detail || detail.Kind != "movie")
        {
            return;
        }

        var client = TraktClient.Shared;
        if (!client.IsLoggedIn)
        {
            return;
        }

        try
        {
            int? year = detail.ReleaseDate is { Length: >= 4 } date &&
                        int.TryParse(date[..4], out var parsed)
                ? parsed
                : null;

            var match = await client.MatchAsync(MediaText.Clean(detail.Title), year, false,
                detail.TmdbId, detail.ImdbId).ConfigureAwait(true);
            if (match is null)
            {
                return;
            }

            _traktProgress = await client.PlaybackProgressAsync(match, null, null)
                .ConfigureAwait(true);
            if (_traktProgress is { } value)
            {
                Trace.Write($"trakt playback {match.Title} {value:P0}");
                ApplyMergedResume();
            }
        }
        catch (Exception ex)
        {
            Trace.Write("trakt playback failed: " + ex.Message);
        }
    }

    /// <summary>
    /// 详情页「资源」：核心用详情标题跨源找回同一部片，去重规则和搜索一样。
    /// 单源也显示一行，用户一眼能看到这部片在哪个库；点别的卡切源。
    /// </summary>
    private async Task LoadSourcesAsync()
    {
        var core = AppServices.Instance.Core;
        if (core is null)
        {
            return;
        }

        var result = await Task.Run(() => core.ItemSources(_itemId)).ConfigureAwait(true);
        if (!result.Ok || result.Data is null || result.Data.Count == 0)
        {
            SourcesSection.Visibility = Visibility.Collapsed;
            return;
        }

        var rows = result.Data;
        var bestId = rows[0].ItemId;
        _sourceRows = rows;
        _sourcesMaxProgress = rows.Count > 0 ? rows.Max(row => row.Progress) : 0;
        // 合并在 LoadCrossSourceEpisodeProgressAsync 里统一做一次，免得日志重复。
        await LoadCrossSourceEpisodeProgressAsync().ConfigureAwait(true);

        SourcesList.ItemsSource = rows.Select(row =>
        {
            var current = row.ItemId == _itemId;
            var badge = current ? "当前" : row.ItemId == bestId ? "推荐" : "";

            return new SourceCardView
            {
                Id = row.ItemId,
                Name = row.SourceName,
                Resolution = row.Resolution ?? "",
                ResolutionVisibility = string.IsNullOrWhiteSpace(row.Resolution)
                    ? Visibility.Collapsed
                    : Visibility.Visible,
                Progress = row.Progress > 0.01 ? $"看过 {row.Progress:P0}" : "未看",
                Badge = badge,
                BadgeVisibility = badge.Length > 0 ? Visibility.Visible : Visibility.Collapsed,
                BadgeBrush = (System.Windows.Media.Brush)FindResource(
                    current ? "AccentInkBrush" : "MutedBrush"),
                BadgeBackground = (System.Windows.Media.Brush)FindResource(
                    current ? "AccentSoftBrush" : "ChipBrush"),
                BorderBrush = (System.Windows.Media.Brush)FindResource(
                    current ? "AccentInkBrush" : "LineBrush"),
                BorderThickness = new Thickness(current ? 1.5 : 1),
            };
        }).ToList();

        // 只有一张卡时左右箭头没意义，藏起来。
        var scrollable = rows.Count > 1;
        SourcesLeftButton.Visibility = scrollable ? Visibility.Visible : Visibility.Collapsed;
        SourcesRightButton.Visibility = scrollable ? Visibility.Visible : Visibility.Collapsed;

        SourcesCount.Text = $"{rows.Count} 个来源";
        SourcesSection.Visibility = Visibility.Visible;
        Trace.Write($"sources id={_itemId} count={rows.Count}");
    }

    private void OnSourceClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: string id } || string.IsNullOrWhiteSpace(id))
        {
            return;
        }

        // 点当前源什么也不做，免得白刷一次详情。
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

    /// <summary>资源卡片：源名 + 分辨率 + 进度，当前源描边。</summary>
    private sealed record SourceCardView
    {
        public required string Id { get; init; }
        public required string Name { get; init; }
        public required string Resolution { get; init; }
        public required Visibility ResolutionVisibility { get; init; }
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
        var id = _playTargetId;
        if (string.IsNullOrEmpty(id) || AppServices.Instance.Core is not { } core)
        {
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

                info = bundle.Ok ? bundle.Data?.Info : null;
                var play = bundle.Ok ? bundle.Data?.Play : null;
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
        if (_playTargetId == id)
        {
            _resumeSeconds = _resumeCache.TryGetValue(id, out var resume) ? resume : 0;
            ApplyMergedResume();
            UpdatePlayButton();
            // 续播集要等这一轮才有；「资源」先到也没关系，这里再找一次同集。
            _ = LoadCrossSourceEpisodeProgressAsync();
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
                FontSize = 13,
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
        if (raw.Length == 0)
        {
            return $"第 {number} 集";
        }

        return MediaText.LooksLikeFileName(raw) ? $"第 {number} 集" : MediaText.TrimExtension(raw);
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
        public bool Active { get; }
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
        public double Progress { get; init; }
        public double ProgressWidth { get; init; }
        public Visibility ProgressVisibility { get; init; } = Visibility.Collapsed;
        /// <summary>已看完的集显示「已看」角标（Emby / 飞牛 透传）。</summary>
        public Visibility WatchedVisibility { get; init; } = Visibility.Collapsed;
        /// <summary>服务器标记已看；起播时跟着选集带进播放窗，播放窗画同一个角标。</summary>
        public bool IsWatched { get; init; }
    }
}
