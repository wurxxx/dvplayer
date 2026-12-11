import Foundation
import DvCore

/// 套过别名 / 隐藏状态的库，首页和「我的媒体」面板都吃这一份。
struct ResolvedHomeLibrary: Identifiable {
    let library: MediaLibrary
    let title: String
    let hidden: Bool

    var id: String { library.id }
}

/// 首页媒体库的排序 / 别名 / 可见性。
///
/// 规则三端一致（Android `HomeLibraryConfig.kt`、Windows `HomeLibraryConfig.cs`）：
/// - 配置里有的按配置顺序；服务器新出现、配置里没有的追加到末尾并默认显示；
/// - 配置里已不存在的 id 忽略；
/// - 别名去首尾空白、最多 `maxAlias` 个字素簇（`prefix` 按 Character 截，
///   emoji / 组合字符不截半），空 = `MediaText.clean` 过的原名；
/// - 别名是用户自己起的名字，不再走 `MediaText.clean`。
enum HomeLibraries {
    static let maxAlias = 24

    /// 某个源自己的库（调用方已经按源过滤好）。
    static func resolve(
        libs: [MediaLibrary],
        entries: [HomeLibraryEntry]
    ) -> [ResolvedHomeLibrary] {
        let byId = Dictionary(libs.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        return normalize(libs: libs, entries: entries).compactMap { entry in
            guard let library = byId[entry.id] else { return nil }
            return ResolvedHomeLibrary(
                library: library,
                title: entry.alias.isEmpty ? MediaText.clean(library.title) : entry.alias,
                hidden: entry.hidden
            )
        }
    }

    /// 「全部源」：按源列表顺序分组，组内按各自配置排序；v1 不做跨源交错。
    static func resolveGrouped(
        _ libs: [MediaLibrary],
        config: [String: [HomeLibraryEntry]]
    ) -> [ResolvedHomeLibrary] {
        var order: [String] = []
        var groups: [String: [MediaLibrary]] = [:]
        for lib in libs {
            if groups[lib.sourceId] == nil {
                order.append(lib.sourceId)
            }
            groups[lib.sourceId, default: []].append(lib)
        }
        return order.flatMap { sourceId in
            resolve(libs: groups[sourceId] ?? [], entries: config[sourceId] ?? [])
        }
    }

    /// 当前可见范围里显示名重复的库 id。
    ///
    /// 核心不再把「· 源名」拼进标题，同名库改由 UI 在卡片下方补一行服务器名；
    /// 只有真的重名才标，标题唯一时不显示（也就不会每张卡都挂一遍服务器名）。
    static func duplicatedIds(_ libs: [ResolvedHomeLibrary]) -> Set<String> {
        var counts: [String: Int] = [:]
        for item in libs {
            counts[item.title, default: 0] += 1
        }
        return Set(libs.filter { (counts[$0.title] ?? 0) > 1 }.map(\.id))
    }

    static func normalize(
        libs: [MediaLibrary],
        entries: [HomeLibraryEntry]
    ) -> [HomeLibraryEntry] {
        let known = Set(libs.map(\.id))
        var seen = Set<String>()
        var result: [HomeLibraryEntry] = []
        result.reserveCapacity(libs.count)

        for entry in entries {
            guard known.contains(entry.id), seen.insert(entry.id).inserted else { continue }
            // `prefix` 按字素簇（Character）截断：emoji / 组合字符不会截半。
            // Android / Windows 侧用 BreakIterator / StringInfo 对齐同一口径。
            let alias = String(entry.alias
                .trimmingCharacters(in: .whitespacesAndNewlines)
                .prefix(maxAlias))
            result.append(HomeLibraryEntry(id: entry.id, alias: alias, hidden: entry.hidden))
        }
        for lib in libs where seen.insert(lib.id).inserted {
            result.append(HomeLibraryEntry(id: lib.id))
        }
        return result
    }
}
