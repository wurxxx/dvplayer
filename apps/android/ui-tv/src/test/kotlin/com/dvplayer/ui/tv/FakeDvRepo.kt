package com.dvplayer.ui.tv

import android.content.Context
import android.graphics.Bitmap
import com.dvplayer.core.CoreException
import com.dvplayer.core.DiscoveryResult
import com.dvplayer.core.ItemSource
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.Page
import com.dvplayer.core.Person
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.SearchResult
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import com.dvplayer.data.DvRepository
import com.dvplayer.data.LibraryCollageOptions
import com.dvplayer.data.privacy.PrivacyRules
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * TV 屏幕测试的替身仓库：[:data] 的 [DvRepository] 取数口已开 `open`，
 * 这里用子类替换核心相关的取数（核心 JNI 在 JVM 上不可用），其余状态
 * （configs / connections / 偏好落盘）仍走真实现。
 *
 * - 源配置用 [seedSource] 走 addSource 落 Robolectric 的 SharedPreferences
 *   （:data DvRepositoryMoveSourceTest 同款），configs 同步更新；
 * - [gate] 非空时 search / records / favorites 挂起到 complete，测试据此
 *   钉住加载态与防重复点这类时序语义；[detailGate] 同理解详情；
 * - 详情页 / 源表单的取数口（itemSources / people / personWorks /
 *   setFavorite / setWatched / reconnect）各有 fake 返回值与调用记录，
 *   见下方「详情页注入点」；
 * - [searchQueries] / [recordsCalls] 供断言调用契约（会被 IO 线程写，
 *   用并发容器）。
 */
class FakeDvRepo(context: Context) : DvRepository(context) {

    /** search 的返回；[searchError] 非空时优先抛出（模拟全源失败）。 */
    var searchResult: SearchResult = SearchResult()
    var searchError: Throwable? = null
    val searchQueries = CopyOnWriteArrayList<String>()

    /** discover 的调用参数记录（范围切换契约断言用；IO 线程写，用并发容器）。 */
    val discoverCalls = CopyOnWriteArrayList<String>()

    /**
     * 空词浏览的返回（首字母索引的拉取数据源）：discover 只在 query 为空时
     * 改用它（含 [DiscoveryResult.more] 分页语义）；非空查询仍走 [searchResult]。
     * 未设置时退化为 [searchResult]，既有口径不变。
     */
    var browseResult: DiscoveryResult? = null

    var recordsResult: List<PlayRecord> = emptyList()
    var recordsError: Throwable? = null
    val recordsCalls = AtomicInteger(0)

    var favoritesResult: Page<MediaItem> = Page()

    /** [libraryOf] 的返回（按 sourceId 过滤）。 */
    var libraryResult: List<MediaLibrary> = emptyList()

    /** [items] 的返回（首页「最近添加」/ hero 候选的取数口）；
     * [itemsError] 非空时优先抛出（模拟服务器库条目读取失败）。 */
    var itemsResult: Page<MediaItem> = Page()
    var itemsError: Throwable? = null

    /** 按库 id 注入 items 失败（多源部分失败场景）；优先于 [itemsError]。 */
    var itemsErrorByLibrary: Map<String, Throwable> = emptyMap()

    /**
     * [items] 的按页返回：非空时按 page 取（服务器库内容页「加载更多」的
     * 分页测试用）；页不在表里或表为空时回 [itemsResult]（既有口径不变）。
     */
    var itemsByPage: Map<Int, Page<MediaItem>> = emptyMap()

    /** 按库 id 注入 items 返回（多源测试区分不同源）；缺省回 [itemsResult]。 */
    var itemsByLibrary: Map<String, Page<MediaItem>> = emptyMap()

    /** [detail] 的返回；未设置时抛错（hero 补全管线按失败跳过）。 */
    var detailResult: MediaDetail? = null

    /** 时序闸门：非空时 search / records / favorites 挂起到 complete。 */
    var gate: CompletableDeferred<Unit>? = null

    override suspend fun search(query: String): SearchResult {
        searchQueries += query
        gate?.await()
        searchError?.let { throw it }
        return searchResult
    }

    override suspend fun discover(
        query: String,
        sources: List<String>,
        libraries: List<String>,
        offset: Int,
        limit: Int,
        filters: Map<String, kotlinx.serialization.json.JsonElement>,
        sort: String?,
        descending: Boolean,
        cursor: String?,
    ): DiscoveryResult {
        searchQueries += query
        discoverCalls += "q=$query|sources=$sources|libs=$libraries"
        gate?.await()
        searchError?.let { throw it }
        // 空词浏览（索引拉取）走独立注入点，保留其 more 分页语义。
        if (query.isEmpty()) browseResult?.let { return it }
        val result = searchResult
        return DiscoveryResult(
            items = result.items,
            total = result.items.size,
            errors = result.failed.map { it.sourceName.ifBlank { "媒体源" } },
            more = false,
        )
    }

    override suspend fun records(): List<PlayRecord> {
        recordsCalls.incrementAndGet()
        gate?.await()
        recordsError?.let { throw it }
        return recordsResult
    }

    /** [removeRecord] 的调用记录（itemId 列表）；[removeError] 非空时先抛（模拟删除失败）。 */
    val removedRecordIds = mutableListOf<String>()
    var removeError: Throwable? = null

    override suspend fun removeRecord(itemId: String) {
        removedRecordIds += itemId
        removeError?.let { throw it }
    }

    override suspend fun favorites(page: Int, pageSize: Int): Page<MediaItem> {
        gate?.await()
        return favoritesResult
    }

    override suspend fun bitmap(path: String?, targetWidth: Int, cacheNamespace: String): Bitmap? = null

    override fun libraryOf(sourceId: String): List<MediaLibrary> =
        libraryResult.filter { it.sourceId == sourceId }

    /**
     * 注入「源已连上但媒体库列表读取失败」的原因（如服务端对库列表请求回
     * 403）：写进 [DvRepository.libraryErrors]，与真实路径同口径。恢复时再调
     * 一次传空表。
     */
    fun failLibraries(errors: Map<String, String>) {
        libraryErrors = errors
    }

    /**
     * [refreshLibraries] 的替身：只记调用、跑 [onRefreshLibraries]（测试在此
     * 注入恢复时序），不绑核心 hub（JVM 上不可用）。
     */
    var onRefreshLibraries: (() -> Unit)? = null
    val refreshLibrariesCalls = AtomicInteger(0)

    override suspend fun refreshLibraries() {
        refreshLibrariesCalls.incrementAndGet()
        onRefreshLibraries?.invoke()
    }

    override suspend fun items(
        libraryId: String,
        page: Int,
        pageSize: Int,
        query: ListQuery?,
    ): Page<MediaItem> {
        itemsErrorByLibrary[libraryId]?.let { throw it }
        itemsError?.let { throw it }
        return itemsByLibrary[libraryId] ?: itemsByPage[page] ?: itemsResult
    }

    override suspend fun detail(itemId: String): MediaDetail {
        detailGate?.await()
        return detailResult ?: throw CoreException("detail 未设置")
    }

    /**
     * [children] 的按父级注入点：详情页剧集列表的取数口（列季 / 取集都走
     * 它，childrenAll 在它之上翻页合并）。未设置的父级回 [childrenResult]
     * （默认空页 = 电影 / 单集语义）。
     */
    var childrenByParent: Map<String, Page<MediaItem>> = emptyMap()
    var childrenResult: Page<MediaItem> = Page()
    val childrenCalls = CopyOnWriteArrayList<String>()

    override suspend fun children(
        parentId: String,
        page: Int,
        pageSize: Int,
        query: ListQuery?,
    ): Page<MediaItem> {
        childrenCalls += parentId
        return childrenByParent[parentId] ?: childrenResult
    }

    // ------------------------------------------------------------ 详情页注入点

    /** [detail] 的时序闸门：非空时详情挂起到 complete（首屏加载态）。 */
    var detailGate: CompletableDeferred<Unit>? = null

    /** [itemSources] 的返回；[sourcesError] 非空时优先抛出。 */
    var sourcesResult: List<ItemSource> = emptyList()
    var sourcesError: Throwable? = null
    val sourcesCalls = AtomicInteger(0)

    /** [people] 的返回；[peopleError] 非空时优先抛出。 */
    var peopleResult: List<Person> = emptyList()
    var peopleError: Throwable? = null
    val peopleCalls = AtomicInteger(0)

    /** [personWorks] 的返回；[personWorksError] 非空时优先抛出。 */
    var personWorksResult: List<MediaItem> = emptyList()
    var personWorksError: Throwable? = null
    val personWorksCalls = AtomicInteger(0)

    /** [setFavorite] 的调用记录（itemId → favorite）；非空时优先抛出。 */
    val favoriteCalls = CopyOnWriteArrayList<Pair<String, Boolean>>()
    var favoriteError: Throwable? = null

    /** [setWatched] 的调用记录；非空时优先抛出。 */
    val watchedCalls = CopyOnWriteArrayList<Pair<String, Boolean>>()
    var watchedError: Throwable? = null

    /**
     * [reconnect] 的替身：只记调用并把 [reconnectResult] 写进 connections
     * （null = 不写，表单按「无连接结果」处理）。真实实现绑核心 hub，
     * JVM 上不可用。
     */
    var reconnectResult: SourceConnection? = null
    val reconnectCalls = CopyOnWriteArrayList<String>()

    override suspend fun itemSources(itemId: String): List<ItemSource> {
        sourcesCalls.incrementAndGet()
        sourcesError?.let { throw it }
        return PrivacyRules.filterItemSources(sourcesResult, fakePrivateIds(), itemId, null)
    }

    override suspend fun itemSources(itemId: String, privateSessionSourceId: String?): List<ItemSource> {
        if (privateSessionSourceId == null) return itemSources(itemId)
        sourcesCalls.incrementAndGet()
        sourcesError?.let { throw it }
        return PrivacyRules.filterItemSources(sourcesResult, fakePrivateIds(), itemId, privateSessionSourceId)
    }

    private fun fakePrivateIds(): Set<String> =
        configs.mapNotNull { if (isPrivateSource(it.id)) it.id else null }.toSet()

    override suspend fun people(itemId: String): List<Person> {
        peopleCalls.incrementAndGet()
        peopleError?.let { throw it }
        return peopleResult
    }

    override suspend fun personWorks(personId: String): List<MediaItem> {
        personWorksCalls.incrementAndGet()
        personWorksError?.let { throw it }
        return personWorksResult
    }

    override suspend fun setFavorite(itemId: String, favorite: Boolean) {
        favoriteCalls += itemId to favorite
        favoriteError?.let { throw it }
    }

    override suspend fun setWatched(itemId: String, watched: Boolean) {
        watchedCalls += itemId to watched
        watchedError?.let { throw it }
    }

    override suspend fun reconnect(sourceId: String) {
        reconnectCalls += sourceId
        reconnectResult?.let { connections[sourceId] = it }
    }


    /** 非空时 [addSource] 抛它（测事务回滚：隐私记录写入成功但源保存抛错）。 */
    var addSourceError: Throwable? = null

    /** [savePrivateSource] 的调用记录（源 id 与隐私密码草稿）；[savePrivateResult] 非空时直接返回它。 */
    val savePrivateCalls = CopyOnWriteArrayList<Pair<String, String>>()
    var savePrivateResult: Result<Unit>? = null

    /** [unlockPrivateSource] 的自定义返回；默认返回 ok=true 并写入 [connections]（避开 JNI）。 */
    var unlockBehavior: ((SourceConfig) -> SourceConnection?)? = null
    val unlockCalls = CopyOnWriteArrayList<String>()

    override fun addSource(config: SourceConfig, coverOptions: LibraryCollageOptions?) {
        addSourceError?.let { throw it }
        super.addSource(config, coverOptions)
    }

    override suspend fun savePrivateSource(config: SourceConfig, privacyPassword: String): Result<Unit> {
        savePrivateCalls += config.id to privacyPassword
        savePrivateResult?.let { return it }
        return super.savePrivateSource(config, privacyPassword)
    }

    override suspend fun unlockPrivateSource(config: SourceConfig): SourceConnection? {
        unlockCalls += config.id
        val custom = unlockBehavior
        val conn = if (custom != null) {
            custom.invoke(config)
        } else {
            SourceConnection(id = config.id, name = config.name, kind = config.kind, ok = true)
        }
        if (conn != null) connections[config.id] = conn
        return conn
    }

    /** [unhidePrivateSource] 的调用记录；测试替身不做真实 hub 增量挂载（JNI 不可用）。 */
    val unhideCalls = CopyOnWriteArrayList<String>()

    override suspend fun unhidePrivateSource(sourceId: String): Boolean {
        unhideCalls += sourceId
        val removed = privacyStore.remove(sourceId)
        if (!removed) return false
        reloadPrivacyRecords()
        val cfg = configs.firstOrNull { it.id == sourceId }
        if (cfg != null) {
            connections[sourceId] = SourceConnection(id = cfg.id, name = cfg.name, kind = cfg.kind, ok = true)
        }
        return true
    }

    /** 往本机隐私存储写一条记录并刷新可观察快照（模拟长按列表数据源）。 */
    fun seedPrivateRecord(sourceId: String, password: String? = null) {
        val record = if (password.isNullOrEmpty()) {
            com.dvplayer.core.privacy.PrivacySourceRecord.passwordless()
        } else {
            com.dvplayer.core.privacy.PrivacySourceRecord.passwordProtected(password, iterations = 1_000)
        }
        privacyStore.save(sourceId, record)
        reloadPrivacyRecords()
    }

    /** 落一个源进 SourceStore（configs 同步；不触发建连）。 */
    fun seedSource(id: String, name: String) {
        addSource(SourceConfig(id = id, name = name, kind = "plex", base = "http://127.0.0.1:8096"))
    }

    /** connections 里登记为已连上（HomeFeed 聚合 / matchAll 的口径）。 */
    fun markConnected(id: String, name: String = id) {
        connections[id] = SourceConnection(id = id, name = name, kind = "plex", ok = true)
    }

    /**
     * 把 [DvRepository.ready] 置真（private set，走公开入口）：空配置时
     * connect 提前返回 ready=true；非空配置时建连 JNI 失败（Error），但
     * finally 仍置 ready=true，runCatching 吞掉。无源引导 / matchAll 等
     * 「ready 且 …」的条件要用。
     */
    fun makeReady() {
        runCatching { runBlocking { connect() } }
    }

    /**
     * 模拟 connect() 的 connecting 起止（JVM 上真 connect 绑核心 hub 跑不出
     * 可观察的中间态）。首页 feed 的重拉接线盯着 connecting / reconnecting，
     * 竞态回归测试用它钉「重连结束后再拉一轮」的时序。
     */
    fun simulateConnecting(active: Boolean) {
        connecting = active
    }

    /** 模拟 reconnect() 的 reconnecting 起止，语义同 [simulateConnecting]。 */
    fun simulateReconnecting(ids: Set<String>) {
        reconnecting = ids
    }
}
