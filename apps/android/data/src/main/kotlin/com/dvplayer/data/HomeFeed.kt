package com.dvplayer.data

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.core.PlayRecord
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 首页行里的一张卡：徽标标出处，进度给续播进度条用。 */
data class HomeCard(
    val itemId: String,
    val title: String,
    val subtitle: String? = null,
    val posterPath: String?,
    val sourceId: String,
    val progress: Double = 0.0,
    /** 已看：服务端源透传列表的 `is_watched`（首页「最近添加」卡据此显示已看角标，
     *  口径同库列表：`isWatched == true` 或 `progress >= 0.995`）。 */
    val isWatched: Boolean? = null,
    /** 续播剩余秒数；0 表示不展示。 */
    val remainingSeconds: Long = 0,
    /** 点卡进详情的 id：续播卡取记录所属季 / 剧（见 [continueDetailId]），
     *  其余与 [itemId] 相同。 */
    val detailId: String = itemId,
)

/** 首页的一行：流式填充——每个源返回一次就整体重建一次。 */
data class HomeRow(
    val key: String,
    val title: String,
    val cards: List<HomeCard> = emptyList(),
)

/**
 * Hero 轮播的一屏：图 + 信息区字段。数据层拼好，UI 只管显示。
 *
 * 取数照手机端 SourceHomeScreen 的管线（候选打散 + 详情补全），见 [HomeFeed.heroes]。
 * 信息区构成对齐手机首页 Hero：标题 / 英文原名 / meta / 简介 /
 * 评分徽章 / 类型 chips——缺数据的行 UI 不渲染、不留空位。手机侧不构造
 * HomeFeed，字段扩展对手机零影响。
 */
data class HomeHero(
    val itemId: String,
    /** 小标签：类型（电影 / 剧集 / 视频），续播回退时是「继续观看」。
     *  UI 只在续播回退帧显示它（常规帧的类型信息由 chips 承担）。 */
    val kicker: String,
    val title: String,
    /** 英文原名：详情补全后才有（列表项没有）；与标题相同则 UI 不显示。 */
    val originalTitle: String? = null,
    /** meta 一行：年份 · 类型 · 集数；评分不进这行（评分有独立 ★ 徽章，
     *  同手机口径）。续播回退帧用它承载集信息（剧名 · S01E07）。 */
    val meta: String = "",
    /** 简介：UI 最多显示两行，空则不渲染。 */
    val overview: String? = null,
    /** 评分：0 = 无评分，不渲染 ★ 徽章。 */
    val rating: Double = 0.0,
    /** 类型 chips（core per-item genres 提取，Emby / Plex / 飞牛 / 本地 NFO）：
     *  UI 取前 3 个，空则不渲染。 */
    val chips: List<String> = emptyList(),
    /** 展示图：横版剧照优先，缺了回退竖版海报。 */
    val image: String?,
    /** 进详情页的 id；续播回退帧取记录所属季 / 剧（见 [continueDetailId]），
     *  其余与 [itemId] 相同。 */
    val detailId: String = itemId,
)

/**
 * TV 首页的跨源聚合 feed。
 *
 * 「继续观看」是 hub 级的 [DvRepository.records]（核心已经跨源合并，不用再扇出）；
 * 「最近添加」对每个已连接的源并发取它第一个库的第一页，按源轮流交错合并，
 * 谁先返回谁先填——UI 从骨架到部分填充再到全填，不用等最慢的源。
 *
 * 加载状态对外三个口：[loading]（在途）、[loadAllFailed]（本轮是否空手而归：
 * 没有任何可聚合的源、或所有可聚合的源取数都失败——错误态的判据之一）、
 * [retry] / [retryTick]（错误态重试走重拉接线再跑一轮 [load]，与首拉同一条路）。
 *
 * Hero 轮播走另一条管线（[heroes]）：照手机端「候选打散 + 详情补全」，
 * 不直接拿列表前几条。
 *
 * [activeSource] 是 TV 手动切源的当前源提供者（[TvSourcePrefs]）：非空时
 * 只聚合该源（最近添加 / Hero / 继续观看都按它过滤）；返回 null 或 id 已
 * 不在配置里（源被删）就保持跨源聚合。手机侧不构造 HomeFeed，零影响。
 */
class HomeFeed(
    private val repo: DvRepository,
    private val activeSource: () -> String? = { null },
) {

    var rows by mutableStateOf<List<HomeRow>>(emptyList())
        private set

    var heroes by mutableStateOf<List<HomeHero>>(emptyList())
        private set

    var loading by mutableStateOf(false)
        private set

    /**
     * 最近一轮 load 是否空手而归：没有任何可聚合的源（全部源没连上 / 当前源
     * 未连上），或所有可聚合的源 items 取数都失败。只在轮末写、轮首清回 false，
     * UI 据此在「轮已跑完且屏上无内容」时出错误态；已连上的源没有库 / items
     * 为空属合法空态，不算空手而归。
     */
    var loadAllFailed by mutableStateOf(false)
        private set

    /**
     * 最近一轮空手而归的原因（如当前源的媒体库列表读取失败：源已连接但库
     * 列表请求被服务端拒绝）；有内容 / 合法空态 / 未连上时为 null。UI 错误态
     * 据此展示原因，让「已连接却没内容」有解释和重试出口。
     */
    var loadError by mutableStateOf<String?>(null)
        private set

    /**
     * 重试计数：错误态的「重试」每按一次 +1。首页 feed 的重拉接线
     * （ui-tv 的 TvHomeFeedEffect）把它收进重拉 keys：重试与首拉走同一条
     * load 路径——effect 的单飞语义（重拉取消在跑的一轮）与 [heroGeneration]
     * 世代守卫同一套，不另起加载入口。
     */
    var retryTick by mutableIntStateOf(0)
        private set

    /** hero 补全的世代号：每轮 load +1，还在跑的旧一轮结果作废。 */
    private var heroGeneration = 0

    /**
     * 串行化完整刷新与静默刷新：两类加载可能由不同 effect 同时发起（如播放
     * 退出撞上切源 / 重试），串行后后启动的一轮不会与在途一轮并发 publish
     * 互相覆盖旧源结果。
     */
    private val loadMutex = Mutex()

    companion object {
        /** 「最近添加」行每源取前几条（首页一屏放得下的量）。 */
        private const val RECENT_ROW_SIZE = 12

        /** 首库首页一页取多少条：hero 候选池 + 最近添加行共享这一页。 */
        private const val HERO_CANDIDATE_PAGE_SIZE = 24

        /** 详情补全第一轮最多看多少条候选（手机 upgradeHeroes 同口径）。 */
        private const val HERO_ENRICH_FIRST_MAX = 8

        /** 详情补全每批并发条数：核心查询闸门 8 路，2 条一批够跑满不挤占。 */
        private const val HERO_ENRICH_BATCH = 2

        /** 详情补全总预算（毫秒），手机 upgradeHeroes 同口径：超时即收工，
         *  慢源的详情不再拖住首屏。 */
        private const val HERO_ENRICH_BUDGET_MS = 2_500L

        /** 凑够几张横版图就算补全到位、提前收工（手机同口径）。 */
        private const val HERO_BACKDROP_ENOUGH = 4
    }

    /** 错误态「重试」：计数 +1 触发重拉接线再跑一轮 [load]（见 [retryTick]）。 */
    fun retry() {
        retryTick++
    }

    /**
     * 拉一轮首页聚合 feed。
     *
     * [silent] = true 用于「从播放页返回」等后台刷新：保留现有行与 hero（不重排、
     * 不中途把半成品行发出去、不切 loading / 错误态），全部取完才整表替换两行，
     * 体感上只更新继续观看进度 / 已看角标，首页不会闪一下或跳回第一张 hero。
     */
    suspend fun load(silent: Boolean = false) {
        loadMutex.withLock { loadLocked(silent) }
    }

    private suspend fun loadLocked(silent: Boolean) {
        if (!silent) {
            loading = true
            // 轮首清空空手而归标记：重试在途时先收错误态（出加载胶囊），
            // 新一轮跑完再按本轮结果重写，旧一轮的失败不短暂复现。
            loadAllFailed = false
            loadError = null
        }
        try {
            // 上一轮有源库列表读取失败（源已连上但库列表被服务端拒绝）：重拉前
            // 先重取一次库列表与失败原因——错误态「重试」也走这条路径，服务端
            // 恢复后不用重启应用。正常路径无失败记录，不额外发请求。
            if (repo.libraryErrors.isNotEmpty()) {
                runCatchingNoCancellation { repo.refreshLibraries() }
            }
            // 源顺序跟着 connections 的顺序，交错合并也按这个顺序。
            // 当前源（TV 手动切源）非空时只留它；id 不在配置里（被删）退回全部。
            val active = resolveActive()
            val sources = repo.connections.filterValues { it.ok }.keys.toList()
                .filter { !repo.isPrivateSource(it) }
                .let { all -> if (active != null) all.filter { it == active } else all }
            // bySource 被并发 launch 写、又被 publish 读：linkedMapOf 非线程安全，
            // 但交错合并依赖插入顺序，不能换 ConcurrentHashMap（会丢顺序）。当前调用方
            // 都在主线程（单线程调度器）下跑、没有真并发，这里用 synchronized 兜底，
            // 防将来换调度器引入竞争。heroPages 同理。
            val bySource = linkedMapOf<String, List<HomeCard>>()
            // 首库首页一次取数、两处共享：「最近添加」行取前 [RECENT_ROW_SIZE] 条，
            // hero 轮播取整页当候选（见 [loadHeroes]）。之前两处各取一次
            // （12 条默认序 + 24 条 added 降序），同一库被打两次列表请求；且
            // 「最近添加」走默认序在 Emby 上是 SortName 升序、与行标题不符——
            // 合并后统一 added 降序，一次请求服务两处。
            val heroPages = linkedMapOf<String, List<MediaItem>>()
            // 逐源取数结果：items 取数失败的源 id 记进来，轮末据此判
            // [loadAllFailed]。并发语义同 bySource：写在 launch 里，synchronized 兜底。
            val failedSources = mutableSetOf<String>()
            // 失败原因（源 id → 错误文本）：库列表读取失败 / items 取数失败都记，
            // 轮末给 [loadError] 取用（当前源优先）。
            val failureReasons = mutableMapOf<String, String>()
            // 继续观看（全源 records）与各源最近添加并行取：以前先串行等
            // records 回来才发每源 items，慢源记录会拖住整个首屏。两边谁先
            // 回来谁先 publish，最后再合并一次。静默刷新保留 Result，records
            // 失败时不能当成「没有继续观看」清空旧行。
            val resumeRef = java.util.concurrent.atomic.AtomicReference<Result<List<HomeCard>>?>(null)
            coroutineScope {
                launch {
                    val result = loadResume()
                    resumeRef.set(result)
                    if (!silent) publish(result.getOrDefault(emptyList()), bySource)
                }
                sources.forEach { sid ->
                    launch {
                        val lib = repo.libraryOf(sid).firstOrNull { it.category != "hidden" }
                        if (lib == null) {
                            // 连上了但库列表读取失败（如 Emby /Views 403）：算失败并
                            // 带上原因，界面出错误态而不是「暂无内容」空态；连上且
                            // 确实没有库（合法空态）不计失败。
                            val reason = repo.libraryErrors[sid]
                            if (reason != null) {
                                synchronized(failedSources) {
                                    failedSources += sid
                                    failureReasons[sid] = reason
                                }
                            }
                            return@launch
                        }
                        val pageResult = runCatchingNoCancellation {
                            repo.items(
                                lib.id,
                                page = 1,
                                pageSize = HERO_CANDIDATE_PAGE_SIZE,
                                query = ListQuery(sort = "added", descending = true),
                            )
                        }
                        val page = pageResult.getOrNull()
                        if (page == null) {
                            synchronized(failedSources) {
                                failedSources += sid
                                pageResult.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                                    ?.let { failureReasons[sid] = it }
                            }
                            return@launch
                        }
                        synchronized(bySource) {
                            bySource[sid] = page.items.take(RECENT_ROW_SIZE).map(::recentCard)
                        }
                        synchronized(heroPages) { heroPages[sid] = page.items }
                        if (!silent) publish(resumeRef.get()?.getOrNull().orEmpty(), bySource)
                    }
                }
            }
            // 空手而归判定：没有任何可聚合的源（全部源没连上 / 当前源未连上），
            // 或所有可聚合的源 items 取数都失败（含库列表读取失败）。源连上了
            // 但没有可见库且没有错误不算失败（合法空态，行区照走「暂无内容」占位）。
            val allFailed = sources.isEmpty() ||
                synchronized(failedSources) { failedSources.size == sources.size }
            val error = if (allFailed) {
                synchronized(failureReasons) {
                    (active?.let { failureReasons[it] } ?: failureReasons.values.firstOrNull())
                }
            } else {
                null
            }
            if (silent) {
                // 后台静默刷新：失败的部分保留旧行 / 旧源卡片（records 失败保留
                // 继续观看旧行；某源 items 失败保留该源最近添加旧卡），全源失败
                // 则整表不动、也不碰错误态；成功发布后收掉旧错误态。
                if (!allFailed) {
                    val resumeResult = resumeRef.get()
                    val oldResume = rows.firstOrNull { it.key == "resume" }?.cards.orEmpty()
                    val oldRecent = rows.firstOrNull { it.key == "recent" }?.cards.orEmpty()
                    val freshBySource = synchronized(bySource) { bySource.toMap() }
                    val failed = synchronized(failedSources) { failedSources.toSet() }
                    // 按 sources 原顺序重建：失败源回填旧卡不能改变多源交错顺序。
                    val mergedBySource = linkedMapOf<String, List<HomeCard>>()
                    sources.forEach { sid ->
                        val fresh = freshBySource[sid]
                        if (fresh != null) {
                            mergedBySource[sid] = fresh
                        } else if (sid in failed) {
                            val oldCards = oldRecent.filter { it.sourceId == sid }
                            if (oldCards.isNotEmpty()) mergedBySource[sid] = oldCards
                        }
                    }
                    publish(
                        resumeResult?.getOrNull() ?: oldResume,
                        mergedBySource,
                    )
                    loadAllFailed = false
                    loadError = null
                }
                return
            }
            publish(resumeRef.get()?.getOrNull().orEmpty(), bySource)
            loadAllFailed = allFailed
            loadError = error
            // 首屏行已经落地，loading 先收；hero 是更重的后台补全（含分批详情），
            // 不再让加载胶囊陪它等预算跑完。
            loading = false
            // 行不等 hero：hero 取数更重（含分批详情），放后面单独跑。
            loadHeroes(sources, heroPages)
        } finally {
            if (!silent) loading = false
        }
    }

    /** 没看过、或已经看到尾的不进续播行；当前源非空时只留该源的记录。 */
    private suspend fun loadResume(): Result<List<HomeCard>> {
        val active = resolveActive()
        return runCatchingNoCancellation { repo.records() }.map { records ->
            records
                .filter { !repo.isPrivateSource(it.sourceId) }
                .filter { active == null || it.sourceId == active }
                .filter {
                    it.positionSeconds > 0 &&
                        (it.durationSeconds == 0L || it.positionSeconds < it.durationSeconds * 0.97)
                }
                .sortedByDescending { it.lastPlayed ?: 0L }
                .take(12)
                .map { r ->
                    HomeCard(
                        itemId = r.itemId,
                        detailId = r.continueDetailId(),
                        title = r.resumeTitle(),
                        subtitle = r.resumeEpisodeLabel(),
                        posterPath = r.backdropPath?.takeIf { it.isNotBlank() }
                            ?: r.posterPath?.takeIf { it.isNotBlank() },
                        sourceId = r.sourceId,
                        progress = if (r.durationSeconds > 0) {
                            r.positionSeconds.toDouble() / r.durationSeconds
                        } else {
                            0.0
                        },
                        remainingSeconds = (r.durationSeconds - r.positionSeconds).coerceAtLeast(0),
                    )
                }
        }
    }

    /** 当前源 id；不存在或属于隐私源时退回 null = 全部非隐私源。 */
    private fun resolveActive(): String? =
        activeSource()?.takeIf { id -> repo.normalConfigs.any { it.id == id } }

    private fun recentCard(item: MediaItem) = HomeCard(
        itemId = item.id,
        title = item.title,
        subtitle = item.year?.toString(),
        posterPath = item.posterPath,
        sourceId = item.sourceId,
        progress = item.progress,
        isWatched = item.isWatched,
    )

    private fun publish(resume: List<HomeCard>, bySource: Map<String, List<HomeCard>>) {
        // 读 bySource 与并发写互斥（见 load() 里的说明）。
        val recent = synchronized(bySource) { interleave(bySource.values.filter { it.isNotEmpty() }) }
        rows = listOf(
            HomeRow("resume", "继续观看", resume),
            HomeRow("recent", "最近添加", recent),
        )
    }

    /** 多个源的列表轮流取一个，避免一个源的批量把别的源埋掉。 */
    private fun interleave(lists: List<List<HomeCard>>): List<HomeCard> {
        val out = mutableListOf<HomeCard>()
        var i = 0
        while (out.size < lists.sumOf { it.size }) {
            lists.forEach { if (i < it.size) out += it[i] }
            i++
        }
        return out
    }

    // ---------------------------------------------------------------- Hero

    /**
     * Hero 轮播取数，照手机端 SourceHomeScreen 的管线：
     * 候选池由 [load] 的首库首页共享而来（不再二次取列表），有图过滤 + 去重 +
     * 打散，先发布前 8 张基础卡；再分批并发拉详情补横版图 / 简介 / 评分，按组内
     * 随机化逐步重发布（按有无横版图分组、组内打散，见 [randomizeHeroOrder]）。
     *
     * 详情补全带总预算与提前收工（手机 [upgradeHeroes] 同口径）：凑够横版图、
     * 前两条都没有横版图、详情全失败、超预算任一命中即停——慢源的详情不再
     * 串行拖住首屏。
     *
     * 取数失败保留旧状态；候选池为空就保持空，界面回退续播卡。
     */
    private suspend fun loadHeroes(sources: List<String>, sharedPages: Map<String, List<MediaItem>>) {
        val generation = ++heroGeneration
        // 候选池：[load] 首库首页共享而来（与「最近添加」行同一次取数）。
        // 目录类条目不进轮播：飞牛的 Directory 是未刮削目录，有竖版海报但
        // 没有横版图 / 简介，混进 hero 就是一张只有海报、meta 全空的卡；
        // 桌面 hero 同样排除 isFolder（LibrariesPage.buildHeroPool 口径）。
        val pool = sharedPages.values.flatten()
            .filter { !it.kind.equals("folder", ignoreCase = true) }
            .filter { !it.backdropPath.isNullOrBlank() || !it.posterPath.isNullOrBlank() }
            .distinctBy { it.id }
            .shuffled()
        if (generation != heroGeneration) return
        if (pool.isEmpty()) {
            // 当前源显式指定（手动切源）且没带图候选：清空轮播——保留旧状态会把
            // 上一个源的内容漏进当前源视图；界面回退续播卡 / 空态。
            // 全部源聚合时没候选按取数失败处理：保留旧状态，没有旧状态界面回退续播。
            if (resolveActive() != null) heroes = emptyList()
            return
        }
        // 基础卡先发布：首屏不等详情。
        val fallback = pool.take(8).map { heroOf(it, null) }
        heroes = fallback.map { it.hero }
        val upgraded = mutableListOf<HeroEntry>()
        var publishedBackdrops = -1
        var enrichedAny = false

        fun publish() {
            if (generation != heroGeneration) return
            if (upgraded.isEmpty()) return
            // 横版图数量没变就不重设：每次重设都会让背景位图重算一遍，换得太勤会卡。
            val backdropNow = upgraded.count { !it.backdrop.isNullOrBlank() }
            if (backdropNow == publishedBackdrops) return
            publishedBackdrops = backdropNow
            // 组内随机化：按「有无横版图」分组、组内打散、跨档按画质档拼接。
            // 旧「横版图 > 简介 > 评分」全局稳定排序让高评分 / 有简介的横版图卡恒排前，
            // 候选打散被架空、轮播来回总是那几个；简介 / 评分是条目固定属性，画质档
            // 只认横版图（hero 首屏主视觉）。详见 [randomizeHeroOrder]。
            val sorted = randomizeHeroOrder(upgraded) { !it.backdrop.isNullOrBlank() }
            val merged = (sorted + fallback).distinctBy { it.hero.itemId }
            val withBackdrop = merged.filter { !it.backdrop.isNullOrBlank() }
            // 横版图够多就只用横版图；太少才拿竖版海报凑圆点。
            heroes = (if (withBackdrop.size >= 4) withBackdrop else merged).take(8)
                .map { it.hero }
        }

        suspend fun enrich(items: List<MediaItem>): Int {
            if (items.isEmpty()) return 0
            // 批内并发取详情（手机 upgradeHeroes 同口径）：核心查询闸门 8 路，
            // 每批 [HERO_ENRICH_BATCH] 条够跑满不挤占；串行时慢源单条详情几百毫秒，
            // 二十来条就是数秒，首屏被拖成「一直在换内容」。
            val results = coroutineScope {
                items.map { item ->
                    async {
                        item to runCatchingNoCancellation { repo.detail(item.id) }.getOrNull()
                    }
                }.awaitAll()
            }
            if (generation != heroGeneration) return 0
            var enrichedOk = 0
            for ((item, d) in results) {
                if (d == null) continue
                enrichedAny = true
                enrichedOk++
                val entry = heroOf(item, d)
                if (!entry.backdrop.isNullOrBlank() || !entry.hero.image.isNullOrBlank()) {
                    upgraded += entry
                }
            }
            publish()
            return enrichedOk
        }

        fun backdrops() = upgraded.count { !it.backdrop.isNullOrBlank() }

        // 预算与提前收工（手机 upgradeHeroes 同口径）：凑够 [HERO_BACKDROP_ENOUGH]
        // 张横版图、前两条详情都没横版图（榜单源通常只给竖版海报，第二轮也拿不到）、
        // 详情全失败、超总预算，任一命中即停。
        val deadline = SystemClock.elapsedRealtime() + HERO_ENRICH_BUDGET_MS
        // 第一轮：小批量并发取详情，别把首屏拖太久。
        var processed = 0
        var enrichedOk = 0
        val firstCandidates = pool.take(HERO_ENRICH_FIRST_MAX)
        var cursor = 0
        while (cursor < firstCandidates.size && SystemClock.elapsedRealtime() < deadline) {
            if (generation != heroGeneration) return
            val batch = firstCandidates.drop(cursor).take(HERO_ENRICH_BATCH)
            cursor += batch.size
            processed += batch.size
            enrichedOk += enrich(batch)
            if (generation != heroGeneration) return
            if (backdrops() >= HERO_BACKDROP_ENOUGH) break
            if (processed >= HERO_ENRICH_BATCH && backdrops() == 0) break
            if (processed >= HERO_ENRICH_BATCH && enrichedOk == 0) break
        }

        // 兜底轮：第一页大多是目录（detail 拿不到横版图）时，照手机按电影 / 剧集
        // 再查一批（打散），凑够横版图就停。只有第一轮确实拿到过横版图才补
        // （一条都没有的源第二轮也补不出图），且全程受预算约束。
        if (backdrops() in 1 until HERO_BACKDROP_ENOUGH &&
            SystemClock.elapsedRealtime() < deadline
        ) {
            outer@ for (sid in sources) {
                if (generation != heroGeneration) return
                val lib = repo.libraryOf(sid).firstOrNull { it.category != "hidden" } ?: continue
                for (kind in listOf("movie", "tv")) {
                    if (SystemClock.elapsedRealtime() >= deadline) break@outer
                    val page = runCatchingNoCancellation {
                        repo.items(
                            lib.id,
                            page = 1,
                            pageSize = HERO_CANDIDATE_PAGE_SIZE,
                            query = ListQuery(
                                kinds = listOf(kind),
                                sort = "added",
                                descending = true,
                            ),
                        )
                    }.getOrNull() ?: continue
                    if (page.items.isEmpty()) continue
                    for (batch in page.items.shuffled().take(HERO_BACKDROP_ENOUGH).chunked(HERO_ENRICH_BATCH)) {
                        if (SystemClock.elapsedRealtime() >= deadline) break@outer
                        enrich(batch)
                        if (generation != heroGeneration) return
                        if (backdrops() >= HERO_BACKDROP_ENOUGH) break@outer
                    }
                }
            }
        }
        if (generation != heroGeneration) return
        Log.i(
            "DvHero",
            "候选 ${pool.size}，补到 ${backdrops()} 张横版图，heroes=${heroes.size}，补到详情=$enrichedAny",
        )
        publish()
    }
}

/** hero 补全的中间产物：backdrop 供组内随机化分档；overview / rating 保留给 UI 与后续扩展。 */
internal data class HeroEntry(
    val hero: HomeHero,
    val backdrop: String?,
    val overview: String?,
    val rating: Double,
)

/**
 * Hero 组内随机化：按「有横版图 / 无横版图」分组，组内 shuffled，再按画质档
 * 顺序拼接（横版图卡在前、海报卡在后）。
 *
 * 为什么不用全局固定排序（横版图 > 简介 > 评分）：简介 / 评分是条目固定属性，
 * 稳定排序会让高评分的横版图卡恒排前面，候选打散被架空、轮播来回总是那几个。
 * 横版图才是要保留的画质档（hero 首屏主视觉是横版图）；组内随机化保住横版图
 * 优先，同时组内轮换——同一候选池每次取数顺序都不同。
 *
 * 手机 / TV 共用：手机 HeroCard、TV HeroEntry 都走它，保证两端行为一致。
 *
 * 用全局随机源（每次调用顺序不同）；hasBackdrop 是最后一个参数，调用方可用
 * 尾部 lambda 语法。
 */
fun <T> randomizeHeroOrder(
    entries: List<T>,
    hasBackdrop: (T) -> Boolean,
): List<T> =
    entries.filter(hasBackdrop).shuffled() +
        entries.filterNot(hasBackdrop).shuffled()

/**
 * [MediaItem]（+ 可选详情）→ hero 卡。列表项常常没有横版图，详情回来之后补全；
 * 信息区字段（原名 / meta / 简介 / 评分 / chips）在这里拼好，UI 只负责显示。
 * 字段口径同手机端 heroOf：评分不进 meta（独立 ★ 徽章）、chips = 类型 genres。
 */
internal fun heroOf(item: MediaItem, d: MediaDetail?): HeroEntry {
    val rating = (d?.rating ?: item.rating) ?: 0.0
    val year = (d?.releaseDate ?: item.releaseDate)?.take(4)?.takeIf { it.length == 4 }
        ?: item.year?.toString()
    val kind = kindLabel(d?.kind ?: item.kind)
    val episodes = d?.episodeCount ?: item.episodeCount
        ?: d?.localEpisodeCount ?: item.localEpisodeCount
    val meta = listOfNotNull(
        year,
        kind.takeIf { it.isNotBlank() },
        episodes?.takeIf { it > 0 }?.let { "$it 集" },
    ).joinToString(" · ")
    return HeroEntry(
        hero = HomeHero(
            itemId = item.id,
            kicker = kind.takeIf { it.isNotBlank() } ?: "推荐",
            title = item.title,
            originalTitle = d?.originalTitle,
            meta = meta,
            overview = d?.overview ?: item.overview,
            rating = rating,
            chips = (d?.genres ?: emptyList()).filter { it.isNotBlank() },
            image = d?.backdropPath ?: item.backdropPath
                ?: d?.posterPath ?: item.posterPath,
        ),
        backdrop = d?.backdropPath ?: item.backdropPath,
        overview = d?.overview ?: item.overview,
        rating = rating,
    )
}

private fun kindLabel(kind: String): String = when (kind.lowercase()) {
    "movie" -> "电影"
    "tv", "series", "episode" -> "剧集"
    "collection" -> "合集"
    "channel" -> "频道"
    "programme" -> "节目"
    "video" -> "视频"
    else -> ""
}

/** 续播卡标题：优先核心补齐的剧名；有集号时拼「第 N 集」。 */
private fun PlayRecord.resumeTitle(): String {
    val series = seriesTitle?.trim().orEmpty()
    if (series.isEmpty()) return title
    val episode = episodeNumber?.takeIf { it > 0 } ?: return series
    return "$series · 第 $episode 集"
}

/** 续播卡副标题的集号：`S01E07` / `E07`；无集号返回 null。 */
private fun PlayRecord.resumeEpisodeLabel(): String? {
    val episode = episodeNumber?.takeIf { it > 0 } ?: return null
    val season = seasonNumber?.takeIf { it >= 0 }
    return if (season != null) "S%02dE%02d".format(season, episode) else "E%02d".format(episode)
}
