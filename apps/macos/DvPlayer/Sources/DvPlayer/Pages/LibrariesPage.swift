import Foundation
import SwiftUI
import DvCore

/// 一个媒体库的首页数据：库本身 + 第一页条目（用来铺横向行）。
struct LibrarySection: Identifiable {
    let library: MediaLibrary
    /// 解析后的显示名（用户别名或清洗过的服务器原名）。
    let title: String
    var items: [MediaItem]
    /// 库里条目总数（分页接口给的 total），标题右侧显示，和 Windows 的「数量 ›」一致。
    var total: Int
    var id: String { library.id }
}

/// 页面内要打开的网格：库用 items，季 / 剧 / 目录用 children。
struct BrowseTarget {
    let id: String
    let title: String
    let isLibrary: Bool
}

/// 聚焦横幅（v2「今日主推」）的一条。
struct HeroItem: Identifiable {
    let id: String
    let title: String
    let meta: String
    let overview: String?
    let chips: [String]
    let backdrop: String?
    let poster: String?
    let kind: String
    let sourceId: String
    let sourceName: String
    /// 原名（《Coward》这种）：参考图版式里副标题位置显示。
    var originalTitle: String?
    /// 只用于排序（有横版图 > 评分高），界面上不显示。
    var rating: Double = 0
    /// 未看完的记录（不在「继续观看」行里的那些旧进度）：主按钮变「继续观看 · 第 N 集」。
    var resume: PlayRecord?
}

/// 首页（docs/UI-DESIGN.md §6.3）：聚焦横幅 → 我的媒体 → 继续观看（当前源范围，
/// 「全部源」才跨源）→ 每库一行。区块顺序和 Windows 一致。
/// 源范围由 `AppState.scope` 决定：「全部源」跨源聚合，选中单源只看该源；
/// 卡片进详情 / 库网格都在这个页面里换路由，和 Windows 一样不另开窗口。
/// 首页 Hero 当前帧已经取好的图：文字和海报 / 横版图靠它同帧切换。
private struct HeroArtwork {
    var poster: NSImage?
    var backdrop: NSImage?
}

struct LibrariesPage: View {
    @EnvironmentObject private var state: AppState

    @State private var sections: [LibrarySection] = []
    /// 「我的媒体」的库卡清单。自检 `DVPLAYER_MY_MEDIA=1` 直接打开。
    @State private var showingMyMediaWall =
        ProcessInfo.processInfo.environment["DVPLAYER_MY_MEDIA"] == "1"
    /// 「我的媒体」的管理面板。自检 `DVPLAYER_MANAGE_MEDIA=1` 直接打开。
    @State private var managingLibraries =
        ProcessInfo.processInfo.environment["DVPLAYER_MANAGE_MEDIA"] == "1"
    /// 载入 sections 时的配置版本：用户在面板里改过就重拉。
    @State private var loadedHomeLibraryRevision = -1
    /// 正在随机挑选的库 id：按钮转圈 + 挡住连点（nil = 没在挑）。
    @State private var shufflingLibrary: String?
    @State private var heroes: [HeroItem] = []
    @State private var heroIndex = 0
    /// 当前帧已经取好的图。切帧时先取图，取到后和 `heroIndex` 一起更新，
    /// 不再让文字先渲染、图片随后异步补上。
    @State private var heroArt = HeroArtwork()
    /// 逻辑上的目标帧：连点箭头时按它累加，图片还在路上也不会退回去。
    @State private var heroTarget = 0
    /// 取图请求代号：切得快时只认最后一次，旧的加载结果直接丢掉。
    @State private var heroLoadToken = 0
    /// 换池请求代号：和取帧分开，用户切帧不会把在途的换池悄悄取消。
    @State private var heroPoolToken = 0
    /// 用户手动点过箭头 / 圆点。之后补齐只能原地合并，不能重排池子。
    @State private var heroStepped = false
    @State private var loading = true
    @State private var browseTarget: BrowseTarget?
    @State private var detailId: String?
    /// 详情关掉后 +1：让库网格重拉已加载页（进度 / 收藏会变），筛选和滚动不动。
    @State private var browseRefresh = 0
    /// 截图巡检：`DVPLAYER_HERO_HOVER=1` 强制显示横幅左右箭头（平时只在悬停时出现）。
    @State private var heroHovering =
        ProcessInfo.processInfo.environment["DVPLAYER_HERO_HOVER"] == "1"
    /// 箭头是否显示。和 `heroHovering` 分开：鼠标离开横幅后**延迟**再隐藏，
    /// 父级 onHover 因子按钮插入 / 移出闪一下 false 时，箭头不会当场消失。
    @State private var heroArrowsVisible =
        ProcessInfo.processInfo.environment["DVPLAYER_HERO_HOVER"] == "1"
    /// 鼠标就在箭头上时也算「悬停」，这是最可靠的保持条件。
    @State private var heroLeftArrowHovering = false
    @State private var heroRightArrowHovering = false
    /// 延迟隐藏箭头的任务：新的 hover 进来时取消上一次。
    @State private var heroHideTask: Task<Void, Never>?
    /// 这份页面状态属于哪个范围：切源时要把详情 / 网格清掉。
    @State private var loadedScopeKey: String?
    /// 上次加载时的连接代号：重连后库数据要重新拉。
    @State private var loadedGeneration = -1
    /// 顶栏刷新按钮的代号：变了就换随机盐重排今日主推。
    @State private var loadedRefreshSerial = 0
    @State private var refreshSalt = ""
    /// Hero 详情补齐任务：换源 / 重新加载时取消上一个。
    @State private var heroUpgradeTask: Task<Void, Never>?

    // MARK: - 当前范围

    private var isAll: Bool { state.isAllScope }

    /// 继续观看：源范围只显示当前源的记录（选了「飞牛影视」还混进 SMB 的记录
    /// 很怪，用户反馈）；「全部源」时才跨源聚合（§6.3，与 Windows 一致）。
    private var continueRecords: [PlayRecord] {
        state.records
            .filter { isAll || $0.sourceId == state.scope }
            .filter { $0.durationSeconds <= 0 || Double($0.positionSeconds) < Double($0.durationSeconds) * 0.98 }
            .sorted { ($0.lastPlayed ?? 0) > ($1.lastPlayed ?? 0) }
            .prefix(20)
            .map { $0 }
    }

    /// 当前范围的全量库（含已隐藏）；首页只渲染其中未隐藏的。
    private var rawLibraries: [MediaLibrary] {
        isAll ? state.libraries : state.libraries(of: state.scope)
    }

    private var resolvedLibraries: [ResolvedHomeLibrary] {
        HomeLibraries.resolveGrouped(rawLibraries, config: state.settings.homeLibraries)
    }

    private var visibleLibraries: [ResolvedHomeLibrary] {
        resolvedLibraries.filter { !$0.hidden }
    }

    /// 用当前配置（顺序 / 别名 / 隐藏）投影已加载的 sections：
    /// 面板里改完立刻生效，不用等网络回来；新取消隐藏的库等重拉后再出现。
    private var renderedSections: [LibrarySection] {
        let byId = Dictionary(sections.map { ($0.library.id, $0) },
                              uniquingKeysWith: { first, _ in first })
        return visibleLibraries.compactMap { item in
            guard let section = byId[item.id] else { return nil }
            return LibrarySection(library: item.library, title: item.title,
                                  items: section.items, total: section.total)
        }
    }

    private var currentHero: HeroItem? {
        heroes.indices.contains(heroIndex) ? heroes[heroIndex] : heroes.first
    }

    /// 导航栏玻璃「透出 Hero」读的那张图（§6.6）：横幅当前帧的横版图 / 海报。
    private var currentArt: String? {
        guard let hero = currentHero else { return nil }
        return hero.backdrop ?? hero.poster
    }

    var body: some View {
        ZStack {
            if let target = browseTarget {
                BrowseView(scopeId: target.id, title: target.title,
                           isLibrary: target.isLibrary,
                           refreshToken: browseRefresh,
                           onBack: { self.browseTarget = nil },
                           onOpen: { self.detailId = $0 })
                    .transition(.opacity)
            } else if showingMyMediaWall {
                myMediaWall
                    .transition(.opacity)
            } else {
                home
                    .transition(.opacity)
            }

            // 详情**叠在**列表上面，不要替掉它：换成 if/else 分支会把 BrowseView
            // 从视图树里摘掉，@State 跟着销毁，返回后分类、排序、分页和滚动位置
            // 全回到默认值（选了「电影」再点进详情，回来又变成「全部」）。
            if let detailId {
                DetailPage(itemId: detailId, onBack: {
                    self.detailId = nil
                    self.browseRefresh &+= 1
                })
                // 换片时重建：否则会沿用上一部上溯后的 resolvedId。
                .id(detailId)
                .transition(.opacity)
                .zIndex(1)
            }
        }
        // 库列表是 refresh() 里后到的：核心就绪那一刻它可能还是空的。
        // 只按 core 是否为空重载，会先画出一个空首页，之后 libraries 到了也不再拉。
        .task(id: "\(state.scope)|\(state.core == nil)|\(state.libraries.count)|\(state.homeRefreshSerial)|\(state.homeLibraryRevision)") {
            await load()
        }
        .sheet(isPresented: $managingLibraries) {
            MyMediaSheet(scope: state.scope, isAll: isAll) { library, title in
                managingLibraries = false
                browseTarget = BrowseTarget(id: library.id, title: title, isLibrary: true)
            }
            .environmentObject(state)
        }
        .task(id: heroes.count) { await rotateHero() }
        // 截图巡检：`DVPLAYER_HERO_NEXT=N` 自动点 N 次「下一张」，验证翻页连续。
        .task { await debugStepHero() }
        .onAppear {
            state.railArtwork = currentArt
            AmbientTint.apply(currentArt, to: $state.heroTint)
        }
        .onChange(of: currentArt) { art in
            state.railArtwork = art
            AmbientTint.apply(art, to: $state.heroTint)
        }
        .onDisappear {
            state.railArtwork = nil
            AmbientTint.apply(nil, to: $state.heroTint)
        }
    }

    // MARK: - 首页骨架

    private var home: some View {
        GeometryReader { geo in
            PageScroll {
                LazyVStack(alignment: .leading, spacing: Theme.sectionGap) {
                    if !heroes.isEmpty, let hero = currentHero {
                        // 切帧时文字和图片由同一份 `heroArt` 驱动，整块直接换，
                        // 不做半截动画：不会出现文字先到、图后到。
                        heroBanner(hero, height: heroHeight(geo.size.height), art: heroArt)
                    }

                    // 「我的媒体」拼图卡：和 Windows 一样排在横幅和继续观看之间。
                    // 全部隐藏时也要留着栏目头，否则用户再也点不到「管理」。
                    if !rawLibraries.isEmpty {
                        librariesBlock
                    }

                    if !continueRecords.isEmpty {
                        continueBlock
                    }

                    ForEach(renderedSections) { section in
                        sectionBlock(section)
                    }

                    // 首屏还没内容：连接中 / 正在读库时只留中间的加载动画，
                    // 不要同时压一张「接入第一个媒体库」的引导卡。
                    if continueRecords.isEmpty, heroes.isEmpty, sections.isEmpty,
                       rawLibraries.isEmpty,
                       !loading, emptyHint == nil, !awaitingLibraries {
                        emptyArea
                            .padding(.top, 24)
                    }
                }
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.top, 12)
                .padding(.bottom, 48)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .overlay(alignment: .center) {
                // 已经有内容（比如「继续观看」）就别在页面中间再浮一个转圈：
                // 库行会自己补齐。只有整页真的空着时才显示加载 / 状态文字。
                let nothingYet = continueRecords.isEmpty && heroes.isEmpty
                if nothingYet, (loading || awaitingLibraries), sections.isEmpty {
                    ProgressView().controlSize(.large)
                } else if nothingYet, sections.isEmpty, let hint = emptyHint {
                    VStack(spacing: 10) {
                        if hint.spinner {
                            ProgressView().controlSize(.small)
                        }
                        Caption(text: hint.text, size: 13)
                    }
                }
            }
            // Hero 池一变：先把当前帧的图取好（文字与图同帧），
            // 再把整池图塞进 PosterStore 缓存，切换时命中更快。
            .task(id: heroes.map(\.id).joined(separator: ",")) {
                await prefetchHeroArtwork()
            }
        }
    }

    /// Hero 池变化后：先把当前这张的图取好并设为当前帧，再后台环绕预取其余。
    private func prefetchHeroArtwork() async {
        guard !heroes.isEmpty else { return }
        let count = heroes.count
        let start = min(max(heroIndex, 0), count - 1)

        // 当前帧先就位：heroes 被详情数据替换时，别让文字先换、图后到。
        // 正在切换（目标帧和显示帧不一致）时不动，免得把用户那一下顶掉。
        if heroTarget == heroIndex {
            heroLoadToken += 1
            let token = heroLoadToken
            let current = await loadHeroArt(heroes[start])
            guard token == heroLoadToken, heroIndex == start, heroTarget == heroIndex else {
                return
            }
            heroArt = current
        }

        // 其余图后台预热，只进缓存，不动当前帧。
        for offset in 1..<count {
            if Task.isCancelled { return }
            _ = await loadHeroArt(heroes[(start + offset) % count])
        }
    }

    /// 取一帧 Hero 需要的海报 + 横版图（宽 1600，和显示时一致，缓存键能对上）。
    private func loadHeroArt(_ item: HeroItem) async -> HeroArtwork {
        guard let core = state.core else { return HeroArtwork() }
        async let poster = PosterStore.shared.image(path: item.poster, core: core,
                                                    proxy: state.settings.tmdbProxy,
                                                    width: 1600)
        async let backdrop = PosterStore.shared.image(path: item.backdrop, core: core,
                                                      width: 1600)
        return HeroArtwork(poster: await poster, backdrop: await backdrop)
    }

    /// 换一池 Hero：先取好当前帧的图，再和池子、当前帧一起换。
    /// 不这么做的池替换（详情补齐 / 刷新 / 换源）会出现新标题配旧图，
    /// 而且是上一部片的图。
    private func applyHeroPool(_ pool: [HeroItem], keeping id: String? = nil) async {
        guard !pool.isEmpty else {
            heroPoolToken += 1
            heroLoadToken += 1
            heroes = []
            heroIndex = 0
            heroTarget = 0
            heroArt = HeroArtwork()
            return
        }

        let index = id.flatMap { keep in pool.firstIndex(where: { $0.id == keep }) } ?? 0
        heroPoolToken += 1
        let token = heroPoolToken
        let art = await loadHeroArt(pool[index])
        guard token == heroPoolToken, !Task.isCancelled else { return }

        // await 期间用户可能点了下一张：按用户此刻想看的帧重新定位，
        // 别用 await 前的 keeping 把横幅顶回去。
        let desiredId = (heroTarget != heroIndex && heroes.indices.contains(heroTarget))
            ? heroes[heroTarget].id : currentHero?.id
        let finalIndex = desiredId.flatMap { want in
            pool.firstIndex(where: { $0.id == want })
        } ?? index
        let finalArt = finalIndex == index ? art : await loadHeroArt(pool[finalIndex])
        guard token == heroPoolToken, !Task.isCancelled else { return }

        // 池子落地时让在途的取帧结果失效：它算的是旧池的 index。
        heroLoadToken += 1
        heroes = pool
        heroIndex = finalIndex
        heroTarget = finalIndex
        heroArt = finalArt
    }

    /// 横幅高度 ≈ 视口 52%，夹在 320–520（§6.4）。
    private func heroHeight(_ viewport: CGFloat) -> CGFloat {
        min(520, max(320, viewport * 0.52))
    }

    /// 源已连上、核心就绪，但这一轮的库列表还没读回来（`refresh()` 尚未结束）。
    /// 这段时间首页应该显示加载动画，而不是「接入第一个媒体库」。
    private var awaitingLibraries: Bool {
        state.hasSources && state.core != nil && !state.librariesLoaded
    }

    /// 首页还没内容时解释一下：连接中 / 这个源离线 / 读库失败 / 没有源。
    /// 不能只看 `core == nil`：多个源里只有一个离线时，core 仍然非空，
    /// 点那个离线源会得到一个空首页。
    private var emptyHint: (text: String, spinner: Bool)? {
        if state.connecting {
            return ("正在连接媒体源…", true)
        }

        if state.core == nil {
            if !state.hasSources {
                // 一个源都没有：页面中间的引导卡负责，不再叠一条状态文字。
                return nil
            }
            if let error = state.coreError {
                return (error, false)
            }
            return ("媒体源没有连上，去「服务器」检查一下。", false)
        }

        if !isAll {
            let connection = state.connections.first { $0.id == state.scope }
            if state.pendingConnections.contains(state.scope) {
                return ("正在连接媒体源…", true)
            }
            if connection == nil {
                return ("这个源已经不在服务器列表里了。", false)
            }
            if connection?.ok == false {
                return ("这个源没有连上，去「服务器」检查地址或账号。", false)
            }
        }

        // 已经连上、只是库列表还没回来（其它源还在连，refresh 还没跑完）。
        if state.connecting {
            return ("正在读取媒体库…", true)
        }

        if let error = state.coreError {
            return (error, false)
        }

        return nil
    }

    /// 全空引导卡：一个库都没有（刚装好、或所有源都没库）时的第一步。
    private var emptyArea: some View {
        VStack(spacing: 14) {
            Image(systemName: "play.tv")
                .font(.system(size: 34))
                .foregroundStyle(Theme.line)
            Text("接入第一个媒体库")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Theme.text)
            Caption(text: "添加 Emby / Jellyfin / 飞牛 / SMB 服务器，海报墙立刻长出来。", size: 12.5)

            Button {
                state.page = .sources
            } label: {
                Text("去添加服务器")
                    .font(.system(size: 13.5, weight: .medium))
                    .foregroundStyle(Theme.onAccent)
                    .padding(.horizontal, 18)
                    .frame(height: 36)
                    .background(Theme.accent, in: Capsule())
            }
            .buttonStyle(.plain)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 56)
        .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusCard))
        .overlay(
            RoundedRectangle(cornerRadius: Theme.radiusCard)
                .stroke(Theme.hairline, lineWidth: 1)
        )
    }

    // MARK: - 聚焦横幅

    /// 版式（2026-12-01 用户给的参考图）：**左竖版海报卡 + 右侧文字**，
    /// 整块横幅用横版图虚化铺底。
    ///
    /// 以前是「整张横版图铺满 + 文字压左下角」：横幅 2.87:1、横版图 16:9，
    /// 横图铺满要上下裁一截；没有横版图时只有竖海报，被裁成一条竖直窄图，
    /// 每帧都显得怪。海报卡露出来之后，竖图有地方好好显示，横图只管氛围。
    private func heroBanner(_ item: HeroItem, height: CGFloat, art: HeroArtwork) -> some View {
        // 海报卡高度跟着横幅走，留出上下边距。
        let posterH = min(height - 56, 300)
        let posterW = (posterH / 1.5).rounded()

        return GeometryReader { geo in
            ZStack(alignment: .bottomLeading) {
            bannerBackdrop(item, backdrop: art.backdrop, poster: art.poster)
                // 换片 / 同片换了横版图路径时重建取图层：取图失败（override 为 nil）
                // 宁可显示渐变，也不要回退到上一部片留在 @State 里的图。
                .id("\(item.id)|\(item.backdrop ?? "")|\(item.poster ?? "")")

            // 文字压在左半边：海报卡占住左边，文字整体右移。
            HStack(alignment: .center, spacing: 24) {
                heroPosterCard(item, width: posterW, height: posterH, image: art.poster)
                    .id("\(item.id)|\(item.poster ?? "")")

                VStack(alignment: .leading, spacing: 9) {
                    // kicker：跨源轮播时标注这一帧来自哪台服务器。单源不标（同 Windows）。
                    if isAll, !item.sourceName.isEmpty {
                        Text(item.sourceName)
                            .font(.system(size: 11, weight: .semibold))
                            .tracking(0.8)
                            .foregroundStyle(Theme.onAccent)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 3)
                            .background(Theme.accent, in: RoundedRectangle(cornerRadius: 5))
                    }

                    Text(item.title)
                        .font(.system(size: 32, weight: .semibold))
                        .foregroundStyle(Theme.onImageText)
                        .lineLimit(2)
                        .multilineTextAlignment(.leading)

                    if let original = item.originalTitle,
                       !original.isEmpty,
                       original.caseInsensitiveCompare(item.title) != .orderedSame {
                        Text(original)
                            .font(.system(size: 15))
                            .foregroundStyle(Theme.onImageSecondary)
                            .lineLimit(1)
                    }

                    if !item.meta.isEmpty {
                        Text(item.meta)
                            .font(.system(size: 14))
                            .foregroundStyle(Theme.onImageSecondary)
                    }

                    if !item.chips.isEmpty {
                        HStack(spacing: 8) {
                            ForEach(item.chips, id: \.self) { chip in
                                bannerChip(chip)
                            }
                        }
                    }

                    if let overview = item.overview, !overview.isEmpty {
                        Text(overview)
                            .font(.system(size: 13))
                            .foregroundStyle(Theme.onImageSecondary)
                            .lineLimit(2)
                            .multilineTextAlignment(.leading)
                            .frame(maxWidth: 560, alignment: .leading)
                    }

                    HStack(spacing: 10) {
                        heroPrimaryButton(item)

                        Button {
                            openHero()
                        } label: {
                            Text("详情")
                                .font(.system(size: 13.5, weight: .medium))
                                .foregroundStyle(Theme.onImageText)
                                .padding(.horizontal, 16)
                                .frame(height: 38)
                                .background(Theme.onImagePillBg, in: Capsule())
                                .overlay(Capsule().stroke(Theme.onImageStroke, lineWidth: 1))
                        }
                        .buttonStyle(.plain)
                    }
                    .padding(.top, 6)
                }
                .frame(maxWidth: 640, alignment: .leading)

                Spacer(minLength: 0)
            }
            .padding(.horizontal, 32)
            .padding(.vertical, 28)
            // 海报 / 文字之间的空白也属于横幅：把点击挂在内容行上，
            // 内部播放 / 详情 / 箭头按钮优先，其余位置进详情。
            .contentShape(Rectangle())
            .onTapGesture { openHero() }

            if heroes.count > 1 {
                HStack(spacing: 0) {
                    ForEach(heroes.indices, id: \.self) { index in
                        Circle()
                            .fill(index == heroIndex ? Color.white.opacity(0.92)
                                                     : Color.white.opacity(0.35))
                            .frame(width: 6, height: 6)
                            // 命中区撑到 12×18（视觉大小、点间距都不变）。
                            .frame(width: 12, height: 18)
                            .contentShape(Rectangle())
                            .onTapGesture {
                                heroStepped = true
                                Task { await showHero(index) }
                            }
                    }
                }
                .frame(maxWidth: .infinity, alignment: .trailing)
                .padding(.trailing, 22)
                .padding(.bottom, 14)
            }

            // 箭头常驻在视图树里，只用 opacity / 命中开关控制显隐。
            // 以前是 `if 悬停 { 插入 Button }`：鼠标靠近时插入视图会重建
            // tracking area，父级 onHover 随即收到 false，箭头刚出现就消失，
            // 左侧那颗根本够不到。常驻后视图身份稳定，悬停不再被打断。
            //
            // 常驻必须配三条约束，否则会吃掉横幅点击 / 留下不可见焦点：
            // 1. 标签用 `.contentShape(Circle())`，命中区只留 40×40 圆钮；
            // 2. 隐藏时 `.allowsHitTesting(false)`，彻底退出鼠标命中；
            // 3. 隐藏时 `.accessibilityHidden(true)`，别让 VoiceOver /
            //    全键盘聚焦到看不见的按钮（条件渲染时本来不在树里）。
            if heroes.count > 1 {
                bannerArrow("chevron.left") { stepHero(-1) }
                    .onHover { hovering in
                        heroLeftArrowHovering = hovering
                        hovering ? showHeroArrows() : scheduleHeroArrowsHide()
                    }
                    .position(x: 36, y: geo.size.height / 2)
                    .opacity(heroArrowsVisible ? 1 : 0)
                    .allowsHitTesting(heroArrowsVisible)
                    .accessibilityHidden(!heroArrowsVisible)
                bannerArrow("chevron.right") { stepHero(1) }
                    .onHover { hovering in
                        heroRightArrowHovering = hovering
                        hovering ? showHeroArrows() : scheduleHeroArrowsHide()
                    }
                    .position(x: geo.size.width - 36, y: geo.size.height / 2)
                    .opacity(heroArrowsVisible ? 1 : 0)
                    .allowsHitTesting(heroArrowsVisible)
                    .accessibilityHidden(!heroArrowsVisible)
            }
            }
        }
        .frame(height: height)
        .clipShape(RoundedRectangle(cornerRadius: Theme.radiusCard))
        .contentShape(Rectangle())
        // 整块横幅都能点进详情；箭头 / 圆点 / 按钮是 Button，子视图手势优先。
        .onTapGesture {
            NSLog("[HeroTap] banner")
            openHero()
        }
        .onHover { hovering in
            heroHovering = hovering
            hovering ? showHeroArrows() : scheduleHeroArrowsHide()
        }
        .onDisappear {
            heroHideTask?.cancel()
            heroHideTask = nil
            // 离开页面（进详情 / 库网格）时复位：延迟隐藏的任务被取消后，
            // 若不复位，`heroArrowsVisible` 会停在 true，回到首页箭头一直亮着。
            // `DVPLAYER_HERO_HOVER=1` 是自检强制显示，复位回它的值。
            let forced = ProcessInfo.processInfo.environment["DVPLAYER_HERO_HOVER"] == "1"
            heroArrowsVisible = forced
            heroHovering = forced
            heroLeftArrowHovering = false
            heroRightArrowHovering = false
        }
    }

    /// 箭头立刻显示（鼠标进横幅 / 进箭头）。
    private func showHeroArrows() {
        heroHideTask?.cancel()
        heroHideTask = nil
        if !heroArrowsVisible {
            heroArrowsVisible = true
            NSLog("[HeroArrows] show")
        }
    }

    /// 延迟隐藏：鼠标刚离开横幅时父级可能还会闪 true，留 260ms 观察窗，
    /// 期间鼠标若落到箭头上（onHover true）就取消这次隐藏。
    private func scheduleHeroArrowsHide() {
        heroHideTask?.cancel()
        heroHideTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 260_000_000)
            guard !Task.isCancelled else { return }
            guard !heroHovering, !heroLeftArrowHovering, !heroRightArrowHovering else { return }
            if heroArrowsVisible {
                heroArrowsVisible = false
                NSLog("[HeroArrows] hide")
            }
        }
    }

    /// 左侧竖版海报卡：整张海报等比装进，不裁切（参考图的做法）。
    private func heroPosterCard(_ item: HeroItem, width: CGFloat, height: CGFloat,
                                image: NSImage?) -> some View {
        ZStack {
            if let poster = item.poster, !poster.isEmpty {
                AmbientArtwork(url: poster, corner: 10, fallbackText: item.title,
                               overrideImage: image)
            } else {
                Palette.gradient(for: item.title)
                Text(Palette.initial(for: item.title))
                    .font(.system(size: 40, weight: .semibold))
                    .foregroundStyle(.white.opacity(0.18))
            }
        }
        .frame(width: width, height: height)
        // 海报卡整块都算命中：等比缩放留白时，空白也交给横幅的点击。
        .contentShape(Rectangle())
        .onTapGesture { openHero() }
        .clipShape(RoundedRectangle(cornerRadius: 10))
        .shadow(color: .black.opacity(0.45), radius: 18, y: 8)
    }

    /// 横幅底：有横版图就整张清晰铺满（用户 2026-12-02：有大图不能糊）；
    /// 只有竖海报时才虚化当氛围——竖图铺满会被裁成一条窄图，
    /// 完整海报已经在左侧卡片里露出来了。
    private func bannerBackdrop(_ item: HeroItem, backdrop: NSImage?, poster: NSImage?) -> some View {
        ZStack {
            if let backdropPath = item.backdrop, !backdropPath.isEmpty {
                // Hero 铺满整窗宽：上限提到 1600，别被网格缩略图的 640 夹糊。
                PosterImage(path: backdropPath, title: item.title, maxWidth: 1600,
                            overrideImage: backdrop)
            } else {
                // 没有横版图时拿竖海报虚化铺底：这里必须用**这一帧**的海报，
                // 否则视图会先留着上一帧的 @State 图，看起来又是图慢半拍。
                AmbientArtwork(url: item.poster,
                               corner: 0,
                               fallbackText: item.title,
                               blurOnly: true,
                               overrideImage: poster)
            }

            // 左侧压暗：文字区从 78% 降到中间 30%，右边留出画面。
            LinearGradient(stops: [
                .init(color: Color(hex: 0x0A0A0E, alpha: 0.86), location: 0),
                .init(color: Color(hex: 0x0A0A0E, alpha: 0.55), location: 0.42),
                .init(color: Color(hex: 0x0A0A0E, alpha: 0.12), location: 0.75),
            ], startPoint: .leading, endPoint: .trailing)

            LinearGradient(colors: [.clear, Color(hex: 0x0A0A0E, alpha: 0.35)],
                           startPoint: .top, endPoint: .bottom)
        }
    }

    private func bannerChip(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 11.5))
            .foregroundStyle(Theme.onImageSecondary)
            .padding(.horizontal, 8)
            .padding(.vertical, 3)
            .background(Theme.onImagePillBg,
                        in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
            .overlay(
                RoundedRectangle(cornerRadius: Theme.radiusBadge)
                    .stroke(Theme.onImageStroke, lineWidth: 1)
            )
    }

    /// 主按钮：有进度出「继续观看 · 第 N 集」，否则「播放」；
    /// 剧集且没有任何进度时先落详情让人选集。
    private func heroPrimaryButton(_ item: HeroItem) -> some View {
        Button {
            heroPlay(item)
        } label: {
            HStack(spacing: 7) {
                Image(systemName: item.resume != nil ? "play.circle.fill" : "play.fill")
                    .font(.system(size: item.resume != nil ? 16 : 12))
                Text(heroPlayLabel(item))
                    .font(.system(size: 13.5, weight: .semibold))
            }
            .foregroundStyle(Theme.inkButtonFg)
            .padding(.horizontal, 18)
            .frame(height: 38)
            .background(Theme.inkButton, in: Capsule())
        }
        .buttonStyle(.plain)
    }

    private func heroPlayLabel(_ item: HeroItem) -> String {
        guard let resume = item.resume else { return "播放" }
        if let episode = resume.episodeNumber, episode > 0 {
            return "继续观看 · 第 \(episode) 集"
        }
        return "继续观看"
    }

    private func heroPlay(_ item: HeroItem) {
        if let resume = item.resume {
            PlayerLauncher.shared.play(record: resume)
            return
        }
        // 剧集从第 1 集播这件事交给详情页（它才知道哪集没看完、怎么连播）；
        // 电影 / 单文件直接起播。
        guard item.kind != "tv" else {
            openHero()
            return
        }
        PlayerLauncher.shared.play(itemId: item.id, startSeconds: nil)
    }

    private func bannerArrow(_ icon: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: icon)
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Theme.onImageText)
                .frame(width: 40, height: 40)
                .background(Theme.onImagePillBg, in: Circle())
                // 命中区严格等于圆钮：`.position` 之后别让按钮的布局框扩大。
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
    }

    /// 切到下一帧：先取目标帧的图，取到后和 `heroIndex` 一起更新。
    /// 图没就绪前文字也不动，避免「右侧文字先换、左侧图和背景一秒后才到」。
    private func stepHero(_ delta: Int) {
        guard !heroes.isEmpty else { return }
        heroStepped = true
        Task { await advanceHero(delta) }
    }

    /// 按逻辑目标帧前进 / 后退，连点时不会因为图还没到而退回去。
    private func advanceHero(_ delta: Int) async {
        guard !heroes.isEmpty else { return }
        let target = (heroTarget + delta + heroes.count) % heroes.count
        await showHero(target)
    }

    /// 取好目标帧的图后，一次性更新图和文字（同一个状态批次）。
    private func showHero(_ target: Int) async {
        guard heroes.indices.contains(target) else { return }
        let item = heroes[target]
        heroTarget = target

        heroLoadToken += 1
        let token = heroLoadToken
        let began = Date()
        let art = await loadHeroArt(item)
        // 池子可能在这期间被换掉：index 已指向别的条目，按 id 丢掉过期结果。
        guard token == heroLoadToken, heroTarget == target,
              heroes.indices.contains(target), heroes[target].id == item.id else { return }

        // 图和文字同一批状态更新：SwiftUI 下一次渲染时一起换，不分开两帧。
        heroArt = art
        heroIndex = target
        let title = item.title
        NSLog("[HeroStep] pool=%ld index=%ld load=%.0fms title=%@",
              heroes.count, target, Date().timeIntervalSince(began) * 1000, title)
    }

    private func openHero() {
        guard let item = currentHero else { return }
        NSLog("[HeroOpen] id=%@ title=%@", item.id, item.title)
        detailId = item.id
    }

    /// 截图巡检：`DVPLAYER_HERO_NEXT=N` 自动按 N 次「下一张」，
    /// 用来验证翻页连续（第 N 帧的背景 / 文案跟着换）。点完停 6 秒再截图。
    private func debugStepHero() async {
        guard let raw = ProcessInfo.processInfo.environment["DVPLAYER_HERO_NEXT"],
              let count = Int(raw), count > 0 else { return }

        let wait = Double(ProcessInfo.processInfo.environment["DVPLAYER_HERO_NEXT_WAIT"] ?? "") ?? 20
        try? await Task.sleep(nanoseconds: UInt64(max(0.2, wait) * 1_000_000_000))
        for _ in 0..<count {
            guard !Task.isCancelled else { return }
            await advanceHero(1)
            try? await Task.sleep(nanoseconds: 1_200_000_000)
        }
    }

    /// 8 秒轮播，悬停暂停（§6.4）。
    private func rotateHero() async {
        guard heroes.count > 1 else { return }
        while !Task.isCancelled {
            try? await Task.sleep(nanoseconds: 8_000_000_000)
            guard !Task.isCancelled else { return }
            // 手动切换还在取图时别插一脚：否则会从 heroTarget 再 +1，
            // 把用户点的那一张顶掉。
            if heroHovering || heroTarget != heroIndex { continue }
            await advanceHero(1)
        }
    }

    // MARK: - 我的媒体

    /// 库卡：首页一行和整页清单共用。
    private func libraryCard(_ section: LibrarySection,
                             width: CGFloat = 420,
                             height: CGFloat = 220) -> some View {
        LibraryCard(library: section.library,
                    arts: section.items.prefix(3)
                        .compactMap(\.posterPath)
                        .filter { !$0.isEmpty }
                        .map { Optional($0) },
                    displayTitle: section.title,
                    width: width,
                    height: height,
                    onShuffle: state.settings.libraryShuffle ? {
                        shufflePlay(section.library.id)
                    } : nil,
                    isShuffling: shufflingLibrary == section.library.id) {
            browseTarget = BrowseTarget(id: section.library.id,
                                        title: section.title,
                                        isLibrary: true)
        }
    }

    /// 「我的媒体」整页：所有可见库的库卡清单，卡片比首页一行小。
    private var myMediaWall: some View {
        VStack(spacing: 0) {
            HStack(spacing: 10) {
                Button { showingMyMediaWall = false } label: {
                    Image(systemName: "chevron.left")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(Theme.text)
                        .frame(width: 32, height: 32)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .help("返回首页")

                Text("我的媒体")
                    .font(.system(size: 23, weight: .semibold))
                    .foregroundStyle(Theme.text)

                Spacer()

                if !renderedSections.isEmpty {
                    Text("\(renderedSections.count) 个")
                        .font(.system(size: 13))
                        .foregroundStyle(Theme.faint)
                        .padding(.trailing, 6)
                }

                if !rawLibraries.isEmpty {
                    Button("管理") { managingLibraries = true }
                        .buttonStyle(.plain)
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(Theme.accent)
                        .padding(.horizontal, 10)
                        .frame(height: 30)
                        .contentShape(Rectangle())
                }
            }
            .padding(.leading, state.contentLeading)
            .padding(.trailing, Theme.pageMargin)
            .frame(height: 56)

            Rectangle().fill(Theme.line).frame(height: 1)

            ScrollView {
                LazyVStack(alignment: .leading, spacing: Theme.sectionGap) {
                    if renderedSections.isEmpty, !loading {
                        VStack(alignment: .leading, spacing: 10) {
                            Text(visibleLibraries.isEmpty
                                 ? "所有媒体库都已隐藏"
                                 : "还没有可显示的媒体库")
                                .font(.system(size: 14, weight: .medium))
                                .foregroundStyle(Theme.muted)
                            if !rawLibraries.isEmpty {
                                Button("管理媒体库") { managingLibraries = true }
                                    .buttonStyle(.plain)
                                    .font(.system(size: 13, weight: .medium))
                                    .foregroundStyle(Theme.accent)
                            }
                        }
                        .padding(.top, 40)
                    } else if renderedSections.isEmpty {
                        ProgressView()
                            .controlSize(.small)
                            .padding(.top, 40)
                    }

                    LazyVGrid(
                        columns: [GridItem(.adaptive(minimum: 280, maximum: 280),
                                           spacing: 16, alignment: .leading)],
                        alignment: .leading,
                        spacing: 16
                    ) {
                        ForEach(renderedSections) { section in
                            libraryCard(section, width: 280, height: 147)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .padding(.top, 18)
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.bottom, 32)
            }
        }
        // 首页 hero 是沉浸式的，普通页要自己让出全局顶栏。
        .padding(.top, Theme.topBarHeight)
        .background(Theme.bg)
    }

    /// 「我的媒体」：每库一张拼图卡（库封面优先，没封面拼最近三张海报），
    /// 点卡片进库内网格。排在横幅和继续观看之间，和 Windows 一致。
    private var librariesBlock: some View {
        VStack(alignment: .leading, spacing: 11) {
            SectionTitle(text: "我的媒体",
                         trailing: rawLibraries.isEmpty ? nil : "\(rawLibraries.count)") {
                showingMyMediaWall = true
            }

            if visibleLibraries.isEmpty {
                // 全隐藏时不能把栏目一起藏掉：这里必须留一个恢复入口。
                Button { managingLibraries = true } label: {
                    HStack(spacing: 12) {
                        VStack(alignment: .leading, spacing: 3) {
                            Text("媒体库已全部隐藏")
                                .font(.system(size: 13.5, weight: .semibold))
                                .foregroundStyle(Theme.text)
                            Text("\(rawLibraries.count) 个媒体库不在首页显示")
                                .font(.system(size: 12))
                                .foregroundStyle(Theme.faint)
                        }
                        Spacer()
                        Text("管理")
                            .font(.system(size: 13))
                            .foregroundStyle(Theme.accent)
                        Image(systemName: "chevron.right")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundStyle(Theme.accent)
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 14)
                    .frame(maxWidth: 640, alignment: .leading)
                    .background(Theme.surface, in: RoundedRectangle(cornerRadius: 12))
                    .overlay(RoundedRectangle(cornerRadius: 12)
                        .stroke(Theme.line, lineWidth: 1))
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            } else {
                // 首页只留一行预览，箭头打开整页库卡清单。
                HorizontalRow(items: renderedSections, itemWidth: 436, spacing: 16) { section in
                    libraryCard(section)
                }
            }
        }
    }

    /// 随机播放：核心从库顶层随机挑一条可播条目，直接起播。
    /// 挑选要等服务器拉页（几秒），先让按钮转圈给反馈，期间再点无效。
    private func shufflePlay(_ libraryId: String) {
        guard shufflingLibrary == nil, let core = state.core else { return }
        shufflingLibrary = libraryId
        Task {
            do {
                let item = try await core.shufflePick(libraryId)
                await MainActor.run {
                    shufflingLibrary = nil
                    PlayerLauncher.shared.play(itemId: item.id, startSeconds: nil)
                }
            } catch {
                await MainActor.run {
                    shufflingLibrary = nil
                    state.showToast("随机播放失败：\(error.localizedDescription)")
                }
            }
        }
    }

    // MARK: - 继续观看 / 媒体行

    private var continueBlock: some View {
        VStack(alignment: .leading, spacing: 11) {
            SectionTitle(text: "继续观看",
                         trailing: continueRecords.isEmpty ? nil : "\(continueRecords.count)") {
                state.page = .records
            }

            HorizontalRow(items: continueRecords, itemWidth: 316) { record in
                ContinueCard(record: record,
                             sourceName: sourceName(for: record.sourceId),
                             width: 300,
                             onPlay: { PlayerLauncher.shared.play(record: record) },
                             onOpenDetail: { openDetail(record) },
                             onClear: { clearRecord(record) })
            }
        }
    }

    private func sectionBlock(_ section: LibrarySection) -> some View {
        VStack(alignment: .leading, spacing: 11) {
            // 右侧显示库里总数，点它进库内网格（和 Windows 的「57 ›」一样）。
            SectionTitle(text: section.title,
                         trailing: "\(section.total)") {
                browseTarget = BrowseTarget(id: section.library.id,
                                            title: section.title,
                                            isLibrary: true)
            }
            // 跨源首页里不同服务器可能有同名库，悬停标一下来源。
            .help(isAll ? "\(section.library.title) · \(sourceName(for: section.library.sourceId))"
                        : section.library.title)

            if section.items.isEmpty {
                Caption(text: "这个库里还没有条目。", size: 12.5)
            } else {
                HorizontalRow(items: section.items, itemWidth: 176) { item in
                    PosterCard(item: item, width: 160) {
                        open(item)
                    }
                }
            }
        }
    }

    // MARK: - 动作

    private func open(_ item: MediaItem, id: String? = nil) {
        // 和 Windows 的 OnCardClick 一致：卡片点击一律进详情页。
        detailId = id ?? item.id
    }

    /// 「继续观看」卡片点画面进详情：单集记录优先跳它所在的季，
    /// 详情页再上溯到整部剧并选中这一季；没有季 id 才退回剧 id。
    private func openDetail(_ record: PlayRecord) {
        detailId = record.parentId ?? record.seriesId ?? record.itemId
    }

    private func clearRecord(_ record: PlayRecord) {
        guard let core = state.core else { return }
        Task {
            try? await core.removeRecord(record.itemId)
            await state.refreshRecords()
            state.showToast("已清除观看记录")
        }
    }

    private func sourceName(for sourceId: String) -> String {
        state.settings.sources.first { $0.id == sourceId }?.name
            ?? state.connections.first { $0.id == sourceId }?.name
            ?? ""
    }

    // MARK: - 加载

    private func load() async {
        let all = isAll
        let scope = state.scope
        let scopeKey = all ? "all" : scope
        let generation = state.connectionSerial

        // 换了范围或重连过：上一个源的详情 / 网格键不能留在这一条上。
        if loadedScopeKey != scopeKey || loadedGeneration != generation {
            loadedScopeKey = scopeKey
            loadedGeneration = generation
            loadedRefreshSerial = state.homeRefreshSerial
            detailId = nil
            browseTarget = nil
            sections = []
            heroes = []
            heroIndex = 0
            heroTarget = 0
            heroArt = HeroArtwork()
            heroLoadToken += 1
            heroPoolToken += 1
            heroStepped = false
            // 上一条源的 Hero 补齐任务不能再往这一条上写。
            heroUpgradeTask?.cancel()
            heroUpgradeTask = nil
        } else if state.homeRefreshSerial != loadedRefreshSerial {
            // 顶栏刷新：换随机盐重排今日主推，再重拉一遍。
            loadedRefreshSerial = state.homeRefreshSerial
            refreshSalt = String(UUID().uuidString.prefix(8))
        } else if state.core != nil, state.librariesLoaded,
                  currentLibraryCount(all: all) == sections.count,
                  loadedHomeLibraryRevision == state.homeLibraryRevision,
                  state.debugDetail == nil, state.debugLibrary == nil {
            // 从详情页返回时视图会重建，`.task` 跟着再跑一遍：
            // 同一个连接、首页已经有数据，直接复用，别整库重拉一遍。
            loading = false
            return
        }

        guard let core = state.core else {
            loading = false
            return
        }

        loading = true
        defer {
            // 被取消说明换了范围 / 换连接了，新 task 会自己接管 loading 状态。
            if !Task.isCancelled {
                loading = false
            }
        }

        let resolved = HomeLibraries.resolveGrouped(
            all ? state.libraries : state.libraries(of: scope),
            config: state.settings.homeLibraries
        ).filter { !$0.hidden }
        let targetLibraries = resolved.map(\.library)
        // 首页每行默认按「添加时间」倒序，和点进库里的默认排序一致。
        // 不传排序时各家服务器默认值不一样（飞牛入库倒序、Emby 按名称）。
        let addedQuery = ListQuery(sort: "added", descending: true)

        // 各库并发取：飞牛单个库 0.8 秒，以前 for 循环串行，4 个库要等 3 秒多。
        // 核心的列表闸门限 2 路，不会把 NAS 打满。
        let pages = await withTaskGroup(of: (Int, Paged<MediaItem>?).self) { group in
            for (index, library) in targetLibraries.enumerated() {
                group.addTask {
                    (index, try? await core.items(library.id, pageSize: 12, query: addedQuery))
                }
            }
            var result = [Paged<MediaItem>?](repeating: nil, count: targetLibraries.count)
            for await (index, page) in group {
                result[index] = page
            }
            return result
        }
        // 等待期间换了范围：这一页是旧的，不能再铺上来。
        guard !Task.isCancelled, loadedScopeKey == scopeKey else { return }

        let built = zip(resolved, pages).map { item, page in
            LibrarySection(library: item.library,
                           title: item.title,
                           items: page?.items ?? [],
                           total: page?.total ?? 0)
        }

        // 换池也先取好当前帧的图再一起换：否则新标题先出现，
        // 上一池的海报 / 背景还挂在横幅上，又是一次「文字先到、图后到」。
        // 库行等横幅一起落地：首次加载 / 换源时不会先画出库行、再被横幅顶一下。
        await applyHeroPool(buildHeroPool(from: built))
        guard !Task.isCancelled, loadedScopeKey == scopeKey else { return }
        sections = built
        loadedHomeLibraryRevision = state.homeLibraryRevision
        startHeroUpgrade(built, scopeKey: scopeKey)

        // 截图巡检：直接打开某个条目 / 某个库。
        if let detail = state.debugDetail {
            detailId = detail
        } else if let library = state.debugLibrary {
            NSLog("[DebugLibrary] want=%@ have=%@", library,
                  built.map { $0.library.id }.joined(separator: ","))
            if let section = built.first(where: { $0.library.id == library }) {
                browseTarget = BrowseTarget(id: section.library.id,
                                            title: section.title,
                                            isLibrary: true)
            }
        }
    }

    private func currentLibraryCount(all: Bool) -> Int {
        let libs = all ? state.libraries : state.libraries(of: state.scope)
        return HomeLibraries.resolveGrouped(libs, config: state.settings.homeLibraries)
            .filter { !$0.hidden }
            .count
    }

    // MARK: - 今日主推取数（§6.4）

    /// 取数口径 = **库内随机**（与 Windows 一致，2026-12-01 用户定）：不取「最近添加」。
    /// 每库随机翻一页，页内随机挑有海报的非目录条目，再交给详情补齐去拿横版图。
    ///
    /// 以前取每库第一页（`sort=added`）的前几条：全部源下命中的总是那几个刚入库的
    /// 本地样片（一个海报都没有），圆点凑不满、氛围取错。
    ///
    /// 这里只做「随机挑候选」这一层；横版图 / 简介靠 `upgradeHeroes` 补。
    private func buildHeroPool(from built: [LibrarySection]) -> [HeroItem] {
        let shown = shownRecordIds()
        var candidates: [HeroItem] = []

        for section in built {
            // 每个库随机挑几条：优先用这次加载已经拿到的第一页（不用再发请求），
            // 但顺序打乱，避免「总是最新入库的那几个」。
            let picked = section.items
                .filter { !$0.isFolder && hasArt($0) }
                .filter { !shown.contains($0.id) }
                .filter { item in
                    guard let parentId = item.parentId else { return true }
                    return !shown.contains(parentId)
                }
                .shuffled()
                .prefix(heroItemsPerLibrary)
            candidates.append(contentsOf: picked.map(makeHero))
        }

        return heroSpread(dailySorted(candidates))
    }

    /// 「全部源」下先按**源**轮流各露一条（保证每个源都出现），再按顺序补满。
    /// 不设「每源 N 条」的硬上限：只有一个源有海报时，硬上限会把圆点压成两三个
    /// （用户 2026-12-01 明确否掉过）。单源范围照原顺序去重后收到上限。
    private func heroSpread(_ items: [HeroItem]) -> [HeroItem] {
        var seen = Set<String>()
        var spread: [HeroItem] = []

        func take(_ item: HeroItem) {
            guard spread.count < heroPoolSize else { return }
            guard seen.insert(normalizedTitle(item.title)).inserted else { return }
            spread.append(item)
        }

        // 单源：照原顺序取，不按源轮流（只有一个源）。
        guard isAll else {
            for item in items { take(item) }
            return spread
        }

        // 第一轮：每个源先露一条，顺序按源在列表里出现的先后。
        var sourceOrder: [String] = []
        for item in items where !sourceOrder.contains(item.sourceId) {
            sourceOrder.append(item.sourceId)
        }
        for sourceId in sourceOrder {
            if let first = items.first(where: { $0.sourceId == sourceId }) {
                take(first)
            }
        }

        // 补满：按传入顺序往后取。
        for item in items {
            guard spread.count < heroPoolSize else { break }
            take(item)
        }

        return spread
    }

    /// 每库随机取几条候选。与 Windows 的 `HeroItemsPerLibrary` 对齐。
    private var heroItemsPerLibrary: Int { 6 }

    /// 随机取样页大小（与 Windows 的 `SamplePageSize` 对齐）。
    /// 每库只挑 6 条，以前取 100 条等于让服务器白算 94 条（飞牛 1.7 秒/库）。
    private var heroSamplePageSize: Int { 24 }

    private func makeHero(_ item: MediaItem) -> HeroItem {
        var hero = heroItem(from: item)
        hero.resume = resumeRecord(for: hero.id)
        return hero
    }

    /// 「继续观看」行里露出的记录（含剧集父级 id）：这些不进主推。
    private func shownRecordIds() -> Set<String> {
        var ids = Set<String>()
        for record in continueRecords {
            ids.insert(record.itemId)
            if let parent = record.parentId { ids.insert(parent) }
        }
        return ids
    }

    /// 未看完的旧记录：给横幅主按钮「继续观看 · 第 N 集」用。
    private func resumeRecord(for itemId: String) -> PlayRecord? {
        state.records.first { record in
            guard record.itemId == itemId || record.parentId == itemId else { return false }
            guard record.durationSeconds > 0 else { return false }
            let progress = Double(record.positionSeconds) / Double(record.durationSeconds)
            return progress > 0.01 && progress < 0.98
        }
    }

    private func hasArt(_ item: MediaItem) -> Bool {
        !(item.posterPath ?? "").isEmpty
    }

    private func normalizedTitle(_ title: String) -> String {
        MediaText.clean(title).lowercased()
            .replacingOccurrences(of: " ", with: "")
    }

    /// 当天稳定排序（§6.4）：有横版图优先，同组按 `hash(当天 + 盐 + itemId)`——
    /// 当天刷不变、隔天换血；刷新按钮换盐即重排。
    private func dailySorted(_ pool: [HeroItem]) -> [HeroItem] {
        let day = Self.dayTag
        func key(_ id: String) -> UInt64 {
            var hash: UInt64 = 0xcbf2_9ce4_8422_2325
            for byte in "\(day)#\(refreshSalt)#\(id)".utf8 {
                hash ^= UInt64(byte)
                hash = hash &* 0x0000_0100_0000_01b3
            }
            return hash
        }
        return pool.sorted { lhs, rhs in
            let lhsHas = (lhs.backdrop ?? "").isEmpty ? 0 : 1
            let rhsHas = (rhs.backdrop ?? "").isEmpty ? 0 : 1
            if lhsHas != rhsHas { return lhsHas > rhsHas }
            if lhsHas == 0, lhs.rating != rhs.rating { return lhs.rating > rhs.rating }
            return key(lhs.id) < key(rhs.id)
        }
    }

    private static let dayTag: String = {
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyy-MM-dd"
        return formatter.string(from: Date())
    }()

    private func heroMeta(_ item: MediaItem) -> String {
        var parts: [String] = []
        if let year = item.year { parts.append("\(year)") }
        if let count = item.episodeCount ?? item.localEpisodeCount, count > 0 {
            parts.append("\(count) 集")
        } else if let runtime = MediaText.runtime(item.runtimeSeconds) {
            parts.append(runtime)
        }
        if let rating = item.rating, rating > 0 {
            parts.append(String(format: "%.1f 分", rating))
        }
        return parts.joined(separator: " · ")
    }

    /// 直接用详情构造一条 Hero（随机取样只拿得到详情，没有列表条目）。
    /// 源 id 从「源id:内部 id」前缀里取，和 `heroItem(from:)` 一致。
    private func heroFromDetail(_ detail: MediaDetail) -> HeroItem {
        let sourceId = detail.id.split(separator: ":", maxSplits: 1)
            .first.map(String.init) ?? ""
        return HeroItem(
            id: detail.id,
            title: MediaText.clean(detail.title),
            meta: "",
            overview: detail.overview,
            chips: [detail.resolution].compactMap { $0 }.filter { !$0.isEmpty },
            backdrop: detail.backdropPath,
            poster: detail.posterPath,
            kind: detail.kind,
            sourceId: sourceId,
            sourceName: sourceName(for: sourceId),
            originalTitle: detail.originalTitle,
            rating: detail.rating ?? 0
        )
    }

    private func heroItem(from item: MediaItem) -> HeroItem {
        HeroItem(
            id: item.id,
            title: MediaText.clean(item.title),
            meta: heroMeta(item),
            overview: item.overview,
            chips: [item.resolution].compactMap { $0 }.filter { !$0.isEmpty },
            backdrop: item.backdropPath,
            poster: item.posterPath,
            kind: item.kind,
            sourceId: item.sourceId,
            sourceName: sourceName(for: item.sourceId),
            originalTitle: nil,
            rating: item.rating ?? 0
        )
    }

    /// 详情接口回来后的合并：换横版图 / 简介 / 评分，源与进度信息保留。
    private func mergeHero(_ base: HeroItem, _ detail: MediaDetail) -> HeroItem {
        var meta: [String] = []
        if let rating = detail.rating, rating > 0 {
            meta.append(String(format: "%.1f 分", rating))
        }
        if let date = detail.releaseDate, date.count >= 4 {
            meta.append(String(date.prefix(4)))
        }
        let kind = MediaText.kindLabel(detail.kind)
        if !kind.isEmpty { meta.append(kind) }
        let episodes = (detail.localEpisodeCount ?? 0) > 1
            ? detail.localEpisodeCount
            : detail.episodeCount
        if let episodes, episodes > 1 { meta.append("\(episodes) 集") }

        let chips = [detail.resolution, detail.colorRange, detail.audioType]
            .compactMap { $0?.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }

        return HeroItem(
            id: base.id,
            title: MediaText.clean(detail.title),
            meta: meta.joined(separator: " · "),
            overview: detail.overview?.replacingOccurrences(
                of: #"\s+"#, with: " ", options: .regularExpression),
            chips: chips.isEmpty ? base.chips : chips,
            backdrop: (detail.backdropPath?.isEmpty == false) ? detail.backdropPath : base.backdrop,
            poster: (detail.posterPath?.isEmpty == false) ? detail.posterPath : base.poster,
            kind: detail.kind.isEmpty ? base.kind : detail.kind,
            sourceId: base.sourceId,
            sourceName: base.sourceName,
            originalTitle: detail.originalTitle ?? base.originalTitle,
            rating: detail.rating ?? base.rating,
            resume: base.resume
        )
    }

    // MARK: - Hero 补齐

    /// 列表接口给的 `backdrops` 在飞牛上是空的，横版图只有详情接口才有。
    /// 照 Windows 的做法：先用列表数据出首屏，再在后台拉详情补齐。
    private func startHeroUpgrade(_ built: [LibrarySection], scopeKey: String) {
        heroUpgradeTask?.cancel()
        heroUpgradeTask = Task { await upgradeHeroes(built, scopeKey: scopeKey) }
    }

    private func upgradeHeroes(_ built: [LibrarySection], scopeKey: String) async {
        guard let core = state.core else { return }

        // 取数口径 = 库内随机（同 Windows）：随机翻页取样，不再只吃「最近添加」第一页。
        // 最多两轮——第一轮随机页可能全是没有横版图的本地样片，再翻一页碰运气。
        // 两轮结果合并去重，别在第二轮把池子整份换掉（会把正看着的帧挤走）。
        var sampled: [MediaDetail] = []
        for _ in 0..<2 {
            let batch = await sampleHeroDetails(built, core: core, scopeKey: scopeKey)
            guard !Task.isCancelled, loadedScopeKey == scopeKey else { return }
            for detail in batch where !sampled.contains(where: { $0.id == detail.id }) {
                sampled.append(detail)
            }
            // 够凑满一轮圆点就收手；不够再随机翻一轮。
            if sampled.filter({ !($0.backdropPath ?? "").isEmpty }).count >= heroPoolSize {
                break
            }
        }

        guard !Task.isCancelled, loadedScopeKey == scopeKey, !sampled.isEmpty else { return }

        let withBackdrop = sampled.filter { !($0.backdropPath ?? "").isEmpty }
        NSLog("[HeroSample] sampled=%ld withBackdrop=%ld", sampled.count, withBackdrop.count)

        let shown = shownRecordIds()
        var incoming: [HeroItem] = []
        for detail in sampled {
            // 与继续观看去重：那一行里露出的不进主推。
            if shown.contains(detail.id) { continue }
            var hero = mergeHero(heroFromDetail(detail), detail)
            hero.resume = resumeRecord(for: hero.id)
            incoming.append(hero)
        }

        guard !incoming.isEmpty else { return }

        // 用户已经手动翻过页：只把详情原地合并回同一个位置，绝不重排。
        // 重排会把正看着的那一帧挪走——点了下一张又跳回来。
        if heroStepped, !heroes.isEmpty {
            var byId: [String: HeroItem] = [:]
            for hero in incoming { byId[hero.id] = hero }

            var updated = heroes
            var merged = 0
            for index in updated.indices {
                if let detail = byId[updated[index].id] {
                    updated[index] = detail
                    merged += 1
                }
            }

            // 详情里还有池子没覆盖到的：补在后面凑圆点。
            for hero in incoming {
                guard updated.count < heroPoolSize else { break }
                if !updated.contains(where: { $0.id == hero.id }) {
                    updated.append(hero)
                    merged += 1
                }
            }

            if merged == 0 { return }
            await applyHeroPool(updated, keeping: currentHero?.id)
            return
        }

        // 还没人翻过页：首帧那池列表海报只是占位，换成随机取样的详情池。
        // 有横版图的排前面，再按「源轮流」铺开（全部源下每个源都露一条）。
        let currentId = currentHero?.id
        var pool = heroSpread(dailySorted(incoming))

        // 详情不够 8 条时用首帧那些有图的补满，别让圆点缩水。
        for hero in heroes where pool.count < heroPoolSize {
            if !pool.contains(where: { $0.id == hero.id }) {
                pool.append(hero)
            }
        }
        await applyHeroPool(Array(pool.prefix(heroPoolSize)), keeping: currentId)

        // 补进来的占位条目还没取过详情，只有竖版海报——横幅里会被裁成一条
        // 竖直的窄图（用户报「每个都怪怪的」）。这里再补一次详情，把它们
        // 换成横版图；取不到横版图的保持原样，不影响轮播。
        await upgradeMissingBackdrops(core: core, scopeKey: scopeKey)
    }

    /// 给池子里还没有横版图的条目补一次详情（最多 8 条，串行跑）。
    private func upgradeMissingBackdrops(core: Core, scopeKey: String) async {
        let missing = heroes.filter { ($0.backdrop ?? "").isEmpty }.map(\.id)
        guard !missing.isEmpty else { return }

        var fixed: [String: HeroItem] = [:]
        for id in missing {
            guard !Task.isCancelled, loadedScopeKey == scopeKey else { return }
            guard let detail = try? await core.detail(id) else { continue }
            guard !(detail.backdropPath ?? "").isEmpty else { continue }
            let base = heroes.first(where: { $0.id == id })
            var hero = mergeHero(base ?? heroFromDetail(detail), detail)
            hero.resume = base?.resume
            fixed[id] = hero
        }

        guard !Task.isCancelled, loadedScopeKey == scopeKey, !fixed.isEmpty else { return }
        NSLog("[HeroBackdrop] 补到横版图 %ld / %ld", fixed.count, missing.count)

        // 原地换：圆点位置不动，正在看的那一帧也不跳。
        let currentId = currentHero?.id
        await applyHeroPool(heroes.map { fixed[$0.id] ?? $0 }, keeping: currentId)
    }

    /// Hero 轮播池上限：8 个圆点是 mac 的规格（§6.4）。
    private var heroPoolSize: Int { 8 }

    /// 一轮随机取样最多取多少条详情：库多时别把详情请求打成几十个。
    private var heroSampleBudget: Int { 32 }

    /// 库内随机页号（1 起）；条目数未知时就在第一页取。
    private func randomPage(of total: Int) -> Int {
        let pages = max(1, (total + heroSamplePageSize - 1) / heroSamplePageSize)
        return pages > 1 ? Int.random(in: 1...pages) : 1
    }

    /// 每库随机翻一页，挑几条有海报的非目录条目取详情，凑成 Hero 候选。
    /// 只挑有海报的：详情页没刮削的条目就算取回来也撑不起横幅。
    private func sampleHeroDetails(_ built: [LibrarySection], core: Core,
                                   scopeKey: String) async -> [MediaDetail] {
        let shown = shownRecordIds()
        var ids: [String] = []

        for section in built {
            let page = randomPage(of: section.total)
            guard let paged = try? await core.items(section.library.id, page: page,
                                                    pageSize: heroSamplePageSize),
                  !Task.isCancelled, loadedScopeKey == scopeKey else { return [] }

            let picked = paged.items
                .filter { !$0.isFolder && hasArt($0) }
                .filter { !shown.contains($0.id) }
                .filter { item in
                    guard let parentId = item.parentId else { return true }
                    return !shown.contains(parentId)
                }
                .shuffled()
                .prefix(heroItemsPerLibrary)

            ids.append(contentsOf: picked.map(\.id))
        }

        // 全库共用一个预算：库多时别把详情请求打成几十个。
        let budget = Array(Array(Set(ids)).shuffled().prefix(heroSampleBudget))
        guard !budget.isEmpty else { return [] }

        let details = await withTaskGroup(of: MediaDetail?.self) { group in
            for id in budget {
                group.addTask { try? await core.detail(id) }
            }
            var found: [MediaDetail] = []
            for await detail in group {
                if let detail { found.append(detail) }
            }
            return found
        }
        return details
    }
}
