package com.dvplayer.core

/**
 * 共享核心的 native 入口（`libdvplayer_media_jni.so`）。
 *
 * 这一层只做类型搬运：句柄是 `Long`（`*mut SourceHandle` / `*mut HubHandle`），
 * 字符串参数可为 null，返回的都是核心的 JSON 外壳 `{"ok":…,"data":…}`。
 * 业务 API 在 [MediaHub] / [MediaSourceHandle] / [DvCore]，别在界面里直接调这里。
 *
 * **方法不能标 `internal`**：Kotlin 会把 internal 成员改名成 `coreVersion$core_debug`，
 * JNI 就找不到 `Java_com_dvplayer_core_Native_coreVersion` 了。要隐藏请用注释/分层约定，
 * 别用可见性修饰符。
 */
object Native {
    init {
        System.loadLibrary("dvplayer_media_jni")
    }

    /// JNI 自检：证明 jniLibs 打包与 `System.loadLibrary` 这条链是通的。
    external fun version(): String

    // —— 网盘扫码登录 ——
    // 115 / 夸克：核心持有二维码会话与 Cookie 兑换，这里只转发 JSON。

    /// 开始登录；参数 `{"kind":"p115|quark","app":"...","cookie":"...","proxy":"..."}`。
    external fun cloudLoginStart(options: String): String

    /// 轮询一次扫码状态。
    external fun cloudLoginPoll(session: String): String

    /// 取消登录会话，幂等。
    external fun cloudLoginCancel(session: String): String

    /// 三端共享的界面规格（尺寸 + 五级字号），转发到核心 `dv_ui_layout`。
    ///
    /// 启动时读一次；卡宽 / 字号一律取这里的值，别在 Compose 里另写一份。
    external fun uiLayout(): String

    /// 启动时注入客户端标识（设备名 / 应用版本），转发到核心 `dv_set_client_info`。
    ///
    /// 各端在创建任何媒体源之前调一次；空串表示该项用编译期兜底。
    external fun setClientInfo(device: String, version: String)

    // —— 线路（多地址） ——
    // 类型 / 协议 / 端口 / 测速都在核心算，这里只转发 JSON。

    /// 一个源的全部线路（类型 / 地址 / 当前），不联网。
    external fun linesInspect(config: String): String

    /// 逐条测速（TCP 建连），阻塞调用；`timeoutMs <= 0` 用默认 4000。
    external fun linesProbe(config: String, timeoutMs: Int): String

    // —— 库统计 ——
    // 卡片上的「电影:N 剧集:N」；缓存和联网刷新都在核心，Kotlin 只传缓存目录。

    /// 读上次缓存的库统计，不联网；没有缓存时返回 ok=false。
    external fun sourceCountsCached(config: String, cacheDir: String): String

    /// 联网刷新库统计并写缓存；`maxAgeMs > 0` 且缓存新鲜时核心直接回缓存。
    external fun sourceCounts(config: String, cacheDir: String, maxAgeMs: Long): String

    /// 同上，但优先复用 hub 里该源已登录的实例：部分服务端对同 DeviceId
    /// 重新登录会轮换 token 并立即作废旧 token，另起实例刷新统计会把浏览
    /// 在用的 token 顶掉。hub 里没有这个源时退回新建登录。
    external fun hubSourceCounts(
        handle: Long,
        config: String,
        cacheDir: String,
        maxAgeMs: Long,
    ): String

    // —— 手动刮削 / WebDAV 同步 ——
    external fun scrapeRun(payload: String): String
    external fun scrapeSource(payload: String): String
    external fun scrapeSync(payload: String): String
    external fun progressSync(payload: String): String
    external fun syncCall(op: String, payload: String): String

    // —— 自定义源 ——
    //
    // 统一入口：`op` 见 core/media/src/custom/api.rs。`key` 是单独的
    // nullable 字符串（兼容旧接口）；加密源由核心内置密钥自动解封，客户端
    // 固定传 null。绝不要把脚本正文 / 提交内容写进日志或拼进 payload。
    external fun customCall(op: String, payload: String, key: String?): String

    // —— 单源 ——
    external fun sourceKinds(): String
    external fun sourceCreate(config: String): Long
    external fun sourceFree(handle: Long)
    external fun connect(handle: Long): String
    external fun libraries(handle: Long): String
    external fun items(
        handle: Long,
        libraryId: String,
        page: Int,
        pageSize: Int,
        query: String?,
    ): String

    external fun children(
        handle: Long,
        parentId: String,
        page: Int,
        pageSize: Int,
        query: String?,
    ): String

    external fun records(handle: Long): String
    external fun reportProgress(
        handle: Long,
        itemId: String,
        position: Long,
        duration: Long,
    ): String

    external fun reportStopped(
        handle: Long,
        itemId: String,
        position: Long,
        duration: Long,
    ): String

    external fun itemDetail(handle: Long, itemId: String): String
    external fun playSource(handle: Long, itemId: String): String
    external fun imageSource(handle: Long, path: String): String

    /// DV P7 的 FEL / MEL 判定；不依赖 hub。
    external fun probeDovi(url: String, headers: String?, proxy: String?): String

    // —— 聚合层 ——
    external fun hubNew(): Long
    external fun hubFree(handle: Long)
    external fun hubAdd(handle: Long, config: String): String
    external fun hubAddMany(handle: Long, configs: String): String

    /// `listener.onSource(json)` 从建连线程回调，实现方自己切线程。
    external fun hubAddManyStream(
        handle: Long,
        configs: String,
        listener: SourceConnectListener,
    ): String

    external fun hubSources(handle: Long): String
    external fun hubLibraries(handle: Long): String
    external fun hubLibrariesDetailed(handle: Long): String
    external fun hubCustomHome(handle: Long, sourceId: String): String
    external fun hubCustomFilters(handle: Long, sourceId: String): String
    /**
     * 带浏览范围和已选条件的筛选定义。[scopeId] 是限定过的不透明 ID（空串 = 不限范围），
     * [query] 是 ListQuery JSON（空串 = 默认条件）；scope 必须属于 [sourceId]。
     */
    external fun hubCustomFiltersScoped(handle: Long, sourceId: String, scopeId: String, query: String): String
    external fun hubItems(
        handle: Long,
        libraryId: String,
        page: Int,
        pageSize: Int,
        query: String?,
    ): String

    external fun hubSearch(handle: Long, query: String): String
    /// 范围搜索 / 浏览：payload `{query,sources,libraries,offset,limit}`。
    external fun hubDiscover(handle: Long, payload: String): String
    external fun hubItemSources(handle: Long, itemId: String): String
    /// 当前条目的精确版本（可播放资源）列表。
    external fun hubCurrentVersions(handle: Long, itemId: String): String

    // —— 网盘自建媒体库 ——
    // 请求 JSON 含 dir / sources / query / tmdbKey / proxy / prefs，返回统一外壳。
    external fun catalogCall(payload: String): String
    external fun hubChildren(
        handle: Long,
        parentId: String,
        page: Int,
        pageSize: Int,
        query: String?,
    ): String

    external fun hubGenres(handle: Long, scopeId: String): String

    /// 自定义源直播频道的节目单；`refresh` 非 0 强制刷新。
    external fun hubLiveProgrammes(handle: Long, channelId: String, refresh: Int): String
    external fun hubDetail(handle: Long, itemId: String): String
    external fun hubPersonWorks(handle: Long, personId: String): String
    external fun hubPeople(handle: Long, itemId: String): String
    external fun hubMediaInfo(handle: Long, itemId: String): String
    /// 播放页一次取全：媒体信息 + 播放源（续播点已合并统一观看记录）。
    external fun hubMediaBundle(handle: Long, itemId: String): String
    external fun hubPlaySource(handle: Long, itemId: String): String
    external fun hubReportProgress(
        handle: Long,
        itemId: String,
        position: Long,
        duration: Long,
    ): String

    external fun hubReportStopped(
        handle: Long,
        itemId: String,
        position: Long,
        duration: Long,
    ): String

    external fun hubSetFavorite(handle: Long, itemId: String, favorite: Int): String
    external fun hubSetWatched(handle: Long, itemId: String, watched: Int): String
    external fun hubRemoveRecord(handle: Long, itemId: String): String
    external fun hubFavorites(handle: Long, page: Int, pageSize: Int): String
    external fun hubRecords(handle: Long): String
    external fun hubImageSource(handle: Long, path: String): String

    /// 带显示宽度（像素）的图片地址：飞牛拼 `?w=`、Emby / Jellyfin 换 `maxWidth`；
    /// `width <= 0` 与 [hubImageSource] 等价（核心约定，按用途给默认值）。
    external fun hubImageSourceW(handle: Long, path: String, width: Int): String

    /// 核心库版本（`dv_version`，走 JSON 外壳）。
    external fun coreVersion(): String

    // —— Plex 网页登录 ——
    //
    // Plex 没有「用户名 + 密码」接口：授权只能在 Plex 官方页面完成。核心持有
    // PIN 流程，这里只转发；返回的 JSON 由 [PlexLogin] 解析。

    /// 开始登录。`config` 是 `{"deviceName":"…"}`。
    external fun plexLoginStart(config: String): String

    /// 轮询一次登录状态。
    external fun plexLoginPoll(session: String): String

    /// 放弃会话（关掉登录界面时调），幂等。
    external fun plexLoginCancel(session: String): String

    // —— 直播（IPTV）——
    //
    // 订阅解析 / 请求头 / EPG / 刷新 / 播放计划都在 Rust core，Android 只搬运
    // JSON。`op` 与 `payload` 的约定见 core/media/src/iptv/mod.rs。

    /// IPTV 统一入口：返回 `{"ok":…,"data":…}`。
    external fun iptvCall(op: String, payload: String): String
}

/**
 * `hubAddManyStream` 的逐源回调。
 *
 * 回调来自 Rust 的建连线程（可能多个线程同时进来），实现方要自己保证线程安全，
 * 界面侧通常转主线程再更新状态。
 */
fun interface SourceConnectListener {
    fun onSource(json: String)
}
