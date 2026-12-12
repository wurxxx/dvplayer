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
