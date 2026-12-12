using DvPlayer.Services;
using Xunit;

namespace DvPlayer.EpisodeMergeTests;

/// <summary>
/// 分批合并去重（item 260）：详情页补页 / 播放窗取全按条目 Id 去重的口径。
/// 与 macOS `episodesWithoutSeen` / `PlayerEpisode.list`、Android `fetchAllChildren`
/// 对齐：服务器分页不稳（同集多版本排序键相同）时同一份条目可能跨页重复返回，
/// 合并前必须按 Id 过滤，否则计数虚高、列表重复。
/// </summary>
public class EpisodeMergeTests
{
    /// <summary>MediaItemDto 是 26 个位置参数的 record，测试里只关心 Id / 集号。</summary>
    private static MediaItemDto Item(string id, int? episodeNumber = null) => new(
        Id: id,
        Title: $"标题{id}",
        Kind: "episode",
        SourceId: "src",
        PosterPath: null,
        ParentId: null,
        ParentTitle: null,
        Year: null,
        RuntimeSeconds: null,
        Progress: 0,
        IsFavorite: false,
        IsWatched: null,
        Overview: null,
        Resolution: null,
        LastPlayed: null,
        SeasonNumber: null,
        EpisodeNumber: episodeNumber,
        EpisodeCount: null,
        LocalEpisodeCount: null,
        SeasonCount: null,
        Rating: null,
        ReleaseDate: null,
        Status: null,
        BackdropPath: null,
        SingleChildId: null);

    [Fact]
    public void EntriesAlreadySeenAreDropped()
    {
        var all = new List<MediaItemDto> { Item("e1", 1), Item("e2", 2) };
        var seen = new HashSet<string>(all.Select(item => item.Id));

        // 下一页重复带回 e2 / e3：e2 已见过要滤掉，e3 是新的。
        var added = EpisodeMerge.MergeById(
            all,
            new[] { Item("e2", 2), Item("e3", 3) },
            seen);

        Assert.Equal(1, added);
        Assert.Equal(new[] { "e1", "e2", "e3" }, all.Select(item => item.Id));
        Assert.Contains("e3", seen);
    }

    [Fact]
    public void RepeatsInsideTheSamePageAreDropped()
    {
        var all = new List<MediaItemDto>();
        var seen = new HashSet<string>();

        // 同一页内部就重复（服务器病态返回）：只保留第一条。
        var added = EpisodeMerge.MergeById(all, new[] { Item("e1", 1), Item("e1", 1) }, seen);

        Assert.Equal(1, added);
        Assert.Equal(new[] { "e1" }, all.Select(item => item.Id));
    }

    [Fact]
    public void OrderIsPreservedAndCountMatchesTiles()
    {
        var all = new List<MediaItemDto>();
        var seen = new HashSet<string>();
        var page = Enumerable.Range(1, 80).Select(i => Item($"e{i}", i)).ToList();
        // 页与页之间重叠 10 条（调查报告 §4.3 的模拟场景）。
        page.AddRange(Enumerable.Range(71, 10).Select(i => Item($"e{i}", i)));

        var added = EpisodeMerge.MergeById(all, page, seen);

        Assert.Equal(80, added);
        Assert.Equal(80, all.Count);
        Assert.Equal(Enumerable.Range(1, 80).Select(i => $"e{i}"), all.Select(item => item.Id));
    }

    [Fact]
    public void EmptyIdFollowsTheTilesSemantics()
    {
        // 口径与详情页卡片层一致：_episodeIds.Add(item.Id) 对空串也是去重的，
        // 两条空 Id 只留第一条（核心会给条目 qualify 出非空 Id，这里只钉口径）。
        var all = new List<MediaItemDto>();
        var seen = new HashSet<string>();

        var added = EpisodeMerge.MergeById(all, new[] { Item("", 1), Item("", 2) }, seen);

        Assert.Equal(1, added);
        Assert.Single(all);
    }

    [Fact]
    public void EmptyPageAddsNothing()
    {
        var all = new List<MediaItemDto> { Item("e1", 1) };
        var seen = new HashSet<string>(all.Select(item => item.Id));

        var added = EpisodeMerge.MergeById(all, Array.Empty<MediaItemDto>(), seen);

        Assert.Equal(0, added);
        Assert.Single(all);
    }
}
