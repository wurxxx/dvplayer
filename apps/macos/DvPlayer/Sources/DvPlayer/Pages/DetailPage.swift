import SwiftUI
import AppKit
import DvCore

/// 详情页「资源」里的一张卡：源名 + 分辨率 + 进度；当前源描边、最佳来源标「推荐」。
private struct SourceCard: View {
    let source: ItemSource
    let current: Bool
    let best: Bool
    var onTap: () -> Void

    var body: some View {
        Button(action: onTap) {
            VStack(alignment: .leading, spacing: 12) {
                HStack(spacing: 8) {
                    Text(source.sourceName)
                        .font(.system(size: 13.5, weight: .medium))
                        .foregroundStyle(Theme.text)
                        .lineLimit(1)

                    if current {
                        tag("当前", color: Theme.accentInk)
                    } else if best {
                        tag("推荐", color: Theme.muted)
                    }

                    Spacer(minLength: 0)
                }

                HStack(spacing: 10) {
                    if let resolution = source.resolution, !resolution.isEmpty {
                        Text(resolution)
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.muted)
                            .padding(.horizontal, 7)
                            .padding(.vertical, 2)
                            .background(Theme.surfaceHover, in: RoundedRectangle(cornerRadius: 5))
                    }

                    Text(source.progress > 0.01
                         ? "看过 \(Int(source.progress * 100))%"
                         : "未看")
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
                }
            }
            .padding(14)
            .frame(maxWidth: .infinity, alignment: .leading)
            // 半透明：详情页的模糊横版图透一点上来，别切出一块死板的实色。
            .background(Theme.surface.opacity(0.7), in: RoundedRectangle(cornerRadius: 10))
            .overlay {
                RoundedRectangle(cornerRadius: 10)
                    .stroke(current ? Theme.accent : Theme.line.opacity(0.6),
                            lineWidth: current ? 1.5 : 1)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    private func tag(_ text: String, color: Color) -> some View {
        Text(text)
            .font(.system(size: 10.5, weight: .medium))
            .foregroundStyle(color)
            .padding(.horizontal, 6)
            .padding(.vertical, 1.5)
            .background(color.opacity(0.14), in: RoundedRectangle(cornerRadius: 4))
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
    /// 同一部片在各源的条目（详情页「资源」）。
    @State private var sources: [ItemSource] = []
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

    /// 详情页背景：**一张图**，顶部清晰、往下逐渐模糊。
    ///
    /// 关键是两层用同一份几何：清晰图和模糊图都按同一块区域做 aspect-fill，
    /// 像素位置完全一致，mask 交叉淡化时不会有任何错位。
    /// 以前是「460pt 的清晰图 + 整页的模糊图」，同一张图被裁成两个不同
    /// 比例，交界线上下根本不是同一块画面 —— 渐变怎么调都能看出接缝。
    ///
    /// `height` 由调用方给（视口高度）：这张图是**滚动内容的一部分**，
    /// 跟着页面上移，滚过去之后就露出页面底色。
    private func backdrop(height: CGFloat) -> some View {
        GeometryReader { geo in
            if let path = detail?.backdropPath ?? detail?.posterPath {
                ZStack {
                    PosterImage(path: path, title: detail?.title ?? "",
                                maxWidth: 1600)
                        .frame(width: geo.size.width, height: height)

                    // 模糊层：同源、同尺寸；模糊图已经预生成并缓存（见 BlurredArtwork.swift）。
                    BlurredPoster(path: path, title: detail?.title ?? "",
                                  width: geo.size.width, height: height)
                        .frame(width: geo.size.width, height: height)
                        .mask(
                            LinearGradient(
                                stops: [
                                    .init(color: .clear, location: 0.26),
                                    .init(color: .white.opacity(0.35), location: 0.42),
                                    .init(color: .white.opacity(0.8), location: 0.55),
                                    .init(color: .white, location: 0.68),
                                ],
                                startPoint: .top, endPoint: .bottom
                            )
                        )
                }
                .frame(width: geo.size.width, height: height, alignment: .top)
                .overlay {
                    // 顶部压一点给返回按钮，中段压一点给白字，整体仍然透亮。
                    LinearGradient(
                        stops: [
                            .init(color: Color.black.opacity(0.30), location: 0),
                            .init(color: Color.black.opacity(0.12), location: 0.18),
                            .init(color: Color.black.opacity(0.30), location: 0.48),
                            .init(color: Color.black.opacity(0.42), location: 0.62),
                            .init(color: Color.black.opacity(0.50), location: 1),
                        ],
                        startPoint: .top, endPoint: .bottom
                    )
                    .frame(height: height)
                }
                // 底边淡到页面底色：图滚到尽头时不要切出一条硬边。
                .mask(
                    VStack(spacing: 0) {
                        Rectangle().frame(height: max(height - 120, 0))
                        LinearGradient(colors: [.white, .clear],
                                       startPoint: .top, endPoint: .bottom)
                            .frame(height: 120)
                    }
                )
                .frame(width: geo.size.width, height: height, alignment: .top)
                .clipped()
            }
        }
        .frame(height: height)
        .allowsHitTesting(false)
    }

    // MARK: - 主体

    private var content: some View {
        Group {
            if let detail, detail.kind == "folder" {
                // 网盘 / 文件目录不是剧集：直接进文件浏览器，别再画空的选集行。
                CloudFolderBrowser(itemId: detail.id, title: detail.title, onBack: onBack)
            } else {
                detailContent
            }
        }
    }

    private var detailContent: some View {
        GeometryReader { screen in
            ZStack(alignment: .top) {
                // 图滚过去之后露出来的底色。
                Theme.bg

                PageScroll {
                    // 背景和正文放进同一个滚动内容里：滚动时图跟着上移。
                    ZStack(alignment: .top) {
                        backdrop(height: screen.size.height)

                        VStack(alignment: .leading, spacing: 0) {
                            header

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
            // 2026-12-11 Owner 定稿：胶囊留在左上不挪位，返回钮让到它
            // 右边同一行（收起 144 / 展开 264），和顶栏控件同一套让位口径。
            .padding(.leading, state.contentLeadingTop)
            // top 9 = 胶囊中线 26 − 按钮半径 17：与胶囊同一条中线
            //（旧 top 20 中心 37，差 11px）。
            .padding(.top, 9)
        }
        .task(id: itemId) { await load() }
        // 续播集可能在后面的分页里：集数变多就再试一次定位。
        .onChange(of: episodes.count) { _ in autoJumpToResumeIfNeeded() }
        // 播放窗关了：服务端已经改了续播点 / 已观看，本地快照是播放前的。
        // 不清就重取，「继续观看」还指着播放前那一集（Windows 的
        // `RefreshAfterPlaybackAsync` 做的是同一件事）。
        // 选中集跟「刚播的那集」走：续播挑选会跳过 ≥99.5% 的集，不跟着刚播
        // 的集，媒体信息会落回更旧的集（调查报告 §3 场景 A 的残留不一致）。
        .onReceive(NotificationCenter.default.publisher(for: .dvPlayerPlaybackClosed)) { note in
            DetailCache.shared.drop(effectiveId)
            if let played = note.object as? String,
               episodes.contains(where: { $0.id == played }) {
                selectedEpisodeId = played
            }
            NSLog("[Detail] 播放关闭 跟随选中=%@ played=%@",
                  selectedEpisodeId ?? "-", (note.object as? String) ?? "-")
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
            // 播放按钮跟随选中集（item 177 后续）：自检也点按钮的同一目标。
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

    /// 有没有能铺满的大图。没有时 header 直接压在页面底色上，
    /// 白字会看不见——浅色外观下尤其明显（还没读完 / 条目没海报）。
    private var hasBackdrop: Bool {
        guard let detail else { return false }
        return !((detail.backdropPath ?? detail.posterPath) ?? "").isEmpty
    }

    private var heroInk: Color { hasBackdrop ? .white : Theme.text }
    private var heroMuted: Color {
        hasBackdrop ? Color.white.opacity(0.85) : Theme.muted
    }
    private var heroFaint: Color {
        hasBackdrop ? Color.white.opacity(0.72) : Theme.faint
    }

    /// 顶部只放文字和按钮：大图完全交给 `backdrop`。
    ///
    /// 以前 header 自己也画一张清晰图，和背景那张模糊图铺在两个不同
    /// 尺寸的框里，交界处必然错位。现在图只有一份，header 是纯浮层。
    private var header: some View {
        GeometryReader { geo in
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
                            // 白半透明底 + 灰字铺在大图上会被洗白看不清；
                            // 有大图时用「加入收藏」同一配方（半透黑底 + 亮字）。
                            Chip(text: chip,
                                 tint: hasBackdrop ? Theme.surface.opacity(0.55) : Theme.chip,
                                 ink: hasBackdrop ? Theme.text : Theme.muted)
                        }
                    }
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
            .frame(width: geo.size.width, height: geo.size.height, alignment: .bottomLeading)
        }
        .frame(height: 460)
    }

    private var actions: some View {
        HStack(spacing: 10) {
            Button {
                guard let detail else { return }
                // 播放按钮跟随选中集（item 177 后续，Owner 真机反馈）：点击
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
                Label(detail?.isWatched == true ? "标记为未观看" : "标记为已观看",
                      systemImage: detail?.isWatched == true ? "checkmark.circle.fill" : "checkmark.circle")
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
    private func selectEpisode(_ id: String) {
        guard selectedEpisodeId != id else { return }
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
        selectedEpisodeId = (resumeEpisode ?? episodes.first)?.id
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
            jump(toRange: from, to: to)
        }
    }

    /// 点某一段：先把这一段拉出来，再让选集行滚到这段的第 1 集。
    private func jump(toRange from: Int, to: Int) {
        selectedRangeStart = from
        let need = min(to, episodeTotal)

        Task {
            if episodes.count < need {
                await ensureEpisodes(through: need)
            }

            // 等一帧让新卡片进视图，ScrollViewReader 才找得到目标 id。
            try? await Task.sleep(nanoseconds: 120_000_000)
            guard let target = episodes.first(where: { $0.number >= from }) else { return }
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

    /// 当前季的季号：选集面板里补成 `S01E03` 这种。
    private var currentSeasonNumber: Int? {
        let number = seasons.first { $0.id == seasonId }?.seasonNumber
        return (number ?? 0) > 0 ? number : nil
    }

    /// 起播。选集用当前季这行集，和 Windows 的 `BuildPlaylist()` 一致。
    private func play(_ target: String, startSeconds: Double?) {
        PlayerLauncher.shared.play(
            itemId: target,
            startSeconds: startSeconds,
            playlist: playerPlaylist,
            seriesTitle: detail.map { MediaText.clean($0.title) },
            seriesYear: detailYear,
            seriesTmdbId: detail?.tmdbId,
            seriesImdbId: detail?.imdbId,
            hintTitle: detail.map { MediaText.clean($0.title) })

        // 补页没完成就起播：播放窗拿到的只是部分列表，记下待补全，
        // 补页结束（fillEpisodes 收尾）时把全量补进去。
        playerPlaylistPending = episodes.count < episodeTotal
    }

    /// 播放窗的选集列表：和 Windows 的 `BuildPlaylist()` 同一口径。
    private var playerPlaylist: [PlayerEpisode] {
        episodes.map { row in
            PlayerEpisode(item: row.item, number: row.number, season: currentSeasonNumber)
        }
    }

    /// 补页收尾后给播放窗补全量选集（与 Windows item 269 W5 同缺口）：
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
        if let resolution = detail.resolution, !resolution.isEmpty { parts.append(resolution) }
        if let audio = detail.audioType, !audio.isEmpty { parts.append(audio) }
        if let range = detail.colorRange, !range.isEmpty { parts.append(range) }
        if let episodes = detail.localEpisodeCount ?? detail.episodeCount, episodes > 0 {
            parts.append("\(episodes) 集")
        }
        return parts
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
                DetailCache.shared.drop(effectiveId)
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
        let target = !(detail.isWatched ?? false)
        busy = true
        Task {
            do {
                try await core.setWatched(effectiveId, watched: target)
                self.detail = try? await core.detail(effectiveId)
                DetailCache.shared.drop(effectiveId)
                await state.refreshRecords()
                state.showToast(target ? "已标记为看过" : "已标记为未看")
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

    /// 快捷选集：一段多少集（「1-30」「31-60」），以及当前高亮段的起点。
    private let episodeRangeSize = 30
    @State private var selectedRangeStart = 0

    /// 让 HorizontalRow 滚到某一集：换 token 触发，id 是目标卡。
    @State private var jumpEpisodeID: String?
    @State private var jumpToken = 0

    /// 后台补页正在跑：跳段时先等它，别两边各拉一遍同一页。
    @State private var filling = false

    /// 补页期间又来了新的请求（切季 / 跳段）：等这一趟结束再跑。
    @State private var fillPending: (season: String, page: Int)?

    /// 截图巡检：DVPLAYER_RANGE=31 就自动点一次这一段。
    @State private var rangeShotDone = false

    /// 进来后已经自动滚到续播集：只做一次，别把用户手动滚的位置拽回去。
    @State private var didAutoJumpResume = false

    /// 起播时选集还没补全（只把第一页传给了播放窗）：补页结束后把全量列表
    /// 补进播放窗（与 Windows item 269 W5 同缺口；macOS 的定位 PlayerView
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
            people = []
            mediaInfo = nil
            selectedEpisodeId = nil
            infoEpisodeId = nil
            lastTapEpisodeId = nil
            lastTapAt = nil
            sources = []
            resumeSeconds = 0
            ownResumeSeconds = 0
            resumeDuration = 0
            resumeCache = [:]
            mergedStart = nil
            traktProgress = nil
            crossEpisodeProgress = nil
            selectedRangeStart = 0
            jumpEpisodeID = nil
            jumpToken += 1
            didAutoJumpResume = false
            rangeShotDone = false
            playerPlaylistPending = false
        }

        // 同一部片两分钟内回来，直接用上次的结果，不再等 /item/list。
        if let cached = DetailCache.shared.get(requestedId) {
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
                episodeTotal = cached.total
                pendingSeasonId = nil
                loading = false

                // 上次可能只补到一半（用户提前离开），接着往下补。
                let next = max(2, cached.episodes.count / episodePageSize + 1)
                if let season = cached.seasonId, cached.episodes.count < cached.total {
                    Task { await fillEpisodes(season, from: next) }
                }

                Task { await loadMediaInfo(version: version) }
                Task { await loadSources(version: version) }
                Task { await loadTraktProgress(version: version) }
                Task { await loadCrossSourceEpisodeProgress(version: version) }
                autoJumpToResumeIfNeeded()
                autoRangeShotIfNeeded()
                return
            }
        }

        loading = true
        defer {
            if version == loadVersion {
                loading = false
            }
        }

        do {
            let loaded = try await core.detail(requestedId)
            guard version == loadVersion else { return }
            detail = loaded
        } catch {
            guard version == loadVersion else { return }
            NSLog("[DvPlayer] detail \(requestedId) failed: \(error.localizedDescription)")
            state.showToast("详情读取失败：\(error.localizedDescription)")
            return
        }

        // 「继续观看」的记录只带季 id（飞牛只给 parent_guid），进到的是季详情：
        // 没有季切换条、不跨季合并，和从搜索点进剧集详情对不上。这里上溯到
        // 整部剧，并把这一季作为默认选中项，行为就和搜索进来一致了。
        if let resolved = await resolveSeries(core, from: detail, requestedId: requestedId) {
            guard version == loadVersion else { return }
            resolvedId = resolved.seriesId
            pendingSeasonId = resolved.seasonId
            await load()
            return
        }

        // 演职人员对整部剧取，和 Windows 一致。
        let loadedPeople = (try? await core.people(requestedId)) ?? []
        guard version == loadVersion else { return }
        people = loadedPeople

        // 「资源」要跨源再搜一遍，慢一点，别挡首屏。
        Task { await loadSources(version: version) }
        Task { await loadTraktProgress(version: version) }

        guard let kind = detail?.kind.lowercased(),
              ["series", "tv", "season", "folder"].contains(kind) else {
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

            // 无季的长剧（目录里直接几百集）：第一页之后继续后台补，
            // 以前只显示前 100 集，total 再大也翻不到。
            if episodes.count < episodeTotal {
                seasonId = requestedId
                Task { await fillEpisodes(requestedId, from: 2) }
            }
        }

        await loadMediaInfo(version: version)
        await loadCrossSourceEpisodeProgress(version: version)
        guard version == loadVersion else { return }
        saveCache()
        autoJumpToResumeIfNeeded()
        autoRangeShotIfNeeded()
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

        // 单集的父级是季，要再上一层才是剧。
        guard let parentDetail = try? await core.detail(parent) else { return nil }
        let parentKind = parentDetail.kind.lowercased()
        if parentKind == "season" {
            guard let seriesId = parentDetail.parentId, !seriesId.isEmpty else { return nil }
            NSLog("[Detail] up \(kind) \(parent) -> series \(seriesId)")
            return (seriesId, kind == "episode" ? parent : nil)
        }
        if ["series", "tv", "folder"].contains(parentKind) {
            NSLog("[Detail] up \(kind) -> \(parentKind) \(parent)")
            // 季详情：上溯后选中原来那一季；单集直接挂剧时没有季。
            return (parent, kind == "season" ? detail.id : nil)
        }
        return nil
    }

    /// 第一页集先渲染，`total` 还有剩就后台补（不挡首屏）。
    private func loadFirstEpisodes(_ season: String, version: Int) async {
        guard let core = state.core else { return }

        let paged = try? await core.children(season, page: 1, pageSize: episodePageSize)
        guard version == loadVersion, seasonId == season else { return }
        episodes = makeRows(paged?.items ?? [])
        episodeTotal = paged?.total ?? episodes.count

        if episodes.count < episodeTotal {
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
        while seasonId == season {
            if let need, episodes.count >= need {
                return
            }

            guard let paged = try? await core.children(season, page: next,
                                                      pageSize: episodePageSize),
                  !paged.items.isEmpty else { return }
            guard seasonId == season else { return }

            // 分批合并去重（与 Windows _episodeItems / tiles 同口径）：分页不稳时
            // 同一份条目可能跨页重复返回，先按条目 Id 过滤再合并，否则出现重复集卡。
            let fresh = DetailPage.episodesWithoutSeen(paged.items, seenRows: episodes)
            let rows = makeRows(fresh, used: Set(episodes.map(\.number)))
            episodes.append(contentsOf: rows)
            episodes.sort { $0.number < $1.number }
            episodeTotal = max(episodeTotal, paged.total)
            saveCache()

            if paged.items.count < episodePageSize {
                return
            }

            if let need {
                if episodes.count >= need {
                    return
                }
            } else if episodes.count >= episodeTotal {
                return
            }

            next += 1
        }
    }

    private func loadEpisodes(_ season: String) async {
        let version = loadVersion
        seasonId = season
        selectedRangeStart = 0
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

    /// 把当前状态写回缓存；收藏 / 进度这类会主动 drop。
    private func saveCache() {
        // 旧请求晚到、或详情已经换成另一部片：别用当前 id 把旧片写进缓存。
        guard let detail, detail.id == effectiveId else { return }
        DetailCache.shared.put(effectiveId, .init(detail: detail, people: people,
                                            seasons: seasons, seasonId: seasonId,
                                            episodes: episodes, total: episodeTotal,
                                            at: Date()))
    }

    /// 「资源」列表：核心按详情标题跨源找回同一部片，去重规则和搜索一样。
    private func loadSources(version: Int) async {
        guard let core = state.core else { return }
        let target = effectiveId
        let loaded = (try? await core.itemSources(target)) ?? []
        guard version == loadVersion, target == effectiveId else { return }
        sources = loaded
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
            applyMergedResume()
            return
        }

        let season = currentSeasonNumber
        let number = resume.number
        let target = playTargetId
        var best: Double?

        for source in sources
        where source.itemId != effectiveId && source.itemId != target {
            if let value = await episodeProgress(
                in: source.itemId, season: season, number: number) {
                best = max(best ?? 0, value)
            }
        }

        guard version == loadVersion else { return }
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
    private func episodeProgress(in sourceItemId: String, season: Int?,
                                 number: Int) async -> Double? {
        guard let core = state.core else { return nil }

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

        guard let episode, let play = try? await core.playSource(episode.id) else { return nil }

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
                .clipShape(RoundedRectangle(cornerRadius: 10))
                .overlay {
                    RoundedRectangle(cornerRadius: 10)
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
                    .clipShape(RoundedRectangle(cornerRadius: 10))
                    .overlay(
                        RoundedRectangle(cornerRadius: 10)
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

                        Caption(text: "\(works.items.count) 部作品", size: 12)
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
