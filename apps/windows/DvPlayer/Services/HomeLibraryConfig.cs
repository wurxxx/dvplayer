using System.Globalization;

namespace DvPlayer.Services;

/// <summary>一个媒体库在首页上的显示设置。</summary>
/// <remarks>
/// 顺序由数组顺序决定；别名只改本机显示名，空 = 服务器原名；
/// 隐藏只影响首页入口，不影响搜索 / 详情 / 继续观看。
/// </remarks>
public sealed class HomeLibraryEntry
{
    public string Id { get; set; } = "";

    public string Alias { get; set; } = "";

    public bool Hidden { get; set; }
}

/// <summary>套过别名 / 隐藏状态的库；管理面板和首页都吃这一份。</summary>
public sealed record ResolvedHomeLibrary(MediaLibraryDto Library, string Title, bool Hidden);

/// <summary>
/// 首页媒体库的排序 / 别名 / 可见性。
/// 规则三端一致（Android `HomeLibraryConfig.kt`、macOS `HomeLibraries.swift`）：
/// 配置里有的按配置顺序；服务器新出现、配置里没有的追加到末尾并默认显示；
/// 已不存在的 id 忽略；别名去首尾空白、最多 <see cref="MaxAlias"/> 个字素簇
/// （按 StringInfo 截，emoji / 组合字符不截半），
/// 空 = <see cref="MediaText.Clean"/> 过的原名；别名本身不再清洗。
/// </summary>
public static class HomeLibraryConfig
{
    public const int MaxAlias = 24;

    internal static string CountLabel(int? itemCount) =>
        itemCount is >= 0 ? itemCount.Value.ToString(CultureInfo.CurrentCulture) : "";

    public static List<HomeLibraryEntry> Normalize(
        IReadOnlyList<MediaLibraryDto> libraries,
        IEnumerable<HomeLibraryEntry>? entries)
    {
        var known = libraries.Select(l => l.Id).ToHashSet(StringComparer.Ordinal);
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var result = new List<HomeLibraryEntry>(libraries.Count);

        foreach (var entry in entries ?? Array.Empty<HomeLibraryEntry>())
        {
            if (string.IsNullOrWhiteSpace(entry.Id) || !known.Contains(entry.Id) ||
                !seen.Add(entry.Id))
            {
                continue;
            }

            result.Add(new HomeLibraryEntry
            {
                Id = entry.Id,
                Alias = TrimAlias(entry.Alias),
                Hidden = entry.Hidden,
            });
        }

        foreach (var library in libraries)
        {
            if (seen.Add(library.Id))
            {
                result.Add(new HomeLibraryEntry { Id = library.Id });
            }
        }

        return result;
    }

    public static List<ResolvedHomeLibrary> Resolve(
        IReadOnlyList<MediaLibraryDto> libraries,
        IEnumerable<HomeLibraryEntry>? entries)
    {
        // 服务器数据可能带重复 id：ToDictionary 遇到重复键直接抛
        // ArgumentException，而 Resolve 的调用方都没有兜底，会崩掉整个应用。
        // 手工去重保留第一条，与 macOS `uniquingKeysWith` first-wins 同口径。
        var byId = new Dictionary<string, MediaLibraryDto>(StringComparer.Ordinal);
        foreach (var library in libraries)
        {
            byId.TryAdd(library.Id, library);
        }

        return Normalize(libraries, entries).Select(entry =>
        {
            var library = byId[entry.Id];
            var title = string.IsNullOrWhiteSpace(entry.Alias)
                ? MediaText.Clean(library.Title)
                : entry.Alias;
            return new ResolvedHomeLibrary(library, title, entry.Hidden);
        }).ToList();
    }

    /// <summary>「全部源」：按源列表顺序分组，组内按各自配置排序；v1 不做跨源交错。</summary>
    public static List<ResolvedHomeLibrary> ResolveGrouped(
        IReadOnlyList<MediaLibraryDto> libraries,
        IReadOnlyDictionary<string, List<HomeLibraryEntry>> config)
    {
        var order = new List<string>();
        var groups = new Dictionary<string, List<MediaLibraryDto>>(StringComparer.Ordinal);
        foreach (var library in libraries)
        {
            if (!groups.TryGetValue(library.SourceId, out var list))
            {
                list = new List<MediaLibraryDto>();
                groups[library.SourceId] = list;
                order.Add(library.SourceId);
            }

            list.Add(library);
        }

        var result = new List<ResolvedHomeLibrary>(libraries.Count);
        foreach (var sourceId in order)
        {
            config.TryGetValue(sourceId, out var entries);
            result.AddRange(Resolve(groups[sourceId], entries));
        }

        return result;
    }

    private static string TrimAlias(string? alias)
    {
        var trimmed = (alias ?? "").Trim();
        // 按字素簇截断（StringInfo）：直接切 UTF-16 码元会把 emoji 的
        // 代理对拦腰切断。与 macOS `prefix` / Android BreakIterator 同口径。
        var info = new StringInfo(trimmed);
        return info.LengthInTextElements <= MaxAlias
            ? trimmed
            : info.SubstringByTextElements(0, MaxAlias);
    }
}

internal enum HomeSectionMoreKind
{
    List,
    Item,
}

internal sealed record HomeSectionMoreDecision(
    string Id,
    HomeSectionMoreKind Kind,
    string Title,
    string SourceId);

/// <summary>首页栏目 moreId/moreTarget 的纯分派规则，虚拟列表不进入真实库集合。</summary>
internal static class HomeSectionMoreResolver
{
    internal static HomeSectionMoreDecision? Resolve(
        HomeSectionDto section,
        string sourceId,
        IReadOnlyList<MediaLibraryDto> libraries,
        IReadOnlyList<ResolvedHomeLibrary> resolvedLibraries)
    {
        var moreId = section.MoreId;
        if (string.IsNullOrWhiteSpace(moreId))
        {
            return null;
        }

        var real = libraries.FirstOrDefault(library =>
            library.Id == moreId && library.SourceId == sourceId);
        var resolved = resolvedLibraries.FirstOrDefault(item =>
            item.Library.Id == moreId && item.Library.SourceId == sourceId);
        if (real is not null && (resolved is null || resolved.Hidden ||
            string.Equals(real.Category, "hidden", StringComparison.Ordinal)))
        {
            return null;
        }

        if (string.Equals(section.MoreTarget, "item", StringComparison.Ordinal))
        {
            return new HomeSectionMoreDecision(moreId, HomeSectionMoreKind.Item, "", sourceId);
        }

        if (real is not null)
        {
            return new HomeSectionMoreDecision(
                moreId, HomeSectionMoreKind.List, resolved!.Title, sourceId);
        }

        if (string.Equals(section.MoreTarget, "list", StringComparison.Ordinal))
        {
            return new HomeSectionMoreDecision(
                moreId, HomeSectionMoreKind.List, MediaText.Clean(section.Title), sourceId);
        }

        // 旧核心没有 moreTarget：未枚举成库的目标沿用按条目打开。
        return new HomeSectionMoreDecision(moreId, HomeSectionMoreKind.Item, "", sourceId);
    }
}
