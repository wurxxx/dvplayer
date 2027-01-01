package com.dvplayer.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import com.dvplayer.core.CoreException
import com.dvplayer.core.CustomSourceApi
import com.dvplayer.core.DvCore
import com.dvplayer.core.DvUserAgent
import com.dvplayer.core.FilterDefinition
import com.dvplayer.core.Genre
import com.dvplayer.core.HomeFeed
import com.dvplayer.core.ImageSource
import com.dvplayer.core.ItemSource
import com.dvplayer.core.DiscoveryResult
import com.dvplayer.core.ListQuery
import com.dvplayer.core.LiveProgramme
import com.dvplayer.core.MediaBundle
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaHub
import com.dvplayer.core.MediaInfo
import com.dvplayer.core.MediaItem
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.Native
import com.dvplayer.core.Page
import com.dvplayer.core.Person
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.PlaySource
import com.dvplayer.core.SearchResult
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import com.dvplayer.core.SourceCounts
import com.dvplayer.core.config.SourceStore
import com.dvplayer.core.privacy.PrivacySourceRecord
import com.dvplayer.data.privacy.NormalDiscoverPlan
import com.dvplayer.data.privacy.PrivacyLoadResult
import com.dvplayer.data.privacy.PrivacyRules
import com.dvplayer.data.privacy.PrivacySourceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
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
 *
 * 类与取数方法（[search] / [records] / [favorites] / [bitmap] / [libraryOf] /
 * [items] / [detail] / [itemSources] / [people] / [personWorks] /
 * [setFavorite] / [setWatched] / [reconnect] / [reconnectOnce] / [silentRefresh]）
 * 标 `open`：UI 模块的 Robolectric 测试用测试侧子类替换这些取数口（核心 JNI
 * 在 JVM 上不可用），可见性之外零行为变化；[hubOpener] 是同一口径的 hub
 * 打开注入口。连接状态 [connecting] / [reconnecting] 的 setter
 * 开为 `protected` 是同一注入口径：JVM 上 connect / reconnect 绑核心 hub
 * 跑不起来，测试替身要能直接模拟它们的起止（TV 首页 feed 的重拉接线
 * 盯这两个状态决定重连结束后再拉一轮）。
 */
open class DvRepository(
    context: Context,
    privacyStore: PrivacySourceStore? = null,
) {

    private val appContext = context.applicationContext
    private val store = SourceStore(appContext)

    /** 设备本地独立隐私记录存储（`dv_private_sources`），不随源配置同步。 */
    val privacyStore: PrivacySourceStore = privacyStore ?: PrivacySourceStore(appContext)
    internal val androidContext: Context get() = appContext
    val libraryCollagePrefs = LibraryCollagePrefs(appContext)
    val scrapePrefs = ScrapePrefs(appContext)
    val searchScopePrefs = SearchScopePrefs(appContext)

    /** 多版本默认选择偏好（设备本地，不同步）。 */
    val versionPrefs = VersionPrefsStore(File(appContext.filesDir, "version-prefs.json"))
    private val versionCache = VersionCache()

    /** 媒体库本地或远端同步变更的刷新信号；网盘首页 / 目录 / 库墙据此重拉。 */
    var catalogRevision by mutableStateOf(0)
        private set

    fun notifyCatalogChanged() {
        catalogRevision++
    }

    /** 远端的观看记录 / 进度应用后通知首页与继续观看重拉。 */
    fun notifyWatchChanged() {
        watchedRevision++
    }

    /**
     * 网盘自建媒体库数据层。写操作完成后触发本机已配置的 WebDAV 自动同步
     * （写入同一份 `dv_sync` follow-up 标记 + UI 注入的即时回调），不另建同步。
     */
    val catalog: CloudCatalogRepository by lazy {
        CloudCatalogRepository(
            context = appContext,
            configs = { configs },
            scrapePrefs = scrapePrefs,
            onLocalChange = { notifyLocalCatalogChange() },
            privateIds = { effectivePrivateIds() },
        )
    }

    /** UI 层（PhoneApp）注入：目录发生本地变更后唤醒现有自动同步。 */
    var onCatalogLocalChange: (() -> Unit)? = null

    /** 网盘媒体库 / 刮削偏好发生本地变更：刷新界面并安排一次自动同步。 */
    fun notifyLocalCatalogChange() {
        notifyCatalogChanged()
        appContext.getSharedPreferences("dv_sync", Context.MODE_PRIVATE)
            .edit()
            .putLong("follow_up_at_ms", System.currentTimeMillis())
            .apply()
        onCatalogLocalChange?.invoke()
    }

    /** 源首页首屏磁盘快照（cache-first 先显 + 后台刷新）；见 [SourceHomeStore]。 */
    val homeStore: SourceHomeStore by lazy { SourceHomeStore.forContext(appContext) }

    /**
     * 下载落盘目录：应用私有的外部 files 目录下的 `downloads`（共享存储上、
     * 无需任何存储权限、卸载随删）。外部卷不可用时退回内部 filesDir。
     * 这个目录被自动管理成一个本地源（[DOWNLOADS_SOURCE_ID]），下载完成
     * 的文件重扫入库后即可播，见 [registerDownloadedFile]。
     */
    val downloadsDir: File by lazy {
        val base = appContext.getExternalFilesDir(null) ?: appContext.filesDir
        File(base, "downloads").apply { mkdirs() }
    }

    companion object {
        /** 下载目录自动管理的本地源 id（用户源 id 形如 `s-xxxxxxxx`，不会相撞）。 */
        const val DOWNLOADS_SOURCE_ID = "downloads"

        /** 下载源在源列表里显示的名字。 */
        const val DOWNLOADS_SOURCE_NAME = "下载"
    }

    /**
     * 下载完成的文件登记进本地源库：下载目录以固定 id 的本地源接入，
     * 每完成一个文件就重连该源触发重扫（核心的目录签名变了才重扫），
     * 新文件随之进库可播。
     *
     * 源配置等第一个文件落地才创建——空目录建连会被核心判失败（「没有认出
     * 的视频文件」），先建源只会在源列表里留一张坏卡。返回入库是否成功；
     * 文件本身已落盘，失败时调用方可以只重试入库这一步。
     */
    suspend fun registerDownloadedFile(file: File): Boolean {
        val dir = file.parentFile ?: return false
        val existing = configs.firstOrNull { it.id == DOWNLOADS_SOURCE_ID }
        if (existing == null) {
            store.upsert(
                SourceConfig(
                    id = DOWNLOADS_SOURCE_ID,
                    name = DOWNLOADS_SOURCE_NAME,
                    kind = "local",
                    base = dir.absolutePath,
                    dataDir = appContext.filesDir.absolutePath,
                )
            )
            configs = store.load()
        }
        // 重连 = 重新建连该源：本地源重连即重扫目录（签名变化才真扫），
        // 顺带把库列表刷进 [libraries]。
        reconnect(DOWNLOADS_SOURCE_ID)
        val ok = connections[DOWNLOADS_SOURCE_ID]?.ok == true
        notifyCatalogChanged()
        return ok
    }

    /**
     * 进程级后台任务：early refresh 的库列表预取、图片预取。
     * 都是 fire-and-forget 的状态回写，不跟任何页面生命周期绑定；
     * [SupervisorJob] 保证单个任务失败不连坐其它任务。
     */
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** early refresh 的库列表预取是否有一轮在跑（同一时刻只跑一轮）。 */
    private val earlyLibrariesBusy = AtomicBoolean(false)

    /** 预取在跑时又有新源连上：跑完这轮再补一轮最新连接状态。 */
    @Volatile
    private var earlyLibrariesAgain = false

    /** 配置里有哪些源（含连不上的）。 */
    var configs by mutableStateOf<List<SourceConfig>>(emptyList())
        private set

    /** 每个源的连接结果；key 是 sourceId。 */
    val connections = mutableStateMapOf<String, SourceConnection>()

    /**
     * 图片路径依赖的核心源是否已挂载。首页可能先于登录完成渲染，图片任务若
     * 在核心返回「没有这个媒体源」后不再重试，整页海报会一直停在占位图；
     * composables 读取本方法（进而读取 [connections]）把连接状态纳入任务键。
     */
    fun imagePathReady(path: String): Boolean {
        val trimmed = path.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.startsWith("file://") ||
            trimmed.startsWith("http://") || trimmed.startsWith("https://") ||
            trimmed.startsWith("content://") || trimmed.startsWith("data:") ||
            trimmed.startsWith("syncobj:") || trimmed.contains(":syncobj:")) {
            return true
        }
        val colon = trimmed.indexOf(':')
        if (colon <= 0) return true
        val sourceId = trimmed.substring(0, colon)
        val connection = connections[sourceId] ?: return false
        return connection.ok || connection.offlineIndex
    }

    /** 连上的源返回的库（按 sourceId 分组前）。setter 开 `protected` 供测试替身注入。 */
    var libraries by mutableStateOf<List<MediaLibrary>>(emptyList())
        protected set

    /**
     * 媒体库列表读取失败的源及原因（sourceId → 错误文本）。
     *
     * 登录成功（源显示已连接）但库列表请求被服务端拒绝时（如 Emby `/Views`
     * 返回 403），整表 [libraries] 会跳过失败源，别的源成功时错误被丢弃；
     * 这里单独留一份原因，界面据此解释「已连接却没内容」，不再静默落成空态。
     * 重新拉取成功（该源有库返回）后清掉对应条目。setter 开 `protected` 供测试
     * 替身注入（口径同 [connecting]）。
     */
    var libraryErrors by mutableStateOf<Map<String, String>>(emptyMap())
        protected set

    /**
     * 用核心带失败清单的口径刷新 [libraries] 与 [libraryErrors]。
     * 旧核心没有 `librariesDetailed`（UnsatisfiedLinkError）时退回原整表口径。
     */
    private fun applyLibraries(h: MediaHub) {
        val detailed = runCatching { h.librariesDetailed() }.getOrNull()
        if (detailed != null) {
            libraries = detailed.libraries
            libraryErrors = detailed.errors.associate { it.sourceId to it.error }
        } else {
            libraries = runCatching { h.libraries() }.getOrDefault(emptyList())
        }
    }

    /**
     * 重新拉一轮媒体库列表与各源失败原因（首页错误态「重试」走这里，不重新
     * 登录）；服务端恢复后不用重启应用。`open` 供测试替身注入恢复时序。
     */
    open suspend fun refreshLibraries() {
        val h = ensureHub() ?: return
        withContext(Dispatchers.IO) { applyLibraries(h) }
    }

    /** 整表连接进行中（[connect] 的起止）；setter 开 `protected` 供测试替身模拟。 */
    var connecting by mutableStateOf(false)
        protected set

    /** 正在单独重连的源；卡片据此显示「重连中」。setter 同 [connecting] 开 `protected`。 */
    var reconnecting by mutableStateOf<Set<String>>(emptySet())
        protected set

    /**
     * 一轮静默健康检查是否正在跑（[silentRefresh] 的起止，不含被门跳过的
     * 情况）。与 [reconnecting] 分工：这个不驱动卡片「连接中」相，只让
     * 依赖连接结果的取数（源列表的 records 重拉）在轮中让路。
     */
    var silentlyRefreshing by mutableStateOf(false)
        private set

    /**
     * 静默健康检查每落定一轮（无论成败，不含被门跳过的触发）+1。
     *
     * 源列表的 records 重拉盯这个修订号而不是 [silentlyRefreshing]：
     * 旗标可能在「组合没被推进的窗口」里升起又回落（快轮次），重组读到的
     * 键值与轮前相同、取数 effect 不会重跑，这一轮的重拉就丢了；修订号
     * 单调递增，落定必触发一次重跑。
     */
    var silentRevision by mutableIntStateOf(0)
        private set

    /**
     * 「已看状态变化」事件次数（每成功一次 +1）：[setWatched] 标记成功，
     * 以及本地库播放完成——进度保存首次跨过 95% 阈值（见 [notePlaybackFinished]）。
     *
     * 源首页记录首屏加载时的值，从详情 / 播放返回发现变了就重拉首屏，
     * 让「已看」角标跟着更新。
     * 失败不计数：详情页按钮会回滚、核心没落盘，首页也不该刷。
     */
    var watchedRevision by mutableIntStateOf(0)
        private set

    /** 本地源「播放完成」的翻转去重计数，见 [notePlaybackFinished]。 */
    private val finishCounter = PlaybackFinishCounter()

    /**
     * 源配置集合的修订号：[addSource] / [removeSource] 各 +1。
     *
     * TV 首页 / 发现的聚合 feed 只在启动时拉一次，源加了删了之后靠这个
     * 修订号决定要不要重拉（手机侧页面各自盯着 configs，用不上它）。
     */
    var sourcesRevision by mutableIntStateOf(0)
        private set


    /**
     * 可观察的不可变隐私记录快照（key = 源 id）。只有持久化写入成功后才替换；
     * 同步驱动 `privacyRevision` 与 `sourcesRevision` 让源列表 / TV 首页自动刷新。
     */
    var privacyRecords by mutableStateOf<Map<String, PrivacySourceRecord>>(emptyMap())
        private set

    /** [privacyRecords] 的别名视图，读取同样被 Compose 快照跟踪。 */
    val privacyState: Map<String, PrivacySourceRecord> get() = privacyRecords

    /** 隐私记录每次成功写入/重新加载后递增的单调修订号。 */
    var privacyRevision by mutableIntStateOf(0)
        private set

    /** 隐私存储最近一次读取是否健康；冷启动读取失败时为 false 并对常规列表保守隐藏全部源。 */
    var privacyStoreHealthy by mutableStateOf(true)
        private set

    /**
     * 纯内存的本进程已解锁隐私源 id（绝不落盘）。含义仅用于主 hub 全量重建时重挂路由，
     * 不代表免密：选中时是否弹密码框永远看最新存储记录。
     */
    var unlockedPrivateIds by mutableStateOf<Set<String>>(emptySet())
        private set

    private val privateMountLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    init {
        reloadPrivacyRecords()
    }

    /**
     * 重新从 [privacyStore] 加载隐私记录：成功则原子替换内存快照并复位 [privacyStoreHealthy]；
     * 底层读取失败置 [privacyStoreHealthy] = false、保留上一份已确认内存快照、绝不写回存储。
     */
    open fun reloadPrivacyRecords(): Boolean {
        return when (val result = privacyStore.loadAll()) {
            is PrivacyLoadResult.Loaded -> {
                privacyRecords = result.records.toMap()
                privacyStoreHealthy = true
                privacyRevision++
                sourcesRevision++
                true
            }
            PrivacyLoadResult.Failed -> {
                privacyStoreHealthy = false
                false
            }
        }
    }

    /** 常规面对应的隐私源集合：存储不健康时保守视为全部已配置源。 */
    internal fun effectivePrivateIds(): Set<String> {
        if (!privacyStoreHealthy) return configs.map { it.id }.toSet()
        val customIds = configs.filter { !PrivacyRules.supportsPrivacyKind(it.kind) }.mapTo(HashSet()) { it.id }
        return privacyRecords.keys - customIds
    }

    /** 常规列表、切换器、计数、表单编辑只读的源配置（剔除隐私源；存储故障时为空）。 */
    val normalConfigs: List<SourceConfig>
        get() = PrivacyRules.normalConfigs(configs, effectivePrivateIds())

    /** 长按隐藏列表用的存活隐藏源：隐私键 ∩ 当前配置，按配置顺序，排除孤儿键与自定义源。 */
    val liveHiddenConfigs: List<SourceConfig>
        get() = if (!privacyStoreHealthy) emptyList()
        else PrivacyRules.liveHiddenConfigs(configs, privacyRecords.keys)

    /** 常规面是否把某源视为隐私隐藏：存储不健康期间对所有源返回 true。 */
    open fun isPrivateSource(id: String): Boolean {
        if (!privacyStoreHealthy) return true
        val kind = configs.firstOrNull { it.id == id }?.kind
        if (kind != null && !PrivacyRules.supportsPrivacyKind(kind)) return false
        return id in privacyRecords
    }

    /** 每次选择/提交时读取存储中的最新单条记录，不依赖打开弹窗时的内存快照。 */
    open fun latestPrivacyRecord(sourceId: String): PrivacySourceRecord? = privacyStore.get(sourceId)

    /** 后台线程校验隐私密码；每次重读最新存储记录，记录缺失/损坏或密码错误均返回 false。 */
    open suspend fun verifyPrivatePassword(sourceId: String, password: String): Boolean =
        withContext(Dispatchers.Default) {
            val record = privacyStore.get(sourceId) ?: return@withContext false
            record.verify(password)
        }

    /**
     * 表单“开启隐私服务器”的事务保存：
     * 1. 先算盐哈希（后台线程）并 `.commit()` 写隐私记录，失败则完全不碰源配置；
     * 2. 再保存源配置（[addSource]）；若抛异常立即回滚隐私记录到写前值并刷新内存状态；
     * 3. 若源已在主 hub 挂载（或离线可用），把 id 加入内存 [unlockedPrivateIds] 保证全量重建不断路由，
     *    不发额外重连、不触发全量 hub 重建。
     *
     * [privacyPassword] 为本次设置的隐私密码（空字符串 = 免密直进，不套用登录密码语义）。
     * 自定义脚本源（`kind == "custom"`）直接拒绝。
     */
    open suspend fun savePrivateSource(config: SourceConfig, privacyPassword: String): Result<Unit> {
        if (!PrivacyRules.supportsPrivacyKind(config.kind)) {
            return Result.failure(IllegalArgumentException("自定义脚本源不支持隐私服务器"))
        }
        if (privacyPassword.length > PrivacySourceRecord.MAX_PASSWORD_LENGTH) {
            return Result.failure(IllegalArgumentException("隐私密码超过长度上限"))
        }
        val record = withContext(Dispatchers.Default) {
            if (privacyPassword.isEmpty()) PrivacySourceRecord.passwordless()
            else PrivacySourceRecord.passwordProtected(privacyPassword)
        }
        val previousRecord = runCatching { privacyStore.get(config.id) }.getOrNull()
        return withContext(Dispatchers.IO) {
            fun rollback(error: Throwable): Result<Unit> {
                runCatching {
                    privacyStore.restore(mapOf(config.id to previousRecord))
                }
                configs = runCatching { store.load() }.getOrDefault(configs)
                reloadPrivacyRecords()
                return Result.failure(error)
            }
            if (!privacyStore.save(config.id, record)) {
                return@withContext Result.failure(IllegalStateException("隐私设置写入失败"))
            }
            try {
                if (!savePrivateSourceConfig(config)) {
                    return@withContext rollback(IllegalStateException("源配置写入失败"))
                }
                val mounted = sourceUsable(connections[config.id])
                if (mounted) unlockedPrivateIds = unlockedPrivateIds + config.id
                reloadPrivacyRecords()
                Result.success(Unit)
            } catch (error: Exception) {
                rollback(error)
            }
        }
    }

    /**
     * `savePrivateSource` 的源配置写入步骤：默认委托 [addSource]（内部走同步
     * commit 的 [SourceStore.upsertSync]，失败抛错），保留子类覆写 `addSource`
     * 的既有测试注入口；返回 false 表示写入未成功。
     */
    internal open fun savePrivateSourceConfig(config: SourceConfig): Boolean {
        addSource(config)
        return true
    }

    /**
     * 隐私管理弹层里编辑隐藏源的配置：只更新源配置，不触碰隐私记录（原密码 / 免密状态原样保留）。
     *
     * 写盘失败时回滚到写前配置并返回失败；未解锁的隐私源保持不挂载，
     * 已解锁挂载的源重连一次让新配置生效（不触发全量 hub 重建）。
     */
    open suspend fun updatePrivateSourceConfig(config: SourceConfig): Result<Unit> {
        if (!PrivacyRules.supportsPrivacyKind(config.kind)) {
            return Result.failure(IllegalArgumentException("自定义脚本源不支持隐私服务器"))
        }
        val previous = configs.firstOrNull { it.id == config.id }
            ?: return Result.failure(IllegalArgumentException("源不存在"))
        return withContext(Dispatchers.IO) {
            try {
                if (!persistSourceSync(config)) {
                    return@withContext Result.failure(IllegalStateException("源配置写入失败"))
                }
            } catch (error: Exception) {
                runCatching { store.upsertSync(previous) }
                configs = runCatching { store.load() }.getOrDefault(configs)
                return@withContext Result.failure(error)
            }
            if (config.id in unlockedPrivateIds) {
                reconnect(config.id)
            }
            Result.success(Unit)
        }
    }

    /** 管理面板改密码：仅允许非空且 ≤256 字符的新密码，源保持隐藏，不动主 hub 与源配置。 */
    open suspend fun updatePrivatePassword(sourceId: String, newPassword: String): Boolean {
        if (newPassword.isEmpty() || newPassword.length > PrivacySourceRecord.MAX_PASSWORD_LENGTH) return false
        if (privacyStore.get(sourceId) == null) return false
        val record = withContext(Dispatchers.Default) { PrivacySourceRecord.passwordProtected(newPassword) }
        return withContext(Dispatchers.IO) {
            if (!privacyStore.save(sourceId, record)) false else reloadPrivacyRecords()
        }
    }

    /** 管理面板清除隐私密码：写显式免密记录，源保持隐藏，下次选中免密直进。 */
    open suspend fun clearPrivatePassword(sourceId: String): Boolean {
        if (privacyStore.get(sourceId) == null) return false
        return withContext(Dispatchers.IO) {
            if (!privacyStore.save(sourceId, PrivacySourceRecord.passwordless())) false else reloadPrivacyRecords()
        }
    }

    /**
     * 管理面板取消隐藏：先删除隐私记录并立即更新可观察普通列表（不调全量重连、不置 hubDirty），
     * 再把该源增量挂载进当前主 hub（若已在内存解锁挂载则复用会话）。返回隐私记录是否删除成功。
     */
    open suspend fun unhidePrivateSource(sourceId: String): Boolean {
        val config = configs.firstOrNull { it.id == sourceId }
            ?: withContext(Dispatchers.IO) { runCatching { store.load() }.getOrDefault(emptyList()) }.firstOrNull { it.id == sourceId }
        val removed = withContext(Dispatchers.IO) { privacyStore.remove(sourceId) }
        if (!removed) return false
        unlockedPrivateIds = unlockedPrivateIds - sourceId
        reloadPrivacyRecords()
        if (config != null && PrivacyRules.supportsPrivacyKind(config.kind)) {
            mountPrivateConfig(config, trackUnlocked = false)
        }
        return true
    }

    /**
     * 验证通过后（或免密直进）把隐藏源增量挂载进主 hub 并返回连接结果（[SourceConnection]）。
     * 返回值为 `null` 表示主 hub 不可用；`ok == true`（或 `offlineIndex == true` 且有可用库）表示可进入，
     * 否则调用方留在隐藏列表用 [SourceConnection.error] 展示连接失败。
     *
     * 按源 id 用协程互斥锁单飞：并发重复调用在锁内串行后复用首次挂载结果，不重复网络登录。
     */
    open suspend fun unlockPrivateSource(config: SourceConfig): SourceConnection? {
        val mutex = privateMountLocks.getOrPut(config.id) { Mutex() }
        return mutex.withLock {
            mountPrivateConfig(config, trackUnlocked = true)
        }
    }

    private suspend fun mountPrivateConfig(config: SourceConfig, trackUnlocked: Boolean): SourceConnection? {
        val existing = connections[config.id]
        if (trackUnlocked && config.id in unlockedPrivateIds && existing != null && existing.ok) {
            return existing
        }
        val pair = withContext(Dispatchers.IO) { addPreparedToHub(config) } ?: return null
        val (conn, newLibs) = pair
        connections[config.id] = conn
        val merged = LinkedHashMap<String, MediaLibrary>()
        libraries.forEach { merged[it.id] = it }
        newLibs.forEach { merged[it.id] = it }
        libraries = merged.values.toList()
        if (trackUnlocked && sourceUsable(conn)) {
            unlockedPrivateIds = unlockedPrivateIds + config.id
        } else if (!trackUnlocked) {
            unlockedPrivateIds = unlockedPrivateIds - config.id
        }
        return conn
    }

    /**
     * 共用连接准备：补齐默认 `dataDir`，并从 [configs] 带入已注入内存的云凭据。
     * `connect()` 批量与增量解锁挂载共用同一补齐规则。
     */
    internal open fun prepareConfigForHubAdd(config: SourceConfig): SourceConfig {
        val known = configs.firstOrNull { it.id == config.id }
        val withCred = if (config.credential.isBlank() && known != null) config.copy(credential = known.credential) else config
        return if (withCred.dataDir.isBlank()) {
            withCred.copy(dataDir = appContext.filesDir.absolutePath)
        } else {
            withCred
        }
    }

    /**
     * 把单个源通过 `h.addMany` 增量加入当前主 hub（返回该源连接结果与属于该源的库列表）。
     */
    internal open suspend fun addPreparedToHub(config: SourceConfig): Pair<SourceConnection, List<MediaLibrary>>? =
        withContext(Dispatchers.IO) {
            val h = ensureHub() ?: return@withContext null
            val padded = prepareConfigForHubAdd(config)
            val conn = runCatching { h.addMany(listOf(padded)).firstOrNull() }.fold(
                onSuccess = { it ?: SourceConnection(config.id, config.name, config.kind, ok = false, error = "未返回连接结果") },
                onFailure = { err -> SourceConnection(config.id, config.name, config.kind, ok = false, error = err.message ?: "连接失败") },
            )
            val sourceLibs = runCatching { h.libraries() }.getOrDefault(emptyList())
                .filter { it.sourceId == config.id }
            conn to sourceLibs
        }

    /** 常规搜索范围解析的便捷入口：configured / lastSourceId 回退只用非隐私源。 */
    open fun resolveNormalSearchScope(lastSourceId: String? = null): SearchScopePlan {
        val normal = normalConfigs
        return searchScopePrefs.resolve(
            sourceIds = normal.map { it.id }.toSet(),
            sourceNames = normal.associate { it.id to it.name },
            lastSourceId = lastSourceId ?: normal.firstOrNull()?.id,
            privateSourceIds = effectivePrivateIds(),
        )
    }

    /** 常规 `discover` 参数收敛便捷入口；UI 在 `plan.localEmpty` 为 true 时本地返回空页。 */
    open fun buildNormalDiscoverPlan(scope: SearchScopePlan): NormalDiscoverPlan {
        val mountedIds = connections.filterValues { sourceUsable(it) }.keys
        return PrivacyRules.buildNormalDiscoverPlan(
            scope = scope,
            privateIds = effectivePrivateIds(),
            mountedSourceIds = mountedIds,
            libraryOwners = libraries.associate { it.id to it.sourceId },
        )
    }

    /** 第一次连接流程走完（无论成功失败）。 */
    var ready by mutableStateOf(false)
        private set

    var lastError by mutableStateOf<String?>(null)
        private set

    /**
     * 主 hub 的打开动作。生产路径唯一（[MediaHub.open]）；JVM 测试侧覆写注入
     * 核心行为——[MediaHub] 是 JNI 终态类，JVM 上构造不出来，覆写返回 null
     * 即走「核心未加载」的降级路径。与 [reconnectOnce] 开 open 同一注入口径。
     */
    internal open val hubOpener: suspend () -> MediaHub? = {
        withContext(Dispatchers.IO) { MediaHub.open() }
    }

    /**
     * 主 hub 重建 / 挂载单飞协调器（见 [HubRebuildCoordinator]）。
     */
    private val hubCoordinator = HubRebuildCoordinator<MediaHub>(
        close = { it.close() },
        open = { hubOpener() },
    )

    /**
     * 图片缓存按**字节**计数（32 MB）。之前只写 maxSize、没重写 [LruCache.sizeOf]，
     * 默认每张图记 1 个「单位」——等于永远不淘汰，滑过的海报全留在内存里，
     * 原生堆一路涨到几百 MB，GC 和纹理上传把滚动拖卡。
     */
    private val images = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * 图片取图的全局锁：只护缓存索引（[imageInflight] 单飞表）的读写；
     * 下载 / 解码在锁外跑，由 [imageSlots] 限并发。之前所有缓存未命中都在
     * 这把锁里串行取图，首页 270+ 张图排队，整页排空以分钟计。
     */
    private val imageLock = Mutex()

    /**
     * 在途图片任务（单飞去重）：同一缓存键在途只取一次，并发请求共享同一份结果。
     * 读写都在 [imageLock] 内；任务结束自己按身份摘除（避免误删同键新任务）。
     */
    private val imageInflight = mutableMapOf<String, ImageFlight>()

    /**
     * 取图任务的作用域：在途任务不跟调用方（组合 / 页面）的取消同生共死，
     * 取消后结果照样落缓存，下次进页面直接命中。
     */
    private val imageFetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 图片取图的有界并发上限：同一时刻最多 [imageLoadConcurrency] 张在下载 / 解码。
     * 取 4 的依据：目标服务器一家在 Cloudflare 后（PiliPill / Emby）、一家是家用
     * NAS（fnOS），保守起步防打爆；图片是独立资源类别，壳层独立限流即可，
     * 不与核心的列表闸门（LIST_CONCURRENCY=2）耦合。
     */
    internal open val imageLoadConcurrency: Int = 4

    /** 并发闸门：[bitmap] 的在途任务取槽后执行。lazy 建，测试子类覆写上限才生效。 */
    private val imageSlots by lazy { Semaphore(imageLoadConcurrency) }

    /**
     * 详情页后台版本发现（item_sources / current_versions）的专用并发闸门。
     *
     * 这类调用会跨源搜索、翻页、逐个候选探测版本（单次可能几十秒），且核心 JNI
     * 一旦进原生栈，切页取消协程也打断不了它。不限流时多个旧扫描 / 重复调用会
     * 一起占满核心 queries 闸门（8 路），随后打开详情的主 detail 请求只能排队，
     * 界面表现就是「点进详情一片黑、等很久才出内容」。最多放 2 路，把槽位留给
     * 详情 / 媒体信息 / 起播这些主链路；等槽的协程可被取消，不会再多占原生资源。
     *
     * 开 `internal` 供数据层单测直接钉住并发上限与取消释放。
     */
    internal val versionQuerySlots = Semaphore(2)

    /** 单飞任务的结果通道；创建与摘除都在 [imageLock] 内。 */
    private class ImageFlight {
        val result = CompletableDeferred<Bitmap?>()
    }

    /**
     * 海报磁盘缓存目录（内存 LruCache 之下、网络下载之上的一级）。
     *
     * 对齐桌面端 PosterStore 的三级：内存 → 磁盘 → 下载。之前只有内存一级，
     * 每次冷启动全部海报重下重解码（低端机上解码还落回主线程帧里）；加磁盘
     * 层后第二次启动直接本地解码，不再走网络。
     *
     * 存**原始字节**而不是解码后的位图：缓存键带目标宽度，同一张图的不同宽度
     * 各存一份原始字节、各自按宽度降采样解码，小图不会顶掉大图。
     *
     * 放 cacheDir：系统存储紧张时可回收；[clearImages] 会连这里一起清。
     */
    private val posterDir: File by lazy {
        File(appContext.cacheDir, "posters").apply { mkdirs() }
    }

    /** 磁盘缓存字节上限：桌面端 PosterStore 是 512MB，手机存储小减半。 */
    private val posterCacheLimit = 256L * 1024 * 1024

    /**
     * 是否已经清理过磁盘缓存。CAS 保证只跑一次（磁盘索引维护，不在全局锁内）。
     */
    private val posterTrimmed = AtomicBoolean(false)
    private val coverRevisions = mutableStateMapOf<String, Int>()
    private val covers = object : LruCache<LibraryCoverKey, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: LibraryCoverKey, value: Bitmap): Int = value.byteCount
    }
    private val coverLock = Mutex()

    /**
     * 在途封面任务（单飞去重）：同一 [LibraryCoverKey] 只拼一次，多张库卡 /
     * 重组共享结果。读写都在 [coverLock] 内；拼贴取图本身在锁外跑，
     * 不再拿全局锁把不同库的封面串成一条队。
     */
    private val coverInflight = mutableMapOf<LibraryCoverKey, CompletableDeferred<Bitmap?>>()

    fun sourceContentRevision(sourceId: String): Int = coverRevisions[sourceId] ?: 0

    private fun invalidateLibraryCovers(sourceId: String) {
        coverRevisions[sourceId] = sourceContentRevision(sourceId) + 1
        covers.snapshot().keys.filter { it.sourceId == sourceId }.forEach(covers::remove)
    }

    fun saveLibraryCollage(sourceId: String, options: LibraryCollageOptions) {
        libraryCollagePrefs.save(sourceId, options)
        invalidateLibraryCovers(sourceId)
    }

    fun libraryCoverKey(
        library: MediaLibrary,
        posters: List<String>,
        backdrops: List<String>,
        /** 本机显示名（别名）；非空时烙进封面图，替代服务器原名。 */
        displayTitle: String? = null,
        /** 网盘媒体库素材由 catalog 提供，不依赖 MediaCore 的源连接状态。 */
        allowOffline: Boolean = false,
    ): LibraryCoverKey? {
        val options = libraryCollagePrefs[library.sourceId]
        if (!options.enabled) return null
        if (library.sourceId in reconnecting) return null
        if (!allowOffline && (connecting || connections[library.sourceId]?.ok != true)) return null
        if (configs.none { it.id == library.sourceId }) return null
        val style = options.style
        return LibraryCoverKey(
            sourceId = library.sourceId,
            libraryId = library.id,
            // 封面只烙库名：别名原样使用，否则用核心给的库名（核心不再拼「· 源名」）。
            title = displayTitle?.takeIf { it.isNotBlank() } ?: library.title,
            style = style,
            posters = collageArtPaths(posters, maxOf(1, style.posterCount)),
            backdrops = collageArtPaths(backdrops, maxOf(1, style.backdropCount)),
            revision = sourceContentRevision(library.sourceId),
            allowOffline = allowOffline,
        )
    }

    suspend fun libraryCover(key: LibraryCoverKey): Bitmap? {
        fun current(): Boolean = sourceContentRevision(key.sourceId) == key.revision &&
            (key.allowOffline || !connecting) && key.sourceId !in reconnecting &&
            libraryCollagePrefs[key.sourceId] == LibraryCollageOptions(true, key.style) &&
            configs.any { it.id == key.sourceId }

        if (!current()) return null
        covers.get(key)?.let { return it }
        val flight = coverLock.withLock {
            coverInflight[key] ?: CompletableDeferred<Bitmap?>().also { flight ->
                coverInflight[key] = flight
                // 与 bitmap 一样在独立 scope 里完成：leader 调用方被取消时任务继续跑，
                // 不会把取消当成成功的 null 广播给同键等待者，结果也照样落缓存。
                imageFetchScope.launch {
                    val result = try {
                        var composed: Bitmap? = null
                        if (current()) {
                            composed = covers.get(key) ?: LibraryCollage.compose(
                                this@DvRepository, key.posters, key.backdrops, key.title, key.style,
                            )
                            currentCoroutineContext().ensureActive()
                            if (composed != null) {
                                if (current()) covers.put(key, composed) else composed = null
                            }
                        }
                        composed
                    } catch (cancelled: CancellationException) {
                        flight.cancel(cancelled)
                        throw cancelled
                    } catch (_: Exception) {
                        // A failed image request must not poison the cache; the next visit/refresh retries.
                        null
                    } finally {
                        withContext(NonCancellable) {
                            coverLock.withLock {
                                if (coverInflight[key] === flight) coverInflight.remove(key)
                            }
                        }
                    }
                    flight.complete(result)
                }
            }
        }
        return flight.await()
    }

    // ---------------------------------------------------------------- 连接

    suspend fun connect() {
        val t0 = System.currentTimeMillis()
        val loaded = withContext(Dispatchers.IO) { store.load() }
        configs = loaded
        val cfgAt = System.currentTimeMillis()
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
            // 常规批量建连排除“隐私且未在本进程解锁”的源；已解锁隐私源保留重挂，避免打断打开的隐私库页。
            val mountConfigs = PrivacyRules.hubMountConfigs(loaded, effectivePrivateIds(), unlockedPrivateIds)
            val padded = mountConfigs.map { prepareConfigForHubAdd(it) }
            var results: List<SourceConnection> = emptyList()
            // connect() 自己用 addManyStream 挂全部源：若本次触发 hub 重建，重建挂载门
            // 由这次流式建连持有并只挂一次（不再由 ensureHub 先 addMany 一遍）。
            val hub = hubCoordinator.ensureAndMount { h ->
                results = withContext(Dispatchers.IO) {
                    // 流式建连：每个源的结果一回来就写进 [connections]，卡片逐条
                    // 点亮、逐条显示延迟，不等最慢的源超时才一起更新。最终状态与
                    // addMany 一致：全部结束后剪掉不在本轮里的旧条目、补占位。
                    val result = runCatching {
                        if (padded.isEmpty()) {
                            emptyList()
                        } else {
                            // 回调直接写 connections（SnapshotStateMap）：SnapshotStateMap 有全局锁
                            // 保护写入、快照态可跨线程写，要的正是回调线程逐条点亮的效果。
                            h.addManyStream(padded) { conn ->
                                connections[conn.id] = conn
                                Log.d(
                                    "DvSource",
                                    "source ${conn.name} (${conn.kind}) -> " +
                                        (if (conn.ok) "ok" else "fail") + " in ${conn.ms} ms" +
                                        (conn.error?.takeIf { it.isNotBlank() }?.let { ": $it" }
                                            ?: conn.latencyMs?.let { " · 延迟 ${it}ms" }
                                            ?: ""),
                                )
                                if (conn.ok) scheduleEarlyLibraries(h)
                            }
                        }
                    }
                    val list = result.getOrElse { err ->
                        lastError = err.message ?: err.toString()
                        emptyList()
                    }
                    val connAt = System.currentTimeMillis()
                    val live = padded.mapTo(HashSet()) { it.id }
                    val stale = connections.keys.filterNot { it in live }
                    stale.forEach { connections.remove(it) }
                    // 回调万一漏了某条（解码失败之类），这里按返回值兜底补齐。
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
                    val libAt = System.currentTimeMillis()
                    Log.d(
                        "DvSource",
                        "connect 耗时：配置 ${cfgAt - t0}ms · 建连 ${connAt - cfgAt}ms" +
                            " · 库 ${libAt - connAt}ms · 合计 ${libAt - t0}ms" +
                            (list.maxByOrNull { it.ms }?.let { " · 最慢 ${it.name}(${it.kind}) ${it.ms}ms" } ?: ""),
                    )
                    list
                }
            }
            if (hub == null) {
                lastError = "核心未加载"
                return
            }
            // 多线路源自动换过线路：把真正连上的那条记下来，下次启动先试它。
            adoptActiveLines(results, attemptedBase)
            // Emby / Jellyfin 登录后会把占位名换成服务器自己的名字，写回设置。
            adoptNames(results)
        } finally {
            connecting = false
            ready = true
            // 这里不作废拼贴缓存：库列表就绪不是内容变更，revision 0→1 换键会把
            // 先于它发出的首批拼贴请求整批作废重拉，还在磁盘缓存里留下一批
            // 零命中的旧键文件。内容真变（保存 / 删除源、切线、重连、拼贴设置
            // 变更）才走 [invalidateLibraryCovers]。
        }
    }

    /**
     * early refresh 的库列表预取：[connect] 的建连回调里每有一个源连上就调一次。
     *
     * 对齐桌面端 `scheduleEarlyRefresh` 的防抖语义：同一时刻只跑一轮，跑的过程中
     * 又有新源连上就记一个「再来一轮」标志，当前轮结束后用最新连接状态补一轮。
     * 核心是「谁先连完谁先挂」——建连期间调 [MediaHub.libraries] 只返回已挂上
     * 的源，慢源不会挡路；查询闸门 8 路、列表闸门 2 路，预取不会挤占首屏条目。
     *
     * 结果按 id 并集合并进 [libraries]：预取回来时整轮建连可能已经把全量库列表
     * 写进去了，只补缺的、不拿旧结果盖新的。
     */
    private fun scheduleEarlyLibraries(h: MediaHub) {
        if (!earlyLibrariesBusy.compareAndSet(false, true)) {
            earlyLibrariesAgain = true
            return
        }
        backgroundScope.launch {
            try {
                do {
                    earlyLibrariesAgain = false
                    val early = runCatching { h.libraries() }.getOrNull()
                    if (early != null) {
                        val current = libraries
                        val missing = early.filter { e -> current.none { it.id == e.id } }
                        if (missing.isNotEmpty()) libraries = current + missing
                    }
                } while (earlyLibrariesAgain)
            } finally {
                earlyLibrariesBusy.set(false)
            }
        }
    }

    /** 重新连单个源（失败卡片点一下重试；顶栏全量刷新经 [refreshAll] 走同一条）。 */
    open suspend fun reconnect(sourceId: String) {
        val cfg = configs.firstOrNull { it.id == sourceId } ?: return
        reconnecting = reconnecting + sourceId
        try {
            reconnectRound(cfg)
        } finally {
            reconnecting = reconnecting - sourceId
            invalidateLibraryCovers(sourceId)
        }
    }

    /**
     * 一轮重连的调度壳（手动 [reconnect] 与静默轮 [silentRefresh] 共用）：
     * 整轮带超时预算：建连要拿核心的写锁挂适配器，后台慢查询（统计 /
     * 列表）持读锁期间会把它 convoy 卡住。没有超时的话 busy 标记一直占着
     * ——顶栏刷新后整页状态点全灰、失败原因也被「连接中」挡掉。超时保留
     * 上一次连接状态、只解除 busy，下一轮重连再给真相。
     */
    private suspend fun reconnectRound(cfg: SourceConfig) {
        val attemptedBase = mapOf(cfg.id to cfg.base)
        val finished = withTimeoutOrNull(reconnectTimeoutMs) {
            reconnectOnce(cfg, attemptedBase)
        }
        if (finished == null) {
            Log.w(
                "DvSource",
                "重连 ${cfg.name} 超过 ${reconnectTimeoutMs}ms 未返回，保留上一次连接状态",
            )
        }
    }

    /** 一次全量刷新（顶栏「重新连接」）的结果：重连了几个源、其中几个可用。 */
    data class RefreshResult(val total: Int, val succeeded: Int)

    /**
     * 顶栏「重新连接」按钮：全部常规源各重连一轮（并发）。与单源重试同走
     * [reconnect]——占 [reconnecting]，卡片置「连接中」、按钮转圈；轮末按
     * [sourceUsable]（含网盘离线索引）统计成功数，UI 据此发汇总提示。
     */
    suspend fun refreshAll(): RefreshResult {
        val targets = normalConfigs
        if (targets.isEmpty()) return RefreshResult(0, 0)
        coroutineScope {
            targets.map { cfg -> async { reconnect(cfg.id) } }.awaitAll()
        }
        return RefreshResult(
            total = targets.size,
            succeeded = targets.count { sourceUsable(connections[it.id]) },
        )
    }

    /** 静默健康检查是否有一轮在跑（[silentRefresh] 单飞去重）。 */
    private val silentRefreshBusy = AtomicBoolean(false)

    /**
     * 静默健康检查（回前台 / 进源列表页触发）：每个常规源重连一轮，只回填
     * 连接结果。圆点是启动建连时的一次性快照，网络变好 / 变差后要能自动
     * 反映到指示上，不等用户手动点刷新。
     *
     * 与手动刷新的分工：不占 [reconnecting]——刷新按钮不转圈、卡片不置
     * 「连接中」，避免每次回前台整页闪灰；结果写回后圆点 / 延迟 / 计数
     * 自动更新到当前状态。跑的时候置 [silentlyRefreshing]（轮中让路信号），
     * 落定时 [silentRevision] +1（records 重拉的触发键）——同一次回前台
     * 只重拉一遍。手动轮（启动建连 / 单源重试）在跑时整轮跳过，不跟它抢；
     * 并发触发由单飞标志去重。开 `open` 供 UI 测试隔离本页自动触发、单测
     * 手动刷新路径（与取数口同一注入口径）。
     */
    open suspend fun silentRefresh() {
        if (connecting || reconnecting.isNotEmpty()) return
        if (!silentRefreshBusy.compareAndSet(false, true)) return
        silentlyRefreshing = true
        try {
            val targets = normalConfigs
            if (targets.isEmpty()) return
            // 静默轮是过路检查：核心打不开之类的失败只记日志，不向上抛——
            // 它不该弄翻触发它的页面。
            runCatching {
                coroutineScope {
                    targets.map { cfg -> async { reconnectRound(cfg) } }.awaitAll()
                }
            }.onFailure { err ->
                Log.w("DvSource", "静默健康检查未完成", err)
            }
        } finally {
            silentRefreshBusy.set(false)
            silentlyRefreshing = false
            // 落定必计一次修订（见 [silentRevision]）：records 重拉靠它触发，
            // 不能依赖旗标的升起 / 回落被组合观察到。
            silentRevision++
        }
    }

    /** 单轮重连的超时预算（见 [reconnect]）：慢源给够，又保证卡片状态终会落定。 */
    internal open val reconnectTimeoutMs: Long = 30_000

    /**
     * 一轮重连的实体：建连 + 回填结果 + 线路写回。
     *
     * 从 [reconnect] 拆出来是为了让超时套在整轮上；JVM 测试侧覆写它模拟慢源
     * （核心 JNI 在 JVM 上不可用，与 [reconnect] 开 `open` 同一注入口径）。
     * 开 public 供 UI 模块测试覆写：源列表刷新反馈的状态机要走真实
     * [reconnect] 路径（busy 集合、超时预算都算真话），只有这一层换假。
     */
    open suspend fun reconnectOnce(
        cfg: SourceConfig,
        attemptedBase: Map<String, String>,
    ): Boolean {
        val h = ensureHub() ?: return false
        val padded = cfg.copy(dataDir = cfg.dataDir.ifBlank { appContext.filesDir.absolutePath })
        // 建连是阻塞 JNI：进了原生栈之后协程取消打断不了它，直接在协程里等
        // 会让 [reconnect] 的超时预算形同虚设（busy 一直占着）。丢到独立守护
        // 线程上跑、这里只挂可取消的等待：预算到点立刻取消、解除 busy；原生
        // 线程随核心自身的超时结束，迟到结果丢弃，下一轮重连再给真相。
        // 用 addMany 而不是 add：多线路源要拿回这次实际连上的线路（`base`），
        // 单条 add 只回 id / name / kind，没法把新线路写回设置。
        val conn = awaitBlockingOnDaemon(
            block = { h.addMany(listOf(padded)).firstOrNull() },
            threadName = "dv-reconnect",
        ).fold(
            onSuccess = {
                it ?: SourceConnection(
                    id = cfg.id,
                    name = cfg.name,
                    kind = cfg.kind,
                    ok = false,
                    error = "未返回连接结果",
                )
            },
            onFailure = { err ->
                // 界面只显示一句人话，原始错误留给 logcat 排查。
                Log.w("DvSource", "重连 ${cfg.name} 失败", err)
                SourceConnection(cfg.id, cfg.name, cfg.kind, ok = false, error = err.message)
            },
        )
        // 与启动建连同款的逐源日志：重连的成功 / 失败与耗时在 logcat 里可见
        // （此前重连全程无成功日志，排查只能盯着界面圆点猜）。
        Log.d(
            "DvSource",
            "重连 source ${conn.name} (${conn.kind}) -> " +
                (if (conn.ok) "ok" else "fail") + " in ${conn.ms} ms" +
                (conn.error?.takeIf { it.isNotBlank() }?.let { ": $it" }
                    ?: conn.latencyMs?.let { " · 延迟 ${it}ms" }
                    ?: ""),
        )
        withContext(Dispatchers.IO) {
            connections[cfg.id] = conn
            adoptNames(listOf(conn))
            applyLibraries(h)
        }
        // 自动换过线路就把新线路写回设置，下次启动优先试它。
        connections[cfg.id]?.let { adoptActiveLines(listOf(it), attemptedBase) }
        return true
    }

    /**
     * 核心回报了这次实际连上的线路时，把它写回 `base`（下次启动先试它）。
     *
     * [attemptedBase] 是这一轮开始时每个源的主线路。用户在这一轮里手动切过线的
     * 源不再写回，否则旧轮次的结果会把用户刚选的线路盖回去。
     *
     * 用户手动选定的线路（[SourceConfig.linePinned]）永远不写回：选中的那条
     * 连不上时核心会按候选顺序回退、用别的线路连上，但 `base` 留在用户的选择上
     * ——否则重开线路对话框时已选线路就丢了，看起来像「选择没生效」。
     *
     * 只在「HTTP 服务器源 + 新线路确实在候选里 + 与当前 base 不同」时落盘，
     * 本地目录、SMB / NFS / WebDAV 不参与多线路。
     *
     * 开 `internal` 供单测直接钉住写回 / 跳过规则。
     */
    internal fun adoptActiveLines(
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
            // 手动选定的线路不被自动换线盖回（见函数注释）。
            if (current.linePinned) continue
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

    private suspend fun ensureHub(): MediaHub? = hubCoordinator.ensure { hub ->
        withContext(Dispatchers.IO) {
            val toMount = PrivacyRules.hubMountConfigs(configs, effectivePrivateIds(), unlockedPrivateIds)
                .map { prepareConfigForHubAdd(it) }
            if (toMount.isNotEmpty()) {
                val results = runCatching { hub.addMany(toMount) }.getOrDefault(emptyList())
                results.forEach { connections[it.id] = it }
                val libs = runCatching { hub.libraries() }.getOrDefault(emptyList())
                if (libs.isNotEmpty()) libraries = libs
            }
        }
    }

    /**
     * 刷新库统计：优先走 hub 里该源已登录的实例（另起实例重登顶掉浏览在用的
     * token，见 [MediaHub.sourceCounts]）；hub 里没有这个源时核心内部就退回
     * 新建登录，hub 建不出来才退回 [DvCore.sourceCounts]。
     * 阻塞调用，界面在 IO 线程调。
     */
    suspend fun sourceCounts(
        config: SourceConfig,
        cacheDir: String,
        maxAgeMs: Long = 600_000,
    ): SourceCounts = withContext(Dispatchers.IO) {
        val hub = ensureHub()
        if (hub != null) {
            hub.sourceCounts(config, cacheDir, maxAgeMs)
        } else {
            DvCore.sourceCounts(config, cacheDir, maxAgeMs)
        }
    }

    // ---------------------------------------------------------------- 配置

    /**
     * 同步应用后整表替换；顺序按调用方给出的列表保留，不能按名称重排。
     * 源配置写盘成功后按“旧 configs ids - next ids”差集清理被删源的隐私记录；
     * 绝不按 configs 全量 retain，也绝不在同 id 覆盖编辑时清理隐私记录。
     */
    fun replaceSources(next: List<SourceConfig>) {
        val oldIds = configs.mapTo(HashSet()) { it.id }
        store.save(next)
        configs = store.load()
        val removedIds = oldIds - next.map { it.id }.toSet()
        if (removedIds.isNotEmpty() && privacyStore.remove(removedIds)) {
            unlockedPrivateIds = unlockedPrivateIds - removedIds
            reloadPrivacyRecords()
        }
    }

    open fun addSource(config: SourceConfig, coverOptions: LibraryCollageOptions? = null) {
        if (!persistSourceSync(config, coverOptions)) {
            error("源配置写入失败")
        }
    }

    /**
     * 同步落盘源配置（`.commit()` 返回真实成败）并刷新 `configs` / `sourcesRevision`。
     * 写盘失败返回 false 且不改内存状态；类型锁定与封面缓存刷新口径与 [addSource] 一致。
     */
    internal open fun persistSourceSync(
        config: SourceConfig,
        coverOptions: LibraryCollageOptions? = null,
    ): Boolean {
        // 编辑已有源时类型锁定：类型决定适配器与地址含义，界面之外的调用也不能改。
        val existing = configs.firstOrNull { it.id == config.id }
        val saved = if (existing != null && existing.kind != config.kind) {
            config.copy(kind = lockedSourceKind(existing, config.kind))
        } else {
            config
        }
        if (!store.upsertSync(saved)) return false
        if (coverOptions != null) libraryCollagePrefs.save(saved.id, coverOptions)
        invalidateLibraryCovers(saved.id)
        configs = store.load()
        sourcesRevision++
        return true
    }

    /**
     * 换一条当前线路：选中的放进 `base`，其余按原顺序留作备用，
     * 并标记为用户手动选定（[SourceConfig.linePinned]）。
     *
     * 只改设置，重连由调用方发起（页面要显示「正在切换线路…」）。返回 false
     * 表示这条线路不可切（不在候选里 / 和当前一样 / 不是 HTTP 源）。
     */
    fun switchLine(id: String, line: String): Boolean {
        val config = configs.firstOrNull { it.id == id } ?: return false
        if (!SourceAddress.supportsLines(config.kind)) return false
        if (line.trim() == config.base || line.trim() !in config.allLines) return false
        store.upsert(config.withActiveLine(line).copy(linePinned = true))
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

    /** 拖动结束后一次落盘整份顺序；含隐私源时等价于按可见槽位重排。 */
    fun reorderSources(ids: List<String>) {
        reorderVisibleSources(ids)
    }

    /**
     * 按可见源（非隐私）提交的拖拽顺序重排：隐私源保持原下标不动，可见顺序填回非隐私槽位。
     * [ids] 必须是当前非隐私源 id 的完整排列，否则忽略（防半份列表或未知 id 写坏顺序）。
     */
    open fun reorderVisibleSources(ids: List<String>) {
        val privateIds = effectivePrivateIds()
        val visibleIds = configs.filter { it.id !in privateIds }.map { it.id }.toSet()
        if (ids.size != visibleIds.size || ids.toSet() != visibleIds) return
        val merged = PrivacyRules.mergeVisibleOrder(configs, privateIds, ids)
        if (merged.map { it.id } == configs.map { it.id }) return
        store.saveInPlace(merged)
        configs = merged
        sourcesRevision++
    }

    /** 读网盘安全存储里的凭据（同步云盘源保留本机凭据 / 清理已删源用）。 */
    fun cloudCredential(id: String): String? = store.cloudCredential(id)

    fun removeCloudCredential(id: String) {
        store.removeCloudCredential(id)
    }

    /**
     * 删除自定义源：先清核心侧的实例 / 私有资产（asset 不再被引用时一并删除），
     * 再删除普通配置。阻塞 JNI 调用放 IO 线程。
     */
    suspend fun removeCustomSource(config: SourceConfig) {
        val dataDir = config.dataDir.ifBlank { appContext.filesDir.absolutePath }
        withContext(Dispatchers.IO) {
            runCatching { CustomSourceApi.removeInstance(dataDir, config.id, config.base) }
        }
        removeSource(config.id)
    }

    fun removeSource(id: String) {
        store.remove(id)
        if (privacyStore.remove(id)) {
            reloadPrivacyRecords()
        }
        unlockedPrivateIds = unlockedPrivateIds - id
        libraryCollagePrefs.remove(id)
        homeStore.remove(id)
        invalidateLibraryCovers(id)
        configs = store.load()
        connections.remove(id)
        libraries = libraries.filterNot { it.sourceId == id }
        libraryErrors = libraryErrors - id
        // MediaHub 没有「移除源」的接口，旧句柄里被删的源还会在 libraries() 里复活；
        // 标记一下，下次 ensureHub 丢掉句柄重建（删完紧接着 connect()）。
        hubCoordinator.markDirty()
        sourcesRevision++
    }

    open fun libraryOf(sourceId: String): List<MediaLibrary> =
        libraries.filter { it.sourceId == sourceId }

    /** 常规面连接健康计数只统计非隐私已连接源。 */
    fun connectedCount(): Int = connections.values.count { it.ok && !isPrivateSource(it.id) }

    // ---------------------------------------------------------------- 浏览

    open suspend fun items(
        libraryId: String,
        page: Int = 1,
        pageSize: Int = 60,
        query: ListQuery? = null,
    ): Page<MediaItem> = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.items(libraryId, page, pageSize, query)
    }

    /** 自定义源 v2 首页；能力缺失或源未连接时直接抛错，由调用方决定是否展示。 */
    open suspend fun customHome(sourceId: String): HomeFeed = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.customHome(sourceId)
    }

    open suspend fun customFilters(sourceId: String): List<FilterDefinition> = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.customFilters(sourceId)
    }

    /**
     * 按浏览范围与已选条件取动态筛选定义；能力缺失或请求失败时抛错，
     * 由调用方决定是否降级（分类页失败不阻断网格）。
     */
    open suspend fun customFiltersScoped(
        sourceId: String,
        scopeId: String = "",
        query: ListQuery? = null,
    ): List<FilterDefinition> = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.customFiltersScoped(sourceId, scopeId, query)
    }

    open suspend fun children(
        parentId: String,
        page: Int = 1,
        pageSize: Int = 60,
        query: ListQuery? = null,
    ): Page<MediaItem> = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.children(parentId, page, pageSize, query)
    }

    open suspend fun detail(itemId: String): MediaDetail = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.detail(itemId)
    }

    suspend fun genres(scopeId: String): List<Genre> = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        runCatching { h.genres(scopeId) }.getOrDefault(emptyList())
    }

    /** 直播频道节目单；按需调用，`refresh` 为 true 时强制刷新。 */
    open suspend fun liveProgrammes(
        channelId: String,
        refresh: Boolean = false,
    ): List<LiveProgramme> = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.liveProgrammes(channelId, refresh)
    }

    open suspend fun people(itemId: String): List<Person> = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: return@withContext emptyList()
        runCatching { h.people(itemId) }
            .onFailure { Log.w("DvRepo", "people($itemId) 失败：${it.message}") }
            .getOrDefault(emptyList())
    }

    /**
     * 某个演职人员参与过的作品（详情页演职人员跳转的落点，core `hub_person_works`）。
     * 与 [people] 同一条 hub 管线：person id 由 [people] 加过源前缀，直接回传即可
     * 路由；hub 没加载或源不支持时回空列表，调用方不渲染作品列表。
     */
    open suspend fun personWorks(personId: String): List<MediaItem> = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: return@withContext emptyList()
        runCatching { h.personWorks(personId) }
            .onFailure { Log.w("DvRepo", "personWorks($personId) 失败：${it.message}") }
            .getOrDefault(emptyList())
    }

    suspend fun mediaInfo(itemId: String): MediaInfo? = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: return@withContext null
        runCatching { h.mediaInfo(itemId) }.getOrNull()
    }

    /** 播放直链 / 续播点；播放页起播用。核心没加载时直接抛，让播放页出错误层。 */
    open suspend fun playSource(itemId: String): PlaySource = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.playSource(itemId)
    }

    /**
     * 播放页一次取全：媒体信息 + 播放源（与 [playSource] 同口径，续播点已合并
     * 统一观看记录）。Emby / Jellyfin 等源共用一轮响应，起播少发请求。
     */
    open suspend fun mediaBundle(itemId: String): MediaBundle = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.mediaBundle(itemId)
    }

    /**
     * 播放页复用的长期 hub（与主界面同一个实例）。
     *
     * 既避免播放页重新登录所有源，也让自定义源的本机媒体代理会话留在
     * 同一个 hub 生命周期里；hub 仍由仓库持有，播放页只借用不关闭。
     */
    open suspend fun playbackHub(): MediaHub? = ensureHub()

    open suspend fun search(query: String): SearchResult = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.search(query)
    }

    /** 范围搜索 / 浏览：替代旧的跨源 search；部分源失败进 errors。 */
    open suspend fun discover(
        query: String,
        sources: List<String> = emptyList(),
        libraries: List<String> = emptyList(),
        offset: Int = 0,
        limit: Int = 60,
        filters: Map<String, JsonElement> = emptyMap(),
        sort: String? = null,
        descending: Boolean = false,
        cursor: String? = null,
    ): DiscoveryResult = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.discover(
            query = query,
            sources = sources,
            libraries = libraries,
            offset = offset,
            limit = limit,
            filters = filters,
            sort = sort,
            descending = descending,
            cursor = cursor,
        )
    }

    /** 当前条目的精确可播放版本（含 label / available）。 */
    open suspend fun currentVersions(itemId: String): List<ItemSource> = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: return@withContext emptyList()
        runCatching { h.currentVersions(itemId) }.getOrDefault(emptyList())
    }

    /**
     * 详情页版本列表（常规面）：`currentOnly` 走 current_versions，否则走 item_sources
     * 并补上离线 / 未连接源的已知不可用行（不预取任何播放直链）。隐私源版本一律剔除。
     */
    open suspend fun detailVersions(itemId: String, currentOnly: Boolean): List<ItemSource> =
        detailVersions(itemId, currentOnly, null)

    /**
     * 带内存隐私会话的版本查询：仅当 [privateSessionSourceId] 非空且 [itemId] 的源前缀等于它时，
     * 额外保留该私有会话源自己的版本行（其它隐私源仍剔除）；离线合并只传非隐私（加该会话源）配置。
     */
    open suspend fun detailVersions(
        itemId: String,
        currentOnly: Boolean,
        privateSessionSourceId: String?,
    ): List<ItemSource> = withContext(Dispatchers.IO) {
        val privateIds = effectivePrivateIds()
        if (currentOnly) {
            val current = runCatching { queryHubCurrentVersions(itemId) }.getOrDefault(emptyList())
            return@withContext PrivacyRules.filterItemSources(
                current, privateIds, itemId, privateSessionSourceId,
            )
        }
        val rows = runCatching { queryHubItemSources(itemId) }.getOrDefault(emptyList())
        val filtered = PrivacyRules.filterItemSources(
            rows, privateIds, itemId, privateSessionSourceId,
        ).toMutableList()
        if (filtered.isNotEmpty()) {
            val detail = runCatching { queryHubVersionDetail(itemId) }.getOrNull()
            val year = detail?.releaseDate?.take(4)?.takeIf { it.length == 4 }
            val allowedIds = if (PrivacyRules.sessionSourceAllowed(itemId, privateSessionSourceId)) {
                privateIds - privateSessionSourceId!!
            } else {
                privateIds
            }
            versionCache.includeOffline(
                rows = filtered,
                tmdbId = detail?.tmdbId,
                imdbId = detail?.imdbId,
                year = year,
                connections = connections.filterKeys { it !in allowedIds },
                configs = configs.filter { it.id !in allowedIds },
            )
        }
        filtered
    }

    /** 常规跨源「资源」分栏：剔除所有隐私源版本行。 */
    open suspend fun itemSources(itemId: String): List<ItemSource> = itemSources(itemId, null)

    /** 隐私会话内跨源「资源」分栏：[privateSessionSourceId] 规则同 [detailVersions]。 */
    open suspend fun itemSources(
        itemId: String,
        privateSessionSourceId: String?,
    ): List<ItemSource> = withContext(Dispatchers.IO) {
        val rows = queryHubItemSources(itemId)
        PrivacyRules.filterItemSources(rows, effectivePrivateIds(), itemId, privateSessionSourceId)
    }

    internal open suspend fun queryHubCurrentVersions(itemId: String): List<ItemSource> {
        val h = ensureHub() ?: return emptyList()
        return versionQuerySlots.withPermit { h.currentVersions(itemId) }
    }

    internal open suspend fun queryHubItemSources(itemId: String): List<ItemSource> {
        val h = ensureHub() ?: return emptyList()
        return versionQuerySlots.withPermit { h.itemSources(itemId) }
    }

    internal open suspend fun queryHubVersionDetail(itemId: String): MediaDetail? {
        val h = ensureHub() ?: return null
        return runCatching { h.detail(itemId) }.getOrNull()
    }

    open suspend fun records(): List<PlayRecord> = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        runCatching { h.records() }.getOrDefault(emptyList())
    }

    open suspend fun favorites(page: Int = 1, pageSize: Int = 60): Page<MediaItem> =
        withContext(Dispatchers.IO) {
            val h = ensureHub() ?: throw CoreException("核心未加载")
            h.favorites(page, pageSize)
        }

    open suspend fun setFavorite(itemId: String, favorite: Boolean) = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.setFavorite(itemId, favorite)
    }

    /// 移除一条观看记录：核心写 reset 事件并删源自身记录（播放单元口径）。
    open suspend fun removeRecord(itemId: String) = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.removeRecord(itemId)
    }

    open suspend fun setWatched(itemId: String, watched: Boolean) = withContext(Dispatchers.IO) {
        val h = ensureHub() ?: throw CoreException("核心未加载")
        h.setWatched(itemId, watched)
        // 只有核心没抛错才算成功：首页据此决定要不要重拉。
        watchedRevision++
        // 对账：核心写成功后以核心状态为准，重置该条目的翻转计数状态。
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
     * 起播对账：条目进入播放时，按核心当前的已看状态重置它的翻转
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
     * TV 起播 stall 兜底也用它：本地源的 mediaInfo 只有路径没有轨道信息，
     * 判「片源有视频轨」时本地源按是视频处理。
     */
    fun isLocalItem(itemId: String): Boolean {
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
     * 取图片位图。[targetWidth] 是取图宽度（像素，按 2 倍显示宽约定由调用方传入）：
     * 核心按它拼服务端缩放参数（飞牛 `?w=`、Emby / Jellyfin `maxWidth`），
     * 本地解码也按它做 2 的幂降采样——别为了 104dp 的海报拉一张原图再解，
     * 带宽、内存、GC、纹理上传都吃不消。传 0 表示按核心默认取图、不降采样
     * （播放页的剧照这类单张大图）。
     *
     * 并发语义：缓存未命中不再全局串行——同一键的并发请求共享一次在途下载
     * （单飞去重），不同键按 [imageLoadConcurrency] 有界并发；下载 / 解码在
     * 全局锁外跑，[imageLock] 只护单飞表。取图任务活到完成为止（不跟调用方
     * 取消同生共死），结果照样落缓存。
     *
     * 缓存键带上取图宽度：同一张图在 hero（大）和卡片（小）各留一份，
     * 避免小图被大图挤掉；同 URL 同宽度的调用方（拼贴素材 / 海报行）共键。
     */
    open suspend fun bitmap(path: String?, targetWidth: Int = 0, cacheNamespace: String = ""): Bitmap? {
        val trimmed = path?.takeIf { it.isNotBlank() } ?: return null
        val key = imageCacheKey(trimmed, targetWidth).let {
            if (cacheNamespace.isEmpty()) it else "$cacheNamespace|$it"
        }
        // 内存缓存命中直接返回（LruCache 自带同步，不持锁）。
        images.get(key)?.let { return it }
        // 单飞去重：同键在途只取一次，并发请求共享同一份结果；
        // 取图任务活到完成为止，结束后自己按身份摘除在途标记。
        val flight = imageLock.withLock {
            imageInflight[key] ?: ImageFlight().also { f ->
                imageInflight[key] = f
                imageFetchScope.launch {
                    val bitmap = try {
                        imageSlots.withPermit { loadImageOnce(key, trimmed, targetWidth) }
                            ?.also { images.put(key, it) }
                    } catch (cancelled: CancellationException) {
                        f.result.cancel(cancelled)
                        throw cancelled
                    } catch (e: Exception) {
                        Log.w("DvImage", "load failed type=${e.javaClass.simpleName}")
                        null
                    } finally {
                        withContext(NonCancellable) {
                            imageLock.withLock {
                                if (imageInflight[key] === f) imageInflight.remove(key)
                            }
                        }
                    }
                    // 先摘除再唤醒等待者，失败后立即重试不会复用旧结果。
                    f.result.complete(bitmap)
                }
            }
        }
        return flight.result.await()
    }

    /**
     * 首屏预取：把可见区域的图提前送进与 [bitmap] 同一条并发通道（单飞去重、
     * 有界并发），预热内存缓存。fire-and-forget，不阻塞调用方；同键已有在途
     * 任务时直接共享，不会重复下载。
     */
    fun prefetchImages(paths: List<String>, targetWidth: Int) {
        if (paths.isEmpty()) return
        paths.forEach { path ->
            backgroundScope.launch { runCatching { bitmap(path, targetWidth) } }
        }
    }

    /**
     * 单张取图实体：磁盘 → 网络 → 解码。进入前已由 [bitmap] 的在途任务取过
     * [imageSlots] 槽。不写内存缓存（由在途任务统一落），拆出来便于测试注入慢取图。
     */
    internal open suspend fun loadImageOnce(
        key: String,
        path: String,
        targetWidth: Int,
    ): Bitmap? = withContext(Dispatchers.IO) {
        trimPosterCacheOnce()
        // 磁盘级（对齐桌面端 PosterStore 三级）：第二次启动直接读本地
        // 字节解码，不走网络往返。
        val diskT0 = System.currentTimeMillis()
        val disk = runCatching { posterDiskRead(key) }.getOrNull()
        if (disk != null) {
            decodeSampled(disk, targetWidth)?.let { decoded ->
                Log.d(
                    "DvImage",
                    "disk ${System.currentTimeMillis() - diskT0}ms",
                )
                return@withContext decoded
            }
        }
        val src = resolveSyncObject(path) ?: resolveImage(path, targetWidth) ?: return@withContext null
        val netT0 = System.currentTimeMillis()
        val bytes = fetch(src) ?: return@withContext null
        currentCoroutineContext().ensureActive()
        val decoded = decodeSampled(bytes, targetWidth)
        if (decoded == null) {
            Log.w("DvImage", "decode failed bytes=${bytes.size}")
            return@withContext null
        }
        posterDiskWrite(key, bytes)
        Log.d("DvImage", "net ${System.currentTimeMillis() - netT0}ms ${bytes.size}B")
        decoded
    }

    // ---------------------------------------------------------------- 海报磁盘缓存

    private fun posterDiskRead(key: String): ByteArray? {
        val file = posterDiskFile(key)
        if (!file.isFile) return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    /** 先写临时文件再改名：下载中断不会留下半张坏图（与桌面端 PosterStore 同法）。 */
    private fun posterDiskWrite(key: String, bytes: ByteArray) {
        runCatching {
            val file = posterDiskFile(key)
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeBytes(bytes)
            file.delete()
            tmp.renameTo(file)
        }
    }

    /** 缓存键（含命名空间与目标宽度）的 SHA-256 文件名；与桌面端 PosterStore 同思路。 */
    private fun posterDiskFile(key: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        val name = digest.joinToString("") { "%02x".format(it) } + ".img"
        return File(posterDir, name)
    }

    /**
     * 目录超过上限就按修改时间从旧到新删，直到回到上限以内（对齐桌面端
     * PosterStore 的 trimDirectory）。首次取图时跑一次（CAS 保证）。
     */
    private fun trimPosterCacheOnce() {
        if (!posterTrimmed.compareAndSet(false, true)) return
        val files = posterDir.listFiles()?.toList() ?: return
        var total = files.sumOf { it.length() }
        if (total <= posterCacheLimit) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= posterCacheLimit) break
            val size = file.length()
            if (file.delete()) total -= size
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

    private fun resolveImage(path: String, targetWidth: Int): ImageSource? {
        val h = hubCoordinator.currentOrNull() ?: return null
        // 带取图宽度寻址（width <= 0 时核心按用途给默认值，与旧接口等价）：
        // 飞牛拼 `?w=`、Emby / Jellyfin 换 `maxWidth`，服务端缩放后再下载。
        return runCatching { h.imageSource(path, targetWidth) }.getOrNull()
    }

    /**
     * `syncobj:<id>` 或 `<source>:syncobj:<id>` 直接走对象缓存路径
     * （与 hub imageSource 返回 objectId 时同一实现）。
     */
    private fun resolveSyncObject(path: String): ImageSource? {
        val id = when {
            path.startsWith("syncobj:") -> path.removePrefix("syncobj:")
            else -> path.indexOf(":syncobj:").takeIf { it >= 0 }
                ?.let { path.substring(it + ":syncobj:".length) }
                .orEmpty()
        }
        return id.takeIf { it.isNotEmpty() }?.let { ImageSource(url = "", objectId = it) }
    }

    /// 和共享核心的 authenticated_http_client 用同一个身份头。飞牛 / Emby
    /// 前面的反代或 WAF 会拦截空 UA（403），核心接口能过、海报却全挂就是这里漏了。
    /// 版本从安装包读，取不到时退回 DVPlayer 通用标识。
    private val imageUserAgent: String by lazy { DvUserAgent.of(appContext) }

    private val imageClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                // 跨站跳转只剥离敏感凭据头，保留 User-Agent / Referer 等非敏感头（与核心 net.rs 一致）。
                val original = chain.call().request()
                val request = chain.request()
                val from = original.url
                val to = request.url
                if (from.scheme == to.scheme && from.host == to.host && from.port == to.port) {
                    chain.proceed(request)
                } else {
                    val redirected = request.newBuilder()
                    for (name in original.headers.names()) {
                        if (isSensitiveImageHeader(name)) redirected.removeHeader(name)
                    }
                    chain.proceed(redirected.build())
                }
            }
            .build()
    }

    private val proxiedImageClients = object : LinkedHashMap<String, OkHttpClient>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, OkHttpClient>?): Boolean = size > 8
    }

    private fun imageClientFor(proxyRaw: String): OkHttpClient {
        val key = proxyRaw.trim()
        val proxy = proxyFor(key) ?: return imageClient
        synchronized(proxiedImageClients) {
            return proxiedImageClients.getOrPut(key) {
                imageClient.newBuilder().proxy(proxy).build()
            }
        }
    }

    private fun isSensitiveImageHeader(name: String): Boolean =
        when (name.lowercase()) {
            "authorization", "cookie", "proxy-authorization",
            "x-api-key", "x-auth-token", "x-emby-token",
            -> true
            else -> false
        }

    private suspend fun fetch(src: ImageSource): ByteArray? {
        val objectId = src.objectId
        if (!objectId.isNullOrEmpty()) {
            return fetchSyncObject(objectId)
        }
        // 本地源给的是 file://，Emby / FnOS 给的是带鉴权头的 http(s)。
        if (src.url.startsWith("file:")) {
            return runCatching { File(URI(src.url)).readBytes() }.getOrNull()
        }
        val hasProxy = proxyFor(src.proxy) != null
        val client = imageClientFor(src.proxy)
        val request = Request.Builder().url(src.url).apply {
            src.headers.forEach { addHeader(it.name, it.value) }
            // 飞牛 / Emby 前面的反代或 WAF 会拦非 DVPlayer UA（甚至空 UA 403）；
            // 核心接口已经带 DVPlayer/<版本>，图片下载不带就会全部失败（手机上默认是 okhttp/x）。
            // 源自带的 User-Agent 优先（自定义源抓图可能要求特定 UA）。
            if (src.headers.none { it.name.equals("User-Agent", ignoreCase = true) }) {
                header("User-Agent", imageUserAgent)
            }
        }.build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    Log.w("DvImage", "download failed type=${e.javaClass.simpleName} proxy=$hasProxy")
                    continuation.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val bytes = try {
                        response.use {
                            val body = it.body
                            val limit = 16L * 1024 * 1024
                            when {
                                !it.isSuccessful || body == null -> {
                                    Log.w("DvImage", "download failed status=${it.code}")
                                    null
                                }
                                body.contentLength() > limit || body.source().request(limit + 1) -> {
                                    Log.w("DvImage", "download failed type=too_large limit=$limit")
                                    null
                                }
                                else -> body.source().readByteArray()
                            }
                        }
                    } catch (e: IOException) {
                        return onFailure(call, e)
                    }
                    continuation.resume(bytes)
                }
            })
        }
    }

    /** P3 图片对象按需拉取：核心解密并写入本地 LRU 缓存，返回本地路径。 */
    private fun fetchSyncObject(objectId: String): ByteArray? {
        val sp = appContext.getSharedPreferences("dv_sync", Context.MODE_PRIVATE)
        val secrets = com.dvplayer.core.credential.CredentialStore(appContext)
        val url = sp.getString("remote_url", "").orEmpty().trim()
        val passphrase = secrets.loadSecret("webdav-sync-passphrase").orEmpty()
        val password = secrets.loadSecret("webdav-sync-password").orEmpty()
        if (url.isEmpty() || passphrase.length < 8) return null
        val allowHttp = if (sp.contains("allow_http")) sp.getBoolean("allow_http", false)
        else url.startsWith("http://", ignoreCase = true)
        return try {
            val remote = JSONObject()
                .put("baseUrl", url)
                .put("username", sp.getString("username", "").orEmpty())
                .put("password", password)
                .put("allowHttp", allowHttp)
                .put("allowSelfSigned", false)
            val payload = JSONObject()
                .put("dataDir", appContext.filesDir.absolutePath)
                .put("remote", remote)
                .put("passphrase", passphrase)
                .put("objectId", objectId)
            val raw = Native.syncCall("v2.object.cache", payload.toString())
            val root = JSONObject(raw)
            if (!root.optBoolean("ok")) return null
            val path = root.optJSONObject("data")?.optString("path").orEmpty()
            if (path.isEmpty()) return null
            val file = File(path)
            if (file.isFile) file.readBytes() else null
        } catch (_: Exception) {
            null
        }
    }

    fun clearImages() {
        images.evictAll()
        // 磁盘级一起清：「清除图片缓存」之后不该再从磁盘把旧图解回来。
        runCatching { posterDir.listFiles()?.forEach { it.delete() } }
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
 * 主 hub 的重建 / 重新挂载单飞协调器。
 *
 * - [markDirty] 后下一次 [ensure] / [ensureAndMount] 会关闭旧句柄、重新打开并执行挂载；
 * - 重建后的挂载在返回句柄前完成，期间并发 [ensure] 会等待同一挂载门，
 *   不会拿到刚重建但尚未挂载的空 hub；
 * - [ensureAndMount] 供 connect() 用：每次调用都执行传入的挂载动作（流式建连），
 *   若恰好触发重建则在重建门内执行一次，不会先由默认挂载再被 connect 挂一遍。
 */
internal class HubRebuildCoordinator<T : Any>(
    private val close: (T) -> Unit,
    private val open: suspend () -> T?,
) {
    private val lock = Mutex()
    @Volatile
    private var handle: T? = null
    @Volatile
    private var dirty = false
    private var mountGate: CompletableDeferred<Unit>? = null

    /** 当前已打开的句柄（不触发打开 / 重建），供不经过 [ensure] 的读取路径用。 */
    fun currentOrNull(): T? = handle

    fun markDirty() {
        dirty = true
    }

    /**
     * 取得 hub；若需要重建，先执行 [mount]（默认按当前配置重挂）并等其完成，
     * 再向所有等待者返回句柄。未重建时不执行 [mount]。
     */
    suspend fun ensure(mount: suspend (T) -> Unit): T? =
        acquire(mount, alwaysMount = false)

    /**
     * connect() 路径：每次都执行 [mount]；若本次触发重建，则在重建门内执行，
     * 其他并发 [ensure] 等待挂载完成后才拿到句柄。
     */
    suspend fun ensureAndMount(mount: suspend (T) -> Unit): T? =
        acquire(mount, alwaysMount = true)

    private suspend fun acquire(
        mount: suspend (T) -> Unit,
        alwaysMount: Boolean,
    ): T? {
        while (true) {
            var waitGate: CompletableDeferred<Unit>? = null
            var hub: T? = null
            var gate: CompletableDeferred<Unit>? = null
            var mountedByRebuild = false

            lock.withLock {
                val pending = mountGate
                if (pending != null) {
                    waitGate = pending
                } else if (dirty) {
                    handle?.let(close)
                    handle = null
                    val opened = open()
                    if (opened != null) {
                        dirty = false
                        handle = opened
                        hub = opened
                        val newGate = CompletableDeferred<Unit>()
                        mountGate = newGate
                        gate = newGate
                        mountedByRebuild = true
                    }
                } else {
                    hub = handle ?: open()?.also { handle = it }
                }
            }

            if (waitGate != null) {
                waitGate.await()
                continue
            }

            val current = hub ?: return null
            if (mountedByRebuild) {
                try {
                    mount(current)
                } finally {
                    withContext(NonCancellable) {
                        finishMount(gate!!)
                    }
                }
            } else if (alwaysMount) {
                mount(current)
            }
            return current
        }
    }

    private suspend fun finishMount(gate: CompletableDeferred<Unit>) {
        lock.withLock {
            if (mountGate === gate) mountGate = null
        }
        gate.complete(Unit)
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
    private val defaultNames = setOf("服务器", "飞牛影视", "本地文件", "本地文件夹", "自定义源")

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
