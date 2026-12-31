import Foundation
import DvCoreC

/// 共享核心（Rust）的 Swift 绑定。
///
/// 核心是阻塞式的（内部用 reqwest 跑同步请求），所以调用都丢到后台队列上，
/// 不挡主线程。队列是并发的：核心里的 `HubHandle` 用读写锁保护 `MediaHub`，
/// 查询可以同时进出；并发上限由核心的闸门（列表 2 路 / 其它 8 路）控制。
/// core 的统一返回：`{ok, data, error}`。
private struct Envelope<T: Decodable>: Decodable {
    let ok: Bool
    let data: T?
    let error: String?
    let code: Int64?
    let errorCode: String?
    let retryable: Bool?
}

/// 没有 data 的返回。
private struct EnvelopeNoData: Decodable {
    let ok: Bool
    let error: String?
    let code: Int64?
    let errorCode: String?
    let retryable: Bool?
}

private struct DiscoverPayload: Encodable {
    let query: String
    let sources: [String]
    let libraries: [String]
    let offset: Int
    let limit: Int
    let filters: [String: CustomJSONValue]
    let sort: String?
    let descending: Bool
    let cursor: String?
}

/// 回调盒：把 Swift 闭包带过 C ABI。调用期间用它保活。
private final class ConnectCallbackBox: @unchecked Sendable {
    let onEach: @Sendable (SourceConnection) -> Void

    init(_ onEach: @escaping @Sendable (SourceConnection) -> Void) {
        self.onEach = onEach
    }
}

/// itemSources 在途单飞：同一批等待者共享一次跨源发现结果。
private final class ItemSourcesFlight {
    var waiters: [(Result<[ItemSource], Error>) -> Void] = []
}

/// Dolby Vision P7 的增强层类型：`elType` 是 "fel" / "mel"。
public struct DoviProbe: Decodable, Sendable {
    public let profile: Int
    public let elType: String
    public let disableResidual: Bool
}

public final class Core: @unchecked Sendable {
    // 建连（connectQueue）和查询（queue）会并发读这个句柄，只在 init 里写一次。
    private let hub: DVHub?
    private let queue = DispatchQueue(label: "com.dvplayer.core", qos: .userInitiated,
                                      attributes: .concurrent)
    /// itemSources 跨源发现的在途单飞表（见 `itemSources`）。
    private let itemSourcesLock = NSLock()
    private var itemSourcesInflight: [String: ItemSourcesFlight] = [:]
    /// 建连单独一条队列：慢源可能几十秒才超时，不能占着 `queue`，
    /// 否则已经连上的源连首页都读不了（库 / 条目查询全排在它后面）。
    /// 并发队列：逐源管线里每个源各发一次 `addManyStream`（单源数组），
    /// 几路建连要真并行，不能在这条队列上排队——核心的 hub 是读写锁，
    /// 每连完一个源只短暂持写锁推一条结果，并发安全。
    private let connectQueue =
        DispatchQueue(label: "com.dvplayer.core.connect", qos: .userInitiated,
                      attributes: .concurrent)
    /// DV 探测不碰 hub 句柄，单独一条队列，没连上服务器（只有本地文件）时也能跑。
    private static let probeQueue =
        DispatchQueue(label: "com.dvplayer.dovi-probe", qos: .userInitiated)

    /// 加载到的核心版本号；DLL 缺失时是 "unavailable: ..."。
    public static let version: String = {
        guard let pointer = dv_version() else { return "unknown" }
        let text = String(cString: pointer)
        dv_string_free(pointer)
        return (try? decodeEnvelope(String.self, from: text)) ?? "unknown"
    }()

    /// 注入客户端标识（设备名 / 应用版本）：启动时调一次，见 Rust `dv_set_client_info`。
    ///
    /// 版本号从安装包现读，保证和实际跑的那份一致；Emby / Jellyfin 面板照它显示。
    public static func setClientInfo() {
        let version = (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? ""
        version.withCString { versionPtr in
            "macOS".withCString { devicePtr in
                dv_set_client_info(devicePtr, versionPtr)
            }
        }
    }

    public init?() {
        hub = dv_hub_new()
        if hub == nil {
            return nil
        }
    }

    deinit {
        if let hub {
            dv_hub_free(hub)
        }
    }

    // MARK: - 源

    public func add(_ config: SourceConfig) async throws -> SourceInfo {
        let json = String(data: try JSONEncoder().encode(config), encoding: .utf8) ?? ""
        return try await perform { hub in
            json.withCString { dv_hub_add(hub, $0) }
        }
    }

    /// 并行建连多个源：核心给每个源开一个线程登录，全部完成后按入参顺序返回。
    public func addMany(_ configs: [SourceConfig]) async throws -> [SourceConnection] {
        let json = String(data: try JSONEncoder().encode(configs), encoding: .utf8) ?? "[]"
        return try await perform { hub in
            json.withCString { dv_hub_add_many(hub, $0) }
        }
    }

    /// 并行建连，每个源连完立即回调 `onEach`（来自建连线程，界面自己转主线程）。
    public func addManyStream(
        _ configs: [SourceConfig],
        onEach: @escaping @Sendable (SourceConnection) -> Void
    ) async throws -> [SourceConnection] {
        let json = String(data: try JSONEncoder().encode(configs), encoding: .utf8) ?? "[]"
        let box = ConnectCallbackBox(onEach)
        // C 函数指针不能捕获上下文：盒子通过 user_data 传进来。
        let callback: @convention(c) (UnsafePointer<CChar>?, UnsafeMutableRawPointer?) -> Void = {
            pointer, userData in
            guard let pointer, let userData else { return }
            let text = String(cString: pointer)
            guard let data = text.data(using: .utf8),
                  let connection = try? JSONDecoder().decode(SourceConnection.self, from: data) else {
                return
            }
            Unmanaged<ConnectCallbackBox>.fromOpaque(userData)
                .takeUnretainedValue()
                .onEach(connection)
        }

        // [box] 捕获保证回调期间盒子还活着；核心调用返回时所有回调都已结束。
        // 走 connectQueue：核心那边每连完一个源就只短暂加锁推一条，
        // 这里的查询（libraries / items）不用等最慢的源。
        let text = try await raw(on: connectQueue) { [box] hub in
            json.withCString {
                dv_hub_add_many_stream(hub, $0, callback,
                                       Unmanaged.passUnretained(box).toOpaque())
            }
        }
        return try Self.decodeEnvelope([SourceConnection].self, from: text)
    }

    // MARK: - 线路（多地址）

    /// 一个源的全部线路：类型 / 协议 / 主机 / 端口 / 当前。不联网。
    public func inspectLines(_ config: SourceConfig) async throws -> [LineInfo] {
        let json = String(data: try JSONEncoder().encode(config), encoding: .utf8) ?? ""
        let text = try await rawLines { json.withCString { dv_lines_inspect($0) } }
        return try Self.decodeEnvelope(LineInfoList.self, from: text).lines
    }

    /// 逐条测速（TCP 建连耗时），返回可达性与最快线路。最长约 `timeoutMs`。
    public func probeLines(_ config: SourceConfig, timeoutMs: Int = 4000) async throws -> LineProbeReport {
        let json = String(data: try JSONEncoder().encode(config), encoding: .utf8) ?? ""
        let text = try await rawLines {
            json.withCString { dv_lines_probe($0, Int32(timeoutMs)) }
        }
        return try Self.decodeEnvelope(LineProbeReport.self, from: text)
    }

    /// 读上次缓存的库统计（纯本地，不联网）；没有缓存时抛错。
    public func cachedSourceCounts(_ config: SourceConfig, cacheDir: String) async throws -> SourceCounts {
        let json = String(data: try JSONEncoder().encode(config), encoding: .utf8) ?? ""
        let text = try await rawLines {
            json.withCString { configPtr in
                cacheDir.withCString { dirPtr in
                    dv_source_counts_cached(configPtr, dirPtr)
                }
            }
        }
        return try Self.decodeEnvelope(SourceCounts.self, from: text)
    }

    /// 拉取库统计并写缓存。缓存还新鲜（`maxAgeMs > 0`）时核心直接回缓存，
    /// 不联网。优先复用 hub 里该源已登录的实例（另起实例重登顶掉浏览在用
    /// 的 token，见 Rust `dv_hub_source_counts`）。阻塞调用，走后台队列。
    public func sourceCounts(_ config: SourceConfig, cacheDir: String,
                             maxAgeMs: Int64 = 600_000) async throws -> SourceCounts {
        let json = String(data: try JSONEncoder().encode(config), encoding: .utf8) ?? ""
        return try await perform { hub in
            json.withCString { configPtr in
                cacheDir.withCString { dirPtr in
                    dv_hub_source_counts(hub, configPtr, dirPtr, maxAgeMs)
                }
            }
        }
    }

    /// 线路接口不依赖 hub 句柄，走同一条并发队列，不挡主线程。
    private func rawLines(_ body: @escaping () -> UnsafeMutablePointer<CChar>?) async throws -> String {
        try await withCheckedThrowingContinuation { continuation in
            queue.async {
                guard let pointer = body() else {
                    continuation.resume(throwing: ApiError("核心返回了空指针"))
                    return
                }
                let text = String(cString: pointer)
                dv_string_free(pointer)
                continuation.resume(returning: text)
            }
        }
    }

    public func sources() async throws -> [SourceInfo] {
        try await perform { hub in dv_hub_sources(hub) }
    }

    // MARK: - 浏览

    public func libraries() async throws -> [MediaLibrary] {
        try await perform { hub in dv_hub_libraries(hub) }
    }

    /// 媒体库列表 + 各源读取失败原因（[libraries] 的带失败清单口径）：
    /// 登录成功而库列表请求被服务端拒绝的源（如 403）会带在 errors 里，
    /// 界面据此解释「已连接却没内容」，不再静默缺源。
    public func librariesDetailed() async throws -> LibrariesDetailed {
        try await perform { hub in dv_hub_libraries_detailed(hub) }
    }

    /// 自定义源 v2 首页；只查询指定源，返回的条目 ID 已带源前缀。
    public func customHome(_ sourceId: String) async throws -> HomeFeed {
        try await perform { hub in sourceId.withCString { dv_hub_custom_home(hub, $0) } }
    }

    /// 自定义源 v2 动态筛选定义；源没有此能力时抛错，不返回伪造的空列表。
    public func customFilters(_ sourceId: String) async throws -> [FilterDefinition] {
        try await perform { hub in sourceId.withCString { dv_hub_custom_filters(hub, $0) } }
    }

    /// 按浏览范围 + 已选条件取动态筛选定义（v2 新接口）：上游选项变化会改变下游可选项，
    /// 所以定义要带着当前 scopeId 和已选 filters 重新取。scopeId 传空串表示不限定范围，
    /// query 为 nil 时传空串，核心按默认 ListQuery 处理；scope 必须属于 sourceId，
    /// 否则核心抛错。源没有此能力时同样抛错，由调用方保证不影响浏览。
    public func customFilters(_ sourceId: String, scopeId: String,
                              query: ListQuery? = nil) async throws -> [FilterDefinition] {
        let filter = queryJSON(query)
        return try await perform { hub in
            sourceId.withCString { source in
                scopeId.withCString { scope in
                    filter.withCString { q in
                        dv_hub_custom_filters_scoped(hub, source, scope, q)
                    }
                }
            }
        }
    }

    public func items(_ libraryId: String, page: Int = 1, pageSize: Int = 60,
                      query: ListQuery? = nil) async throws -> Paged<MediaItem> {
        let filter = queryJSON(query)
        return try await perform { hub in
            libraryId.withCString { lib in
                filter.withCString { q in
                    dv_hub_items(hub, lib, Int32(page), Int32(pageSize), q)
                }
            }
        }
    }

    /// 随机播放：库顶层条目里均匀随机挑一条可播的（核心分页拉取 + 过滤目录）。
    public func shufflePick(_ libraryId: String) async throws -> MediaItem {
        try await perform { hub in libraryId.withCString { dv_hub_shuffle_pick(hub, $0) } }
    }

    public func children(_ parentId: String, page: Int = 1, pageSize: Int = 200,
                         query: ListQuery? = nil) async throws -> Paged<MediaItem> {
        let filter = queryJSON(query)
        return try await perform { hub in
            parentId.withCString { parent in
                filter.withCString { q in
                    dv_hub_children(hub, parent, Int32(page), Int32(pageSize), q)
                }
            }
        }
    }

    public func genres(_ scopeId: String) async throws -> [Genre] {
        try await perform { hub in scopeId.withCString { dv_hub_genres(hub, $0) } }
    }

    public func search(_ keyword: String) async throws -> SearchResult {
        try await perform { hub in keyword.withCString { dv_hub_search(hub, $0) } }
    }

    /// 跨源聚合发现（搜索 / 范围浏览共用）。范围为空数组表示全部源 / 库。
    public func discover(query: String, sources: [String] = [], libraries: [String] = [],
                         offset: Int = 0, limit: Int = 60,
                         filters: [String: CustomJSONValue] = [:], sort: String? = nil,
                         descending: Bool = false, cursor: String? = nil) async throws -> Discovery {
        let payload = DiscoverPayload(
            query: query, sources: sources, libraries: libraries,
            offset: offset, limit: limit, filters: filters,
            sort: sort, descending: descending, cursor: cursor
        )
        let data = try JSONEncoder().encode(payload)
        guard let json = String(data: data, encoding: .utf8) else {
            throw ApiError("参数无法序列化")
        }
        return try await perform { hub in
            json.withCString { dv_hub_discover(hub, $0) }
        }
    }

    /// 当前源 / 当前条目的版本行（不跨源搜索，轻量）。下载 / 字体等调用方按需再用。
    public func currentVersions(_ itemId: String) async throws -> [ItemSource] {
        try await perform { hub in itemId.withCString { dv_hub_current_versions(hub, $0) } }
    }

    // MARK: - 详情 / 播放

    public func detail(_ itemId: String) async throws -> MediaDetail {
        try await perform { hub in itemId.withCString { dv_hub_detail(hub, $0) } }
    }

    /// 详情页「资源」：同一部片在各源的条目（第一项是该片的最佳来源）。
    /// `currentOnly` 走 `current_versions`（不跨源；关闭跨源搜索时用）。
    ///
    /// 同一 itemId 的在途请求单飞合并：详情页 `loadSources` 与 `loadVersions`
    /// 会同时发这份重型跨源发现（当前源 detail + 全源 search + 版本探测），
    /// 以前并发跑两份，既重复耗时又把核心查询闸门挤满。
    public func itemSources(_ itemId: String, currentOnly: Bool = false) async throws -> [ItemSource] {
        if currentOnly { return try await currentVersions(itemId) }
        let key = itemId
        return try await withCheckedThrowingContinuation { continuation in
            var isLeader = false
            let flight: ItemSourcesFlight
            itemSourcesLock.lock()
            if let existing = itemSourcesInflight[key] {
                flight = existing
            } else {
                flight = ItemSourcesFlight()
                itemSourcesInflight[key] = flight
                isLeader = true
            }
            flight.waiters.append { result in
                switch result {
                case .success(let rows): continuation.resume(returning: rows)
                case .failure(let error): continuation.resume(throwing: error)
                }
            }
            itemSourcesLock.unlock()
            guard isLeader else { return }
            Task {
                let result: Result<[ItemSource], Error>
                do {
                    let rows: [ItemSource] = try await self.perform { hub in
                        itemId.withCString { dv_hub_item_sources(hub, $0) }
                    }
                    result = .success(rows)
                } catch {
                    result = .failure(error)
                }
                self.itemSourcesLock.lock()
                if self.itemSourcesInflight[key] === flight {
                    self.itemSourcesInflight.removeValue(forKey: key)
                }
                let pending = flight.waiters
                flight.waiters = []
                self.itemSourcesLock.unlock()
                for resume in pending { resume(result) }
            }
        }
    }

    /// 进度 / 收藏 / 标记看完写入后让在途 itemSources 失效：下次必须重新发现，
    /// 不再把写入前发出的旧结果（旧 watched / progress）分给后续调用。
    /// 核心没有「集 → 所属剧」的父级映射，写入集的进度会让整部剧的「资源」行
    /// 过期，拿不准受影响的是哪个 key，所以直接清空在途表；旧 flight 完成后
    /// 因对象身份不再相等，也不会误删新建的 flight。
    private func discardItemSourcesInflight(_ itemId: String) {
        _ = itemId
        itemSourcesLock.lock()
        itemSourcesInflight.removeAll()
        itemSourcesLock.unlock()
    }

    public func people(_ itemId: String) async throws -> [Person] {
        try await perform { hub in itemId.withCString { dv_hub_people(hub, $0) } }
    }

    public func personWorks(_ personId: String) async throws -> [MediaItem] {
        try await perform { hub in personId.withCString { dv_hub_person_works(hub, $0) } }
    }

    public func mediaInfo(_ itemId: String) async throws -> MediaInfo {
        try await perform { hub in itemId.withCString { dv_hub_media_info(hub, $0) } }
    }

    public func playSource(_ itemId: String) async throws -> PlaySource {
        try await perform { hub in itemId.withCString { dv_hub_play_source(hub, $0) } }
    }

    /// 直播节目单：`channelId` 是直播库条目 id，`refresh` 为 true 时让核心重拉。
    public func liveProgrammes(_ channelId: String,
                               refresh: Bool = false) async throws -> [LiveProgramme] {
        try await perform { hub in
            channelId.withCString {
                dv_hub_live_programmes(hub, $0, refresh ? Int32(1) : Int32(0))
            }
        }
    }

    /// 详情页一次取全：媒体信息 + 播放源。飞牛在核心里合并成一轮请求，
    /// Emby / Jellyfin 并行各取一次。
    public func mediaBundle(_ itemId: String) async throws -> MediaBundle {
        try await perform { hub in itemId.withCString { dv_hub_media_bundle(hub, $0) } }
    }

    /// 取图片地址与鉴权头。`width` 是显示宽度（像素，0 = 按用途默认）：
    /// 飞牛会在服务端缩放到这个宽度，别再把 1MB 的原图整张拉下来。
    public func imageSource(_ posterPath: String, width: Int = 0) async throws -> ImageSource {
        try await perform { hub in
            posterPath.withCString { dv_hub_image_source_w(hub, $0, Int32(width)) }
        }
    }

    // MARK: - 记录 / 收藏

    public func records() async throws -> [PlayRecord] {
        try await perform { hub in dv_hub_records(hub) }
    }

    public func reportProgress(_ itemId: String, position: Int, duration: Int) async throws {
        try await performVoid { hub in
            itemId.withCString {
                dv_hub_report_progress(hub, $0, Int64(position), Int64(duration))
            }
        }
        discardItemSourcesInflight(itemId)
    }

    /// 播放结束 / 关窗：Emby 要 Stopped 才会把位置写进 UserData。
    public func reportStopped(_ itemId: String, position: Int, duration: Int) async throws {
        try await performVoid { hub in
            itemId.withCString {
                dv_hub_report_stopped(hub, $0, Int64(position), Int64(duration))
            }
        }
        discardItemSourcesInflight(itemId)
    }

    /// 退出前的最后一次上报：**同步**等它发完。
    ///
    /// `NSApp.terminate` / 关窗会直接结束进程，异步 `Task` 常常还没跑到
    /// 网络请求就被带走了（服务器位置停在旧值）。核心队列是独立的并发队列，
    /// 主线程在这里等最多 `timeout` 秒，不会有死锁。
    @discardableResult
    public func reportBlocking(
        _ itemId: String, position: Int, duration: Int, stopped: Bool,
        timeout: TimeInterval = 2) -> Bool {
        let done = DispatchSemaphore(value: 0)
        queue.async { [weak self] in
            defer { done.signal() }
            guard let hub = self?.hub else { return }
            let pointer = itemId.withCString { id in
                stopped
                    ? dv_hub_report_stopped(hub, id, Int64(position), Int64(duration))
                    : dv_hub_report_progress(hub, id, Int64(position), Int64(duration))
            }
            if let pointer {
                dv_string_free(pointer)
            }
            self?.discardItemSourcesInflight(itemId)
        }

        return done.wait(timeout: .now() + timeout) == .success
    }

    @discardableResult
    public func reportStoppedBlocking(
        _ itemId: String, position: Int, duration: Int, timeout: TimeInterval = 2) -> Bool {
        reportBlocking(itemId, position: position, duration: duration,
                       stopped: true, timeout: timeout)
    }

    /// 判定 Dolby Vision P7 是 FEL 还是 MEL：只读码流前缀，找到 RPU 就返回。
    ///
    /// 这个不需要 hub（url 已经带齐鉴权），所以是静态的、走自己的队列：
    /// 本机直接播一个文件时没有任何源连着，也要能标出 FEL/MEL。
    public static func probeDovi(
        url: String, headers: [HttpHeader], proxy: String?) async throws -> DoviProbe {
        let headersJson = (try? JSONEncoder().encode(headers))
            .flatMap { String(data: $0, encoding: .utf8) } ?? "[]"

        return try await withCheckedThrowingContinuation { continuation in
            probeQueue.async {
                let pointer = url.withCString { urlPointer in
                    headersJson.withCString { headersPointer in
                        (proxy ?? "").withCString { proxyPointer in
                            dv_probe_dovi(urlPointer, headersPointer, proxyPointer)
                        }
                    }
                }

                guard let pointer else {
                    continuation.resume(throwing: ApiError("核心返回了空指针"))
                    return
                }

                let text = String(cString: pointer)
                dv_string_free(pointer)
                do {
                    continuation.resume(returning:
                        try Self.decodeEnvelope(DoviProbe.self, from: text))
                } catch {
                    continuation.resume(throwing: error)
                }
            }
        }
    }

    public func setFavorite(_ itemId: String, favorite: Bool) async throws {
        try await performVoid { hub in
            itemId.withCString { dv_hub_set_favorite(hub, $0, favorite ? 1 : 0) }
        }
        discardItemSourcesInflight(itemId)
    }

    public func setWatched(_ itemId: String, watched: Bool) async throws {
        try await performVoid { hub in
            itemId.withCString { dv_hub_set_watched(hub, $0, watched ? 1 : 0) }
        }
        discardItemSourcesInflight(itemId)
    }

    public func removeRecord(_ itemId: String) async throws {
        try await performVoid { hub in
            itemId.withCString { dv_hub_remove_record(hub, $0) }
        }
        discardItemSourcesInflight(itemId)
    }

    public func favorites(page: Int = 1, pageSize: Int = 60) async throws -> Paged<MediaItem> {
        try await perform { hub in dv_hub_favorites(hub, Int32(page), Int32(pageSize)) }
    }

    // MARK: - 网盘自建媒体库（catalog）

    /// 目录 / 自建库调用。不依赖 hub 句柄，独立后台队列；返回统一 JSON 外壳解成 DTO。
    /// payload 由 `MacCatalogClient` 组装（含 dir / sources / tmdbKey / proxy / prefs）。
    public static func catalog<T: Decodable>(_ payload: [String: Any],
                                              as type: T.Type) async throws -> T {
        let json = try encodeJSON(payload)
        let text: String = try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<String, Error>) in
            catalogQueue.async {
                let pointer: UnsafeMutablePointer<CChar>? = json.withCString { dv_catalog_call($0) }
                guard let pointer else {
                    continuation.resume(throwing: ApiError("核心返回了空指针"))
                    return
                }
                let out = String(cString: pointer)
                dv_string_free(pointer)
                continuation.resume(returning: out)
            }
        }
        return try decodeEnvelope(T.self, from: text)
    }

    private static let catalogQueue =
        DispatchQueue(label: "com.dvplayer.core.catalog", qos: .userInitiated,
                      attributes: .concurrent)

    static func encodeJSON(_ payload: [String: Any]) throws -> String {
        guard JSONSerialization.isValidJSONObject(payload) else {
            throw ApiError("参数无法序列化")
        }
        let data: Data
        do {
            data = try JSONSerialization.data(withJSONObject: payload, options: [])
        } catch {
            throw ApiError("参数无法序列化：\(error.localizedDescription)")
        }
        guard let text = String(data: data, encoding: .utf8) else {
            throw ApiError("参数无法序列化")
        }
        return text
    }

    // MARK: - FFI 细节

    private func json(_ query: ListQuery?) -> String {
        guard let query, let data = try? JSONEncoder().encode(query) else {
            return ""
        }
        return String(data: data, encoding: .utf8) ?? ""
    }

    private func queryJSON(_ query: ListQuery?) -> String { json(query) }

    /// 在核心的串行队列上跑一次调用，并把返回的 JSON 解成强类型。
    private func perform<T: Decodable>(_ body: @escaping (DVHub) -> UnsafeMutablePointer<CChar>?)
        async throws -> T {
        let text = try await raw(body)
        return try Self.decodeEnvelope(T.self, from: text)
    }

    /// 只关心 ok / error 的调用（收藏、标记看过、删记录这些没有 data）。
    ///
    /// 不能走 `decodeEnvelope`：它要求 `data` 非空，而这类操作核心返回
    /// `data: null`，会一律抛「核心没有返回数据」。直接解 `EnvelopeNoData`
    /// （只读 ok / error，忽略 data）。
    private func performVoid(_ body: @escaping (DVHub) -> UnsafeMutablePointer<CChar>?)
        async throws {
        let text = try await raw(body)
        let envelope: EnvelopeNoData
        do {
            envelope = try JSONDecoder().decode(EnvelopeNoData.self, from: Data(text.utf8))
        } catch {
            NSLog("[DvCore] 解码无 data 返回失败：\(error)")
            throw ApiError("核心返回的不是合法 JSON：\(text.prefix(120))")
        }
        guard envelope.ok else {
            throw ApiError(envelope.error ?? "未知错误", code: envelope.errorCode ?? envelope.code.map { String($0) }, retryable: envelope.retryable ?? false)
        }
    }

    /// 只取字符串，不解码（报错也要先拿到文本）。
    private func raw(_ body: @escaping (DVHub) -> UnsafeMutablePointer<CChar>?)
        async throws -> String {
        try await raw(on: queue, body)
    }

    /// 指定队列的 `raw`：建连走自己的队列，不挡住其它调用。
    private func raw(on queue: DispatchQueue,
                     _ body: @escaping (DVHub) -> UnsafeMutablePointer<CChar>?)
        async throws -> String {
        try await withCheckedThrowingContinuation { continuation in
            queue.async {
                guard let hub = self.hub else {
                    continuation.resume(throwing: ApiError("共享核心未初始化"))
                    return
                }

                guard let pointer = body(hub) else {
                    continuation.resume(throwing: ApiError("核心返回了空指针"))
                    return
                }

                let text = String(cString: pointer)
                dv_string_free(pointer)
                continuation.resume(returning: text)
            }
        }
    }

    static func decodeEnvelope<T: Decodable>(_ type: T.Type, from text: String) throws -> T {
        let envelope: Envelope<T>
        do {
            envelope = try JSONDecoder().decode(Envelope<T>.self, from: Data(text.utf8))
        } catch {
            NSLog("[DvCore] 解码 \(T.self) 失败：\(error)")
            throw ApiError("核心返回的不是合法 JSON：\(text.prefix(120))")
        }

        guard envelope.ok else {
            throw ApiError(envelope.error ?? "未知错误", code: envelope.errorCode ?? envelope.code.map { String($0) }, retryable: envelope.retryable ?? false)
        }

        guard let data = envelope.data else {
            throw ApiError("核心没有返回数据")
        }

        return data
    }
}
