import Foundation

/// 一个媒体库在首页上的显示设置。顺序由数组顺序决定。
///
/// - `alias`：只改本机显示名，空 = 用服务器原名；
/// - `hidden`：只隐藏首页入口，不影响搜索 / 详情 / 继续观看。
public struct HomeLibraryEntry: Codable, Sendable, Identifiable, Equatable {
    public var id: String
    public var alias: String
    public var hidden: Bool

    public init(id: String, alias: String = "", hidden: Bool = false) {
        self.id = id
        self.alias = alias
        self.hidden = hidden
    }
}

/// 本地配置：媒体源列表与播放偏好。
/// 存 `~/Library/Application Support/DvPlayer/settings.json`。
public struct AppSettings: Codable, Sendable {
    public var sources: [SourceConfig] = []
    public var lastSourceId: String?
    public var autoConnect: Bool = true
    public var startPage: String = "sources"
    /// 搜索页上次的查询词：切到别的页再回来、重启应用都还在。
    public var searchKeyword: String?
    /// 搜索页的最近搜索记录：最新在前，最多 `SearchPage.historyLimit` 条。
    public var searchHistory: [String] = []
    public var pageSize: Int = 60
    public var showResolution: Bool = true
    public var resumePlayback: Bool = true
    /// 剧集快播完时预加载下一集（提前取地址 + 预热连接）。
    public var prefetchNextEpisode: Bool = true
    /// 媒体库随机播放：开了首页库封面卡右下角出随机播放按钮，
    /// 点一下从库里随机挑一条可播条目直接起播。默认关。
    public var libraryShuffle: Bool = false
    /// 图标导航栏是否钉住展开（v2：56px 紧凑 ↔ 216px 常驻展开）。
    public var railPinned: Bool = false

    /// 每个源首页媒体库的顺序 / 别名 / 隐藏；key = sourceId，数组顺序 = 显示顺序。
    public var homeLibraries: [String: [HomeLibraryEntry]] = [:]

    /// 播放缓冲上限（MB）。默认 512，设置页可选 256 / 512 / 1024 / 2048 / 4096。
    /// 用可选值是为了老配置（没有这个键）能直接解出来，读的时候用 `?? 512`。
    public var bufferSizeMb: Int?

    /// 画面比例模式（`fit` / `fill` / `stretch` / `16:9` / `4:3`）。
    /// 用可选值是为了老配置能直接解出来。
    public var videoAspect: String?

    /// 音频输出设备（mpv 的 `audio-device` 名字）；空 = 系统默认。
    public var audioDevice: String?

    /// 音频直通（AC3 / EAC3 / DTS / TrueHD 交给功放解码）。
    public var audioPassthrough: Bool?

    /// HDR 直通（mpv 的 `target-colorspace-hint`，系统开了 HDR 才有效）。
    public var hdrPassthrough: Bool?

    /// HDR → SDR 的亮度参考（nits）。0 / 缺省 = 自动（100 nit）。
    ///
    /// render API 拿不到显示器的 SDR 白点，按 Apple / Windows 的约定取 100。
    /// 个别显示器观感偏暗或偏亮时，用户可以自己微调；SDR 内容不受影响。
    public var hdrPeakNits: Int?

    /// 播放音量（0–100）。默认 60；在播放窗口或设置页改过就写回这里，
    /// 之后的播放都按最后一次的值起播。
    public var playerVolume: Int?

    /// 播放窗是否置顶（播放页的图钉按钮）。跨会话保留。
    public var alwaysOnTop: Bool?

    /// 字幕外观：设置页 / 播放页「字幕样式」里调，跨文件保留。
    /// 主字幕字号倍数（1 = 原字幕大小）；位置 0–100，0 = 最上，100 = 默认底部。
    public var subtitleScale: Double?
    public var subtitlePosition: Double?
    /// 辅字幕（双语）字号相对主字幕的比例（0.8 = 主字幕的 80%）；
    /// 位置同样 0–100，默认 90（压在主字幕上方一点）。
    public var secondarySubtitleRatio: Double?
    public var secondarySubtitlePosition: Double?

    /// 弹幕默认开关。凭据不在这里：打包时写进 Info.plist（见 DanmakuCredential）。
    public var danmakuEnabled: Bool?
    /// 弹幕显示区域占画面的百分比（10–100，默认 50 = 半屏）。
    /// 可选值是为了老配置（没有这个键）能直接解出来，读的时候用 `?? 50`。
    public var danmakuAreaPercent: Int?
    /// 弹幕字号倍数（70–150，默认 100）。区域只控高度，字号由此单独调。
    public var danmakuFontScalePercent: Int?
    /// 弹幕滚动速度百分比（50–200，默认 100）。
    public var danmakuSpeedPercent: Int?

    /// Trakt 观看记录同步：播放时自动 scrobble。token 不在这里，
    /// 单独存 `trakt.json`（见 TraktTokenStore）。
    public var traktEnabled: Bool?

    /// Trakt 应用凭据。留空就用打包时注入 Info.plist 的默认值。
    public var traktClientId: String?
    public var traktClientSecret: String?

    /// 在线字幕（OpenSubtitles）。API Key 注册即得；用户名 / 密码可选，
    /// 配了才会去换下载用的 token。
    public var openSubtitlesApiKey: String?
    public var openSubtitlesUsername: String?
    public var openSubtitlesPassword: String?
    public var subtitleLanguages: String?

    /// 每日推荐：TMDB v3 API Key。留空 = 只显示豆瓣热门。
    public var tmdbApiKey: String?

    /// GitHub 加速代理的默认前缀。属性初始值、解码回退、设置页占位都引用它，
    /// 别在几处各写一份地址，改默认值时漏一处。
    public static let defaultGithubProxy = "https://v4.gh-proxy.org/"

    /// GitHub 加速代理前缀（如 `https://v4.gh-proxy.org/`）：更新包下载走它。
    /// 空字符串 = 直连。缺省给默认代理，老配置也自动用上。
    public var githubProxy: String? = AppSettings.defaultGithubProxy

    /// TMDB 专用代理（如 `http://127.0.0.1:7897`）。留空跟随系统代理；
    /// 只影响 TMDB 的 API 与海报，豆瓣 / MoviePilot 不走它。
    public var tmdbProxy: String?

    /// MoviePilot 地址（如 https://moviepilot.example.com）与 API Token。
    /// 没匹配到媒体源的推荐条目可以一键推到 MoviePilot 订阅。
    public var moviePilotUrl: String?
    public var moviePilotToken: String?

    public init() {}

    /// 缺字段一律回退默认值：Swift 合成的 Decodable 不会用属性默认值补键，
    /// 老配置少一个非可选字段就会整份解码失败、随后被 save() 清空。
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        sources = try c.decodeIfPresent([SourceConfig].self, forKey: .sources) ?? []
        lastSourceId = try c.decodeIfPresent(String.self, forKey: .lastSourceId)
        autoConnect = try c.decodeIfPresent(Bool.self, forKey: .autoConnect) ?? true
        // 老配置里的 "libraries"（源首页）现在归一到「服务器」页。
        let rawStartPage = try c.decodeIfPresent(String.self, forKey: .startPage) ?? "sources"
        startPage = rawStartPage == "libraries" ? "sources" : rawStartPage
        searchKeyword = try c.decodeIfPresent(String.self, forKey: .searchKeyword)
        searchHistory = try c.decodeIfPresent([String].self, forKey: .searchHistory) ?? []
        pageSize = try c.decodeIfPresent(Int.self, forKey: .pageSize) ?? 60
        showResolution = try c.decodeIfPresent(Bool.self, forKey: .showResolution) ?? true
        resumePlayback = try c.decodeIfPresent(Bool.self, forKey: .resumePlayback) ?? true
        prefetchNextEpisode = try c.decodeIfPresent(Bool.self, forKey: .prefetchNextEpisode) ?? true
        libraryShuffle = try c.decodeIfPresent(Bool.self, forKey: .libraryShuffle) ?? false
        railPinned = try c.decodeIfPresent(Bool.self, forKey: .railPinned) ?? false
        homeLibraries = try c.decodeIfPresent([String: [HomeLibraryEntry]].self,
                                              forKey: .homeLibraries) ?? [:]
        bufferSizeMb = try c.decodeIfPresent(Int.self, forKey: .bufferSizeMb)
        videoAspect = try c.decodeIfPresent(String.self, forKey: .videoAspect)
        audioDevice = try c.decodeIfPresent(String.self, forKey: .audioDevice)
        audioPassthrough = try c.decodeIfPresent(Bool.self, forKey: .audioPassthrough)
        hdrPassthrough = try c.decodeIfPresent(Bool.self, forKey: .hdrPassthrough)
        hdrPeakNits = try c.decodeIfPresent(Int.self, forKey: .hdrPeakNits)
        playerVolume = try c.decodeIfPresent(Int.self, forKey: .playerVolume)
        alwaysOnTop = try c.decodeIfPresent(Bool.self, forKey: .alwaysOnTop)
        subtitleScale = try c.decodeIfPresent(Double.self, forKey: .subtitleScale)
        subtitlePosition = try c.decodeIfPresent(Double.self, forKey: .subtitlePosition)
        secondarySubtitleRatio = try c.decodeIfPresent(Double.self, forKey: .secondarySubtitleRatio)
        secondarySubtitlePosition = try c.decodeIfPresent(Double.self, forKey: .secondarySubtitlePosition)
        danmakuEnabled = try c.decodeIfPresent(Bool.self, forKey: .danmakuEnabled)
        danmakuAreaPercent = try c.decodeIfPresent(Int.self, forKey: .danmakuAreaPercent) ?? 50
        danmakuFontScalePercent = try c.decodeIfPresent(Int.self, forKey: .danmakuFontScalePercent) ?? 100
        danmakuSpeedPercent = try c.decodeIfPresent(Int.self, forKey: .danmakuSpeedPercent) ?? 100
        traktEnabled = try c.decodeIfPresent(Bool.self, forKey: .traktEnabled)
        traktClientId = try c.decodeIfPresent(String.self, forKey: .traktClientId)
        traktClientSecret = try c.decodeIfPresent(String.self, forKey: .traktClientSecret)
        openSubtitlesApiKey = try c.decodeIfPresent(String.self, forKey: .openSubtitlesApiKey)
        openSubtitlesUsername = try c.decodeIfPresent(String.self, forKey: .openSubtitlesUsername)
        openSubtitlesPassword = try c.decodeIfPresent(String.self, forKey: .openSubtitlesPassword)
        subtitleLanguages = try c.decodeIfPresent(String.self, forKey: .subtitleLanguages)
        tmdbApiKey = try c.decodeIfPresent(String.self, forKey: .tmdbApiKey)
        // 缺键（老配置）补默认代理；显式 null / 空串都表示直连。
        githubProxy = c.contains(.githubProxy)
            ? try c.decodeIfPresent(String.self, forKey: .githubProxy)
            : AppSettings.defaultGithubProxy
        tmdbProxy = try c.decodeIfPresent(String.self, forKey: .tmdbProxy)
        moviePilotUrl = try c.decodeIfPresent(String.self, forKey: .moviePilotUrl)
        moviePilotToken = try c.decodeIfPresent(String.self, forKey: .moviePilotToken)
    }

    public static var directory: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory,
                                           in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSHomeDirectory())
        return base.appendingPathComponent("DvPlayer", isDirectory: true)
    }

    public static var fileURL: URL {
        directory.appendingPathComponent("settings.json")
    }

    public static func load() -> AppSettings {
        do {
            let data = try Data(contentsOf: fileURL)
            let settings = try JSONDecoder().decode(AppSettings.self, from: data)
            NSLog("[DvPlayer] 配置：\(fileURL.path)（\(settings.sources.count) 个源）")
            return settings
        } catch {
            // 配置损坏 / 第一次启动都当空的，不让界面起不来。
            NSLog("[DvPlayer] 读配置失败 \(fileURL.path)：\(error.localizedDescription)")
            // 但不要把坏文件直接留着等下一次 save() 覆盖：先备份一份，方便找回源和凭据。
            if FileManager.default.fileExists(atPath: Self.fileURL.path) {
                let stamp = Int(Date().timeIntervalSince1970)
                let backup = Self.directory.appendingPathComponent("settings.json.broken-\(stamp)")
                try? FileManager.default.moveItem(at: Self.fileURL, to: backup)
            }
            return AppSettings()
        }
    }

    public func save() {
        do {
            try FileManager.default.createDirectory(at: Self.directory,
                                                    withIntermediateDirectories: true)
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
            try encoder.encode(self).write(to: Self.fileURL, options: .atomic)
            // 文件里有服务器密码、弹幕 AppSecret、OpenSubtitles 凭据：
            // 默认 0644 会让同机其它本地用户读到，收紧到 0600。
            try? FileManager.default.setAttributes(
                [.posixPermissions: 0o600], ofItemAtPath: Self.fileURL.path)
        } catch {
            NSLog("[DvPlayer] 写入配置失败：\(error.localizedDescription)")
        }
    }
}
