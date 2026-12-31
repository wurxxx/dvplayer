import SwiftUI
import AppKit
import DvCore

/// 详情页「资源」里的一张卡：严格两行左右布局（四端统一口径）——上行源名 +
/// 当前 / 推荐 / 不可用标（名左、标右、标不折行），下行分辨率 chip + 进度
/// （分辨率左、进度右）；分辨率缺省退版本标签 chip。当前源描边、最佳来源标
/// 「推荐」；不可用版本保留展示但置灰且不可点。
private struct SourceCard: View {
    let source: ItemSource
    let current: Bool
    let best: Bool
    var onTap: () -> Void

    /// 下行左侧 chip：分辨率优先，缺省退版本标签（网盘文件名等）。
    private var chipText: String? {
        if let resolution = readableResolution(source.resolution), !resolution.isEmpty {
            return resolution
        }
        let label = source.label?.trimmingCharacters(in: .whitespaces) ?? ""
        return label.isEmpty ? nil : label
    }

    var body: some View {
        Button(action: { if source.available { onTap() } }) {
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 8) {
                    // 名占满标左侧的剩余宽度：名再长先截名、标保持单行完整。
                    Text(source.sourceName)
                        .font(.system(size: 13.5, weight: .medium))
                        .foregroundStyle(source.available ? Theme.text : Theme.faint)
                        .lineLimit(1)
                        .frame(maxWidth: .infinity, alignment: .leading)

                    if current {
                        tag("当前", color: Theme.accentInk)
                    } else if best && source.available {
                        tag("推荐", color: Theme.muted)
                    } else if !source.available {
                        tag("不可用", color: Theme.danger)
                    }
                }

                HStack(spacing: 10) {
                    if let chip = chipText {
                        Text(chip)
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.muted)
                            .lineLimit(1)
                            .padding(.horizontal, 7)
                            .padding(.vertical, 2)
                            .background(Theme.surfaceHover, in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
                    }

                    Spacer(minLength: 0)

                    // 进度钉右不被压缩：chip 超长先截 chip。
                    Text(source.available
                         ? (source.progress > 0.01 ? "看过 \(Int(source.progress * 100))%" : "未看")
                         : "暂时不可用")
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
                        .fixedSize()
                }
            }
            .padding(14)
            .frame(maxWidth: .infinity, alignment: .leading)
            .opacity(source.available ? 1 : 0.65)
            // 半透明：详情页的模糊横版图透一点上来，别切出一块死板的实色。
            .background(Theme.surface.opacity(0.7), in: RoundedRectangle(cornerRadius: Theme.radiusPoster))
            .overlay {
                RoundedRectangle(cornerRadius: Theme.radiusPoster)
                    .stroke(current ? Theme.accent : Theme.line.opacity(0.6),
                            lineWidth: current ? 1.5 : 1)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(!source.available)
        // 定宽 250：HorizontalRow 的 LazyHStack 横向提议无界，不定宽的话
        // 卡随内容缩成一小条，两端摆放挤在一起；与 Windows 卡宽、行步长对齐。
        .frame(width: 250, alignment: .leading)
    }

    private func tag(_ text: String, color: Color) -> some View {
        Text(text)
            .font(.system(size: 10.5, weight: .medium))
            .foregroundStyle(color)
            // 标记单行不折行也不被压缩：空间不够时截源名，不把「当前」拆竖排。
            .lineLimit(1)
            .fixedSize()
            .padding(.horizontal, 6)
            .padding(.vertical, 1.5)
            .background(color.opacity(0.14), in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
    }
}

/// 选集里的一项：带上真正的集号（有些源不给 `episodeNumber`，就按顺序补）。
struct EpisodeRow: Identifiable {
    let item: MediaItem
    let number: Int
    var id: String { item.id }

    var badge: String { String(format: "E%02d", number) }

    /// 文件名（`S01E03` / `第 3 集`）就退化成「第 N 集」，别把文件名怼到卡片上。
    var title: String {
        let raw = item.title.trimmingCharacters(in: .whitespacesAndNewlines)
        if raw.isEmpty || MediaText.looksLikeFileName(raw) {
            return "第 \(number) 集"
        }
        return MediaText.trimExtension(raw)
    }
}

/// 分集补页止损：正常页继续，零新增或达到 30 页后停止。
enum EpisodeFillStop: Equatable {
    case noProgress
    case pageCap
}

struct EpisodeFillGuard {
    static let maxPages = 30
    private(set) var pages = 0

    var canFetchPage: Bool { pages < Self.maxPages }

    mutating func recordPage(newIDs: Int) -> EpisodeFillStop? {
        pages += 1
        if newIDs == 0 { return .noProgress }
        return pages >= Self.maxPages ? .pageCap : nil
    }
}

/// 详情页：整块横版图铺满 + 信息叠加，下面是动作按钮、选集、演职人员、
/// 链接和媒体信息（和 Windows 的 `SeriesPage` 一一对应）。
struct DetailPage: View {
    let itemId: String
    let onBack: () -> Void

    @EnvironmentObject private var state: AppState

    @State private var detail: MediaDetail?
    /// 上溯后的真实条目 id：从「继续观看」进来时可能是季（记录只带季 id），
    /// 上溯到整部剧后所有请求 / 收藏 / 缓存都该用它。
    @State private var resolvedId: String?
    /// 上溯时记下的季 id：切到整部剧后默认选中用户正在看的那一季。
    @State private var pendingSeasonId: String?
    private var effectiveId: String { resolvedId ?? itemId }
    @State private var seasons: [MediaItem] = []
    @State private var seasonId: String?
    @State private var episodes: [EpisodeRow] = []
    @State private var people: [Person] = []
    @State private var mediaInfo: MediaInfo?
    /// 选中的集：单击集卡选中（高亮），媒体信息 / 时长 / 音轨字幕偏好都跟着它；
    /// 双击才播放该集。初始 = 续播集（有则）否则第 1 集。
    @State private var selectedEpisodeId: String?
    /// 当前 `mediaInfo` 对应的集 id：去重用，选集没真变就不再取一遍。
    @State private var infoEpisodeId: String?
    /// 选集取数的世代号：`loadVersion` 只在 load() 时递增，连选多集时
    /// 旧请求晚到要靠自己作废，别用旧集的轨道表覆盖新选中集。
    @State private var infoVersion = 0
    /// 双击判定：同一集在系统双击间隔内再点一次才算双击（播放）；
    /// 单击立即选中，不等双击窗口。
    @State private var lastTapEpisodeId: String?
    @State private var lastTapAt: Date?
    /// 当前播放目标（续播集）的续播位置（秒）：跨源合并起播点以它为基准；
    /// 电影 / 单集没有集列表，它也是整部作品的续播位置（`pillResumeSeconds`
    /// 的退路）。播放键时间后缀和「重头看」的显示条件都不走这里——那两个
    /// 跟选中集，时间取 `resumeCache` 里选中集自己的续播点。
    @State private var resumeSeconds: Int = 0
    /// 各集自己的续播位置（秒）：取到某一集的 bundle（首进详情 / 换选 /
    /// 播放结束回来）就写入它的播放源位置。顶部播放按钮的时间后缀按
    /// 选中集从这里取——和 Windows 的 `_resumeCache` 同源同口径。
    @State private var resumeCache: [String: Int] = [:]
    /// 详情图取出的主色：驱动顶部氛围渐变（和 backdrop 同一张图取色，
    /// 颜色跟着画面走）。
    @State private var ambient: AmbientTint.Colors?
    /// 当前播放源自己的续播位置与片长；跨源合并时以它为基准。
    @State private var ownResumeSeconds: Int = 0
    @State private var resumeDuration: Int = 0
    /// 合并后要覆盖的起播位置：nil = 用源自己的，0 = 别的源已看完（从头播）。
    @State private var mergedStart: Int?
    /// Trakt 上记的播放进度（0–1）；电影换设备 / 换源时用来补续播点。
    @State private var traktProgress: Double?
    /// 其它源「同一集」的最大进度（0–1）。剧集在「资源」里只有整剧进度，
    /// 要按季 + 集号找到同一集再比。
    @State private var crossEpisodeProgress: Double?
    /// 上次跨源同集扫描的输入指纹：loadSources 与 load() 会对同一版本各调
    /// 一次，相同指纹直接复用结果，不再重扫各源 children/playSource。
    /// 无续播集 / 无核心等提前返回路径会清空它，避免留下「已扫过」的假象。
    @State private var crossEpisodeProgressKey = ""
    /// 同一部片在各源的条目（详情页「资源」）。
    @State private var sources: [ItemSource] = []
    /// 当前播放目标的版本行（label / available）与运行期缓存。
    @State private var versionRows: [ItemSource] = []
    @State private var versionTargetId: String?
    @State private var pickedVersion: ItemSource?
    @State private var versionPickedExplicitly = false
    @State private var versionCache: [String: [ItemSource]] = [:]
    @State private var versionSeq = 0
    @State private var showingVersionMenu = false
    @State private var showingVersionPrefs = false
    @State private var pendingPlayTarget: String?
    @State private var pendingPlayStart: Double?
    @State private var versionPrefsRevision = 0
    @State private var loading = true
    @State private var busy = false
    @State private var showingAudio = false
    @State private var showingSubtitle = false
    @State private var showingTrakt = false
    /// 选了音轨 / 字幕之后戳一下，让按钮上的文字跟着变。
    @State private var trackRevision = 0

    /// 点演职人员后浮出来的作品页。
    @State private var works: PersonWorks?
    /// 从作品页再点进另一部片的详情（详情页套详情页）。
    @State private var nestedItemId: String?

    var body: some View {
        ZStack {
            if let nestedItemId {
                DetailPage(itemId: nestedItemId,
                           onBack: { self.nestedItemId = nil })
                    // 嵌套换片时重建：否则会沿用上一部上溯后的 resolvedId。
                    .id(nestedItemId)
            } else {
                content
            }

            if let works {
                PersonWorksPanel(works: works,
                                 onBack: { self.works = nil },
                                 onOpen: { id in
                                     self.works = nil
                                     self.nestedItemId = id
                                 })
                    .transition(.opacity)
            }
        }
    }

    // MARK: - 背景

    /// 详情页背景：**一张图**，顶部清晰完整、底边长渐变连续淡进页面底色。
    /// 铺图与换图逻辑在 `DetailBackdrop`：背景路径派生自「选中季 backdrop ??
    /// 剧级现状」，路径变化时旧图保持到新图就绪再整层交叉淡化（详见那个类型）。
    ///
    /// `height` 由调用方给（约七成视口，见 `imageHeight`）：这张图是**滚动内容
    /// 的一部分**，跟着页面上移，淡出带之后正文坐在干净底色上。
    private func backdrop(height: CGFloat) -> some View {
        DetailBackdrop(path: backgroundPath, title: detail?.title ?? "",
                       height: height, bright: AmbientTint.isBright(ambient))
    }

    /// backdrop 图高：约七成视口——图占屏上半部、画面完整清晰，底边留给
    /// 长渐变淡出；正文紧跟淡出带开始（参考主流客户端详情页的观感）。
    private func imageHeight(viewport: CGFloat) -> CGFloat {
        viewport * 0.7
    }

    // MARK: - 主体

    private func folderCatalogSources(for detail: MediaDetail) -> [SourceConfig]? {
        if let privateId = state.privateScopeId,
           detail.id.hasPrefix(privateId + ":"),
           let source = state.settings.sources.first(where: { $0.id == privateId }) {
            return [source]
        }
        return state.normalSources
    }

    private var content: some View {
        Group {
            if let detail, detail.kind == "folder" {
                // 网盘 / 文件目录不是剧集：直接进文件浏览器，别再画空的选集行。
                // 隐私会话内且目录属于当前会话源时只放行这一个云源，否则只放行非隐私云源。
                CloudFolderBrowser(itemId: detail.id, title: detail.title, onBack: onBack,
                                   catalogSources: folderCatalogSources(for: detail))
            } else {
                detailContent
            }
        }
    }

    private var detailContent: some View {
        GeometryReader { screen in
            ZStack(alignment: .top) {
                // 图滚过去之后露出来的底色：背景色混一小档画面主色——底色
                // 也是氛围色，跟着画面走、每部电影不一样（主色没算出来时
                // 落回纯背景色）。
                AmbientTint.detailPageBase(ambient)
                    .animation(.easeInOut(duration: 0.6), value: ambient)

                PageScroll {
                    // 背景和正文放进同一个滚动内容里：滚动时图跟着上移。
                    ZStack(alignment: .top) {
                        backdrop(height: imageHeight(viewport: screen.size.height))

                        VStack(alignment: .leading, spacing: 0) {
                            // 有图时标题块叠在图下缘 / 淡出带上段（图高六成
                            // 起，约视口四成半）：和参考客户端一样内容跟图走；
                            // 淡出带下半和其余正文坐在干净底色上。没图时让出
                            // 顶部返回按钮那一行。
                            header
                                .padding(.top, hasBackdrop
                                         ? imageHeight(viewport: screen.size.height) * 0.63
                                         : 56)

                            VStack(alignment: .leading, spacing: 30) {
                                if !seasons.isEmpty {
                                    seasonBar
                                }

                                // 季已知但第一页集还没回来：给一行提示，别让中间空一块。
                                if !seasons.isEmpty && episodes.isEmpty {
                                    HStack(spacing: 10) {
                                        ProgressView()
                                            .controlSize(.small)
                                            .tint(Theme.accentInk)
                                        Text("正在读取选集…")
                                            .font(.system(size: 13.5))
                                            .foregroundStyle(Theme.faint)
                                    }
                                    .padding(.vertical, 4)
                                }

                                if !episodes.isEmpty {
                                    episodeBlock
                                }

                                // 同一部片在多个源里都有：详情页列出来，点一下切源（详情页的「资源」）。
                                // 单源也显示：用户要一眼看到这部片在哪个库。
                                if !sources.isEmpty {
                                    sourcesBlock
                                }

                                if !people.isEmpty {
                                    castBlock
                                }

                                linksBlock

                                if let mediaInfo, hasTracks(mediaInfo) {
                                    mediaInfoBlock(mediaInfo)
                                }

                                // 视频存放位置：电影 / 单集给文件路径，剧集 / 季给所在目录。
                                if let location = locationText {
                                    VStack(alignment: .leading, spacing: 11) {
                                        SectionTitle(text: "文件信息")

                                        VStack(alignment: .leading, spacing: 7) {
                                            if showsFileDetails {
                                                if let size = fileSizeText {
                                                    fileInfoRow("文件大小", size)
                                                }
                                                if let added = fileAddedText {
                                                    fileInfoRow("添加日期", added)
                                                }
                                            }
                                            fileInfoRow("位置", location, monospaced: true)
                                        }
                                    }
                                }
                            }
                            .padding(.leading, state.immersiveLeading)
                            .padding(.trailing, 32)
                            .padding(.top, 26)
                            .padding(.bottom, 40)
                        }
                    }
                    .frame(width: screen.size.width, alignment: .topLeading)
                }
            }
        }
        .overlay(alignment: .topLeading) {
            Button(action: onBack) {
                Image(systemName: "chevron.left")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(Color.white.opacity(0.92))
                    .frame(width: 34, height: 34)
                    .background(Color.black.opacity(0.4), in: Circle())
            }
            .buttonStyle(.plain)
            // 胶囊留在左上不挪位，返回钮让到它
            // 右边同一行（收起 144 / 展开 264），和顶栏控件同一套让位口径。
            .padding(.leading, state.contentLeadingTop)
            // top 9 = 胶囊中线 26 − 按钮半径 17：与胶囊同一条中线
            //（旧 top 20 中心 37，差 11px）。
            .padding(.top, 9)
        }
        .task(id: itemId) { await load() }
        .task(id: versionLoadKey) { await loadVersions() }
        .sheet(isPresented: $showingVersionPrefs, onDismiss: {
            versionPrefsRevision &+= 1
        }) {
            VersionPrefsSheet()
                .environmentObject(state)
        }
        .onChange(of: versionPrefsRevision) { _ in
            Task { await loadVersions() }
        }
        // 氛围渐变的取色：详情落地（或换片）后按 backdrop 同源图取主色，
        // 有缓存立即回填、异步补真实色——和首页 Hero 驱动 pageGradient 同一条路。
        .onChange(of: ambientArt) { path in
            AmbientTint.apply(path, to: $ambient)
        }
        // 续播集可能在后面的分页里：集数变多就再试一次定位。
        .onChange(of: episodes.count) { _ in autoJumpToResumeIfNeeded() }
        // 手动点了别的集（集卡单击）：区间高亮回到当前集所在段，
        // 之前点段留下的「手动锁定 / 收起」取消（和 Windows SyncActivePosition 同口径）。
        .onChange(of: selectedEpisodeId) { _ in syncRangeToSelection() }

        // 播放窗关了：服务端已经改了续播点 / 已观看，本地快照是播放前的。
        // 不清就重取，「继续观看」还指着播放前那一集（Windows 的
        // `RefreshAfterPlaybackAsync` 做的是同一件事）。
        // 选中集跟「刚播的那集」走：续播挑选会跳过 ≥99.5% 的集，不跟着刚播
        // 的集，媒体信息会落回更旧的集（调查报告 §3 场景 A 的残留不一致）。
        .onReceive(NotificationCenter.default.publisher(for: .dvPlayerPlaybackClosed)) { note in
            dropCache()
            if let played = note.object as? String,
               episodes.contains(where: { $0.id == played }) {
                if selectedEpisodeId != played { programmaticSelection = played }
                selectedEpisodeId = played
            }
            NSLog("[Detail] 播放关闭 跟随选中=%@ played=%@",
                  selectedEpisodeId ?? "-", (note.object as? String) ?? "-")
            // 播放返回：区间回自动态，跟刚播的那集所在段走（同 Windows 刷新口径）。
            // 这是程序性刷新，用户可接受回自动段；programmaticSelection 只抵消
            // onChange 那次「跟着选中集清锁定」的副作用，不阻止这里主动复位。
            collapsedRangeStart = 0
            selectedRangeStart = 0
            Task { await load() }
        }
        // 自检：`DVPLAYER_DETAIL_PLAY=<秒>` 详情读完后真的点一次「播放」，
        // 播这么久自动关窗，走完「播放 → 回写 → 回详情刷新」再截图。
        .task {
            guard let raw = ProcessInfo.processInfo.environment["DVPLAYER_DETAIL_PLAY"],
                  let seconds = Double(raw), seconds > 0 else { return }
            // 等详情和续播点都到位，否则 playTargetId 还是 nil；集列表也要等：
            // 不然 `DVPLAYER_SELECT_EP` 的选中会落在播放关窗之后，验不了
            // 「关窗后选中跟刚播的那集走」。
            for _ in 0..<120 where detail == nil || episodes.isEmpty {
                try? await Task.sleep(nanoseconds: 250_000_000)
            }
            // 播放按钮跟随选中集：自检也点按钮的同一目标。
            // `DVPLAYER_SELECT_EP` 在集列表到位后 ~250ms 内点集卡，多等一拍
            // 让选中落定再取目标，不然会抢在选中之前按兜底集起播。
            for _ in 0..<40 where selectedEpisodeId == nil {
                try? await Task.sleep(nanoseconds: 250_000_000)
            }
            try? await Task.sleep(nanoseconds: 1_000_000_000)
            let target = pillEpisode?.id ?? playTargetId ?? detail?.id
            guard let target else {
                NSLog("[Detail] play shot skipped: 没有可播条目")
                return
            }
            // 和按钮点击同一套起播参数：跨源合并点只在目标就是续播集时透传。
            let start: Double? = target == playTargetId
                ? mergedStart.map(Double.init) : nil

            NSLog("[Detail] play shot start target=\(target) resume=\(resumeSeconds)")
            play(target, startSeconds: start)

            // 等播放窗真的起来再计时，别把起播那几秒算进去。
            for _ in 0..<80 where PlayerLauncher.shared.current == nil {
                try? await Task.sleep(nanoseconds: 250_000_000)
            }
            try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
            NSLog("[Detail] play shot closing")
            PlayerLauncher.shared.current?.requestClose()
        }
        // 自检：`DVPLAYER_SELECT_EP=<集号>` 详情读完后走集卡单击的同一条路选中
        // 那一集，验证「单击选中 + 高亮 + 媒体信息按选中集重取」。
        .task {
            guard let raw = ProcessInfo.processInfo.environment["DVPLAYER_SELECT_EP"],
                  let number = Int(raw) else { return }
            guard let row = await waitForEpisode(number: number) else { return }
            NSLog("[Detail] select shot E\(number)")
            tapEpisode(row)
            // 等重取的媒体信息落屏再截。
            try? await Task.sleep(nanoseconds: 1_200_000_000)
        }
        // 自检：`DVPLAYER_SELECT_SEQ=<集,集,集>` 间隔 150ms 依次点集卡，验证
        // 快速连选多集时旧响应不会盖掉新选中（最终媒体信息应停在最后一集）。
        .task {
            guard let raw = ProcessInfo.processInfo.environment["DVPLAYER_SELECT_SEQ"] else { return }
            let numbers = raw.split(separator: ",").compactMap { Int($0) }
            for number in numbers {
                guard let row = await waitForEpisode(number: number) else { continue }
                NSLog("[Detail] seq tap E\(number)")
                tapEpisode(row)
                try? await Task.sleep(nanoseconds: 150_000_000)
            }
        }
        // 自检：`DVPLAYER_PICK_SEASON=<季号[,季号...]>` 季列表到位后按季 chip
        // 点击的同一条路依次切季（多个时间隔 150ms），验证切季背景跟随与快速
        // 连点（与 Windows `PickSeasonForShot` 同用途）。
        .task {
            guard let raw = ProcessInfo.processInfo.environment["DVPLAYER_PICK_SEASON"] else { return }
            let numbers = raw.split(separator: ",").compactMap { Int($0) }
            for number in numbers {
                guard let season = await waitForSeason(number: number) else { continue }
                NSLog("[Detail] pick season S\(number)")
                seasonId = season.id
                Task { await loadEpisodes(season.id) }
                try? await Task.sleep(nanoseconds: 150_000_000)
            }
        }
        // 自检：`DVPLAYER_DOUBLE_TAP_EP=<集号>` 模拟双击集卡（双击间隔内点两次），
        // 验证「双击播放选中集」。配 `DVPLAYER_SHOT_PLAYER=1` 截播放窗。
        .task {
            guard let raw = ProcessInfo.processInfo.environment["DVPLAYER_DOUBLE_TAP_EP"],
                  let number = Int(raw) else { return }
            guard let row = await waitForEpisode(number: number) else { return }
            NSLog("[Detail] double-tap shot E\(number)")
            tapEpisode(row)
            try? await Task.sleep(nanoseconds: 120_000_000)
            tapEpisode(row)
        }
        // 自检：`DVPLAYER_RESTART=<集号>` 等集列表就绪后选中那一集，再按
        // 「重头看」（和按钮同一入口 restartSelectedEpisode），验证「点击目标 =
        // 选中集、从 0 起播」。日志应出现 `[Detail] 重头看 target=<该集>` 与
        // `[Play] open … start=0.0`。选中走 selectEpisode（集卡单击的落点），
        // 不走 tapEpisode——两个自检钩子（SELECT_EP / RESTART）同开会在一闪间
        // 点同一集两次，被双击检测当成双击直接起播，污染重头看的起播参数。
        .task {
            guard let raw = ProcessInfo.processInfo.environment["DVPLAYER_RESTART"],
                  let number = Int(raw) else { return }
            guard let row = await waitForEpisode(number: number) else { return }
            NSLog("[Detail] restart shot E\(number)")
            selectEpisode(row.id)
            // 等选中落定再按按钮（和 DVPLAYER_DETAIL_PLAY 同一理由）。
            try? await Task.sleep(nanoseconds: 1_000_000_000)
            restartSelectedEpisode()
        }
        // 自检：`DVPLAYER_PICK_TRACK="subtitle:1"`，等详情读完按卡片点击的同一条路切轨，
        // 验证卡片打勾与顶部按钮联动（合成点击在手动滚动的 ScrollView 里不可靠）。
        .task {
            guard let spec = ProcessInfo.processInfo.environment["DVPLAYER_PICK_TRACK"] else { return }
            try? await Task.sleep(nanoseconds: 6_000_000_000)
            let parts = spec.split(separator: ":")
            guard parts.count == 2, let index = Int(parts[1]) else { return }
            if parts[0] == "subtitle" {
                TrackPrefs.setSubtitle(trackKey, index)
            } else {
                TrackPrefs.setAudio(trackKey, index)
            }
            trackRevision += 1
        }
        .overlay {
            if loading && detail == nil {
                ProgressView().controlSize(.large)
            }
        }
    }

    // MARK: - 顶部信息

    /// 背景路径（单一派生口径）：选中季的横版图 ?? 剧级现状（剧 backdrop ??
    /// 海报兜底）。`backdrop` / `ambientArt` / `hasBackdrop` 都读它：底色与
    /// 背景永远同源；季没有横版图时派生结果就是剧级现状——背景不动，
    /// 底色也不跳。网络首载、缓存命中重进、显式切季、初始季跟随四个入口
    /// 都走这一条派生，不会出现两套口径。
    private var backgroundPath: String? {
        Self.backgroundPath(detail: detail, seasons: seasons, seasonId: seasonId)
    }

    /// 有没有能铺满的大图。没有时 header 直接压在页面底色上，
    /// 白字会看不见——浅色外观下尤其明显（还没读完 / 条目没海报）。
    /// 跟背景同一个派生：季有自己的横版图也算有图。
    private var hasBackdrop: Bool {
        !(backgroundPath ?? "").isEmpty
    }

    /// 氛围渐变的取色源：和 `backdrop` 铺的是同一张图（选中季横版图 ??
    /// 剧级现状），主色也从它取——颜色跟着画面走，和首页 Hero 同一套机制。
    /// 背景不动（派生结果不变）时底色不跳。
    private var ambientArt: String? {
        backgroundPath
    }

    /// 图下缘 / 淡出带上的墨色：亮图深墨、暗图白墨（跟着画面亮度走，和参考
    /// 客户端同一可读性原则）；没有图时跟页面主题墨色。
    private var heroInk: Color {
        guard hasBackdrop else { return Theme.text }
        return AmbientTint.isBright(ambient) ? Color.black.opacity(0.78) : .white
    }
    private var heroMuted: Color {
        guard hasBackdrop else { return Theme.muted }
        return AmbientTint.isBright(ambient) ? Color.black.opacity(0.55)
                                             : Color.white.opacity(0.85)
    }
    private var heroFaint: Color {
        guard hasBackdrop else { return Theme.faint }
        return AmbientTint.isBright(ambient) ? Color.black.opacity(0.42)
                                             : Color.white.opacity(0.72)
    }

    /// 顶部文字块：叠在 backdrop 图下缘 / 淡出带上段（调用点给 top padding），
    /// 和参考客户端一样标题跟图走；其余正文块紧跟其后坐在干净底色上。
    private var header: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(detail?.title ?? "正在读取…")
                .font(.system(size: 34, weight: .semibold))
                .foregroundStyle(heroInk)
                .lineLimit(2)

            if let meta = metaLine, !meta.isEmpty {
                Text(meta)
                    .font(.system(size: 13.5))
                    .foregroundStyle(heroMuted)
            }

            if !chips.isEmpty {
                HStack(spacing: 8) {
                    ForEach(chips, id: \.self) { chip in
                        Chip(text: chip, tint: Theme.chip, ink: heroMuted)
                    }
                }
            }

            // genre 行：点分隔、随 meta 同一档墨色；源没给 genres 就整行不画
            // （不留空行 / 占位）。名字按 genreLabel 映射中文，没收录的原样显示。
            if !genreLine.isEmpty {
                Text(genreLine)
                    .font(.system(size: 13.5))
                    .foregroundStyle(heroMuted)
                    .lineLimit(2)
                    .frame(maxWidth: 780, alignment: .leading)
            }

            if let overview = detail?.overview, !overview.isEmpty {
                Text(overview)
                    .font(.system(size: 13.5))
                    .foregroundStyle(heroFaint)
                    .lineLimit(4)
                    .frame(maxWidth: 780, alignment: .leading)
            }

            actions
                .padding(.top, 4)
        }
        .padding(.leading, state.immersiveLeading)
        .padding(.trailing, 32)
        .padding(.bottom, 26)
    }

    private var actions: some View {
        HStack(spacing: 10) {
            Button {
                guard let detail else { return }
                // 播放按钮跟随选中集（真机反馈）：点击
                // 目标和文案 / 时间后缀同一口径，都取 `pillEpisode`；电影 /
                // 单集没有集列表时退回原口径（续播集 / 条目 id）。
                let target = pillEpisode?.id ?? playTargetId ?? detail.id
                // 跨源续播位置是按续播集合并的：点的就是续播集才透传它；
                // 换选了别的集就交给播放器自己解析那一集的续播位置
                // （和双击集卡起播同语义）。
                let start: Double? = target == playTargetId
                    ? mergedStart.map(Double.init) : nil
                play(target, startSeconds: start)
            } label: {
                // 剧集带上选中集的集号和它自己的续播位置，对齐 Windows 的
                // `播放 第 20 集 01:53`（SeriesPage.UpdatePlayButton）和
                // Android 的播放按钮（集号 + playRecords 位置，都按选中集派生）。
                HStack(spacing: 8) {
                    Image(systemName: "play.fill")
                    Text("播放")
                    if let episode = pillEpisode {
                        Text("第 \(episode.number) 集")
                            .monospacedDigit()
                            .opacity(0.85)
                    }
                    if pillResumeSeconds >= 5 {
                        Text(MediaText.duration(Double(pillResumeSeconds)))
                            .monospacedDigit()
                            .opacity(0.85)
                    }
                }
            }
            .buttonStyle(PrimaryButtonStyle())
            .help(pillResumeSeconds >= 5
                  ? "从 \(MediaText.duration(Double(pillResumeSeconds))) 继续播放"
                  : "播放")

            if versionListRows.count > 1 {
                Button {
                    showingVersionMenu.toggle()
                } label: {
                    Label("版本 \(versionListRows.count)", systemImage: "rectangle.stack")
                        .labelStyle(.titleAndIcon)
                }
                .buttonStyle(SecondaryButtonStyle())
                .help("选择播放版本")
                .popover(isPresented: $showingVersionMenu, arrowEdge: .bottom) {
                    versionMenu
                }
            }

            // 「重头看」只在选中集有续播记录（>= 5 秒，和 pill 显示时间同口径）
            // 时才显示——没看过的集这个按钮点了等于「播放」，纯属噪音。判断依据
            // 和点击目标都跟**选中集**（pillResumeSeconds / pillEpisode），不跟
            // 续播集；电影 / 单集没有集列表时 pillResumeSeconds 即条目自己的
            // 续播位置，口径自然成立。点击：播选中集从 0 起播（Windows 的
            // OnRestartClick 是 PlayAndWaitAsync(_playTargetId, 0)）。
            if pillResumeSeconds >= 5 {
                Button {
                    restartSelectedEpisode()
                } label: {
                    Text("重头看")
                }
                .buttonStyle(SecondaryButtonStyle())
                .help("重头看（上次看到 \(MediaText.duration(Double(pillResumeSeconds))))")
            }

            Button {
                toggleFavorite()
            } label: {
                Label(detail?.isFavorite == true ? "已收藏" : "加入收藏",
                      systemImage: detail?.isFavorite == true ? "heart.fill" : "heart")
                    .labelStyle(.titleAndIcon)
            }
            .buttonStyle(SecondaryButtonStyle())

            Button {
                toggleWatched()
            } label: {
                Label(watchedActive ? "标记为未观看" : "标记为已观看",
                      systemImage: watchedActive ? "checkmark.circle.fill" : "checkmark.circle")
                    .labelStyle(.titleAndIcon)
            }
            .buttonStyle(SecondaryButtonStyle())

            if let info = mediaInfo, info.audios.count > 1 {
                Button {
                    showingAudio.toggle()
                } label: {
                    Label(audioLabel, systemImage: "waveform")
                        .labelStyle(.titleAndIcon)
                }
                .buttonStyle(SecondaryButtonStyle())
                .popover(isPresented: $showingAudio, arrowEdge: .bottom) {
                    TrackMenuView(title: "选择音轨", choices: audioChoices(info))
                }
            }

            if let info = mediaInfo, !info.subtitles.isEmpty {
                Button {
                    showingSubtitle.toggle()
                } label: {
                    Label(subtitleLabel, systemImage: "captions.bubble")
                        .labelStyle(.titleAndIcon)
                }
                .buttonStyle(SecondaryButtonStyle())
                .popover(isPresented: $showingSubtitle, arrowEdge: .bottom) {
                    TrackMenuView(title: "选择字幕", choices: subtitleChoices(info))
                }
            }

            // Trakt 只在包里带了应用凭据时出现：没有凭据的构建不摆一个点了就报错的按钮。
            if TraktSettings.isConfigured {
                Button {
                    showingTrakt.toggle()
                } label: {
                    Label("Trakt", systemImage: "play.tv")
                        .labelStyle(.titleAndIcon)
                }
                .buttonStyle(SecondaryButtonStyle())
                .help("Trakt：评分 / 收藏 / 待看")
                .popover(isPresented: $showingTrakt, arrowEdge: .bottom) {
                    TraktPanel(title: MediaText.clean(detail?.title),
                               year: detailYear,
                               series: detailIsSeries,
                               tmdbId: detail?.tmdbId,
                               imdbId: detail?.imdbId)
                        .environmentObject(state)
                }
            }

            if busy {
                ProgressView().controlSize(.small)
            }
        }
    }

    private var seasonBar: some View {
        HStack(spacing: 8) {
            ForEach(seasons) { season in
                Button {
                    seasonId = season.id
                    Task { await loadEpisodes(season.id) }
                } label: {
                    Text(seasonTitle(season))
                        .font(.system(size: 12.5))
                        .foregroundStyle(season.id == seasonId ? Theme.accentInk : Theme.muted)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(season.id == seasonId ? Theme.accentSoft : Theme.surface,
                                    in: RoundedRectangle(cornerRadius: 9))
                }
                .buttonStyle(.plain)
            }
        }
    }

    // MARK: - 选集

    private var episodeBlock: some View {
        VStack(alignment: .leading, spacing: 11) {
            SectionTitle(text: "选集",
                         trailing: "\(episodeTotal > 0 ? episodeTotal : episodes.count) 集")

            // 集数多时给一排「1-30 / 31-60 …」：点一下滚到那一段。
            if episodeTotal > episodeRangeSize {
                episodeRangeChips
            }

            // 选中一段后，下方铺出这一段里的集数按钮，方便直接点数字选集。
            if !rangeNumbers.isEmpty {
                rangeNumberChips
            }

            HorizontalRow(items: episodes, itemWidth: 314, spacing: 18,
                          jumpID: jumpEpisodeID, jumpToken: jumpToken) { row in
                EpisodeCard(episode: row, active: row.id == selectedEpisodeId) {
                    tapEpisode(row)
                }
            }
        }
    }

    // MARK: - 选中集（单击选中 / 双击播放）

    /// 双击判定窗口：同一集在这个间隔内被点第二次才算双击。
    /// 0.45s 略宽于 macOS 默认双击间隔，保证正常双击都能命中；
    /// 太长会让「快速连点两下想选中」误触发播放。
    private static let doubleClickWindow: TimeInterval = 0.45

    /// 集卡交互：单击 = 选中（高亮 + 媒体信息跟着重取），双击 = 播放该集。
    ///
    /// 第一次点击立即生效——选中不等双击窗口，高亮和取数不拖泥带水；
    /// 已选中的集在系统双击间隔内再点一次才算双击、才起播。
    /// （反过来「等一等再决定单双击」会让每次选中都慢半拍。）
    private func tapEpisode(_ row: EpisodeRow) {
        let now = Date()
        let withinWindow = lastTapEpisodeId == row.id
            && (lastTapAt.map { now.timeIntervalSince($0) } ?? .infinity)
                < Self.doubleClickWindow

        if withinWindow, selectedEpisodeId == row.id {
            // 双击：播这一集。清掉点击记录，三连击也只播一次。
            lastTapEpisodeId = nil
            lastTapAt = nil
            play(row.id, startSeconds: nil)
            return
        }

        lastTapEpisodeId = row.id
        lastTapAt = now
        selectEpisode(row.id)
    }

    /// 选中一集：高亮移过去，媒体信息 / 时长 / 音轨字幕偏好跟着它重取。
    /// 已选中的不重复取。
    private func selectEpisode(_ id: String, syncingRange: Bool = true) {
        guard selectedEpisodeId != id else { return }
        if syncingRange {
            // 用户点了集卡：区间回自动段（高亮跟当前集所在段走）。
            collapsedRangeStart = 0
            selectedRangeStart = 0
        } else {
            // 数字按钮 / 自检脚本等同段内选集：别让 onChange 冲掉区间的手动锁定 / 收起。
            programmaticSelection = id
        }
        selectedEpisodeId = id
        infoVersion &+= 1
        let version = infoVersion
        Task { await loadSelectedMediaInfo(version: version) }
    }

    /// 选中集的媒体信息（轨道清单）重取。世代号 + 选中 id 双闸门：
    /// 快速连选多集时旧请求晚到直接丢掉，不会用旧集的轨道表盖掉新选中集。
    private func loadSelectedMediaInfo(version: Int) async {
        guard let core = state.core,
              let target = selectedEpisodeId,
              target != infoEpisodeId else { return }

        // 一次取全（info + 播放源）：播放按钮的时间后缀跟随选中集，
        // 选中集自己的续播位置也要顺手取回来记进 `resumeCache`。
        let bundle = try? await core.mediaBundle(target)
        guard version == infoVersion, selectedEpisodeId == target else { return }
        infoEpisodeId = target
        mediaInfo = bundle?.info
        if let play = bundle?.play {
            resumeCache[target] = max(0, play.positionSeconds)
        }
        NSLog("[Detail] 选中集 E? 媒体信息 target=\(target) info=\(mediaInfo != nil)")
    }

    /// 选中集的初始口径：续播集（有则）否则第 1 集——和引入「选中集」之前
    /// 媒体信息固定的目标一致，只是从此可被点击切换。选中集不在当前
    /// 集列表里（换季 / 换条目）时按这个口径重挑。
    private func ensureSelectedEpisode() {
        guard !episodes.isEmpty else { return }
        if let current = selectedEpisodeId,
           episodes.contains(where: { $0.id == current }) {
            return
        }
        // 初始选中是程序性写入：别把手动锁定的区间冲掉。
        if let initial = (resumeEpisode ?? episodes.first)?.id,
           initial != selectedEpisodeId {
            programmaticSelection = initial
            selectedEpisodeId = initial
        }
    }

    /// 等集列表到位并找到指定集号的那一集；等不到（自检用）返回 nil。
    private func waitForEpisode(number: Int) async -> EpisodeRow? {
        for _ in 0..<120 {
            if let row = episodes.first(where: { $0.number == number }) { return row }
            try? await Task.sleep(nanoseconds: 250_000_000)
        }
        NSLog("[Detail] shot skipped: 没有 E\(number)")
        return nil
    }

    /// 等季列表到位并找到指定季号的那一季；等不到（自检用）返回 nil。
    private func waitForSeason(number: Int) async -> MediaItem? {
        for _ in 0..<120 {
            if let season = seasons.first(where: { $0.seasonNumber == number }) {
                return season
            }
            try? await Task.sleep(nanoseconds: 250_000_000)
        }
        NSLog("[Detail] shot skipped: 没有季 S\(number)")
        return nil
    }

    // MARK: - 快捷选集

    private var episodeRanges: [(from: Int, to: Int)] {
        guard episodeTotal > episodeRangeSize else { return [] }
        return stride(from: 1, through: episodeTotal, by: episodeRangeSize).map {
            ($0, min($0 + episodeRangeSize - 1, episodeTotal))
        }
    }

    /// 看到一半的那一集（进度 1%..99.5%）：详情页的「续播集」。
    /// 一集看完（≥99.5%）不算，下一集没开始时不会误高亮。
    private var resumeEpisode: EpisodeRow? {
        episodes.first { $0.item.progress > 0.01 && $0.item.progress < 0.995 }
    }

    /// 高亮哪一段：点过的优先，否则跟着续播点所在的那段。
    private var activeRangeStart: Int {
        if selectedRangeStart > 0 { return rangeStart(selectedRangeStart) }
        return rangeStart(resumeEpisode?.number ?? 1)
    }

    private func rangeStart(_ number: Int) -> Int {
        max(1, (max(number, 1) - 1) / episodeRangeSize * episodeRangeSize + 1)
    }

    /// 段按钮铺成自动换行的多行：一行放不下时能点回前面那几段
    /// （横向滚动的行没有箭头，滚不过去就再也点不回来）。
    private var episodeRangeChips: some View {
        FlowChips(items: episodeRanges.map { ("\($0.from)", "\($0.from)-\($0.to)") },
                  active: "\(activeRangeStart)") { id in
            guard let from = Int(id) else { return }
            let to = min(from + episodeRangeSize - 1, max(episodeTotal, from))
            // 收起后再点同一段 = 展开（不跳走、不重置当前集）。
            if collapsedRangeStart > 0 && collapsedRangeStart == from {
                collapsedRangeStart = 0
                selectedRangeStart = from
                return
            }
            // 再点已选中的段：收起数字按钮行；让点击同一段也能切换。
            // 收起时高亮仍停在这段（按点段 / 自动段的口径算），不要跳到续播那一段。
            if collapsedRangeStart == 0 && selectedRangeStart == from {
                collapsedRangeStart = from
                return
            }
            jump(toRange: from, to: to)
        }
    }

    /// 上方当前铺出来的那一段（起点）；0 = 没选段 / 收起中。
    private var activeRangeFrom: Int {
        if collapsedRangeStart > 0 { return 0 }
        if selectedRangeStart > 0 { return rangeStart(selectedRangeStart) }
        return rangeStart(activeEpisodeNumber)
    }

    /// 数字按钮行：和 Windows 同口径，本段内真实存在的集号升序去重。
    /// 默认跟高亮段走（续播 / 当前集落在哪段就铺哪段）；点段后跟点的那段；再点同一段收起。
    private var rangeNumbers: [Int] {
        let from = activeRangeFrom
        guard from > 0 else { return [] }
        let to = from + episodeRangeSize - 1
        let numbers = Set(episodes.map(\.number).filter { $0 >= from && $0 <= to })
        // 首屏只拿了一页时本段还没拉到：不凭空造号（服务器可能缺集 / total 不准），
        // 只铺真正加载到的集号（和 Windows 同口径）；补页到了会自动铺出来。
        return numbers.sorted()
    }

    /// 程序性改 selectedEpisodeId（播放关窗刷新）时，跳过一次
    /// 「跟着选中集回自动段」：不是用户在区间行里的操作，不能冲掉手动锁定或收起。
    /// 记下这次程序性改成的 id：只有 onChange 真收到同一个 id 才拿来抵消，
    /// 用户的单击先到就按用户操作处理（不会误吞下一次点击）。
    @State private var programmaticSelection: String?

    /// 选中集变化（点集卡）：区间高亮回到当前集所在段，
    /// 之前点段留下的「手动锁定 / 收起」取消（和 Windows SyncActivePosition 同口径）。
    /// 初始选中 / 播放返回 / 数字按钮这些程序性写入已用 programmaticSelection 抵消。
    private func syncRangeToSelection() {
        if let pending = programmaticSelection, pending == selectedEpisodeId {
            programmaticSelection = nil
            return
        }
        programmaticSelection = nil
        collapsedRangeStart = 0
        selectedRangeStart = 0
    }

    /// 当前高亮的集号：滚动 / 单击选中的集；还没选时跟续播集。
    private var activeEpisodeNumber: Int {
        if let id = selectedEpisodeId, let row = episodes.first(where: { $0.id == id }) {
            return row.number
        }
        return resumeEpisode?.number ?? 1
    }

    private func isRangeNumberActive(_ number: Int) -> Bool {
        number == activeEpisodeNumber
    }

    private var rangeNumberChips: some View {
        FlowLayout(spacing: 8) {
            ForEach(rangeNumbers, id: \.self) { number in
                Button {
                    jumpToEpisodeNumber(number)
                } label: {
                    Text("\(number)")
                        .font(.system(size: 12.5, weight: .semibold))
                        .foregroundStyle(rangeNumberForeground(number))
                        .frame(minWidth: 46)
                        .padding(.vertical, 8)
                        .background(rangeNumberBackground(number),
                                    in: RoundedRectangle(cornerRadius: 9))
                }
                .buttonStyle(.plain)
                .onHover { hovering in
                    if hovering {
                        hoveredRangeNumber = number
                    } else if hoveredRangeNumber == number {
                        hoveredRangeNumber = nil
                    }
                }
            }
        }
    }

    private func rangeNumberForeground(_ number: Int) -> Color {
        if number == activeEpisodeNumber { return Theme.accentInk }
        return hoveredRangeNumber == number ? Theme.text : Theme.muted
    }

    private func rangeNumberBackground(_ number: Int) -> Color {
        if number == activeEpisodeNumber { return Theme.accentSoft }
        return hoveredRangeNumber == number ? Theme.surfaceHover : Theme.surface
    }

    /// 点数字按钮：选中这一集并把它滚出来，区间保持当前段不变。
    private func jumpToEpisodeNumber(_ number: Int) {
        lastRequestedEpisodeNumber = number
        let from = rangeStart(number)
        let to = min(from + episodeRangeSize - 1, max(episodeTotal, number))
        // 把数字按钮和集卡选中也一起切到这一集（高亮 / 播放按钮 / 媒体信息跟着走）；
        // 当前集仍在同一段里，区间高亮不变。
        if let row = episodes.first(where: { $0.number == number }) {
            // 当前集在同一段里：保留区间状态（含收起），滚动完不重新展开数字行。
            selectEpisode(row.id, syncingRange: false)
        }
        Task {
            if !episodes.contains(where: { $0.number == number }) {
                await ensureEpisodes(through: to)
            }
            try? await Task.sleep(nanoseconds: 120_000_000)
            // 快速连点时只有最后一次点击能滚：旧任务晚到不抢 jumpToken。
            guard number == lastRequestedEpisodeNumber else { return }
            guard let target = episodes.first(where: { $0.number == number })
                    ?? episodes.first(where: { $0.number >= from && $0.number <= to }) else { return }
            NSLog("[Detail] range number jump E%d -> E%d", number, target.number)
            jumpEpisodeID = target.id
            jumpToken += 1
        }
    }

    /// 点某一段：先把这一段拉出来，再让选集行滚到这段的第 1 集。
    private func jump(toRange from: Int, to: Int) {
        lastRequestedEpisodeNumber = 0
        collapsedRangeStart = 0
        selectedRangeStart = from
        let need = min(to, episodeTotal)

        Task {
            if episodes.count < need {
                await ensureEpisodes(through: need)
            }

            // 等一帧让新卡片进视图，ScrollViewReader 才找得到目标 id。
            try? await Task.sleep(nanoseconds: 120_000_000)
            guard let target = episodes.first(where: { $0.number >= from && $0.number <= to })
                    ?? episodes.first(where: { $0.number >= from }) else { return }
            NSLog("[Detail] range jump %d-%d -> E%d", from, to, target.number)
            jumpEpisodeID = target.id
            jumpToken += 1
        }
    }

    /// 跳段：等后台补页让开，缺的从当前页往后拉到至少 need 集。
    private func ensureEpisodes(through need: Int) async {
        guard state.core != nil, let season = seasonId else { return }

        var waited = 0
        while filling && waited < 150 {
            try? await Task.sleep(nanoseconds: 100_000_000)
            waited += 1
        }

        if episodes.count >= need || filling {
            return
        }

        filling = true
        await fetchEpisodes(season: season, through: need, from: nil)
        filling = false
    }

    // MARK: - 版本

    private var currentVersionTarget: String? {
        pillEpisode?.id ?? playTargetId
    }

    private var availableVersionRows: [ItemSource] {
        guard let target = currentVersionTarget, versionTargetId == target else { return [] }
        let rows = versionRows.isEmpty ? (versionTargetId.flatMap { versionCache[$0] } ?? []) : versionRows
        return filterPrivateVersions(rows, detailId: target).filter(\.available)
    }

    private var versionListRows: [ItemSource] {
        guard let target = currentVersionTarget, versionTargetId == target else { return [] }
        let rows = versionRows.isEmpty
            ? (versionTargetId.flatMap { versionCache[$0] } ?? [])
            : versionRows
        return filterPrivateVersions(rows, detailId: target)
    }

    private var versionLoadKey: String {
        "\(currentVersionTarget ?? "")|\(loadVersion)|\(versionPrefsRevision)"
    }

    private func versionScope(for target: String) -> String {
        let tile = episodes.first { $0.id == target }
        let isEpisodeTarget = tile != nil || detail?.kind.lowercased() == "episode"
        let season = isEpisodeTarget
            ? (tile?.item.seasonNumber ?? detail?.seasonNumber ?? currentSeasonNumber)
            : nil
        let episode = isEpisodeTarget
            ? (tile?.number ?? tile?.item.episodeNumber ?? detail?.episodeNumber)
            : nil
        return VersionPrefs.scope(kind: detail?.kind, tmdbId: detail?.tmdbId,
                                  imdbId: detail?.imdbId, title: detail?.title,
                                  year: detailYear, season: season, episode: episode)
    }

    private func versionLabel(_ row: ItemSource) -> String {
        if let label = row.label?.trimmingCharacters(in: .whitespaces), !label.isEmpty {
            return label
        }
        if let resolution = readableResolution(row.resolution) { return resolution }
        return row.sourceName
    }

    private var versionMenu: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("选择版本")
                .font(.system(size: Tokens.caption, weight: .semibold))
                .foregroundStyle(Theme.faint)
            ForEach(versionRows) { row in
                let current = row.itemId == (currentVersionTarget ?? "")
                let picked = pickedVersion?.itemId == row.itemId
                Button {
                    chooseVersion(row)
                } label: {
                    HStack(spacing: 8) {
                        Image(systemName: !row.available ? "slash.circle"
                              : ((picked || (!picked && pickedVersion == nil && current))
                                 ? "checkmark.circle.fill" : "circle"))
                            .font(.system(size: 12))
                            .foregroundStyle(row.available ? Theme.accentInk : Theme.faint)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(row.sourceName)
                                .font(.system(size: Tokens.caption, weight: .semibold))
                                .foregroundStyle(row.available ? Theme.text : Theme.muted)
                                .lineLimit(1)
                            let label = versionLabel(row)
                            if !label.isEmpty && label != row.sourceName {
                                Text(label)
                                    .font(.system(size: 11.5))
                                    .foregroundStyle(Theme.faint)
                                    .lineLimit(2)
                            }
                            if row.available && row.progress > 0.01 {
                                Text("看过 \(Int(row.progress * 100))%")
                                    .font(.system(size: 11))
                                    .foregroundStyle(Theme.faint)
                            }
                        }
                        Spacer(minLength: 0)
                    }
                    .padding(.horizontal, 8)
                    .padding(.vertical, 6)
                    .frame(width: 250, alignment: .leading)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .disabled(!row.available)
            }
            Divider()
            Button("版本偏好…") {
                showingVersionMenu = false
                showingVersionPrefs = true
            }
            .buttonStyle(.plain)
            .font(.system(size: Tokens.caption))
            .foregroundStyle(Theme.accentInk)
        }
        .padding(10)
    }

    private func chooseVersion(_ row: ItemSource) {
        guard row.available else { return }
        let scope = versionScope(for: currentVersionTarget ?? "")
        if row.itemId == versionTargetId {
            pickedVersion = nil
            versionPickedExplicitly = false
        } else {
            pickedVersion = row
            versionPickedExplicitly = true
            VersionPrefs.remember(scope, row: row)
        }
        showingVersionMenu = false
        let pendingTarget = pendingPlayTarget
        let pendingStart = pendingPlayStart
        pendingPlayTarget = nil
        pendingPlayStart = nil
        if let pendingTarget {
            if pickedVersion == nil {
                play(pendingTarget, startSeconds: pendingStart, bypassAsk: true)
            } else if let picked = pickedVersion {
                play(picked.itemId, startSeconds: nil, bypassAsk: true)
            }
        }
    }

    /// 常规版本 / 资源过滤：排除隐私源行；只有当前隐私会话与详情自身源前缀一致时
    /// 才保留该隐私源自己的行（其它隐私源仍排除）。
    private func filterPrivateVersions(_ rows: [ItemSource], detailId: String) -> [ItemSource] {
        PrivacyFilterRules.filterVersionRows(
            rows,
            privateSourceIds: state.privateSourceIdSet,
            allowedPrivateSourceId: state.privateScopeId,
            detailItemId: detailId)
    }

    private func applyVersionRows(_ target: String, _ rows: [ItemSource]) {
        let rows = filterPrivateVersions(rows, detailId: target)
        if versionTargetId != target {
            versionTargetId = target
            pickedVersion = nil
            versionPickedExplicitly = false
        }
        if let picked = pickedVersion {
            let kept = rows.first { $0.itemId == picked.itemId && $0.available }
            pickedVersion = kept?.itemId == target ? nil : kept
            if kept == nil {
                pickedVersion = nil
                versionPickedExplicitly = false
            }
        }
        if pickedVersion == nil {
            let scope = versionScope(for: target)
            let pick = VersionPrefs.resolve(
                rows: rows, scope: scope, currentItemId: target,
                resumeItemId: resumeEpisode?.id)
            pickedVersion = pick.row.itemId == target ? nil : pick.row
        }
        versionRows = rows
    }

    /// 离线缓存补行：仅服务端源，本次运行实际发现过的版本在断网时保留
    ///（置为不可用、不预取直链），云盘条目不在这里缓存。
    private func augmentOffline(_ rows: [ItemSource], detail: MediaDetail) -> [ItemSource] {
        let year = detail.releaseDate.flatMap { $0.count >= 4 ? String($0.prefix(4)) : nil }
        var out = rows
        for connection in state.connections where VersionCache.shared.knownSource(connection.id) {
            if connection.ok {
                VersionCache.shared.remember(
                    sourceId: connection.id, tmdbId: detail.tmdbId,
                    imdbId: detail.imdbId, year: year, rows: rows)
            } else if connection.offlineIndex || Self.isNetworkUnavailable(connection.error) {
                guard let cached = VersionCache.shared.offlineRows(
                    sourceId: connection.id, tmdbId: detail.tmdbId,
                    imdbId: detail.imdbId, year: year) else { continue }
                for row in cached where !out.contains(where: { $0.itemId == row.itemId }) {
                    out.append(row)
                }
            }
        }
        return filterPrivateVersions(out, detailId: detail.id)
    }

    private static func isNetworkUnavailable(_ error: String?) -> Bool {
        guard let lower = error?.lowercased() else { return false }
        return lower.contains("timeout") || lower.contains("超时")
            || lower.contains("连接被拒绝") || lower.contains("网络不可用")
            || lower.contains("network_unavailable")
    }

    private func loadVersions() async {
        guard let target = currentVersionTarget, !target.isEmpty, detail != nil else {
            versionTargetId = nil
            versionRows = []
            return
        }
        versionSeq += 1
        let seq = versionSeq
        if versionTargetId != target {
            versionTargetId = target
            pickedVersion = nil
            versionRows = []
        }
        if let cached = versionCache[target] {
            applyVersionRows(target, cached)
            return
        }
        guard let core = state.core else { return }
        // 第一步：轻量当前源版本（不跨源搜索，不取直链）。
        if let quick = try? await core.currentVersions(target), !quick.isEmpty,
           seq == versionSeq, currentVersionTarget == target {
            applyVersionRows(target, quick)
        }
        if state.settings.disableCrossSource {
            let rows = versionRows
            if !rows.isEmpty { versionCache[target] = rows }
            return
        }
        // 第二步：完整跨源版本；离线源用运行期缓存补不可用行。
        if let full = try? await core.itemSources(target, currentOnly: false), !full.isEmpty,
           seq == versionSeq, currentVersionTarget == target {
            let augmented = filterPrivateVersions(
                detail.map { augmentOffline(full, detail: $0) } ?? full, detailId: target)
            versionCache[target] = augmented
            applyVersionRows(target, augmented)
        }
    }

    // MARK: - 资源（同一部片的多个来源）

    private var sourcesBlock: some View {
        VStack(alignment: .leading, spacing: 11) {
            SectionTitle(text: "资源", trailing: "\(sources.count) 个来源")

            HorizontalRow(items: sources, itemWidth: 250, spacing: 14) { source in
                SourceCard(source: source,
                           current: source.itemId == effectiveId,
                           best: source.id == sources.first?.id) {
                    // 当前正在看的那张不做任何事，免得白刷一次详情。
                    guard source.itemId != effectiveId else { return }
                    state.openDetail(source.itemId)
                }
            }
        }
    }

    // MARK: - 演职人员

    private var castBlock: some View {
        VStack(alignment: .leading, spacing: 11) {
            SectionTitle(text: "演职人员", trailing: "\(people.count) 位")

            HorizontalRow(items: people, itemWidth: 112) { person in
                CastCard(person: person) {
                    Task { await openWorks(person) }
                }
            }
        }
    }

    // MARK: - 链接

    private var linksBlock: some View {
        VStack(alignment: .leading, spacing: 11) {
            SectionTitle(text: "链接")

            HStack(spacing: 8) {
                linkButton("豆瓣", action: openDouban)
                // Emby / Jellyfin 刮削时记下的 id 才显示，飞牛这类没有就不摆。
                if let url = tmdbURL {
                    linkButton("TMDB", url: url)
                }
                if let url = imdbURL {
                    linkButton("IMDb", url: url)
                }
            }
        }
    }

    private func linkButton(_ label: String, url: URL? = nil,
                            action: (() -> Void)? = nil) -> some View {
        Button {
            if let url {
                NSWorkspace.shared.open(url)
            } else {
                action?()
            }
        } label: {
            HStack(spacing: 8) {
                Image(systemName: "link")
                    .font(.system(size: 12))
                    .foregroundStyle(Theme.muted)
                Text(label)
                    .font(.system(size: 13.5))
                    .foregroundStyle(Theme.text)
            }
            .padding(.horizontal, 15)
            .padding(.vertical, 8)
            // 和次级按钮一致：半透明，详情页的模糊背景能透上来。
            .background(Theme.surface.opacity(0.55), in: Capsule())
            .overlay(Capsule().stroke(Color.white.opacity(0.10), lineWidth: 1))
        }
        .buttonStyle(.plain)
    }

    private var tmdbURL: URL? {
        guard let id = detail?.tmdbId, !id.isEmpty else { return nil }
        return URL(string: "https://www.themoviedb.org/\(detailIsSeries ? "tv" : "movie")/\(id)")
    }

    private var imdbURL: URL? {
        guard let id = detail?.imdbId, !id.isEmpty else { return nil }
        return URL(string: "https://www.imdb.com/title/\(id)/")
    }

    private func openDouban() {
        let title = MediaText.clean(detail?.title)
        guard title != "(未命名)" else { return }
        var components = URLComponents(string: "https://search.douban.com/movie/subject_search")
        components?.queryItems = [URLQueryItem(name: "search_text", value: title)]
        if let url = components?.url {
            NSWorkspace.shared.open(url)
        }
    }

    // MARK: - 媒体信息

    private func mediaInfoBlock(_ info: MediaInfo) -> some View {
        let cards = trackCards(info)
        return VStack(alignment: .leading, spacing: 11) {
            SectionTitle(text: "媒体信息", trailing: "\(cards.count) 条轨道")

            HorizontalRow(items: cards, itemWidth: 342) { card in
                MediaInfoCard(card: card)
            }
        }
    }

    private func hasTracks(_ info: MediaInfo) -> Bool {
        info.video != nil || !info.audios.isEmpty || !info.subtitles.isEmpty
    }

    private func trackCards(_ info: MediaInfo) -> [TrackCard] {
        var cards: [TrackCard] = []

        if let video = info.video {
            var rows: [(String, String)] = []
            rows.append(("编码", video.codec ?? ""))
            if let width = video.width, let height = video.height, width > 0, height > 0 {
                rows.append(("分辨率", "\(width) x \(height)"))
            } else if let label = video.resolutionLabel {
                rows.append(("分辨率", label))
            }
            if let rate = video.frameRate, rate > 0 {
                rows.append(("帧率", String(format: "%.2f fps", rate)))
            }
            rows.append(("比特率", MediaText.bitRate(video.bitRate) ?? ""))
            rows.append(("动态范围", video.colorRange ?? (video.dolbyVision == true ? "DV" : "")))
            rows.append(("配置", video.profile ?? ""))
            if let level = video.level {
                rows.append(("等级", String(format: "%.1f", level)))
            }
            rows.append(("长宽比", video.aspectRatio ?? ""))
            if let interlaced = video.interlaced {
                rows.append(("交错", interlaced ? "是" : "否"))
            }
            if let depth = video.bitDepth, depth > 0 {
                rows.append(("位深", "\(depth) bit"))
            }
            rows.append(("像素格式", video.pixelFormat ?? ""))

            cards.append(TrackCard(id: "video", icon: "film", title: video.title ?? "视频",
                                   rows: rows, active: true))
        }

        for (index, audio) in info.audios.enumerated() {
            var rows: [(String, String)] = []
            rows.append(("语言", audio.language ?? "--"))
            rows.append(("编码", audio.codec ?? ""))
            rows.append(("配置", audio.profile ?? ""))
            rows.append(("布局", audio.layout ?? ""))
            if let channels = audio.channels, channels > 0 {
                rows.append(("声道", "\(channels) ch"))
            }
            if let sampleRate = audio.sampleRate, sampleRate > 0 {
                rows.append(("采样率", "\(sampleRate) Hz"))
            }
            rows.append(("比特率", MediaText.bitRate(audio.bitRate) ?? ""))
            rows.append(("默认", (audio.isDefault ?? false) ? "是" : "否"))
            if audio.isExternal == true {
                rows.append(("外部", "是"))
            }

            cards.append(TrackCard(id: "audio-\(index)",
                                   icon: "waveform",
                                   title: audio.title ?? "音频 \(index + 1)",
                                   rows: rows,
                                   active: effectiveAudioIndex(info) == index,
                                   onPick: {
                                       TrackPrefs.setAudio(trackKey, index)
                                       trackRevision += 1
                                   }))
        }

        for (index, subtitle) in info.subtitles.enumerated() {
            var rows: [(String, String)] = []
            rows.append(("语言", subtitle.language ?? "--"))
            rows.append(("标题", subtitle.title ?? ""))
            rows.append(("编码", subtitle.codec ?? ""))
            rows.append(("格式", subtitle.format ?? ""))
            rows.append(("图形字幕", subtitle.isBitmap == true ? "是" : "否"))
            rows.append(("外部", subtitle.isExternal == true ? "是" : "否"))
            rows.append(("默认", (subtitle.isDefault ?? false) ? "是" : "否"))

            cards.append(TrackCard(id: "subtitle-\(index)",
                                   icon: "captions.bubble",
                                   title: subtitleName(subtitle, ordinal: index + 1),
                                   rows: rows,
                                   active: effectiveSubtitleIndex(info) == index,
                                   onPick: {
                                       TrackPrefs.setSubtitle(trackKey, index)
                                       trackRevision += 1
                                   }))
        }

        return cards
    }

    // MARK: - 派生文案

    private var playTargetId: String? {
        // 详情里的 playItemId 是「整部剧下一条要看的」；本地源跨季时会指到别的季。
        // 已经选中某一季（episodes 是当前季的行）就以这季为准：
        // 先找看到一半的集，再退回第一集。
        if let resumable = episodes.first(where: {
            $0.item.progress > 0.01 && $0.item.progress < 0.995
        }) {
            return resumable.id
        }

        if let first = episodes.first {
            return first.id
        }

        return detail?.playItemId ?? (detail != nil ? effectiveId : nil)
    }

    /// 媒体信息取数目标：选中集优先。首次进入 / 常规加载时选中集 =
    /// 续播集或第 1 集，和 `playTargetId` 一致；点击换选、或播放结束回
    /// 详情后，它跟着选中集 / 刚播的那集走（续播挑选会跳过已看完的集）。
    private var infoTargetId: String? { selectedEpisodeId ?? playTargetId }

    /// 播放按钮指向的那一集：选中集优先；未选中 / 失效（不在集列表里，
    /// 比如换季 / 换条目的空档）退回续播集 ?: 第 1 集——和
    /// `ensureSelectedEpisode` 同一兜底口径。电影 / 单集没有集列表，
    /// 返回 nil，由调用方退回 `playTargetId`。
    private var pillEpisode: EpisodeRow? {
        if let id = selectedEpisodeId,
           let row = episodes.first(where: { $0.id == id }) {
            return row
        }
        return resumeEpisode ?? episodes.first
    }

    /// 播放按钮的时间后缀（秒）：选中集自己的续播位置——取 bundle 时写进
    /// `resumeCache`，有记录才有值，没有就是 0、不显示时间（和 Windows /
    /// Android 一样按 ≥5 秒才显示）。电影 / 单集没有集列表，退回整体续播位置。
    private var pillResumeSeconds: Int {
        guard !episodes.isEmpty else { return resumeSeconds }
        return pillEpisode.flatMap { resumeCache[$0.id] } ?? 0
    }

    /// 选中集那一行：严格按 selectedEpisodeId 查（换季 / 换条目后旧选中
    /// 自然失效回 nil），不像 `pillEpisode` 兜底续播集——「标记已看」钮态
    /// 只跟用户实际选中的集。电影 / 单集没有集列表，恒 nil。
    private var selectedEpisodeRow: EpisodeRow? {
        guard let id = selectedEpisodeId else { return nil }
        return episodes.first(where: { $0.id == id })
    }

    /// 「标记已看」钮的已看态跟选中集走：有选中集时与选集卡角标同判据
    /// （isWatched 或进度 ≥ 99.5%）；电影 / 单集（无选中集）退回条目级
    /// isWatched。不跟的话改选已看集后卡片有角标、钮却停在未标记态。
    private var watchedActive: Bool {
        Self.watchedButtonActive(selectedEpisode: selectedEpisodeRow,
                                 itemWatched: detail?.isWatched == true)
    }

    /// 当前季的季号：选集面板里补成 `S01E03` 这种。
    private var currentSeasonNumber: Int? {
        let number = seasons.first { $0.id == seasonId }?.seasonNumber
        return (number ?? 0) > 0 ? number : nil
    }

    /// 起播。选集用当前季这行集，和 Windows 的 `BuildPlaylist()` 一致。
    /// 多版本：Ask 模式且无续播时先打开版本菜单；用户选过的版本用它的条目 id。
    private func play(_ target: String, startSeconds: Double?, bypassAsk: Bool = false) {
        let targetVersion = versionTargetId == target
            ? filterPrivateVersions(versionCache[target] ?? versionRows, detailId: target)
            : []
        let available = targetVersion.filter(\.available)
        if !bypassAsk, target == versionTargetId,
           VersionPrefs.mode == .ask,
           !versionPickedExplicitly,
           available.count > 1,
           resumeEpisode?.id != target {
            pendingPlayTarget = target
            pendingPlayStart = startSeconds
            showingVersionMenu = true
            return
        }
        var actual = target
        var actualStart = startSeconds
        if target == versionTargetId, let picked = pickedVersion, picked.available,
           picked.itemId != target {
            actual = picked.itemId
            actualStart = nil
        }
        pendingPlayTarget = nil
        pendingPlayStart = nil
        PlayerLauncher.shared.play(
            itemId: actual,
            startSeconds: actualStart,
            playlist: playerPlaylist,
            seriesTitle: detail.map { MediaText.clean($0.title) },
            seriesYear: detailYear,
            seriesTmdbId: detail?.tmdbId,
            seriesImdbId: detail?.imdbId,
            hintTitle: detail.map { MediaText.clean($0.title) })

        // 补页没完成就起播：播放窗拿到的只是部分列表，记下待补全，
        // 补页结束（fillEpisodes 收尾）时把全量补进去。
        playerPlaylistPending = episodes.count < episodeTotal || episodesHaveMore
    }

    /// 播放窗的选集列表：和 Windows 的 `BuildPlaylist()` 同一口径。
    private var playerPlaylist: [PlayerEpisode] {
        var list = episodes.map { row in
            PlayerEpisode(item: row.item, number: row.number, season: currentSeasonNumber)
        }
        if !list.isEmpty, !episodesHaveMore, list.count >= episodeTotal {
            list[list.count - 1].isContainerEnd = true
            if seasons.isEmpty || seasonId == seasons.last?.id {
                list[list.count - 1].nextItemId = detail?.nextItemId
            }
        }
        return list
    }

    /// 补页收尾后给播放窗补全量选集（与 Windows 同缺口）：
    /// 播放窗开着、且正在播的就是本页起的集（正在播的集在本页集列表里）才补；
    /// 从别处打开的播放窗、或中途切了季，都不动它。定位不用管——PlayerView
    /// 的 onAppear / onChange 会在列表变化时自己滚到当前集。
    private func refreshPlayerPlaylistIfPending() {
        guard playerPlaylistPending else { return }
        guard let session = PlayerLauncher.shared.current,
              !episodes.isEmpty,
              episodes.contains(where: { $0.id == session.itemId }) else { return }

        playerPlaylistPending = false
        let list = playerPlaylist
        session.setPlaylist(list, seriesTitle: detail.map { MediaText.clean($0.title) })
        NSLog("[Detail] 补页完成，播放窗选集已补全 n=%d", list.count)
    }

    /// 「重头看」：播按钮指向的那一集从 0 起播。Windows 的 OnRestartClick 是
    /// `PlayAndWaitAsync(_playTargetId, 0)`，_playTargetId 即选中集——mac 同口径：
    /// 选中集（pillEpisode）优先、兜底续播集 ?: 第 1 集；电影 / 单集没有集列表
    /// 时退回 `playTargetId` / 条目 id。按钮和自检钩子走这一个入口。
    private func restartSelectedEpisode() {
        guard let detail else { return }
        let target = pillEpisode?.id ?? playTargetId ?? detail.id
        NSLog("[Detail] 重头看 target=\(target)")
        play(target, startSeconds: 0)
    }

    private var metaLine: String? {
        guard let detail else { return nil }
        var parts: [String] = []
        if let year = detail.releaseDate?.prefix(4) { parts.append(String(year)) }
        // 时长跟选中集走：children 里每集自带 runtimeSeconds，和播放器同一口径；
        // 选中集没给（个别源缺）再退回系列级值。
        let runtime = displayRuntimeSeconds ?? detail.runtimeSeconds
        if let runtime = MediaText.runtime(runtime) { parts.append(runtime) }
        if let status = detail.status, !status.isEmpty { parts.append(status) }
        if let rating = detail.rating, rating > 0 {
            parts.append(String(format: "%.1f 分", rating))
        }
        return parts.joined(separator: " · ")
    }

    /// 详情页时长口径：优先选中 / 目标集自己的 `runtimeSeconds`（每集实际时长，
    /// 飞牛短剧 TMDB 45 分钟、实际 24 分钟这类分叉在这里消掉）；
    /// 电影 / 单集这类没有选集列表的，退回条目级。
    private var displayRuntimeSeconds: Int? {
        guard let target = infoTargetId,
              let runtime = episodes.first(where: { $0.id == target })?
                  .item.runtimeSeconds,
              runtime > 0 else { return nil }
        return runtime
    }

    /// 视频存放位置：电影 / 单集给文件路径，剧集 / 季给所在目录。
    // MARK: - 文件信息

    /// 电影 / 单集才显示大小和添加日期：剧集 / 季的「位置」是目录，
    /// 拿其中某一集的大小当整部剧会误导。
    private var showsFileDetails: Bool {
        ["movie", "video", "episode"].contains((detail?.kind ?? "").lowercased())
    }

    private var fileSizeText: String? {
        guard let bytes = mediaInfo?.sizeBytes, bytes > 0 else { return nil }
        let units = ["B", "KB", "MB", "GB", "TB"]
        var value = Double(bytes)
        var unit = 0
        while value >= 1024, unit < units.count - 1 {
            value /= 1024
            unit += 1
        }
        return String(format: unit == 0 ? "%.0f %@" : "%.1f %@", value, units[unit])
    }

    private var fileAddedText: String? {
        guard let seconds = mediaInfo?.addedAt, seconds > 0 else { return nil }
        return Self.fileDateFormatter.string(
            from: Date(timeIntervalSince1970: TimeInterval(seconds)))
    }

    private static let fileDateFormatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "yyyy-MM-dd"
        return formatter
    }()

    private func fileInfoRow(_ label: String, _ value: String,
                             monospaced: Bool = false) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Text(label)
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.faint)
                .frame(width: 56, alignment: .leading)

            Text(value)
                .font(.system(size: 12.5, design: monospaced ? .monospaced : .default))
                .foregroundStyle(Theme.muted)
                .lineLimit(monospaced ? 3 : 1)
                .truncationMode(.middle)
                .textSelection(.enabled)
        }
    }

    private var locationText: String? {
        guard let raw = mediaInfo?.path?.trimmingCharacters(in: .whitespacesAndNewlines),
              !raw.isEmpty else { return nil }

        let kind = (detail?.kind ?? "").lowercased()
        if ["movie", "video", "episode"].contains(kind) {
            return raw
        }

        let directory = (raw as NSString).deletingLastPathComponent
        return directory.isEmpty || directory == raw ? raw : directory
    }

    private var chips: [String] {
        guard let detail else { return [] }
        var parts: [String] = [MediaText.kindLabel(detail.kind)]
        if let resolution = readableResolution(detail.resolution) { parts.append(resolution) }
        if let audio = detail.audioType, !audio.isEmpty { parts.append(audio) }
        if let range = detail.colorRange, !range.isEmpty { parts.append(range) }
        if let episodes = detail.localEpisodeCount ?? detail.episodeCount, episodes > 0 {
            parts.append("\(episodes) 集")
        }
        return parts
    }

    /// genre 行：点分隔、TMDB 英文名映射中文（`genreLabel`，与手机 / Windows 同一张表）；
    /// 源没给 genres 就返回空串，header 里整行不画（不留空行 / 占位）。
    private var genreLine: String {
        guard let genres = detail?.genres, !genres.isEmpty else { return "" }
        return genres.map(genreLabel).joined(separator: " · ")
    }

    /// TMDB 英文风格名 → 中文；没收录的原样显示。
    private func genreLabel(_ title: String) -> String {
        switch title {
        case "Action": return "动作"
        case "Adventure": return "冒险"
        case "Animation": return "动画"
        case "Comedy": return "喜剧"
        case "Crime": return "犯罪"
        case "Documentary": return "纪录"
        case "Drama": return "剧情"
        case "Family": return "家庭"
        case "Fantasy": return "奇幻"
        case "History": return "历史"
        case "Horror": return "恐怖"
        case "Music": return "音乐"
        case "Mystery": return "悬疑"
        case "Romance": return "爱情"
        case "Science Fiction": return "科幻"
        case "TV Movie": return "电视电影"
        case "Thriller": return "惊悚"
        case "War": return "战争"
        case "War & Politics": return "战争与政治"
        case "Western": return "西部"
        case "Action & Adventure": return "动作冒险"
        case "Sci-Fi & Fantasy": return "科幻奇幻"
        case "Kids": return "儿童"
        case "News": return "新闻"
        case "Reality": return "真人秀"
        case "Soap": return "肥皂剧"
        case "Talk": return "脱口秀"
        case "Sports": return "体育"
        case "Finance": return "财经"
        case "Education": return "教育"
        case "Lifestyle": return "生活"
        case "Local": return "本地"
        case "Others": return "其他"
        default: return title
        }
    }

    private func seasonTitle(_ season: MediaItem) -> String {
        if let number = season.seasonNumber, number > 0 {
            return "第 \(number) 季"
        }
        return MediaText.clean(season.title)
    }

    // MARK: - 音轨 / 字幕

    /// 音轨 / 字幕偏好跟选中集走：详情页里选的轨按这个 key 存（TrackPrefs
    /// 按条目 id 存），双击播的就是这一集，播放器用同一 key 套用，
    /// 不会出现「按续播集的轨道表下标套到别的集上」。
    private var trackKey: String { infoTargetId ?? effectiveId }

    /// 没选过就用服务器给的默认轨。
    private func effectiveAudioIndex(_ info: MediaInfo) -> Int {
        if let saved = TrackPrefs.audio(trackKey), info.audios.indices.contains(saved) {
            return saved
        }
        return max(0, info.audios.firstIndex(where: { $0.isDefault == true }) ?? 0)
    }

    /// 没选过就先挑简体中文、再任意中文，其次服务器默认轨；都没有就当关闭。
    private func effectiveSubtitleIndex(_ info: MediaInfo) -> Int {
        if let saved = TrackPrefs.subtitle(trackKey) { return saved }

        let simplified = info.subtitles.firstIndex(where: {
            TrackPrefs.isSimplified($0.language, $0.title)
        })

        let chinese = info.subtitles.firstIndex(where: {
            TrackPrefs.isChinese($0.language, $0.title)
        })

        if let index = simplified ?? chinese {
            return index
        }

        return info.subtitles.firstIndex(where: { $0.isDefault == true }) ?? TrackPrefs.subtitleOff
    }

    /// 字幕按钮 / 卡片里的名字：`语言 · 标题`，别露出容器标签。
    private func subtitleName(_ subtitle: SubtitleInfo, ordinal: Int = 0) -> String {
        TrackPrefs.subtitleLabel(language: subtitle.language,
                                 title: subtitle.title,
                                 ordinal: ordinal)
    }

    private var audioLabel: String {
        _ = trackRevision
        guard let info = mediaInfo, info.audios.count > 1 else { return "音轨" }
        let index = effectiveAudioIndex(info)
        guard info.audios.indices.contains(index) else { return "音轨" }
        let audio = info.audios[index]
        return "音轨：" + (audio.language ?? audio.title ?? audio.codec ?? "默认")
    }

    private var subtitleLabel: String {
        _ = trackRevision
        guard let info = mediaInfo, !info.subtitles.isEmpty else { return "字幕" }
        let index = effectiveSubtitleIndex(info)
        if index == TrackPrefs.subtitleOff { return "字幕：关" }
        guard info.subtitles.indices.contains(index) else { return "字幕" }
        return "字幕：" + subtitleName(info.subtitles[index])
    }

    private func audioChoices(_ info: MediaInfo) -> [TrackChoice] {
        let current = effectiveAudioIndex(info)
        return info.audios.enumerated().map { index, audio in
            var parts: [String] = []
            if let language = audio.language, !language.isEmpty { parts.append(language) }
            if let codec = audio.codec, !codec.isEmpty { parts.append(codec) }
            if let profile = audio.profile, !profile.isEmpty { parts.append(profile) }
            if let layout = audio.layout, !layout.isEmpty { parts.append(layout) }
            if let channels = audio.channels, channels > 0 { parts.append("\(channels) 声道") }
            if let rate = audio.sampleRate, rate > 0 { parts.append("\(rate) Hz") }
            if let bitRate = MediaText.bitRate(audio.bitRate) { parts.append(bitRate) }

            return TrackChoice(id: index,
                               label: audio.title ?? audio.language ?? audio.codec ?? "音轨 \(index + 1)",
                               detail: parts.joined(separator: " · "),
                               selected: index == current) {
                TrackPrefs.setAudio(trackKey, index)
                trackRevision += 1
                showingAudio = false
            }
        }
    }

    private func subtitleChoices(_ info: MediaInfo) -> [TrackChoice] {
        let current = effectiveSubtitleIndex(info)

        var choices: [TrackChoice] = [
            TrackChoice(id: TrackPrefs.subtitleOff,
                        label: "关闭字幕",
                        detail: "",
                        selected: current == TrackPrefs.subtitleOff) {
                TrackPrefs.setSubtitle(trackKey, TrackPrefs.subtitleOff)
                trackRevision += 1
                showingSubtitle = false
            },
        ]

        // 「语言 · 标题」，编码 / 容器标签不进菜单；重名的追加序号。
        let labels = TrackPrefs.subtitleLabels(info.subtitles.map { subtitle in
            (language: subtitle.language, title: subtitle.title)
        })

        choices.append(contentsOf: info.subtitles.enumerated().map { index, subtitle in
            // 编码 / 格式属性属于媒体信息卡，菜单里只保留「图形 / 外挂」提示。
            var parts: [String] = []
            if subtitle.isBitmap == true { parts.append("图形") }
            if subtitle.isExternal == true { parts.append("外挂") }

            return TrackChoice(id: index,
                               label: labels[index],
                               detail: parts.joined(separator: " · "),
                               selected: index == current) {
                TrackPrefs.setSubtitle(trackKey, index)
                trackRevision += 1
                showingSubtitle = false
            }
        })

        return choices
    }

    // MARK: - 数据

    /// 详情页条目的年份：Trakt 搜索用来避免重拍版挂错。
    private var detailYear: Int? {
        guard let date = detail?.releaseDate, date.count >= 4 else { return nil }
        return Int(date.prefix(4))
    }

    private var detailIsSeries: Bool {
        guard let kind = detail?.kind.lowercased() else { return false }
        return ["series", "tv", "season", "episode"].contains(kind)
    }

    private func toggleFavorite() {
        guard let core = state.core, let detail else { return }
        let target = !(detail.isFavorite ?? false)
        busy = true
        Task {
            do {
                try await core.setFavorite(effectiveId, favorite: target)
                self.detail = try? await core.detail(effectiveId)
                dropCache()
                await state.refreshFavorites()
                state.showToast(target ? "已加入收藏" : "已取消收藏")
            } catch {
                state.showToast("操作失败：\(error.localizedDescription)")
            }
            busy = false
        }
    }

    private func toggleWatched() {
        guard let core = state.core, let detail else { return }
        // 目标跟选中集走：有选中集就标记 / 取消那一集（和按钮态、选集卡
        // 角标同一对象）；电影 / 单集没有选中集才标条目本身。
        let row = selectedEpisodeRow
        let targetId = row?.id ?? effectiveId
        let next = !Self.watchedButtonActive(selectedEpisode: row,
                                             itemWatched: detail.isWatched ?? false)
        busy = true
        Task {
            do {
                try await core.setWatched(targetId, watched: next)
                self.detail = try? await core.detail(effectiveId)
                // 有选中集时把集列表里那一集的已看态翻过来（角标和钮一起跟，
                // 与 EpisodeCard 同判据）；取消时进度也归零——核心的取消已看
                // 就是进度归零，留着旧值会让角标因进度 ≥ 99.5% 一直亮着。
                if let row, let index = episodes.firstIndex(where: { $0.id == row.id }) {
                    var item = episodes[index].item
                    item.isWatched = next
                    item.progress = next ? 1 : 0
                    episodes[index] = EpisodeRow(item: item, number: episodes[index].number)
                }
                dropCache()
                await state.refreshRecords()
                // 标记已看后源卡口径要跟上（与 Android 两端 onSuccess
                // 重取同口径）：core 的 itemSources 按 is_watched 兜底成看完，
                // 但本页 sources 是进页时的快照，不重取资源卡会停在旧进度、
                // 和动作行按钮打架。失败留旧列表——loadSources 的 `?? []`
                // 失败时会把分栏清空，不能直接复用。
                let version = loadVersion
                let sourcesTarget = effectiveId
                if let loaded = try? await core.itemSources(sourcesTarget),
                   version == loadVersion, sourcesTarget == effectiveId {
                    sources = filterPrivateVersions(loaded, detailId: effectiveId)
                    await loadCrossSourceEpisodeProgress(version: version)
                }
                state.showToast(next ? "已标记为看过" : "已标记为未看")
            } catch {
                state.showToast("操作失败：\(error.localizedDescription)")
            }
            busy = false
        }
    }

    private func openWorks(_ person: Person) async {
        guard let core = state.core else { return }
        let items = (try? await core.personWorks(person.id)) ?? []
        guard !items.isEmpty else {
            state.showToast("没有找到 \(person.name) 的作品")
            return
        }
        withAnimation(.easeOut(duration: 0.16)) {
            works = PersonWorks(id: person.id, name: person.name,
                                role: person.role ?? person.job, items: items)
        }
    }

    /// 选集分页：飞牛 `/item/list` 的耗时基本随 `page_size` 线性涨，
    /// 一次要 300 集得等 1.7s。先拿一页把首屏铺出来，剩下的后台补。
    private let episodePageSize = 80

    /// 当前季服务器说的总集数（首屏可能只有一页）。
    @State private var episodeTotal = 0
    /// 还有下一页可补（核心 hasMore；自定义源可能没有真实 total）。
    @State private var episodesHaveMore = false
    /// 自定义源分集续页的不透明游标：普通源为 nil，走数字分页。
    @State private var episodesNextCursor: String?

    /// 快捷选集：一段多少集（「1-30」「31-60」），以及当前高亮段的起点。
    private let episodeRangeSize = 30
    @State private var selectedRangeStart = 0

    /// 再点一次已选中的段把数字行收起来了（>0 = 收起的那段起点）：
    /// 别让滚动 / 重建又自动把它铺回来（和 Windows 的 _rangeCollapsed 同口径）。
    @State private var collapsedRangeStart = 0

    /// 让 HorizontalRow 滚到某一集：换 token 触发，id 是目标卡。
    @State private var jumpEpisodeID: String?
    @State private var jumpToken = 0

    /// 后台补页正在跑：跳段时先等它，别两边各拉一遍同一页。
    @State private var filling = false

    /// 补页期间又来了新的请求（切季 / 跳段）：等这一趟结束再跑。
    @State private var fillPending: (season: String, page: Int)?

    /// 截图巡检：DVPLAYER_RANGE=31 就自动点一次这一段。
    @State private var rangeShotDone = false

    /// 截图巡检：DVPLAYER_RANGE_NUMBER=203 先点段再点数字按钮。
    @State private var rangeNumberShotDone = false

    /// 最近一次点数字按钮的集号（0 = 非数字按钮跳转）：120ms 延迟后的旧任务靠它让位。
    @State private var lastRequestedEpisodeNumber = 0

    /// 鼠标悬停的数字按钮（nil = 没悬停）：和 Windows 的 IsMouseOver 对齐。
    @State private var hoveredRangeNumber: Int?

    /// 进来后已经自动滚到续播集：只做一次，别把用户手动滚的位置拽回去。
    @State private var didAutoJumpResume = false

    /// 起播时选集还没补全（只把第一页传给了播放窗）：补页结束后把全量列表
    /// 补进播放窗（与 Windows 同缺口；macOS 的定位 PlayerView
    /// 已用 onAppear / onChange 兜住，这里只补「列表更新」一半）。
    @State private var playerPlaylistPending = false

    /// 详情加载的世代号：`.task(id:)` 取消的是 Swift 任务，
    /// `core.detail` 这类 continuation 不响应取消；旧请求晚到要主动丢掉，
    /// 否则会覆盖新片详情，并用新 id 把旧片写进 `DetailCache`。
    @State private var loadVersion = 0

    private func load() async {
        loadVersion &+= 1
        let version = loadVersion
        let requestedId = effectiveId

        guard let core = state.core else {
            if version == loadVersion {
                loading = false
            }
            return
        }

        // 同一个 DetailPage 实例换 itemId 时（从人员作品 / 嵌套详情跳进来），
        // SwiftUI 会保留 @State。不清的话「选集」还是上一部片的行，
        // playTargetId 会指向旧条目——自检时曾播到另一部片，真实用户也可能
        // 在详情切换的一瞬间点中它。加载新详情前先把旧条目状态丢掉。
        if detail?.id != requestedId {
            detail = nil
            seasons = []
            seasonId = nil
            episodes = []
            episodeTotal = 0
            episodesHaveMore = false
            episodesNextCursor = nil
            people = []
            mediaInfo = nil
            selectedEpisodeId = nil
            infoEpisodeId = nil
            lastTapEpisodeId = nil
            lastTapAt = nil
            sources = []
            versionRows = []
            versionTargetId = nil
            pickedVersion = nil
            versionPickedExplicitly = false
            versionCache = [:]
            pendingPlayTarget = nil
            pendingPlayStart = nil
            showingVersionMenu = false
            resumeSeconds = 0
            ownResumeSeconds = 0
            resumeDuration = 0
            resumeCache = [:]
            mergedStart = nil
            traktProgress = nil
            crossEpisodeProgress = nil
            crossEpisodeProgressKey = ""
            selectedRangeStart = 0
            collapsedRangeStart = 0
            jumpEpisodeID = nil
            jumpToken += 1
            didAutoJumpResume = false
            rangeShotDone = false
            rangeNumberShotDone = false
            playerPlaylistPending = false
        }

        // 同一部片两分钟内回来，直接用上次的结果，不再等 /item/list。
        // 键按入口 id 查：上溯后入口季 id 下也有一份快照（见 cacheKeys），
        // 「继续观看」重进在这里直接命中剧终态，不再走网络 + 上溯。
        let bypassCache = CatalogIDs.isIndexedCloudItem(requestedId)
        if !bypassCache, let cached = DetailCache.shared.get(requestedId) {
            // 缓存里可能是「季」（上溯失败时写下的）：同样要上溯到整部剧。
            if let resolved = await resolveSeries(core, from: cached.detail, requestedId: requestedId) {
                guard version == loadVersion else { return }
                resolvedId = resolved.seriesId
                pendingSeasonId = resolved.seasonId
                await load()
                return
            }

            // 入口要的是另一季：缓存里的集属于别的季，不能用，落到下面重新拉。
            if pendingSeasonId == nil || cached.seasonId == pendingSeasonId {
                detail = cached.detail
                people = cached.people
                seasons = cached.seasons
                seasonId = cached.seasonId
                episodes = cached.episodes
                episodeTotal = max(cached.total, cached.episodes.count)
                episodesHaveMore = cached.hasMore
                episodesNextCursor = cached.nextCursor
                pendingSeasonId = nil
                loading = false

                // 上次可能只补到一半（用户提前离开），接着往下补。
                let next = max(2, cached.episodes.count / episodePageSize + 1)
                if let season = cached.seasonId, cached.hasMore {
                    Task { await fillEpisodes(season, from: next) }
                }

                Task { await loadMediaInfo(version: version) }
                Task { await loadSources(version: version) }
                Task { await loadTraktProgress(version: version) }
                Task { await loadCrossSourceEpisodeProgress(version: version) }
                autoJumpToResumeIfNeeded()
                autoRangeShotIfNeeded()
                autoRangeNumberShotIfNeeded()
                return
            }
        }

        loading = true
        defer {
            if version == loadVersion {
                loading = false
            }
        }

        let loaded: MediaDetail
        do {
            loaded = try await core.detail(requestedId)
            guard version == loadVersion else { return }
        } catch {
            guard version == loadVersion else { return }
            NSLog("[DvPlayer] detail \(requestedId) failed: \(error.localizedDescription)")
            state.showToast("详情读取失败：\(error.localizedDescription)")
            return
        }

        // 「继续观看」的记录只带季 id（飞牛只给 parent_guid），进到的是季详情：
        // 没有季切换条、不跨季合并，和从搜索点进剧集详情对不上。这里上溯到
        // 整部剧，并把这一季作为默认选中项，行为就和搜索进来一致了。
        // 详情先留在局部变量里、上溯定案后才赋 @State：季中间态一旦先上屏，
        // 上溯完成又被剧详情覆盖，底图和整页氛围主色会先后闪换一次。
        // Android DetailScreen（局部变量、onSuccess 一次性赋）与 Windows
        // SeriesPage（先 TryResolveSeriesAsync、后 RenderHeader）都是这个顺序。
        if let resolved = await resolveSeries(core, from: loaded, requestedId: requestedId) {
            guard version == loadVersion else { return }
            resolvedId = resolved.seriesId
            pendingSeasonId = resolved.seasonId
            await load()
            return
        }
        guard version == loadVersion else { return }
        detail = loaded

        // 演职人员对整部剧取，和 Windows 一致。与下面的选集 / 资源并行，
        // 以前串行 await 把演职人员的一轮 RTT 叠在首屏关键路径上。
        let peopleTask = Task { (try? await core.people(requestedId)) ?? [] }

        // 「资源」要跨源再搜一遍，慢一点，别挡首屏。
        Task { await loadSources(version: version) }
        Task { await loadTraktProgress(version: version) }

        guard let kind = detail?.kind.lowercased(),
              ["series", "tv", "season", "folder"].contains(kind) else {
            people = await peopleTask.value
            guard version == loadVersion else { return }
            await loadMediaInfo(version: version)
            await loadCrossSourceEpisodeProgress(version: version)
            guard version == loadVersion else { return }
            saveCache()
            return
        }

        let flat = try? await core.children(requestedId, pageSize: episodePageSize)
        guard version == loadVersion else { return }
        let children = flat?.items ?? []
        if children.first?.isSeason == true {
            seasons = children.sorted { ($0.seasonNumber ?? 0) < ($1.seasonNumber ?? 0) }
            // 从「继续观看」上溯进来：默认停在记录那一季，而不是第一季。
            let preferred = pendingSeasonId.flatMap { want in
                seasons.first { $0.id == want }
            }
            pendingSeasonId = nil
            let first = preferred ?? seasons.first
            seasonId = first?.id
            if let first {
                await loadFirstEpisodes(first.id, version: version)
            }
        } else {
            episodes = makeRows(children)
            episodeTotal = max(flat?.total ?? 0, episodes.count)
            episodesHaveMore = flat?.more ?? false
            episodesNextCursor = flat?.nextCursor

            // 无季的长剧（目录里直接几百集）：第一页之后继续后台补，
            // 以前只显示前 100 集，total 再大也翻不到。
            if episodesHaveMore {
                seasonId = requestedId
                Task { await fillEpisodes(requestedId, from: 2) }
            }
        }

        people = await peopleTask.value
        guard version == loadVersion else { return }
        await loadMediaInfo(version: version)
        await loadCrossSourceEpisodeProgress(version: version)
        guard version == loadVersion else { return }
        saveCache()
        autoJumpToResumeIfNeeded()
        autoRangeShotIfNeeded()
        autoRangeNumberShotIfNeeded()
    }

    /// 「继续观看」的记录只带季 id（飞牛只给 parent_guid），进到的是季详情：
    /// 没有季切换条、不跨季合并，和从搜索点进剧集详情对不上。这里上溯到整部剧。
    /// 返回 `nil` 表示不用上溯（本来就是剧 / 电影，或父级查不到）。
    private func resolveSeries(_ core: Core,
                               from detail: MediaDetail?,
                               requestedId: String) async -> (seriesId: String, seasonId: String?)? {
        guard resolvedId == nil, let detail else { return nil }
        let kind = detail.kind.lowercased()
        guard kind == "season" || kind == "episode" else { return nil }
        guard let parent = detail.parentId, !parent.isEmpty, parent != requestedId else {
            return nil
        }

        // 单集的父级是季，要再上一层才是剧；父级查不到这趟不上溯。
        let parentDetail = try? await core.detail(parent)
        guard let target = Self.seriesResolution(kind: kind, detailId: detail.id,
                                                 parentId: parent, requestedId: requestedId,
                                                 parentKind: parentDetail?.kind,
                                                 parentParentId: parentDetail?.parentId) else {
            return nil
        }
        let parentKind = (parentDetail?.kind ?? "").lowercased()
        if parentKind == "season" {
            NSLog("[Detail] up \(kind) \(parent) -> series \(target.seriesId)")
        } else {
            NSLog("[Detail] up \(kind) -> \(parentKind) \(parent)")
        }
        return target
    }

    /// 上溯目标的纯判定（resolveSeries 的异步部分只负责查父级，判定在这里，可单测）。
    /// 返回 `nil` 表示不用上溯：条目不是季 / 单集、没有父级、父级查不到，
    /// 或父级不在剧集层级里。两种上溯：
    /// - 父级是季（单集记录的常见形态）：再上一层到剧，seasonId = 那一季；
    /// - 父级是 series / tv / folder（季记录的常见形态）：父级就是剧，
    ///   seasonId = 条目自己的季 id（上溯后默认选中原来那一季）。
    static func seriesResolution(kind: String,
                                 detailId: String,
                                 parentId: String?,
                                 requestedId: String,
                                 parentKind: String?,
                                 parentParentId: String?) -> (seriesId: String, seasonId: String?)? {
        let lowerKind = kind.lowercased()
        guard lowerKind == "season" || lowerKind == "episode" else { return nil }
        guard let parent = parentId, !parent.isEmpty, parent != requestedId else { return nil }
        guard let parentKind else { return nil }
        let lowerParentKind = parentKind.lowercased()
        if lowerParentKind == "season" {
            guard let seriesId = parentParentId, !seriesId.isEmpty else { return nil }
            return (seriesId, lowerKind == "episode" ? parent : nil)
        }
        if ["series", "tv", "folder"].contains(lowerParentKind) {
            return (parent, lowerKind == "season" ? detailId : nil)
        }
        return nil
    }

    /// 「标记已看」钮态的纯判定（单测钉在 DetailWatchedSyncTests）：有选中集
    /// 时已看态跟选中集走——与选集卡角标同判据（isWatched == true 或进度
    /// ≥ 99.5%）；没有选中集（电影 / 单集）跟条目级 isWatched。点击目标同
    /// 一条口径：有选中集标那一集，否则标条目本身。
    static func watchedButtonActive(selectedEpisode: EpisodeRow?, itemWatched: Bool) -> Bool {
        guard let row = selectedEpisode else { return itemWatched }
        return row.item.isWatched == true || row.item.progress >= 0.995
    }

    /// 第一页集先渲染，`total` 还有剩就后台补（不挡首屏）。
    private func loadFirstEpisodes(_ season: String, version: Int) async {
        guard let core = state.core else { return }

        let paged = try? await core.children(season, page: 1, pageSize: episodePageSize)
        guard version == loadVersion, seasonId == season else { return }
        episodes = makeRows(paged?.items ?? [])
        episodeTotal = max(paged?.total ?? 0, episodes.count)
        episodesHaveMore = paged?.more ?? false
        episodesNextCursor = paged?.nextCursor

        if episodesHaveMore {
            Task { await fillEpisodes(season, from: 2) }
        }
    }

    /// 后台按页把剩下的集补进来；中途切了季就停。
    /// 同时只跑一趟：又有新请求时先记下，等这趟结束再跑。
    private func fillEpisodes(_ season: String, from page: Int) async {
        guard state.core != nil else { return }

        if filling {
            fillPending = (season, page)
            return
        }

        filling = true
        await fetchEpisodes(season: season, through: nil, from: page)
        filling = false

        // 全量补页结束（短页 / 失败兜底 / 到 total）：起播时选集没补全的话，
        // 把全量列表补进播放窗。中途切了季就不动（播放窗里的列表属于旧季）。
        if seasonId == season {
            refreshPlayerPlaylistIfPending()
        }

        if let pending = fillPending {
            fillPending = nil
            await fillEpisodes(pending.season, from: pending.page)
        }
    }

    /// 拉页的公共实现。`through == nil` 表示把剩下的全补完，
    /// 否则补到至少 need 集。`from` 给定时从这一页开始。
    private func fetchEpisodes(season: String, through need: Int?, from start: Int?) async {
        guard let core = state.core else { return }

        var next = start ?? max(2, episodes.count / episodePageSize + 1)
        var fillGuard = EpisodeFillGuard()
        while seasonId == season {
            if let need, episodes.count >= need {
                return
            }
            guard fillGuard.canFetchPage else { return }

            // 自定义源游标分页：有 nextCursor 就随查询传回，核心优先用游标；
            // 普通源 nextCursor 为 nil，回退数字页码。
            let requestCursor = episodesNextCursor
            let query = ListQuery(cursor: requestCursor)
            guard let paged = try? await core.children(season, page: next,
                                                          pageSize: episodePageSize,
                                                          query: query),
                  !paged.items.isEmpty else { return }
            guard seasonId == season else { return }

            // 分批合并去重（与 Windows _episodeItems / tiles 同口径）：分页不稳时
            // 同一份条目可能跨页重复返回，先按条目 Id 过滤再合并，否则出现重复集卡。
            let fresh = DetailPage.episodesWithoutSeen(paged.items, seenRows: episodes)
            let fillStop = fillGuard.recordPage(newIDs: fresh.count)
            if fillStop == .noProgress {
                // 游标在走但没有任何新条目：停下，别继续拉同一批集。
                episodesHaveMore = false
                episodesNextCursor = nil
                saveCache()
                return
            }
            let rows = makeRows(fresh, used: Set(episodes.map(\.number)))
            episodes.append(contentsOf: rows)
            episodes.sort { $0.number < $1.number }
            episodeTotal = max(episodes.count, max(episodeTotal, paged.total))

            // 游标没有进展（源把下一页游标设成与本次请求相同）：条目照常合并，
            // 之后停止续页，避免死循环重复拉同一页。
            if requestCursor != nil && paged.nextCursor == requestCursor {
                episodesHaveMore = false
                episodesNextCursor = nil
                saveCache()
                return
            }

            episodesHaveMore = paged.more
            episodesNextCursor = paged.nextCursor
            saveCache()

            // 以核心 hasMore 为准（自定义源可能没有总数）；老核心缺字段时
            // 用短页兜底。hasMore=true 时即使 total<=0 也继续翻页。
            if !paged.more || (paged.hasMore == nil && paged.items.count < episodePageSize) {
                return
            }

            if let need, episodes.count >= need {
                return
            }

            if fillStop == .pageCap { return }
            next += 1
        }
    }

    private func loadEpisodes(_ season: String) async {
        let version = loadVersion
        seasonId = season
        episodesNextCursor = nil
        selectedRangeStart = 0
        collapsedRangeStart = 0
        didAutoJumpResume = false
        // 上一季还没跑完的补页请求作废（旧 fill 自己会因为 seasonId 变了退出）。
        fillPending = nil
        await loadFirstEpisodes(season, version: version)
        await loadMediaInfo(version: version)
        await loadCrossSourceEpisodeProgress(version: version)
        guard version == loadVersion, seasonId == season else { return }
        saveCache()
    }

    /// 一进详情就定位到看到一半的那一集：集卡高亮 + 选集行滚过去。
    /// 首屏只拿一页，续播集可能在后面的分页里，所以集数变多时还会再试。
    private func autoJumpToResumeIfNeeded() {
        guard !didAutoJumpResume, let resume = resumeEpisode else { return }
        didAutoJumpResume = true

        Task {
            // 等一帧让新卡片进视图，桥才找得到目标位置。
            try? await Task.sleep(nanoseconds: 200_000_000)
            NSLog("[Detail] auto jump resume E%d", resume.number)
            jumpEpisodeID = resume.id
            jumpToken += 1
        }
    }

    /// 截图巡检：DVPLAYER_RANGE=31 自动点一次「31-60」，用来截跳段后的画面。
    private func autoRangeShotIfNeeded() {
        guard let raw = ProcessInfo.processInfo.environment["DVPLAYER_RANGE"],
              let from = Int(raw), from > 0, !rangeShotDone else { return }

        rangeShotDone = true
        Task {
            try? await Task.sleep(nanoseconds: 900_000_000)
            let to = min(from + episodeRangeSize - 1, max(episodeTotal, from))
            jump(toRange: from, to: to)
        }
    }

    /// 截图巡检：`DVPLAYER_RANGE_NUMBER=203` 先选中 201-210 段，再点数字按钮 203，
    /// 验证数字行铺出、点数字滚到并选中该集。
    private func autoRangeNumberShotIfNeeded() {
        guard let raw = ProcessInfo.processInfo.environment["DVPLAYER_RANGE_NUMBER"],
              let number = Int(raw), number > 0, !rangeNumberShotDone else { return }

        rangeNumberShotDone = true
        Task {
            try? await Task.sleep(nanoseconds: 900_000_000)
            let from = rangeStart(number)
            let to = min(from + episodeRangeSize - 1, max(episodeTotal, from))
            jump(toRange: from, to: to)
            try? await Task.sleep(nanoseconds: 400_000_000)
            jumpToEpisodeNumber(number)
        }
    }

    /// 把当前状态写回缓存；收藏 / 进度这类会主动 drop。
    private func saveCache() {
        // 旧请求晚到、或详情已经换成另一部片：别用当前 id 把旧片写进缓存。
        guard let detail, detail.id == effectiveId else { return }
        // 网盘索引条目（c:/s:/f:）不走内存详情缓存：手工匹配 / 换账号立刻生效。
        guard !CatalogIDs.isIndexedCloudItem(itemId),
              !CatalogIDs.isIndexedCloudItem(effectiveId) else { return }
        let snapshot = DetailCache.Snapshot(detail: detail, people: people,
                                            seasons: seasons, seasonId: seasonId,
                                            episodes: episodes, total: episodeTotal,
                                            hasMore: episodesHaveMore,
                                            nextCursor: episodesNextCursor,
                                            at: Date())
        // 入口 id 也要一份：「继续观看」进来时入口是季 id，上溯后 effectiveId
        // 是剧 id，只按剧 id 写的话重进永远不命中，又走一遍网络 + 上溯。
        // 两份同一快照、同一时间戳，TTL 与淘汰口径一致。
        for key in Self.cacheKeys(itemId: itemId, resolvedId: resolvedId) {
            DetailCache.shared.put(key, snapshot)
        }
    }

    /// 一部片详情占的缓存键：正常就是上溯后的 id（没上溯 = 入口 id）；
    /// 从季 / 单集上溯到剧时，入口 id 下也放同一份快照，重进直接命中。
    /// 失效（收藏 / 标记看过 / 播放关窗）要按同一组键一起 drop，
    /// 别留下入口 id 下的过期快照。
    static func cacheKeys(itemId: String, resolvedId: String?) -> [String] {
        guard let resolvedId, resolvedId != itemId else { return [itemId] }
        return [resolvedId, itemId]
    }

    /// drop 本片详情涉及的全部缓存键（见 cacheKeys）。
    private func dropCache() {
        for key in Self.cacheKeys(itemId: itemId, resolvedId: resolvedId) {
            DetailCache.shared.drop(key)
        }
    }

    /// 「资源」列表：核心按详情标题跨源找回同一部片，去重规则和搜索一样。
    private func loadSources(version: Int) async {
        guard let core = state.core else { return }
        let target = effectiveId
        let loaded = (try? await core.itemSources(
            target, currentOnly: state.settings.disableCrossSource)) ?? []
        guard version == loadVersion, target == effectiveId else { return }
        if let detail, !state.settings.disableCrossSource {
            sources = filterPrivateVersions(augmentOffline(loaded, detail: detail),
                                            detailId: target)
        } else {
            sources = filterPrivateVersions(loaded, detailId: target)
        }
        // 「资源」一到就能判断别的源有没有看得更多；剧集要再找同一集。
        // 合并在 loadCrossSourceEpisodeProgress 里统一做一次，免得日志重复。
        await loadCrossSourceEpisodeProgress(version: version)
    }

    /// 合并用的片长：播放源 → 当前集 → 详情。飞牛等源经常不给 duration。
    private func mergedDuration() -> Int {
        if resumeDuration > 0 { return resumeDuration }
        if let resume = resumeEpisode, let runtime = resume.item.runtimeSeconds, runtime > 0 {
            return runtime
        }
        return detail?.runtimeSeconds ?? 0
    }

    /// 剧集按「同一集」跨源合并：在别的源里找同季同集号的集，读它的位置。
    private func loadCrossSourceEpisodeProgress(version: Int) async {
        guard let resume = resumeEpisode, sources.count > 1 else {
            guard version == loadVersion else { return }
            crossEpisodeProgress = nil
            crossEpisodeProgressKey = ""
            applyMergedResume()
            return
        }
        guard version == loadVersion else { return }

        let season = currentSeasonNumber
        let number = resume.number
        let target = playTargetId
        // 源进度 / 可用性也进指纹：标记看完后同一 version 会重取 sources，
        // 不带上它们就会复用旧扫描结果。
        let sourceFingerprint = sources
            .map { "\($0.itemId):\($0.progress):\($0.available)" }
            .joined(separator: ",")
        let scanKey = [String(version), effectiveId, resume.id, String(season ?? -1),
                       String(number), sourceFingerprint]
            .joined(separator: "|")
        if crossEpisodeProgressKey == scanKey { return }
        crossEpisodeProgressKey = scanKey
        var best: Double?

        // 各候选源并发探测：以前逐源串行 children(+playSource)，源多时
        // 耗时线性叠加，而且这里只是一笔后台合并参考值，不该拖住详情。
        // 把 core 与源类型表取成不可变值传给静态方法，task group 不捕获 self。
        guard let core = state.core else {
            if crossEpisodeProgressKey == scanKey { crossEpisodeProgressKey = "" }
            crossEpisodeProgress = nil
            applyMergedResume()
            return
        }
        let ownerKinds = Dictionary(
            state.settings.sources.map { ($0.id, $0.kind) },
            uniquingKeysWith: { first, _ in first })
        let candidates = sources.filter { $0.itemId != effectiveId && $0.itemId != target }
        await withTaskGroup(of: Double?.self) { group in
            for source in candidates {
                let sourceId = source.itemId
                group.addTask {
                    await Self.episodeProgress(
                        core: core, ownerKinds: ownerKinds,
                        in: sourceId, season: season, number: number)
                }
            }
            for await value in group {
                if let value { best = max(best ?? 0, value) }
            }
        }

        guard version == loadVersion else {
            if crossEpisodeProgressKey == scanKey { crossEpisodeProgressKey = "" }
            return
        }
        // 切季 / 新一轮扫描已经接管结果时，旧扫描晚到不能再覆盖。
        guard crossEpisodeProgressKey == scanKey else { return }
        crossEpisodeProgress = best
        if let best {
            NSLog("[Detail] 跨源同集 E%d 最大进度 %.0f%%", number, best * 100)
        } else {
            NSLog("[Detail] 跨源同集 E%d 没找到", number)
        }
        applyMergedResume()
    }

    /// 另一个源的同一部剧里找同季同集号的那一集，返回它的播放进度（0–1）。
    /// 只认 1%–99.5%：另一源已看完的集不拿来覆盖，免得把这一集从 0 重播。
    private static func episodeProgress(core: Core, ownerKinds: [String: String],
                                        in sourceItemId: String, season: Int?,
                                        number: Int) async -> Double? {
        var episode: MediaItem?
        let first = try? await core.children(sourceItemId, pageSize: 300)
        let kids = first?.items ?? []
        if kids.contains(where: \.isSeason) {
            let seasonItem = kids.first { ($0.seasonNumber ?? 0) == (season ?? 1) }
            if let seasonItem {
                let paged = try? await core.children(seasonItem.id, pageSize: 600)
                let items = paged?.items ?? []
                // 集号优先；未刮削目录里常没有 episodeNumber，按顺序补第 N 集。
                episode = items.first { ($0.episodeNumber ?? 0) == number }
                if episode == nil, number >= 1, number <= items.count {
                    episode = items[number - 1]
                }
            }
        } else {
            episode = kids.first { ($0.episodeNumber ?? 0) == number }
            if episode == nil, number >= 1, number <= kids.count {
                episode = kids[number - 1]
            }
        }

        guard let episode else { return nil }
        // 网盘条目的直链只在用户明确点播放时解析；跨源进度用索引里的进度字段。
        let owner = episode.id.split(separator: ":", maxSplits: 1).first.map(String.init) ?? ""
        let ownerKind = ownerKinds[owner] ?? ""
        if ownerKind == "p115" || ownerKind == "quark" {
            return episode.progress > 0.01 && episode.progress < 0.995 ? episode.progress : nil
        }
        guard let play = try? await core.playSource(episode.id) else { return nil }

        // 飞牛等源播放源不给 duration，退到条目的片长。
        let duration = play.durationSeconds > 0
            ? play.durationSeconds
            : (episode.runtimeSeconds ?? 0)
        guard duration > 0 else { return nil }

        let progress = Double(play.positionSeconds) / Double(duration)
        return progress > 0.01 && progress < 0.995 ? progress : nil
    }

    /// Trakt 的 playback：电影在别的设备 / 别的源看过更多时，用它补续播点。
    /// 匹配走 TMDB / IMDb id，没有才按片名 + 年份；拿不到就当作没有。
    private func loadTraktProgress(version: Int) async {
        guard let detail, detail.kind.lowercased() == "movie" else { return }
        guard await TraktClient.shared.isLoggedIn() else { return }
        guard version == loadVersion else { return }

        let year = detail.releaseDate.flatMap { Int($0.prefix(4)) }
        guard let match = try? await TraktClient.shared.match(
            title: MediaText.clean(detail.title), year: year, series: false,
            tmdbId: detail.tmdbId, imdbId: detail.imdbId) else {
            NSLog("[Trakt] playback 跳过：没匹配到《\(detail.title)》")
            return
        }
        guard version == loadVersion else { return }

        let progress = await TraktClient.shared.playbackProgress(
            for: match, season: nil, episode: nil)
        guard version == loadVersion else { return }
        traktProgress = progress
        if let traktProgress {
            NSLog("[Trakt] playback \(match.title) \(Int(traktProgress * 100))%")
            applyMergedResume()
        } else {
            NSLog("[Trakt] playback \(match.title) 没有记录")
        }
    }

    /// 同一部片在别的源看过更多时，按进度取较长的那条续播。
    /// 只在片长可用、且另一条明显更大（>1%）时覆盖；≥99.5% 视为看完，从头播。
    /// 换到另一个源播放时片长可能略有出入，这里用当前源的时长换算秒数。
    private func applyMergedResume() {
        let kind = detail?.kind.lowercased() ?? ""
        let isMovie = kind == "movie" || kind == "video"
        let isSeries = kind == "series" || kind == "tv" || kind == "season" || kind == "folder"

        // 飞牛的播放源不给片长（duration=0），退到当前集 / 详情的片长。
        let duration = mergedDuration()
        guard duration > 0 else {
            mergedStart = nil
            resumeSeconds = ownResumeSeconds
            return
        }

        let own = Double(ownResumeSeconds) / Double(duration)
        let best: Double
        if isMovie {
            // 同一部片在其它源 / Trakt 上看得更多。
            best = max(sources.map(\.progress).max() ?? 0, traktProgress ?? 0)
        } else if isSeries {
            // 剧集只能比「同一集」：整剧 progress 是最近一集的比例，直接比会跳错。
            best = crossEpisodeProgress ?? 0
        } else {
            best = 0
        }

        if best >= 0.995 {
            mergedStart = 0
            resumeSeconds = 0
            NSLog("[Detail] 跨源进度 %d%% 已看完，从头播", Int(best * 100))
        } else if best > own + 0.01 {
            let seconds = min(duration, Int((Double(duration) * best).rounded()))
            mergedStart = seconds
            resumeSeconds = seconds
            NSLog("[Detail] 跨源续播合并 %d%% -> %ds（本源 %d%%）",
                  Int(best * 100), seconds, Int(own * 100))
        } else {
            mergedStart = nil
            resumeSeconds = ownResumeSeconds
            if best > 0 || own > 0 {
                let other = isSeries ? "同集" : "其它源"
                NSLog("[Detail] 续播用源自己的 %ds（本源 %d%%，%@ %d%%，差不足 1%%）",
                      ownResumeSeconds, Int(own * 100), other, Int(best * 100))
            }
        }
    }

    private func loadMediaInfo(version: Int) async {
        guard let core = state.core else { return }
        // 集刚到位 / 换了季：先把选中集定下来（续播集 ?: 第 1 集），再按它取。
        ensureSelectedEpisode()

        guard let infoTarget = infoTargetId else { return }
        let resumeTarget = playTargetId

        // 媒体信息（轨道清单）和播放源一次取全：核心里两者读的是同一份数据
        // （飞牛 `/play/info` + `/stream`），以前要取两遍。
        // 媒体信息跟着选中集走；`resumeSeconds` 始终跟续播集 / 第 1 集——
        // 跨源合并的起播点承诺的是那一集。首次进入两者是同一集，一次取全
        // 兼顾两样；选中集换到别的集时 `loadSelectedMediaInfo` 会再取一次全量。
        // 「重头看」出不出现和播放键时间都取选中集自己的续播点
        // （`resumeCache` → `pillResumeSeconds`），不看这里取的 `resumeSeconds`。
        var bundle = try? await core.mediaBundle(infoTarget)
        guard version == loadVersion else { return }

        // 选中集自己的续播点记进 `resumeCache`：播放按钮的时间后缀从这里取
        // （和 Windows 的 `_resumeCache` 同源）。取数失败不写，别把旧值清成 0。
        if let play = bundle?.play {
            resumeCache[infoTarget] = max(0, play.positionSeconds)
        }

        // 取数期间用户可能又点了别的集：媒体信息只在选中没变时才采纳，
        // 晚到的旧集轨道表不覆盖新选中集；续播位置不受影响（始终按续播集）。
        if infoTargetId == infoTarget {
            mediaInfo = bundle?.info
            infoEpisodeId = infoTarget
        }

        if let resumeTarget, resumeTarget != infoTarget {
            bundle = try? await core.mediaBundle(resumeTarget)
            guard version == loadVersion else { return }
            if let play = bundle?.play {
                resumeCache[resumeTarget] = max(0, play.positionSeconds)
            }
        }

        let play = bundle?.play
        ownResumeSeconds = max(0, play?.positionSeconds ?? 0)
        resumeDuration = max(0, play?.durationSeconds ?? 0)
        applyMergedResume()
        NSLog("[Detail] \(infoTarget) resumeTarget=\(resumeTarget ?? "-") "
              + "resume=\(resumeSeconds) duration=\(resumeDuration) info=\(mediaInfo != nil)")

        // 截图巡检：直接展开音轨 / 字幕菜单（等界面铺好再弹）。
        if let menu = ProcessInfo.processInfo.environment["DVPLAYER_MENU"] {
            Task {
                try? await Task.sleep(nanoseconds: 900_000_000)
                if menu == "audio" { showingAudio = true }
                if menu == "subtitle" { showingSubtitle = true }
            }
        }
    }

    /// 分批合并去重（纯函数，单测钉住）：把 Id 已出现过的条目滤掉（同批内部
    /// 重复也滤），与 Windows `_episodeItems` / tiles 同口径。服务器分页不稳
    /// （同集多版本排序键相同）时同一集可能跨页重复返回，不过滤会出现重复集卡。
    static func episodesWithoutSeen(_ items: [MediaItem], seenRows: [EpisodeRow]) -> [MediaItem] {
        var seen = Set(seenRows.map(\.id))
        return items.filter { seen.insert($0.id).inserted }
    }

    /// 详情页背景派生（纯函数，单测钉住；与 Windows `DetailBackground.Resolve`
    /// 同口径）：选中的季有自己的横版图（backdrop）才换季图；没有就保持剧级
    /// 现状（剧 backdrop ?? 海报兜底）——与主流客户端一致，季从无横版图的源
    /// （如 fnOS）天然保持剧级背景，无需特判。网络首载、缓存命中重进、显式
    /// 切季、初始季跟随都从这里派生，单一口径。
    static func backgroundPath(detail: MediaDetail?, seasons: [MediaItem],
                               seasonId: String?) -> String? {
        if let seasonId,
           let season = seasons.first(where: { $0.id == seasonId }),
           let backdrop = season.backdropPath,
           !backdrop.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return backdrop
        }
        if let detail {
            if let backdrop = detail.backdropPath,
               !backdrop.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                return backdrop
            }
            if let poster = detail.posterPath,
               !poster.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                return poster
            }
        }
        return nil
    }

    private func makeRows(_ items: [MediaItem], used: Set<Int> = []) -> [EpisodeRow] {
        var numbered: [(item: MediaItem, number: Int)] = []
        var missing: [MediaItem] = []

        for item in items {
            if let number = item.episodeNumber, number > 0 {
                numbered.append((item, number))
            } else {
                missing.append(item)
            }
        }
        numbered.sort { $0.number < $1.number }

        // 服务器有时漏掉某一集的集号（这一季就丢了第 6 集）。
        // 用这段里没被占用的最小号码补上，别和前面的撞成两个 E01。
        if !missing.isEmpty {
            // `used` 是前面几页已经占掉的集号：分页补集时不能从 1 重新补，
            // 否则第二页会再补出一个 E01。
            var taken = used.union(numbered.map(\.number))
            let upper = max(taken.max() ?? 0, used.count + items.count)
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
            .map { EpisodeRow(item: $0.item, number: $0.number) }
    }
}

// MARK: - 详情页背景

/// 详情页背景层：一张图，顶部清晰、往下逐渐模糊。
///
/// 关键是两层用同一份几何：清晰图和模糊图都按同一块区域做 aspect-fill，
/// 像素位置完全一致，交叉淡化时不会有任何错位。以前是「460pt 的清晰图 +
/// 整页的模糊图」，同一张图被裁成两个不同比例，交界线上下根本不是同一块
/// 画面——渐变怎么调都能看出接缝。
///
/// 派生背景路径变化（切季 / 进入时初始季跟随）时的换图纪律：旧图保持到新
/// 图就绪，再整层交叉淡化——不用占位、不清空、不闪白。
/// 快速连点季时晚到的旧季图由代号守卫丢弃（与 Windows `SeriesPage` 的
/// `_heroImageSeq` + `DetailBackground` 同一模式）。首张图（没有旧图可
/// 保持）或系统「减少动态效果」开启时直接切换。
private struct DetailBackdrop: View {
    /// 派生后的背景路径（选中季 backdrop ?? 剧级现状）；nil = 完全没图。
    let path: String?
    let title: String
    /// 图高（约七成视口，调用方经 `imageHeight` 给）：这张图是滚动内容的一
    /// 部分，跟着页面上移，底边淡出之后露出页面底色与正文。
    let height: CGFloat
    /// 画面偏亮（取色主色 luminance 判）：图下缘墨色用深墨，纱只轻压；
    /// 暗图用白墨，纱在淡出带压足一档保可读。
    let bright: Bool

    @EnvironmentObject private var state: AppState
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    /// 落定层：最后完整上屏的一张。`settledImage` 是已加载好的清晰层图；
    /// nil 表示还没落定——此时 PosterImage 自载（渐变占位 + 淡入，同旧版）。
    @State private var settledPath: String?
    @State private var settledImage: NSImage?
    /// 淡入层：新图就绪后整层淡入（与落定层同几何）。
    @State private var incomingPath: String?
    @State private var incomingImage: NSImage?
    /// 背景变更的代号：每次新请求递增；晚到的旧代号图直接丢弃（快速连点季用）。
    @State private var backdropSeq = 0
    /// 自检：`DVPLAYER_BG_FADE=<图A>,<图B>`——详情落定后驱动背景走
    /// A→B→快速 A/B 往返，验证交叉淡化与晚到守卫（图地址可用本地 http，
    /// 不依赖媒体服务器）。
    @State private var shotPath: String?
    /// 自检序列只跑一次（视图重建不重跑）。
    @State private var fadeShotRan = false

    /// 交叉淡化时长：与 Windows `HeroFadeMs`（500ms）同量级。
    private static let fadeDuration = 0.5

    /// 实际生效的路径：自检覆盖 > 派生结果。
    private var effectivePath: String? { shotPath ?? path }

    var body: some View {
        GeometryReader { geo in
            ZStack(alignment: .top) {
                if let settledPath {
                    unit(path: settledPath, sharp: settledImage,
                         width: geo.size.width)
                } else if let path = effectivePath {
                    unit(path: path, sharp: nil, width: geo.size.width)
                }

                if let incomingPath, let incomingImage, settledPath != nil {
                    unit(path: incomingPath, sharp: incomingImage,
                         width: geo.size.width)
                        .transition(.opacity)
                }
            }
            .task(id: effectivePath) { await apply(width: geo.size.width) }
        }
        .frame(height: height)
        .allowsHitTesting(false)
        .task { await runFadeShot() }
    }

    /// 一层背景：完整清晰图 + 顶部轻纱 + 底边长渐变连续淡出。不再叠模糊层和
    /// 中下压暗带——图保持完整清晰，中下的过渡全部交给底边淡出，避免图中间
    /// 再出一条压暗色带。`sharp` 是已加载好的图；nil 时 PosterImage 自载
    /// （渐变占位兜底）。
    @ViewBuilder
    private func unit(path: String, sharp: NSImage?, width: CGFloat) -> some View {
        PosterImage(path: path, title: title, maxWidth: 1600,
                    overrideImage: sharp)
            .frame(width: width, height: height)
            .overlay {
                // 纱：顶部给返回按钮让位；下半按图下缘的墨色定档——白墨（暗
                // 图）压足一档保可读、深墨（亮图）只轻压一点保住画面清晰。
                // 纱和图一起被底边淡出 mask 收掉，不形成独立色带。
                LinearGradient(
                    stops: bright
                        ? [
                            .init(color: Color.black.opacity(0.26), location: 0),
                            .init(color: Color.black.opacity(0.14), location: 0.10),
                            .init(color: Color.black.opacity(0.04), location: 0.24),
                            .init(color: .clear, location: 0.34),
                            .init(color: Color.black.opacity(0.05), location: 0.62),
                            .init(color: Color.black.opacity(0.10), location: 1),
                        ]
                        : [
                            .init(color: Color.black.opacity(0.28), location: 0),
                            .init(color: Color.black.opacity(0.16), location: 0.10),
                            .init(color: Color.black.opacity(0.05), location: 0.24),
                            .init(color: Color.black.opacity(0.10), location: 0.34),
                            .init(color: Color.black.opacity(0.22), location: 0.62),
                            .init(color: Color.black.opacity(0.32), location: 0.88),
                            .init(color: Color.black.opacity(0.38), location: 1),
                        ],
                    startPoint: .top, endPoint: .bottom
                )
            }
            // 底边长渐变连续淡出：图高三成起一路溶进页面底色，单条过渡、
            // 无可感知色带分界（淡进页面底色，底色本身带着画面色调）。
            .mask(
                LinearGradient(
                    stops: [
                        .init(color: .white, location: 0),
                        .init(color: .white, location: 0.30),
                        .init(color: .white.opacity(0.82), location: 0.45),
                        .init(color: .white.opacity(0.55), location: 0.60),
                        .init(color: .white.opacity(0.28), location: 0.75),
                        .init(color: .white.opacity(0.10), location: 0.88),
                        .init(color: .clear, location: 1),
                    ],
                    startPoint: .top, endPoint: .bottom
                )
            )
            .frame(width: width, height: height, alignment: .top)
            .clipped()
    }

    /// 背景变更请求：派生结果与已落定的图相同 → 取消进行中的淡入（淡化中
    /// 点回原季的形态），保持现状、不重载；其余情况接管——重置淡入层、递增
    /// 代号、载新图，旧图保持到新图就绪再整层交叉淡化。快速连点季时晚到的
    /// 旧季图由代号守卫丢弃，画面只认最新一次请求。
    private func apply(width: CGFloat) async {
        guard let path = effectivePath, !path.isEmpty else {
            // 完全没图：两层都清掉（同旧版单层的「没图 = 没背景层」）。
            backdropSeq &+= 1
            settledPath = nil
            settledImage = nil
            incomingPath = nil
            incomingImage = nil
            return
        }

        if path == settledPath {
            // 与已落定的图同路径：在途的淡入作废（晚到的图不上屏），
            // 现状保持——不重载、不淡化、底色也不跳。
            if incomingPath != nil {
                backdropSeq &+= 1
                incomingPath = nil
                incomingImage = nil
            }
            return
        }

        // 新请求接管：淡到一半的图不上屏，等新一轮淡化（同 Windows 的
        // CancelHeroFade）。
        backdropSeq &+= 1
        let seq = backdropSeq
        incomingPath = nil
        incomingImage = nil

        guard let core = state.core else { return }

        // 取图宽度与 PosterImage 同口径（Retina 2 倍、上限 1600）：加载后
        // 与展示层命中同一缓存条目。
        let loadWidth = min(1600, max(120, Int(width * 2)))
        let sharp = await PosterStore.shared.image(path: path, core: core,
                                                   width: loadWidth)

        // 代号守卫：快速连点季时旧季的晚到图直接丢弃。
        guard seq == backdropSeq else { return }

        // 加载失败：旧图保持、不占「当前已上屏」的位置；淡入层已重置，
        // 下次再派生出同路径还能重试（同 Windows 的 _heroImagePath 复位）。
        guard let sharp else { return }

        if settledPath == nil || reduceMotion {
            // 首张图（没有旧图可保持）或「减少动态效果」开启：直接切换。
            settledPath = path
            settledImage = sharp
            return
        }

        // 旧图保持到此刻：新图插入后整层淡入；页面底色由 DetailPage 的
        // ambientArt 驱动（同一派生路径），同一时间轴过渡。
        withAnimation(.easeInOut(duration: Self.fadeDuration)) {
            incomingPath = path
            incomingImage = sharp
        }

        try? await Task.sleep(nanoseconds: UInt64(Self.fadeDuration * 1_000_000_000))
        // 淡化完成且代号没被接管：新图落回落定层、淡入层收起（落定层同一帧
        // 换成同一张图，无视觉变化）。
        guard seq == backdropSeq else { return }
        settledPath = path
        settledImage = sharp
        incomingPath = nil
        incomingImage = nil
    }

    /// 自检：`DVPLAYER_BG_FADE=<图A>,<图B>`——详情背景落定后驱动
    /// A→B→快速 A/B 往返（淡入中途接管），验证交叉淡化与晚到守卫。
    /// 环境变量缺省时完全不运行。
    private func runFadeShot() async {
        guard let raw = ProcessInfo.processInfo.environment["DVPLAYER_BG_FADE"] else { return }
        // 视图重建会让 .task 再跑一遍：两条序列互相插队会污染自检证据，
        // 只允许跑一次。
        guard !fadeShotRan else { return }
        fadeShotRan = true
        let parts = raw.split(separator: ",")
        guard parts.count >= 2 else { return }
        let urlA = String(parts[0])
        let urlB = String(parts[1])

        // 视图重建会把旧任务取消；取消后必须立刻退出，否则旧序列继续跑、
        // 和新序列互相插队（try? 会吞掉 Task.sleep 的取消异常）。
        func step(_ ns: UInt64) async -> Bool {
            if Task.isCancelled { return false }
            do { try await Task.sleep(nanoseconds: ns); return true }
            catch { return false }
        }

        // 等详情背景落定（最多 15 秒）：自检序列从「剧级图上屏」态起算。
        for _ in 0..<30 where settledPath == nil {
            guard await step(500_000_000) else { return }
        }
        guard await step(2_000_000_000) else { return }
        shotPath = urlA
        guard await step(3_000_000_000) else { return }
        shotPath = urlB
        guard await step(2_000_000_000) else { return }
        // 快速往返：A 淡入中途切 B（接管，最终态必须是 B、不闪 A）。
        shotPath = urlA
        guard await step(300_000_000) else { return }
        shotPath = urlB
        NSLog("[Detail] bg fade shot done A=%@ B=%@", urlA, urlB)
    }
}

// MARK: - 选集卡

private struct EpisodeCard: View {
    let episode: EpisodeRow
    /// 选中的集：描边 + 集号用强调色。初始是续播集，单击集卡可切换。
    var active: Bool = false
    let onTap: () -> Void

    @State private var hovering = false

    var body: some View {
        Button(action: onTap) {
            VStack(alignment: .leading, spacing: 0) {
                ZStack {
                    PosterImage(path: episode.item.posterPath ?? episode.item.backdropPath,
                                title: episode.item.title)

                    if hovering {
                        Color.black.opacity(0.35)
                        Image(systemName: "play.fill")
                            .font(.system(size: 24))
                            .foregroundStyle(Color.white.opacity(0.95))
                    }
                }
                .frame(width: 296, height: 166)
                .clipShape(RoundedRectangle(cornerRadius: Theme.radiusPoster))
                .overlay {
                    RoundedRectangle(cornerRadius: Theme.radiusPoster)
                        .stroke(active ? Theme.accent : .clear, lineWidth: 2)
                }
                .overlay(alignment: .bottom) {
                    if episode.item.progress > 0.01 && episode.item.progress < 0.995 {
                        // 往里缩 4pt：贴着底边会和强调色描边连成一条，
                        // 分不清「高亮」还是「进度」。
                        ProgressBar(value: episode.item.progress, height: 3,
                                    tint: active ? Color.white.opacity(0.95) : Theme.accent,
                                    track: active ? Color.black.opacity(0.45) : Color.white.opacity(0.18))
                            .clipShape(Capsule())
                            .padding(.horizontal, 4)
                            .padding(.bottom, 4)
                    }
                }

                .overlay(alignment: .topTrailing) {
                    // 「已看」角标口径（两端同一条）：服务器标记（Emby / 飞牛
                    // watched 透传），或播放记录进度 ≥ 99.5%（和「看完不画进度条」
                    // 同一阈值；duration 缺失时核心给 progress=0，不算已看）。
                    if episode.item.isWatched == true || episode.item.progress >= 0.995 {
                        HStack(spacing: 3) {
                            Image(systemName: "checkmark")
                                .font(.system(size: 9, weight: .bold))
                            Text("已看")
                                .font(.system(size: 10.5, weight: .semibold))
                        }
                        .foregroundStyle(Theme.successOnImage)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 3)
                        .background(Theme.onImageBadgeBg,
                                    in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
                        .padding(6)
                    }
                }

                HStack(spacing: 7) {
                    Text(episode.badge)
                        .font(.system(size: 13.5, weight: .semibold))
                        .foregroundStyle(active ? Theme.accentInk : Theme.text)
                    Text("·")
                        .font(.system(size: 13.5))
                        .foregroundStyle(Theme.faint)
                    Text(episode.title)
                        .font(.system(size: 13.5))
                        .foregroundStyle(Theme.muted)
                        .lineLimit(1)
                        .truncationMode(.tail)
                }
                .padding(.top, 9)
                .padding(.leading, 2)
            }
            .frame(width: 296, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .onHover { hovering = $0 }
    }
}

// MARK: - 演职人员卡

private struct CastCard: View {
    let person: Person
    let onTap: () -> Void

    @State private var hovering = false

    var body: some View {
        Button(action: onTap) {
            VStack(alignment: .leading, spacing: 0) {
                PosterImage(path: person.imagePath, title: person.name)
                    .frame(width: 96, height: 118)
                    .clipShape(RoundedRectangle(cornerRadius: Theme.radiusPoster))
                    .overlay(
                        RoundedRectangle(cornerRadius: Theme.radiusPoster)
                            .stroke(hovering ? Color.white.opacity(0.22) : .clear, lineWidth: 1)
                    )

                Text(person.name)
                    .font(.system(size: 13.5, weight: .semibold))
                    .foregroundStyle(Theme.text)
                    .lineLimit(1)
                    .truncationMode(.tail)
                    .padding(.top, 8)

                if let role = person.role, !role.isEmpty {
                    Text(role)
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.muted)
                        .lineLimit(1)
                        .truncationMode(.tail)
                        .padding(.top, 3)
                }

                if let job = person.job, !job.isEmpty, job != person.role {
                    Text(job)
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
                        .lineLimit(1)
                        .padding(.top, 3)
                }
            }
            .frame(width: 96, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .onHover { hovering = $0 }
    }
}

// MARK: - 媒体信息卡

private struct TrackCard: Identifiable {
    let id: String
    let icon: String
    let title: String
    let rows: [(String, String)]
    let active: Bool
    /// 音频 / 字幕卡可点：点了就切到这条轨；视频卡没有。
    var onPick: (() -> Void)?
}

private struct MediaInfoCard: View {
    let card: TrackCard

    @State private var hovering = false

    private var clickable: Bool { card.onPick != nil }

    var body: some View {
        Button {
            card.onPick?()
        } label: {
            cardBody
                .padding(16)
                .frame(width: 326, alignment: .leading)
                .contentShape(RoundedRectangle(cornerRadius: Theme.radiusCard))
        }
        .buttonStyle(.plain)
        // 详情页整页是模糊大图，卡片不能再用不透明的 Theme.surface：
        // 那样在画面上就是一块死黑的板子（截图里红框那块）。
        // 半透明 + 背景透出来，才有「卡片浮在画面上」的感觉。
        .background(
            (hovering && clickable ? Theme.surfaceHover : Theme.surface).opacity(0.55),
            in: RoundedRectangle(cornerRadius: Theme.radiusCard)
        )
        .overlay(
            RoundedRectangle(cornerRadius: Theme.radiusCard)
                .stroke(Color.white.opacity(0.06), lineWidth: 1)
        )
        .onHover { hovering = $0 }
        .animation(.easeOut(duration: 0.12), value: hovering)
    }

    private var cardBody: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 10) {
                Image(systemName: card.icon)
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.muted)

                Text(card.title)
                    .font(.system(size: 14.5, weight: .semibold))
                    .foregroundStyle(Theme.text)
                    .lineLimit(1)

                if card.active {
                    Image(systemName: "checkmark")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(Theme.muted)
                }

                Spacer(minLength: 0)
            }
            .padding(.bottom, 4)

            ForEach(Array(card.rows.enumerated()), id: \.offset) { _, row in
                if !row.1.isEmpty {
                    HStack(alignment: .firstTextBaseline, spacing: 10) {
                        Text(row.0)
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.muted)
                            .frame(width: 62, alignment: .leading)

                        Text(row.1)
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.text)
                            .lineLimit(1)
                            .truncationMode(.middle)

                        Spacer(minLength: 0)
                    }
                    .padding(.top, 7)
                }
            }
        }
    }
}

// MARK: - 演职人员作品

private struct PersonWorks {
    let id: String
    let name: String
    let role: String?
    let items: [MediaItem]
}

private struct PersonWorksPanel: View {
    @EnvironmentObject private var state: AppState

    let works: PersonWorks
    let onBack: () -> Void
    let onOpen: (String) -> Void

    private var columns: [GridItem] {
        [GridItem(.adaptive(minimum: 160, maximum: 240), spacing: 16, alignment: .top)]
    }

    var body: some View {
        ZStack {
            Theme.bg.ignoresSafeArea()

            PageScroll {
                VStack(alignment: .leading, spacing: 0) {
                    HStack(spacing: 12) {
                        Button(action: onBack) {
                            Image(systemName: "chevron.left")
                                .font(.system(size: 14, weight: .semibold))
                                .foregroundStyle(Theme.muted)
                                .frame(width: 32, height: 32)
                                .background(Theme.surface, in: RoundedRectangle(cornerRadius: 9))
                        }
                        .buttonStyle(.plain)

                        PageTitle(text: works.name, size: 21)

                        if let role = works.role, !role.isEmpty {
                            Caption(text: role, size: 12.5)
                        }

                        Spacer()

                        Caption(text: "\(works.items.count) 部作品")
                    }
                    .padding(.leading, state.immersiveLeading)
                    .padding(.trailing, 32)
                    .padding(.top, 40)

                    LazyVGrid(columns: columns, alignment: .leading, spacing: 22) {
                        ForEach(works.items) { item in
                            PosterCard(item: item, width: 168) {
                                onOpen(item.id)
                            }
                        }
                    }
                    .padding(.leading, state.immersiveLeading)
                    .padding(.trailing, 32)
                    .padding(.top, 22)
                    .padding(.bottom, 40)
                }
            }
        }
    }
}

// MARK: - 音轨 / 字幕菜单

private struct TrackChoice: Identifiable {
    /// 「关闭字幕」用 `TrackPrefs.subtitleOff`，其余是轨下标。
    let id: Int
    let label: String
    let detail: String
    let selected: Bool
    let pick: () -> Void
}

private struct TrackMenuView: View {
    let title: String
    let choices: [TrackChoice]

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(title)
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.faint)
                .padding(.horizontal, 10)
                .padding(.top, 9)
                .padding(.bottom, 5)

            ForEach(choices) { choice in
                Button(action: choice.pick) {
                    HStack(alignment: .center, spacing: 8) {
                        Image(systemName: "checkmark")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(Theme.accentInk)
                            .opacity(choice.selected ? 1 : 0)
                            .frame(width: 12)

                        VStack(alignment: .leading, spacing: 2) {
                            Text(choice.label)
                                .font(.system(size: 13.5))
                                .foregroundStyle(Theme.text)
                                .lineLimit(1)

                            if !choice.detail.isEmpty {
                                Text(choice.detail)
                                    .font(.system(size: 11.5))
                                    .foregroundStyle(Theme.faint)
                                    .lineLimit(1)
                            }
                        }

                        Spacer(minLength: 0)
                    }
                    .padding(.horizontal, 10)
                    .padding(.vertical, 7)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }
        }
        .padding(.bottom, 8)
        .frame(width: 300, alignment: .leading)
        .background(Theme.surface)
    }
}
