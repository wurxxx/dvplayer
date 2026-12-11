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

    // —— 手动刮削 / WebDAV 同步 ——
    external fun scrapeRun(payload: String): String
    external fun scrapeSource(payload: String): String
    external fun scrapeSync(payload: String): String
    external fun progressSync(payload: String): String
    external fun syncCall(op: String, payload: String): String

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
    external fun hubItems(
        handle: Long,
        libraryId: String,
        page: Int,
        pageSize: Int,
        query: String?,
    ): String

    external fun hubSearch(handle: Long, query: String): String
    external fun hubItemSources(handle: Long, itemId: String): String
    external fun hubChildren(
        handle: Long,
        parentId: String,
        page: Int,
        pageSize: Int,
        query: String?,
    ): String

    external fun hubGenres(handle: Long, scopeId: String): String
    external fun hubDetail(handle: Long, itemId: String): String
    external fun hubPersonWorks(handle: Long, personId: String): String
    external fun hubPeople(handle: Long, itemId: String): String
    external fun hubMediaInfo(handle: Long, itemId: String): String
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
