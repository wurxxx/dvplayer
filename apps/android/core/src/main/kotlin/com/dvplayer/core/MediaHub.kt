package com.dvplayer.core

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.io.Closeable

/**
 * 核心返回 `{"ok":false}` 时抛出；[code] 是服务端的数值错误码（HTTP 状态之类），
 * [errorCode] 是结构化错误码（自定义源的 KEY_REQUIRED / HTTP_CONFIRM_REQUIRED 等）。
 */
class CoreException(
    message: String,
    val code: Long? = null,
    val errorCode: String? = null,
    val retryable: Boolean = false,
) : Exception(message)

/**
 * 共享核心的 Kotlin 门面。
 *
 * **线程**：所有方法都是阻塞的（核心内部用同步 HTTP），必须在工作线程调用；
 * [androidx.annotation.WorkerThread] 的语义，但 core 不引 androidx，靠注释约定。
 * 同一个 [MediaHub] 可以被多个线程并发调用（核心内部有锁），但会串行执行。
 */
internal object CoreJson {
    @OptIn(ExperimentalSerializationApi::class)
    val format = Json {
        // 桌面端 / 服务端加字段时 Android 老版本不能崩。
        ignoreUnknownKeys = true
        // 让 `null` 的默认值不参与序列化（查询参数、可选字段）。
        explicitNulls = false
        // SourceConfig 的默认值（空用户名、空密码…）必须真的发出去。
        encodeDefaults = true
    }
}

private inline fun <reified T> decodeEnvelope(text: String): T {
    val envelope = try {
        CoreJson.format.decodeFromString<CoreEnvelope<T>>(text)
    } catch (err: SerializationException) {
        throw CoreException("核心响应解析失败：${err.message}（原文：${text.take(200)}）")
    }
    if (!envelope.ok) {
        throw CoreException(envelope.error ?: "核心返回失败", envelope.code, envelope.errorCode, envelope.retryable ?: false)
    }
    return envelope.data ?: throw CoreException("核心响应缺少 data")
}

private inline fun <reified T> decodeEnvelopeOrNull(text: String): T? = try {
    decodeEnvelope<T>(text)
} catch (_: CoreException) {
    null
}

/** 只要 ok，不看 data（`report_progress` 这类）。 */
private fun expectOk(text: String) {
    val envelope = try {
        CoreJson.format.decodeFromString<CoreEnvelope<Unit>>(text)
    } catch (err: SerializationException) {
        throw CoreException("核心响应解析失败：${err.message}（原文：${text.take(200)}）")
    }
    if (!envelope.ok) {
        throw CoreException(envelope.error ?: "核心返回失败", envelope.code, envelope.errorCode, envelope.retryable ?: false)
    }
}

/** 不依赖 hub 的几个入口：版本、适配器类型、DV 探测。 */
object DvCore {
    /** 核心库版本；没打包进来时是 `unavailable（原因）`（不抛）。 */
    val version: String by lazy {
        runCatching { decodeEnvelope<String>(Native.coreVersion()) }
            .getOrElse { err ->
                "unavailable（${err.javaClass.simpleName}：${err.message}）"
            }
    }

    /** 支持哪些适配器：`fnos` / `emby` / `jellyfin` / `local` / `custom` 等，以核心为准。 */
    fun sourceKinds(): List<String> = decodeEnvelope(Native.sourceKinds())

    /**
     * 自定义源统一入口（不依赖 hub）。返回核心的 `data` 部分；`key` 单独传，
     * 不进入 payload / 日志。阻塞调用，界面在 IO 线程调。
     */
    fun customCall(op: String, payload: String, key: String? = null): JsonElement =
        decodeEnvelope(Native.customCall(op, payload, key?.trim()?.takeIf { it.isNotEmpty() }))

    /**
     * 判定 DV P7 是 FEL 还是 MEL。
     *
     * 只读码流前缀，找不到 RPU 就返回 null（这不是错误，P8 / SDR 片源本来就没有）。
     */
    fun probeDovi(
        url: String,
        headers: List<HttpHeader> = emptyList(),
        proxy: String = "",
    ): DoviInfo? {
        val headersJson = if (headers.isEmpty()) null
        else CoreJson.format.encodeToString(ListSerializer(HttpHeader.serializer()), headers)
        return decodeEnvelopeOrNull(Native.probeDovi(url, headersJson, proxy.ifEmpty { null }))
    }

    /**
     * 一个源的全部线路：类型 / 协议 / 主机 / 端口 / 当前线路。不联网。
     *
     * 阻塞调用；界面在 IO 线程调。
     */
    fun inspectLines(config: SourceConfig): List<LineInfo> {
        val json = CoreJson.format.encodeToString(SourceConfig.serializer(), config)
        return decodeEnvelope<LineInfoList>(Native.linesInspect(json)).lines
    }

    /**
     * 逐条测速（TCP 建连），返回可达性、延迟和最快线路。
     *
     * 阻塞调用，最长约 [timeoutMs]；界面在 IO 线程调。
     */
    fun probeLines(config: SourceConfig, timeoutMs: Int = 4000): LineProbeReport {
        val json = CoreJson.format.encodeToString(SourceConfig.serializer(), config)
        return decodeEnvelope(Native.linesProbe(json, timeoutMs))
    }

    /**
     * 自建网盘媒体库统一入口（不依赖 hub）。payload 由调用方按核心 Request
     * 契约拼好（query.op / dir / sources / tmdbKey / proxy / prefs），返回 data。
     * 阻塞调用，界面在 IO 线程调。
     */
    fun catalogCall(payload: String): JsonElement = decodeEnvelope(Native.catalogCall(payload))

    /** 上次缓存的库统计（不联网）；没有缓存返回 null。 */
    fun cachedSourceCounts(config: SourceConfig, cacheDir: String): SourceCounts? {
        val json = CoreJson.format.encodeToString(SourceConfig.serializer(), config)
        return decodeEnvelopeOrNull(Native.sourceCountsCached(json, cacheDir))
    }

    /**
     * 刷新库统计并写缓存。`maxAgeMs > 0` 且缓存新鲜时核心直接回缓存，不联网。
     * 阻塞调用，界面在 IO 线程调。
     */
    fun sourceCounts(
        config: SourceConfig,
        cacheDir: String,
        maxAgeMs: Long = 600_000,
    ): SourceCounts {
        val json = CoreJson.format.encodeToString(SourceConfig.serializer(), config)
        return decodeEnvelope(Native.sourceCounts(json, cacheDir, maxAgeMs))
    }
}

/**
 * 单源句柄：不经过聚合层，直接问一个服务器。
 *
 * 界面一般用 [MediaHub]；这个留给「添加源」时的试连、以及只配了一个源的场景。
 */
class MediaSourceHandle private constructor(private var handle: Long) : Closeable {

    companion object {
        /** 建不出来（`kind` 不认识 / 配置解析失败）返回 null。 */
        fun open(config: SourceConfig): MediaSourceHandle? {
            val handle = Native.sourceCreate(CoreJson.format.encodeToString(SourceConfig.serializer(), config))
            return if (handle == 0L) null else MediaSourceHandle(handle)
        }
    }

    private fun raw(): Long {
        check(handle != 0L) { "MediaSourceHandle 已关闭" }
        return handle
    }

    /** 登录，返回服务器给的名称与类型。 */
    fun connect(): SourceInfo = decodeEnvelope(Native.connect(raw()))

    fun libraries(): List<MediaLibrary> = decodeEnvelope(Native.libraries(raw()))

    fun items(
        libraryId: String,
        page: Int = 1,
        pageSize: Int = 60,
        query: ListQuery? = null,
    ): Page<MediaItem> = decodeEnvelope(
        Native.items(raw(), libraryId, page, pageSize, query?.let { CoreJson.format.encodeToString(ListQuery.serializer(), it) }),
    )

    fun children(
        parentId: String,
        page: Int = 1,
        pageSize: Int = 60,
        query: ListQuery? = null,
    ): Page<MediaItem> = decodeEnvelope(
        Native.children(raw(), parentId, page, pageSize, query?.let { CoreJson.format.encodeToString(ListQuery.serializer(), it) }),
    )

    fun records(): List<PlayRecord> = decodeEnvelope(Native.records(raw()))

    fun reportProgress(itemId: String, positionSeconds: Long, durationSeconds: Long) =
        expectOk(Native.reportProgress(raw(), itemId, positionSeconds, durationSeconds))

    fun reportStopped(itemId: String, positionSeconds: Long, durationSeconds: Long) =
        expectOk(Native.reportStopped(raw(), itemId, positionSeconds, durationSeconds))

    fun detail(itemId: String): MediaDetail = decodeEnvelope(Native.itemDetail(raw(), itemId))

    fun playSource(itemId: String): PlaySource = decodeEnvelope(Native.playSource(raw(), itemId))

    fun imageSource(path: String): ImageSource = decodeEnvelope(Native.imageSource(raw(), path))

    override fun close() {
        if (handle != 0L) {
            Native.sourceFree(handle)
            handle = 0L
        }
    }
}

/**
 * 聚合句柄：持有 0..N 个已登录的源，条目 id 形如 `<sourceId>:<itemId>`。
 *
 * 界面只跟它打交道。核心内部的句柄是 `Mutex` 保护的，多线程调用安全。
 */
class MediaHub private constructor(private var handle: Long) : Closeable {

    companion object {
        fun open(): MediaHub? {
            val handle = Native.hubNew()
            return if (handle == 0L) null else MediaHub(handle)
        }
    }

    private fun raw(): Long {
        check(handle != 0L) { "MediaHub 已关闭" }
        return handle
    }

    /** 自建网盘媒体库统一入口：与 [DvCore.catalogCall] 同一份核心调用。 */
    fun catalogCall(payload: String): JsonElement = DvCore.catalogCall(payload)

    /** 自定义源统一入口：与 [DvCore.customCall] 同一份核心调用。 */
    fun customCall(op: String, payload: String, key: String? = null): JsonElement =
        DvCore.customCall(op, payload, key)

    // —— 建连 ——

    /** 加一个源并登录。失败抛 [CoreException]，已加进来的源不受影响。 */
    fun add(config: SourceConfig): SourceInfo =
        decodeEnvelope(Native.hubAdd(raw(), CoreJson.format.encodeToString(SourceConfig.serializer(), config)))

    /** 并行建连，全部结束后按入参顺序返回（单个失败不抛）。 */
    fun addMany(configs: List<SourceConfig>): List<SourceConnection> = decodeEnvelope(
        Native.hubAddMany(raw(), CoreJson.format.encodeToString(ListSerializer(SourceConfig.serializer()), configs)),
    )

    /**
     * 并行建连，每连好一个就回调一次（回调来自建连线程）。
     *
     * 注意：回调里是**裸的 [SourceConnection] 对象**，没有 `{ok,data}` 外壳
     * （核心 `dv_hub_add_many_stream` 逐条 emit 的就是这个结构）；返回值才是外壳。
     * 界面别在回调里直接改 UI 状态，转主线程再做。
     */
    fun addManyStream(
        configs: List<SourceConfig>,
        onEach: (SourceConnection) -> Unit,
    ): List<SourceConnection> {
        val listener = SourceConnectListener { json ->
            runCatching { CoreJson.format.decodeFromString<SourceConnection>(json) }
                .getOrNull()
                ?.let(onEach)
        }
        return decodeEnvelope(
            Native.hubAddManyStream(
                raw(),
                CoreJson.format.encodeToString(ListSerializer(SourceConfig.serializer()), configs),
                listener,
            ),
        )
    }

    /** 已连接的源，用于设置页显示状态。 */
    fun sources(): List<SourceInfo> = decodeEnvelope(Native.hubSources(raw()))

    /**
     * 刷新库统计并写缓存，优先复用 hub 里该源已登录的实例：部分服务端对同
     * DeviceId 重新登录会轮换 token 并立即作废旧 token，另起实例刷新统计会把
     * 浏览在用的 token 顶掉。hub 里没有这个源时核心退回新建登录。
     * `maxAgeMs > 0` 且缓存新鲜时直接回缓存。阻塞调用，放 IO 线程。
     */
    fun sourceCounts(
        config: SourceConfig,
        cacheDir: String,
        maxAgeMs: Long = 600_000,
    ): SourceCounts {
        val json = CoreJson.format.encodeToString(SourceConfig.serializer(), config)
        return decodeEnvelope(Native.hubSourceCounts(raw(), json, cacheDir, maxAgeMs))
    }

    // —— 浏览 ——

    fun libraries(): List<MediaLibrary> = decodeEnvelope(Native.hubLibraries(raw()))

    /** 媒体库列表 + 各源读取失败原因（见 [LibrariesDetailed]）。 */
    fun librariesDetailed(): LibrariesDetailed =
        decodeEnvelope(Native.hubLibrariesDetailed(raw()))

    /** 自定义源 v2 首页；只查询指定源，返回的条目 ID 已带源前缀。 */
    fun customHome(sourceId: String): HomeFeed =
        decodeEnvelope(Native.hubCustomHome(raw(), sourceId))

    /** 自定义源 v2 动态筛选定义；没有此能力时抛错，不返回伪造的空列表。 */
    fun customFilters(sourceId: String): List<FilterDefinition> =
        decodeEnvelope(Native.hubCustomFilters(raw(), sourceId))

    /**
     * 按浏览范围与已选条件取动态筛选定义。[scopeId] 传限定过的不透明 ID
     * （空 = 不限范围），[query] 携带当前已选条件（null = 默认）。
     * scope 必须属于 [sourceId]，没有此能力时抛错。
     */
    fun customFiltersScoped(
        sourceId: String,
        scopeId: String = "",
        query: ListQuery? = null,
    ): List<FilterDefinition> =
        decodeEnvelope(
            Native.hubCustomFiltersScoped(
                raw(),
                sourceId,
                scopeId,
                query?.let { CoreJson.format.encodeToString(ListQuery.serializer(), it) }.orEmpty(),
            ),
        )

    fun items(
        libraryId: String,
        page: Int = 1,
        pageSize: Int = 60,
        query: ListQuery? = null,
    ): Page<MediaItem> = decodeEnvelope(
        Native.hubItems(raw(), libraryId, page, pageSize, query?.let { CoreJson.format.encodeToString(ListQuery.serializer(), it) }),
    )

    /** 聚合搜索：按标题去重、合并多来源；失败的源在 `failed` 里，不抛。 */
    fun search(query: String): SearchResult = decodeEnvelope(Native.hubSearch(raw(), query))

    /**
     * 范围搜索 / 浏览（替代旧的跨源 search）：sources 与 libraries 是并集语义，
     * 两者都空表示全部；部分源失败进 `errors`。阻塞调用，放 IO 线程。
     */
    fun discover(
        query: String = "",
        sources: List<String> = emptyList(),
        libraries: List<String> = emptyList(),
        offset: Int = 0,
        limit: Int = 60,
        filters: Map<String, JsonElement> = emptyMap(),
        sort: String? = null,
        descending: Boolean = false,
        cursor: String? = null,
    ): DiscoveryResult = decodeEnvelope(
        Native.hubDiscover(
            raw(),
            CoreJson.format.encodeToString(
                DiscoverRequest.serializer(),
                DiscoverRequest(
                    query = query,
                    sources = sources,
                    libraries = libraries,
                    offset = offset,
                    limit = limit,
                    filters = filters,
                    sort = sort,
                    descending = descending,
                    cursor = cursor,
                ),
            ),
        ),
    )

    /** 当前条目的精确可播放版本（含 label / available）。 */
    fun currentVersions(itemId: String): List<ItemSource> =
        decodeEnvelope(Native.hubCurrentVersions(raw(), itemId))

    @kotlinx.serialization.Serializable
    private data class DiscoverRequest(
        val query: String,
        val sources: List<String>,
        val libraries: List<String>,
        val offset: Int,
        val limit: Int,
        val filters: Map<String, JsonElement>,
        val sort: String?,
        val descending: Boolean,
        val cursor: String?,
    )

    /** 同一部片在各源的条目（搜索结果切源用）。 */
    fun itemSources(itemId: String): List<ItemSource> = decodeEnvelope(Native.hubItemSources(raw(), itemId))

    fun children(
        parentId: String,
        page: Int = 1,
        pageSize: Int = 60,
        query: ListQuery? = null,
    ): Page<MediaItem> = decodeEnvelope(
        Native.hubChildren(raw(), parentId, page, pageSize, query?.let { CoreJson.format.encodeToString(ListQuery.serializer(), it) }),
    )

    fun genres(scopeId: String): List<Genre> = decodeEnvelope(Native.hubGenres(raw(), scopeId))

    /** 直播频道节目单；按需调用，`refresh` 为 true 时让核心重新拉取。 */
    fun liveProgrammes(channelId: String, refresh: Boolean = false): List<LiveProgramme> =
        decodeEnvelope(Native.hubLiveProgrammes(raw(), channelId, if (refresh) 1 else 0))

    fun detail(itemId: String): MediaDetail = decodeEnvelope(Native.hubDetail(raw(), itemId))

    fun personWorks(personId: String): List<MediaItem> = decodeEnvelope(Native.hubPersonWorks(raw(), personId))

    fun people(itemId: String): List<Person> = decodeEnvelope(Native.hubPeople(raw(), itemId))

    fun mediaInfo(itemId: String): MediaInfo = decodeEnvelope(Native.hubMediaInfo(raw(), itemId))

    /** 播放页一次取全：媒体信息 + 播放源（续播点已合并统一观看记录）。 */
    fun mediaBundle(itemId: String): MediaBundle = decodeEnvelope(Native.hubMediaBundle(raw(), itemId))

    // —— 播放 ——

    fun playSource(itemId: String): PlaySource = decodeEnvelope(Native.hubPlaySource(raw(), itemId))

    fun reportProgress(itemId: String, positionSeconds: Long, durationSeconds: Long) =
        expectOk(Native.hubReportProgress(raw(), itemId, positionSeconds, durationSeconds))

    fun reportStopped(itemId: String, positionSeconds: Long, durationSeconds: Long) =
        expectOk(Native.hubReportStopped(raw(), itemId, positionSeconds, durationSeconds))

    // —— 记录 / 收藏 ——

    fun setFavorite(itemId: String, favorite: Boolean) =
        expectOk(Native.hubSetFavorite(raw(), itemId, if (favorite) 1 else 0))

    fun setWatched(itemId: String, watched: Boolean) =
        expectOk(Native.hubSetWatched(raw(), itemId, if (watched) 1 else 0))

    fun removeRecord(itemId: String) = expectOk(Native.hubRemoveRecord(raw(), itemId))

    fun favorites(page: Int = 1, pageSize: Int = 60): Page<MediaItem> =
        decodeEnvelope(Native.hubFavorites(raw(), page, pageSize))

    fun records(): List<PlayRecord> = decodeEnvelope(Native.hubRecords(raw()))

    // —— 图片 ——

    fun imageSource(path: String): ImageSource = decodeEnvelope(Native.hubImageSource(raw(), path))

    /**
     * 带显示宽度（像素）的图片地址：核心按源拼服务端缩放参数（飞牛 `?w=`、
     * Emby / Jellyfin `maxWidth`），别再把原图整张拉下来。按 2 倍显示宽传值
     * （docs/ARCHITECTURE.md 的图片尺寸约定，与桌面端一致）；0 = 按用途默认。
     */
    fun imageSource(path: String, width: Int): ImageSource =
        decodeEnvelope(Native.hubImageSourceW(raw(), path, width))

    override fun close() {
        if (handle != 0L) {
            Native.hubFree(handle)
            handle = 0L
        }
    }
}
