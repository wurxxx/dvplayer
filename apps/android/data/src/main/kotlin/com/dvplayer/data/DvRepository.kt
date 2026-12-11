package com.dvplayer.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import com.dvplayer.core.CoreException
import com.dvplayer.core.Genre
import com.dvplayer.core.ImageSource
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaHub
import com.dvplayer.core.MediaInfo
import com.dvplayer.core.MediaItem
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.Page
import com.dvplayer.core.Person
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.PlaySource
import com.dvplayer.core.SearchResult
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import com.dvplayer.core.config.SourceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URL
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 手机端唯一的数据入口。
 *
 * 一个 `MediaHub` 活到进程结束：每次进页面重连会重新登录所有源，Emby 上一次就是
 * 几百毫秒，切个 tab 就卡一下。源配置走 [SourceStore]（播放页读的是同一份），
 * 连接结果留在 [connections] 里，失败的源也保留，让源列表能显示「失败 + 重试」。
 *
 * 所有网络 / 解码方法都是 suspend，内部切到 IO。
 */
class DvRepository(context: Context) {

    private val appContext = context.applicationContext
    private val store = SourceStore(appContext)
    internal val androidContext: Context get() = appContext
    val libraryCollagePrefs = LibraryCollagePrefs(appContext)

    /** 配置里有哪些源（含连不上的）。 */
    var configs by mutableStateOf<List<SourceConfig>>(emptyList())
        private set

    /** 每个源的连接结果；key 是 sourceId。 */
    val connections = mutableStateMapOf<String, SourceConnection>()

    /** 连上的源返回的库（按 sourceId 分组前）。 */
    var libraries by mutableStateOf<List<MediaLibrary>>(emptyList())
        private set

    /** 每个库的条目总数；拿不到就不放这个 key（界面显示 —）。 */
    var counts by mutableStateOf<Map<String, Long>>(emptyMap())
        private set

    var connecting by mutableStateOf(false)
        private set

    /** 正在单独重连的源；卡片据此显示「重连中」。 */
    var reconnecting by mutableStateOf<Set<String>>(emptySet())
        private set

    /**
     * 「已看状态变化」事件次数（每成功一次 +1）：[setWatched] 标记成功，
     * 以及本地库播放完成——进度保存首次跨过 95% 阈值（见 [notePlaybackFinished]）。
     *
     * 源首页记录首屏加载时的值，从详情 / 播放返回发现变了就重拉首屏，
     * 让「已看」角标跟着更新（方案 D7 / §4.5-4；播放完成这一路是 T5 回归补的）。
     * 失败不计数：详情页按钮会回滚、核心没落盘，首页也不该刷。
     */
    var watchedRevision by mutableIntStateOf(0)
        private set

    /** 本地源「播放完成」的翻转去重计数，见 [notePlaybackFinished]。 */
    private val finishCounter = PlaybackFinishCounter()

    /** 第一次连接流程走完（无论成功失败）。 */
    var ready by mutableStateOf(false)
        private set

    var lastError by mutableStateOf<String?>(null)
        private set

    private var hubHandle: MediaHub? = null

    /** 源配置被删过：下次取句柄时先丢掉旧的再重建。 */
    private var hubDirty = false
    private val hubLock = Mutex()

    /**
     * 图片缓存按**字节**计数（32 MB）。之前只写 maxSize、没重写 [LruCache.sizeOf]，
     * 默认每张图记 1 个「单位」——等于永远不淘汰，滑过的海报全留在内存里，
     * 原生堆一路涨到几百 MB，GC 和纹理上传把滚动拖卡。
     */
    private val images = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val imageLock = Mutex()
    private val coverRevisions = mutableStateMapOf<String, Int>()
    private val covers = object : LruCache<LibraryCoverKey, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: LibraryCoverKey, value: Bitmap): Int = value.byteCount
    }
    private val coverLock = Mutex()

    fun sourceContentRevision(sourceId: String): Int = coverRevisions[sourceId] ?: 0

    private fun invalidateLibraryCovers(sourceId: String) {
        coverRevisions[sourceId] = sourceContentRevision(sourceId) + 1
        covers.snapshot().keys.filter { it.sourceId == sourceId }.forEach(covers::remove)
    }

    fun libraryCoverKey(
        library: MediaLibrary,
        posters: List<String>,
        backdrops: List<String>,
        refreshGeneration: Int,
        /** 本机显示名（别名）；非空时烙进封面图，替代服务器原名。 */
        displayTitle: String? = null,
    ): LibraryCoverKey? {
        val options = libraryCollagePrefs[library.sourceId]
        if (!options.enabled || connecting || library.sourceId in reconnecting) return null
        if (connections[library.sourceId]?.ok != true) return null
        if (configs.none { it.id == library.sourceId }) return null
        val style = options.style
        return LibraryCoverKey(
            sourceId = library.sourceId,
            libraryId = library.id,
            // 别名是用户起好的名字，原样烙进封面；原名才需要剥「 · 服务器名」后缀。
            title = displayTitle?.takeIf { it.isNotBlank() }
                ?: libraryCoverTitle(library.title, connections.values.map { it.name }),
            style = style,
            posters = collageArtPaths(posters, maxOf(1, style.posterCount)),
            backdrops = collageArtPaths(backdrops, maxOf(1, style.backdropCount)),
            revision = sourceContentRevision(library.sourceId),
            refreshGeneration = refreshGeneration,
        )
    }

    suspend fun libraryCover(key: LibraryCoverKey): Bitmap? = coverLock.withLock {
        fun current(): Boolean = sourceContentRevision(key.sourceId) == key.revision &&
            !connecting && key.sourceId !in reconnecting &&
            libraryCollagePrefs[key.sourceId] == LibraryCollageOptions(true, key.style) &&
            configs.any { it.id == key.sourceId }

        if (!current()) return@withLock null
        covers.get(key)?.let { return@withLock it }
        try {
            val cover = LibraryCollage.compose(
                this, key.posters, key.backdrops, key.title, key.style,
                "${key.sourceId}:${key.revision}:${key.refreshGeneration}",
            ) ?: return@withLock null
            currentCoroutineContext().ensureActive()
            if (!current()) return@withLock null
            covers.put(key, cover)
            cover
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A failed image request must not poison the cache; the next visit/refresh retries.
            null
        }
    }

    // ---------------------------------------------------------------- 连接

    suspend fun connect() {
        val loaded = withContext(Dispatchers.IO) { store.load() }
        configs = loaded
        if (loaded.isEmpty()) {
            ready = true
            return
        }
        // 这一轮开始时每个源的主线路：用户中途手动切过线的源不再写回，
        // 否则旧轮次的结果会把刚选的线路盖回去（桌面端用同样的快照）。
        val attemptedBase = loaded.associate { it.id to it.base }
        connecting = true
        lastError = null
        try {
            val h = ensureHub() ?: run {
                lastError = "核心未加载"
                return
            }
            val padded = loaded.map {
                if (it.dataDir.isBlank()) it.copy(dataDir = appContext.filesDir.absolutePath) else it
            }
            val results = withContext(Dispatchers.IO) {
                val result = runCatching { h.addMany(padded) }
                val list = result.getOrElse { err ->
                    lastError = err.message ?: err.toString()
                    emptyList()
                }
                connections.clear()
                list.forEach { connections[it.id] = it }
                // 配置里有、核心没回的（配置解析失败之类）也要占位。
                padded.filter { cfg -> list.none { it.id == cfg.id } }.forEach { cfg ->
                    connections[cfg.id] = SourceConnection(
                        id = cfg.id,
                        name = cfg.name,
                        kind = cfg.kind,
                        ok = false,
                        error = "未返回连接结果",
                    )
                }
                libraries = runCatching { h.libraries() }.getOrDefault(emptyList())
                counts = loadCounts(h, libraries, connections)
                list
            }
            // 多线路源自动换过线路：把真正连上的那条记下来，下次启动先试它。
            adoptActiveLines(results, attemptedBase)
            // Emby / Jellyfin 登录后会把占位名换成服务器自己的名字，写回设置。
            adoptNames(results)
        } finally {
            connecting = false
            ready = true
            loaded.forEach { invalidateLibraryCovers(it.id) }
        }
    }

    /** 重新连单个源（失败卡片点一下重试）。 */
    suspend fun reconnect(sourceId: String) {
        val cfg = configs.firstOrNull { it.id == sourceId } ?: return
        val h = ensureHub() ?: return
        reconnecting = reconnecting + sourceId
        val attemptedBase = mapOf(cfg.id to cfg.base)
        try {
            withContext(Dispatchers.IO) {
                val padded = cfg.copy(dataDir = cfg.dataDir.ifBlank { appContext.filesDir.absolutePath })
                // 用 addMany 而不是 add：多线路源要拿回这次实际连上的线路（`base`），
                // 单条 add 只回 id / name / kind，没法把新线路写回设置。
                val conn = runCatching { h.addMany(listOf(padded)).firstOrNull() }.fold(
                    onSuccess = {
                        it ?: SourceConnection(
                            id = sourceId,
                            name = cfg.name,
                            kind = cfg.kind,
                            ok = false,
                            error = "未返回连接结果",
                        )
                    },
                    onFailure = { err ->
                        // 界面只显示一句人话，原始错误留给 logcat 排查。
                        Log.w("DvSource", "重连 ${cfg.name} 失败", err)
                        SourceConnection(sourceId, cfg.name, cfg.kind, ok = false, error = err.message)
                    },
                )
                connections[sourceId] = conn
                adoptNames(listOf(conn))
                libraries = runCatching { h.libraries() }.getOrDefault(emptyList())
                counts = loadCounts(h, libraries, connections)
            }
            // 自动换过线路就把新线路写回设置，下次启动优先试它。
            connections[sourceId]?.let { adoptActiveLines(listOf(it), attemptedBase) }
        } finally {
            reconnecting = reconnecting - sourceId
            invalidateLibraryCovers(sourceId)
        }
    }

    /**
     * 核心回报了这次实际连上的线路时，把它写回 `base`（下次启动先试它）。
     *
     * [attemptedBase] 是这一轮开始时每个源的主线路。用户在这一轮里手动切过线的
     * 源不再写回，否则旧轮次的结果会把用户刚选的线路盖回去。
     *
     * 只在「HTTP 服务器源 + 新线路确实在候选里 + 与当前 base 不同」时落盘，
     * 本地目录、SMB / NFS / WebDAV 不参与多线路。
     */
    private fun adoptActiveLines(
        results: List<SourceConnection>,
        attemptedBase: Map<String, String>,
    ) {
        if (results.isEmpty()) return
        // 重新读一遍：这一轮连接期间用户可能已经改过设置（手动切线路、编辑源）。
        val latest = store.load()
        var changed = false
        for (conn in results) {
            val active = conn.base?.trim().orEmpty()
            if (!conn.ok || active.isEmpty()) continue
            val current = latest.firstOrNull { it.id == conn.id } ?: continue
            if (!SourceAddress.supportsLines(current.kind)) continue
            if (attemptedBase[conn.id] != current.base) continue
            if (current.base == active) continue
            if (active !in current.allLines) continue
            store.upsert(current.withActiveLine(active))
            changed = true
        }
        if (changed) configs = store.load()
    }

    /**
     * Emby / Jellyfin 没填名称时，核心登录后会从 `/System/Info/Public` 读服务器
     * 自己的名字，并随连接结果回报。这里把它写回配置，卡片和下次启动都不用再
     * 显示占位名。
     *
     * 口径要和核心的 `is_placeholder_name` 一致，否则「清空名称后拿回服务器真名」
     * 会失效：核心换成真名了，界面却认为用户取过名而丢弃。
     */
    private fun adoptNames(results: List<SourceConnection>) {
        if (results.isEmpty()) return
        val latest = store.load()
        var changed = false
        for (conn in results) {
            if (!conn.ok) continue
            val name = conn.name.trim()
            if (name.isEmpty()) continue
            val current = latest.firstOrNull { it.id == conn.id } ?: continue
            if (current.name == name) continue
            val placeholder = SourceNames.isPlaceholder(current.name, current.kind)
            if (!placeholder) continue
            store.upsert(current.copy(name = name))
            changed = true
        }
        if (changed) configs = store.load()
    }

    /**
     * 重新取某个源各库的条目数（下拉刷新用）。
     *
     * 只覆盖这个源的库，别的源保持原值；某个库请求失败就保留旧数字。
     */
    suspend fun refreshCounts(sourceId: String) {
        val h = ensureHub() ?: return
        val libs = libraries.filter { it.sourceId == sourceId }
        if (libs.isEmpty()) return
        withContext(Dispatchers.IO) {
            counts = counts + loadCounts(h, libs, connections)
        }
    }

    private fun loadCounts(
        h: MediaHub,
        libs: List<MediaLibrary>,
        conns: Map<String, SourceConnection>,
    ): Map<String, Long> {
        val map = mutableMapOf<String, Long>()
        for (lib in libs) {
            if (conns[lib.sourceId]?.ok != true) continue
            runCatching { h.items(lib.id, page = 1, pageSize = 1).total }
                .onSuccess { map[lib.id] = it }
        }
        return map
    }

    private suspend fun ensureHub(): MediaHub? = hubLock.withLock {
        if (hubDirty) {
            hubHandle?.close()
            hubHandle = null
            hubDirty = false
        }
        hubHandle?.let { return it }
        withContext(Dispatchers.IO) { MediaHub.open() }?.also { hubHandle = it }
    }

    // ---------------------------------------------------------------- 配置

    /** 同步应用后整表替换（保留排序习惯）。 */
    fun replaceSources(next: List<SourceConfig>) {
        store.save(next)
        configs = store.load().sortedBy { it.name }
    }

    fun addSource(config: SourceConfig, coverOptions: LibraryCollageOptions? = null) {
        // 编辑已有源时类型锁定：类型决定适配器与地址含义，界面之外的调用也不能改。
        val existing = configs.firstOrNull { it.id == config.id }
        val saved = if (existing != null && existing.kind != config.kind) {
            config.copy(kind = lockedSourceKind(existing, config.kind))
        } else {
            config
        }
        store.upsert(saved)
        if (coverOptions != null) libraryCollagePrefs.save(saved.id, coverOptions)
        invalidateLibraryCovers(saved.id)
        configs = store.load()
    }

    /**
     * 换一条当前线路：选中的放进 `base`，其余按原顺序留作备用。
     *
     * 只改设置，重连由调用方发起（页面要显示「正在切换线路…」）。返回 false
     * 表示这条线路不可切（不在候选里 / 和当前一样 / 不是 HTTP 源）。
     */
    fun switchLine(id: String, line: String): Boolean {
        val config = configs.firstOrNull { it.id == id } ?: return false
        if (!SourceAddress.supportsLines(config.kind)) return false
        if (line.trim() == config.base || line.trim() !in config.allLines) return false
        store.upsert(config.withActiveLine(line))
        invalidateLibraryCovers(id)
        configs = store.load()
        return true
    }

    /** 拖动排序：把一条源挪到另一条的位置，顺序按当前列表写回。只在同组内调用。 */
    fun moveSource(fromId: String, toId: String) {
        if (fromId == toId) return
        val list = configs.toMutableList()
        val from = list.indexOfFirst { it.id == fromId }
        val to = list.indexOfFirst { it.id == toId }
        if (from < 0 || to < 0) return
        val item = list.removeAt(from)
        list.add(to, item)
        // 排序只动顺序：凭据没变，别重写 Keystore（save 失败会连累排序）。
        store.saveInPlace(list)
        configs = list
    }

    fun removeSource(id: String) {
        store.remove(id)
        libraryCollagePrefs.remove(id)
        invalidateLibraryCovers(id)
        configs = store.load()
        connections.remove(id)
        libraries = libraries.filterNot { it.sourceId == id }
        counts = counts.filterKeys { key -> libraries.any { it.id == key } }
        // MediaHub 没有「移除源」的接口，旧句柄里被删的源还会在 libraries() 里复活；
        // 标记一下，下次 ensureHub 丢掉句柄重建（删完紧接着 connect()）。
        hubDirty = true
    }

    fun libraryOf(sourceId: String): List<MediaLibrary> =
        libraries.filter { it.sourceId == sourceId }

    fun totalOf(sourceId: String): Long =
        libraryOf(sourceId).sumOf { counts[it.id] ?: 0L }

    fun connectedCount(): Int = connections.count { it.value.ok }

    // ---------------------------------------------------------------- 浏览

    suspend fun items(
        libraryId: String,
        page: Int = 1,
        pageSize: Int = 60,
        query: ListQuery? = null,
    ): Page<MediaItem> = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.items(libraryId, page, pageSize, query)
    }

    suspend fun children(
        parentId: String,
        page: Int = 1,
        pageSize: Int = 60,
        query: ListQuery? = null,
    ): Page<MediaItem> = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.children(parentId, page, pageSize, query)
    }

    suspend fun detail(itemId: String): MediaDetail = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.detail(itemId)
    }

    suspend fun genres(scopeId: String): List<Genre> = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        runCatching { h.genres(scopeId) }.getOrDefault(emptyList())
    }

    suspend fun people(itemId: String): List<Person> = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: return@withContext emptyList()
        runCatching { h.people(itemId) }
            .onFailure { Log.w("DvRepo", "people($itemId) 失败：${it.message}") }
            .getOrDefault(emptyList())
    }

    suspend fun mediaInfo(itemId: String): MediaInfo? = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: return@withContext null
        runCatching { h.mediaInfo(itemId) }.getOrNull()
    }

    /** 播放直链 / 续播点；播放页起播用。核心没加载时直接抛，让播放页出错误层。 */
    suspend fun playSource(itemId: String): PlaySource = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.playSource(itemId)
    }

    suspend fun search(query: String): SearchResult = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.search(query)
    }

    suspend fun records(): List<PlayRecord> = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        runCatching { h.records() }.getOrDefault(emptyList())
    }

    suspend fun favorites(page: Int = 1, pageSize: Int = 60): Page<MediaItem> =
        withContext(Dispatchers.IO) {
            val h = ensureHub() ?: throw CoreException("核心未加载")
            h.favorites(page, pageSize)
        }

    suspend fun setFavorite(itemId: String, favorite: Boolean) = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.setFavorite(itemId, favorite)
    }

    suspend fun setWatched(itemId: String, watched: Boolean) = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.setWatched(itemId, watched)
        // 只有核心没抛错才算成功：首页据此决定要不要重拉（D7）。
        watchedRevision++
        // 对账（T6-O1）：核心写成功后以核心状态为准，重置该条目的翻转计数状态。
        // 本地源的 setWatched 就是改进度（标看=pos 顶满、取消=pos 归 0），与
        // 核心 finished_entry 的推导同向；不对账的话上一轮的「已看完」会把
        // 「取消已看 → 重看到 ≥95%」的翻转吃掉，首页不重拉、角标陈旧。
        // 非本地源的已看由服务器定，计数器本就不计它们，不必对账。
        if (isLocalItem(itemId)) finishCounter.reconcile(itemId, watched)
    }

    /**
     * 上报播放进度。失败只记日志：网络抖动不该影响播放，也不该弹错。
     *
     * 桌面端每 10 秒上报一次、关窗时再报 stopped。服务端 `records()` /
     * `play_source()` 的 `ts` 就是靠这个更新的——换线路后本地记录按 URL
     * 对不上，续播点只能从服务端拿。
     *
     * 本地源写完进度若首次跨过 95%（看完口径），计一次 [watchedRevision]，
     * 见 [notePlaybackFinished]。
     */
    suspend fun reportProgress(itemId: String, positionSeconds: Long, durationSeconds: Long) =
        withContext(Dispatchers.IO) {
            val h = ensureHub() ?: return@withContext
            runCatching { h.reportProgress(itemId, positionSeconds, durationSeconds) }
                .onSuccess { notePlaybackFinished(itemId, positionSeconds, durationSeconds) }
                .onFailure { Log.w("DvRepo", "上报播放进度失败：${it.message}") }
        }

    suspend fun reportStopped(itemId: String, positionSeconds: Long, durationSeconds: Long) =
        withContext(Dispatchers.IO) {
            val h = ensureHub() ?: return@withContext
            runCatching { h.reportStopped(itemId, positionSeconds, durationSeconds) }
                .onSuccess { notePlaybackFinished(itemId, positionSeconds, durationSeconds) }
                .onFailure { Log.w("DvRepo", "上报播放停止失败：${it.message}") }
        }

    /**
     * 本地库「播放完成」事件：进度保存达到 ≥95% 看完口径（与核心
     * `finished_entry` 同口径）时计一次 [watchedRevision]，返回首页时
     * SourceHomeScreen 据此重拉首屏，让「已看」角标自动出现。
     *
     * - 只认本地源：服务端源「已看」由服务器自己定（各有阈值），客户端的
     *   95% 不代表它看完，不替它扩首页重拉的范围；
     * - 只计翻转：[PlaybackFinishCounter] 按条目去重，≥95% 的重复保存
     *   （每 10 秒一次）不会反复 bump；
     * - 只在核心写成功后计：保存失败核心状态没变，首页也不该刷
     *   （与 [setWatched] 失败不计数同一语义）。
     *
     * 剧集无需特殊处理：每集的 itemId 各自计数，最后一集未看集翻过 95%
     * 时重拉，核心的剧卡 is_watched 按「至少一集且全看完」现推，角标自然跟上。
     */
    private fun notePlaybackFinished(itemId: String, positionSeconds: Long, durationSeconds: Long) {
        if (!isLocalItem(itemId)) return
        if (finishCounter.note(itemId, positionSeconds, durationSeconds)) watchedRevision++
    }

    /**
     * 起播对账（T6-O1）：条目进入播放时，按核心当前的已看状态重置它的翻转
     * 计数状态，见 [PlaybackFinishCounter.reconcile]。
     *
     * [positionSeconds] / [durationSeconds] 用起播拿到的 [com.dvplayer.core.PlaySource]
     * 上携带的值：核心 play_source 对本地源是直接读进度文件（无缓存），这两个
     * 就是核心 `finished_entry` 判定的输入，[PlaybackFinishCounter.isFinishedRatio]
     * 按同一口径算出核心此刻的已看判定，不需要额外调核心接口。
     *
     * 为什么起播要对账：计数状态是进程内记忆，核心的已看状态可能在计数器不知情
     * 时已经变了——详情页「取消已看」一路在 [setWatched] 里对账，回归测试外部
     * 种子进度文件（或任何进程外改动）只有这里兜得住。不对账时，若重入播后首次
     * 保存就已 ≥95%（续播点落在近尾段），上一轮的「已看完」会吃掉翻转，首页
     * 角标陈旧到下次无关重拉为止。
     *
     * 只认本地源：服务端源「已看」由服务器自己定，计数器本就不计它们
     * （与 [notePlaybackFinished] 同一门槛）。
     */
    fun notePlaybackStarted(itemId: String, positionSeconds: Long, durationSeconds: Long) {
        if (!isLocalItem(itemId)) return
        finishCounter.reconcile(
            itemId,
            PlaybackFinishCounter.isFinishedRatio(positionSeconds, durationSeconds),
        )
    }

    /**
     * 条目是不是本地源。条目 id 形如 `<sourceId>:<原始 id>`（核心 hub 统一加
     * 的前缀）；「已看」计数 / 对账只认本地源，口径见 [notePlaybackFinished]。
     */
    private fun isLocalItem(itemId: String): Boolean {
        val sourceId = itemId.substringBefore(':')
        val kind = configs.firstOrNull { it.id == sourceId }?.kind
        return isLocalSourceKind(kind)
    }

    // ---------------------------------------------------------------- 图片

    /**
     * 同步查图片缓存（不取图、不解码）：给 `RemoteImage` 这类「滚回来重新组合」
     * 的卡片在组合时先查一次，命中就直接画出已有位图，不闪一帧占位。
     * [LruCache.get] 自带同步，开销可忽略。
     */
    fun cachedBitmap(path: String?, targetWidth: Int = 0): Bitmap? {
        val trimmed = path?.takeIf { it.isNotBlank() } ?: return null
        return images.get(imageCacheKey(trimmed, targetWidth))
    }

    /**
     * 图片按 URL 缓存：Emby 的海报 URL 里带 token，同一个条目的 URL 是稳定的，
     * 所以 URL 当 key 比自己拼 `sourceId:itemId` 更省事。
     */
    /**
     * 取图片位图。[targetWidth] 是显示宽度（像素）：会按它做 2 的幂降采样，
     * 别为了 104dp 的海报解码一张 2000px 的原图——内存、GC、纹理上传都吃不消。
     * 传 0 表示不降采样（播放页的剧照这类单张大图）。
     *
     * 缓存键带上目标宽度：同一张图在 hero（大）和卡片（小）各留一份，
     * 避免小图被大图挤掉。
     */
    suspend fun bitmap(path: String?, targetWidth: Int = 0, cacheNamespace: String = ""): Bitmap? {
        val trimmed = path?.takeIf { it.isNotBlank() } ?: return null
        val key = imageCacheKey(trimmed, targetWidth).let {
            if (cacheNamespace.isEmpty()) it else "$cacheNamespace|$it"
        }
        images.get(key)?.let { return it }
        return imageLock.withLock {
            images.get(key)?.let { return@withLock it }
            withContext(Dispatchers.IO) {
                runCatching {
                    val src = resolveImage(trimmed) ?: return@runCatching null
                    val bytes = fetch(src) ?: return@runCatching null
                    decodeSampled(bytes, targetWidth)?.also { images.put(key, it) }
                }.getOrNull()
            }
        }
    }

    /** 先读尺寸算 `inSampleSize`，再真正解码；目标宽度为 0 时按原图解码。 */
    private fun decodeSampled(bytes: ByteArray, targetWidth: Int): Bitmap? {
        if (targetWidth <= 0) return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        // 读不出尺寸（坏图 / 不认识的格式）就别再解一遍原图了。
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = imageSampleSize(bounds.outWidth, targetWidth)
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun resolveImage(path: String): ImageSource? {
        val h = hubHandle ?: return null
        return runCatching { h.imageSource(path) }.getOrNull()
    }

    private fun fetch(src: ImageSource): ByteArray? {
        // 本地源给的是 file://，Emby / FnOS 给的是带鉴权头的 http(s)。
        if (src.url.startsWith("file:")) {
            return runCatching { File(URI(src.url)).readBytes() }.getOrNull()
        }
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(src.url)
            // 源设了代理就整条图片请求都走它；拿不到合法代理时和核心一样退回直连。
            val proxy = proxyFor(src.proxy)
            val opened = if (proxy == null) url.openConnection() else url.openConnection(proxy)
            conn = (opened as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 12_000
                instanceFollowRedirects = true
                src.headers.forEach { addRequestProperty(it.name, it.value) }
            }
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.use { it.readBytes() }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun clearImages() {
        images.evictAll()
        configs.forEach { invalidateLibraryCovers(it.id) }
    }

    /**
     * 源的代理地址 → [Proxy]。
     *
     * 规则和核心的 `normalize_proxy` 一致：允许只写 `127.0.0.1:7890`（补成
     * `http://`），支持 http / https / socks5；解析不出来就返回 null，直连。
     * `http-proxy` 管不到核心 / mpv，这里只负责 App 自己拉的图片。
     */
    private fun proxyFor(raw: String): Proxy? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        val uri = runCatching {
            URI(if (value.contains("://")) value else "http://$value")
        }.getOrNull() ?: return null
        val host = uri.host ?: return null
        val scheme = uri.scheme.orEmpty().lowercase()
        val port = when {
            uri.port > 0 -> uri.port
            scheme == "https" -> 443
            scheme.startsWith("socks") -> 1080
            else -> 80
        }
        val type = if (scheme.startsWith("socks")) Proxy.Type.SOCKS else Proxy.Type.HTTP
        return runCatching { Proxy(type, InetSocketAddress(host, port)) }.getOrNull()
    }
}

/**
 * 进程里唯一那个 [DvRepository]。
 *
 * 播放页是另一个 Activity，但剧照还是要走这里的位图缓存（`imageSource` 的鉴权
 * 只有核心知道怎么拼）；由 [com.dvplayer.ui.phone.PhoneApp] 在启动时填进来。
 */
object DvRepoHolder {
    @Volatile
    var repo: DvRepository? = null
}

/**
 * 目标显示宽度 → `BitmapFactory.Options.inSampleSize`（2 的幂）。
 *
 * 保证结果是「解码宽度仍 ≥ 目标宽度」的最小采样：1000 px 的图给 166 px 的卡
 * 返回 4（250 px），给 720 px 的 hero 返回 1。宽度无效时退回 1（不采样）。
 */
internal fun imageSampleSize(sourceWidth: Int, targetWidth: Int): Int {
    if (sourceWidth <= 0 || targetWidth <= 0) return 1
    var sample = 1
    while (sourceWidth / (sample * 2) >= targetWidth) sample *= 2
    return sample
}

/** 图片缓存键：目标宽度不同要分开存，hero 的大图和卡片的小图互不挤占。 */
internal fun imageCacheKey(path: String, targetWidth: Int): String =
    if (targetWidth > 0) "$path@$targetWidth" else path

/**
 * 是否本地目录源。口径与核心 `sources::create` 一致：kind 为 `local` / `folder`。
 *
 * 只有本地源的「已看」是核心按进度（≥95%）现推的，播放完成事件才需要在
 * 客户端计数触发首页重拉；服务端源的已看状态由服务器说了算。
 */
internal fun isLocalSourceKind(kind: String?): Boolean {
    val normalized = kind?.trim()?.lowercase()
    return normalized == "local" || normalized == "folder"
}

/**
 * 源显示名的占位判断。
 *
 * 口径必须和核心的 `is_placeholder_name` 一致，否则「核心已经换上服务器真名，
 * 界面却认为用户取过名而丢弃」——表现为清空名称后拿不回真名。
 */
internal object SourceNames {

    /** 旧表单预填过的默认名：不是用户取的名字。 */
    private val defaultNames = setOf("服务器", "飞牛影视", "本地文件", "本地文件夹")

    fun isPlaceholder(name: String, kind: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return true
        if (trimmed in defaultNames) return true
        return when (kind.lowercase()) {
            "emby" -> trimmed.equals("Emby", ignoreCase = true)
            "jellyfin" -> trimmed.equals("Jellyfin", ignoreCase = true)
            "plex" -> trimmed.equals("Plex", ignoreCase = true)
            else -> false
        }
    }
}
