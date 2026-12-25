import SwiftUI
import AppKit
import DvCore

// MARK: - 占位色

/// 没有海报时的占位：按标题散出一个偏暗的渐变，比一块纯灰好看些。
enum Palette {
    private static let gradients: [(UInt32, UInt32)] = [
        (0x2A2340, 0x171226), (0x1F2A3A, 0x121A25), (0x33241C, 0x1C1310),
        (0x22302A, 0x111A16), (0x2E2433, 0x181120), (0x1E2A33, 0x101A20),
    ]

    static func gradient(for seed: String) -> LinearGradient {
        var hash: UInt32 = 2166136261
        for byte in seed.utf8 {
            hash = (hash ^ UInt32(byte)) &* 16777619
        }
        let pair = gradients[Int(hash % UInt32(gradients.count))]
        return LinearGradient(colors: [Color(hex: pair.0), Color(hex: pair.1)],
                              startPoint: .topLeading, endPoint: .bottomTrailing)
    }

    static func initial(for title: String) -> String {
        let cleaned = title.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let first = cleaned.first else { return "?" }
        return String(first)
    }
}

// MARK: - 海报

/// 一张海报。异步加载，失败就留在渐变占位上。
struct PosterImage: View {
    @EnvironmentObject private var state: AppState

    let path: String?
    var title: String = ""
    /// 取图宽度上限（像素）：网格缩略图 640 就够，Hero / 详情背景要更大的。
    var maxWidth: CGFloat = 640
    /// 调用方已经取好的图：非 nil 时直接显示，不再走 `.task` 异步等图。
    /// Hero 切换靠它把「换文字」和「换图」压在同一帧。
    var overrideImage: NSImage? = nil
    @State private var image: NSImage?

    /// 源刚启动时首页可能先于登录完成渲染；对象缓存也可能要等同步完成后才有本体。
    /// `.task(id: path)` 在核心返回「没有这个媒体源」后不会自己重跑，所以把所属源
    /// 的连接状态和 catalogRevision 放进任务键：源连上或同步到达后自动重试。
    private var loadKey: String {
        let key = path ?? ""
        guard !key.isEmpty else { return "|\(state.catalogRevision)" }
        if key.hasPrefix("/") || key.hasPrefix("file://")
            || key.hasPrefix("http://") || key.hasPrefix("https://")
            || key.hasPrefix("syncobj:") || key.contains(":syncobj:") {
            return "\(key)|1|\(state.catalogRevision)"
        }
        let parts = key.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false)
        let sourceId = parts.first.map(String.init) ?? ""
        let connection = state.connections.first { $0.id == sourceId }
        let ready = connection?.ok == true || connection?.offlineIndex == true
        return "\(key)|\(ready ? 1 : 0)|\(state.catalogRevision)"
    }

    var body: some View {
        GeometryReader { geo in
            ZStack {
                Palette.gradient(for: path ?? title)

                Text(Palette.initial(for: title))
                    .font(.system(size: max(18, min(geo.size.width, geo.size.height) * 0.3),
                                  weight: .semibold))
                    .foregroundStyle(.white.opacity(0.18))

                if let shown = overrideImage ?? image {
                    Image(nsImage: shown)
                        .resizable()
                        .scaledToFill()
                        .frame(width: geo.size.width, height: geo.size.height)
                        .clipped()
                        .transition(.opacity)
                }
            }
            .task(id: loadKey) {
                // 外部已经给了图（Hero 切换），别再多取一次。
                guard overrideImage == nil else { return }
                // 按 2 倍显示宽度取图（Retina）：飞牛服务端缩放后一张 300px 海报约 9KB，
                // 以前拉的是 1.2MB 原图，一屏几十张就把带宽和解码都吃满了。
                // 上限按用途给：网格 640，Hero / 详情背景 1600（全窗宽铺满不糊）。
                let width = min(Int(maxWidth), max(120, Int(geo.size.width * 2)))
                let loaded = await PosterStore.shared.image(path: path, core: state.core,
                                                            width: width)
                withAnimation(.easeOut(duration: 0.15)) { image = loaded }
            }
        }
        .clipped()
    }
}

/// 网格里的海报卡：2:3 海报 + 标题 + 副标题。
struct PosterCard: View {
    @EnvironmentObject private var state: AppState

    let item: MediaItem
    var width: CGFloat
    /// 是否显示「已看」角标：只有首页每库行与库内 Grid 打开；
    /// 搜索页 / 观看记录页 / 详情页相关推荐等调用点不传。
    var showsWatchedBadge: Bool = false
    var onTap: () -> Void

    /// 分辨率角标（右上）：「显示分辨率」设置开 + 条目带分辨率才显示。
    /// 已看时让位给「已看」角标——右上角同一时刻只显示一个（对齐 Windows）；
    /// 没开「已看」角标的调用点（搜索 / 记录 / 相关推荐）不存在让位，照常显示。
    /// 已恢复：v3 时期（afd26ff）曾撤掉，但 Windows 一直保留。
    private var badge: String? {
        guard state.settings.showResolution,
              let resolution = readableResolution(item.resolution),
              !(showsWatchedBadge && item.isWatched == true) else { return nil }
        return resolution
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Button(action: onTap) {
                ZStack(alignment: .topTrailing) {
                    PosterImage(path: item.posterPath, title: item.title)

                    if let badge {
                        Text(badge)
                            .font(.system(size: 11.5))
                            .foregroundStyle(Color.white.opacity(0.8))
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(Color.black.opacity(0.35),
                                        in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
                            .padding(8)
                    }
                }
                .frame(width: width, height: (width * 1.5).rounded())
                .overlay(alignment: .bottom) {
                    // 看完的（进度满）不再画一条满格横线，那看着像描边。
                    if item.progress > 0.01 && item.progress < 0.995 {
                        ProgressBar(value: item.progress)
                    }
                }
                .overlay(alignment: .topLeading) {
                    // 聚合搜索里同一部片有多个源时标一下，点开可以先选源。
                    if item.sources.count > 1 {
                        Text("\(item.sources.count) 源")
                            .font(.system(size: 11.5))
                            .foregroundStyle(Color.white.opacity(0.85))
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(Color.black.opacity(0.45),
                                        in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
                            .padding(8)
                    }
                }
                .overlay(alignment: .topTrailing) {
                    // 「已看」角标：样式照抄详情页选集卡，
                    // 只在首页每库行与库内 Grid 打开；isWatched 为 nil 一律不显示。
                    if showsWatchedBadge, item.isWatched == true {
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
                .clipShape(RoundedRectangle(cornerRadius: Theme.radiusPoster))
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            // 卡片标题一律 14（core TypeScale.card），与 Windows FontSize=14、
            // Android DvType.CardTitle 同一档，不随字数变化。
            Text(item.title)
                .font(.system(size: 14))
                .foregroundStyle(Theme.text)
                .lineLimit(1)
                .truncationMode(.tail)
                .padding(.top, 9)

            Text(MediaText.describe(item))
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.faint)
                .lineLimit(1)
                .padding(.top, 2)
        }
        .frame(width: width, alignment: .leading)
    }
}

/// 「继续观看」横卡：16:9 缩略图 + 进度条 + 剩余时间。
///
/// 命中区分两段：
/// - 底部一条（进度条 + 时间角标，含时间左边的空白）→ 继续播放；
/// - 其余画面 → 进详情页。
///
/// v2：首页跨源聚合，卡片左上标源名；悬停右上出 ✕ 清除记录。
struct ContinueCard: View {
    let record: PlayRecord
    /// 左上源名 chip（跨源聚合时标注这条来自哪台服务器）。
    var sourceName: String?
    /// 卡片宽（16:9）。首页大卡 300，记录页保持默认 248。
    var width: CGFloat = 248
    /// 点底部那条：继续播放。
    var onPlay: () -> Void
    /// 点画面其它地方：进详情页。
    var onOpenDetail: () -> Void
    /// 右上角 ✕：清除这条观看记录（nil 就不画按钮）。
    var onClear: (() -> Void)?

    /// 底部播放命中区的高度。进度条只有 3pt、时间角标 ~22pt，
    /// 单点它们太难，整条 40pt 都算，点时间左边也能起播。
    private let playZoneHeight: CGFloat = 40

    private var imageHeight: CGFloat { (width * 9 / 16).rounded() }

    @State private var hovering = false

    /// 右下角角标：总时长（和 Windows 的 ▶ 时长一致）。
    private var total: String {
        MediaText.duration(Double(record.durationSeconds))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            ZStack(alignment: .bottom) {
                // 画面：点这里进详情。v3：海报居中 + 同源模糊铺底（消灭裁切和灰底）。
                // 横版剧照优先（继续观看是 16:9 卡，横图不用裁切和模糊垫底）；
                // 源没给 backdrop 才退回海报。
                AmbientArtwork(url: record.backdropPath ?? record.posterPath,
                               fallbackText: record.seriesTitle ?? record.title)
                    .frame(width: width, height: imageHeight)
                    .contentShape(Rectangle())
                    .onTapGesture { onOpenDetail() }

                // 底部整条是「播放」命中区。用一层透明的 Color 收事件，
                // 角标和进度条本身 allowsHitTesting(false)，视觉不变。
                Color.clear
                    .frame(height: playZoneHeight)
                    .contentShape(Rectangle())
                    .onTapGesture { onPlay() }

                VStack(spacing: 0) {
                    Spacer(minLength: 0)

                    HStack(spacing: 4) {
                        Image(systemName: "play.fill")
                            .font(.system(size: 8.5))
                        Text(total)
                            .font(.system(size: 11.5))
                    }
                    .foregroundStyle(Theme.onImageText)
                    .padding(.horizontal, 7)
                    .padding(.vertical, 3)
                    .background(Theme.onImageBadgeBg,
                                in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
                    .frame(maxWidth: .infinity, alignment: .trailing)
                    .padding(.horizontal, 10)
                    .padding(.bottom, 10)

                    ProgressBar(value: record.progress, height: 3,
                                tint: Theme.accent, track: Theme.onImageTrack)
                }
                .allowsHitTesting(false)
            }
            .frame(width: width, height: imageHeight)
            .overlay(alignment: .topLeading) {
                if let sourceName, !sourceName.isEmpty {
                    Text(sourceName)
                        .font(.system(size: 11.5, weight: .medium))
                        .foregroundStyle(Theme.onImageSecondary)
                        .lineLimit(1)
                        .padding(.horizontal, 7)
                        .padding(.vertical, 3)
                        .background(Theme.onImagePillBg,
                                    in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
                        .padding(8)
                        .allowsHitTesting(false)
                }
            }
            .overlay(alignment: .topTrailing) {
                // ✕ 清除记录：平时不占注意力，悬停才出。
                if let onClear, hovering {
                    Button(action: onClear) {
                        Image(systemName: "xmark")
                            .font(.system(size: 9, weight: .semibold))
                            .foregroundStyle(Theme.onImageSecondary)
                            .frame(width: 22, height: 22)
                            .background(Theme.onImagePillBg, in: Circle())
                    }
                    .buttonStyle(.plain)
                    .padding(8)
                    .help("清除这条观看记录")
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: Theme.radiusPoster))
            .onHover { hovering = $0 }

            // 标题 / 副标题也算「画面以外」，点它们同样进详情。
            VStack(alignment: .leading, spacing: 0) {
                Text(recordTitle)
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.text)
                    .lineLimit(1)
                    .padding(.top, 9)

                Text(recordSub)
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .lineLimit(1)
                    .padding(.top, 3)
            }
            .frame(width: width, alignment: .leading)
            .contentShape(Rectangle())
            .onTapGesture { onOpenDetail() }
        }
        .frame(width: width, alignment: .leading)
    }

    /// 标题规则和 Windows 的 `MediaText.RecordTitle` 一致：
    /// 「剧名 · 第 N 集」/ 文件名拆出来的一集 / 干脆就是片名。
    /// 季集号由下面的 `recordSub`（`S05E01 · 还剩 24:15`）负责显示，标题不重复写。
    private var recordTitle: String {
        let series = record.seriesTitle?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let episode = record.episodeNumber.flatMap { $0 > 0 ? $0 : nil }

        if !series.isEmpty, let episode {
            return "\(MediaText.clean(series)) · 第 \(episode) 集"
        }

        if !series.isEmpty, record.title.trimmingCharacters(in: .whitespaces).isEmpty {
            return MediaText.clean(series)
        }

        if let episode, MediaText.looksLikeFileName(record.title) {
            return "\(MediaText.seriesTitle(from: record.title)) · 第 \(episode) 集"
        }

        return MediaText.clean(record.title)
    }

    /// 副标题和 Windows 的 `MediaText.RecordSub` 一致：
    /// 「S05E01 · 还剩 24:15」，没有季集号就只写「还剩 24:15」/「已看完」。
    ///
    /// 剩余时间永远显示：只给百分比看不出是哪一集，也判断不出还要看多久。
    private var recordSub: String {
        var parts: [String] = []
        if let episode = record.episodeNumber, episode > 0 {
            if let season = record.seasonNumber, season >= 0 {
                parts.append(String(format: "S%02dE%02d", season, episode))
            } else {
                parts.append(String(format: "E%02d", episode))
            }
        }

        let left = record.durationSeconds - record.positionSeconds
        if record.durationSeconds <= 0 {
            parts.append(record.positionSeconds > 0
                         ? "已看到 \(MediaText.duration(Double(record.positionSeconds)))"
                         : "时长未知")
        } else {
            parts.append(record.progress >= 0.98
                         ? "已看完"
                         : "还剩 \(MediaText.duration(Double(max(0, left))))")
        }

        return parts.joined(separator: " · ")
    }
}

/// 「我的媒体」卡片：服务器可选择生成海报墙，其余保留原封面。
struct LibraryCard: View {
    @EnvironmentObject private var state: AppState
    @State private var generated: NSImage?
    @State private var generatedKey: LibraryCoverStore.Key?

    let library: MediaLibrary
    let arts: [String?]
    /// 用户起的显示名；nil = 服务器原名。别名已经清洗过，这里不再过 clean。
    var displayTitle: String? = nil
    /// 卡片下方的来源名：只在当前可见范围里真的重名时由调用方给值，
    /// nil 时留空占位，保证同一行卡片底部对齐。
    var sourceName: String? = nil
    /// 卡片尺寸；默认是首页一行的 300×150（和「继续观看」卡一致），
    /// 「我的媒体」整页清单传更小的 280×147。
    var width: CGFloat = 300
    var height: CGFloat = 150
    /// 随机播放按钮（设置开关开了才传）；放在卡片主 Button 外面，不跟它抢点击。
    var onShuffle: (() -> Void)? = nil
    /// 正在挑选中：按钮换成转圈指示器，用户知道点上了、也不用再点。
    var isShuffling: Bool = false
    /// 网盘媒体库由 catalog 直接提供的素材；非 nil 时封面合成不再查询 MediaCore。
    var catalogArtwork: LibraryCoverStore.ArtworkPaths? = nil
    var onTap: () -> Void

    private var collage: LibraryCollageOptions {
        state.settings.libraryCollages[library.sourceId] ?? LibraryCollageOptions()
    }
    /// 调用方传进来的显示名（别名或清洗过的原名）；没传就用服务器原名。
    private var titleText: String { displayTitle ?? library.title }
    private var collageKey: LibraryCoverStore.Key? {
        guard collage.enabled else { return nil }
        let explicitArtwork = (catalogArtwork?.isEmpty == false) ? catalogArtwork : nil
        if explicitArtwork == nil {
            guard !state.pendingConnections.contains(library.sourceId),
                  state.connections.contains(where: { $0.id == library.sourceId && $0.ok })
            else { return nil }
        }
        // 别名必须进封面生成链路：拼图卡上烙的库名和卡片文字层必须是同一个。
        // 核心不再拼「· 源名」，封面只烙库名（别名优先，否则清洗过的原名）。
        let title = displayTitle.flatMap { $0.isEmpty ? nil : $0 }
            ?? MediaText.clean(library.title)
        let availability = (state.core != nil ? 1 : 0)
            + (state.connections.contains(where: { $0.id == library.sourceId && $0.ok }) ? 2 : 0)
        return LibraryCoverStore.Key(sourceID: library.sourceId, libraryID: library.id,
            title: title, style: collage.style, connection: state.connectionSerial,
            refresh: state.homeRefreshSerial, artwork: explicitArtwork, availability: availability)
    }
    private var generatedCover: NSImage? {
        guard collage.enabled, generatedKey == collageKey else { return nil }
        return generated
    }
    /// Plex 关闭「生成海报墙」后的统一回退图（打包在 Contents/Resources）。
    private static let plexFallback: NSImage? = {
        guard let url = Bundle.main.url(forResource: "plex-library-fallback",
                                        withExtension: "png") else { return nil }
        return NSImage(contentsOf: url)
    }()
    private var plexFallbackCover: NSImage? {
        guard !collage.enabled,
              state.settings.sources.first(where: { $0.id == library.sourceId })?.kind == "plex"
        else { return nil }
        return Self.plexFallback
    }
    private var cover: String? {
        guard let poster = library.posterPath, !poster.isEmpty else { return nil }
        return poster
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 7) {
            ZStack(alignment: .bottomTrailing) {
                Button(action: onTap) {
                    ZStack(alignment: .bottomLeading) {
                        if let generatedCover {
                            Image(nsImage: generatedCover).resizable().scaledToFill()
                        } else if let plexFallbackCover {
                            Image(nsImage: plexFallbackCover).resizable().scaledToFill()
                        } else {
                            HStack(spacing: 0) {
                                if let cover {
                                    PosterImage(path: cover, title: titleText)
                                } else if arts.isEmpty {
                                    Palette.gradient(for: library.id)
                                } else {
                                    ForEach(Array(arts.enumerated()), id: \.offset) { _, art in
                                        PosterImage(path: art, title: titleText)
                                    }
                                }
                            }
                        }
                    }
                    // 2:1，首页一行和「继续观看」卡一致（300×150）；合集自己渲的
                    // 封面也是这个比例，「我的媒体」清单传更小的尺寸。
                    .frame(width: width, height: height)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(titleText)
                .help(titleText)

                if let onShuffle {
                    Button(action: onShuffle) {
                        ZStack {
                            if isShuffling {
                                ProgressView()
                                    .controlSize(.small)
                            } else {
                                Image(systemName: "shuffle")
                                    .font(.system(size: 14, weight: .semibold))
                                    .foregroundStyle(Color.white.opacity(0.95))
                            }
                        }
                        .frame(width: 36, height: 36)
                        .background(Color.black.opacity(0.55), in: Circle())
                    }
                    .buttonStyle(.plain)
                    .disabled(isShuffling)
                    .help(isShuffling ? "正在随机挑选…" : "随机播放")
                    .padding(12)
                }
            }

            // 图上不再写字；合集封面自身带标题，没生成合集时在下面补小标题。
            // opacity 0 也保留高度，生成封面后卡片高度不跳。
            Text(titleText)
                .font(.system(size: 12.5, weight: .medium))
                .foregroundStyle(Theme.text)
                .lineLimit(1)
                .frame(width: width, alignment: .leading)
                .opacity(generatedCover == nil ? 1 : 0)

            // 来源和确切总数共用副标题，空串也占住这一行高度。
            let count = homeCountText(library.itemCount, hasMoreAction: false)
            Text([sourceName, count.map { "\($0) 条" }].compactMap { $0 }.joined(separator: " · "))
                .font(.system(size: 10.5))
                .foregroundStyle(Theme.faint)
                .lineLimit(1)
                .frame(width: width, height: 14, alignment: .leading)
        }
        .task(id: collageKey) { await loadCollage() }
    }

    private func loadCollage() async {
        generated = nil
        generatedKey = nil
        guard let key = collageKey, let core = state.core else { return }
        // Failed requests are not cached. Retry once, then retain the original art.
        for attempt in 0..<2 {
            guard !Task.isCancelled, collageKey == key else { return }
            let image = await LibraryCoverStore.shared.cover(key: key, core: core)
            guard !Task.isCancelled, collageKey == key else { return }
            if let image {
                generatedKey = key
                generated = image
                return
            }
            if attempt == 0 {
                do { try await Task.sleep(nanoseconds: 1_000_000_000) }
                catch { return }
            }
        }
    }
}
// MARK: - 小零件

struct ProgressBar: View {
    let value: Double
    var height: CGFloat = 4
    /// 填充色；选集卡高亮时用白色，别和强调色的描边混在一起。
    var tint: Color = Theme.accent
    /// 轨道色；白条要配深一点的轨道才看得清。
    var track: Color = Theme.chip

    var body: some View {
        GeometryReader { geo in
            ZStack(alignment: .leading) {
                track
                tint
                    .frame(width: geo.size.width * min(1, max(0, value)))
            }
        }
        .frame(height: height)
    }
}

/// 空态：一个图标 + 一句说明。
struct EmptyState: View {
    let icon: String
    let title: String
    var hint: String?

    var body: some View {
        VStack(spacing: 8) {
            Image(systemName: icon)
                .font(.system(size: 28))
                .foregroundStyle(Theme.line)
            Text(title)
                .font(.system(size: 14))
                .foregroundStyle(Theme.muted)
            if let hint {
                Text(hint)
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

/// 横向卡片行：触控板横滑 / 拖滚动，鼠标停上来才浮出左右箭头，
/// 和 Windows 的 `HorizontalRow` 行为一致。
///
/// 行内只物化视口里的卡（LazyHStack）：一行 12 张卡不再整行全量构建。
/// 翻页 / 跳段因此不走 `scrollTo(id)`（惰性行里未物化的项够不到），
/// 统一找行底的 NSScrollView 直接设偏移（见 RowJumpBridge），
/// 项索引仍按等宽步长换算，翻页基准不变。
struct HorizontalRow<Item: Identifiable, Content: View>: View {
    let items: [Item]
    /// 一项占的横向步长（卡宽 + 间距），用来算一屏能放几张。
    var itemWidth: CGFloat
    var spacing: CGFloat = 16
    /// 外部要求跳到某一项：换 `jumpToken` 就会滚过去（选集快捷段用）。
    var jumpID: Item.ID? = nil
    var jumpToken: Int = 0
    @ViewBuilder var content: (Item) -> Content

    @State private var index = 0
    @State private var hovering = ProcessInfo.processInfo.environment["DVPLAYER_ARROWS"] == "1"
    /// 卡的自然高度（量第一张物化的卡取最大值）：惰性行在这个嵌套里
    /// （竖向 ScrollView → 详情正文）首轮量出的行高会停在一个偏小的值、
    /// 不随卡高更新，行容器比卡矮就把卡底（集号/标题行）裁掉。
    /// 量到后显式定行高，行容器永远装得下整卡。
    @State private var contentHeight: CGFloat = 0
    /// 箭头翻页的目标偏移 + 代号：和选集跳段同一套 NSScrollView 偏移机制。
    @State private var arrowTargetX: CGFloat = 0
    @State private var arrowToken = 0

    /// 整行内容宽度：LazyHStack 只物化视口里的卡，滚动范围要显式定宽，
    /// 不然滚不到最后一张（也是端点箭头显隐的判据）。
    private var contentWidth: CGFloat {
        guard !items.isEmpty else { return 0 }
        return CGFloat(items.count) * max(itemWidth, 1) - spacing
    }

    var body: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            LazyHStack(alignment: .top, spacing: spacing) {
                ForEach(items) { item in
                    // fixedSize 纵向：卡在任何提议下都取自然高。否则首趟
                    // 在有界提议里被压矮的高度会被量进取而把行钉死。
                    content(item)
                        .id(item.id)
                        .fixedSize(horizontal: false, vertical: true)
                        .background(alignment: .topLeading) {
                            GeometryReader { g in
                                Color.clear
                                    .onAppear {
                                        let h = g.size.height
                                        if h > contentHeight { contentHeight = h }
                                    }
                            }
                        }
                }
            }
            .frame(width: contentWidth, alignment: .leading)
            // 量到卡高后显式定行高：惰性容器首轮量出的行高不可信（见
            // `contentHeight` 注释），不显式定就会裁掉卡底。
            .frame(height: contentHeight > 0 ? contentHeight : nil)
            .padding(.vertical, 2)
        }
        .background(RowWheelBridge())
        .background(RowOffsetBridge { x, _ in
            // move() 翻页仍以 index 为锚：从真实偏移同步，触控板滚之后
            // 再点箭头就从当前位置接着翻，端点箭头也按真实位置显隐。
            let step = max(itemWidth, 1)
            index = min(max(0, Int((x + step / 2) / step)), max(0, items.count - 1))
        })
        .overlay {
            GeometryReader { geo in
                let perPage = max(1, Int(geo.size.width / max(itemWidth, 1)))
                let scrollable = contentWidth > geo.size.width + 1

                // 内容一屏放得下就不出箭头；箭头和整行垂直居中。
                HStack {
                    if hovering && scrollable && index > 0 {
                        arrow("chevron.left") { move(by: -perPage) }
                    }
                    Spacer()
                    if hovering && scrollable && index < items.count - 1 {
                        arrow("chevron.right") { move(by: perPage) }
                    }
                }
                .padding(.horizontal, 2)
                .frame(width: geo.size.width, height: geo.size.height)
            }
        }
        .onHover { hovering = $0 }
        .onChange(of: items.count) { _ in index = 0 }
        // SwiftUI 的 scrollTo 在「卡片刚插进来」这一轮会静默失效，
        // 选集跳段直接拿底下的 NSScrollView 定偏移。
        .background(RowJumpBridge(targetX: jumpTargetX, token: jumpToken))
        // 箭头翻页走同一机制，带缓动（原来是 scrollTo + 0.26s ease-out）。
        .background(RowJumpBridge(targetX: arrowTargetX, token: arrowToken,
                                  animated: true))
    }

    /// 跳段目标卡在行里的横向位置（按等宽步长算）。
    private var jumpTargetX: CGFloat {
        guard let jumpID,
              let index = items.firstIndex(where: { $0.id == jumpID }) else { return 0 }
        return CGFloat(index) * itemWidth
    }

    private func move(by delta: Int) {
        guard !items.isEmpty else { return }
        let target = min(max(0, index + delta), items.count - 1)
        guard target != index else { return }
        index = target
        arrowTargetX = CGFloat(target) * max(itemWidth, 1)
        arrowToken += 1
    }

    private func arrow(_ icon: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: icon)
                .font(.system(size: 14, weight: .semibold))
                .foregroundStyle(Color.white.opacity(0.9))
                .frame(width: 34, height: 34)
                .background(Color.black.opacity(0.55), in: Circle())
                .overlay(Circle().stroke(Color.white.opacity(0.08), lineWidth: 1))
        }
        .buttonStyle(.plain)
    }
}

// 开关 DvSwitchStyle 与主题下拉 ThemedMenu 在 ThemeControls.swift。
