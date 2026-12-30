import Foundation

// 与 core/media/src/models.rs 一一对应（serde camelCase）。
// 这里不做业务判断，只做 JSON ↔ 强类型；字段名故意和后端保持一致，
// 两边对照着看不用翻译。

public struct ApiError: Error, LocalizedError {
    public let message: String
    public let code: String?
    public let retryable: Bool
    public init(_ message: String, code: String? = nil, retryable: Bool = false) {
        self.message = message
        self.code = code
        self.retryable = retryable
    }
    public var errorDescription: String? { message }
}

public struct SourceConfig: Codable, Identifiable, Hashable, Sendable {
    public var id: String
    public var name: String
    public var kind: String
    public var base: String
    public var username: String
    public var password: String
    /// 本地源把进度写这里；服务器源留空。可选是为了老配置能直接解出来。
    public var dataDir: String?
    /// 本地源的多个根目录。空或 nil 时用 `base`（老配置不用迁移）。
    public var paths: [String]?
    /// 网络服务器的 HTTP 代理（如 `http://127.0.0.1:7890`）；空 = 直连。
    /// 可选同样是为了老配置能直接解出来。
    public var proxy: String?
    /// 网络服务器的备用线路。`base` 是当前使用的那条，这里按顺序放其它地址。
    public var lines: [String]?
    /// 线路的自定义显示名，键是配置里原样的 URL。缺省 = 用核心的默认名
    /// （单线路「主线路」，多线路「线路 N」）。
    public var lineNames: [String: String]?
    /// 网盘凭据的不透明 JSON。只在连接前从 Keychain 注入，不写 settings.json。
    public var credential: String?
    /// 登录后拿到的账号显示名；卡片副标题用，非机密。
    public var account: String?
    /// 网盘根目录 id，默认 0。界面暂不暴露。
    public var rootId: String?
    /// STRM 库是否允许联网刮削（TMDB）。默认关；只影响手动刮削。
    public var onlineScrape: Bool?

    /// 是否是一个「文件夹型」源（本地 / STRM）。
    public var isFolderKind: Bool { kind == "local" || kind == "strm" }

    public init(id: String = UUID().uuidString, name: String, kind: String = "fnos",
                base: String, username: String = "", password: String = "",
                dataDir: String? = nil, paths: [String]? = nil, proxy: String? = nil,
                lines: [String]? = nil, lineNames: [String: String]? = nil,
                credential: String? = nil, account: String? = nil, rootId: String? = nil,
                onlineScrape: Bool? = nil) {
        self.id = id
        self.name = name
        self.kind = kind
        self.base = base
        self.username = username
        self.password = password
        self.dataDir = dataDir
        self.paths = paths
        self.proxy = proxy
        self.lines = lines
        self.lineNames = lineNames
        self.credential = credential
        self.account = account
        self.rootId = rootId
        self.onlineScrape = onlineScrape
    }

    /// 所有线路：当前地址在前，其余按保存顺序，去空去重。
    public var allLines: [String] {
        var out: [String] = []
        for line in [base] + (lines ?? []) {
            let line = line.trimmingCharacters(in: .whitespaces)
            if !line.isEmpty, !out.contains(line) {
                out.append(line)
            }
        }
        return out
    }

    /// 换一条当前线路：选中的放进 `base`，其余按原顺序留作备用。
    public func withActiveLine(_ line: String) -> SourceConfig {
        var updated = self
        let target = line.trimmingCharacters(in: .whitespaces)
        updated.base = target
        let rest = allLines.filter { $0 != target }
        updated.lines = rest.isEmpty ? nil : rest
        return updated
    }

    /// 换显示名：登录后核心会把占位名换成服务器自己的名字。
    public func withName(_ name: String) -> SourceConfig {
        var updated = self
        updated.name = name
        return updated
    }
}

/// 编辑已有媒体源时类型锁定：保存沿用原类型，只有新增才采用界面选择的类型。
///
/// 表单在编辑态把类型显示成只读；这里再兜一层，界面状态被绕过时也不会改掉已有源的类型。
public enum SourceTypeLock {
    public static func effectiveKind(_ original: SourceConfig?, selected: String) -> String {
        original?.kind ?? selected
    }
}

public struct SourceInfo: Codable, Identifiable, Hashable, Sendable {
    public let id: String
    public let name: String
    public let kind: String
}

/// 一条线路（核心 `lines::LineInfo`，serde camelCase）。
///
/// 类型、协议、主机、端口都由核心解析，界面不自己拆地址。
public struct LineInfo: Codable, Identifiable, Hashable, Sendable {
    public let url: String
    /// 显示名：自定义别名，或核心给的默认名（主线路 / 线路 N）。
    public let name: String
    /// `local` / `remote` / `relay`。
    public let kind: String
    /// 本地 / 远程 / 中继。
    public let kindLabel: String
    public let scheme: String
    public let host: String
    public let port: Int
    /// `host:port`，IPv6 带方括号，直接显示。
    public let address: String
    /// 是不是当前正在用的那条。
    public let current: Bool

    public var id: String { url }
}

/// 测速后的线路：线路信息 + 可达性与延迟。
public struct ProbedLine: Codable, Identifiable, Hashable, Sendable {
    public let url: String
    /// 与 `LineInfo.name` 相同，测速结果里一起带回来。
    public let name: String
    public let kind: String
    public let kindLabel: String
    public let scheme: String
    public let host: String
    public let port: Int
    public let address: String
    public let current: Bool
    public let reachable: Bool
    public let latencyMs: Int?
    /// `good` / `slow` / `unreachable`，阈值由核心统一给出。
    public let latencyTone: String

    public var id: String { url }
}

/// 一次测速的结果；`best` 是延迟最低且可达的线路。
public struct LineProbeReport: Codable, Sendable {
    public let lines: [ProbedLine]
    public let best: String?
}

/// 线路列表的返回外壳。
public struct LineInfoList: Codable, Sendable {
    public let lines: [LineInfo]
}

/// 库统计（服务器卡片上的「电影:N 剧集:N」）。拿不到的字段缺省。
public struct SourceCounts: Codable, Sendable, Equatable {
    public let movies: Int?
    public let series: Int?

    public init(movies: Int? = nil, series: Int? = nil) {
        self.movies = movies
        self.series = series
    }

    /// 卡片文案：「电影:5234  剧集:859」。直接十进制整数，不加千分位，
    /// 也不跟系统区域走；两项都没有返回 nil。
    public var displayText: String? {
        var parts: [String] = []
        if let movies { parts.append("电影:\(movies)") }
        if let series { parts.append("剧集:\(series)") }
        return parts.isEmpty ? nil : parts.joined(separator: "  ")
    }
}

/// 一个源连没连上。设置页和侧栏都用它。
public struct SourceConnection: Identifiable, Codable, Hashable, Sendable {
    public let id: String
    public let name: String
    public let kind: String
    public let ok: Bool
    public let error: String?
    /// 网络往返延迟（毫秒）；本地源或探测失败为 nil。
    public let latencyMs: Int?
    /// 这次实际连上的线路（多线路源自动换过之后就是新线路）。
    public let base: String?
    /// 网盘登录因网络不可用 / 超时失败，但本机已有绑定的索引可只读浏览。
    public let offlineIndex: Bool

    /// 离线索引算「可用」，但播放 / 联网操作会被核心拒绝。
    public var usable: Bool { ok || offlineIndex }

    public init(id: String, name: String, kind: String, ok: Bool, error: String?,
                latencyMs: Int? = nil, base: String? = nil, offlineIndex: Bool = false) {
        self.id = id
        self.name = name
        self.kind = kind
        self.ok = ok
        self.error = error
        self.latencyMs = latencyMs
        self.base = base
        self.offlineIndex = offlineIndex
    }

    private enum CodingKeys: String, CodingKey {
        case id, name, kind, ok, error, latencyMs, base, offlineIndex
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        name = try c.decode(String.self, forKey: .name)
        kind = try c.decode(String.self, forKey: .kind)
        ok = try c.decodeIfPresent(Bool.self, forKey: .ok) ?? false
        error = try c.decodeIfPresent(String.self, forKey: .error)
        latencyMs = try c.decodeIfPresent(Int.self, forKey: .latencyMs)
        base = try c.decodeIfPresent(String.self, forKey: .base)
        offlineIndex = try c.decodeIfPresent(Bool.self, forKey: .offlineIndex) ?? false
    }
}

public struct MediaLibrary: Codable, Identifiable, Hashable, Sendable {
    public let id: String
    public let title: String
    public let sourceId: String
    public let posterPath: String?
    public let category: String
    public let itemCount: Int?

    public init(id: String, title: String, sourceId: String,
                posterPath: String? = nil, category: String = "", itemCount: Int? = nil) {
        self.id = id
        self.title = title
        self.sourceId = sourceId
        self.posterPath = posterPath
        self.category = category
        self.itemCount = itemCount
    }
}

/// 媒体库列表 + 各源读取失败原因（`dv_hub_libraries_detailed` 的口径）。
/// [libraries] 是成功源返回的库（整表口径会跳过失败源）；[errors] 是失败源
/// id 与原因——登录成功（显示已连接）但库列表请求被服务端拒绝的源靠它解释
/// 「已连接却没内容」，不再静默落成空态。
public struct LibrariesDetailed: Codable, Sendable {
    public let libraries: [MediaLibrary]
    public let errors: [SourceFailure]
}

/// 自定义源 v2 首页。栏目和条目 ID 都由核心编码，客户端不解析源原始 ID。
public struct HomeFeed: Codable, Sendable {
    public let sections: [HomeSection]
}

public struct HomeSection: Codable, Identifiable, Sendable {
    public let id: String
    public let title: String
    public let kind: String
    public let moreId: String?
    /// 「更多」目标类型："list" 进网格、"item" 进详情；旧核心没这个字段，解码为 nil 走 legacy 分派。
    public let moreTarget: String?
    public let itemCount: Int?
    public let items: [MediaItem]
}

public struct FilterOption: Codable, Hashable, Sendable {
    public let value: String
    public let label: String
}

/// 动态筛选定义；type 是协议字段名，dependsOn 只记录上游条件 key。
public struct FilterDefinition: Codable, Sendable {
    public let key: String
    public let label: String
    public let type: String
    public let options: [FilterOption]
    public let dependsOn: String?
}

public struct MediaItem: Codable, Identifiable, Hashable, Sendable {
    public var groupKey: String?
    /// 作品级外部 ID（TMDB / IMDb）。缺失时 nil；旧核心不会发这两个键。
    public var tmdbId: String?
    public var imdbId: String?
    public let id: String
    public let title: String
    public let kind: String
    public let sourceId: String
    public var posterPath: String?
    public var parentId: String?
    public var parentTitle: String?
    public var year: Int?
    public var runtimeSeconds: Int?
    public var progress: Double = 0
    public var isFavorite: Bool = false
    /// 是否已看完（Emby / 飞牛 会给；源不支持时缺省 nil）。选集卡据此打「已看」标记。
    public var isWatched: Bool?
    public var overview: String?
    public var resolution: String?
    public var lastPlayed: Int?
    public var seasonNumber: Int?
    public var episodeNumber: Int?
    public var episodeCount: Int?
    public var localEpisodeCount: Int?
    public var seasonCount: Int?
    public var rating: Double?
    public var releaseDate: String?
    public var status: String?
    public var backdropPath: String?
    public var singleChildId: String?
    /// 同一部片在各源的条目（聚合搜索填，其它地方是空数组）。第一项就是自己。
    public var sources: [ItemSource] = []

    public var isSeason: Bool { kind.lowercased() == "season" }
    public var isSeries: Bool { ["series", "tv"].contains(kind.lowercased()) }
    public var isFolder: Bool { kind.lowercased() == "folder" }
}

/// 同一部片在某个源里的条目（搜索结果的多来源 / 当前条目的版本行）。
public struct ItemSource: Codable, Identifiable, Hashable, Sendable {
    public let itemId: String
    public let sourceId: String
    public let sourceName: String
    public var resolution: String?
    public var progress: Double
    /// 版本显示标签（网盘文件名 / 离线原因）；缺省 nil。
    public var label: String?
    /// 这一版当前是否可播放（离线 / 读取失败时为 false，仍保留展示）。
    public var available: Bool

    public var id: String { itemId }

    public init(itemId: String, sourceId: String, sourceName: String,
                resolution: String? = nil, progress: Double = 0,
                label: String? = nil, available: Bool = true) {
        self.itemId = itemId
        self.sourceId = sourceId
        self.sourceName = sourceName
        self.resolution = resolution
        self.progress = progress
        self.label = label
        self.available = available
    }

    private enum CodingKeys: String, CodingKey {
        case itemId, sourceId, sourceName, resolution, progress, label, available
    }

    /// 核心总是带 available；旧的 / 精简的载荷缺这个键时按可用处理。
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        itemId = try c.decode(String.self, forKey: .itemId)
        sourceId = try c.decode(String.self, forKey: .sourceId)
        sourceName = try c.decode(String.self, forKey: .sourceName)
        resolution = try c.decodeIfPresent(String.self, forKey: .resolution)
        progress = try c.decodeIfPresent(Double.self, forKey: .progress) ?? 0
        label = try c.decodeIfPresent(String.self, forKey: .label)
        available = try c.decodeIfPresent(Bool.self, forKey: .available) ?? true
    }
}

/// 搜索时没有响应的源。
public struct SourceFailure: Codable, Hashable, Sendable {
    public let sourceId: String
    public let sourceName: String
    public let error: String
}

public struct SearchMeta: Codable, Sendable {
    public let indexedCount: Int?
    public let totalCount: Int?
    public let indexing: Bool?
    public let degraded: Bool?
}

/// `dv_hub_discover` 的返回：跨源聚合后的条目 + 分页状态 + 失败来源提示。
public struct Discovery: Codable, Sendable {
    public var items: [MediaItem]
    public var total: Int
    public var more: Bool
    public var errors: [String]
    public var meta: SearchMeta?
    /// 单个非网盘媒体库的聚合游标；旧核心不返回时为 nil。
    public var nextCursor: String?

    public init(items: [MediaItem] = [], total: Int = 0, more: Bool = false,
                errors: [String] = [], nextCursor: String? = nil, meta: SearchMeta? = nil) {
        self.meta = meta
        self.items = items
        self.total = total
        self.more = more
        self.errors = errors
        self.nextCursor = nextCursor
    }
}

/// 聚合搜索结果：去重后的条目 + 失败的源。
public struct SearchResult: Codable, Sendable {
    public var items: [MediaItem]
    public var failed: [SourceFailure] = []

    public init(items: [MediaItem] = [], failed: [SourceFailure] = []) {
        self.items = items
        self.failed = failed
    }
}

public struct Paged<T: Codable & Sendable>: Codable, Sendable {
    public let items: [T]
    public let total: Int
    public let page: Int
    public let pageSize: Int
    /// 分页扩展：自定义源用游标分页时可能没有真实总数（total 可能 <= 0）。
    /// 新核心给 `hasMore`；老核心缺这个键时用 `page * pageSize < total` 推断。
    public let hasMore: Bool?
    /// 自定义源的不透明下一页游标；普通源为 nil。
    public let nextCursor: String?

    public let meta: SearchMeta?

    public init(items: [T], total: Int, page: Int, pageSize: Int,
                hasMore: Bool? = nil, nextCursor: String? = nil, meta: SearchMeta? = nil) {
        self.meta = meta
        self.items = items
        self.total = total
        self.page = page
        self.pageSize = pageSize
        self.hasMore = hasMore
        self.nextCursor = nextCursor
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        items = try c.decode([T].self, forKey: .items)
        total = try c.decode(Int.self, forKey: .total)
        page = try c.decode(Int.self, forKey: .page)
        pageSize = try c.decode(Int.self, forKey: .pageSize)
        hasMore = try c.decodeIfPresent(Bool.self, forKey: .hasMore)
        nextCursor = try c.decodeIfPresent(String.self, forKey: .nextCursor)
        meta = try c.decodeIfPresent(SearchMeta.self, forKey: .meta)
    }

    private enum CodingKeys: String, CodingKey {
        case items, total, page, pageSize, hasMore, nextCursor, meta
    }

    /// 还能不能继续翻页。优先用核心明确给的 `hasMore`，缺省回退旧的 total 推断。
    public var more: Bool {
        if let hasMore { return hasMore }
        return total > 0 && page * pageSize < total
    }

    /// 已知总数：负数是未知 / 未统计，界面不能当成真实数量显示。
    public var knownTotal: Int? {
        total >= 0 ? total : nil
    }
}

public struct Genre: Codable, Identifiable, Hashable, Sendable {
    public let id: String
    public let title: String
}

public struct HttpHeader: Codable, Hashable, Sendable {
    public let name: String
    public let value: String

    public init(name: String, value: String) {
        self.name = name
        self.value = value
    }
}

public struct ImageSource: Codable, Sendable {
    public let url: String
    public let headers: [HttpHeader]
    /// 服务器设的 HTTP 代理；空 = 直连。
    public let proxy: String?
    /// P3 同步图片对象 ID；本机缓存未命中时懒加载到核心缓存再读本地文件。
    public let objectId: String?
}

public struct PlayRecord: Codable, Identifiable, Hashable, Sendable {
    public var id: String { itemId }
    public let itemId: String
    public let title: String
    public let sourceId: String
    public let seriesTitle: String?
    public let parentId: String?
    /// 单集所属剧集的 id：详情页和播放列表按整部剧跨季连续排列。
    public let seriesId: String?
    public var seasonNumber: Int? = nil
    public var episodeNumber: Int? = nil
    public let posterPath: String?
    /// 横版剧照：继续观看卡铺满画面用（与 Windows / Android 同图源）。
    public let backdropPath: String?
    public let positionSeconds: Int
    public let durationSeconds: Int
    public let lastPlayed: Int?

    public var progress: Double {
        durationSeconds <= 0 ? 0 : min(1, max(0, Double(positionSeconds) / Double(durationSeconds)))
    }
}

/// 直播 / 回看节目单条目（核心 `LiveProgramme`，serde camelCase）。
/// 时间是 Unix 毫秒；`playItemId` 是可直接交给 `playSource` 的条目 ID。
public struct LiveProgramme: Codable, Identifiable, Hashable, Sendable {
    public let id: String
    public let title: String
    public let description: String?
    public let posterPath: String?
    public let startMs: Int64
    public let endMs: Int64?
    public let canCatchup: Bool
    public let isLive: Bool
    public let playItemId: String?

    public init(id: String, title: String, description: String? = nil,
                posterPath: String? = nil, startMs: Int64, endMs: Int64? = nil,
                canCatchup: Bool = false, isLive: Bool = false,
                playItemId: String? = nil) {
        self.id = id
        self.title = title
        self.description = description
        self.posterPath = posterPath
        self.startMs = startMs
        self.endMs = endMs
        self.canCatchup = canCatchup
        self.isLive = isLive
        self.playItemId = playItemId
    }

    private enum CodingKeys: String, CodingKey {
        case id, title, description, posterPath, startMs, endMs, canCatchup, isLive, playItemId
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decodeIfPresent(String.self, forKey: .id) ?? ""
        title = try c.decodeIfPresent(String.self, forKey: .title) ?? ""
        description = try c.decodeIfPresent(String.self, forKey: .description)
        posterPath = try c.decodeIfPresent(String.self, forKey: .posterPath)
        startMs = try c.decodeIfPresent(Int64.self, forKey: .startMs) ?? 0
        endMs = try c.decodeIfPresent(Int64.self, forKey: .endMs)
        canCatchup = try c.decodeIfPresent(Bool.self, forKey: .canCatchup) ?? false
        isLive = try c.decodeIfPresent(Bool.self, forKey: .isLive) ?? false
        playItemId = try c.decodeIfPresent(String.self, forKey: .playItemId)
    }
}

public struct Person: Codable, Identifiable, Hashable, Sendable {
    public let id: String
    public let name: String
    public let role: String?
    public let job: String?
    public let imagePath: String?
}

public struct MediaDetail: Codable, Identifiable, Sendable {
    public let nextItemId: String?
    public let id: String
    public let title: String
    public let kind: String
    public let originalTitle: String?
    public let overview: String?
    public let posterPath: String?
    public let backdropPath: String?
    public let logoPath: String?
    public let rating: Double?
    public let releaseDate: String?
    public let runtimeSeconds: Int?
    public var seasonNumber: Int? = nil
    public var episodeNumber: Int? = nil
    public let seasonCount: Int?
    public let localSeasonCount: Int?
    public let episodeCount: Int?
    public let localEpisodeCount: Int?
    public let status: String?
    public let resolution: String?
    public let audioType: String?
    public let colorRange: String?
    public let playItemId: String?
    public let singleChildId: String?
    /// 上一级条目 id：季 → 剧集。播放记录只带季 id 时靠它上溯整部剧。
    public let parentId: String?
    public let isFavorite: Bool?
    public let isWatched: Bool?
    /// 外部库 id（Emby / Jellyfin 的 ProviderIds）：Trakt 精确匹配、详情页链接用。
    public let tmdbId: String?
    public let imdbId: String?
    /// Per-item 风格标签：服务器给了就提取，源没有数据时缺省（nil / 空）。
    public let genres: [String]?
}

/// 播放源随带的轨道表（外挂字幕带下载地址）。
public struct SubtitleTrack: Codable, Hashable, Sendable {
    public let guid: String
    public let language: String?
    public let codec: String?
    public let format: String?
    public let isExternal: Bool
    public let isBitmap: Bool
    /// 外挂字幕的下载地址；内嵌字幕为 nil。请求头用 `PlaySource.headers`。
    public let url: String?
}

public struct PlaySource: Codable, Sendable {
    public let itemId: String
    public let title: String
    public let url: String
    public let headers: [HttpHeader]
    public let isDirect: Bool
    /// 原盘：界面要走挂载 / libbluray，而不是直接丢给 mpv。
    public let disc: Bool
    public let mediaGuid: String
    public let positionSeconds: Int
    public let durationSeconds: Int
    public let posterPath: String?
    public let resolution: String?
    public let colorRange: String?
    public let dolbyVision: Bool
    public let videoCodec: String?
    public let audioCodec: String?
    /// 服务器设的 HTTP 代理；空 = 直连。播放请求也走它。
    public let proxy: String?
    /// ClearKey CENC-DASH 的外挂音轨；交给 mpv `audio-files`。
    public let audioUrl: String?
    /// ClearKey CENC 的临时解密密钥（hex）；只用于本次播放。
    public let decryptionKey: String?
    /// 播放源的轨道表；外挂字幕的 `url` 用来下载。
    public let subtitleStreams: [SubtitleTrack]?
}

public struct AudioInfo: Codable, Hashable, Sendable {
    public let title: String?
    public let language: String?
    public let codec: String?
    public let profile: String?
    public let layout: String?
    public let bitRate: Int64?
    public let channels: Int?
    public let sampleRate: Int?
    public let isDefault: Bool?
    public let isExternal: Bool?
}

public struct SubtitleInfo: Codable, Hashable, Sendable {
    public let title: String?
    public let language: String?
    public let codec: String?
    public let format: String?
    public let isDefault: Bool?
    public let isBitmap: Bool?
    public let isExternal: Bool?
}

public struct MediaInfo: Codable, Sendable {
    public let video: VideoInfo?
    public let audios: [AudioInfo]
    public let subtitles: [SubtitleInfo]
    /// 文件 / 目录路径（详情页「位置」）；本地源只有这一项，服务器可能不给。
    public let path: String?
    /// 文件大小（字节）；电影 / 单集才有，剧集目录可能为空。
    public let sizeBytes: Int64?
    /// 添加日期（unix 秒）：飞牛入库时间 / Emby DateCreated / 本地文件创建时间。
    public let addedAt: Int64?
}

/// 详情页一次取全：媒体信息 + 播放源（两者都是可选，取不到不影响另一边）。
public struct MediaBundle: Codable, Sendable {
    public let info: MediaInfo?
    public let play: PlaySource?
}

public struct VideoInfo: Codable, Sendable {
    public let title: String?
    public let codec: String?
    public let width: Int?
    public let height: Int?
    public let frameRate: Double?
    public let bitRate: Int64?
    public let colorRange: String?
    public let profile: String?
    public let level: Double?
    public let aspectRatio: String?
    public let interlaced: Bool?
    public let bitDepth: Int?
    public let pixelFormat: String?
    public let dolbyVision: Bool?

    /// 「4K」「1080p」这类从尺寸推出来的标签，标题缺失时兜底。
    public var resolutionLabel: String? {
        guard let width, let height, width > 0, height > 0 else { return nil }
        if width >= 3600 { return "4K" }
        if width >= 2500 { return "1440p" }
        if width >= 1800 { return "1080p" }
        if width >= 1200 { return "720p" }
        return "\(width)x\(height)"
    }
}

/// 列表筛选（和 core 的 ListQuery 对齐）。
public struct ListQuery: Codable, Sendable {
    public var kinds: [String] = []
    public var genre: String?
    public var sort: String?
    public var descending: Bool = false
    /// 是否穿过中间层级递归取子项（整部剧一次列出所有集）。
    public var recursive: Bool = false
    /// 自定义源 v2 的动态筛选值；普通适配器忽略。
    public var filters: [String: CustomJSONValue] = [:]
    /// 自定义源 v2 的不透明分页游标。
    public var cursor: String?

    public init(kinds: [String] = [], genre: String? = nil,
                sort: String? = nil, descending: Bool = false,
                recursive: Bool = false,
                filters: [String: CustomJSONValue] = [:], cursor: String? = nil) {
        self.kinds = kinds
        self.genre = genre
        self.sort = sort
        self.descending = descending
        self.recursive = recursive
        self.filters = filters
        self.cursor = cursor
    }
}

/// 展示用分辨率：`high_code`→高清、`standard_code`→标清，其它含下划线的技术码隐藏。
public func readableResolution(_ raw: String?) -> String? {
    guard let value = raw?.trimmingCharacters(in: .whitespaces), !value.isEmpty else { return nil }
    if value.caseInsensitiveCompare("high_code") == .orderedSame { return "高清" }
    if value.caseInsensitiveCompare("standard_code") == .orderedSame { return "标清" }
    return value.contains("_") ? nil : value
}
