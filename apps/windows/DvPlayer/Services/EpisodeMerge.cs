namespace DvPlayer.Services;

/// <summary>
/// 分批合并去重——Windows 详情页与播放窗共用的唯一口径（与 macOS / Android 一致）：
/// 服务器分页不稳（如 Emby 同集多版本排序键相同、跨页顺序无保证）时，同一份条目
/// 可能跨页重复返回；合并前不按条目 Id 过滤，计数会虚高（「共 N 集」偏大、多翻页），
/// 列表会出现重复。口径与详情页卡片层相同：<see cref="HashSet{T}.Add(T)"/> 逐 Id 去重，
/// 重复即跳过。
/// </summary>
internal static class EpisodeMerge
{
    /// <summary>
    /// 把 <paramref name="items"/> 里 Id 还没出现过的条目按原顺序加进 <paramref name="all"/>，
    /// 并把它们的 Id 记入 <paramref name="seen"/>；同一页内部重复的条目也会被滤掉。
    /// 返回实际加入的条数。
    /// </summary>
    internal static int MergeById(
        List<MediaItemDto> all,
        IEnumerable<MediaItemDto> items,
        HashSet<string> seen)
    {
        var added = 0;
        foreach (var item in items)
        {
            if (seen.Add(item.Id))
            {
                all.Add(item);
                added++;
            }
        }

        return added;
    }
}

/// <summary>只把完整列表的末集接到下一单元，不能把分页边界当成季末。</summary>
internal static class EpisodeContinuation
{
    internal static string? AfterSeason(string? nextItemId, bool hasMore, int loaded, int total) =>
        hasMore || loaded == 0 || loaded < total || string.IsNullOrWhiteSpace(nextItemId)
            ? null : nextItemId;
}

/// <summary>集分页游标及下一个数字页码；旧缓存没有页码时按已加载条数回退。</summary>
internal readonly record struct EpisodePageCursor(string? NextCursor, int NextPage)
{
    internal static EpisodePageCursor Restore(
        string? nextCursor, int savedNextPage, int itemCount, int pageSize)
    {
        var nextPage = savedNextPage > 1
            ? savedNextPage
            : Math.Max(2, itemCount / Math.Max(1, pageSize) + 1);
        return new EpisodePageCursor(nextCursor, nextPage);
    }
}

internal enum SeasonPageStopReason
{
    None,
    Complete,
    Error,
    RepeatedCursor,
    NoProgress,
    EmptyPage,
    PageCap,
}

/// <summary>
/// 季列表的本地分页状态。游标只在这里传递，绝不复用详情页的集游标；
/// 只有正常走到无下一页才标记为 Complete，其他停止原因都表示列表不完整。
/// </summary>
internal sealed class SeasonPageCollector
{
    /// <summary>与 Playlists.ChildrenMaxPages / Android ChildrenBatchMaxPages 相同的止损上限。</summary>
    internal const int MaxPageCount = 30;

    private readonly List<MediaItemDto> _seasons = new();
    private readonly HashSet<string> _seen = new(StringComparer.Ordinal);
    private readonly HashSet<string> _cursors = new(StringComparer.Ordinal);
    private bool _hasNext;

    internal SeasonPageCollector(PagedDto<MediaItemDto> firstPage)
    {
        PageCount = 1;
        AddSeasons(firstPage.Items);
        NextCursor = NormalizeCursor(firstPage.NextCursor);
        RememberCursor(NextCursor);
        _hasNext = HasNext(firstPage);
        NextPage = 2;

        if (firstPage.Items.Count == 0 && _hasNext)
        {
            StopReason = SeasonPageStopReason.EmptyPage;
        }
        else if (!_hasNext)
        {
            StopReason = SeasonPageStopReason.Complete;
        }
        else if (PageCount >= MaxPageCount)
        {
            StopReason = SeasonPageStopReason.PageCap;
        }
    }

    internal IReadOnlyList<MediaItemDto> Seasons => _seasons;
    internal string? NextCursor { get; private set; }
    internal int NextPage { get; private set; }
    internal int PageCount { get; private set; }
    internal SeasonPageStopReason StopReason { get; private set; }
    internal bool Complete => StopReason == SeasonPageStopReason.Complete;
    internal bool CanContinue => StopReason == SeasonPageStopReason.None && _hasNext;

    internal static bool IsSeason(MediaItemDto item) =>
        string.Equals(item.Kind, "season", StringComparison.OrdinalIgnoreCase);

    internal void AddPage(ApiResult<PagedDto<MediaItemDto>> result, string? requestCursor)
    {
        if (StopReason != SeasonPageStopReason.None)
        {
            return;
        }

        if (!result.Ok || result.Data is not { } page)
        {
            StopReason = SeasonPageStopReason.Error;
            return;
        }

        PageCount++;
        if (page.Items.Count == 0)
        {
            StopReason = SeasonPageStopReason.EmptyPage;
            return;
        }

        var nextCursor = NormalizeCursor(page.NextCursor);
        var repeated = requestCursor is not null && nextCursor == requestCursor;
        if (nextCursor is not null && !_cursors.Add(nextCursor))
        {
            repeated = true;
        }

        var added = AddSeasons(page.Items);
        NextCursor = nextCursor;
        NextPage = PageCount + 1;
        _hasNext = HasNext(page);

        if (repeated)
        {
            StopReason = SeasonPageStopReason.RepeatedCursor;
        }
        else if (added == 0)
        {
            StopReason = SeasonPageStopReason.NoProgress;
        }
        else if (!_hasNext)
        {
            StopReason = SeasonPageStopReason.Complete;
        }
        else if (PageCount >= MaxPageCount)
        {
            StopReason = SeasonPageStopReason.PageCap;
        }
    }

    private int AddSeasons(IEnumerable<MediaItemDto> items) =>
        EpisodeMerge.MergeById(_seasons, items.Where(IsSeason), _seen);

    private void RememberCursor(string? cursor)
    {
        if (cursor is not null)
        {
            _cursors.Add(cursor);
        }
    }

    private static string? NormalizeCursor(string? cursor) =>
        string.IsNullOrEmpty(cursor) ? null : cursor;

    private static bool HasNext(PagedDto<MediaItemDto> page) =>
        page.More || NormalizeCursor(page.NextCursor) is not null;
}
