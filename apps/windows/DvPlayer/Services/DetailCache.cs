using System;
using System.Collections.Generic;

namespace DvPlayer.Services;

/// <summary>详情页缓存条目：详情 + 演职人员 + 季 + 当前季的集。</summary>
public sealed record DetailSnapshot(
    MediaDetailDto Detail,
    List<PersonDto> People,
    List<MediaItemDto> Seasons,
    string? SeasonId,
    List<MediaItemDto> Episodes,
    int EpisodesTotal,
    bool CrossSeason,
    int LocalSeasonCount,
    int LocalEpisodeCount,
    DateTime At,
    bool EpisodesMore = false,
    bool EpisodesTotalKnown = true,
    string? EpisodesNextCursor = null,
    int EpisodesNextPage = 0);

/// <summary>
/// 详情页的短期缓存。
///
/// 飞牛的 `/item/list` 在同一台机器上实测 0.5–3 秒（服务端波动，
/// 和 page_size 不完全成正比）。同一部片来回进时不该每次都等，
/// 这里缓存两分钟。只放在内存里；收藏 / 标记看过之后主动 <see cref="Drop"/>，
/// 避免状态过期。
///
/// 条目大小和剧的集数成正比，不能只靠 TTL：连着翻几十部剧，
/// 两分钟内没清掉的快照会一直占着内存。这里再加一个容量上限，
/// 按最久没被用的淘汰。
/// </summary>
public static class DetailCache
{
    private static readonly object Gate = new();
    private static readonly Dictionary<string, DetailSnapshot> Items = new();
    /// <summary>最近使用顺序，头部最旧。</summary>
    private static readonly LinkedList<string> Order = new();
    private static readonly TimeSpan Ttl = TimeSpan.FromSeconds(120);

    /// <summary>最多缓存多少部详情；一部剧几百集时单条也能到几百 KB。</summary>
    private const int Limit = 24;

    public static DetailSnapshot? Get(string id)
    {
        if (IsIndexed(id)) return null;
        lock (Gate)
        {
            if (!Items.TryGetValue(id, out var snapshot))
            {
                return null;
            }

            if (DateTime.UtcNow - snapshot.At > Ttl)
            {
                Remove(id);
                return null;
            }

            // 命中就挪到队尾，淘汰时先丢最久没用的。
            Order.Remove(id);
            Order.AddLast(id);
            return snapshot;
        }
    }

    public static void Put(string id, DetailSnapshot snapshot)
    {
        if (IsIndexed(id)) return;
        lock (Gate)
        {
            Items[id] = snapshot;
            Order.Remove(id);
            Order.AddLast(id);

            PurgeExpired();
            while (Order.Count > Limit)
            {
                Remove(Order.First!.Value);
            }
        }
    }

    // 云盘二次打开直接查本机索引；不得让人工纠错和账号切换等两分钟才生效。
    private static bool IsIndexed(string id)
    {
        var suffix = id.AsSpan(id.IndexOf(':') + 1);
        return suffix.StartsWith("c:") || suffix.StartsWith("s:") || suffix.StartsWith("f:");
    }

    internal static void Reset()
    {
        lock (Gate)
        {
            Items.Clear();
            Order.Clear();
        }
    }

    public static void Drop(string id)
    {
        lock (Gate)
        {
            Remove(id);
        }
    }

    /// <summary>顺手清掉已经过期的，避免它们白占容量。调用方必须持有 <see cref="Gate"/>。</summary>
    private static void PurgeExpired()
    {
        if (Items.Count == 0)
        {
            return;
        }

        var now = DateTime.UtcNow;
        var expired = new List<string>();
        foreach (var (key, snapshot) in Items)
        {
            if (now - snapshot.At > Ttl)
            {
                expired.Add(key);
            }
        }

        foreach (var key in expired)
        {
            Remove(key);
        }
    }

    /// <summary>两处都要删：只删字典会留下一个指向空气的队列节点。调用方必须持有 <see cref="Gate"/>。</summary>
    private static void Remove(string id)
    {
        Items.Remove(id);
        Order.Remove(id);
    }
}
