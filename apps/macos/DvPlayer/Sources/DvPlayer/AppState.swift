import Foundation
import SwiftUI
import DvCore

/// 一次「添加」：弹框选完类型后，由对应页面消费并展开表单。
struct AddSourceRequest: Identifiable {
    let id = UUID()
    let kind: String
}

/// 进程级状态：配置、连接、当前页。正式项目会用依赖注入，这里先保持简单。
@MainActor
final class AppState: ObservableObject {
    static let shared = AppState()

    enum Page: Hashable {
        case home            // 首页（媒体库），看哪个源由 `scope` 决定
        case sources
        case daily
        case records
        case search
        case iptv
        case settings
    }

    /// 首页 / 源胶囊的「全部源」scope 值：跨源聚合，不对应任何一台服务器。
    static let scopeAll = "all"

    @Published var settings: AppSettings
    /// 启动时查到的新版本；侧栏左下角据此提示，nil = 已是最新 / 还没查。
    @Published var availableUpdate: AvailableUpdate?
    /// 启动检测到新版本时盖在整窗上的更新卡片；nil = 不显示。
    /// 只在启动检查命中时自动弹出，设置页手动检查不动它。
    @Published var updatePrompt: AvailableUpdate?

    /// 当前源范围（v2 顶栏源胶囊）：`scopeAll` 或某个源 id。
    /// 持久化沿用 `lastSourceId`（"all" 也写进去，「上次打开的媒体库」就是全部源）。
    @Published var scope: String {
        didSet {
            if scope != oldValue {
                settings.lastSourceId = scope
                settings.save()
            }
        }
    }

    /// 顶栏全局搜索的词。搜索页直接绑它；在别的页敲字会切到搜索页。
    @Published var searchText: String

    /// 导航面板是否展开（v3.1：☰ 胶囊 / 面板头部 ☰ / ⌘B 点击切换，无悬停
    /// 预览；写本地下次启动生效）。存储键沿用 railPinned：v3 的「钉住」
    /// 语义现在就是展开态本身。
    @Published var railOpen: Bool {
        didSet {
            if railOpen != oldValue {
                settings.railPinned = railOpen
                settings.save()
            }
        }
    }

    /// 首页当前聚焦横幅的图：导航栏玻璃「透出 Hero」用的同源镜像层读它。
    @Published var railArtwork: String?

    /// 首页 Hero 提取出的氛围主色（v3 §6.9）：外壳整页渐变底读它。
    @Published var heroTint: AmbientTint.Colors?

    /// 首页刷新按钮的计数：+1 让首页重排行（换随机盐）并重拉。
    @Published var homeRefreshSerial = 0

    /// 正文左内边距：展开时躲 224 面板，收起时只剩页边距（正文全幅）。
    var contentLeading: CGFloat {
        (railOpen ? Theme.railExpandedWidth : 0) + Theme.pageMargin
    }

    /// 顶栏和沉浸页第一行还要躲左上角的导航胶囊（v3 收起态）。
    var contentLeadingTop: CGFloat {
        railOpen ? contentLeading : Theme.pillReservedLeading
    }

    /// 任一详情路由是否打开（全局 `detailItemId` / 首页本地 `homeDetailId` /
    /// 每日推荐本地 `dailyDetailItem`）。外壳据此藏全局顶栏；顶栏显隐认
    /// 这一个判据，单一事实源。
    var detailOpen: Bool {
        detailItemId != nil || homeDetailId != nil || dailyDetailItem != nil
    }

    /// 沉浸页（详情 / 推荐详情）正文与标题的左缘：始终 `contentLeading`
    /// （收起 40 / 展开 264），满幅不跟胶囊让位。
    ///
    /// 2026-12-11 Owner 定稿：详情打开时 ☰ 胶囊不挪位（留在左上），
    /// 返回钮让到胶囊右边同一行（`contentLeadingTop`，收起 144）——和
    /// 顶栏源胶囊 / 刷新、其它页首行同一套让位口径；正文不跟着让。
    ///
    /// 历史：1e7ba33（12-10）曾把正文和返回钮一起让到 144；方案 A
    /// （胶囊挪右上 + 返回钮 40）同日看了效果被 Owner 否掉。
    var immersiveLeading: CGFloat { contentLeading }

    /// 首页是不是「全部源」跨源模式。
    var isAllScope: Bool { scope == Self.scopeAll }

    /// 当前 scope 的显示名（源胶囊）。
    var scopeName: String {
        isAllScope ? "全部源"
            : (settings.sources.first { $0.id == scope }?.name
               ?? connections.first { $0.id == scope }?.name ?? "媒体库")
    }

    /// scope 对应的连接状态：全部源 = 有一个连上就算绿。
    var scopeConnected: Bool? {
        if isAllScope {
            guard !connections.isEmpty else { return nil }
            return connections.contains(where: \.ok)
        }
        guard let connection = connections.first(where: { $0.id == scope }) else { return nil }
        if pendingConnections.contains(scope) { return nil }
        return connection.ok
    }

    @Published var page: Page = AppState.initialPage() {
        // 侧栏换页时收起详情，避免「搜索 → 详情 → 点记录」还停在详情上。
        // 首页 / 每日推荐的本地详情（homeDetailId / dailyDetailItem）也一起收：
        // 它们的存储不在页面里，页面销毁不会替它们清，留着会让新页面的
        // 顶栏一直藏着。
        didSet {
            if page != oldValue {
                detailItemId = nil
                homeDetailId = nil
                dailyDetailItem = nil
            }
        }
    }

    /// 「添加」弹框是否打开。服务器页的添加入口走它；直播页直接展开自己的表单。
    @Published var addPickerOpen = false

    /// 当前入口允许的类型分组。弹框只渲染这几组，注册表本身不动。
    @Published var addPickerGroups: [SourceKindGroup] = SourceKindGroup.allCases

    /// 弹框选完类型后的待办：对应页面出现时直接展开自己的表单。
    @Published var addRequest: AddSourceRequest?

    /// 打开统一「添加」弹框，只展示入口允许的分组。
    func openAddPicker(_ groups: [SourceKindGroup] = SourceKindGroup.allCases) {
        addPickerGroups = groups
        addPickerOpen = true
    }

    /// 在弹框里选了一个类型：先切到能承载它的页面，再让那个页面打开表单。
    func requestAdd(kind: String) {
        let normalized = SourceKindCatalog.normalize(kind)
        addPickerOpen = false
        // 入口过滤：当前入口没开放的分组直接忽略，绕过弹框传来的类型也不生效。
        guard let group = SourceKindCatalog.entry(normalized)?.group,
              SourceKindCatalog.groups(for: addPickerGroups).contains(group)
        else { return }
        addRequest = AddSourceRequest(kind: normalized)
        page = normalized == "iptv" ? .iptv : .sources
    }

    init() {
        var loaded = AppSettings.load()
        settings = loaded
        var scope = loaded.lastSourceId ?? Self.scopeAll
        if scope != Self.scopeAll, !loaded.sources.contains(where: { $0.id == scope }) {
            scope = Self.scopeAll
        }
        self.scope = scope
        // 顶栏搜索框不接上次的词：历史里已经有了，重启别带回来。
        // 内存里清空；会话内切页续搜照旧（搜索页会现写这个字段）。
        loaded.searchKeyword = nil
        searchText = ""
        railOpen = loaded.railPinned
        // 截图巡检：`DVPLAYER_RAIL=0|1` 强制收起 / 展开，别动本机记住的状态。
        switch ProcessInfo.processInfo.environment["DVPLAYER_RAIL"] {
        case "0", "closed": railOpen = false
        case "1", "open": railOpen = true
        default: break
        }
    }

    /// 截图巡检：`DVPLAYER_PAGE=search` 直接落在某一页，省得用合成点击切页。
    private static func initialPage() -> Page {
        switch ProcessInfo.processInfo.environment["DVPLAYER_PAGE"] {
        case "daily": return .daily
        case "records": return .records
        case "search": return .search
        case "iptv": return .iptv
        case "settings": return .settings
        default: return .sources
        }
    }

    /// 从搜索结果 / 记录收藏这类页面打开的详情（nil = 不显示）。
    @Published var detailItemId: String?

    /// 首页（LibrariesPage）里打开的详情（nil = 没开）。
    ///
    /// 首页详情叠在页面内部（保住库网格的滚动 / 筛选状态），不走全局
    /// `detailItemId` 路由；外壳的顶栏显隐靠它判定，首页必须把打开状态
    /// 记在这里——否则首页进详情时外壳不知情：顶栏该藏没藏，返回钮也不会
    /// 让到胶囊右边同一行。换页时与 `detailItemId` 一起清空。
    @Published var homeDetailId: String?

    /// 每日推荐（DailyPage）里打开的资料页条目（nil = 没开）。
    ///
    /// 资料页叠在推荐列表上面（保住分栏 / 滚动状态），不走全局
    /// `detailItemId` 路由；外壳的顶栏显隐靠它判定，页面必须把打开状态
    /// 记在这里——否则进资料页时外壳不知情：顶栏该藏没藏，返回钮也不会
    /// 让到胶囊右边同一行。存整个条目而不是 id：
    /// 资料页要拿它铺首屏、做订阅对象，只存 id 还得回列表反查，
    /// 列表一刷新就查无此项。换页时与 `detailItemId` / `homeDetailId`
    /// 一起清空。
    @Published var dailyDetailItem: DailyItem?

    func openDetail(_ itemId: String) {
        detailItemId = itemId
    }
    @Published var connections: [SourceConnection] = []
    /// 还在建连的源。卡片 / 侧栏据此显示「正在连接…」和灰点。
    @Published var pendingConnections: Set<String> = []
    @Published var libraries: [MediaLibrary] = []
    /// 连接完成后的第一轮库列表是否已经读回来（成功或失败都算）。
    /// 首页用它区分「还没读回来」和「真的一个库都没有」。
    @Published private(set) var librariesLoaded = false
    @Published var records: [PlayRecord] = []
    @Published var favorites: [MediaItem] = []
    @Published var connecting = false
    @Published var coreError: String?
    @Published var toast: String?
    /// 待确认的操作；ShellView 负责画那张深色确认卡片。
    @Published var confirm: ConfirmRequest?

    private(set) var core: Core?
    private var toastTask: Task<Void, Never>?
    /// 「先连上的源先出首页」的防抖任务，见 `scheduleEarlyRefresh()`。
    private var earlyRefreshTask: Task<Void, Never>?

    var coreVersion: String { Core.version }

    /// 应用版本：.app 读 Info.plist，直接跑二进制时退回共享核心版本。
    var appVersion: String {
        (Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String)
            ?? coreVersion
    }

    var isConnected: Bool { core != nil }

    var hasSources: Bool { !settings.sources.isEmpty }

    func libraries(of sourceId: String) -> [MediaLibrary] {
        libraries.filter { $0.sourceId == sourceId }
    }

    func libraryCount(of sourceId: String) -> Int {
        libraries(of: sourceId).count
    }

    func itemCount(of sourceId: String) -> Int {
        libraries(of: sourceId).count
    }

    /// 首页媒体库配置改了就 +1：首页据此重建顺序 / 重拉可见库。
    @Published var homeLibraryRevision = 0

    /// 按当前服务器的库列表归一化后再改：第一次拖动 / 改名时顺带把新库补进配置。
    func updateHomeLibraries(
        sourceId: String,
        libs: [MediaLibrary],
        _ body: (inout [HomeLibraryEntry]) -> Void
    ) {
        var entries = HomeLibraries.normalize(libs: libs,
                                              entries: settings.homeLibraries[sourceId] ?? [])
        body(&entries)
        settings.homeLibraries[sourceId] = HomeLibraries.normalize(libs: libs, entries: entries)
        homeLibraryRevision &+= 1
        settings.save()
    }

    func resetHomeLibraries(sourceId: String) {
        guard settings.homeLibraries.removeValue(forKey: sourceId) != nil else { return }
        homeLibraryRevision &+= 1
        settings.save()
    }

    /// 切到某个 scope 的首页：源胶囊、导航栏服务器列表、菜单都走这一条。
    /// 「全部源」(scopeAll) 也算——它就是跨源首页。
    func openSource(_ id: String) {
        scope = id
        page = .home
    }

    /// 启动时的「打开时显示」：设置页选的页面；「上次打开的媒体库」就是
    /// `scope`（源首页或全部源）。自检的 `DVPLAYER_PAGE` 会在后面覆盖它。
    private func applyStartPage() {
        switch settings.startPage {
        case "daily": page = .daily
        case "records": page = .records
        case "search": page = .search
        case "lastLibrary": page = .home
        default: page = .sources
        }
    }

    /// 截图巡检用：直接落在某页 / 某个条目上（`DVPLAYER_PAGE` / `DVPLAYER_DETAIL` / `DVPLAYER_LIBRARY`）。
    var debugDetail: String?
    var debugLibrary: String?

    private var started = false

    /// 启动：有配置就自动连；没有就落在「服务器」页引导添加。
    func start() async {
        guard !started else { return }
        started = true

        // 启动顺手查一次更新，和连接并行；有结果才在左下角提示，不打扰启动流程。
        Task { await refreshUpdateAvailability() }

        // 每日推荐：当天已有缓存就只补匹配，不再请求 TMDB / 豆瓣。
        // 先把抓取发出去（不必等连接），连上源后再调一次补匹配。
        DailyStore.shared.refreshIfNeeded(core: nil, settings: settings)

        guard hasSources else {
            page = .sources
            return
        }

        // 设置 → 「打开时显示」决定启动落在哪一页（默认服务器）。
        applyStartPage()

        // 自检：直接落到某个源的首页（`DVPLAYER_SOURCE=<id 或名字>`）。
        // 放在连接之前——另一个源很慢时，不用等它连完才能点到这个源。
        if let wanted = ProcessInfo.processInfo.environment["DVPLAYER_SOURCE"],
           !wanted.isEmpty,
           let match = settings.sources.first(where: { $0.id == wanted || $0.name == wanted }) {
            scope = match.id
            page = .home
        }

        // 自检：把第一个源拖到最后一个位置，验证排序真的写回设置。
        if ProcessInfo.processInfo.environment["DVPLAYER_REORDER_TEST"] == "1" {
            let before = settings.sources.map(\.name).joined(separator: " | ")
            if settings.sources.count >= 2 {
                moveSource(settings.sources[0].id, to: settings.sources[settings.sources.count - 1].id)
            }
            let after = settings.sources.map(\.name).joined(separator: " | ")
            NSLog("[ReorderTest] before: %@ / after: %@", before, after)
            DispatchQueue.main.async { NSApp.terminate(nil) }
            return
        }

        let env = ProcessInfo.processInfo.environment

        // 自检页在连接之前就切好：慢源连 4–5 秒，截图别等它。
        switch env["DVPLAYER_PAGE"] {
        case "home":
            if let last = settings.lastSourceId { scope = last }
            page = .home
        case "daily": page = .daily
        case "records": page = .records
        case "search": page = .search
        case "iptv": page = .iptv
        case "settings": page = .settings
        case "sources": page = .sources
        default: break
        }

        // 自检：库入口要在连接之前放好——源首页的 `.task` 会跟着连接状态
        // 重跑，等 `connectAll()` 之后才赋值就赶不上那一次重跑了（截出来
        // 还是源首页）。
        debugLibrary = env["DVPLAYER_LIBRARY"]

        // 自检：`DVPLAYER_SWITCH_LINE=<源 id>=<地址>` 走一遍手动切换（菜单点的是同一条）。
        // 放在连接之前：延迟两秒在第一轮连接还没结束时切，才能覆盖「旧轮次的
        // 结果不能盖掉用户刚选的线路」这条路径。
        if let spec = env["DVPLAYER_SWITCH_LINE"], let sep = spec.firstIndex(of: "=") {
            let id = String(spec[..<sep])
            let line = String(spec[spec.index(after: sep)...])
                .trimmingCharacters(in: .whitespaces)
            Task {
                try? await Task.sleep(nanoseconds: 2_000_000_000)
                await switchLine(id, to: line)
            }
        }

        if settings.autoConnect {
            await connectAll()
        }

        DailyStore.shared.refreshIfNeeded(core: core, settings: settings)

        debugDetail = env["DVPLAYER_DETAIL"]

        // 自检：直接从全局详情路由打开（搜索 / 记录页点卡片走的就是这一条）。
        // 放在切页之后——切页会把详情收起来。
        if let detail = debugDetail, !detail.isEmpty {
            detailItemId = detail
        }
    }

    // MARK: - 更新

    /// 启动时查一次；失败 / 没发布就当作没有更新（不弹错）。
    private func refreshUpdateAvailability() async {
        // 截图巡检：`DVPLAYER_NO_UPDATE=1` 跳过联网检查，避免更新卡片盖住要截的弹框。
        if ProcessInfo.processInfo.environment["DVPLAYER_NO_UPDATE"] == "1" {
            return
        }

        // 截图巡检：`DVPLAYER_FAKE_UPDATE=9.9.9` 直接把侧栏提示点亮，不依赖线上
        // 是否真有新版本（查更新要连 GitHub，截图机经常连不上）。
        if let fake = ProcessInfo.processInfo.environment["DVPLAYER_FAKE_UPDATE"],
           !fake.isEmpty {
            // 假版本也带上一个安装包地址，截图里能看到完整的三按钮卡片。
            // `DVPLAYER_FAKE_UPDATE_ASSET` 可以把地址换成 `file://`，自检时
            // 不需要起本地 HTTP 服务。
            let fakeAsset = ProcessInfo.processInfo
                .environment["DVPLAYER_FAKE_UPDATE_ASSET"]
                .flatMap { URL(string: $0) }
            let asset = fakeAsset ?? URL(
                string: "https://github.com/\(ProjectInfo.repo)/releases/"
                    + "download/v\(fake)/DvPlayer-\(fake)-\(ProjectInfo.assetArch).zip")!
            // 截图只关心按钮是否出现；没有给真实摘要时用全 0，点了会以
            // 「校验失败」收场，不会真的执行安装。
            let digest = ProcessInfo.processInfo
                .environment["DVPLAYER_FAKE_UPDATE_SHA256"]
                ?? String(repeating: "0", count: 64)
            let size = Int64(ProcessInfo.processInfo
                .environment["DVPLAYER_FAKE_UPDATE_SIZE"] ?? "")
            let update = AvailableUpdate(
                version: fake,
                url: ProjectInfo.releasesURL,
                asset: UpdateAsset(url: asset, sha256: digest, size: size))
            availableUpdate = update
            updatePrompt = update

            // 端到端自检：`DVPLAYER_AUTO_UPDATE=1` 直接走一遍下载 / 替换 / 重启，
            // 不用真的点卡片（窗口拿不到 key 时合成点击无效）。
            if ProcessInfo.processInfo.environment["DVPLAYER_AUTO_UPDATE"] == "1" {
                Task { @MainActor in
                    await UpdateInstaller.shared.install(
                        update, proxy: settings.githubProxy)
                }
            }
            return
        }

        let result = await UpdateChecker.shared.check(currentVersion: appVersion,
                                                      proxy: settings.githubProxy)
        applyUpdateCheck(result, prompt: true)
    }

    /// 把检查结果写回侧栏提示：有新版就显示，已是最新就收起。
    /// `prompt` 为真时同时弹出启动更新卡片（只有启动检查传 true）。
    func applyUpdateCheck(_ result: UpdateChecker.Result, prompt: Bool = false) {
        switch result {
        case .available(let version, let url, let asset):
            let update = AvailableUpdate(version: version, url: url, asset: asset)
            availableUpdate = update
            if prompt {
                updatePrompt = update
            }
        case .upToDate:
            availableUpdate = nil
        case .noRelease, .failed:
            break
        }
    }

    // MARK: - 连接

    /// 连接代号：连点重连 / 启动并发两轮时，只有最后一轮能写状态。
    private var connectGeneration = 0

    /// 给页面用：连接代号变了（重连 / 切源）说明缓存的数据可能过期。
    var connectionSerial: Int { connectGeneration }

    /// 连接任务串行化：并发两轮会各建一个 hub，先建好的那份没人释放。
    private var connectTask: Task<Void, Never>?

    /// 把所有配置好的源接进核心。单个源失败不影响其它源。
    func connectAll() async {
        let previous = connectTask
        let task = Task { [weak self] in
            _ = await previous?.value
            guard let self else { return }
            await self.connectAllCore()
        }
        connectTask = task
        await task.value
    }

    private func connectAllCore() async {
        connectGeneration += 1
        let generation = connectGeneration

        guard !settings.sources.isEmpty else {
            connections = []
            core = nil
            coreError = nil
            page = .sources
            return
        }

        connecting = true
        // 新一轮连接开始：库列表要等这一轮的 refresh() 读回来。
        librariesLoaded = false
        defer {
            // 旧的一轮结束不能把新的一轮标成「已连完」。
            if generation == connectGeneration {
                connecting = false
            }
        }

        core = nil
        guard let hub = Core() else {
            coreError = "无法加载共享核心 dvplayer_media"
            connections = settings.sources.map {
                SourceConnection(id: $0.id, name: $0.name, kind: $0.kind,
                                 ok: false, error: "共享核心未加载")
            }
            return
        }

        // 每个源先以「正在连接」出现在列表里：谁先连完谁先变状态，
        // 不用等最慢的那个（以前是全部完成才一次性写结果）。
        // 网盘凭据从 Keychain 注入；settings.json 里只有非机密配置。
        let configs = settings.sources.map(cloudConfigWithCredential)
        pendingConnections = Set(configs.map(\.id))
        connections = configs.map {
            SourceConnection(id: $0.id, name: $0.name, kind: $0.kind,
                             ok: false, error: nil)
        }

        // hub 一建好就交给界面：已连上的源可以立刻出首页，不用等最慢的那个。
        // 还没出结果的源由 `pendingConnections` 挡着（页面显示「正在连接…」），
        // 不会因为 core 提前出现就画一个空首页。
        core = hub
        coreError = nil

        // 文件协议源（SMB / NFS / WebDAV）先让系统挂载，再当本地目录接核心。
        // 挂载和登录都是网络等待：每源一个任务并行做，3 个服务器不用等 3 份时间。
        var prepared: [(config: SourceConfig, effective: SourceConfig?, error: String?)] = []
        await withTaskGroup(of: (SourceConfig, SourceConfig?, String?).self) { group in
            for config in configs {
                group.addTask {
                    do {
                        return (config, try await MountSources.prepare(config), nil)
                    } catch {
                        return (config, nil, error.localizedDescription)
                    }
                }
            }
            for await item in group {
                prepared.append((config: item.0, effective: item.1, error: item.2))
                // 挂载失败也算这个源出结果了，立刻标出来。
                if let error = item.2 {
                    applyConnection(SourceConnection(id: item.0.id, name: item.0.name,
                                                     kind: item.0.kind, ok: false,
                                                     error: error))
                }
            }
        }

        // 并行返回的顺序不定，按用户配置的顺序排回来。
        // 重复 id 时取先出现的那一条（uniqueKeysWithValues 会直接 trap）。
        let order = Dictionary(
            configs.enumerated().map { ($1.id, $0) },
            uniquingKeysWith: { first, _ in first })
        prepared.sort { (order[$0.config.id] ?? 0) < (order[$1.config.id] ?? 0) }

        // 挂载期间又点了一次重连：这一轮的结果已经过期，别再往下写。
        guard generation == connectGeneration else { return }

        var connects: [String: SourceConnection] = [:]
        var batchError: String?
        let toConnect = prepared.compactMap { $0.effective }
        // 本轮开始时每个源的主线路：写回前要确认用户没在这一轮里换过线路。
        let attemptedBase = Dictionary(
            toConnect.map { ($0.id, $0.base) },
            uniquingKeysWith: { first, _ in first })
        if !toConnect.isEmpty {
            do {
                // 每连完一个源就回调一次，卡片和侧栏立即更新。
                let streamed = try await hub.addManyStream(toConnect) { [weak self] connection in
                    Task { @MainActor in
                        guard let self, generation == self.connectGeneration else { return }
                        self.applyConnection(connection)
                        // 多线路源谁先连上就先写回，不用等最慢的那个源。
                        self.adoptActiveLines([connection], attemptedBase: attemptedBase)
                        // Emby / Jellyfin 登录后会把占位名换成服务器自己的名字。
                        self.adoptNames([connection])
                    }
                }
                for connect in streamed {
                    connects[connect.id] = connect
                }
            } catch {
                batchError = error.localizedDescription
            }
        }

        guard generation == connectGeneration else { return }

        let result: [SourceConnection] = prepared.map { item in
            if let error = item.error {
                return SourceConnection(id: item.config.id, name: item.config.name,
                                        kind: item.config.kind, ok: false, error: error)
            }
            if let error = batchError {
                return SourceConnection(id: item.config.id, name: item.config.name,
                                        kind: item.config.kind, ok: false, error: error)
            }
            if let connect = connects[item.config.id] {
                return connect
            }
            return SourceConnection(id: item.config.id, name: item.config.name,
                                    kind: item.config.kind, ok: false,
                                    error: "核心未返回该源的连接结果")
        }

        // 连接期间用户可能删了源：只保留还配置着的。
        // 旧一轮回来时这里也能挡住「已删源又被写回」。
        let live = Set(settings.sources.map(\.id))
        let current = result.filter { live.contains($0.id) }

        // 已删掉的源留下的挂载点顺手卸掉（后台执行，别卡住连接流程）。
        await cleanupStaleMounts(keep: live)

        connections = current
        pendingConnections.removeAll()

        guard !current.isEmpty else {
            core = nil
            coreError = nil
            page = .sources
            return
        }

        guard current.contains(where: \.ok) else {
            core = nil
            coreError = current.map { "\($0.name)：\($0.error ?? "连接失败")" }
                .joined(separator: "；")
            return
        }

        core = hub
        coreError = nil
        settings.save()

        // 连接已经完成，别再显示「正在连接…」：下面刷新库列表 / 记录可能还要几秒。
        // 启动后停在「服务器」页，菜单选中哪一项，右边就是哪一页。
        connecting = false
        await refresh()
    }

    /// 多线路源自动换过线路时，把真正连上的那条写回设置并保存。
    /// 下次启动会先试它；用户手动切换时也走同一套 `withActiveLine`。
    ///
    /// `attemptedBase` 是这一轮开始时每个源的主线路：用户在这一轮进行中
    /// 手动切了线路的话，`base` 已经变了，旧轮次的结果不能再改回去。
    private func adoptActiveLines(_ connections: [SourceConnection],
                                  attemptedBase: [String: String]) {
        var changed = false
        for connection in connections where connection.ok {
            guard let active = connection.base, !active.isEmpty,
                  let index = settings.sources.firstIndex(where: { $0.id == connection.id })
            else { continue }
            let config = settings.sources[index]
            // 只有 HTTP 服务器源有线路：挂载类源的 `base` 在连接时已经被换成
            // 本地挂载点，绝不能把那个路径写回设置。
            guard ["fnos", "feiniu", "emby", "jellyfin", "plex"].contains(config.kind) else { continue }
            guard attemptedBase[config.id] == config.base else { continue }
            guard config.allLines.contains(active) else { continue }
            guard config.base != active else { continue }
            settings.sources[index] = config.withActiveLine(active)
            NSLog("[Source] %@ 线路自动切到 %@", config.name, active)
            changed = true
        }
        if changed {
            settings.save()
        }
    }

    /// Emby / Jellyfin 没填名称时，核心登录后会从 `/System/Info/Public`
    /// 读服务器自己的名字，并随连接结果回报。这里把它写回配置：卡片和下次
    /// 启动都不用再显示「Emby」这个占位名。
    ///
    /// 判断口径要和核心的 `has_placeholder_name` 一致，否则「清空名称后拿回
    /// 服务器真名」这条会失效：核心换成真名了，界面却认为用户取过名而丢弃。
    private func adoptNames(_ connections: [SourceConnection]) {
        var changed = false
        for connection in connections where connection.ok {
            let name = connection.name.trimmingCharacters(in: .whitespaces)
            guard !name.isEmpty,
                  let index = settings.sources.firstIndex(where: { $0.id == connection.id })
            else { continue }
            let config = settings.sources[index]
            guard config.name != name, Self.isPlaceholderName(config) else { continue }
            settings.sources[index] = config.withName(name)
            NSLog("[Source] %@ 名称取到 %@", config.id, name)
            changed = true
        }
        if changed {
            settings.save()
        }
    }

    /// 名字为空、或是产品名 / 表单占位符时，说明用户没真的给它取过名字。
    private static func isPlaceholderName(_ source: SourceConfig) -> Bool {
        let name = source.name.trimmingCharacters(in: .whitespaces)
        if name.isEmpty { return true }
        // 「飞牛影视」是旧默认名：从飞牛类型改成 Emby / Jellyfin 时会被带过来。
        if name == "服务器" || name == "飞牛影视" { return true }
        switch source.kind {
        case "emby": return name.lowercased() == "emby"
        case "jellyfin": return name.lowercased() == "jellyfin"
        case "plex": return name.lowercased() == "plex"
        default: return false
        }
    }

    /// 读一个源的线路信息（类型 / 地址 / 当前）；不联网。
    func inspectLines(_ config: SourceConfig) async -> [LineInfo] {
        guard let core else { return [] }
        return (try? await core.inspectLines(config)) ?? []
    }

    /// 读缓存的库统计（纯本地）；没有缓存返回 nil。
    func cachedSourceCounts(_ config: SourceConfig) async -> SourceCounts? {
        guard let core else { return nil }
        return try? await core.cachedSourceCounts(config, cacheDir: AppSettings.directory.path)
    }

    /// 刷新库统计（缓存新鲜时核心直接回缓存，不联网）；拿不到返回 nil。
    func refreshSourceCounts(_ config: SourceConfig, maxAgeMs: Int64 = 600_000) async -> SourceCounts? {
        guard let core else { return nil }
        return try? await core.sourceCounts(config, cacheDir: AppSettings.directory.path,
                                            maxAgeMs: maxAgeMs)
    }

    /// 逐条测速；失败返回 nil，界面显示「不可达」而不是弹错。
    func probeLines(_ config: SourceConfig) async -> LineProbeReport? {
        guard let core else { return nil }
        return try? await core.probeLines(config)
    }

    /// 手动切换某个源的线路：写回设置后整轮重连（当前播放不受影响）。
    func switchLine(_ id: String, to line: String) async {
        let target = line.trimmingCharacters(in: .whitespaces)
        guard let index = settings.sources.firstIndex(where: { $0.id == id }) else { return }
        let config = settings.sources[index]
        guard ["fnos", "feiniu", "emby", "jellyfin", "plex"].contains(config.kind),
              config.allLines.contains(target), config.base != target
        else { return }
        settings.sources[index] = config.withActiveLine(target)
        settings.save()
        showToast("正在切换线路…")
        await connectAll()
    }

    /// 单个源的连接结果到了：按 id 替换，清掉它的「连接中」标记。
    private func applyConnection(_ connection: SourceConnection) {
        if let index = connections.firstIndex(where: { $0.id == connection.id }) {
            connections[index] = connection
        } else {
            connections.append(connection)
        }
        pendingConnections.remove(connection.id)

        // 先连上的源先出内容：立刻刷一次库 / 记录 / 收藏，
        // 不等最慢的那个源把整轮连接拖完。
        if connection.ok {
            scheduleEarlyRefresh()
        }
    }

    /// 防抖 150ms：几个源同时连上只刷一次。
    private func scheduleEarlyRefresh() {
        earlyRefreshTask?.cancel()
        earlyRefreshTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 150_000_000)
            guard !Task.isCancelled, let self else { return }
            await self.refresh()
        }
    }

    /// 拖动排序：把 id 挪到 targetId 的位置，顺序写回设置。
    func moveSource(_ id: String, to targetId: String) {
        guard id != targetId,
              let from = settings.sources.firstIndex(where: { $0.id == id }),
              let to = settings.sources.firstIndex(where: { $0.id == targetId }) else {
            return
        }

        // 带动画换位：卡片 / 侧栏条目之间平滑让位，不是瞬间跳过去。
        withAnimation(.easeInOut(duration: 0.24)) {
            let item = settings.sources.remove(at: from)
            settings.sources.insert(item, at: to)

            // 侧栏直接读 connections，顺序也跟着换，不用等重连。
            let order = Dictionary(
                settings.sources.enumerated().map { ($1.id, $0) },
                uniquingKeysWith: { first, _ in first })
            connections.sort { (order[$0.id] ?? 0) < (order[$1.id] ?? 0) }
        }
        settings.save()
    }

    /// 库里列表 + 观看记录 + 收藏（收藏页要用）。
    func refresh() async {
        guard let core else { return }

        do {
            libraries = try await core.libraries()
            // 上一次读库失败留下的错误不能带到这次成功的刷新里：
            // 首页会直接展示 coreError（见 LibrariesPage.emptyHint）。
            coreError = nil
        } catch {
            coreError = "读取媒体库失败：\(error.localizedDescription)"
        }
        // 成功 / 失败都算读过一轮：之后首页可以断定「真的没有库」或展示错误。
        librariesLoaded = true

        do {
            records = try await core.records()
        } catch {
            records = []
        }

        do {
            favorites = try await core.favorites().items
        } catch {
            favorites = []
        }
    }

    /// 只刷新收藏（详情页点了收藏之后调，别的页面下一次进来就是新状态）。
    func refreshFavorites() async {
        guard let core else { return }
        favorites = (try? await core.favorites().items) ?? []
    }

    /// 只刷新观看记录（详情页标记看过 / 看完之后调）。
    func refreshRecords() async {
        guard let core else { return }
        records = (try? await core.records()) ?? []
    }

    // MARK: - 源管理

    /// 连接前把网盘凭据从 Keychain 注入；其它类型原样返回。
    private func cloudConfigWithCredential(_ config: SourceConfig) -> SourceConfig {
        guard ["p115", "quark"].contains(config.kind) else { return config }
        var copy = config
        copy.credential = CloudCredentialStore.load(sourceId: config.id)
        return copy
    }

    /// 保存源配置。网盘凭据进 Keychain；Keychain 写不进去就整体失败
    /// （返回 false，什么都不落盘）——存了个没凭据的网盘源只会让用户
    /// 看到一个「已登录」却用不了的源。
    @discardableResult
    func saveSource(_ incoming: SourceConfig, collage: LibraryCollageOptions? = nil) async -> Bool {
        var config = incoming
        // 本地 / 文件协议 / STRM / 网盘源一定要有 data_dir，否则进度只活在内存里。
        let cloud = ["p115", "quark"].contains(config.kind)
        if (config.kind == "local" || config.kind == "strm" ||
            MountSources.isMount(config.kind) || cloud),
           (config.dataDir ?? "").isEmpty {
            config.dataDir = AppSettings.directory.path
        }
        // 网盘凭据进 Keychain，普通配置里只留账号名。
        if cloud, let credential = config.credential, !credential.isEmpty {
            guard CloudCredentialStore.save(sourceId: config.id, credential: credential) else {
                showToast("凭据写入 Keychain 失败，请检查系统权限后重试")
                return false
            }
        }
        config.credential = nil
        let previous = settings.sources.first(where: { $0.id == config.id })
        let previousCollage = settings.libraryCollages[config.id] ?? LibraryCollageOptions()
        let appearanceOnly = previous == config && collage.map { $0 != previousCollage } == true

        // 地址或协议改了：旧挂载点先卸，connectAll 会按新地址重挂。
        if let old = settings.sources.first(where: { $0.id == config.id }),
           old.kind != config.kind || old.base != config.base {
            await releaseMount(config.id)
        }

        if let index = settings.sources.firstIndex(where: { $0.id == config.id }) {
            settings.sources[index] = config
        } else {
            settings.sources.append(config)
        }

        settings.lastSourceId = config.id
        if let collage { settings.libraryCollages[config.id] = collage }
        settings.save()
        await LibraryCoverStore.shared.invalidate(sourceID: config.id)

        // 重连放后台：某个源登录特别慢（或干脆不返回）时，不能让
        // 「保存」按钮一直卡在「保存中…」，也不能把表单关不上。
        if !appearanceOnly { Task { await connectAll() } }
        return true
    }

    func removeSource(_ id: String) async {
        await releaseMount(id)
        CloudCredentialStore.delete(sourceId: id)
        settings.sources.removeAll { $0.id == id }
        settings.libraryCollages[id] = nil
        settings.homeLibraries.removeValue(forKey: id)
        await LibraryCoverStore.shared.invalidate(sourceID: id)
        if settings.lastSourceId == id {
            settings.lastSourceId = settings.sources.first?.id
        }
        settings.save()
        await connectAll()
    }

    // MARK: - 提示

    /// 弹一张确认卡片。`action` 只在用户点确认后执行。
    func askConfirm(title: String, message: String, confirmTitle: String = "确定",
                    danger: Bool = true, action: @escaping () -> Void) {
        confirm = ConfirmRequest(title: title, message: message,
                                 confirmTitle: confirmTitle, danger: danger,
                                 action: action)
    }

    func showToast(_ text: String) {
        toast = text
        toastTask?.cancel()
        toastTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 2_600_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run { self?.toast = nil }
        }
    }
}
