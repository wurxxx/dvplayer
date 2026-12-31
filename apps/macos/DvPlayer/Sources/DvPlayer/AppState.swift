import Foundation
import SwiftUI
import DvCore

/// 一次从外部打开网盘媒体库的请求（唯一编号让重复请求也能触发页面）。
struct CatalogLibraryRequest: Identifiable, Equatable {
    let id = UUID()
    let libraryId: Int64
    let title: String?
}

/// 一次「添加」：弹框选完类型后，由对应页面消费并展开表单。
struct AddSourceRequest: Identifiable {
    let id = UUID()
    let kind: String
}

/// 隐私入口根 overlay 的当前卡片（同一时刻只显示一张）。
enum PrivateOverlayState: Equatable, Sendable {
    case list
    case password(sourceId: String, forManage: Bool)
    case manage(sourceId: String)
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
                saveSettings()
            }
        }
    }

    @discardableResult
    func saveSettings() -> Bool {
        if let settingsSaveOverride { return settingsSaveOverride(settings) }
        return settings.save()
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

    /// 首页刷新按钮的计数：+1 让首页重排行（换随机盐）并重拉。
    @Published var homeRefreshSerial = 0

    /// 网盘媒体库（catalog）数据变化计数：云盘首页 / 工作台据此重拉。
    @Published var catalogRevision = 0

    /// 从服务器页 / 同步回调请求打开某个网盘媒体库（LibrariesPage 消费）。
    @Published var pendingCatalogLibrary: CatalogLibraryRequest?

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
    /// 详情打开时 ☰ 胶囊不挪位（留在左上），
    /// 返回钮让到胶囊右边同一行（`contentLeadingTop`，收起 144）——和
    /// 顶栏源胶囊 / 刷新、其它页首行同一套让位口径；正文不跟着让。
    ///
    /// 历史：1e7ba33（12-10）曾把正文和返回钮一起让到 144；另一版
    /// （胶囊挪右上 + 返回钮 40）同日看了效果被否掉。
    var immersiveLeading: CGFloat { contentLeading }

    /// 首页是不是「全部源」跨源模式。
    var isAllScope: Bool { scope == Self.scopeAll }

    /// 库页面实际使用的范围：隐私会话优先于普通 scope。
    var effectiveScope: String { privateScopeId ?? scope }

    /// 有效 scope 是否仍是「全部源」。
    var isEffectiveAllScope: Bool { effectiveScope == Self.scopeAll }

    /// 当前 scope 的显示名（源胶囊）。隐私会话只显示通用文案，绝不暴露隐藏源名称。
    var scopeName: String {
        if privateScopeId != nil { return "隐私媒体库" }
        if isEffectiveAllScope { return "全部源" }
        if isPrivateSource(scope) { return "媒体库" }
        return settings.sources.first { $0.id == scope }?.name
            ?? connections.first { $0.id == scope }?.name ?? "媒体库"
    }

    /// scope 对应的连接状态：全部源 = 非隐私源有一个连上（含只读离线索引）就算绿。
    var scopeConnected: Bool? {
        let target = effectiveScope
        if target == Self.scopeAll {
            guard !normalConnections.isEmpty else { return nil }
            return normalConnections.contains(where: \.usable)
        }
        guard let connection = connections.first(where: { $0.id == target }) else { return nil }
        if pendingConnections.contains(target) { return nil }
        return connection.usable
    }

    /// 当前 scope 是否只能浏览本机索引（网盘离线）。
    var scopeOfflineIndex: Bool {
        guard effectiveScope != Self.scopeAll else { return false }
        return connections.first { $0.id == effectiveScope }?.offlineIndex == true
    }

    @Published var page: Page = AppState.initialPage() {
        // 侧栏换页时收起详情，避免「搜索 → 详情 → 点记录」还停在详情上。
        // 首页 / 每日推荐的本地详情（homeDetailId / dailyDetailItem）也一起收：
        // 它们的存储不在页面里，页面销毁不会替它们清，留着会让新页面的
        // 顶栏一直藏着。
        didSet {
            // 离开库首页（顶栏搜索、侧栏非首页项、管理页等）统一结束隐私会话。
            if page != .home {
                privateScopeId = nil
            }
            if page != oldValue {
                detailItemId = nil
                homeDetailId = nil
                dailyDetailItem = nil
            }
        }
    }

    // MARK: - 隐私记录与内存会话状态（全部不进 AppSettings / settings.json）

    private let privacyStore: PrivacySourceStore
    private let settingsSaveOverride: ((AppSettings) -> Bool)?

    /// 最近一次确认落盘成功的隐私记录快照；只有存储写成功才更新。
    @Published var privacySnapshot: [String: PrivacySourceRecord] = [:]
    /// 存储整体读取是否健康。false 时常规列表/聚合保守隐藏所有源，直到重新加载成功。
    @Published var privacyStoreHealthy: Bool = true
    /// 纯内存的隐私库 scope 覆盖：不写 `lastSourceId`，详情进出不清理。
    @Published var privateScopeId: String? = nil
    /// 纯内存记录：本进程成功解锁挂载过、或原本已挂载后被设为隐私的源 id。
    /// 用于全量 hub 重建时保留路由与播放，绝不充当免密凭证。
    var unlockedPrivateIds: Set<String> = []
    /// 正在后台解锁挂载的源 id；非 nil 时忽略重复进入与长按。
    @Published var unlockingPrivateSourceId: String? = nil
    /// 隐私校验 / 记录读写进行中（单飞防重入）。
    @Published var privateBusy: Bool = false
    @Published var privateOverlay: PrivateOverlayState? = nil
    @Published var privateOverlayError: String? = nil

    /// 非隐私源配置列表（常规列表 / 搜索 / 计数统一入口）。
    var normalSources: [SourceConfig] {
        PrivacyFilterRules.normalConfigs(settings.sources, records: privacySnapshot,
                                         storeHealthy: privacyStoreHealthy)
    }

    /// 隐私记录键与当前配置的交集（长按静默判定与隐藏列表行）。
    var liveHiddenSources: [SourceConfig] {
        PrivacyFilterRules.liveHiddenConfigs(settings.sources, records: privacySnapshot)
    }

    var privateSourceIdSet: Set<String> { Set(privacySnapshot.keys) }

    var normalSourceIdSet: Set<String> { Set(normalSources.map(\.id)) }

    var normalConnections: [SourceConnection] {
        let ids = normalSourceIdSet
        return connections.filter { ids.contains($0.id) }
    }

    var normalLibraries: [MediaLibrary] {
        let ids = normalSourceIdSet
        return libraries.filter { ids.contains($0.sourceId) }
    }

    var normalRecords: [PlayRecord] {
        let ids = normalSourceIdSet
        return records.filter { ids.contains($0.sourceId) }
    }

    var normalFavorites: [MediaItem] {
        let ids = normalSourceIdSet
        return PrivacyFilterRules.filterItems(favorites, privateSourceIds: privateSourceIdSet)
            .filter { ids.contains($0.sourceId) }
    }

    /// 该源是否有隐私记录（含受保护损坏哨兵）。不依赖它是否已挂载在主 hub。
    func isPrivateSource(_ id: String) -> Bool {
        privacySnapshot[id] != nil
    }

    /// 进入设置页时想直接落在的分组（`SettingsSection.rawValue`，如「about」）。
    /// 由外部入口（侧栏「可更新」等）在切到设置页前写入，设置页消费后清空。
    var settingsSectionRequest: String?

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

    init(settings initialSettings: AppSettings? = nil,
         privacyStore: PrivacySourceStore? = nil,
         settingsSave: ((AppSettings) -> Bool)? = nil) {
        let store = privacyStore ?? PrivacySourceStore()
        self.privacyStore = store
        self.settingsSaveOverride = settingsSave
        var loaded = initialSettings ?? AppSettings.load()
        self.settings = loaded
        self.privacySnapshot = [:]
        self.privacyStoreHealthy = true
        self.searchText = ""
        self.railOpen = loaded.railPinned
        var initialScope = loaded.lastSourceId ?? Self.scopeAll
        self.scope = initialScope
        // 同步加载本地隐私记录；冷启动读取失败时保守隐藏所有常规源且绝不回写空表覆盖。
        if let loadedMap = try? store.load() {
            self.privacySnapshot = loadedMap
        } else {
            self.privacySnapshot = [:]
            self.privacyStoreHealthy = false
        }
        if initialScope != Self.scopeAll,
           (!loaded.sources.contains(where: { $0.id == initialScope })
            || isPrivateSource(initialScope)) {
            initialScope = Self.scopeAll
            self.scope = initialScope
            self.settings.lastSourceId = initialScope
            loaded.lastSourceId = initialScope
        }
        // 顶栏搜索框不接上次的词：历史里已经有了，重启别带回来。
        // 内存里清空；会话内切页续搜照旧（搜索页会现写这个字段）。
        loaded.searchKeyword = nil
        self.settings = loaded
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

    /// 「继续观看」记录进详情的入口 id（首页 / 记录页共用；纯判定，可单测）。
    ///
    /// 单集 / 季记录（带集号或季号）：parentId 是它所在的季 / 剧，优先跟着上溯，
    /// 详情页会上溯到整部剧并默认选中那一季；没有 parentId 才退回 seriesId。
    /// 电影 / 单视频等其余记录不能跟 parentId——Emby 等源的 ParentId 恒为条目
    /// 所在的库 / 目录（如「电影」库根），跟过去进的是目录浏览器，看起来就是
    /// 「点继续观看跳到了媒体库列表」；这类记录取它自己。
    nonisolated static func continueDetailId(for record: PlayRecord) -> String {
        guard (record.episodeNumber ?? 0) > 0 || (record.seasonNumber ?? 0) > 0 else {
            return record.itemId
        }
        // 空串要按「没带父级」处理：自定义源 meta 缺字段时会给空 id，
        // 直接把它带进详情就是一条空路由（Android / Windows 同判据）。
        if let parent = record.parentId, !parent.isEmpty {
            return parent
        }
        if let series = record.seriesId, !series.isEmpty {
            return series
        }
        return record.itemId
    }

    @Published var connections: [SourceConnection] = []
    /// 还在建连的源。卡片 / 侧栏据此显示「正在连接…」和灰点。
    @Published var pendingConnections: Set<String> = []
    @Published var libraries: [MediaLibrary] = []
    /// 连接完成后的第一轮库列表是否已经读回来（成功或失败都算）。
    /// 首页用它区分「还没读回来」和「真的一个库都没有」。
    @Published private(set) var librariesLoaded = false
    /// 媒体库列表读取失败的源及原因（sourceId → 错误文本）。
    ///
    /// 登录成功（源显示已连接）但库列表请求被服务端拒绝时（如 Emby `/Views`
    /// 返回 403），整表 [libraries] 会跳过失败源，别的源成功时错误被丢弃；
    /// 这里单独留一份原因，界面据此解释「已连接却没内容」，不再静默落成空态。
    /// 每轮 [refresh] 用核心带失败清单的口径整体替换：源恢复（有库返回）后
    /// 对应条目自然消失；删源时 [removeSource] 清掉对应条目。
    @Published var libraryErrors: [String: String] = [:]

    @Published var records: [PlayRecord] = []
    @Published var favorites: [MediaItem] = []
    /// 刷新族调用的代际号：refresh() / refreshRecords() 都是异步的，完成顺序
    /// 不一定跟发起顺序一致。删除记录前发起的慢刷新可能在删除完成之后才回来，
    /// 用删除前的旧数据盖掉 records，行就「复活」了（重进页面才消失）。每次
    /// 调用记下自己的代际号，写回时发现已不是最新一代就整轮丢弃。
    private var refreshGeneration = 0
    /// 启动时读出来的首页落盘快照（nil = 没有缓存 / 第一次启动）：
    /// 首页先拿它把上次的样子铺出来，连接和刷新回来再替换成新鲜数据。
    var homeSnapshot: HomeSnapshot?
    /// 本次启动是否已经把缓存铺到首页：只铺一次。重连 / 切源后走正常
    /// 加载，不再拿缓存糊弄（陈旧数据配新连接容易误导）。
    var homeCacheConsumed = false
    @Published var connecting = false
    @Published var coreError: String?
    @Published var toast: String?
    /// 待确认的操作；ShellView 负责画那张深色确认卡片。
    @Published var confirm: ConfirmRequest?
    /// 自定义源导入 / 管理弹层请求；ShellView 负责整窗盖那张弹层
    /// （压暗遮罩 + 居中卡片），管理页里的删除确认再盖在它上面。
    /// nil = 未打开；`config == nil` 是新增导入，否则管理已有来源。
    @Published var customSheet: CustomSheetRequest?
    /// 服务器添加 / 编辑表单请求；同样由 ShellView 窗口根整窗盖
    /// （`ServerFormSheet`），和自定义源弹层同口径。
    @Published var serverForm: ServerFormRequest?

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

    var hasSources: Bool { !normalSources.isEmpty }

    func libraries(of sourceId: String) -> [MediaLibrary] {
        libraries.filter { $0.sourceId == sourceId }
    }

    /// 某个源下标记为直播的媒体库；有它的源从源入口直接进直播视图。
    func liveLibrary(for sourceId: String) -> MediaLibrary? {
        libraries.first {
            $0.sourceId == sourceId && $0.category.lowercased() == "live"
        }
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
    /// 普通入口遇隐私源 id 拒绝并回落 `scopeAll`；普通非隐私源清掉隐私会话。
    func openSource(_ id: String) {
        if id != Self.scopeAll && (isPrivateSource(id) || !privacyStoreHealthy) {
            privateScopeId = nil
            if scope != Self.scopeAll { scope = Self.scopeAll }
            page = .home
            return
        }
        privateScopeId = nil
        scope = id
        page = .home
    }

    /// 侧栏「首页」动作：即使当前已在首页（`page` 不变），也显式退出隐私会话。
    func openHome() {
        privateScopeId = nil
        page = .home
    }

    /// 让首页直接打开某个网盘媒体库（服务器页 / 快捷入口 / 同步回调用）。
    func openCatalogLibrary(id: Int64, title: String? = nil, sourceId: String? = nil) {
        pendingCatalogLibrary = CatalogLibraryRequest(libraryId: id, title: title)
        if let sourceId, settings.sources.contains(where: { $0.id == sourceId }),
           !isPrivateSource(sourceId) {
            privateScopeId = nil
            scope = sourceId
        }
        page = .home
    }

    /// 同步包报告 catalog 变化时由 SyncAutoRunner 调用。
    func notifyCatalogChanged() {
        catalogRevision &+= 1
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

        // 首页落盘缓存：先把上次的首页数据读进来（库 / 记录 / 收藏），
        // 各库第一页由首页 load() 从快照里取。连接和刷新在后台照跑，
        // 回来替换成新鲜数据并写回快照（见 HomeDiskCache）。
        if let snapshot = HomeDiskCache.load(from: HomeDiskCache.defaultFileURL()) {
            homeSnapshot = snapshot
            let allowedIds = normalSourceIdSet
            libraries = snapshot.libraries.filter {
                HomeLibraries.isHomeCategory($0) && allowedIds.contains($0.sourceId)
            }
            records = snapshot.records.filter { allowedIds.contains($0.sourceId) }
            favorites = snapshot.favorites.filter { allowedIds.contains($0.sourceId) }
        }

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
           let match = normalSources.first(where: { $0.id == wanted || $0.name == wanted }) {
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
                asset: UpdateAsset(url: asset, sha256: digest, size: size),
                notes: Self.fakeUpdateNotes)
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
        case .available(let version, let url, let asset, let notes):
            let update = AvailableUpdate(version: version, url: url, asset: asset,
                                         notes: notes)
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

    /// 截图巡检的假 Release 正文：分组标题 + 列表条目，形态和真实 Release 一致。
    static let fakeUpdateNotes = """
        ## 更新内容

        ### 播放与详情页

        - 详情页新增预告片播放入口：豆瓣源优先，不可用时自动回退 TMDB 外链。
        - 「标记已看」按钮的状态与标记目标跟随当前选中的集。

        ### 服务器与连接

        - 修复服务器列表源卡长时间停留「正在连接…」不收敛的问题：
          连接结果即时回报，各源状态数秒内收敛到已连接或失败。
        - 自定义源新增 HTTP 代理（可选）设置入口；留空表示直连。

        ### 内容源与发现

        - 豆瓣接口被风控时文案更友好；多路结果合并展示。
        - 失败保留上次成功的数据并标注可能过期。
        """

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

        // 挂载集合 = 非隐私源 ∪ 仍处于隐私状态的已解锁源；其余隐私源留到解锁时增量挂载。
        let mountConfigs = PrivacyFilterRules.mountCandidates(
            allConfigs: settings.sources, unlockedPrivateIds: unlockedPrivateIds,
            records: privacySnapshot)

        guard !mountConfigs.isEmpty else {
            connections = []
            core = nil
            coreError = nil
            libraryErrors = [:]
            if privateScopeId == nil { page = .sources }

            return
        }

        connecting = true
        // 新一轮连接开始：库列表要等这一轮的 refresh() 读回来。
        librariesLoaded = false
        // 旧一轮的失败原因不能带到新一轮：新 hub 还没读库，先清空。
        libraryErrors = [:]
        defer {
            // 旧的一轮结束不能把新的一轮标成「已连完」。
            if generation == connectGeneration {
                connecting = false
            }
        }

        core = nil
        guard let hub = Core() else {
            coreError = "无法加载共享核心 dvplayer_media"
            connections = mountConfigs.map {
                SourceConnection(id: $0.id, name: $0.name, kind: $0.kind,
                                 ok: false, error: "共享核心未加载")
            }
            return
        }

        // 每个源先以「正在连接」出现在列表里：谁先连完谁先变状态，
        // 不用等最慢的那个（以前是全部完成才一次性写结果）。
        // 网盘凭据从 Keychain 注入；settings.json 里只有非机密配置。
        let configs = mountConfigs.map(cloudConfigWithCredential)
        VersionCache.shared.bind(normalSources)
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

        // 逐源管线：每个源自己走完「挂载 → 登录」，每源一个任务。
        // 以前是「全部挂载完 → 一批 addManyStream」：最慢的源冷挂载要等
        // 20 秒超时，把不用挂载的快源也拖住一起等登录。现在快源（不用挂载 /
        // 已挂载）自己的挂载一回来就立刻开始登录；登录回调仍逐条进来，
        // 核心的 add_many_stream 只在推结果时短暂持写锁，多源并发连接
        // 不会挡住已连上源的首页查询。
        // 本轮开始时每个源的主线路：写回前要确认用户没在这一轮里换过线路。
        let attemptedBase = Dictionary(
            configs.map { ($0.id, $0.base) },
            uniquingKeysWith: { first, _ in first })

        var connects: [String: SourceConnection] = [:]
        var failures: [String: String] = [:]
        await withTaskGroup(of: (String, SourceConnection?, String?).self) { group in
            for config in configs {
                group.addTask {
                    // 1) 挂载：文件协议源（SMB / NFS / WebDAV）先让系统挂载，
                    // 再当本地目录接核心；其它源原样返回。
                    let effective: SourceConfig
                    do {
                        effective = try await MountSources.prepare(config)
                    } catch {
                        return (config.id, nil, error.localizedDescription)
                    }
                    guard !Task.isCancelled else { return (config.id, nil, nil) }
                    // 2) 单独登录这一个源。每连完就回调一次，卡片和侧栏立即更新。
                    do {
                        let streamed = try await hub.addManyStream([effective]) { [weak self] connection in
                            Task { @MainActor in
                                guard let self, generation == self.connectGeneration else { return }
                                self.applyConnection(connection)
                                // 多线路源谁先连上就先写回，不用等最慢的那个源。
                                self.adoptActiveLines([connection], attemptedBase: attemptedBase)
                                // Emby / Jellyfin 登录后会把占位名换成服务器自己的名字。
                                self.adoptNames([connection])
                            }
                        }
                        let connect = streamed.first(where: { $0.id == config.id }) ?? streamed.first
                        return (config.id, connect, nil)
                    } catch {
                        return (config.id, nil, error.localizedDescription)
                    }
                }
            }
            for await (id, connect, error) in group {
                if let connect {
                    connects[id] = connect
                }
                if let error {
                    failures[id] = error
                    // 挂载 / 连接异常也算这个源出结果了，立刻标出来。
                    // （登录失败的正常结果走 addManyStream 回调，不在这里。）
                    if let config = configs.first(where: { $0.id == id }) {
                        applyConnection(SourceConnection(id: config.id, name: config.name,
                                                         kind: config.kind, ok: false,
                                                         error: error))
                    }
                }
            }
        }

        // 挂载 / 连接期间又点了一次重连：这一轮的结果已经过期，别再往下写。
        guard generation == connectGeneration else { return }

        // configs 本身就是用户配置的顺序，直接按它组装结果。
        let result: [SourceConnection] = configs.map { config in
            if let error = failures[config.id] {
                return SourceConnection(id: config.id, name: config.name,
                                        kind: config.kind, ok: false, error: error)
            }
            if let connect = connects[config.id] {
                return withCustomDisplayName(connect)
            }
            return SourceConnection(id: config.id, name: config.name,
                                    kind: config.kind, ok: false,
                                    error: "核心未返回该源的连接结果")
        }

        // 连接期间用户可能删了源：只保留还配置着的。
        // 旧一轮回来时这里也能挡住「已删源又被写回」。
        let live = Set(settings.sources.map(\.id))
        let current = result.filter { live.contains($0.id) }.map { connection -> SourceConnection in
            guard connection.offlineIndex else { return connection }
            return SourceConnection(id: connection.id, name: connection.name,
                                    kind: connection.kind, ok: connection.ok,
                                    error: "网盘离线，仅可浏览本机索引",
                                    latencyMs: connection.latencyMs, base: connection.base,
                                    offlineIndex: true)
        }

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

        guard current.contains(where: \.usable) else {
            core = nil
            // 连接错误文案可能带源名：常规错误只列非隐私源的名字。
            let normalFailed = current.filter { !isPrivateSource($0.id) }
            coreError = (normalFailed.isEmpty ? current : normalFailed)
                .map { normalFailed.isEmpty ? "媒体源连接失败" : "\($0.name)：\($0.error ?? "连接失败")" }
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

    /// 自定义源的显示名由本机配置决定（用户可重命名）；核心 DVPlayer
    /// 登录会把连接名换成定义名，侧栏 / 源胶囊统一用配置里的名字。
    private func withCustomDisplayName(_ connection: SourceConnection) -> SourceConnection {
        guard connection.kind == "custom",
              let configured = settings.sources.first(where: { $0.id == connection.id }),
              !configured.name.isEmpty,
              configured.name != connection.name else { return connection }
        return SourceConnection(id: connection.id, name: configured.name,
                                kind: connection.kind, ok: connection.ok, error: connection.error,
                                latencyMs: connection.latencyMs, base: connection.base,
                                offlineIndex: connection.offlineIndex)
    }

    /// 单个源的连接结果到了：按 id 替换，清掉它的「连接中」标记。
    private func applyConnection(_ connection: SourceConnection) {
        let named = withCustomDisplayName(connection)
        let normalized = named.offlineIndex && named.error != "网盘离线，仅可浏览本机索引"
            ? SourceConnection(id: named.id, name: named.name,
                               kind: named.kind, ok: named.ok,
                               error: "网盘离线，仅可浏览本机索引",
                               latencyMs: named.latencyMs, base: named.base,
                               offlineIndex: true)
            : named
        if let index = connections.firstIndex(where: { $0.id == normalized.id }) {
            connections[index] = normalized
        } else {
            connections.append(normalized)
        }
        pendingConnections.remove(normalized.id)

        // 先连上的源先出内容：立刻刷一次库 / 记录 / 收藏，
        // 不等最慢的那个源把整轮连接拖完。只读离线索引也算可用。
        if normalized.usable {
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
    ///
    /// 三段并发取：彼此没有依赖，核心的查询队列又是 concurrent，能真并行。
    /// 以前串行（库 → 记录 → 收藏），首屏要等三段加起来；records 首调能到
    /// 1–2 秒，串起来首屏就更慢。并发后首屏只等最慢的一段。
    func refresh() async {
        guard let core else { return }
        refreshGeneration += 1
        let generation = refreshGeneration

        async let librariesCall = core.librariesDetailed()
        async let recordsCall = core.records()
        async let favoritesCall = core.favorites()

        var freshLibraries: [MediaLibrary]?
        do {
            let fresh = try await librariesCall
            guard generation == refreshGeneration else { return }
            freshLibraries = fresh.libraries
            libraries = fresh.libraries
            // 各源失败原因整轮替换：源恢复（有库返回）后条目自然消失；
            // 部分源失败时原因留在这里，首页据此出错误态（见 libraryErrors）。
            libraryErrors = Dictionary(
                fresh.errors.map { ($0.sourceId, $0.error) },
                uniquingKeysWith: { first, _ in first })
            // 上一次读库失败留下的错误不能带到这次成功的刷新里：
            // 首页会直接展示 coreError（见 LibrariesPage.emptyHint）。
            coreError = nil
        } catch {
            guard generation == refreshGeneration else { return }
            coreError = "读取媒体库失败：\(error.localizedDescription)"
        }
        // 成功 / 失败都算读过一轮：之后首页可以断定「真的没有库」或展示错误。
        librariesLoaded = true

        let freshRecords = try? await recordsCall
        guard generation == refreshGeneration else { return }
        records = freshRecords ?? []
        let freshFavorites = try? await favoritesCall
        guard generation == refreshGeneration else { return }
        favorites = freshFavorites?.items ?? []

        // 落盘：这次真读回来的部分并进快照；失败的段保留缓存旧值，
        // 下次启动还能先铺出来（见 HomeDiskCache.merging）。
        mergeHomeSnapshot(libraries: freshLibraries, records: freshRecords,
                          favorites: freshFavorites?.items)
    }

    // MARK: - 首页落盘缓存

    /// 把一轮 refresh() 的结果并进快照并落盘。全失败就什么都不写
    /// （别拿空数据把缓存洗掉）。
    private func mergeHomeSnapshot(libraries: [MediaLibrary]?,
                                   records: [PlayRecord]?,
                                   favorites: [MediaItem]?) {
        guard privacyStoreHealthy else { return }
        let allowed = normalSourceIdSet
        let cleanLibraries = libraries?.filter {
            HomeLibraries.isHomeCategory($0) && allowed.contains($0.sourceId)
        }
        let cleanRecords = records?.filter { allowed.contains($0.sourceId) }
        let cleanFavorites = favorites?.filter { allowed.contains($0.sourceId) }
        guard cleanLibraries != nil || cleanRecords != nil || cleanFavorites != nil else { return }
        let snapshot = HomeDiskCache.merging(homeSnapshot ?? HomeSnapshot(),
                                             libraries: cleanLibraries,
                                             records: cleanRecords,
                                             favorites: cleanFavorites,
                                             sections: nil)
        homeSnapshot = snapshot
        saveHomeSnapshot(snapshot)
    }

    /// 首页各库第一页铺好后调用：sections 并进快照落盘（后台写，不卡界面）。
    /// 按 libraryId 合并：单源范围只铺了这一个源的行，其它源的缓存保留。
    /// 隐私源库行绝不写入磁盘首页缓存。
    func noteHomeSectionsLoaded(_ sections: [LibrarySection]) {
        let allowed = normalSourceIdSet
        let normalSections = sections.filter { allowed.contains($0.library.sourceId) }
        guard privacyStoreHealthy, !normalSections.isEmpty else { return }
        var snapshot = homeSnapshot ?? HomeSnapshot()
        snapshot.sections = HomeDiskCache.mergedSections(
            snapshot.sections,
            incoming: normalSections,
            liveIds: Set(normalLibraries.filter(HomeLibraries.isHomeCategory).map(\.id)))
        snapshot.savedAt = Date()
        homeSnapshot = snapshot
        saveHomeSnapshot(snapshot)
    }

    private func saveHomeSnapshot(_ snapshot: HomeSnapshot) {
        let url = HomeDiskCache.defaultFileURL()
        Task.detached(priority: .utility) {
            HomeDiskCache.save(snapshot, to: url)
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
        // 代际号 +1：进行中的旧刷新（含整轮 refresh）回来时就不再写 records，
        // 这里拿到的才是最新一份。
        refreshGeneration += 1
        let generation = refreshGeneration
        let fresh = try? await core.records()
        guard generation == refreshGeneration else { return }
        records = fresh ?? []
    }

    // MARK: - 源管理

    /// 连接前把网盘凭据从本机安全存储注入；`settings.json` 里只留非敏感配置。
    /// 自定义源不需要客户端密钥。其它类型原样返回。
    private func cloudConfigWithCredential(_ config: SourceConfig) -> SourceConfig {
        guard ["p115", "quark"].contains(config.kind) else { return config }
        var copy = config
        copy.credential = CloudCredentialStore.load(sourceId: config.id)
        return copy
    }

    /// 连接与保存共用的基础配置准备：注入云凭据并为本地/挂载/网盘/自定义源补 dataDir。
    private func baseConfigForMount(_ incoming: SourceConfig) -> SourceConfig {
        var config = cloudConfigWithCredential(incoming)
        let cloud = ["p115", "quark"].contains(config.kind)
        let custom = config.kind == "custom"
        if (config.kind == "local" || config.kind == "strm" ||
            MountSources.isMount(config.kind) || cloud || custom),
           (config.dataDir ?? "").isEmpty {
            config.dataDir = AppSettings.directory.path
        }
        return config
    }

    /// 保存源配置。网盘凭据进 Keychain；Keychain 写不进去就整体失败
    /// （返回 false，什么都不落盘）——存了个没凭据的网盘源只会让用户
    /// 看到一个「已登录」却用不了的源。
    @discardableResult
    func saveSource(_ incoming: SourceConfig, collage: LibraryCollageOptions? = nil) async -> Bool {
        let cloud = ["p115", "quark"].contains(incoming.kind)
        var config = baseConfigForMount(incoming)
        // 网盘凭据进本机安全存储，普通配置里不留凭据；自定义源由核心内置密钥处理。
        if cloud, let credential = config.credential, !credential.isEmpty {
            guard CloudCredentialStore.save(sourceId: config.id, credential: credential) else {
                showToast("凭据写入本机存储失败，请检查权限后重试")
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
        saveSettings()
        await LibraryCoverStore.shared.invalidate(sourceID: config.id)
        SyncAutoRunner.scheduleLocalChange(state: self)

        // 重连放后台：某个源登录特别慢（或干脆不返回）时，不能让
        // 「保存」按钮一直卡在「保存中…」，也不能把表单关不上。
        if !appearanceOnly { Task { await connectAll() } }
        return true
    }

    func removeSource(_ id: String) async {
        await releaseMount(id)
        // 自定义源：先清实例与无引用的私有资产，再删普通配置。
        if let config = settings.sources.first(where: { $0.id == id }), config.kind == "custom" {
            _ = try? await CustomSourceClient.removeInstance(
                dataDir: config.dataDir ?? AppSettings.directory.path,
                instanceId: id, assetId: config.base)
        }
        CloudCredentialStore.delete(sourceId: id)
        settings.sources.removeAll { $0.id == id }
        settings.libraryCollages[id] = nil
        settings.homeLibraries.removeValue(forKey: id)
        if privateScopeId == id { privateScopeId = nil }
        unlockedPrivateIds.remove(id)
        // 删源顺手清掉它的库列表失败原因：旧 hub 句柄重建前界面不该再显示它。
        libraryErrors = libraryErrors.filter { $0.key != id }

        await LibraryCoverStore.shared.invalidate(sourceID: id)
        if settings.lastSourceId == id || (settings.lastSourceId.map { isPrivateSource($0) } ?? false) {
            settings.lastSourceId = normalSources.first?.id ?? Self.scopeAll
        }
        if scope == id { scope = Self.scopeAll }
        saveSettings()
        SyncAutoRunner.scheduleLocalChange(state: self)
        // 只有用户确认删除源才清理对应隐私记录；失败也不误删其它记录。
        if privacySnapshot[id] != nil {
            _ = await persistPrivacyMutation { map in
                var copy = map
                copy.removeValue(forKey: id)
                return copy
            }
        }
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

// MARK: - 隐私记录、隐私会话与增量挂载

extension AppState {
    /// 长按源列表页标题：无存活隐藏源或已有隐私流程打开时完全静默。
    func openPrivateList() {
        guard privateOverlay == nil, unlockingPrivateSourceId == nil, !privateBusy else { return }
        guard !liveHiddenSources.isEmpty else { return }
        privateOverlayError = nil
        privateOverlay = .list
    }

    func closePrivateOverlays() {
        privateOverlay = nil
        privateOverlayError = nil
    }

    /// 任一整窗弹层活跃：背景要「锁住」——弹层子窗口压不住下层的
    /// tracking area（hover 会穿透触发），视觉态（hover 高亮 / 编辑删除钮）
    /// 在弹层期间一律不写，等弹层关了再响应。
    var overlayActive: Bool {
        privateOverlay != nil || serverForm != nil || addPickerOpen ||
            customSheet != nil || confirm != nil || updatePrompt != nil
    }

    /// 密码卡 / 管理卡的返回与背景点击：只回到隐藏列表，不退出整个列表。
    func backToPrivateList() {
        guard unlockingPrivateSourceId == nil else { return }
        privateOverlayError = nil
        privateOverlay = liveHiddenSources.isEmpty ? nil : .list
    }

    /// 仅供隐私入口在验证并挂载成功后调用：只设内存 `privateScopeId` 与首页 `page`，
    /// 绝不写 `lastSourceId` / 持久当前源指针。
    func beginPrivateSession(sourceId: String) {
        guard isPrivateSource(sourceId) else { return }
        privateOverlay = nil
        privateOverlayError = nil
        detailItemId = nil
        homeDetailId = nil
        dailyDetailItem = nil
        if scope == sourceId || isPrivateSource(scope) {
            if scope != Self.scopeAll { scope = Self.scopeAll }
            else { settings.lastSourceId = Self.scopeAll }
        }
        if page != .home { page = .home }
        privateScopeId = sourceId
    }

    /// 退出内存隐私会话（隐私根返回 / Esc）：落到普通源列表，普通返回不会重进隐私库。
    func exitPrivateSession(toSources: Bool = true) {
        privateScopeId = nil
        if toSources { page = .sources }
    }

    // MARK: 选择隐藏源与密码提交

    func selectPrivateSource(_ id: String) {
        Task { await selectPrivateSourceFlow(id) }
    }

    func selectPrivateSourceFlow(_ id: String) async {
        guard !privateBusy, unlockingPrivateSourceId == nil else { return }
        guard liveHiddenSources.contains(where: { $0.id == id }) else { return }
        privateBusy = true
        defer { privateBusy = false }
        privateOverlayError = nil

        guard let fresh = await loadConfirmedPrivacyMap(), let record = fresh[id] else {
            if privacyStoreHealthy && liveHiddenSources.isEmpty {
                closePrivateOverlays()
            } else {
                privateOverlay = liveHiddenSources.isEmpty ? nil : .list
                if privateOverlay != nil {
                    privateOverlayError = privacyStoreHealthy ? "隐私记录已变更" : "隐私记录读取失败"
                }
            }
            return
        }

        if record.canEnterWithoutPassword {
            await mountAndEnterPrivateSource(id)
        } else {
            // hasPassword 为真或记录字段损坏：每次选中都弹密码框，绝不因已挂载而跳过。
            privateOverlay = .password(sourceId: id, forManage: false)
        }
    }

    func submitPrivatePassword(_ password: String) {
        Task { await submitPrivatePasswordFlow(password) }
    }

    func submitPrivatePasswordFlow(_ password: String) async {
        guard case .password(let id, let forManage) = privateOverlay else { return }
        guard !privateBusy, unlockingPrivateSourceId == nil else { return }
        privateBusy = true
        defer { privateBusy = false }
        privateOverlayError = nil

        guard password.count <= PrivacyPassword.maxPasswordLength else {
            privateOverlayError = "密码错误"
            return
        }
        // 每次提交重读最新记录而非弹窗快照；读失败故障关闭留在原弹窗。
        guard let fresh = await loadConfirmedPrivacyMap() else {
            privateOverlayError = "隐私记录读取失败"
            return
        }
        guard let record = fresh[id], privacySnapshot[id] != nil else {
            if liveHiddenSources.isEmpty {
                closePrivateOverlays()
            } else {
                privateOverlay = .list
                privateOverlayError = "隐私记录已变更"
            }
            return
        }

        let verified = await Task.detached(priority: .userInitiated) {
            record.verify(password: password)
        }.value
        guard verified else {
            // 内联提示并留在原弹窗供重试，不锁定也不清数据。
            privateOverlayError = "密码错误"
            return
        }

        if forManage {
            privateOverlay = .manage(sourceId: id)
        } else {
            await mountAndEnterPrivateSource(id)
        }
    }

    // MARK: 隐私管理（只操作 PrivacySourceStore 与内存快照，不调 saveSource/connectAll）

    func beginManagePrivateSource(_ id: String) {
        Task { await beginManagePrivateSourceFlow(id) }
    }

    func beginManagePrivateSourceFlow(_ id: String) async {
        guard privateOverlay == .list, !privateBusy, unlockingPrivateSourceId == nil else { return }
        privateBusy = true
        defer { privateBusy = false }
        privateOverlayError = nil

        guard let fresh = await loadConfirmedPrivacyMap(), let record = fresh[id] else {
            if liveHiddenSources.isEmpty {
                closePrivateOverlays()
            } else {
                privateOverlay = .list
                privateOverlayError = "隐私记录读取失败或已变更"
            }
            return
        }
        if record.canEnterWithoutPassword {
            privateOverlay = .manage(sourceId: id)
        } else {
            privateOverlay = .password(sourceId: id, forManage: true)
        }
    }

    /// 保存新隐私密码（只接受非空密码；留空由界面禁用，绝不当作改密码）。
    /// 后台计算哈希与写盘；存储写失败时返回 false 且 `privacySnapshot` 保持旧值。
    @discardableResult
    func setPrivatePassword(_ newPassword: String, for id: String) async -> Bool {
        guard !newPassword.isEmpty,
              newPassword.count <= PrivacyPassword.maxPasswordLength,
              !privateBusy, unlockingPrivateSourceId == nil else { return false }
        privateBusy = true
        defer { privateBusy = false }
        privateOverlayError = nil

        let record: PrivacySourceRecord? = await Task.detached(priority: .userInitiated) {
            PrivacySourceRecord.make(password: newPassword)
        }.value
        guard let record else {
            privateOverlayError = "隐私密码无效"
            return false
        }
        guard let fresh = await loadConfirmedPrivacyMap(), fresh[id] != nil else {
            if privacyStoreHealthy { privateOverlayError = "隐私记录已变更" }
            return false
        }
        var next = fresh
        next[id] = record
        let store = privacyStore
        let wrote = await Task.detached(priority: .userInitiated) {
            store.save(next)
        }.value
        guard wrote else {
            privateOverlayError = "保存失败，请检查本机存储权限"
            return false
        }
        privacySnapshot = next
        privacyStoreHealthy = true
        return true
    }

    /// 显式清除隐私密码：写免密记录但仍保留隐私标记（源继续隐藏，下次免密直进）。
    @discardableResult
    func clearPrivatePassword(for id: String) async -> Bool {
        guard !privateBusy, unlockingPrivateSourceId == nil else { return false }
        privateBusy = true
        defer { privateBusy = false }
        privateOverlayError = nil

        guard let fresh = await loadConfirmedPrivacyMap(), fresh[id] != nil else {
            if privacyStoreHealthy { privateOverlayError = "隐私记录已变更" }
            return false
        }
        var next = fresh
        next[id] = .passwordless()
        let store = privacyStore
        let wrote = await Task.detached(priority: .userInitiated) {
            store.save(next)
        }.value
        guard wrote else {
            privateOverlayError = "保存失败，请检查本机存储权限"
            return false
        }
        privacySnapshot = next
        privacyStoreHealthy = true
        return true
    }

    func confirmClearPrivatePassword(for id: String) {
        askConfirm(
            title: "清除隐私密码",
            message: "清除后该服务器仍会保持隐藏，下次从隐私入口选择时无需密码直接进入。",
            confirmTitle: "清除",
            danger: false
        ) {
            Task { @MainActor [weak self] in
                _ = await self?.clearPrivatePassword(for: id)
            }
        }
    }

    /// 取消隐藏：删除隐私记录（存储写成功才更新快照）并增量挂载进当前主 hub，
    /// 不建隐私会话、不调 `connectAll`、不触发全量 hub 重建。
    @discardableResult
    func unhidePrivateSource(_ id: String) async -> Bool {
        guard !privateBusy, unlockingPrivateSourceId == nil else { return false }
        privateBusy = true
        defer { privateBusy = false }
        privateOverlayError = nil

        guard let fresh = await loadConfirmedPrivacyMap(), fresh[id] != nil else {
            if privacyStoreHealthy { privateOverlayError = "隐私记录已变更" }
            return false
        }
        var next = fresh
        next.removeValue(forKey: id)
        let store = privacyStore
        let wrote = await Task.detached(priority: .userInitiated) {
            store.save(next)
        }.value
        guard wrote else {
            privateOverlayError = "取消隐藏失败，请检查本机存储权限"
            return false
        }
        privacySnapshot = next
        privacyStoreHealthy = true
        unlockedPrivateIds.remove(id)
        if privateScopeId == id { privateScopeId = nil }

        // 源已在普通列表立即可见；同步把它增量挂进主 hub，失败只影响连接状态不影响可见性。
        _ = await mountSourceIncrementally(id, forceAdd: true)
        if liveHiddenSources.isEmpty {
            closePrivateOverlays()
        } else {
            privateOverlay = .list
        }
        return true
    }

    /// 手动恢复路径：重新加载隐私记录，成功才恢复健康标记与新快照。
    func reloadPrivacyStore() async {
        _ = await loadConfirmedPrivacyMap()
    }

    // MARK: 表单联合事务保存

    /// 表单保存源配置与隐私开关的事务：
    /// 先写隐私记录（失败则不动源配置），再写源配置与云凭据；源配置保存失败则回滚隐私记录。
    /// 新设为隐藏时不写 `lastSourceId`、把指向该 id 的 `scope`/`lastSourceId` 重置为 `scopeAll`，
    /// 不做全量重连（避免打断正在进行的播放），已挂载源加入内存 `unlockedPrivateIds` 保路由。
    @discardableResult
    func saveSourceWithPrivacy(_ incoming: SourceConfig,
                               collage: LibraryCollageOptions? = nil,
                               makePrivate: Bool,
                               privacyPassword: String) async -> Bool {
        guard makePrivate else {
            return await saveSource(incoming, collage: collage)
        }
        guard privacyPassword.count <= PrivacyPassword.maxPasswordLength else {
            showToast("隐私密码不能超过 256 个字符")
            return false
        }

        let newRecord: PrivacySourceRecord? = privacyPassword.isEmpty
            ? .passwordless()
            : await Task.detached(priority: .userInitiated) {
                PrivacySourceRecord.make(password: privacyPassword)
            }.value
        guard let newRecord else {
            showToast("隐私密码设置失败")
            return false
        }
        guard let baseMap = await loadConfirmedPrivacyMap() else {
            showToast("隐私记录读取失败，未保存服务器")
            return false
        }
        var nextMap = baseMap
        nextMap[incoming.id] = newRecord

        let store = privacyStore
        let privacyWritten = await Task.detached(priority: .userInitiated) {
            store.save(nextMap)
        }.value
        guard privacyWritten else {
            showToast("隐私设置写入失败，未保存服务器")
            return false
        }
        privacySnapshot = nextMap
        privacyStoreHealthy = true

        // 第二步：保存源配置。失败时把隐私表回滚到写前快照。
        let prepared = baseConfigForMount(incoming)
        let cloud = ["p115", "quark"].contains(prepared.kind)
        if cloud, let credential = prepared.credential, !credential.isEmpty,
           !CloudCredentialStore.save(sourceId: prepared.id, credential: credential) {
            _ = await Task.detached(priority: .userInitiated) { store.save(baseMap) }.value
            privacySnapshot = baseMap
            showToast("凭据写入本机存储失败，请检查权限后重试")
            return false
        }

        var config = prepared
        config.credential = nil
        let oldSources = settings.sources
        let oldLastSource = settings.lastSourceId
        let oldScope = scope
        let oldCollage = settings.libraryCollages[config.id]
        let wasMountedInHub = connections.contains(where: { $0.id == config.id })

        if let index = settings.sources.firstIndex(where: { $0.id == config.id }) {
            settings.sources[index] = config
        } else {
            settings.sources.append(config)
        }
        if let collage { settings.libraryCollages[config.id] = collage }
        if settings.lastSourceId == config.id { settings.lastSourceId = Self.scopeAll }
        if privateScopeId == config.id { privateScopeId = nil }
        if detailItemId.map({ PrivacyFilterRules.sourceIdPrefix(of: $0) == config.id }) == true {
            detailItemId = nil
        }
        if scope == config.id { scope = Self.scopeAll }

        let savedOK = saveSettings()
        guard savedOK else {
            settings.sources = oldSources
            settings.lastSourceId = oldLastSource
            if let oldCollage {
                settings.libraryCollages[config.id] = oldCollage
            } else {
                settings.libraryCollages[config.id] = nil
            }
            if scope != oldScope { scope = oldScope }
            saveSettings()
            let store2 = privacyStore
            let rolledBack = await Task.detached(priority: .userInitiated) {
                store2.save(baseMap)
            }.value
            privacySnapshot = rolledBack ? baseMap : nextMap
            showToast("服务器配置保存失败，隐私设置已回滚")
            return false
        }

        // 原本已挂载进主 hub 的可见源被设为隐藏：记入内存集合以在全量重建时保留路由与播放，
        // 但不把它当作免密凭证。增量隐藏不重建 hub、不改持久当前源。
        if wasMountedInHub {
            unlockedPrivateIds.insert(config.id)
        }
        await LibraryCoverStore.shared.invalidate(sourceID: config.id)
        SyncAutoRunner.scheduleLocalChange(state: self)
        return true
    }

    // MARK: 同步应用的删除差集清理（只删被移除 id，不动其余记录）

    /// 只在同步成功解码并应用源列表替换后调用：按 `oldIds - nextIds` 清理隐私记录，
    /// 若会话指向的源已被移除则清掉会话。纯排序 / 同 id 覆盖保存差集为空，不写存储。
    func cleanUpPrivacyAfterSyncRemoval(oldSourceIds: Set<String>,
                                        nextSources: [SourceConfig]) async {
        let nextIds = Set(nextSources.map(\.id))
        let removed = oldSourceIds.subtracting(nextIds)
        if let sessionId = privateScopeId, !nextIds.contains(sessionId) {
            privateScopeId = nil
        }
        let affected = removed.filter { privacySnapshot[$0] != nil }
        guard !affected.isEmpty else { return }
        _ = await persistPrivacyMutation { map in
            var copy = map
            for id in affected { copy.removeValue(forKey: id) }
            return copy
        }
    }

    // MARK: - 内部存储与挂载辅助

    private func loadConfirmedPrivacyMap() async -> [String: PrivacySourceRecord]? {
        let store = privacyStore
        let loaded: [String: PrivacySourceRecord]? = await Task.detached(priority: .userInitiated) {
            try? store.load()
        }.value
        guard let loaded else {
            privacyStoreHealthy = false
            return nil
        }
        privacySnapshot = loaded
        privacyStoreHealthy = true
        return loaded
    }

    private func persistPrivacyMutation(
        _ transform: @escaping ([String: PrivacySourceRecord]) -> [String: PrivacySourceRecord]
    ) async -> Bool {
        let store = privacyStore
        let outcome: ([String: PrivacySourceRecord], Bool)? = await Task.detached(
            priority: .userInitiated
        ) { () -> ([String: PrivacySourceRecord], Bool)? in
            guard let current = try? store.load() else { return nil }
            let next = transform(current)
            guard store.save(next) else { return (next, false) }
            return (next, true)
        }.value
        guard let outcome else {
            privacyStoreHealthy = false
            return false
        }
        guard outcome.1 else { return false }
        privacySnapshot = outcome.0
        privacyStoreHealthy = true
        return true
    }

    private func mountAndEnterPrivateSource(_ id: String) async {
        unlockingPrivateSourceId = id
        defer { unlockingPrivateSourceId = nil }
        let result = await mountSourceIncrementally(id, forceAdd: false)
        if result.ok {
            beginPrivateSession(sourceId: id)
        } else {
            if liveHiddenSources.isEmpty {
                closePrivateOverlays()
            } else {
                privateOverlay = .list
                privateOverlayError = result.error ?? "连接失败，请稍后重试"
            }
        }
    }

    /// 单源增量挂载：复用凭据注入、`dataDir` 默认化与 `MountSources.prepare`，
    /// 调 `Core.addMany([单源])`（不用 `Core.add`），把连接结果 upsert 进 `connections`、
    /// 把该源的库去重合并进 `libraries` 并刷新该源记录供库内继续观看使用。
    @discardableResult
    func mountSourceIncrementally(_ id: String,
                                  forceAdd: Bool = false) async -> (ok: Bool, error: String?) {
        let hub: Core
        if let existing = core {
            hub = existing
        } else {
            guard let created = Core() else {
                return (false, "核心组件不可用，请稍后重试")
            }
            core = created
            hub = created
        }

        // 已解锁挂载且在线的源直接复用会话，避免重复登录轮换 token。
        if !forceAdd, unlockedPrivateIds.contains(id),
           let existing = connections.first(where: { $0.id == id }), existing.ok {
            if let allLibs = try? await hub.libraries() {
                mergeMountedLibraries(allLibs.filter { $0.sourceId == id })
            }
            await mergeRecordsForMountedSource(from: hub, sourceId: id)
            librariesLoaded = true
            return (true, nil)
        }

        guard let raw = settings.sources.first(where: { $0.id == id }) else {
            return (false, "服务器配置已不存在")
        }
        do {
            let prepared = baseConfigForMount(raw)
            let effective = try await MountSources.prepare(prepared)
            let results = try await hub.addMany([effective])
            guard let connection = results.first(where: { $0.id == id }) ?? results.first else {
                return (false, "连接失败，请稍后重试")
            }
            let allLibraries = (try? await hub.libraries()) ?? []
            let ownLibraries = allLibraries.filter { $0.sourceId == id }
            applyConnection(connection)
            mergeMountedLibraries(ownLibraries)
            librariesLoaded = true

            guard PrivacyFilterRules.canEnterAfterMount(
                connection: connection, librariesForSource: ownLibraries) else {
                return (false, "连接失败，请检查网络或登录信息")
            }
            unlockedPrivateIds.insert(id)
            await mergeRecordsForMountedSource(from: hub, sourceId: id)
            return (true, nil)
        } catch {
            return (false, "连接失败，请稍后重试")
        }
    }

    private func mergeMountedLibraries(_ own: [MediaLibrary]) {
        guard !own.isEmpty else { return }
        let existingIds = Set(libraries.map(\.id))
        var merged = libraries.map { old -> MediaLibrary in
            own.first(where: { $0.id == old.id }) ?? old
        }
        for library in own where !existingIds.contains(library.id) {
            merged.append(library)
        }
        libraries = merged
    }

    private func mergeRecordsForMountedSource(from hub: Core, sourceId: String) async {
        guard let allRecords = try? await hub.records() else { return }
        let own = allRecords.filter { $0.sourceId == sourceId }
        records = records.filter { $0.sourceId != sourceId } + own
    }
}

/// 首页 Hero 轮播的高频状态：从 `AppState` 拆出来的窄观察者。
///
/// 轮播每 8 秒换帧要重写这两个字段。放在 `AppState` 里时，它的全部
/// 观察者（首页所有卡片等）都会跟着重估一遍；拆出来之后只有显式订阅
/// 它的视图（侧栏镜像层、整页渐变底、首页内容底色）响应换帧。
/// 由 `ShellView` 持有并注入，生命周期与外壳一致。
@MainActor
final class HeroAmbientState: ObservableObject {
    /// 首页当前聚焦横幅的图：导航栏玻璃「透出 Hero」用的同源镜像层读它。
    @Published var railArtwork: String?

    /// 首页 Hero 提取出的氛围主色（v3 §6.9）：外壳整页渐变底 + 首页内容底色读它。
    @Published var heroTint: AmbientTint.Colors?
}
