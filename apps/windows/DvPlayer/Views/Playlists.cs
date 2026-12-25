using System.Windows;
using DvPlayer.Services;

namespace DvPlayer.Views;

/// <summary>
/// 拼播放页右侧「选集」用的列表。
///
/// 详情页本来就知道当前是哪一季，直接把自己那行集传进来；续播（观看记录、
/// 收藏里的单集）只有一条记录，要顺着记录把所在的容器找回来再列一遍，
/// 不然播放页就只剩一个孤零零的片子，没有上一集 / 下一集。
///
/// 各源给的线索不一样，所以按顺序试：
/// 1. <see cref="PlayRecordDto.ParentId"/>：Emby 的单集父条目就是那一季；
/// 2. 记录里的剧名：飞牛的 <c>parent_guid</c> 常常不是可浏览的目录，
///    按剧名搜回剧集再取对应那一季；
/// 3. 都不行就正常播，不硬拼。
/// </summary>
internal static class Playlists
{
    internal static bool IsCustomItem(string id)
    {
        var colon = id.IndexOf(':');
        if (colon <= 0) return false;
        var sourceId = id[..colon];
        var services = AppServices.Instance;
        var kind = services.Connections.FirstOrDefault(c => c.Id == sourceId)?.Kind
            ?? services.Settings.Sources.FirstOrDefault(s => s.Id == sourceId)?.Kind;
        return string.Equals(kind, "custom", StringComparison.OrdinalIgnoreCase);
    }

    /// <summary>从剧集 / 季 / 单集的 id 读出可播放的集列表。</summary>
    /// <param name="id">剧集 id（会再下一层挑一季）、季 id 或目录 id。</param>
    /// <param name="seasonNumber">剧集有多季时挑哪一季；0 / null = 第一季。</param>
    /// <param name="seasonId">已知季 id 时直接用它挑，比按季号猜准（库页直接起播拿不到季号）。</param>
    public static async Task<(List<PlayEpisode> Items, string? Title, bool Complete)> LoadAsync(
        MediaCore core,
        string id,
        string? title = null,
        int? seasonNumber = null,
        string? seasonId = null)
    {
        var clock = System.Diagnostics.Stopwatch.StartNew();

        // 自定义源还要从详情取末集的续播目标。详情和列集互不依赖。
        var detailTask = string.IsNullOrWhiteSpace(title) || IsCustomItem(id)
            ? Task.Run(() => core.ItemDetail(id))
            : null;

        var (items, complete) = await FetchAllChildrenAsync(core, id).ConfigureAwait(true);
        var childrenMs = clock.ElapsedMilliseconds;

        // 整部剧的绝对集号：只知道季内集号的话，单作品连续编号的剧
        // （弹弹play 里「遮天」一整部 196 话）会取到第一季的那一话。
        int? absoluteOffset = null;
        var lastSeason = true;

        // 传进来的是剧集本身：直接子项是「季」，要再下一层才是集。
        if (items.Count > 0 && IsSeason(items[0]))
        {
            var seasons = items;
            var season = (seasonId is null
                             ? null
                             : seasons.FirstOrDefault(item => item.Id == seasonId))
                         ?? seasons.FirstOrDefault(item =>
                             seasonNumber is > 0 && item.SeasonNumber == seasonNumber)
                         ?? seasons.FirstOrDefault(item => item.SeasonNumber is > 0)
                         ?? seasons[0];

            lastSeason = complete && season.Id == seasons[^1].Id;
            absoluteOffset = AbsoluteOffset(seasons, season);
            (items, complete) = await FetchAllChildrenAsync(core, season.Id).ConfigureAwait(true);
        }

        // 跨季列表（Emby 递归）也按「先季再集」排，否则 S02E01 会排到 S01E05 前面。
        items = items
            .Where(item => !string.IsNullOrEmpty(item.Id))
            .OrderBy(item => item.SeasonNumber ?? 0)
            .ThenBy(item => item.EpisodeNumber ?? 0)
            .ToList();

        string? nextItemId = null;
        if (detailTask is not null)
        {
            var detailClock = System.Diagnostics.Stopwatch.StartNew();
            var detail = await detailTask.ConfigureAwait(true);
            Trace.Write($"playlist detail id={id} ok={detail.Ok} " +
                        $"ms={detailClock.ElapsedMilliseconds} sinceStart={clock.ElapsedMilliseconds}");
            if (detail.Ok && detail.Data is { } data)
            {
                if (string.IsNullOrWhiteSpace(title)) title = MediaText.Clean(data.Title);
                nextItemId = EpisodeContinuation.AfterSeason(data.NextItemId, !complete || !lastSeason,
                    items.Count, data.EpisodeCount ?? 0);
            }
        }

        Trace.Write($"playlist id={id} n={items.Count} childrenMs={childrenMs} " +
                    $"totalMs={clock.ElapsedMilliseconds}");

        var episodes = ToEpisodes(items, absoluteOffset);
        if (nextItemId is not null) episodes[^1] = episodes[^1] with { NextItemId = nextItemId };
        return (episodes, title, complete);
    }

    /// <summary>
    /// 这一季前面各季一共多少集：算整部剧的绝对集号用。
    /// 有一季没给集数就返回 null（不猜，免得整季错位）。
    /// </summary>
    private static int? AbsoluteOffset(IReadOnlyList<MediaItemDto> seasons, MediaItemDto chosen)
    {
        if (chosen.SeasonNumber is not > 0)
        {
            return null;
        }

        var before = seasons
            .Where(item => item.SeasonNumber is > 0 && item.SeasonNumber < chosen.SeasonNumber)
            .ToList();
        if (before.Count == 0)
        {
            return 0;
        }

        var counts = before.Select(item => item.LocalEpisodeCount ?? item.EpisodeCount).ToList();
        return counts.Any(count => count is not > 0)
            ? null
            : counts.Sum(count => count!.Value);
    }

    /// <summary>一页一百条地取全：一次要 500 条时服务端要扫更久，分页反而快。</summary>
    private const int ChildrenPageSize = 100;

    /// <summary>防止服务端 Total 异常时无限翻页。</summary>
    private const int ChildrenMaxPages = 30;

    private static async Task<(List<MediaItemDto> Items, bool Complete)> FetchAllChildrenAsync(
        MediaCore core, string id, ListQuery? query = null)
    {
        var all = new List<MediaItemDto>();
        var seenIds = new HashSet<string>();
        var complete = true;
        string? nextCursor = null;

        for (var page = 1; page <= ChildrenMaxPages; page++)
        {
            var pageClock = System.Diagnostics.Stopwatch.StartNew();
            var requestCursor = nextCursor;
            var pageQuery = query is null
                ? new ListQuery { Cursor = requestCursor }
                : query with { Cursor = requestCursor };
            var result = await Task.Run(() => core.Children(id, page, ChildrenPageSize, pageQuery))
                .ConfigureAwait(true);
            Trace.Write($"playlist page={page} id={id} ok={result.Ok} " +
                        $"n={result.Data?.Items?.Count ?? 0} total={result.Data?.KnownTotal?.ToString() ?? "?"} " +
                        $"more={result.Data?.More} cursor={requestCursor is not null} " +
                        $"ms={pageClock.ElapsedMilliseconds}");
            if (!result.Ok)
            {
                // 中途失败：已拿到的几页照用，但要标出来，别让界面以为这就是全部。
                complete = false;
                Trace.Write($"playlist children failed id={id} page={page} err={result.Error}");
                break;
            }

            var items = result.Data?.Items ?? new List<MediaItemDto>();
            if (items.Count == 0)
            {
                break;
            }

            // 游标原样续传；服务器返回重复游标说明分页没有进展，
            // 可诊断地停止，别原地空转。
            if (requestCursor is not null && result.Data?.NextCursor == requestCursor)
            {
                complete = false;
                Trace.Write($"playlist cursor stalled id={id} page={page} cursor={requestCursor}");
                break;
            }

            // 分批合并去重（与详情页同口径）：分页不稳时同一份条目可能跨页重复
            // 返回，按 Id 过滤再合并，否则选集列表重复、缺集号的兜底编号错位。
            EpisodeMerge.MergeById(all, items, seenIds);
            nextCursor = result.Data?.NextCursor;

            // 以核心的 hasMore 为准（自定义源拿不到总数，短页也可能还有下一页）。
            if (result.Data?.More != true)
            {
                break;
            }

            if (page == ChildrenMaxPages)
            {
                // 服务端分页异常时别无限翻页，但要让调用方知道没取全。
                complete = false;
                Trace.Write($"playlist page cap id={id} pages={ChildrenMaxPages} loaded={all.Count} more=true");
            }
        }

        return (all, complete);
    }

    /// <summary>
    /// 从一条观看记录续播：显式续播入口，把记录里的位置作为显式起播点下传，
    /// 不受「从上次位置继续」开关门控（片尾守卫保留，见 <see cref="PlaybackStart"/>）。
    /// 单集记录会带上它所在那一季的选集，
    /// 电影 / 单个视频没有父条目，就照原来的方式播。
    /// </summary>
    public static async Task<PlayWindow?> PlayRecordAsync(Window? owner, PlayRecordDto record)
    {
        var core = AppServices.Instance.Core;
        // 记录位置就是用户上次停下的地方：直接作为起播点。记录为 0 的从头放。
        var startSeconds = (double)Math.Max(0, record.PositionSeconds);

        if (core is null || !LooksLikeEpisode(record))
        {
            return await PlayWindow.OpenAsync(owner, record.ItemId, startSeconds);
        }

        // 选集只影响右侧面板，不该拖着开窗一起等：先把窗口和画面起来，
        // 集列表在后台拼好再补进去（70 集要好几秒，用户看到的却是马上有反应）。
        var window = await PlayWindow.OpenAsync(
            owner,
            record.ItemId,
            startSeconds,
            hintTitle: RecordTitle(record),
            seriesTitle: string.IsNullOrWhiteSpace(record.SeriesTitle) ? null : record.SeriesTitle);

        if (window is null)
        {
            // 连点被闸门挡下的那次，就别再去拉一遍选集了。
            return null;
        }

        _ = AttachPlaylistAsync(window, record, ResolvePlaylistAsync(core, record));
        return window;
    }

    /// <summary>认出记录所在容器里的集列表；哪条线索都不通就返回 null（照旧单集播放）。</summary>
    private static async Task<(List<PlayEpisode> Items, string? Title, bool Complete)?> ResolvePlaylistAsync(
        MediaCore core,
        PlayRecordDto record)
    {
        try
        {
            // 0) Emby 记录带剧集 id：直接跨季列出整部剧，前后集都在。
            if (WithSource(record, record.SeriesId) is { } seriesContainerId &&
                await TryLoadCrossSeasonAsync(core, seriesContainerId, record) is { } byWholeSeries)
            {
                return byWholeSeries;
            }

            // 1) 记录的父条目能直接列出集。
            if (WithSource(record, record.ParentId) is { } parentId &&
                await TryLoadAsync(core, parentId, record, record.SeriesTitle) is { } byParent)
            {
                return byParent;
            }

            // 2) 飞牛的 parent_guid 不是可浏览的目录，按剧名把剧集找回来。
            if (!string.IsNullOrWhiteSpace(record.SeriesTitle) &&
                await FindSeriesAsync(core, record.SeriesTitle!, record.SourceId) is { } seriesId &&
                await TryLoadAsync(core, seriesId, record, record.SeriesTitle) is { } bySeries)
            {
                return bySeries;
            }
        }
        catch (Exception ex)
        {
            Trace.Write($"record {record.ItemId} playlist failed: {ex.Message}");
        }

        Trace.Write($"record {record.ItemId} no playlist title='{record.Title}'");
        return null;
    }

    /// <summary>窗口已经起来了，选集到货就塞进侧栏；窗口早关了就算了。</summary>
    private static async Task AttachPlaylistAsync(
        PlayWindow window,
        PlayRecordDto record,
        Task<(List<PlayEpisode> Items, string? Title, bool Complete)?> playlistTask)
    {
        var playlist = await playlistTask.ConfigureAwait(true);
        if (playlist is not { } found || !window.IsAlive)
        {
            return;
        }

        window.SetPlaylist(found.Items, found.Title, partial: !found.Complete);
        Trace.Write($"playlist attached record={record.ItemId} n={found.Items.Count} " +
                    $"title={found.Title} complete={found.Complete}");

        if (found.Items.All(item => item.Id != record.ItemId))
        {
            Trace.Write($"record {record.ItemId} playing as-is, not listed in playlist " +
                        $"({found.Items.Count} 集)");
        }
    }

    /// <summary>加载页的提示名：优先「剧名 + 集号」，没有剧名再用记录标题。</summary>
    private static string? RecordTitle(PlayRecordDto record)
    {
        var series = MediaText.Clean(record.SeriesTitle);
        if (!string.IsNullOrWhiteSpace(series))
        {
            return record.SeasonNumber is { } season && record.EpisodeNumber is { } episode
                ? $"{series}  S{season:00}E{episode:00}"
                : series;
        }

        return MediaText.Clean(record.Title);
    }

    /// <summary>
    /// 列出容器里的集，认出记录对应的是哪一集再打开。
    /// 记录的 item id 有时是「播放用」的 guid，和列表里的条目 id 对不上，
    /// 所以还要按标题兜一层。
    /// </summary>
    private static async Task<(List<PlayEpisode> Items, string? Title, bool Complete)?> TryLoadAsync(
        MediaCore core,
        string containerId,
        PlayRecordDto record,
        string? title)
    {
        var (items, seriesTitle, complete) =
            await LoadAsync(core, containerId, title, record.SeasonNumber);
        if (items.Count == 0 || (items.Count == 1 && items[0].NextItemId is null))
        {
            return null;
        }

        var target = items.FirstOrDefault(item => item.Id == record.ItemId)
                     ?? MatchByTitle(items, record);

        if (target is null)
        {
            Trace.Write($"record {record.ItemId} not in {containerId} " +
                        $"first={items[0].Id}/{items[0].Title}");
            return null;
        }

        Trace.Write($"record playlist {record.ItemId} -> {target.Id} " +
                    $"container={containerId} episodes={items.Count} complete={complete}");
        return (items, seriesTitle, complete);
    }

    /// <summary>
    /// 按剧集 id 跨季列出所有集（Emby 递归查询）。不是 Emby / 不支持时返回 null，
    /// 调用方继续用原来的「季」路径。
    /// </summary>
    private static async Task<(List<PlayEpisode> Items, string? Title, bool Complete)?> TryLoadCrossSeasonAsync(
        MediaCore core,
        string seriesId,
        PlayRecordDto record)
    {
        var query = new ListQuery
        {
            Kinds = { "episode" },
            Sort = "episode",
            Recursive = true,
        };

        var (items, complete) = await FetchAllChildrenAsync(core, seriesId, query).ConfigureAwait(true);
        items = items
            .Where(item => string.Equals(item.Kind, "episode", StringComparison.OrdinalIgnoreCase))
            .ToList();

        if (items.Count < 2)
        {
            return null;
        }

        var target = items.FirstOrDefault(item => item.Id == record.ItemId)
                     ?? items.FirstOrDefault(item => MatchByTitleItem(item, record));
        if (target is null)
        {
            Trace.Write($"record {record.ItemId} not in series {seriesId} " +
                        $"first={items[0].Id}/{items[0].Title}");
            return null;
        }

        var detail = await Task.Run(() => core.ItemDetail(seriesId)).ConfigureAwait(true);
        var title = detail.Ok ? MediaText.Clean(detail.Data?.Title) : record.SeriesTitle;

        Trace.Write($"record playlist {record.ItemId} -> {target.Id} series={seriesId} " +
                    $"episodes={items.Count} crossSeason=True complete={complete}");
        return (ToEpisodes(items), title, complete);
    }

    /// <summary>按标题认集（跨季列表还只是 DTO 的时候用）。</summary>
    private static bool MatchByTitleItem(MediaItemDto item, PlayRecordDto record)
    {
        var wanted = Normalize(record.Title);
        if (wanted.Length == 0)
        {
            return false;
        }

        var title = Normalize(item.Title);
        return title.Length > 0 &&
               (string.Equals(title, wanted, StringComparison.OrdinalIgnoreCase) ||
                title.Contains(wanted, StringComparison.OrdinalIgnoreCase) ||
                wanted.Contains(title, StringComparison.OrdinalIgnoreCase));
    }

    /// <summary>按标题认集：记录的标题多半就是文件名，去掉扩展名后和列表对得上。</summary>
    private static PlayEpisode? MatchByTitle(List<PlayEpisode> items, PlayRecordDto record)
    {
        var wanted = Normalize(record.Title);
        if (wanted.Length == 0)
        {
            return null;
        }

        var named = items.Where(item => !string.IsNullOrWhiteSpace(item.Title)).ToList();

        return named.FirstOrDefault(item =>
                   string.Equals(Normalize(item.Title), wanted, StringComparison.OrdinalIgnoreCase))
               ?? named.FirstOrDefault(item =>
                   Normalize(item.Title).Contains(wanted, StringComparison.OrdinalIgnoreCase))
               ?? named.FirstOrDefault(item =>
                   wanted.Contains(Normalize(item.Title), StringComparison.OrdinalIgnoreCase));
    }

    private static string Normalize(string? title) =>
        MediaText.TrimExtension(MediaText.Clean(title)).Trim();

    /// <summary>记录里的 guid 是裸的，要补 <c>&lt;sourceId&gt;:</c> 前缀核心才认。</summary>
    private static string? WithSource(PlayRecordDto record, string? id)
    {
        if (string.IsNullOrWhiteSpace(id))
        {
            return null;
        }

        return id.Contains(':') || string.IsNullOrEmpty(record.SourceId)
            ? id
            : $"{record.SourceId}:{id}";
    }

    /// <summary>电影 / 单个视频没有集的概念，不需要选集。</summary>
    private static bool LooksLikeEpisode(PlayRecordDto record) =>
        record.EpisodeNumber is > 0 ||
        record.SeasonNumber is > 0 ||
        !string.IsNullOrWhiteSpace(record.SeriesTitle);

    /// <summary>按剧名找回剧集 id：只认标题对得上的 series / tv，宁可不找也不错找。</summary>
    private static async Task<string?> FindSeriesAsync(MediaCore core, string title, string? sourceId)
    {
        var result = await Task.Run(() => core.Search(title)).ConfigureAwait(true);
        var wanted = title.Trim();

        var series = (result.Data?.Items ?? new List<MediaItemDto>())
            .Where(item => item.Kind is "series" or "Series" or "tv" or "TV")
            .ToList();

        // 搜索是跨源的：先只在本源里找。以前不看的 SourceId，
        // A 源播的记录可能接到 B 源的剧上（选集、下一集全错源）。
        var mine = series
            .Where(item => string.IsNullOrEmpty(sourceId) ||
                           item.SourceId == sourceId ||
                           item.Id.StartsWith(sourceId + ":", StringComparison.Ordinal))
            .ToList();

        var pool = mine.Count > 0 ? mine : series;

        return pool.FirstOrDefault(item =>
                   string.Equals(item.Title?.Trim(), wanted, StringComparison.OrdinalIgnoreCase))?.Id
               ?? pool.FirstOrDefault()?.Id;
    }

    /// <summary>
    /// 只认 kind：未刮削的目录里每个文件的 seasonNumber 也可能是 0/1，
    /// 用「seasonNumber 有值」判断会把整排视频当成季，再下一层就空了。
    /// </summary>
    private static bool IsSeason(MediaItemDto item) =>
        string.Equals(item.Kind, "season", StringComparison.OrdinalIgnoreCase);

    /// <summary>
    /// 拼侧栏集列表。季集号原样带进 <see cref="PlayEpisode"/>：弹幕要按季匹配，
    /// 只从角标里抠数字会把第二季的 E04 当成第一季的 E04。
    /// </summary>
    /// <param name="absoluteOffset">这一季前面各季一共多少集；不知道就是 null。</param>
    private static List<PlayEpisode> ToEpisodes(List<MediaItemDto> items, int? absoluteOffset = null)
    {
        // 跨季列表从 S01E01 开始：下标就是整部剧的集号（Emby 递归查询的形态）。
        var wholeFromStart = items.Count > 0 &&
                             items[0].SeasonNumber is not > 1 &&
                             (items[0].EpisodeNumber ?? 1) <= 1;

        return items
            .Select((item, index) =>
            {
                var season = item.SeasonNumber;
                var number = item.EpisodeNumber ?? index + 1;
                var badge = season is { } value
                    ? $"S{value:00}E{number:00}"
                    : $"E{number:00}";
                var absolute = absoluteOffset is { } offset
                    ? offset + number
                    : wholeFromStart
                        ? index + 1
                        : (int?)null;

                return new PlayEpisode(
                    item.Id,
                    badge,
                    string.Join(" · ", new[]
                        {
                            item.Resolution,
                            item.RuntimeSeconds is { } runtime
                                ? MediaText.Runtime(runtime)
                                : null,
                        }
                        .Where(part => !string.IsNullOrWhiteSpace(part))),
                    item.PosterPath,
                    MediaText.Clean(item.Title),
                    season is > 0 ? season : null,
                    number,
                    absolute,
                    // 和详情页选集卡同一条已看口径：服务器标记或进度 ≥ 99.5%。
                    item.IsWatched == true || item.Progress >= 0.995);
            })
            .ToList();
    }
}
