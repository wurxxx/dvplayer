namespace DvPlayer.Views;

/// <summary>「添加」弹框里的类型分组；顺序就是界面上的顺序。</summary>
public enum SourceKindGroup
{
    Storage,
    Media,
    Live,
}

/// <summary>可添加的一种源。Id 与核心适配器 / SourceConfig.Kind 一致。</summary>
public sealed record SourceKindEntry(string Id, string Label, SourceKindGroup Group);

/// <summary>
/// 统一「添加」弹框的类型注册表（桌面端 macOS / Windows 保持同一份 id、顺序、
/// 分组与文案）。
///
/// SMB / NFS / WebDAV 走系统挂载（见 <see cref="Services.NetMount"/>），选完类型
/// 直接进挂载表单。Android 还没有挂载流程，暂缺这三种。
/// 115 / 夸克网盘三端都走扫码或 Cookie 登录。
/// </summary>
public static class SourceKindCatalog
{
    public static IReadOnlyList<SourceKindEntry> Entries { get; } = new[]
    {
        new SourceKindEntry("local", "本地文件夹", SourceKindGroup.Storage),
        new SourceKindEntry("p115", "115 网盘", SourceKindGroup.Storage),
        new SourceKindEntry("quark", "夸克网盘", SourceKindGroup.Storage),
        new SourceKindEntry("smb", "SMB", SourceKindGroup.Storage),
        new SourceKindEntry("nfs", "NFS", SourceKindGroup.Storage),
        new SourceKindEntry("webdav", "WebDAV", SourceKindGroup.Storage),
        new SourceKindEntry("strm", "STRM 文件夹", SourceKindGroup.Storage),
        new SourceKindEntry("fnos", "飞牛影视", SourceKindGroup.Media),
        new SourceKindEntry("emby", "Emby", SourceKindGroup.Media),
        new SourceKindEntry("jellyfin", "Jellyfin", SourceKindGroup.Media),
        new SourceKindEntry("plex", "Plex", SourceKindGroup.Media),
        new SourceKindEntry("iptv", "IPTV", SourceKindGroup.Live),
    };

    public static string GroupTitle(SourceKindGroup group) => group switch
    {
        SourceKindGroup.Storage => "网盘与 NAS",
        SourceKindGroup.Media => "媒体服务器",
        SourceKindGroup.Live => "直播",
        _ => string.Empty,
    };

    /// <summary>有内容的组，按固定顺序返回。传 allowed 时只返回入口开放的分组。</summary>
    public static IReadOnlyList<(SourceKindGroup Group, IReadOnlyList<SourceKindEntry> Entries)> Groups(
        IEnumerable<SourceKindGroup>? allowed = null)
    {
        var open = allowed?.ToHashSet();
        var groups = new List<(SourceKindGroup, IReadOnlyList<SourceKindEntry>)>();
        foreach (var group in Enum.GetValues<SourceKindGroup>())
        {
            if (open is not null && !open.Contains(group))
            {
                continue;
            }
            var entries = Entries.Where(entry => entry.Group == group).ToList();
            if (entries.Count > 0)
            {
                groups.Add((group, entries));
            }
        }
        return groups;
    }

    public static SourceKindEntry? Entry(string? kind)
    {
        var normalized = string.Equals(kind, "feiniu", StringComparison.OrdinalIgnoreCase)
            ? "fnos"
            : kind?.ToLowerInvariant();
        return Entries.FirstOrDefault(entry => entry.Id == normalized);
    }

    /// <summary>内部别名归一到注册表 id（feiniu → fnos）；未知类型兜底到飞牛影视。</summary>
    public static string Normalize(string? kind) => Entry(kind)?.Id ?? "fnos";

}
