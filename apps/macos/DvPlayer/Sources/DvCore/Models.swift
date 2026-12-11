import Foundation

// 与 core/media/src/models.rs 一一对应（serde camelCase）。
// 这里不做业务判断，只做 JSON ↔ 强类型；字段名故意和后端保持一致，
// 两边对照着看不用翻译。

public struct ApiError: Error, LocalizedError {
    public let message: String
    public init(_ message: String) { self.message = message }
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

    public init(id: String, name: String, kind: String, ok: Bool, error: String?,
                latencyMs: Int? = nil, base: String? = nil) {
        self.id = id
        self.name = name
        self.kind = kind
        self.ok = ok
        self.error = error
        self.latencyMs = latencyMs
        self.base = base
    }
}

public struct MediaLibrary: Codable, Identifiable, Hashable, Sendable {
    public let id: String
    public let title: String
    public let sourceId: String
    public let posterPath: String?
    public let category: String
}

public struct MediaItem: Codable, Identifiable, Hashable, Sendable {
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

/// 同一部片在某个源里的条目（搜索结果的多来源）。
public struct ItemSource: Codable, Identifiable, Hashable, Sendable {
    public let itemId: String
    public let sourceId: String
    public let sourceName: String
    public var resolution: String?
    public var progress: Double = 0

    public var id: String { itemId }
}

/// 搜索时没有响应的源。
public struct SourceFailure: Codable, Hashable, Sendable {
    public let sourceId: String
    public let sourceName: String
    public let error: String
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
}

public struct Genre: Codable, Identifiable, Hashable, Sendable {
    public let id: String
    public let title: String
}

public struct HttpHeader: Codable, Hashable, Sendable {
    public let name: String
    public let value: String
}

public struct ImageSource: Codable, Sendable {
    public let url: String
    public let headers: [HttpHeader]
    /// 服务器设的 HTTP 代理；空 = 直连。
    public let proxy: String?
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
    public let seasonNumber: Int?
    public let episodeNumber: Int?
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

public struct Person: Codable, Identifiable, Hashable, Sendable {
    public let id: String
    public let name: String
    public let role: String?
    public let job: String?
    public let imagePath: String?
}

public struct MediaDetail: Codable, Identifiable, Sendable {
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

    public init(kinds: [String] = [], genre: String? = nil,
                sort: String? = nil, descending: Bool = false) {
        self.kinds = kinds
        self.genre = genre
        self.sort = sort
        self.descending = descending
    }
}
