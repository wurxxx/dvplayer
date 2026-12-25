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
    val recordsCalls = AtomicInteger(0)

    var favoritesResult: Page<MediaItem> = Page()

    /** [libraryOf] 的返回（按 sourceId 过滤）。 */
    var libraryResult: List<MediaLibrary> = emptyList()

    /** [items] 的返回（首页「最近添加」/ hero 候选的取数口）；
     * [itemsError] 非空时优先抛出（模拟服务器库条目读取失败）。 */
    var itemsResult: Page<MediaItem> = Page()
    var itemsError: Throwable? = null

    /**
     * [items] 的按页返回：非空时按 page 取（服务器库内容页「加载更多」的
     * 分页测试用）；页不在表里或表为空时回 [itemsResult]（既有口径不变）。
     */
    var itemsByPage: Map<Int, Page<MediaItem>> = emptyMap()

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
        return recordsResult
    }

    override suspend fun favorites(page: Int, pageSize: Int): Page<MediaItem> {
        gate?.await()
        return favoritesResult
    }

    override suspend fun bitmap(path: String?, targetWidth: Int, cacheNamespace: String): Bitmap? = null

    override fun libraryOf(sourceId: String): List<MediaLibrary> =
        libraryResult.filter { it.sourceId == sourceId }

    override suspend fun items(
        libraryId: String,
        page: Int,
        pageSize: Int,
        query: ListQuery?,
    ): Page<MediaItem> {
        itemsError?.let { throw it }
        return itemsByPage[page] ?: itemsResult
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
        return sourcesResult
    }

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
