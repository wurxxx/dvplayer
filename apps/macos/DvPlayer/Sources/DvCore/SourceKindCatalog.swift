import Foundation

/// 「添加」弹框里的类型分组。顺序就是界面上的顺序。
///
/// 以后接 115 / 夸克时：在 `SourceKindCatalog.addable` 里加一行
/// （id、中文名、分到 `storage`），三端各加同样的一行；表单按 id 补字段即可。
public enum SourceKindGroup: String, CaseIterable, Identifiable, Sendable {
    case storage
    case media
    case live

    public var id: String { rawValue }

    public var title: String {
        switch self {
        case .storage: return "网盘与 NAS"
        case .media: return "媒体服务器"
        case .live: return "直播"
        }
    }
}

/// 可添加的一种源。`id` 与核心适配器 / `SourceConfig.kind` 一致。
public struct SourceKindEntry: Identifiable, Hashable, Sendable {
    public let id: String
    public let label: String
    public let group: SourceKindGroup

    public init(id: String, label: String, group: SourceKindGroup) {
        self.id = id
        self.label = label
        self.group = group
    }
}

/// 统一「添加」弹框的类型注册表。
///
/// 只放**已实现**的类型。SMB / NFS / WebDAV 走系统挂载（见 `MountSources`），
/// 选完类型直接进挂载表单；Android 还没有这条流程，缺省这三种。
/// 三端（macOS / Android / Windows）保持同一份 id、文案、顺序与分组，
/// 测试会锁住这张表。
public enum SourceKindCatalog {
    public static let addable: [SourceKindEntry] = [
        SourceKindEntry(id: "local", label: "本地文件夹", group: .storage),
        SourceKindEntry(id: "p115", label: "115 网盘", group: .storage),
        SourceKindEntry(id: "quark", label: "夸克网盘", group: .storage),
        SourceKindEntry(id: "smb", label: "SMB", group: .storage),
        SourceKindEntry(id: "nfs", label: "NFS", group: .storage),
        SourceKindEntry(id: "webdav", label: "WebDAV", group: .storage),
        SourceKindEntry(id: "strm", label: "STRM 文件夹", group: .storage),
        SourceKindEntry(id: "fnos", label: "飞牛影视", group: .media),
        SourceKindEntry(id: "emby", label: "Emby", group: .media),
        SourceKindEntry(id: "jellyfin", label: "Jellyfin", group: .media),
        SourceKindEntry(id: "plex", label: "Plex", group: .media),
        SourceKindEntry(id: "iptv", label: "IPTV", group: .live),
    ]

    /// 内部别名归一到注册表 id（`feiniu` → `fnos`）；未知类型兜底到飞牛影视。
    public static func normalize(_ kind: String) -> String {
        let lowered = kind.lowercased()
        let alias = lowered == "feiniu" ? "fnos" : lowered
        return addable.first { $0.id == alias }?.id ?? "fnos"
    }

    public static func entry(_ kind: String) -> SourceKindEntry? {
        let lowered = kind.lowercased()
        let alias = lowered == "feiniu" ? "fnos" : lowered
        return addable.first { $0.id == alias }
    }

    public static func entries(in group: SourceKindGroup) -> [SourceKindEntry] {
        addable.filter { $0.group == group }
    }

    /// 某个入口允许出现的分组：只保留传入的组、去掉空组，顺序仍按 `allCases`。
    ///
    /// 注册表本身不动（`addable` 仍是唯一真源），过滤只作用在弹框展示上：
    /// 服务器页不显示「直播」，直播页不经过弹框。
    public static func groups(for allowed: [SourceKindGroup]) -> [SourceKindGroup] {
        let allowed = Set(allowed)
        return SourceKindGroup.allCases.filter {
            allowed.contains($0) && !entries(in: $0).isEmpty
        }
    }
}
