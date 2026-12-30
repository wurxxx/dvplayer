import AppKit
import Combine
import Foundation
import SwiftUI
import DvCore

/// 播放页右侧「选集」里的一集（和 Windows 的 `PlayEpisode` 对齐）。
struct PlayerEpisode: Identifiable, Hashable {
    let id: String
    let badge: String
    let meta: String
    let posterPath: String?
    let title: String
    /// 服务器标记已看（Emby / 飞牛 watched 透传）；选集列表画「已看」角标，
    /// 和详情页同一条口径。
    let watched: Bool
    var nextItemId: String?
    /// 分页尚未取全时，列表末尾不一定是本季末集。
    var isContainerEnd = false

    enum Continuation: Equatable {
        case episode(String)
        case followingItem(String)
    }

    static func continuation(after id: String, in playlist: [PlayerEpisode],
                             detailNext: String? = nil) -> Continuation? {
        let index = playlist.firstIndex { $0.id == id }
        if let index, index + 1 < playlist.count { return .episode(playlist[index + 1].id) }
        guard let next = index.flatMap({ playlist[$0].nextItemId }) ?? detailNext,
              !next.isEmpty, next != id, !playlist.contains(where: { $0.id == next }) else { return nil }
        return .followingItem(next)
    }

    init(id: String, badge: String, meta: String, posterPath: String?, title: String,
         watched: Bool = false) {
        self.id = id
        self.badge = badge
        self.meta = meta
        self.posterPath = posterPath
        self.title = title
        self.watched = watched
    }

    init(item: MediaItem, number: Int, season: Int?) {
        let badge = season.map { String(format: "S%02dE%02d", $0, number) }
            ?? String(format: "E%02d", number)
        let runtime = MediaText.runtime(item.runtimeSeconds)
        let meta = [readableResolution(item.resolution), runtime]
            .compactMap { $0 }
            .filter { !$0.isEmpty }
            .joined(separator: " · ")

        self.init(id: item.id,
                  badge: badge,
                  meta: meta,
                  posterPath: item.posterPath,
                  title: MediaText.clean(item.title),
                  // 和详情页角标同一条已看口径：服务器标记或进度 ≥ 99.5%。
                  watched: item.isWatched == true || item.progress >= 0.995)
    }

    /// 把一个容器的子项排成播放列表：集号升序，服务器漏号时用未被占用的最小号补。
    /// 补号规则和详情页的 `makeRows` 一致，两边显示同一个号。
    /// 分页不稳（同集多版本排序键相同）时同一份条目可能跨页重复返回：按条目 Id
    /// 去重，重复条目直接丢弃、不再补成新集号——否则同一集会在播放列表里出现
    /// 两次且号不同。
    static func list(from items: [MediaItem], season: Int?) -> [PlayerEpisode] {
        var numbered: [(item: MediaItem, number: Int)] = []
        var missing: [MediaItem] = []
        var used = Set<Int>()
        var seenIds = Set<String>()

        for item in items {
            guard seenIds.insert(item.id).inserted else { continue }
            if let number = item.episodeNumber, number > 0, !used.contains(number) {
                used.insert(number)
                numbered.append((item, number))
            } else {
                missing.append(item)
            }
        }

        if !missing.isEmpty {
            var taken = used
            let upper = max(taken.max() ?? 0, items.count)
            var candidate = 1
            for item in missing {
                while taken.contains(candidate) && candidate <= upper { candidate += 1 }
                numbered.append((item, candidate))
                taken.insert(candidate)
                candidate += 1
            }
        }

        return numbered
            .sorted { $0.number < $1.number }
            .map { PlayerEpisode(item: $0.item, number: $0.number, season: season) }
    }
}

/// 原盘 / 本地文件的播放源：不经过媒体库核心，URL 是本地文件或一份 EDL。
struct LocalPlayback {
    let itemId: String
    let title: String
    let url: String
    let duration: Double
    /// 媒体库里的本地条目（ISO 从媒体库点开时），进度回写到核心而不是本地 JSON。
    var coreItemId: String?
    /// 起播点：本地源已经在核心那边存了续播点。
    var startSeconds: Double?
    /// 盘内菜单：`url` 是 `bd://`，要带 `bluray-device` + `disc-menu`。
    var discMenuIso: String?
    /// 直播 / 直链的请求头与代理（IPTV 订阅头、UA、Referer）。
    var headers: [String: String] = [:]
    var proxy: String?
    /// 直播流：不读 / 不写续播点，也不上报任何观看进度。
    var isLive: Bool = false
}

/// 一张挂载中的原盘：播放器右侧「标题」面板靠它切标题。
///
/// 和 Windows 一样，条目 id 是 `iso:<盘名>:mpls<N>`；每个标题一份
/// 本地进度（从媒体库点开时回写到核心的 ISO 条目）。切标题不用卸载盘，
/// 重新 `prepare` 一份 EDL 再重启 mpv 即可。
struct DiscPlayback {
    let disc: BluRaySession
    /// 从媒体库点开时核心给的片名；直接打开 ISO 时没有。
    let hintTitle: String?
    let coreItemId: String?
    /// 从媒体库续播时核心给的起播点（只对默认标题有意义，菜单里当「继续」用）。
    var suggestedStart: Double?

    var displayName: String {
        if let hint = hintTitle, !hint.isEmpty {
            return hint
        }
        return disc.discName
    }

    private var isoName: String {
        BluRayDisc.deviceName(disc.isoPath)
    }

    func itemId(for title: BluRayTitle) -> String {
        "iso:\(isoName):mpls\(title.id)"
    }

    func title(for itemId: String) -> BluRayTitle? {
        disc.titles.first { self.itemId(for: $0) == itemId }
    }

    /// 盘内菜单的播放源：`bd://` + `--disc-menu`，菜单由 mpv 自己画。
    /// 点按钮后 mpv 自己切标题，壳不用重新生成 EDL。
    func menu() -> LocalPlayback {
        LocalPlayback(itemId: "iso:\(isoName):menu",
                      title: displayName,
                      url: "bd://",
                      duration: disc.titles.map(\.duration).max() ?? 0,
                      coreItemId: coreItemId,
                      startSeconds: 0,
                      discMenuIso: disc.isoPath)
    }

    /// 为一个标题生成播放源（EDL 写到临时目录）。
    func local(_ title: BluRayTitle, start: Double?) -> LocalPlayback? {
        guard let url = disc.prepare(title) else { return nil }
        return LocalPlayback(itemId: itemId(for: title),
                             title: "\(displayName) · 标题 \(title.number)",
                             url: url.path,
                             duration: title.duration,
                             coreItemId: coreItemId,
                             startSeconds: start)
    }

    /// 右侧面板里的标题：正片在前（长的先），花絮按标题号。
    func playlist() -> [PlayerEpisode] {
        let features = disc.titles
            .filter(disc.isFeature)
            .sorted { $0.duration > $1.duration }
        let extras = disc.titles
            .filter { !disc.isFeature($0) }
            .sorted { $0.number < $1.number }

        return (features + extras).map { title in
            PlayerEpisode(id: itemId(for: title),
                          badge: "标题 \(title.number)",
                          meta: "\(disc.isFeature(title) ? "正片" : "花絮")"
                              + " · \(title.durationLabel)",
                          posterPath: nil,
                          title: "\(displayName) · 标题 \(title.number)")
        }
    }
}

/// 播放页音轨 / 字幕菜单的一项。id 是 mpv 的轨道 id（选轨直接用它）。
struct PlayerTrack: Identifiable, Hashable {
    let id: Int64
    let name: String
    let detail: String
    let language: String?
    let title: String?
    let isDefault: Bool
}

/// 画面比例。`fill` 是裁切填满（panscan），`stretch` 不保持宽高比。
enum PlayerAspect: String, CaseIterable, Identifiable {
    case fit
    case fill
    case stretch
    case ratio16x9
    case ratio4x3

    var id: String { rawValue }

    var label: String {
        switch self {
            case .fit: return "适应窗口"
            case .fill: return "填充窗口（裁切）"
            case .stretch: return "拉伸铺满"
            case .ratio16x9: return "强制 16:9"
            case .ratio4x3: return "强制 4:3"
        }
    }

    var keepAspect: Bool { self != .stretch }

    var panscan: Double { self == .fill ? 1 : 0 }

    var aspectOverride: String {
        switch self {
            case .ratio16x9: return "16:9"
            case .ratio4x3: return "4:3"
            default: return "no"
        }
    }
}

/// 播放页的状态：mpv 视图 + 控制条 / 选集要用的所有值。
///
/// 回调都从 `MpvEngine` 的主线程回调进来，所以这里不切队列。
@MainActor
final class PlayerSession: ObservableObject {

    enum Panel {
        case none
        case episodes
        case chapters
        case info
        case subtitles
        case subtitleStyle
        case danmakuArea
    }

    // —— mpv（子进程 + IPC，视频在 mpv 自己的窗口里） ——
    private(set) var mpv: MpvEngine!

    /// 盘内菜单正在显示：方向键 / 回车要转发给 libbluray 的按钮导航，
    /// 播放页自己的快捷键（左右 seek、回车全屏）先让路。
    private(set) var discMenuActive = false

    /// 菜单收起去抖：换页时的瞬时 `disc-menu-active=false` 不算收起。
    private var discMenuLeaveTask: Task<Void, Never>?
    /// 起 mpv 时用的 frame：进程退出后重试要按同一个形状重开。
    private let engineFrame: NSRect
    /// 上次打开失败的参数：错误面板「重试」照原样再跑一次。
    private var retryItemId: String?
    private var retryStartSeconds: Double?

    // —— 正在播的 ——
    @Published private(set) var itemId: String
    @Published private(set) var source: PlaySource?
    @Published private(set) var mediaInfo: MediaInfo?
    @Published private(set) var title: String
    @Published private(set) var seriesTitle: String?
    @Published private(set) var playlist: [PlayerEpisode]
    @Published private(set) var hintTitle: String

    // —— 状态 ——
    @Published var loading = true
    /// mpv 在等缓存（`paused-for-cache`）：出画后在播放窗中间显示一个小状态。
    @Published private(set) var buffering = false
    @Published var error: String?
    @Published var position: Double = 0
    @Published var duration: Double = 0
    @Published var paused = false
    @Published var speed: Double = 1
    @Published var volume: Double = 100
    @Published var muted = false
    @Published var eof = false

    /// 早 EOF 自动重载次数（CDN 截断兜底；每轮加载只重试一次）。
    private var earlyEofRetries = 0

    /// 播放期间不让系统熄屏 / 休眠（暂停时释放，让系统按用户设置正常熄屏）。
    private let sleepBlocker = SleepBlocker()

    // —— 音频输出 / 直通 / HDR ——
    @Published private(set) var audioDevices: [AudioDeviceInfo] = []
    @Published private(set) var audioDevice: String = ""
    @Published private(set) var audioPassthrough = false
    @Published private(set) var hdrPassthrough = false
    /// HDR → SDR 亮度参考（nits）；0 = 自动（100 nit）。
    @Published private(set) var hdrPeakNits = 0

    // —— 轨道 ——
    @Published private(set) var audioTracks: [PlayerTrack] = []
    @Published private(set) var subtitleTracks: [PlayerTrack] = []
    /// 当前文件的章节快照（mpv chapter-list）；空 = 无章节，进度条不画刻度。
    @Published private(set) var chapters: [ChapterMark] = []
    @Published private(set) var selectedAudioId: Int64 = 0
    @Published private(set) var selectedSubtitleId: Int64 = 0
    /// 辅字幕（双语）：0 = 关。mpv 的 `secondary-sid` 槽，字号比主字幕小。
    @Published private(set) var selectedSecondarySubtitleId: Int64 = 0

    // —— 字幕外观（设置页 / 播放页「字幕样式」共用） ——
    /// 主字幕字号倍数（1 = 原字幕大小）。
    @Published private(set) var subtitleScale: Double = 1
    /// 主字幕垂直位置（0–100，0 = 最上，100 = 默认底部）。
    @Published private(set) var subtitlePosition: Double = 100
    /// 辅字幕字号相对主字幕的比例（0.8 = 主字幕的 80%）。
    @Published private(set) var secondarySubtitleRatio: Double = 0.8
    /// 辅字幕垂直位置（默认 90，压在主字幕上方一点）。
    @Published private(set) var secondarySubtitlePosition: Double = 90

    // —— 浮层 ——
    @Published var chromeVisible = true

    /// 上一次重置「控制条 3 秒后隐藏」的时间，见 showChrome()。
    private var lastChromePoke = Date.distantPast
    @Published var panel: Panel = .none
    @Published var toast: String?
    @Published var isFullscreen = false
    /// 窗口置顶（播放页的图钉）：置顶后切到别的 App 也盖在上面。
    @Published var isAlwaysOnTop = false
    /// 窗口控制器接这个：把播放窗的 level 在 .normal / .floating 之间切。
    var onToggleAlwaysOnTop: (() -> Void)?
    /// 画中画：视频画布被重挂到悬浮窗里（主窗 orderOut 全隐，进度条由悬浮窗补偿）。
    @Published private(set) var isPipOpen = false
    /// 画中画悬浮窗控制器（nil = 没开）：自检要拿悬浮窗 / 按钮几何用。
    weak var pipController: PipWindowController?
    /// 播放窗控制器接这个：右侧 PiP 按钮 / 快捷键 P 都走它。
    var onTogglePip: (() -> Void)?
    /// mpv 引擎实例被换掉了（进程死后错误面板「重试」新建实例）：旧画布
    /// 作废，播放窗那边要跟着收画中画、重挂画布。
    var onEngineReplaced: (() -> Void)?
    /// 全屏切换那一拍不要跟着窗口 frame 同步（否则 mpv 会被中间态拽一下）。
    var isFullscreenSwitching = false
    @Published var isScrubbing = false
    @Published var seekPosition: Double = 0
    /// demuxer 缓存到的位置（秒）；进度条画「已缓冲」那一段。
    @Published private(set) var bufferedPosition: Double = 0
    /// 缓存 / 下载速度（字节每秒）。右上角显示，0.05 MB/s 以下不显示。
    @Published private(set) var cacheSpeed: Double = 0

    // —— 画面比例 / 定时关闭 / 片头片尾 ——
    @Published private(set) var aspect: PlayerAspect
    /// 当前视频的显示宽高比（0 = 还不知道）。
    /// 弹幕覆盖层要按它算内容矩形，publish 出来让界面跟着变。
    @Published private(set) var videoAspect: Double = 0
    /// 实际输出的动态范围：DV profile（0 = 不是 DV）与传递函数。
    @Published private(set) var dvProfile: Int = 0
    /// P7 的增强层类型："fel" / "mel"；还没探到就是 nil（只标 DV P7）。
    @Published private(set) var dvElType: String?
    @Published private(set) var outputTransfer: String = ""
    /// mpv 解出来的画面参数；原盘没有服务端媒体信息，chips 靠它们。
    @Published private(set) var videoWidth: Int = 0
    @Published private(set) var videoHeight: Int = 0
    @Published private(set) var videoFps: Double = 0
    @Published private(set) var videoBitrate: Double = 0
    @Published private(set) var videoCodecName: String = ""
    /// 窗口控制器接这个：适应窗口时按视频形状改窗口。
    var onVideoAspect: ((Double) -> Void)?
    @Published private(set) var sleepDeadline: Date?
    /// 定时关闭选的是「本集结束后」。
    @Published private(set) var sleepEndOfEpisode = false
    @Published private(set) var markers = SkipMarker()
    /// 进度进了片尾区间，浮出「跳过片尾」。
    @Published var showSkipOutro = false

    // —— 弹幕 ——
    /// 弹幕设置（总开关 / 显示 / 源 / 关键词）：设置页与播放页面板共用一份。
    @Published private(set) var danmakuSettings: DanmakuSettings
    /// 本集运行时开关：只影响这一次播放，不写设置。
    @Published private(set) var danmakuItemEnabled = true
    /// 实际是否显示 = 设置页总开关 && 本集开关。
    var danmakuEnabled: Bool { danmakuSettings.isVisible(itemEnabled: danmakuItemEnabled) }
    /// 设置页改了总开关：同步到已经开着的播放窗。
    private var danmakuSettingsObserver: AnyCancellable?
    @Published private(set) var danmakuStatus: String?
    /// 手动搜索：进行中 / 结果 / 失败原因。
    @Published private(set) var danmakuSearching = false
    @Published private(set) var danmakuSearchResults: [DanmakuSearchResult] = []
    @Published private(set) var danmakuSearchError: String?
    private var danmakuTask: Task<Void, Never>?
    private var danmakuSearchTask: Task<Void, Never>?
    private var danmakuNoticeShown = false
    /// 这份弹幕是不是本地导入的（导入后改设置只重排，不重新联网覆盖）。
    private var danmakuImported = false
    /// 本会话内按 episodeId 缓存最近解析的弹幕：改区域只重排版，不再联网。
    /// 和 Windows 一样最多留 8 集，长剧连续切集不会一直堆内存。
    private static let danmakuCacheLimit = 8
    private var danmakuCommentsCache: [Int: [DanmakuComment]] = [:]
    /// 当前弹幕对应的 episodeId，区域重载时复用上面的缓存。
    private var danmakuEpisodeId: Int?
    /// 区域调整的防抖任务。
    private var danmakuAreaTask: Task<Void, Never>?
    /// 覆盖层排版结果：关弹幕 / 没加载时为 nil，播放页直接按它画。
    @Published private(set) var danmakuPlan: DanmakuPlan?
    /// 弹幕覆盖层的位置采样（位置 + 墙钟锚点）：覆盖层据此按显示帧率外推。
    @Published private(set) var danmakuSample = DanmakuPositionSample()

    // —— Trakt 观看记录 ——
    /// 剧名对应的首播年份（详情页带下来），同名重拍版靠它区分。
    /// 换片复用同一个会话，这几项跟着新的播放目标一起更新。
    private var seriesYear: Int?
    /// 整部片 / 整部剧的 TMDB、IMDb id：Trakt 用 id 精确匹配，不受译名影响。
    private var seriesTmdbId: String?
    private var seriesImdbId: String?
    private let traktEnabled: Bool
    /// idle / playing / paused / stopped
    private var traktState = "idle"
    private var traktMatch: TraktMatch?

    // —— 在线字幕 ——
    @Published private(set) var subtitleResults: [SubtitleResult] = []
    @Published private(set) var subtitleSearching = false
    @Published private(set) var subtitleError: String?

    // —— 由窗口控制器接上的动作 ——
    var onClose: (() -> Void)?
    var onToggleFullscreen: (() -> Void)?

    private var localSource: LocalPlayback?
    /// 原盘：切标题时重新生成 EDL，不卸载盘。
    private let discSource: DiscPlayback?
    private var initialStart: Double?
    private var loadToken = 0
    private var continuationTask: Task<Void, Never>?

    /// loadURL 之后到新文件的 `file-loaded` 之前为 true：切集复用同一个 mpv，
    /// 旧文件的 time-pos 回调这时还在路上。放过去会把刚重置的播放位置盖成
    /// 上一集的片尾，周期上报 / 关窗上报还会把旧集片尾记到新集头上
    /// （飞牛 ≥90% 标已看、续播点写错都出在这一段）。
    private var ignoringStalePositions = false
    /// 音轨 / 字幕各自套用一次：字幕轨常比音轨晚到，不能共用标记。
    private var audioPrefsApplied = false
    private var subtitlePrefsApplied = false
    /// 辅字幕也只恢复一次：主字幕套完之后按语言 / 标题找，别被多次轨道回调反复覆盖。
    private var secondaryPrefsApplied = false
    /// 同目录外挂字幕是否都进 `track-list` 了：没到齐先不套用字幕
    /// 偏好，否则会把「第 2 张外挂」套到内嵌轨上。
    private var sidecarSubsReady = true
    /// 服务端外挂字幕还有几张没下载完。
    private var pendingServerSubtitles = 0
    /// 媒体信息请求已结束（成功与否），字幕自动选择不用再等它。
    private var mediaInfoLoaded = false
    private var isStopped = false
    private var launchStart: Double = 0
    private var launchAt = Date()
    /// 首帧判定基准：起播点；片头跳过后改到跳到的位置。
    private var loadingFloor: Double = 0
    /// 巡检用：假装首帧一直没来（`DVPLAYER_OPENING_HOLD=1`），验证慢网络遮罩。
    private static let openingHold =
        ProcessInfo.processInfo.environment["DVPLAYER_OPENING_HOLD"] == "1"
    /// 巡检用：出画后强制显示「正在缓冲…」状态（`DVPLAYER_BUFFERING_HOLD=1`）。
    private static let bufferingHold =
        ProcessInfo.processInfo.environment["DVPLAYER_BUFFERING_HOLD"] == "1"
    /// 每集的 RPU 探测只做一次（mpv 会反复推 video-params）。
    private var doviProbeStarted = false
    /// 按条目缓存 FEL / MEL：切回来不再重复读码流。
    private static var doviCache: [String: String] = [:]
    private var lastReportAt = Date.distantPast
    /// 上一次上报的秒数：暂停时周期上报跳过没变的位置。
    private var lastReportedPosition: Double = -1
    /// 上报地板：服务端续播点只增不减，从头看 / 回退不洗掉大位置（见 `PlaybackReportFloor`）。
    private var reportFloor = PlaybackReportFloor()
    private var hideTask: Task<Void, Never>?
    private var toastTask: Task<Void, Never>?
    private var reportTimer: Timer?
    private var aboutToClose = false
    /// 加载超时计时（见 startLoadTimeout）。
    private var loadTimeoutTask: Task<Void, Never>?
    /// 音量落盘去抖（见 persistVolume）。
    private var volumeSaveTask: Task<Void, Never>?
    /// 字幕外观落盘去抖（见 persistSubtitleStyle）。
    private var subtitleStyleSaveTask: Task<Void, Never>?
    /// 这次加载是不是被 30 秒超时判过：首帧晚到时要把那条错误收掉。
    private var loadTimedOut = false

    private static let reportEvery: TimeInterval = 10
    /// 剧集快播完时预加载下一集（设置 → 播放）。
    private let prefetchEnabled: Bool
    /// 自检：`DVPLAYER_PREFETCH_TEST=1` 时把阈值放大，起播就触发预取。
    private static let prefetchLead: Double =
        ProcessInfo.processInfo.environment["DVPLAYER_PREFETCH_TEST"] == "1"
        ? 1_000_000 : NextEpisodePrefetch.leadSeconds

    init?(itemId: String,
          startSeconds: Double?,
          playlist: [PlayerEpisode] = [],
          seriesTitle: String? = nil,
          seriesYear: Int? = nil,
          seriesTmdbId: String? = nil,
          seriesImdbId: String? = nil,
          hintTitle: String? = nil,
          frame: NSRect,
          local: LocalPlayback? = nil,
          disc: DiscPlayback? = nil) {
        let effectiveId = local?.itemId ?? itemId
        self.itemId = effectiveId
        self.localSource = local
        self.discSource = disc
        self.initialStart = startSeconds
        self.playlist = playlist
        self.seriesTitle = Self.cleanSeries(seriesTitle)
        self.seriesYear = seriesYear
        self.seriesTmdbId = Self.cleanId(seriesTmdbId)
        self.seriesImdbId = Self.cleanId(seriesImdbId)
        self.hintTitle = hintTitle ?? ""
        self.title = local?.title ?? hintTitle ?? "正在播放"
        let settings = AppSettings.load()
        self.prefetchEnabled = settings.prefetchNextEpisode
        self.volume = Double(min(100, max(0, settings.playerVolume ?? 60)))
        self.aspect = PlayerAspect(rawValue: settings.videoAspect ?? "") ?? .fit
        self.danmakuSettings = settings.effectiveDanmaku
        self.traktEnabled = settings.traktEnabled ?? true
        self.audioPassthrough = settings.audioPassthrough ?? false
        self.hdrPassthrough = settings.hdrPassthrough ?? false
        self.hdrPeakNits = max(0, settings.hdrPeakNits ?? 0)
        self.audioDevice = settings.audioDevice ?? ""
        // 字幕外观跨文件 / 跨会话保留；和 MpvEngine 读的是同一份配置。
        let subtitleStyle = settings.effectiveSubtitleStyle
        self.subtitleScale = subtitleStyle.size
        self.subtitlePosition = subtitleStyle.position
        self.secondarySubtitleRatio = subtitleStyle.secondaryRatio
        self.secondarySubtitlePosition = subtitleStyle.secondaryPosition
        // 播放页调过的四项盖在全局值上；设置页的全局值不动。
        if let style = TrackPrefs.styleOverrides(effectiveId) {
            if let value = style.scale { self.subtitleScale = Self.clamp(value, 0.6, 1.6) }
            if let value = style.position { self.subtitlePosition = Self.clamp(value, 0, 100) }
            if let value = style.ratio { self.secondarySubtitleRatio = Self.clamp(value, 0.4, 1.2) }
            if let value = style.secondaryPosition {
                self.secondarySubtitlePosition = Self.clamp(value, 0, 100)
            }
        }
        // 置顶状态跨会话保留：上次开着，下次开播放窗还是置顶。
        self.isAlwaysOnTop = settings.alwaysOnTop ?? false
        self.markers = SkipMarkerStore.marker(for: Self.cleanSeries(seriesTitle) ?? effectiveId)

        guard let engine = MpvEngine(frame: frame,
                                     startSeconds: local == nil ? startSeconds : nil) else {
            return nil
        }
        engineFrame = frame
        mpv = engine
        wire(engine)
        // MpvEngine 用全局值起播；这里把按影片覆盖补推过去（不写回全局）。
        applySubtitleStyle()
        // 设置页是另一个窗口：总开关变化要即时反映到正在播放的播放器。
        danmakuSettingsObserver = AppState.shared.$settings
            .map { $0.effectiveDanmaku.enabled }
            .removeDuplicates()
            .sink { [weak self] enabled in
                guard let self, self.danmakuSettings.enabled != enabled else { return }
                self.applyDanmakuMasterEnabled(enabled)
            }
    }

    /// 把回调和 mpv 实例接上。进程退出后重试会换一个新实例，所以单独拿出来。
    private func wire(_ engine: MpvEngine) {
        engine.onPosition = { [weak self] position, duration in
            self?.handlePosition(position, duration)
        }
        engine.onPause = { [weak self] paused in
            guard let self else { return }
            self.paused = paused
            // 弹幕锚点跟着暂停 / 恢复重采样：冻结在当前媒体时间，恢复时不回跳。
            self.restampDanmakuSample(paused: paused)
            if paused {
                self.traktPause()
            } else {
                self.traktResume()
                self.traktStartIfNeeded()
            }
            self.refreshSleepBlocker()
        }
        engine.onBuffering = { [weak self] value in
            self?.buffering = value
        }
        engine.onDiscMenu = { [weak self, weak engine] in
            // 盘内菜单显示 / 收起：收起说明按钮点完了，正片开始。
            guard let self, let engine, self.mpv === engine else { return }
            self.discMenuActive = engine.discMenuActive
            NSLog("[Play] disc menu active=\(self.discMenuActive)")
            self.discMenuLeaveTask?.cancel()
            if engine.discMenuActive {
                // 菜单出来了：把壳的控件全部收掉，只留盘自己的界面。
                self.chromeVisible = false
                self.hideTask?.cancel()
                // 盘菜单接管画面：单击藏起的状态一并清掉，菜单收起后按正常状态恢复。
                self.cancelSurfaceChromeHide()
                self.surfaceChromeSleeping = false
            } else {
                // 菜单换页（一级 → 二级）时 mpv 会瞬间报一次 false 再报 true
                // （实测只隔 20～40ms）。等 false 稳住才算真的进正片。
                self.discMenuLeaveTask = Task { [weak self] in
                    try? await Task.sleep(nanoseconds: 700_000_000)
                    guard !Task.isCancelled, let self, !self.discMenuActive else { return }
                    self.showChrome()
                    self.bindPlayingDiscTitle()
                }
            }
        }
        engine.onLoaded = { [weak self] duration in
            guard let self else { return }
            // 新文件的回调开始进来了，旧文件的尾巴到此为止。
            self.ignoringStalePositions = false
            // 这里只代表文件头拿到了，不代表已经出了第一帧（慢网络下还会继续缓冲）。
            // 黑底等 `video-frame-info` 或 handlePosition 确认真的出画再收。
            if duration > 1 {
                self.duration = duration
            }
            NSLog("[Play] loaded \(self.itemId) duration=\(Int(self.duration))s")
            self.syncAudioConfig()
            self.applyAspect()
            self.applyTrackPrefsIfNeeded()
            self.skipIntroIfNeeded()
            self.loadDanmakuIfNeeded()
        }
        engine.onFirstFrame = { [weak self, weak engine] in
            // 换集时旧进程可能还有一帧在路上：只认当前这个 mpv。
            guard let self, let engine, self.mpv === engine,
                  !Self.openingHold else { return }
            // 兜底：个别流不发 file-loaded 时，首帧也当作新文件回调的开始。
            self.ignoringStalePositions = false
            self.finishLoading("first-frame")
            // 真正出画了才算在播：这时按当前 paused / eof 决定是否阻止熄屏。
            // 不在这里补一次的话，起播时 paused 可能还是上一集的值。
            self.refreshSleepBlocker()
        }
        engine.onEOF = { [weak self] in
            self?.handleEOF()
        }
        engine.onTracks = { [weak self] audio, subs, aid, sid in
            self?.handleTracks(audio, subs, aid, sid)
        }
        engine.onChapters = { [weak self] marks in
            self?.chapters = marks
        }
        engine.onVideoAspect = { [weak self] aspect in
            guard let self else { return }
            self.videoAspect = aspect
            self.onVideoAspect?(aspect)
        }
        engine.onVideoRange = { [weak self] profile, transfer in
            guard let self else { return }
            self.dvProfile = profile
            self.outputTransfer = transfer
            self.probeDolbyVisionIfNeeded()
        }
        engine.onVideoStats = { [weak self] width, height, fps, bitrate, codec in
            guard let self else { return }
            self.videoWidth = width
            self.videoHeight = height
            self.videoFps = fps
            self.videoBitrate = bitrate
            self.videoCodecName = codec
        }
        engine.onAudioConfig = { [weak self] in
            self?.syncAudioConfig(verbose: false)
        }
        // 观察的回调可能先于这一行到达，也可能晚到；先搬一次已有的值。
        syncAudioConfig(verbose: false)
        engine.onCacheTime = { [weak self] cache in
            guard let self else { return }
            // 刚 seek 回来缓存位置可能还落在进度后面，至少画到已观看那。
            self.bufferedPosition = max(cache, self.position)
        }
        engine.onCacheSpeed = { [weak self] bytesPerSecond in
            self?.cacheSpeed = bytesPerSecond
        }
        engine.onSpeed = { [weak self] speed in
            guard let self else { return }
            self.speed = speed
            self.restampDanmakuSample(speed: speed)
        }
        engine.onVolume = { [weak self] volume, muted in
            guard let self else { return }
            self.volume = volume
            self.muted = muted
        }
        engine.onError = { [weak self] message in
            guard let self else { return }
            self.loading = false
            self.error = message
            NSLog("[Play] error \(self.itemId): \(message)")
        }
    }

    // MARK: - 起播 / 切集

    func start() async {
        if let localSource {
            await beginLocal(localSource)
            return
        }

        await begin(itemId: itemId, startSeconds: initialStart)
    }

    /// 菜单收起后 mpv 已经切到正片：把条目 id 从 `iso:<盘>:menu` 换成这条
    /// 正片的 `iso:<盘>:mpls<N>`。否则续播点记在菜单上（时长几分钟），
    /// 下次从菜单重开时进度对不上。
    ///
    /// 判定靠时长：菜单期是菜单 playlist（几分钟），切到正片后变成该标题
    /// 的时长，和 `DiscPlayback.disc.titles` 里的编号对得上。
    private func bindPlayingDiscTitle() {
        guard let discSource, localSource?.discMenuIso != nil else { return }
        let item = itemId
        // 菜单本身也是一个 playlist（这张盘是 30 分钟的版本选择循环）。
        // 菜单收起后可能还有一级子菜单在放同一段循环，duration 没变，
        // 那时不能绑——所以只在时长离开菜单期时长之后才认。
        let menuDuration = duration
        Task { @MainActor [weak self] in
            for _ in 0..<12 {
                // 切标题后 mpv 要重开 demuxer，duration 晚一点才更新。
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                guard let self, self.itemId == item, self.duration > 0 else { return }
                guard abs(self.duration - menuDuration) > 5 else { continue }
                guard let matched = discSource.disc.titles
                    .min(by: { abs($0.duration - self.duration) < abs($1.duration - self.duration) }),
                    abs(matched.duration - self.duration) <= 5
                else { continue }

                let bound = discSource.itemId(for: matched)
                guard bound != self.itemId else { return }
                NSLog("[Play] disc title bind \(self.itemId) -> \(bound) "
                      + "mpls=\(matched.id) dur=\(Int(self.duration))")
                self.itemId = bound
                return
            }
            NSLog("[Play] disc title bind none (menu dur=\(Int(menuDuration)))")
        }
    }

    /// 本地播放：不取核心播放源、不拉媒体信息，续播点读本地文件。
    private func beginLocal(_ local: LocalPlayback) async {
        // 点开本地文件后、真正开始前窗口可能已经关了。
        guard !isStopped else { return }
        loadToken += 1
        let token = loadToken
        loading = true
        // 新一轮起播 / 切集：上一集的单击隐藏状态不带过来；加载期间壳常亮。
        cancelSurfaceChromeHide()
        surfaceChromeSleeping = false
        enterLoadingChrome()
        buffering = false
        error = nil
        loadTimedOut = false
        eof = false
        earlyEofRetries = 0
        position = 0
        seekPosition = 0
        // 同 begin()：守卫和 position = 0 一起置，别等 loadURL 前。
        ignoringStalePositions = true
        // 切集前把上一集挂起的按影片样式落盘（此时 itemId / 样式值还是旧的）。
        flushSubtitleStyle()
        audioPrefsApplied = false
        subtitlePrefsApplied = false
        secondaryPrefsApplied = false
        pendingServerSubtitles = 0
        mediaInfoLoaded = false
        audioTracks = []
        subtitleTracks = []
        chapters = []
        // 上一集的在线字幕搜索结果不能带到这一集。
        subtitleResults = []
        subtitleError = nil
        subtitleSearching = false
        selectedAudioId = 0
        selectedSubtitleId = 0
        selectedSecondarySubtitleId = 0
        mediaInfo = nil
        panel = .none
        showSkipOutro = false
        videoAspect = 0
        dvProfile = 0
        dvElType = nil
        doviProbeStarted = false
        outputTransfer = ""
        videoWidth = 0
        videoHeight = 0
        videoFps = 0
        videoBitrate = 0
        videoCodecName = ""
        bufferedPosition = 0
        cacheSpeed = 0
        markers = SkipMarkerStore.marker(for: markerKey)
        danmakuTask?.cancel()
        danmakuAreaTask?.cancel()
        danmakuSearchTask?.cancel()
        danmakuSearching = false
        danmakuSearchResults = []
        danmakuSearchError = nil
        danmakuImported = false
        danmakuEpisodeId = nil
        danmakuStatus = nil
        danmakuPlan = nil
        danmakuSample = DanmakuPositionSample()
        // 切到下一集 / 新开播放：本集开关恢复为开，实际显示仍看设置页总开关。
        danmakuItemEnabled = true

        source = nil
        localSource = local
        itemId = local.itemId
        applyPerItemSubtitleStyle()
        title = local.title
        duration = local.duration

        let start = local.isLive ? 0 : (local.startSeconds ?? LocalProgressStore.get(local.itemId))
        // 上报地板：本地播放以起播点为基线（本地进度文件就是它的「服务端位置」）。
        reportFloor.reset(serverPositionSeconds: Int(start))
        launchStart = start
        launchAt = Date()
        loadingFloor = start
        lastReportAt = Date()
        lastReportedPosition = -1

        NSLog("[Play] local load \(local.itemId) from=\(String(format: "%.1f", start)) " +
              "dur=\(Int(local.duration))")
        if let iso = local.discMenuIso {
            // 盘内菜单：libbluray 的 HDMV 导航，菜单由 mpv 的 IG overlay 渲染。
            NSLog("[Play] disc menu iso=\((iso as NSString).lastPathComponent)")
            mpv.setDiscMenu(device: iso, enabled: true)
            discMenuActive = true
        } else {
            mpv.setDiscMenu(device: nil, enabled: false)
            discMenuActive = false
        }

        ignoringStalePositions = true
        mpv.loadURL(local.url, headers: local.headers, start: start, proxy: local.proxy)
        if !local.isLive { startReporting() }
        startLoadTimeout(token: token)
    }

    private func begin(itemId: String, startSeconds: Double?, followingSeason: Bool = false) async {
        continuationTask?.cancel()
        continuationTask = nil
        // 错误面板的「重试」按这次参数再来一遍。
        retryItemId = itemId
        retryStartSeconds = startSeconds

        guard let core = AppState.shared.core else {
            error = "未连接媒体源。"
            loading = false
            return
        }

        loadToken += 1
        let token = loadToken
        // 先不要置 loading：旧文件的 position 回调还在来（切集复用同一个 mpv），
        // 那些回调会走 finishLoading 把黑底收掉，新文件还没开始加载就露出旧画面。
        buffering = false
        error = nil
        loadTimedOut = false
        eof = false
        earlyEofRetries = 0
        position = 0
        seekPosition = 0
        // 守卫必须在这里（和 position = 0 同一同步块）就置上：接着要 await 取
        // 播放地址，这一秒里旧文件的 time-pos / duration 尾巴还在路上（EOF 时
        // 必发），放进来会把上一集片尾写进这一集的 position——Emby 按 ≥90%
        // 标已看就出在这一段。等 loadURL 前再置就晚了。
        ignoringStalePositions = true
        // 切集前把上一集挂起的按影片样式落盘（此时 itemId / 样式值还是旧的）。
        flushSubtitleStyle()
        audioPrefsApplied = false
        subtitlePrefsApplied = false
        secondaryPrefsApplied = false
        pendingServerSubtitles = 0
        mediaInfoLoaded = false
        audioTracks = []
        subtitleTracks = []
        chapters = []
        // 上一集的在线字幕搜索结果不能带到这一集。
        subtitleResults = []
        subtitleError = nil
        subtitleSearching = false
        selectedAudioId = 0
        selectedSubtitleId = 0
        selectedSecondarySubtitleId = 0
        mediaInfo = nil
        panel = .none
        showSkipOutro = false
        videoAspect = 0
        dvProfile = 0
        dvElType = nil
        doviProbeStarted = false
        outputTransfer = ""
        videoWidth = 0
        videoHeight = 0
        videoFps = 0
        videoBitrate = 0
        videoCodecName = ""
        bufferedPosition = 0
        cacheSpeed = 0
        markers = SkipMarkerStore.marker(for: markerKey)
        danmakuTask?.cancel()
        danmakuAreaTask?.cancel()
        danmakuSearchTask?.cancel()
        danmakuSearching = false
        danmakuSearchResults = []
        danmakuSearchError = nil
        danmakuImported = false
        danmakuEpisodeId = nil
        danmakuStatus = nil
        danmakuPlan = nil
        danmakuSample = DanmakuPositionSample()
        // 切到下一集 / 新开播放：本集开关恢复为开，实际显示仍看设置页总开关。
        danmakuItemEnabled = true

        NSLog("[Play] open \(itemId) playlist=\(playlist.count) start=\(startSeconds.map { String($0) } ?? "resume")")

        do {
            // 下一集可能已经预取过：直接用缓存，省掉一次取地址的往返。
            let source: PlaySource
            if let cached = NextEpisodePrefetch.shared.take(itemId) {
                NSLog("[Prefetch] use cached \(itemId)")
                source = cached
            } else {
                source = try await core.playSource(itemId)
            }
            guard token == loadToken, !isStopped else { return }

            self.itemId = itemId
            applyPerItemSubtitleStyle()
            self.source = source
            duration = Double(source.durationSeconds)
            title = displayTitle(source, itemId: itemId)

            // 起播点裁决：显式起播点（「继续观看」入口传的记录位置 / 「重头看」
            // 的 0）不受「从上次位置继续」开关门控；片尾守卫对所有起播点生效。
            let start = ResumeGuard.resolveStart(
                serverPositionSeconds: source.positionSeconds,
                durationSeconds: source.durationSeconds,
                startSeconds: startSeconds,
                resumeEnabled: AppSettings.load().resumePlayback)
            // 上报地板：重置为起播这一刻的服务端位置，本次会话的上报不会低于它。
            reportFloor.reset(serverPositionSeconds: source.positionSeconds)
            launchStart = start
            launchAt = Date()
            loadingFloor = start
            // 从起播开始计时：否则第一个位置回调用「很久没报过」立刻上报一次，
            // 这时 duration 还没下来，会把记录写成 0。
            lastReportAt = Date()
        lastReportedPosition = -1

            let headers: [String: String] = Dictionary(
                source.headers.map { ($0.name, $0.value) },
                uniquingKeysWith: { _, last in last })
            NSLog("[Play] load \(itemId) from=\(String(format: "%.1f", start)) dur=\(source.durationSeconds)")
            // 拿到地址、真正要 loadfile 了才盖上黑底。
            loading = true
            // 新一轮起播 / 切集：上一集的单击隐藏状态不带过来；加载期间壳常亮。
            cancelSurfaceChromeHide()
            surfaceChromeSleeping = false
            enterLoadingChrome()
            ignoringStalePositions = true
            mpv.loadURL(source.url, headers: headers, start: start, proxy: source.proxy,
                        audioUrl: source.audioUrl, decryptionKey: source.decryptionKey)
            prepareServerSubtitles(source, token: token)
            startReporting()
            startLoadTimeout(token: token)

            Task { await loadMediaInfo(itemId: itemId) }
            if followingSeason {
                continuationTask = Task { [weak self] in
                    do {
                        let episodes = try await PlaylistLoader.loadFollowingSeason(core: core, itemId: itemId)
                        guard let self, !Task.isCancelled, token == self.loadToken,
                              !self.isStopped, !episodes.isEmpty else { return }
                        self.setPlaylist(episodes, seriesTitle: nil)
                    } catch {
                        if !Task.isCancelled { NSLog("[Play] following season playlist unavailable") }
                    }
                }
            }
        } catch {
            guard token == loadToken, !isStopped else { return }
            loading = false
            loadTimeoutTask?.cancel()
            loadTimeoutTask = nil
            self.error = error.localizedDescription
            NSLog("[Play] source failed \(itemId): \(error.localizedDescription)")
        }
    }

    func switchTo(itemId: String) {
        guard itemId != self.itemId || error != nil else { return }

        // 自检缝：悬浮窗切集自检要绕开核心取地址（本地直开没有媒体源 id），
        // 置了 override 就走它，真实播放路径不感知。
        if let override = episodeSwitchOverride {
            let id = itemId
            Task { await override(id) }
            return
        }

        // 换集前先把这一集的 Trakt scrobble 收掉，新集从头计时。
        traktResetForNextItem()

        // 媒体库源：切走前把当前集的进度记下并发 stopped，
        // 否则这一集的「看到哪」停在切集前最后一次周期上报的位置。
        if discSource == nil, !eof, position > 0 {
            report(position, stopped: true)
        }

        // 原盘：同一个窗口换标题，重新生成 EDL 再重启 mpv，不查核心。
        if let discSource {
            guard let title = discSource.title(for: itemId) else {
                toast("找不到这个标题")
                return
            }

            // 切走前把当前标题的进度记下，切回来还能续。
            report(position)
            // 侧栏直开的原盘读本地进度；媒体库条目只有一个续播点，切标题从头来。
            let start: Double? = discSource.coreItemId == nil ? nil : 0
            guard let local = discSource.local(title, start: start) else {
                toast("读不到这个标题的视频片段")
                return
            }

            NSLog("[Play] disc switch \(itemId) title=\(title.number) mpls=\(title.id)")
            Task { await beginLocal(local) }
            return
        }

        Task { await begin(itemId: itemId, startSeconds: 0) }
    }

    /// 右边面板这一趟列的是原盘标题还是剧集。
    var isDisc: Bool { discSource != nil }

    /// 错误面板的「重试」：地址没取到就重新取；播放器进程退出就换个新进程。
    func retry() {
        guard !isStopped else { return }
        let id = retryItemId ?? itemId
        let start = retryStartSeconds
        NSLog("[Play] retry item=\(id) start=\(start.map { String($0) } ?? "resume") " +
              "mpvAlive=\(mpv.isAlive)")

        error = nil
        // 同步进入加载态：取地址 / 重连可能等上一会儿，期间不能停在无黑底、
        // 无加载胶囊且壳还能点的空档。begin() 内部还会按新 token 再盖一次。
        loading = true
        buffering = false
        cancelSurfaceChromeHide()
        surfaceChromeSleeping = false
        enterLoadingChrome()

        // mpv 子进程已经退出，或 IPC 已经断了：这个实例不能再复用，换个新实例再试。
        if !mpv.isAlive || !mpv.isReady {
            let dead = mpv
            Task { await dead?.shutdown() }
            guard let engine = MpvEngine(frame: engineFrame, startSeconds: nil) else {
                loading = false
                error = "播放器启动失败"
                return
            }
            mpv = engine
            wire(engine)
            // 画布换了：播放窗那边收掉画中画（旧画布随旧引擎作废）。
            onEngineReplaced?()
        }

        // 本地文件 / 原盘不走核心取地址，照原来的入口再来一次。
        if let localSource {
            Task { await beginLocal(localSource) }
            return
        }

        Task { await begin(itemId: id, startSeconds: start) }
    }

    func playEpisode(_ episode: PlayerEpisode) {
        switchTo(itemId: episode.id)
    }

    /// 能不能在这个会话里原地换片：本地文件和原盘各有自己的播放源，
    /// 换片得走各自的入口（原盘还要重新生成 EDL）。
    var canLoadInPlace: Bool { localSource == nil && discSource == nil }

    /// 同一个窗口换片：复用现有 mpv 核心与 NSOpenGLContext，只把新条目
    /// loadfile 进去。
    ///
    /// 不新建第二个画布。Apple 的 OpenGL-on-Metal 在「新上下文开始出帧、
    /// 旧上下文正在销毁」时会踩坏内部资源表（崩溃栈固定落在
    /// GLRResourceList::addResource），换集实测 4/6 崩；就算换会话前先同步
    /// 销毁核心并释放上下文，8 轮里仍会复发一次。复用后全程只有一个上下文。
    func loadNewItem(itemId: String,
                     startSeconds: Double?,
                     playlist: [PlayerEpisode],
                     seriesTitle: String?,
                     seriesYear: Int?,
                     seriesTmdbId: String?,
                     seriesImdbId: String?,
                     hintTitle: String?) {
        guard canLoadInPlace, itemId != self.itemId || error != nil else { return }

        // 切走前把这一集的进度收掉，否则「看到哪」停在最后一次周期上报。
        if !eof, position > 0 {
            report(position, stopped: true)
        }
        traktResetForNextItem()

        self.playlist = playlist
        self.seriesTitle = Self.cleanSeries(seriesTitle)
        self.seriesYear = seriesYear
        self.seriesTmdbId = Self.cleanId(seriesTmdbId)
        self.seriesImdbId = Self.cleanId(seriesImdbId)
        self.hintTitle = hintTitle ?? ""
        // itemId / 标题 / 起播点由 begin 统一落，和 switchTo 同一条路径。
        Task { await begin(itemId: itemId, startSeconds: startSeconds) }
    }

    /// 换会话（换片 / 详情页点另一集）前彻底收掉旧播放器：
    /// 销毁渲染上下文 + 销毁 mpv 核心，同步等它做完（最多 0.6s）。
    ///
    /// 只拆渲染上下文不够：旧核心在别的线程销毁 vo / libplacebo 的 GL 对象时，
    /// 新画布的上下文已经建好并在出帧，Apple 的 OpenGL-on-Metal 会在
    /// GLRResourceList::addResource 段错误（实测 2/6）。必须先让它彻底消失。
    func teardownForHandoff() {
        mpv?.teardownForHandoff()
    }

    func setPlaylist(_ episodes: [PlayerEpisode], seriesTitle: String?) {
        playlist = episodes
        if let cleaned = Self.cleanSeries(seriesTitle) {
            self.seriesTitle = cleaned
        }
        // 剧名可能晚到（续播后台补选集），到了再按剧名取一次标记。
        markers = SkipMarkerStore.marker(for: markerKey)
        if let source {
            title = displayTitle(source, itemId: itemId)
        }
        NSLog("[Play] playlist attached item=\(itemId) n=\(episodes.count) title=\(self.seriesTitle ?? "-")")

        // 续播是先用记录里的剧名起播、选集后到：弹幕要等集号才查得准，
        // 前面那次可能已经按「电影」查过了，这里补一次。
        if danmakuEnabled, danmakuStatus == nil {
            loadDanmakuIfNeeded()
        }
    }

    // MARK: - 预加载下一集

    /// 本集快播完时把下一集的地址取好并预热连接（设置 → 播放 →「预加载下一集」）。
    /// 每次位置更新都会调用，由 `NextEpisodePrefetch` 自己保证同一集只跑一份。
    private func maybePrefetchNext() {
        guard prefetchEnabled, !isDisc, !isStopped, !eof, !sleepEndOfEpisode else { return }
        guard let index = playlist.firstIndex(where: { $0.id == itemId }),
              index + 1 < playlist.count else { return }

        let total = duration > 1 ? duration : Double(source?.durationSeconds ?? 0)
        guard total > 0, position > 0 else { return }

        // 设了「跳过片尾曲」的片尾开始时间：到点就会跳到末尾接下一集，
        // 本集的实际剩余时长要按片尾起点算，不能按整片长（否则快进片尾
        // 的时候永远等不到提前量）。
        let outro = markers.outroStart.flatMap { value in
            value > 1 && value < total - 1 ? value : nil
        }
        let remaining = (outro ?? total) - position
        guard remaining <= Self.prefetchLead else { return }
        // 没有片尾标记时保留「起播前 3 秒不预取」的保护；有标记且已经播进
        // 片尾，说明马上就会跳走，这时立刻取。
        guard outro != nil || remaining >= 3 else { return }

        guard let core = AppState.shared.core else { return }
        let next = playlist[index + 1].id
        if NextEpisodePrefetch.shared.prefetch(next, core: core) {
            NSLog("[Prefetch] trigger item=\(next) pos=\(Int(position)) " +
                  "total=\(Int(total)) end=\(Int(outro ?? total)) " +
                  "remaining=\(Int(remaining))")
        }
    }

    // MARK: - mpv 回调

    /// 重新采样弹幕锚点：暂停 / 恢复 / 倍速变化前，先把旧采样（含未吸收完的
    /// 渐进修正）外推到当前的媒体时间折进新采样，覆盖层换状态时就不会前跳或顿
    /// 一帧。旧采样处于暂停时不外推（暂停期间媒体时间没走）。
    private func restampDanmakuSample(paused newPaused: Bool? = nil,
                                      speed newSpeed: Double? = nil) {
        let old = danmakuSample
        let now = DanmakuClock.nowMs()
        let current = old.displayPosition(nowMs: now)
        danmakuSample = DanmakuPositionSample(
            position: current, stampedAtMs: now,
            paused: newPaused ?? old.paused, speed: newSpeed ?? old.speed)
    }

    private func handlePosition(_ position: Double, _ duration: Double) {
        // 旧文件在路上的回调：见 ignoringStalePositions。
        if ignoringStalePositions { return }

        if duration > 1 {
            self.duration = duration
        }

        // 播完以后用户又把进度拖回片尾之前：这一集重新算「正在看」。
        // 不重置的话，关窗时 eof 分支会按片长上报，把刚拖回去的进度改成「已看完」。
        if eof, duration > 1, position < duration - 2 {
            eof = false
        }

        guard !isScrubbing else { return }
        self.position = position
        seekPosition = position
        // 弹幕覆盖层锚点：小误差渐进吸收，seek / 回跳 / 倍速切换内部硬重锚。
        danmakuSample = danmakuSample.follow(position: position, paused: paused,
                                              speed: speed)
        maybePrefetchNext()

        // Trakt：真正出画一会儿才开始算「在看」。
        if !paused { traktStartIfNeeded() }

        // 兜底：有些 VO 不报 video-frame-info（比如无头），就等播放位置真的往前走。
        // 慢网络下 mpv 会先报续播点（或者 0），但一帧都还没出来，这时不能收黑底。
        if loading, !Self.openingHold, position > loadingFloor + 0.5 {
            finishLoading("position")
        }

        if Date().timeIntervalSince(lastReportAt) >= Self.reportEvery, position > 0,
           abs(position - lastReportedPosition) >= 1 {
            lastReportAt = Date()
            report(position)
        }

        // 片尾区间到了就浮「跳过片尾」，退回去再收起来。
        if let outro = markers.outroStart, outro > 1, duration > 0 {
            let inOutro = position >= outro && position < duration - 1
            if inOutro != showSkipOutro {
                showSkipOutro = inOutro
            }
        }
    }

    /// 首帧到了：收掉不透明黑底。`video-frame-info` 先到就用它，位置兜底。
    private func finishLoading(_ reason: String) {
        // 超时之后首帧才到（慢 NAS / 大文件）：视频已经在放了，别让界面停在错误面板。
        if loadTimedOut {
            loadTimedOut = false
            if error != nil {
                error = nil
            }
        }

        guard loading else {
            // 超时兜底后首帧才到：loading 已被超时任务置 false，但加载期间壳的
            // 自动隐藏计时也被停了，仍要补一次 showChrome() 把计时排回去。
            showChrome()
            return
        }
        loading = false
        loadTimeoutTask?.cancel()
        loadTimeoutTask = nil
        NSLog("[Play] loading finish reason=\(reason) pos=\(String(format: "%.1f", position)) " +
              "floor=\(String(format: "%.1f", loadingFloor))")
        if Self.bufferingHold {
            buffering = true
        }
        // 加载期间壳一直亮着（没排自动隐藏）：出画后从这一刻开始正常的 3 秒隐藏计时。
        showChrome()
    }

    /// 加载超时：网络慢或文件读不出来时，别让黑底一直转。
    /// 以前 `file_error` 文案为空时没有任何兜底，界面就永远停在加载中。
    private func startLoadTimeout(token: Int, seconds: UInt64 = 30) {
        loadTimeoutTask?.cancel()
        loadTimeoutTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: seconds * 1_000_000_000)
            guard !Task.isCancelled, let self else { return }
            guard token == self.loadToken, self.loading, !self.isStopped else { return }
            self.loading = false
            self.loadTimedOut = true
            self.error = "加载超时：媒体源没有响应，或这个文件读不出来。"
            NSLog("[Play] load timeout item=\(self.itemId)")
        }
    }

    private func handleEOF() {
        eof = true
        // 播完了，别再拦着系统熄屏。
        refreshSleepBlocker()

        // 续播点正好是片尾：mpv 一加载就 EOF，这不是「播完」，从头来一遍。
        let instant = Date().timeIntervalSince(launchAt) < 3
        if instant, launchStart > 0, duration > 0, launchStart >= duration - 2 {
            let url = source?.url ?? localSource?.url
            let headers: [String: String] = Dictionary(
                (source?.headers ?? []).map { ($0.name, $0.value) },
                uniquingKeysWith: { _, last in last })
            if let url {
                NSLog("[Play] eof at resume point -> restart")
                eof = false
                position = 0
                launchStart = 0
                launchAt = Date()
                // 旧文件的尾巴回调还在路上，见 begin() 的守卫说明。
                ignoringStalePositions = true
                mpv.loadURL(url, headers: headers, start: 0)
                return
            }
        }

        // 早 EOF（CDN 截断 / 源站抽风）：远没播到片尾就断了，同一地址从断点
        // 重载一次——临时链接几分钟内有效，多半能接上；再断就按播完处理。
        if !instant, earlyEofRetries < 1, duration > 0, position < duration - 5,
           let url = source?.url {
            earlyEofRetries += 1
            NSLog("[Play] early eof pos=\(String(format: "%.1f", position)) dur=\(String(format: "%.1f", duration)) -> reload")
            eof = false
            let headers: [String: String] = Dictionary(
                (source?.headers ?? []).map { ($0.name, $0.value) },
                uniquingKeysWith: { _, last in last })
            let start = position
            launchStart = start
            launchAt = Date()
            ignoringStalePositions = true
            mpv.loadURL(url, headers: headers, start: start)
            return
        }

        // 播完也要给服务端一次 Stopped，位置写片尾：Emby 会顺手标已看完，
        // 飞牛靠 report_stopped 补这一步。自动连播不走 stop()（那是关窗才跑），
        // 不在这里发，看完的那一集就永远收不到 Stopped。和 Windows 的
        // HandleEof 对齐。
        report(duration > 0 ? duration : Double(source?.durationSeconds ?? 0),
               stopped: true)
        // 播完：progress 按 100 报，Trakt 才会把这一集记为已看。
        traktStop(progressOverride: 100)

        if sleepEndOfEpisode {
            sleepEndOfEpisode = false
            NSLog("[Play] sleep at end of episode -> close")
            requestClose()
            return
        }

        // 原盘的标题是正片 / 花絮，不是剧集：播完这一段就收工，
        // 不自动跳到下一个标题。想换标题在右侧面板里点。
        if discSource != nil {
            NSLog("[Play] eof disc \(itemId) -> close (titles=\(playlist.count))")
            requestClose()
            return
        }

        if let next = PlayerEpisode.continuation(after: itemId, in: playlist) {
            advance(to: next)
            return
        }

        let state = AppState.shared
        guard canLoadInPlace, let core = state.core,
              state.settings.sources.contains(where: { $0.kind == "custom" && itemId.hasPrefix($0.id + ":") }) else {
            requestClose()
            return
        }
        let token = loadToken
        let current = itemId
        continuationTask?.cancel()
        continuationTask = Task { [weak self] in
            var target: String?
            do {
                let detail = try await core.detail(current)
                target = detail.nextItemId
                if target == nil, let parent = detail.parentId, !parent.isEmpty, parent != current,
                   !Task.isCancelled, let last = self?.playlist.last, last.id == current, last.isContainerEnd {
                    target = try await core.detail(parent).nextItemId
                }
            } catch {
                if !Task.isCancelled { NSLog("[Play] continuation detail unavailable") }
            }
            guard let self, !Task.isCancelled, token == self.loadToken, self.eof, !self.isStopped else { return }
            // 详情请求期间，补页可能已把本季的下一集送到。
            if let next = PlayerEpisode.continuation(after: current, in: self.playlist, detailNext: target) {
                self.advance(to: next)
            } else {
                self.requestClose()
            }
        }
    }

    private func advance(to next: PlayerEpisode.Continuation) {
        switch next {
        case .episode(let id):
            switchTo(itemId: id)
        case .followingItem(let id):
            traktResetForNextItem()
            playlist = []
            seriesTitle = nil
            seriesYear = nil
            seriesTmdbId = nil
            seriesImdbId = nil
            hintTitle = ""
            Task { await begin(itemId: id, startSeconds: 0, followingSeason: true) }
        }
    }

    private func handleTracks(_ audio: [RawTrack],
                              _ subtitles: [RawTrack],
                              _ aid: Int64,
                              _ sid: Int64) {
        let hadTracks = !self.audioTracks.isEmpty || !self.subtitleTracks.isEmpty

        audioTracks = audio.map { raw in
            let language = raw.language.isEmpty ? nil : raw.language
            let title = raw.title.isEmpty ? nil : raw.title
            let name = TrackPrefs.audioName(language: language,
                                            title: title,
                                            codec: raw.codec.isEmpty ? nil : raw.codec)
            let detail = [language, raw.codec.isEmpty ? nil : raw.codec,
                          raw.isExternal ? "外挂" : nil]
                .compactMap { $0 }
                .filter { !$0.isEmpty }
                .joined(separator: " · ")
            return PlayerTrack(id: raw.id, name: name, detail: detail,
                               language: language, title: title, isDefault: raw.isDefault)
        }

        // 字幕菜单只写「语言 · 标题」，没有标题的轨（`HDMV PGS_SUBTITLE`）不再露编码，
        // 重名的追加序号。
        let subtitleLabels = TrackPrefs.subtitleLabels(subtitles.map { raw in
            (language: raw.language.isEmpty ? nil : raw.language,
             title: raw.title.isEmpty ? nil : raw.title)
        })

        subtitleTracks = subtitles.enumerated().map { index, raw in
            let language = raw.language.isEmpty ? nil : raw.language
            let title = raw.title.isEmpty ? nil : raw.title
            let name = subtitleLabels[index]
            // 名字里已经有语言 / 标题了，这里只补「外挂」。
            let detail = raw.isExternal ? "外挂" : ""
            return PlayerTrack(id: raw.id, name: name, detail: detail,
                               language: language, title: title, isDefault: raw.isDefault)
        }

        // 服务器的媒体信息可能比 `track-list` 晚到；到了以后按轨序把语言补回来。
        refreshSubtitleLabels()

        // mpv 自己开了默认轨（比如第一条字幕）时，勾要跟着它。
        selectedAudioId = aid
        selectedSubtitleId = sid

        if hadTracks {
            NSLog("[Play] tracks audio=\(audioTracks.count) subs=\(subtitleTracks.count) aid=\(aid) sid=\(sid)")
        }
        updateSidecarReadiness(subtitles)
        applyTrackPrefsIfNeeded()
        // 主字幕显式关闭时会先标记「已套用」；轨道晚到后仍要给辅字幕一次恢复机会。
        applySecondaryTrackPrefIfNeeded()
    }

    // MARK: - 音轨 / 字幕

    /// mpv 对原盘 / remux 常常只给容器标题（`HDMV PGS_SUBTITLE`）、语言为空；
    /// 服务器的媒体信息里如果有 ffprobe 读到的语言，按轨序补回来（只补缺的）。
    private func refreshSubtitleLabels() {
        guard !subtitleTracks.isEmpty else { return }
        let server = mediaInfo?.subtitles ?? []

        let labels = TrackPrefs.subtitleLabels(subtitleTracks.enumerated().map { index, track in
            var language = track.language
            var title = track.title
            if server.indices.contains(index) {
                if TrackPrefs.languageName(language) == nil {
                    language = server[index].language
                }
                if TrackPrefs.isCodecLabel(title) {
                    title = server[index].title
                }
            }
            return (language: language, title: title)
        })

        subtitleTracks = subtitleTracks.enumerated().map { index, track in
            PlayerTrack(id: track.id,
                        name: labels.indices.contains(index) ? labels[index] : track.name,
                        detail: track.detail,
                        language: track.language,
                        title: track.title,
                        isDefault: track.isDefault)
        }

        if !server.isEmpty {
            NSLog("[Play] subtitle labels server=\(server.count) -> "
                  + labels.joined(separator: ","))
        }
    }

    /// 服务端外挂字幕：下载到缓存，文件加载后交给 mpv。
    /// 失败只记一行日志，不拖慢起播（视频照常播，只是少一张字幕）。
    private func prepareServerSubtitles(_ source: PlaySource, token: Int) {
        let tracks = (source.subtitleStreams ?? []).filter {
            $0.isExternal && !($0.url ?? "").isEmpty
        }
        guard !tracks.isEmpty else {
            pendingServerSubtitles = 0
            return
        }

        pendingServerSubtitles = tracks.count
        for track in tracks {
            Task { [weak self] in
                let path = await Self.downloadSubtitle(track, source: source)
                await MainActor.run {
                    guard let self, token == self.loadToken, !self.isStopped else { return }
                    self.pendingServerSubtitles = max(0, self.pendingServerSubtitles - 1)
                    if let path {
                        // 服务端只给 `chs` / `cht`，菜单上补一个能区分的简体 / 繁体。
                        let label: String? = switch track.language?.lowercased() {
                            case "chs": "简体"
                            case "cht": "繁体"
                            default: nil
                        }
                        self.mpv.addSidecarSubtitle(path: path, language: track.language,
                                                    title: label)
                        NSLog("[Play] server subtitle \((path as NSString).lastPathComponent) " +
                              "lang=\(track.language ?? "-")")
                    }
                    // 新的 `track-list` 到了会再走一遍 readiness / 偏好。
                    self.applyTrackPrefsIfNeeded()
                }
            }
        }
    }

    private static func downloadSubtitle(_ track: SubtitleTrack,
                                         source: PlaySource) async -> String? {
        guard let text = track.url, let url = URL(string: text) else { return nil }

        var request = URLRequest(url: url)
        request.timeoutInterval = 20
        for header in source.headers {
            request.setValue(header.value, forHTTPHeaderField: header.name)
        }

        // 源设了 HTTP 代理：字幕下载也要走它，否则内网 / 需要代理的服务器拉不到。
        let config = URLSessionConfiguration.ephemeral
        if let proxy = source.proxy, !proxy.isEmpty,
           let parts = URLComponents(string: proxy.contains("://") ? proxy : "http://" + proxy),
           let host = parts.host {
            config.connectionProxyDictionary = [
                "HTTPEnable": 1,
                "HTTPProxy": host,
                "HTTPPort": parts.port ?? 0,
                "HTTPSEnable": 1,
                "HTTPSProxy": host,
                "HTTPSPort": parts.port ?? 0,
            ]
        }
        let session = URLSession(configuration: config)
        defer { session.finishTasksAndInvalidate() }

        do {
            let (data, response) = try await session.data(for: request)
            guard let http = response as? HTTPURLResponse, http.statusCode == 200,
                  !data.isEmpty else {
                NSLog("[Play] server subtitle failed HTTP \((response as? HTTPURLResponse)?.statusCode ?? 0)")
                return nil
            }

            let ext = url.pathExtension.isEmpty ? "srt" : url.pathExtension
            let folder = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)
                .first?.appendingPathComponent("DvPlayer/subtitles", isDirectory: true)
                ?? FileManager.default.temporaryDirectory
            try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            let name = Self.sanitizeFileName("server-\(source.itemId)-\(track.guid)")
            let path = folder.appendingPathComponent("\(name).\(ext)")
            try data.write(to: path, options: .atomic)
            return path.path
        } catch {
            NSLog("[Play] server subtitle error \(error.localizedDescription)")
            return nil
        }
    }

    private static func sanitizeFileName(_ name: String) -> String {
        let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: ".-_"))
        return String(name.unicodeScalars.map { allowed.contains($0) ? Character($0) : "_" })
    }

    /// 外挂字幕按路径匹配 `track-list`：全都到了才允许套用字幕偏好。
    private func updateSidecarReadiness(_ subtitles: [RawTrack]) {
        guard pendingServerSubtitles == 0 else {
            sidecarSubsReady = false
            return
        }

        let expected = mpv?.sidecarPaths ?? []
        guard !expected.isEmpty else {
            sidecarSubsReady = true
            return
        }

        let loaded = Set(subtitles.compactMap { $0.externalFilename }.map {
            URL(fileURLWithPath: $0).standardizedFileURL.path
        })
        sidecarSubsReady = expected.allSatisfy {
            loaded.contains(URL(fileURLWithPath: $0).standardizedFileURL.path)
        }
    }

    /// 音轨 / 字幕各自只套用一次；每次轨道或媒体信息更新都试一下。
    /// 详情页没读媒体信息就起播（续播、切集）时，退到 mpv 轨上的中文判断。
    private func applyTrackPrefsIfNeeded() {
        if !audioPrefsApplied, !audioTracks.isEmpty {
            audioPrefsApplied = true
            if let identity = TrackPrefs.audioIdentity(itemId),
               let track = matchedAudioTrack(index: identity.index,
                                             language: identity.language,
                                             title: identity.title) {
                selectAudio(track.id, remember: false)
            }
        }

        if subtitlePrefsApplied {
            return
        }

        // 明确选了「关闭」：不依赖字幕轨，直接关。
        let saved = TrackPrefs.subtitle(itemId)
        if saved == TrackPrefs.subtitleOff {
            subtitlePrefsApplied = true
            selectSubtitle(0, remember: false)
            applySecondaryTrackPrefIfNeeded()
            return
        }

        // 字幕轨还没出现（外挂字幕 / 原盘字幕索引慢）：等下一次轨道清单。
        guard !subtitleTracks.isEmpty else { return }

        // 同目录外挂字幕还没加完：等它们进来再选，别先选到内嵌轨。
        guard sidecarSubsReady else { return }

        // 没手动选时，自动选择要读服务器的字幕表；媒体信息还在路上就先等，
        // 否则会把「已套用」标记掉，等表到了也不再选。
        // 本地文件没有服务器媒体信息，别一直等它。
        if saved == nil, mediaInfo == nil, !mediaInfoLoaded, localSource == nil {
            return
        }

        subtitlePrefsApplied = true

        if let pref = saved {
            let identity = TrackPrefs.subtitleIdentity(itemId)
            if let track = matchedSubtitleTrack(index: pref,
                                                language: identity?.language,
                                                title: identity?.title) {
                selectSubtitle(track.id, remember: false)
            }
            applySecondaryTrackPrefIfNeeded()
            return
        }

        // 外挂字幕是我们补的语言 / 标题；服务端字幕表的顺序和 mpv 轨可能不同
        // （外挂常在最后），直接按下标会选错轨。轨上有语言时先按 mpv 轨选。
        let hasLanguage = subtitleTracks.contains {
            !($0.language ?? "").isEmpty || !($0.title ?? "").isEmpty
        }
        if hasLanguage {
            var simplified: PlayerTrack?
            var traditional: PlayerTrack?
            var chinese: PlayerTrack?
            var byDefault: PlayerTrack?
            for track in subtitleTracks {
                if byDefault == nil, track.isDefault { byDefault = track }
                if chinese == nil, TrackPrefs.isChinese(track.language, track.title) {
                    chinese = track
                }
                if simplified == nil, TrackPrefs.isSimplified(track.language, track.title) {
                    simplified = track
                }
                if traditional == nil, TrackPrefs.isTraditional(track.language, track.title) {
                    traditional = track
                }
            }

            if let chosen = simplified ?? traditional ?? chinese ?? byDefault {
                NSLog("[Play] subtitle resolve mpv id=\(chosen.id) "
                      + "lang=\(chosen.language ?? "-") title=\(chosen.title ?? "-")")
                selectSubtitle(chosen.id, remember: false)
            }
            applySecondaryTrackPrefIfNeeded()
            return
        }

        // 原盘 remux 的 mpv 轨常常没有语言 / 标题（只有 HDMV PGS_SUBTITLE），
        // 按 mpv 的 lang 猜不到中文，必须借服务器字幕表（和详情页同一套规则）。
        if let info = mediaInfo, !info.subtitles.isEmpty {
            let index = TrackPrefs.resolveSubtitle(itemId, info.subtitles)
            NSLog("[Play] subtitle resolve index=\(index) server=\(info.subtitles.count) "
                  + "mpv=\(subtitleTracks.count)")
            if index == TrackPrefs.subtitleOff {
                selectSubtitle(0, remember: false)
            } else if subtitleTracks.indices.contains(index) {
                selectSubtitle(subtitleTracks[index].id, remember: false)
            }
            applySecondaryTrackPrefIfNeeded()
            return
        }

        if let chinese = subtitleTracks.first(where: {
            TrackPrefs.isChinese($0.language, $0.title)
        }) {
            NSLog("[Play] subtitle auto zh id=\(chinese.id) lang=\(chinese.language ?? "-")")
            selectSubtitle(chinese.id, remember: false)
        }
        applySecondaryTrackPrefIfNeeded()
    }

    // MARK: - 轨道身份 / 偏好恢复

    /// 播放器给的轨名优先，缺的从服务器媒体信息补（详情页选过、播放器读不到名字时）。
    private func audioIdentity(for index: Int?) -> (language: String?, title: String?) {
        if let index, audioTracks.indices.contains(index) {
            let track = audioTracks[index]
            let language = (track.language ?? "").isEmpty ? nil : track.language
            let title = (track.title ?? "").isEmpty ? nil : track.title
            if language != nil || title != nil { return (language, title) }
        }
        if let index, let audios = mediaInfo?.audios, audios.indices.contains(index) {
            let info = audios[index]
            return ((info.language ?? "").isEmpty ? nil : info.language,
                    (info.title ?? "").isEmpty ? nil : info.title)
        }
        return (nil, nil)
    }

    private func subtitleIdentity(for index: Int?, track: PlayerTrack?) -> (language: String?, title: String?) {
        if let track {
            let language = (track.language ?? "").isEmpty ? nil : track.language
            let title = (track.title ?? "").isEmpty ? nil : track.title
            if language != nil || title != nil { return (language, title) }
        }
        if let index, let subtitles = mediaInfo?.subtitles, subtitles.indices.contains(index) {
            let info = subtitles[index]
            return ((info.language ?? "").isEmpty ? nil : info.language,
                    (info.title ?? "").isEmpty ? nil : info.title)
        }
        return (nil, nil)
    }

    /// 下标还在就用下标；轨序变了（外挂插入到前面）按语言 + 标题回退。
    private func matchedAudioTrack(index: Int, language: String?, title: String?) -> PlayerTrack? {
        if audioTracks.indices.contains(index) {
            let byIndex = audioTracks[index]
            if let language, !language.isEmpty {
                return audioTracks.first {
                    $0.language == language && ($0.title ?? "") == (title ?? "")
                } ?? audioTracks.first { $0.language == language } ?? byIndex
            }
            return byIndex
        }
        guard let language, !language.isEmpty else { return nil }
        return audioTracks.first { $0.language == language && ($0.title ?? "") == (title ?? "") }
            ?? audioTracks.first { $0.language == language }
    }

    private func matchedSubtitleTrack(index: Int, language: String?, title: String?) -> PlayerTrack? {
        if subtitleTracks.indices.contains(index) {
            let byIndex = subtitleTracks[index]
            if let language, !language.isEmpty {
                return subtitleTracks.first {
                    $0.language == language && ($0.title ?? "") == (title ?? "")
                } ?? subtitleTracks.first { $0.language == language } ?? byIndex
            }
            return byIndex
        }
        guard let language, !language.isEmpty else { return nil }
        return subtitleTracks.first { $0.language == language && ($0.title ?? "") == (title ?? "") }
            ?? subtitleTracks.first { $0.language == language }
    }

    /// 主字幕套完之后恢复辅字幕。复用 `selectSecondarySubtitle` 的弹幕让位 /
    /// mpv 下发逻辑，但不写回偏好（恢复不是用户手动选）。
    private func applySecondaryTrackPrefIfNeeded() {
        guard !secondaryPrefsApplied, !subtitleTracks.isEmpty, sidecarSubsReady else { return }
        guard let identity = TrackPrefs.secondarySubtitleIdentity(itemId) else { return }

        // 用户显式关过辅字幕：别自作主张恢复。
        if identity.index == TrackPrefs.subtitleOff {
            secondaryPrefsApplied = true
            return
        }
        // 匹配不到就留着标记不动，下一次 track-list 再试；和 Windows 保持一致。
        guard let track = matchedSubtitleTrack(index: identity.index,
                                               language: identity.language,
                                               title: identity.title) else { return }
        secondaryPrefsApplied = true
        guard track.id != selectedSubtitleId else { return }
        selectSecondarySubtitle(track.id, remember: false)
    }

    /// 自检用：当前选的音轨 / 字幕（`subs` 是 mpv 轨的清单）。
    var trackSummary: String {
        let audio = audioTracks.first { $0.id == selectedAudioId }
        let subtitle = subtitleTracks.first { $0.id == selectedSubtitleId }
        return "aid=\(selectedAudioId)(\(audio?.name ?? "-")) "
            + "sid=\(selectedSubtitleId)(\(subtitle?.name ?? "-")) "
            + "avail=\(subtitleTracks.map { "\($0.id):\($0.name)" }.joined(separator: ","))"
    }

    func selectAudio(_ trackId: Int64) {
        selectAudio(trackId, remember: true)
    }

    // MARK: - 音频输出 / 直通 / HDR

    /// 当前音频输出的短标签（「更多」菜单和 toast 用）。
    var audioOutputLabel: String {
        let device = audioDevices.first { $0.name == audioDevice }
        var label = device?.label
            ?? (audioDevice.isEmpty || audioDevice == "auto" ? "系统默认" : audioDevice)
        if audioPassthrough { label += " · 直通" }
        if hdrPassthrough { label += " · HDR" }
        return label
    }

    func setAudioDevice(_ name: String) {
        mpv.setAudioDevice(name)
        audioDevice = name
        syncAudioConfig()
        toast("音频输出：\(audioOutputLabel)")
        showChrome()
    }

    func toggleAudioPassthrough() {
        let enabled = !audioPassthrough
        mpv.setAudioPassthrough(enabled)
        audioPassthrough = enabled
        syncAudioConfig()
        toast(enabled ? "音频直通：开" : "音频直通：关")
        showChrome()
    }

    func toggleHdrPassthrough() {
        let enabled = !hdrPassthrough
        mpv.setHdrPassthrough(enabled)
        hdrPassthrough = enabled
        syncAudioConfig()
        toast(enabled ? "HDR 直通：开（系统要开 HDR）" : "HDR 直通：关")
        showChrome()
    }

    /// 「HDR 亮度参考」：0 = 自动（100 nit）。播放中改立即生效。
    func setHdrPeakNits(_ nits: Int) {
        mpv.setHdrPeakNits(nits)
        hdrPeakNits = mpv.hdrPeakNits
        toast(hdrPeakNits <= 0 ? "HDR 亮度参考：自动（100 nit）"
                               : "HDR 亮度参考：\(hdrPeakNits) nit")
        showChrome()
    }

    /// 菜单里的短标签。
    var hdrPeakLabel: String {
        hdrPeakNits <= 0 ? "自动" : "\(hdrPeakNits) nit"
    }

    /// 把 mpv 的值搬回这里（mpv 可能拒绝 / 归一化某个参数）。
    private func syncAudioConfig(verbose: Bool = true) {
        audioDevices = mpv.audioDevices
        audioDevice = mpv.audioDevice
        audioPassthrough = mpv.audioPassthrough
        hdrPassthrough = mpv.hdrPassthrough
        guard verbose else { return }
        NSLog("[Play] audio device=\(audioDevice.isEmpty ? "-" : audioDevice) " +
              "passthrough=\(audioPassthrough) hdr=\(hdrPassthrough) " +
              "devices=\(audioDevices.count)")
    }

    private func selectAudio(_ trackId: Int64, remember: Bool) {
        selectedAudioId = trackId
        mpv.selectAudio(trackId)
        if remember {
            let index = audioTracks.firstIndex { $0.id == trackId }
            let identity = audioIdentity(for: index)
            TrackPrefs.setAudio(itemId, index: index,
                                language: identity.language, title: identity.title)
        }
        NSLog("[Play] select audio \(trackId) -> \(trackSummary)")
        showChrome()
    }

    func selectSubtitle(_ trackId: Int64) {
        selectSubtitle(trackId, remember: true)
    }

    private func selectSubtitle(_ trackId: Int64, remember: Bool) {
        // 让位必须在设主字幕之前：mpv 会拒绝把已被 `secondary-sid` 选中的轨
        // 再设成 `sid`（"Track N is already selected"），命令静默无效，
        // 结果就是主字幕没切过去、辅字幕还消失了。
        if trackId != 0 && trackId == selectedSecondarySubtitleId {
            // 让位是被动的，别把「用户显式关了辅字幕」写进偏好。
            selectSecondarySubtitle(0, remember: false)
        }

        selectedSubtitleId = trackId
        mpv.selectSubtitle(trackId)
        if remember {
            if trackId == 0 {
                TrackPrefs.setSubtitle(itemId, index: TrackPrefs.subtitleOff,
                                       language: nil, title: nil)
            } else {
                let index = subtitleTracks.firstIndex { $0.id == trackId }
                let identity = subtitleIdentity(for: index, track: index.map { subtitleTracks[$0] })
                TrackPrefs.setSubtitle(itemId, index: index,
                                       language: identity.language, title: identity.title)
            }
        }

        NSLog("[Play] select subtitle \(trackId) -> \(trackSummary)")
        showChrome()
    }

    /// 选辅字幕（双语）：0 = 关闭。
    /// 弹幕走 UI 覆盖层，不再占 mpv 字幕槽，两者互不影响。
    func selectSecondarySubtitle(_ trackId: Int64, remember: Bool = true) {
        // 和主字幕同一条轨没意义，同一句话会叠两层。
        if trackId != 0 && trackId == selectedSubtitleId {
            return
        }

        selectedSecondarySubtitleId = trackId
        mpv.selectSecondarySubtitle(trackId)
        if remember {
            if trackId == 0 {
                TrackPrefs.setSecondarySubtitle(itemId, index: TrackPrefs.subtitleOff,
                                                language: nil, title: nil)
            } else {
                let index = subtitleTracks.firstIndex { $0.id == trackId }
                let identity = subtitleIdentity(for: index, track: index.map { subtitleTracks[$0] })
                TrackPrefs.setSecondarySubtitle(itemId, index: index,
                                                language: identity.language, title: identity.title)
            }
        }
        NSLog("[Play] select secondary subtitle \(trackId)")
        showChrome()
    }

    // MARK: - 字幕外观

    /// `persistOverride` 只由播放页「字幕样式」传 true：写「按影片覆盖」。
    /// 设置页改全局时也调这里推 mpv，但全局由设置页自己写，不产生覆盖。
    func setSubtitleScale(_ value: Double, persistOverride: Bool = false) {
        subtitleScale = Self.clamp(value, 0.6, 1.6)
        applySubtitleStyle()
        if persistOverride { persistSubtitleStyleOverride() }
    }

    func setSubtitlePosition(_ value: Double, persistOverride: Bool = false) {
        subtitlePosition = Self.clamp(value, 0, 100)
        applySubtitleStyle()
        if persistOverride { persistSubtitleStyleOverride() }
    }

    func setSecondarySubtitleRatio(_ value: Double, persistOverride: Bool = false) {
        secondarySubtitleRatio = Self.clamp(value, 0.4, 1.2)
        applySubtitleStyle()
        if persistOverride { persistSubtitleStyleOverride() }
    }

    func setSecondarySubtitlePosition(_ value: Double, persistOverride: Bool = false) {
        secondarySubtitlePosition = Self.clamp(value, 0, 100)
        applySubtitleStyle()
        if persistOverride { persistSubtitleStyleOverride() }
    }

    /// 恢复默认：清掉按影片覆盖，回到全局样式。设置页「恢复默认」也走这里。
    func resetSubtitleStyle() {
        TrackPrefs.clearStyleOverrides(itemId)
        let style = AppState.shared.settings.effectiveSubtitleStyle
        subtitleScale = style.size
        subtitlePosition = style.position
        secondarySubtitleRatio = style.secondaryRatio
        secondarySubtitlePosition = style.secondaryPosition
        subtitleStyleSaveTask?.cancel()
        subtitleStyleSaveTask = nil
        applySubtitleStyle()
        toast("字幕样式已恢复默认")
    }

    /// 只把当前值推给 mpv，不写盘：全局由设置页写，按影片覆盖由播放页显式提交。
    private func applySubtitleStyle() {
        var style = AppState.shared.settings.effectiveSubtitleStyle
        style.size = subtitleScale
        style.position = subtitlePosition
        style.secondaryRatio = secondarySubtitleRatio
        style.secondaryPosition = secondarySubtitlePosition
        mpv.setSubtitleStyle(style)
    }

    /// 设置页改了全局、或切集 / 换源后重读全局，再叠上这一集的按影片覆盖。
    /// 有覆盖时本片保持覆盖值，设置页的全局改动不会盖掉它。
    func applyPerItemSubtitleStyle() {
        let style = AppState.shared.settings.effectiveSubtitleStyle
        var scale = style.size
        var position = style.position
        var ratio = style.secondaryRatio
        var secondaryPosition = style.secondaryPosition
        if let override = TrackPrefs.styleOverrides(itemId) {
            if let value = override.scale { scale = Self.clamp(value, 0.6, 1.6) }
            if let value = override.position { position = Self.clamp(value, 0, 100) }
            if let value = override.ratio { ratio = Self.clamp(value, 0.4, 1.2) }
            if let value = override.secondaryPosition {
                secondaryPosition = Self.clamp(value, 0, 100)
            }
        }
        subtitleScale = scale
        subtitlePosition = position
        secondarySubtitleRatio = ratio
        secondarySubtitlePosition = secondaryPosition
        applySubtitleStyle()
    }

    /// 播放页拖滑杆：400ms 去抖写「按影片覆盖」，不碰全局 AppSettings。
    private func persistSubtitleStyleOverride() {
        subtitleStyleSaveTask?.cancel()
        let item = itemId
        let scale = subtitleScale
        let position = subtitlePosition
        let ratio = secondarySubtitleRatio
        let secondaryPosition = secondarySubtitlePosition
        subtitleStyleSaveTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 400_000_000)
            guard !Task.isCancelled else { return }
            TrackPrefs.setStyleOverride(item, scale: scale, position: position,
                                        ratio: ratio, secondaryPosition: secondaryPosition)
        }
    }

    /// 关窗 / 停止：挂起的按影片覆盖立刻落盘。
    private func flushSubtitleStyle() {
        guard let task = subtitleStyleSaveTask else { return }
        task.cancel()
        subtitleStyleSaveTask = nil
        TrackPrefs.setStyleOverride(itemId, scale: subtitleScale, position: subtitlePosition,
                                    ratio: secondarySubtitleRatio,
                                    secondaryPosition: secondarySubtitlePosition)
    }

    private static func clamp(_ value: Double, _ lower: Double, _ upper: Double) -> Double {
        Swift.min(upper, Swift.max(lower, value))
    }

    // MARK: - 控制

    func togglePause() {
        mpv.togglePause()
        showChrome()
    }

    func seek(to seconds: Double) {
        let target = min(max(0, seconds), duration > 0 ? duration : seconds)
        position = target
        seekPosition = target

        // 播完之后拖回片尾之前：重新算「正在看」（暂停时拖回不一定有时长事件）。
        if eof, duration <= 0 || target < duration - 2 {
            eof = false
        }

        // 跳过去以后原来那段缓存没用了，等 demuxer 重新填。
        bufferedPosition = target
        mpv.seek(to: target)
        showChrome()
    }

    /// 章节列表行点按：跳到该章起点，顺手收掉章节面板（和选集面板点一集同一交互）。
    func pickChapter(_ index: Int) {
        if panel == .chapters {
            panel = .none
        }
        seekToChapter(index)
    }

    /// 跳到章节起点（`set_property chapter`，0 基章号）。
    /// 拖动状态直接收掉：真正的跳转走章节通道，不再走 seek(to:)。
    func seekToChapter(_ index: Int) {
        guard mpv.chapters.indices.contains(index) else { return }

        let start = mpv.chapters[index].startSeconds
        isScrubbing = false
        position = start
        seekPosition = start

        // 播完之后跳回片尾之前：重新算「正在看」（和 seek(to:) 同口径）。
        if eof, duration <= 0 || start < duration - 2 {
            eof = false
        }

        // 跳过去以后原来那段缓存没用了，等 demuxer 重新填。
        bufferedPosition = start
        mpv.seekToChapter(index)
        showChrome()
        NSLog("[Play] chapter jump \(index) title=\(mpv.chapters[index].title) -> \(start)")
    }

    func skip(_ delta: Double) {
        seek(to: position + delta)
        toast("\(delta > 0 ? "快进" : "后退") \(Int(abs(delta))) 秒")
    }

    func setVolume(_ percent: Double, revealChrome: Bool = true,
                   unmute: Bool = true) {
        let value = min(100, max(0, percent))
        volume = value
        mpv.setVolumePercent(value)
        if unmute {
            mpv.setMuted(false)
        }
        if revealChrome {
            showChrome()
        }
        persistVolume(value)
    }

    /// 把音量写回共享配置，下次起播还用这个值。拖滑块会连续触发，停手
    /// 400ms 再落盘，避免每 2% 写一次配置。
    ///
    /// 必须写 `AppState.shared.settings`：另 load 一份再整份 save 会把主界面
    /// 内存里的设置（换源、搜索词等）覆盖回旧值，刚调的音量也会被下一次
    /// `state.settings.save()` 冲掉。
    private func persistVolume(_ value: Double) {
        volumeSaveTask?.cancel()
        volumeSaveTask = Task { [amount = Int(value.rounded())] in
            try? await Task.sleep(nanoseconds: 400_000_000)
            guard !Task.isCancelled else { return }
            Self.savePlayerVolume(amount)
        }
    }

    private static func savePlayerVolume(_ amount: Int) {
        let value = min(100, max(0, amount))
        guard AppState.shared.settings.playerVolume != value else { return }
        AppState.shared.settings.playerVolume = value
        AppState.shared.settings.save()
    }

    /// 关窗 / 停止：挂起的去抖任务立刻落盘，别让这次操作白调。
    private func flushVolume() {
        volumeSaveTask?.cancel()
        volumeSaveTask = nil
        Self.savePlayerVolume(Int(volume.rounded()))
    }

    func toggleMute() {
        mpv.setMuted(!muted)
        showChrome()
    }

    func setSpeed(_ speed: Double) {
        self.speed = speed
        mpv.setSpeed(speed)
        // mpv 回报 speed 时会再采样一次；这里先采，倍速生效瞬间覆盖层就跟上。
        restampDanmakuSample(speed: speed)
        toast("速度 " + (speed == speed.rounded() ? String(Int(speed)) : String(format: "%.2g", speed)) + "×")
    }

    func previousEpisode() {
        guard let index = playlist.firstIndex(where: { $0.id == itemId }), index > 0 else {
            toast(isDisc ? "已经是第一个标题" : "已经是第一集")
            return
        }
        switchTo(itemId: playlist[index - 1].id)
    }

    func nextEpisode() {
        guard let index = playlist.firstIndex(where: { $0.id == itemId }),
              index + 1 < playlist.count else {
            toast(isDisc ? "已经是最后一个标题" : "已经是最后一集")
            return
        }
        switchTo(itemId: playlist[index + 1].id)
    }

    func toggleFullscreen() {
        onToggleFullscreen?()
        showChrome()
    }

    /// 窗口置顶开关（播放页的图钉按钮）。
    func toggleAlwaysOnTop() {
        isAlwaysOnTop.toggle()
        onToggleAlwaysOnTop?()
        // 跨会话保留：写进设置，下次开播放窗按上次的状态起。
        var settings = AppSettings.load()
        settings.alwaysOnTop = isAlwaysOnTop
        settings.save()
        showChrome()
    }

    /// 自检：注入剧集列表（悬浮窗切集钮可见性 / 切集动作验证用）。
    func attachPlaylistForShot(_ episodes: [PlayerEpisode]) {
        playlist = episodes
    }

    /// 自检：切集动作 override（绕开核心取地址，直接重载本地文件）。
    var episodeSwitchOverride: ((String) async -> Void)?

    /// 画中画开关（右侧 PiP 按钮 / 快捷键 P）。实际重挂画布的是播放窗
    /// 控制器，这里只发信号 + 亮控制条。
    func togglePip() {
        onTogglePip?()
        showChrome()
    }

    /// 播放窗控制器开 / 关画中画时落状态（界面按它隐藏 PiP 按钮态、弹幕等）。
    func setPipOpen(_ open: Bool) {
        isPipOpen = open
    }

    func screenshot() {
        let folder = FileManager.default.urls(for: .picturesDirectory, in: .userDomainMask)
            .first?
            .appendingPathComponent("DVPlayer", isDirectory: true)
            ?? FileManager.default.temporaryDirectory
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)

        let name = title.replacingOccurrences(of: "/", with: "_")
        let stamp = Int(Date().timeIntervalSince1970)
        let path = folder.appendingPathComponent("\(name)_\(stamp).png").path
        mpv.screenshot(to: path)
        toast("截图已保存")
        NSLog("[Play] screenshot \(path)")
    }

    // MARK: - 浮层 / 面板

    /// 盘内菜单上的鼠标移动 / 点击：坐标是 0..1 的画面相对位置，
    /// 交给 libbluray 的 IG 命中（`discnav mouse-move` / `mouse-click`）。
    func moveDiscMenuMouse(x: Double, y: Double) {
        guard discMenuActive else { return }
        mpv.discNav("mouse-move", x: x, y: y)
    }

    func clickDiscMenu(x: Double, y: Double) {
        guard discMenuActive else { return }
        mpv.discNav("mouse-click", x: x, y: y)
    }

    /// 盘内菜单在显示：控制条 / 顶栏 / 右侧按钮全部收掉。
    ///
    /// 菜单是盘自己的界面（按钮、高亮、章节页），壳的控制条叠上去就是两层 UI，
    /// 鼠标还要用来点菜单按钮。菜单收起（按钮点完进正片）后才恢复。
    var chromeSuppressed: Bool { discMenuActive }

    // MARK: - 画面手势：单击切换控件显隐 / 双击播放暂停

    /// 双击判定窗口：1 秒内第二下才算「双击」（播放 / 暂停）。
    /// 与 Windows 端同口径；系统双击间隔默认 500ms，比产品要的窄，
    /// 所以自己记时间戳，不靠手势识别器的 count。
    static let surfaceDoubleClickWindow: TimeInterval = 1.0

    /// 单击隐藏控件的延迟执行时长：单击后先等双击窗口过期再收控件，
    /// 期间来了第二下就算双击（播放 / 暂停），取消这次隐藏——单击不能
    /// 抢在双击前面，否则「慢双击」会先收控件再暂停。必须大于
    /// `surfaceDoubleClickWindow`。
    static let surfaceChromeHideDelay: TimeInterval = surfaceDoubleClickWindow + 0.15

    private var lastSurfaceTapAt: Date?
    private var lastSurfaceTapPoint: CGPoint = .zero
    private var surfaceChromeHideTask: Task<Void, Never>?

    /// 控件被上一次单击藏起来了：暂停「鼠标移动唤出」，直到下一次显式交互
    /// （点击画面 / 按键 / 操作控件）才恢复。否则单击刚藏好，鼠标一动控件
    /// 又跟出来，两个行为打架。闲置到点自动隐藏不走这里——那是常态隐藏，
    /// 鼠标移动照常唤出。
    private(set) var surfaceChromeSleeping = false

    /// 一次「点画面」（SwiftUI 每点一下报一次，双击会连着来两下）：
    /// 1 秒内两下算双击（`onDouble`，并取消还没执行的单击隐藏）；单击切换
    /// 控件显隐——隐藏延迟到双击窗口过期再执行，慢双击也不会被单击抢先
    /// 收掉控件。真实点击手势与自检探针共用这一条路径。
    func handleSurfaceTap(at point: CGPoint, onDouble: @escaping () -> Void) {
        let now = Date()
        let isDoubleClick = lastSurfaceTapAt.map {
            now.timeIntervalSince($0) <= Self.surfaceDoubleClickWindow
                && abs(point.x - lastSurfaceTapPoint.x) <= 16
                && abs(point.y - lastSurfaceTapPoint.y) <= 16
        } ?? false

        if isDoubleClick {
            lastSurfaceTapAt = nil
            // 第二下坐实双击：取消待执行的单击隐藏，控件不能被单击抢先收掉。
            cancelSurfaceChromeHide()
            surfaceChromeSleeping = false
            onDouble()
            return
        }

        lastSurfaceTapAt = now
        lastSurfaceTapPoint = point

        // 打开 / 出错阶段控件本来就不出：单击只是选窗口，不碰控件。
        guard !loading, error == nil else { return }

        if surfaceChromeSleeping {
            // 控件是上一次单击藏起来的（鼠标移动不唤出）：这次点击就是显式
            // 交互，唤出控件并恢复鼠标移动唤出。
            surfaceChromeSleeping = false
            showChrome()
        } else if !chromeVisible {
            // 控件闲置收起了：这次点击唤出（鼠标移动唤出保持原样）。
            showChrome()
        } else {
            // 控件正显示：延迟到双击窗口过期再隐藏——期间来了第二下就算双击
            // （播放 / 暂停），隐藏会被取消，单击不会抢在双击前面。
            scheduleSurfaceChromeHide()
        }
    }

    /// 鼠标移动唤出控件：单击隐藏后（`surfaceChromeSleeping`）暂停唤出，
    /// 直到下一次显式交互（点击画面 / 按键）解除。
    func hoverWakeChrome() {
        guard !surfaceChromeSleeping else { return }
        showChrome()
    }

    /// 按键是显式交互：解除单击隐藏带来的「鼠标移动不唤出」。
    func surfaceKeyInteraction() {
        surfaceChromeSleeping = false
    }

    /// 自检探针用：清掉单 / 双击判定历史，下一下总被当成新一组的第一下。
    func resetSurfaceTapHistory() {
        lastSurfaceTapAt = nil
    }

    /// 排一次「单击隐藏控件」：`surfaceChromeHideDelay` 后执行，期间双击
    /// 来了就取消。延迟必须盖住双击窗口，见常量注释。
    private func scheduleSurfaceChromeHide() {
        surfaceChromeHideTask?.cancel()
        let delay = UInt64(Self.surfaceChromeHideDelay * 1_000_000_000)
        surfaceChromeHideTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: delay)
            guard !Task.isCancelled else { return }
            guard let self else { return }
            // 等待期间用户开始操作控件 / 面板（面板开着、正在拖进度条）：
            // 不收，交给闲置计时器按它自己的规则处理。
            guard self.panel == .none, !self.isScrubbing else { return }
            self.hideTask?.cancel()
            self.hideTask = nil
            self.hideChromeNow()
            // 单击藏起后暂停鼠标移动唤出：否则鼠标一动控件又出来，和
            // 「单击隐藏」打架。下一次显式交互（点击画面 / 按键）解除。
            self.surfaceChromeSleeping = true
        }
    }

    private func cancelSurfaceChromeHide() {
        surfaceChromeHideTask?.cancel()
        surfaceChromeHideTask = nil
    }

    func showChrome() {
        // 显式操作（按钮 / 按键 / 菜单）唤出控件：单击藏起的状态一并解除。
        surfaceChromeSleeping = false

        // 盘内菜单期间鼠标移动是「指向菜单按钮」，不能把壳的控制条叫出来。
        guard !chromeSuppressed else { return }

        // @Published 不判等：鼠标每动一下就赋值会让整个播放页 body 重算。
        if !chromeVisible {
            chromeVisible = true
            // 控制条回来时把光标也放出来：键盘操作（空格 / Esc）唤出控制条时
            // 鼠标可能还没动，不能让它继续藏着。
            NSCursor.setHiddenUntilMouseMoves(false)
        }

        // 连续移动每秒几十次：每次都 cancel + 新建 3 秒计时太浪费，
        // 半秒内只重置一次，语义仍是「最后一次移动后 3 秒隐藏」。
        let now = Date()
        if hideTask != nil, now.timeIntervalSince(lastChromePoke) < 0.5 {
            return
        }
        lastChromePoke = now

        hideTask?.cancel()
        // 加载期间壳常亮，不排自动隐藏；出画后 finishLoading 会再走 showChrome()。
        guard !loading, panel == .none, !isScrubbing else { return }
        hideTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            guard !Task.isCancelled else { return }
            guard let self, self.panel == .none, !self.isScrubbing else { return }
            self.hideChromeNow()
        }
    }

    /// 打开 / 切集进入加载：把播放器壳亮出来并停掉闲置隐藏计时，
    /// 让用户直接看到「进了播放页、正在加载」而不是切回一个空黑屏。
    private func enterLoadingChrome() {
        hideTask?.cancel()
        hideTask = nil
        // 盘内菜单期间壳整组收掉：菜单自己就是界面，别把控制条叫出来。
        guard !chromeSuppressed else { return }
        chromeVisible = true
        NSCursor.setHiddenUntilMouseMoves(false)
    }

    /// 立刻收掉控制条：焦点交回窗口、光标跟着藏。闲置到点自动隐藏与
    /// 「单击藏起」共用这一条。
    private func hideChromeNow() {
        chromeVisible = false
        // 控制条是盖在视频上的透明浮层：刚点过的按钮（弹幕等）还是
        // NSButton 的 first responder，AppKit 会把橙色 focus ring 画在
        // 浮层上，控制条淡出后环就留在画面里。收条时把焦点交回去。
        PlayerLauncher.shared.window?.makeFirstResponder(nil)
        // 控制条收掉后光标也一起藏：鼠标再动时系统会自动恢复，
        // 静止满 3 秒又走到这里重新藏。全屏 / 非全屏是同一套逻辑。
        NSCursor.setHiddenUntilMouseMoves(true)
    }

    func togglePanel(_ next: Panel) {
        panel = panel == next ? .none : next
        showChrome()
    }

    func setScrubbing(_ scrubbing: Bool) {
        isScrubbing = scrubbing
        if !scrubbing {
            seek(to: seekPosition)
        } else {
            showChrome()
        }
    }

    func toast(_ text: String) {
        toast = text
        toastTask?.cancel()
        toastTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 1_800_000_000)
            guard !Task.isCancelled else { return }
            self?.toast = nil
        }
    }

    // MARK: - 画面比例 / 定时关闭 / 片头片尾

    /// 标记按剧记；电影没有剧名，就用条目 id（等于只对这部片生效）。
    var markerKey: String { seriesTitle ?? itemId }

    private func applyAspect() {
        mpv.setAspect(keepAspect: aspect.keepAspect,
                      panscan: aspect.panscan,
                      aspectOverride: aspect.aspectOverride)
        NSLog("[Play] aspect \(aspect.rawValue) keep=\(aspect.keepAspect ? "yes" : "no") "
              + "panscan=\(String(format: "%.2f", aspect.panscan)) override=\(aspect.aspectOverride)")
    }

    /// 视频窗口置顶：我们 App 活跃时盖住库窗口，切到别的 App 时让位。
    func setOnTop(_ on: Bool) {
        mpv?.setOnTop(on)
    }

    func setAspect(_ mode: PlayerAspect) {
        aspect = mode
        applyAspect()
        var settings = AppSettings.load()
        settings.videoAspect = mode.rawValue
        settings.save()

        if mode == .fit {
            onVideoAspect?(videoAspect)
        }

        toast(mode.label)
        showChrome()
    }

    /// 定时关闭：到点先提示一下再关窗，进度照常回写。
    func setSleep(minutes: Double) {
        sleepEndOfEpisode = false
        sleepDeadline = Date().addingTimeInterval(max(1, minutes * 60))
        let seconds = max(1, Int((minutes * 60).rounded()))
        NSLog("[Play] sleep set \(seconds)s")
        toast(seconds >= 60 ? "\(seconds / 60) 分钟后关闭" : "\(seconds) 秒后关闭")
        showChrome()
    }

    func setSleepEndOfEpisode() {
        sleepDeadline = nil
        sleepEndOfEpisode = true
        NSLog("[Play] sleep set end-of-episode")
        toast("本集结束后关闭")
        showChrome()
    }

    func cancelSleep() {
        sleepDeadline = nil
        sleepEndOfEpisode = false
        NSLog("[Play] sleep cancelled")
        toast("已取消定时关闭")
        showChrome()
    }

    /// 菜单里显示的剩余时间；没设定时就是 nil。
    var sleepLabel: String? {
        if sleepEndOfEpisode { return "本集结束后" }
        guard let deadline = sleepDeadline else { return nil }
        let remaining = max(0, Int(deadline.timeIntervalSinceNow.rounded()))
        return String(format: "%d:%02d", remaining / 60, remaining % 60)
    }

    private func checkSleep() {
        guard let deadline = sleepDeadline, Date() >= deadline else { return }
        sleepDeadline = nil
        NSLog("[Play] sleep fired pos=\(Int(position))")
        toast("定时关闭")
        Task { [weak self] in
            try? await Task.sleep(nanoseconds: 800_000_000)
            self?.requestClose()
        }
    }

    func markIntroEnd() {
        guard position > 1 else {
            toast("先播一会儿再标记")
            return
        }
        markers.introEnd = position
        SkipMarkerStore.save(markers, for: markerKey)
        NSLog("[Play] mark intro end \(Int(position)) key=\(markerKey)")
        toast("片头结束：\(clock(position))")
        showChrome()
    }

    func clearIntro() {
        markers.introEnd = nil
        SkipMarkerStore.save(markers, for: markerKey)
        NSLog("[Play] clear intro key=\(markerKey)")
        toast("已清除片头标记")
        showChrome()
    }

    func markOutroStart() {
        guard position > 1 else {
            toast("先播一会儿再标记")
            return
        }
        markers.outroStart = position
        SkipMarkerStore.save(markers, for: markerKey)
        NSLog("[Play] mark outro start \(Int(position)) key=\(markerKey)")
        toast("片尾开始：\(clock(position))")
        showChrome()
    }

    func clearOutro() {
        markers.outroStart = nil
        SkipMarkerStore.save(markers, for: markerKey)
        NSLog("[Play] clear outro key=\(markerKey)")
        toast("已清除片尾标记")
        showChrome()
    }

    func clearMarkers() {
        markers = SkipMarker()
        SkipMarkerStore.save(markers, for: markerKey)
        NSLog("[Play] clear markers key=\(markerKey)")
        toast("已清除本剧标记")
        showChrome()
    }

    /// 起播 / 切集时从片头位置进来才跳；续播点已经在片头后面就不动。
    private func skipIntroIfNeeded() {
        guard let intro = markers.introEnd, intro > 1 else { return }
        let total = duration > 1 ? duration : Double(source?.durationSeconds ?? 0)
        guard total <= 0 || intro < total - 1 else { return }
        guard launchStart < intro - 0.5 else { return }

        mpv.seek(to: intro)
        position = intro
        seekPosition = intro
        // 片头跳过算一次大跳转，首帧判定从跳到的位置重新算。
        loadingFloor = intro
        NSLog("[Play] skip intro -> \(Int(intro)) start=\(Int(launchStart))")
        toast("已跳过片头")
    }

    func skipOutro() {
        showSkipOutro = false
        let target = max(0, duration - 0.4)
        seek(to: target)
        toast("跳过片尾")
    }

    // MARK: - 在线字幕

    /// 季号从选集角标（`S01E02`）里取；电影没有季。
    private var seasonNumber: Int? {
        guard let episode = playlist.first(where: { $0.id == itemId }) else { return nil }
        let badge = episode.badge
        guard badge.hasPrefix("S"), let e = badge.firstIndex(of: "E") else { return nil }
        let digits = badge[badge.index(after: badge.startIndex)..<e]
        return Int(digits)
    }

    func openSubtitleSearch() {
        panel = .subtitles
        showChrome()
        searchSubtitles()
    }

    func searchSubtitles() {
        guard !subtitleSearching else { return }

        let settings = AppSettings.load()
        let apiKey = settings.openSubtitlesApiKey ?? ""
        guard !apiKey.isEmpty else {
            subtitleResults = []
            subtitleError = SubtitleError.missingApiKey.localizedDescription
            NSLog("[Subtitles] 未配置 openSubtitlesApiKey")
            return
        }

        subtitleSearching = true
        subtitleError = nil
        subtitleResults = []

        let query = seriesTitle ?? title
        let season = seasonNumber
        let episode = episodeNumber
        let languages = settings.subtitleLanguages ?? "zh-cn,zh-tw,en"
        NSLog("[Subtitles] search \(query) S\(season ?? 0)E\(episode ?? 0)")

        // 搜索要几秒：切了集之后回来的是上一集的字幕，不能挂到新集上。
        let item = itemId

        Task { [weak self] in
            do {
                let results = try await OpenSubtitlesService.shared.search(
                    title: query,
                    season: season,
                    episode: episode,
                    apiKey: apiKey,
                    username: settings.openSubtitlesUsername,
                    password: settings.openSubtitlesPassword,
                    languages: languages)
                guard let self else { return }
                guard !self.isStopped, self.itemId == item else {
                    NSLog("[Subtitles] stale results for \(item), dropped")
                    return
                }
                self.subtitleResults = results
                self.subtitleSearching = false
                NSLog("[Subtitles] results=\(results.count)")
            } catch {
                guard let self else { return }
                guard !self.isStopped, self.itemId == item else { return }
                self.subtitleError = error.localizedDescription
                self.subtitleSearching = false
                NSLog("[Subtitles] search failed: \(error.localizedDescription)")
            }
        }
    }

    func applySubtitle(_ result: SubtitleResult) {
        let settings = AppSettings.load()
        guard let apiKey = settings.openSubtitlesApiKey, !apiKey.isEmpty else {
            subtitleError = SubtitleError.missingApiKey.localizedDescription
            return
        }

        toast("正在下载字幕…")
        let item = itemId

        Task { [weak self] in
            do {
                let url = try await OpenSubtitlesService.shared.download(
                    result,
                    apiKey: apiKey,
                    username: settings.openSubtitlesUsername,
                    password: settings.openSubtitlesPassword)

                // 下载要几秒：切了集就装到新集上了，必须以发请求时的条目为准。
                guard let self, !self.isStopped, self.itemId == item else { return }
                self.mpv.addPrimarySubtitle(url.path)
                self.toast("字幕已加载：\(result.languageLabel)")
                NSLog("[Subtitles] applied \(result.languageLabel) \(url.lastPathComponent)")
            } catch {
                guard let self, self.itemId == item else { return }
                self.subtitleError = error.localizedDescription
                NSLog("[Subtitles] download failed: \(error.localizedDescription)")
            }
        }
    }

    // MARK: - 弹幕

    /// 选集里这一集的集号（`E02` / `S01E02` 取末尾数字）。
    private var episodeNumber: Int? {
        guard let episode = playlist.first(where: { $0.id == itemId }) else { return nil }
        let digits = String(episode.badge.reversed().prefix { $0.isNumber }.reversed())
        return Int(digits)
    }

    /// 开关本集弹幕：只影响这一次播放，不写设置页总开关。
    /// 播放页「弹」按钮 / 自检都走这里。
    func setDanmaku(enabled: Bool) {
        guard danmakuItemEnabled != enabled else { return }
        danmakuItemEnabled = enabled
        // 还没触发的区域重载别在开关后冒出来覆盖新状态。
        danmakuAreaTask?.cancel()

        if enabled && danmakuSettings.enabled {
            NSLog("[Danmaku] enabled")
            if case .skipMissingBuiltInCredential = danmakuAccess() {
                toast("这个构建没有内置弹幕凭据")
            }
            loadDanmakuIfNeeded(manual: true)
        } else {
            NSLog("[Danmaku] disabled")
            danmakuTask?.cancel()
            danmakuStatus = nil
            // 覆盖层是纯 UI：关掉就把排版撤了，mpv 那边没有要拆的轨。
            danmakuPlan = nil
        }
        toast(danmakuEnabled ? "弹幕：开" : "弹幕：关")
        showChrome()
    }

    /// 按当前生效的源决定请求鉴权；内置源缺凭据时返回 nil。
    private func danmakuAccess() -> DanmakuAccess {
        DanmakuAccessPolicy.resolve(settings: danmakuSettings,
                                    appId: DanmakuCredential.appId,
                                    appSecret: DanmakuCredential.appSecret)
    }

    /// 设置页总开关变化：停止 / 恢复加载，不改本集开关。
    /// 调用方保证 `danmakuSettings.enabled` 和目标值不同。
    private func applyDanmakuMasterEnabled(_ enabled: Bool) {
        danmakuSettings.enabled = enabled
        danmakuAreaTask?.cancel()
        if !enabled {
            danmakuTask?.cancel()
            danmakuSearchTask?.cancel()
            danmakuSearching = false
            danmakuSearchResults = []
            danmakuSearchError = nil
            danmakuStatus = nil
            danmakuPlan = nil
            if panel == .danmakuArea {
                panel = .none
            }
        } else if danmakuItemEnabled {
            loadDanmakuIfNeeded(manual: true)
        }
        showChrome()
    }

    /// 写回弹幕设置：改显示项只重排；换源 / 换简繁会清掉旧弹幕重新联网。
    /// 设置页与播放页面板都走这里。
    func updateDanmakuSettings(_ value: DanmakuSettings, persist: Bool = true) {
        let old = danmakuSettings
        let next = value.normalized()
        guard next != old else { return }
        danmakuSettings = next
        if persist {
            persistDanmaku(next)
        }
        danmakuAreaTask?.cancel()

        if next.enabled != old.enabled {
            applyDanmakuMasterEnabled(next.enabled)
            return
        }
        // 换源 / 换简繁：已经拿到的弹幕是按旧参数取的，作废重取。
        // 本集开关关着时也要清缓存，否则重新打开会拿旧源的弹幕重排。
        if next.activeSourceUrl != old.activeSourceUrl || next.convert != old.convert {
            danmakuCommentsCache.removeAll()
            danmakuEpisodeId = nil
            danmakuImported = false
            if danmakuEnabled { loadDanmakuIfNeeded(manual: true) }
            return
        }
        guard danmakuEnabled else { return }
        scheduleDanmakuReload()
    }

    /// 只写设置、不碰弹幕轨（搜索记录这类不影响画面的改动）。
    private func persistDanmaku(_ settings: DanmakuSettings) {
        AppState.shared.settings.danmaku = settings
        AppState.shared.settings.save()
    }

    /// 按「剧名 + 集号」去弹弹play 找弹幕，排版后交给覆盖层画。
    /// 内置源没注入凭据（开发版）就安静跳过；自定义源照常请求。
    ///
    /// [manual] 为 false 时是「打开播放页自动加载」，受「短视频不自动加载」限制。
    private func loadDanmakuIfNeeded(manual: Bool = false) {
        danmakuTask?.cancel()
        let settings = danmakuSettings
        guard danmakuEnabled else { return }
        if !manual && settings.skipsShortVideo(durationSeconds: duration) {
            danmakuStatus = "视频不足 10 分钟，未自动加载弹幕"
            return
        }
        if danmakuImported, let episodeId = danmakuEpisodeId,
           danmakuCommentsCache[episodeId] != nil {
            Task { [weak self] in await self?.reloadDanmaku() }
            return
        }
        guard let series = seriesTitle else {
            NSLog("[Danmaku] 没有剧名，跳过")
            return
        }
        let episode = episodeNumber
        if episode == nil {
            // 电影 / 没有 SxxExx 的条目：按片名去库里找剧场版。
            NSLog("[Danmaku] 没有集号，按剧场版查找 series=\(series)")
        }

        let access = danmakuAccess()
        guard case let .send(appId, secret) = access else {
            NSLog("[Danmaku] 这个构建没有内置弹幕凭据")
            return
        }

        let item = itemId
        let year = seriesYear
        danmakuTask = Task { [weak self] in
            do {
                let result = try await DanmakuService.shared.fetch(
                    title: series, episode: episode, year: year, settings: settings,
                    appId: appId, appSecret: secret)
                try Task.checkCancellation()

                let episodeId = result.episodeId
                let comments = result.comments
                // 排序 + 取样 + 排版都在后台，别卡首帧。
                let plan = await Task.detached(priority: .userInitiated) {
                    DanmakuAss.plan(comments, settings: settings)
                }.value
                try Task.checkCancellation()

                guard let self, self.itemId == item else { return }
                self.danmakuCommentsCache[episodeId] = comments
                if self.danmakuCommentsCache.count > Self.danmakuCacheLimit,
                   let oldest = self.danmakuCommentsCache.keys.min() {
                    self.danmakuCommentsCache.removeValue(forKey: oldest)
                }
                self.danmakuEpisodeId = episodeId
                self.danmakuImported = false
                self.danmakuPlan = plan
                self.danmakuStatus = "弹幕 \(comments.count)"
                NSLog("[Danmaku] loaded \(comments.count) item=\(item) episodeId=\(episodeId) "
                    + "area=\(settings.areaPercent) source=\(settings.activeSourceName)")
            } catch is CancellationError {
                return
            } catch {
                NSLog("[Danmaku] \(error.localizedDescription) item=\(item)")
                guard let self, self.itemId == item, !self.danmakuNoticeShown else { return }
                self.danmakuNoticeShown = true
                self.toast(error.localizedDescription)
            }
        }
    }

    /// 手动搜索：结果列在播放页面板里，选中后走 [loadDanmakuResult]。
    func searchDanmaku(title: String, episode: Int?, year: Int?) {
        let settings = danmakuSettings
        guard settings.enabled else { return }
        let access = danmakuAccess()
        guard case let .send(appId, secret) = access else {
            danmakuSearchError = "这个构建没有内置弹幕凭据"
            return
        }
        danmakuSearchTask?.cancel()
        danmakuSearching = true
        danmakuSearchError = nil
        danmakuSearchResults = []
        danmakuSearchTask = Task { [weak self] in
            do {
                let results = try await DanmakuService.shared.search(
                    title: title, episode: episode, year: year, settings: settings,
                    appId: appId, appSecret: secret)
                try Task.checkCancellation()
                guard let self else { return }
                self.danmakuSearchResults = results
                if results.isEmpty { self.danmakuSearchError = "没有搜到结果" }
                self.danmakuSearching = false
                self.recordDanmakuHistory(title, episode: episode, year: year)
            } catch is CancellationError {
                return
            } catch {
                NSLog("[Danmaku] 搜索失败：\(error.localizedDescription)")
                guard let self else { return }
                self.danmakuSearchFailed(error)
            }
        }
    }

    private func danmakuSearchFailed(_ error: Error) {
        danmakuSearchError = error.localizedDescription
        danmakuSearching = false
    }

    /// 选中一条搜索结果：取这一集的弹幕，替换当前弹幕。
    func loadDanmakuResult(_ result: DanmakuSearchResult) {
        let settings = danmakuSettings
        guard settings.enabled else { return }
        let access = danmakuAccess()
        guard case let .send(appId, secret) = access else {
            danmakuStatus = "这个版本没有内置弹幕凭据"
            return
        }
        danmakuItemEnabled = true
        danmakuTask?.cancel()
        danmakuStatus = "加载弹幕…"
        danmakuTask = Task { [weak self] in
            do {
                let comments = try await DanmakuService.shared.comments(
                    episodeId: result.episodeId, settings: settings,
                    appId: appId, appSecret: secret)
                try Task.checkCancellation()
                guard let self else { return }
                self.danmakuCommentsCache[result.episodeId] = comments
                self.danmakuEpisodeId = result.episodeId
                self.danmakuImported = false
                await self.applyDanmaku(comments, episodeId: result.episodeId, settings: settings)
                self.danmakuStatus = "弹幕 \(comments.count)"
                self.recordDanmakuHistory(result.animeTitle, episode: nil, year: result.year,
                                          episodeId: result.episodeId)
            } catch is CancellationError {
                return
            } catch {
                NSLog("[Danmaku] 加载失败：\(error.localizedDescription)")
                guard let self else { return }
                self.danmakuStatus = error.localizedDescription
            }
        }
    }

    /// 导入本地 xml / json / ass：只影响本次播放，不写设置、不联网。
    func importDanmaku(fileName: String, data: Data) {
        guard danmakuSettings.enabled else { return }
        danmakuItemEnabled = true
        danmakuTask?.cancel()
        let settings = danmakuSettings
        danmakuTask = Task { [weak self] in
            do {
                let comments = try await Task.detached(priority: .userInitiated) {
                    try DanmakuImport.parse(fileName: fileName, data: data)
                }.value
                try Task.checkCancellation()
                guard let self else { return }
                self.danmakuCommentsCache[0] = comments
                self.danmakuEpisodeId = 0
                self.danmakuImported = true
                await self.applyDanmaku(comments, episodeId: 0, settings: settings)
                self.danmakuStatus = "导入 \(comments.count) 条"
                NSLog("[Danmaku] imported \(comments.count)")
            } catch is CancellationError {
                return
            } catch {
                NSLog("[Danmaku] 导入失败：\(error.localizedDescription)")
                guard let self else { return }
                self.danmakuStatus = error.localizedDescription
            }
        }
    }

    /// 把一份弹幕按当前设置排版，交给覆盖层渲染。
    private func applyDanmaku(_ comments: [DanmakuComment], episodeId: Int,
                              settings: DanmakuSettings) async {
        let item = itemId
        let plan = await Task.detached(priority: .userInitiated) {
            DanmakuAss.plan(comments, settings: settings)
        }.value
        guard !Task.isCancelled, itemId == item else { return }
        danmakuPlan = plan
    }

    /// 搜索记录：开了「保存搜索记录」才写，只更新设置，不动弹幕轨。
    private func recordDanmakuHistory(_ title: String, episode: Int?, year: Int?,
                                      episodeId: Int? = nil) {
        guard danmakuSettings.saveHistory else { return }
        let next = danmakuSettings.addingHistory(
            DanmakuHistoryEntry(title: title, episode: episode, year: year, episodeId: episodeId))
        guard next != danmakuSettings else { return }
        danmakuSettings = next.normalized()
        persistDanmaku(danmakuSettings)
    }

    /// 显示设置任一变化都走这里：防抖 350ms，只重生成一次 ASS。
    private func scheduleDanmakuReload() {
        guard danmakuEnabled else { return }
        danmakuAreaTask?.cancel()
        danmakuAreaTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 350_000_000)
            guard !Task.isCancelled else { return }
            await self?.reloadDanmaku()
        }
    }

    /// 用内存里的弹幕按当前设置重新排版；`danmakuPlan` 直接换掉，
    /// 覆盖层下一帧就用新排版。
    private func reloadDanmaku() async {
        let settings = danmakuSettings
        guard danmakuEnabled,
              let episodeId = danmakuEpisodeId,
              let comments = danmakuCommentsCache[episodeId] else {
            // 弹幕还在解析中：走正常加载，生成的 ASS 用的是最新设置。
            loadDanmakuIfNeeded(manual: true)
            return
        }
        await applyDanmaku(comments, episodeId: episodeId, settings: settings)
        NSLog("[Danmaku] 重载 area=\(settings.areaPercent) font=\(settings.fontPercent) "
            + "speed=\(settings.speedPercent) episodeId=\(episodeId)")
    }

    private func clock(_ seconds: Double) -> String {
        let total = Int(max(0, seconds))
        if total >= 3600 {
            return String(format: "%d:%02d:%02d", total / 3600, total % 3600 / 60, total % 60)
        }
        return String(format: "%02d:%02d", total / 60, total % 60)
    }

    // MARK: - Trakt 观看记录

    /// 真正出画 5 秒后才算开始看：加载慢、拖进度都不该报 scrobble。
    private func traktStartIfNeeded() {
        guard traktEnabled, localSource?.isLive != true,
              traktState == "idle", !paused, !eof,
              position > 5, duration > 1 else { return }
        traktState = "playing"
        traktScrobble("start")
    }

    private func traktPause() {
        guard traktState == "playing" else { return }
        traktState = "paused"
        traktScrobble("pause")
    }

    private func traktResume() {
        guard traktState == "paused" else { return }
        traktState = "playing"
        traktScrobble("start")
    }

    private func traktStop(progressOverride: Double? = nil) {
        guard traktState == "playing" || traktState == "paused" else { return }
        traktState = "stopped"
        traktScrobble("stop", progressOverride: progressOverride)
    }

    /// 切集 / 停止后重新开始计时：同一部剧的匹配结果可以复用，不要重搜。
    private func traktResetForNextItem() {
        if traktState == "playing" || traktState == "paused" {
            traktStop()
        }
        traktState = "idle"
    }

    private func traktScrobble(_ action: String, progressOverride: Double? = nil) {
        // 详情页起播带的是剧名 / 片名；库页、继续观看直接起播时没有剧名，
        // 电影退回条目自己的标题，否则进度永远不上报。
        let series = seriesTitle ?? MediaText.clean(title)
        guard traktEnabled, !series.isEmpty else { return }

        let episode = episodeNumber
        let season = seasonNumber
        let isSeries = episode != nil
        let year = seriesYear
        let knownTmdb = seriesTmdbId
        let knownImdb = seriesImdbId
        let ratio = duration > 1 ? position / duration * 100 : 0
        let progress = progressOverride ?? max(0.1, min(100, ratio))
        let known = traktMatch

        Task { [weak self] in
            do {
                guard await TraktClient.shared.isLoggedIn() else { return }

                let match: TraktMatch?
                if let known {
                    match = known
                } else {
                    // 详情页带下来的 id 优先；没有（库页 / 继续观看直接起播）就
                    // 用条目详情补一次 id 和年份。中文片名在 Trakt 上显示成
                    // 原名，只靠标题匹配不上（「千与千寻」→ Spirited Away）。
                    var tmdb = knownTmdb
                    var imdb = knownImdb
                    var matchYear = year
                    if !isSeries, tmdb == nil || imdb == nil || matchYear == nil {
                        let meta = await self?.traktMeta()
                        if matchYear == nil { matchYear = meta?.year }
                        if tmdb == nil { tmdb = meta?.tmdb }
                        if imdb == nil { imdb = meta?.imdb }
                    }
                    match = try await TraktClient.shared.match(
                        title: series, year: matchYear, series: isSeries,
                        tmdbId: tmdb, imdbId: imdb)
                    if let match {
                        await MainActor.run { self?.traktMatch = match }
                    }
                }
                guard let match else {
                    NSLog("[Trakt] 没匹配到「\(series)」，跳过 \(action)")
                    return
                }

                try await TraktClient.shared.scrobble(action, match: match,
                                                      season: season, episode: episode,
                                                      progress: progress)
                NSLog("[Trakt] \(action) \(match.title) \(Int(progress))%")
            } catch {
                NSLog("[Trakt] \(action) 失败：\(error.localizedDescription)")
            }
        }
    }

    /// 从库页 / 继续观看直接起播的电影没带年份 / id：用条目详情补一次，
    /// 否则中文片名在 Trakt 上没有年份可用，匹配不上。
    private func traktMeta() async -> (year: Int?, tmdb: String?, imdb: String?)? {
        guard let core = AppState.shared.core,
              let detail = try? await core.detail(itemId) else { return nil }
        var year: Int?
        if let date = detail.releaseDate, date.count >= 4 {
            year = Int(date.prefix(4))
        }
        return (year, Self.cleanId(detail.tmdbId), Self.cleanId(detail.imdbId))
    }

    /// 服务器给的空串当没有。
    private static func cleanId(_ value: String?) -> String? {
        guard let trimmed = value?.trimmingCharacters(in: .whitespaces),
              !trimmed.isEmpty else { return nil }
        return trimmed
    }

    // MARK: - 收尾

    func requestClose() {
        guard !aboutToClose else { return }
        aboutToClose = true

        // 进度统一由 `stop()` 上报：它在 `windowWillClose` 里跑，并把上报
        // 任务返回给关窗通知等待。这里再发一次会让两次上报并发，
        // 而通知只等得到其中一个。
        onClose?()
    }

    /// 按当前状态决定要不要阻止熄屏 / 休眠。
    ///
    /// 只在**真正在播**时持有断言：
    /// - 还在加载（`loading`）→ 不持有，还没出画；
    /// - 暂停 → 释放，让系统按用户设置正常熄屏（暂停了还亮着屏幕很怪）；
    /// - 播完（eof）→ 释放，已经没有内容了；
    /// - 关窗 / stop → 释放。
    ///
    /// 判据里用 `loading` 而不是只看 `paused`：起播时 mpv 是先暂停再放开
    /// （等首帧），`paused` 在那个瞬间还是初始的 true，只看它会导致
    /// 「建断言 → 立刻释放 → 再建」的抖动。`loading` 在首帧到达时变 false，
    /// 语义正好是「已经开始出画了」。
    private func refreshSleepBlocker() {
        if !isStopped && !loading && !paused && !eof {
            sleepBlocker.start()
        } else {
            sleepBlocker.stop()
        }
    }

    /// <param name="flush">
    /// 退出 App 时同步等最后一次上报；普通关窗不用等，免得界面卡住。
    /// </param>
    /// <returns>
    /// 这次收尾的进度上报任务：关窗时等它完成再通知详情页刷新，别让
    /// 「回详情」和「写续播点」并发。`flush` 路径已经同步写完，返回 nil。
    /// </returns>
    @discardableResult
    func stop(flush: Bool = false) -> Task<Void, Never>? {
        guard !isStopped else { return nil }
        isStopped = true
        continuationTask?.cancel()
        continuationTask = nil

        // 音量 / 字幕外观去抖还没落盘的话，关窗这一刻补存（和 Windows 对齐）。
        flushVolume()
        flushSubtitleStyle()

        // 关窗就恢复系统熄屏 / 睡眠，别让断言跟着进程活到退出。
        sleepBlocker.stop()
        NextEpisodePrefetch.shared.clear()
        danmakuTask?.cancel()
        danmakuTask = nil
        danmakuAreaTask?.cancel()
        danmakuAreaTask = nil
        hideTask?.cancel()
        surfaceChromeHideTask?.cancel()
        toastTask?.cancel()

        // 关窗时把可能藏起来的光标放出来，别把「光标不见了」留到详情页。
        NSCursor.setHiddenUntilMouseMoves(false)
        loadTimeoutTask?.cancel()
        loadTimeoutTask = nil
        reportTimer?.invalidate()
        reportTimer = nil

        let reporting: Task<Void, Never>?
        if eof {
            // 播完关窗：位置按片长算，并补 stopped（见 requestClose 的说明）。
            reporting = report(duration, stopped: true, wait: flush)
        } else {
            reporting = report(max(position, 0), stopped: true, wait: flush)
        }

        // Trakt：关窗 / 退出前把当前这一集收尾（进度 ≥80% 会记为已看）。
        traktStop()

        mpv.onPosition = nil
        mpv.onPause = nil
        mpv.onLoaded = nil
        mpv.onEOF = nil
        mpv.onTracks = nil
        mpv.onSpeed = nil
        mpv.onVolume = nil
        mpv.onError = nil

        // 关闭 mpv 要等它退出（最多 2 秒）；放进 Task，别卡住关窗主线程。
        // 但退出 App（Cmd+Q / 注销）时没有 run loop 再跑这个 Task：必须同步收尾，
        // 否则 applicationWillTerminate 一返回，mpv 就成了继续播放的孤儿进程。
        if let engine = mpv {
            if flush {
                engine.shutdownNow()
            } else {
                Task { await engine.shutdown() }
            }
        }

        return reporting
    }

    private func startReporting() {
        guard reportTimer == nil else { return }
        reportTimer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in
            Task { @MainActor in
                self?.tick()
            }
        }
    }

    private func tick() {
        guard !isStopped else { return }
        // 定时关闭和位置无关：暂停着也要到点关。
        checkSleep()
        guard position > 0 else { return }
        guard Date().timeIntervalSince(lastReportAt) >= Self.reportEvery else { return }

        // 暂停时位置不动：别每 10 秒把同一个点重复上报一遍。
        // 拖动 / 恢复播放后位置变了，下一次 tick 会补上。
        guard abs(position - lastReportedPosition) >= 1 else { return }

        lastReportAt = Date()
        report(position)
    }

    /// <param name="wait">关窗 / 退出时同步等这次上报，异步 Task 会被进程退出带走。</param>
    /// <returns>异步上报的任务；同步写完（`wait` / 本地文件）时为 nil。</returns>
    @discardableResult
    private func report(_ seconds: Double, stopped: Bool = false,
                        wait: Bool = false) -> Task<Void, Never>? {
        // 直播不写进度：既不回写核心，也不落本地续播文件。
        guard localSource?.isLive != true else { return nil }
        guard seconds > 0 else { return nil }
        let item = itemId
        let total = Int(duration > 0
            ? duration
            : Double(source?.durationSeconds ?? Int(localSource?.duration ?? 0)))
        // 时长还没解析出来时不写记录：服务器会把它当成 0 秒的片子。
        guard total > 0 else { return nil }
        // 服务端续播点只增不减（取较晚者）：本次播放位置低于地板（起播那一刻的
        // 服务端位置）时就报地板本身——从头看 / 回退后关窗，不会把更大的已有
        // 续播点洗成小位置（丢失不可逆）。「移除记录 / 标记未看」走各自的核心
        // 接口，不受这里影响。
        let clamped = reportFloor.clamp(seconds)
        let value = Int(clamped)
        if clamped != seconds {
            NSLog("[Play] report clamp \(item) raw=\(Int(seconds)) floor=\(value)")
        }
        lastReportedPosition = seconds

        // 从媒体库点开的本地原盘：条目在核心里，进度回写核心。
        if let coreItemId = localSource?.coreItemId {
            guard let core = AppState.shared.core else { return nil }
            NSLog("[Play] report local \(coreItemId) pos=\(value) dur=\(total) wait=\(wait)")
            if wait {
                core.reportBlocking(coreItemId, position: value, duration: total,
                                    stopped: stopped)
                return nil
            }
            return Task {
                if stopped {
                    try? await core.reportStopped(coreItemId, position: value, duration: total)
                } else {
                    try? await core.reportProgress(coreItemId, position: value, duration: total)
                }
            }
        }

        // 侧栏直接打开的原盘：核心不认识，续播点写本地文件。
        if localSource != nil {
            if value >= total - 1 {
                LocalProgressStore.clear(item)
            } else {
                LocalProgressStore.save(item, position: Double(value), duration: Double(total))
            }
            return nil
        }

        guard let core = AppState.shared.core else { return nil }
        NSLog("[Play] report \(item) pos=\(value) dur=\(total) stopped=\(stopped) wait=\(wait)")
        if wait {
            // 关窗 / 退出：同步等上报做完，否则进程先退出就丢了。
            core.reportBlocking(item, position: value, duration: total, stopped: stopped)
            return nil
        }
        return Task {
            if stopped {
                try? await core.reportStopped(item, position: value, duration: total)
            } else {
                try? await core.reportProgress(item, position: value, duration: total)
            }
        }
    }

    // MARK: - 媒体信息

    private func loadMediaInfo(itemId: String) async {
        guard let core = AppState.shared.core else { return }
        do {
            let info = try await core.mediaInfo(itemId)
            guard itemId == self.itemId, !isStopped else { return }
            mediaInfo = info
            mediaInfoLoaded = true
            NSLog("[Play] media info video=\(info.video != nil) audios=\(info.audios.count) " +
                  "subs=\(info.subtitles.count)")
            refreshSubtitleLabels()
            applyTrackPrefsIfNeeded()
        } catch {
            guard itemId == self.itemId, !isStopped else { return }
            // 媒体信息读不到也要放行字幕选择，别一直等它。
            mediaInfoLoaded = true
            NSLog("[Play] media info failed \(itemId): \(error.localizedDescription)")
            applyTrackPrefsIfNeeded()
        }
    }

    // MARK: - 标题

    /// 记录里的剧名常带「（70集） - SKIT」这种尾巴。
    static func cleanSeries(_ title: String?) -> String? {
        guard let title, !title.trimmingCharacters(in: .whitespaces).isEmpty else { return nil }
        let cleaned = MediaText.clean(title)
        return cleaned == "(未命名)" ? nil : cleaned
    }

    private func displayTitle(_ source: PlaySource, itemId: String) -> String {
        let episode = playlist.first { $0.id == itemId }

        if let seriesTitle, !seriesTitle.isEmpty, let episode {
            return "\(seriesTitle)  \(episode.badge)"
        }

        let clean = MediaText.clean(MediaText.trimExtension(source.title))
        if !clean.isEmpty, !clean.contains("未命名"), !clean.contains("未知") {
            return clean
        }

        if let episode {
            return episode.title.isEmpty ? episode.badge : episode.title
        }

        return hintTitle.isEmpty ? "正在播放" : hintTitle
    }

    // MARK: - Dolby Vision FEL / MEL

    /// mpv 只给 P7 主层；增强层是 FEL 还是 MEL 要读 RPU。
    /// 异步做，失败就算了（徽标退回「DV P7」）。
    private func probeDolbyVisionIfNeeded() {
        guard dvProfile == 7, !doviProbeStarted else { return }

        // 原盘的 url 是 bd://，没有可直接读的码流；空地址也探不了。
        // 本地文件没有 `source`（`beginLocal` 里置 nil），但 `localSource.url`
        // 就是磁盘路径，可以直接读前缀。
        let url: String
        let headers: [HttpHeader]
        let proxy: String?
        if let source, !source.disc, !source.url.isEmpty {
            url = source.url
            headers = source.headers
            proxy = source.proxy
        } else if discSource == nil, let local = localSource, !local.url.isEmpty {
            url = local.url
            headers = []
            proxy = nil
        } else {
            return
        }

        doviProbeStarted = true
        let item = itemId

        if let cached = Self.doviCache[item] {
            dvElType = cached
            return
        }

        Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                let probe = try await Core.probeDovi(url: url, headers: headers, proxy: proxy)
                guard self.itemId == item, self.dvProfile == 7 else { return }
                self.dvElType = probe.elType
                Self.doviCache[item] = probe.elType
                NSLog("[Play] dovi probe \(item) profile=\(probe.profile) " +
                      "el=\(probe.elType.uppercased())")
            } catch {
                NSLog("[Play] dovi probe \(item) skipped: \(error.localizedDescription)")
            }
        }
    }

    // MARK: - 规格标签

    /// 底部的规格标签：HW / 编码 / HDR / 2160p / 帧率 / 码率。
    /// 实际输出：DV P5/P7/P8 → HDR10（PQ）→ HLG → SDR。
    /// 媒体信息面板的视频回退行也读它，两处同源。
    var outputRange: String? {
        if dvProfile > 0 {
            if dvProfile == 7, let el = dvElType {
                return "DV P7 (\(el.uppercased()))"
            }
            return "DV P\(dvProfile)"
        }

        switch outputTransfer {
            case "pq": return "HDR10"
            case "hlg": return "HLG"
            case "bt.1886", "srgb", "bt.709": return "SDR"
            case "": return nil
            default: return "SDR"
        }
    }

    var chips: [String] {
        var chips: [String] = []
        let video = mediaInfo?.video

        chips.append("HW")

        if let codec = video?.codec, !codec.isEmpty {
            chips.append(codec)
        } else if !videoCodecName.isEmpty {
            chips.append(videoCodecName.uppercased())
        } else if let codec = source?.videoCodec, !codec.isEmpty {
            chips.append(codec.uppercased())
        }

        // 动态范围用 mpv 的实际输出（DV 源 tone map 后不一定是 DV），
        // 还没回报时退回服务端刮削的值。
        if let range = outputRange ?? video?.colorRange ?? source?.colorRange,
           !range.isEmpty {
            chips.append(range)
        }

        if let label = video?.resolutionLabel, !label.isEmpty {
            chips.append(label)
        } else if videoHeight > 0 {
            chips.append("\(videoHeight)p")
        } else if let resolution = readableResolution(source?.resolution) {
            chips.append(resolution)
        }

        if let fps = video?.frameRate, fps > 0 {
            chips.append("\(Int(fps.rounded()))FPS")
        } else if videoFps > 0 {
            chips.append("\(Int(videoFps.rounded()))FPS")
        }

        if let rate = video?.bitRate, rate > 0 {
            chips.append(String(format: "%.1fmbps", Double(rate) / 1_000_000))
        } else if videoBitrate > 0 {
            chips.append(String(format: "%.1fmbps", videoBitrate / 1_000_000))
        }

        if aspect != .fit {
            chips.append(aspect.label)
        }

        if let sleep = sleepLabel {
            chips.append("定时 \(sleep)")
        }

        if danmakuEnabled {
            chips.append(danmakuStatus ?? "弹幕")
        } else if selectedSecondarySubtitleId != 0 {
            chips.append("双语")
        }

        return chips
    }
}
