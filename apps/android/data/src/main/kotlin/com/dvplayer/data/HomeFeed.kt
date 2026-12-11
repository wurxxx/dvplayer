package com.dvplayer.data

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.core.PlayRecord
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** 首页行里的一张卡：徽标标出处，进度给续播进度条用。 */
data class HomeCard(
    val itemId: String,
    val title: String,
    val subtitle: String? = null,
    val posterPath: String?,
    val sourceId: String,
    val progress: Double = 0.0,
    /** 续播剩余秒数；0 表示不展示。 */
    val remainingSeconds: Long = 0,
)

/** 首页的一行：流式填充——每个源返回一次就整体重建一次。 */
data class HomeRow(
    val key: String,
    val title: String,
    val cards: List<HomeCard> = emptyList(),
)

/**
 * Hero 轮播的一屏：图 + 标题 + 副标题。数据层拼好，UI 只管显示。
 *
 * 取数照手机端 SourceHomeScreen 的管线（候选打散 + 详情补全），见 [HomeFeed.heroes]。
 */
data class HomeHero(
    val itemId: String,
    /** 标题上方的小标签：类型（电影 / 剧集 / 视频），续播回退时是「继续观看」。 */
    val kicker: String,
    val title: String,
    /** 副标题一行：评分 · 年份 · 集数 · 分辨率等。 */
    val subtitle: String,
    /** 展示图：横版剧照优先，缺了回退竖版海报。 */
    val image: String?,
)

/**
 * TV 首页的跨源聚合 feed。
 *
 * 「继续观看」是 hub 级的 [DvRepository.records]（核心已经跨源合并，不用再扇出）；
 * 「最近添加」对每个已连接的源并发取它第一个库的第一页，按源轮流交错合并，
 * 谁先返回谁先填——UI 从骨架到部分填充再到全填，不用等最慢的源。
 *
 * Hero 轮播走另一条管线（[heroes]）：照手机端「候选打散 + 详情补全」，
 * 不直接拿列表前几条。
 */
class HomeFeed(private val repo: DvRepository) {

    var rows by mutableStateOf<List<HomeRow>>(emptyList())
        private set

    var heroes by mutableStateOf<List<HomeHero>>(emptyList())
        private set

    var loading by mutableStateOf(false)
        private set

    /** hero 补全的世代号：每轮 load +1，还在跑的旧一轮结果作废。 */
    private var heroGeneration = 0

    suspend fun load() {
        loading = true
        try {
            val resume = loadResume()
            // 源顺序跟着 connections 的顺序，交错合并也按这个顺序。
            val sources = repo.connections.filterValues { it.ok }.keys.toList()
            // bySource 被并发 launch 写、又被 publish 读：linkedMapOf 非线程安全，
            // 但交错合并依赖插入顺序，不能换 ConcurrentHashMap（会丢顺序）。当前调用方
            // 都在主线程（单线程调度器）下跑、没有真并发，这里用 synchronized 兜底，
            // 防将来换调度器引入竞争。pages 同理。
            val bySource = linkedMapOf<String, List<HomeCard>>()
            coroutineScope {
                sources.forEach { sid ->
                    launch {
                        val lib = repo.libraryOf(sid).firstOrNull() ?: return@launch
                        val page = runCatchingNoCancellation { repo.items(lib.id, 1, 12) }.getOrNull()
                            ?: return@launch
                        synchronized(bySource) { bySource[sid] = page.items.map(::recentCard) }
                        publish(resume, bySource)
                    }
                }
            }
            publish(resume, bySource)
            // 行不等 hero：hero 取数更重（含分批详情），放后面单独跑。
            loadHeroes(sources)
        } finally {
            loading = false
        }
    }

    /** 没看过、或已经看到尾的不进续播行。 */
    private suspend fun loadResume(): List<HomeCard> =
        runCatchingNoCancellation { repo.records() }.getOrDefault(emptyList())
            .filter {
                it.positionSeconds > 0 &&
                    (it.durationSeconds == 0L || it.positionSeconds < it.durationSeconds * 0.97)
            }
            .sortedByDescending { it.lastPlayed ?: 0L }
            .take(12)
            .map { r ->
                HomeCard(
                    itemId = r.itemId,
                    title = r.title,
                    subtitle = r.seriesLabel(),
                    posterPath = r.posterPath,
                    sourceId = r.sourceId,
                    progress = if (r.durationSeconds > 0) {
                        r.positionSeconds.toDouble() / r.durationSeconds
                    } else {
                        0.0
                    },
                    remainingSeconds = (r.durationSeconds - r.positionSeconds).coerceAtLeast(0),
                )
            }

    private fun recentCard(item: MediaItem) = HomeCard(
        itemId = item.id,
        title = item.title,
        subtitle = item.year?.toString(),
        posterPath = item.posterPath,
        sourceId = item.sourceId,
        progress = item.progress,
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
     * 每个已连接源取第一库一页（24 条、最新入库在前）当候选，有图过滤 + 去重 +
     * 打散，先发布前 8 张基础卡；再分批拉详情补横版图 / 简介 / 评分，按
     * 「有横版图 > 有简介 > 评分」排序逐步重发布。
     *
     * 取数失败保留旧状态；候选池为空就保持空，界面回退续播卡。
     */
    private suspend fun loadHeroes(sources: List<String>) {
        val generation = ++heroGeneration
        // 候选池：各源第一库的一页。并发取，谁先回来谁先算。
        val pages = linkedMapOf<String, List<MediaItem>>()
        coroutineScope {
            sources.forEach { sid ->
                launch {
                    val lib = repo.libraryOf(sid).firstOrNull() ?: return@launch
                    val page = runCatchingNoCancellation {
                        repo.items(
                            lib.id,
                            page = 1,
                            pageSize = 24,
                            query = ListQuery(sort = "added", descending = true),
                        )
                    }.getOrNull() ?: return@launch
                    // 并发 launch 写 pages，与 bySource 同理兜底；读取在 coroutineScope
                    // 收拢之后（已 happens-before），无需再加锁。
                    synchronized(pages) { pages[sid] = page.items }
                }
            }
        }
        if (generation != heroGeneration) return
        // 和手机一样：候选打散，不再固定拿每个库「最新入库」的前几条。
        val pool = pages.values.flatten()
            .filter { !it.backdropPath.isNullOrBlank() || !it.posterPath.isNullOrBlank() }
            .distinctBy { it.id }
            .shuffled()
        if (pool.isEmpty()) {
            // 没候选（断网 / 源离线 / 全没图）：保留旧状态，没有旧状态界面回退续播。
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
            val sorted = upgraded.sortedWith(
                compareByDescending<HeroEntry> { !it.backdrop.isNullOrBlank() }
                    .thenByDescending { !it.overview.isNullOrBlank() }
                    .thenByDescending { it.rating },
            )
            val merged = (sorted + fallback).distinctBy { it.hero.itemId }
            val withBackdrop = merged.filter { !it.backdrop.isNullOrBlank() }
            // 横版图够多就只用横版图；太少才拿竖版海报凑圆点。
            heroes = (if (withBackdrop.size >= 4) withBackdrop else merged).take(8)
                .map { it.hero }
        }

        suspend fun enrich(items: List<MediaItem>) {
            for (item in items) {
                if (generation != heroGeneration) return
                val d = runCatchingNoCancellation { repo.detail(item.id) }.getOrNull() ?: continue
                enrichedAny = true
                val entry = heroOf(item, d)
                if (!entry.backdrop.isNullOrBlank() || !entry.hero.image.isNullOrBlank()) {
                    upgraded += entry
                }
            }
            publish()
        }

        fun backdrops() = upgraded.count { !it.backdrop.isNullOrBlank() }

        // 第一轮：候选池里分批取详情，凑够 8 张横版图就停，别把首屏拖太久。
        var processed = 0
        for (batch in pool.take(24).chunked(3)) {
            if (generation != heroGeneration) return
            processed += batch.size
            enrich(batch)
            if (processed >= 24) break
            if (backdrops() >= 8) break
        }

        // 第二轮：第一页大多是目录（detail 拿不到横版图）时，照手机按电影 / 剧集
        // 再查一批（打散），凑够 4 张横版图就停。
        if (backdrops() < 4) {
            outer@ for (sid in sources) {
                if (generation != heroGeneration) return
                val lib = repo.libraryOf(sid).firstOrNull() ?: continue
                for (kind in listOf("movie", "tv")) {
                    val page = runCatchingNoCancellation {
                        repo.items(
                            lib.id,
                            page = 1,
                            pageSize = 24,
                            query = ListQuery(kinds = listOf(kind), sort = "added", descending = true),
                        )
                    }.getOrNull() ?: continue
                    if (page.items.isEmpty()) continue
                    for (batch in page.items.shuffled().chunked(3)) {
                        enrich(batch)
                        if (generation != heroGeneration) return
                        if (backdrops() >= 4) break@outer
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

    /** hero 补全的中间产物：backdrop / overview / rating 用于排序，不进 UI 状态。 */
    private data class HeroEntry(
        val hero: HomeHero,
        val backdrop: String?,
        val overview: String?,
        val rating: Double,
    )

    /**
     * [MediaItem]（+ 可选详情）→ hero 卡。列表项常常没有横版图和技术参数，
     * 详情回来之后补全；副标题在这里拼好，UI 只负责显示。字段口径同手机端 heroOf。
     */
    private fun heroOf(item: MediaItem, d: MediaDetail?): HeroEntry {
        val rating = (d?.rating ?: item.rating) ?: 0.0
        val year = (d?.releaseDate ?: item.releaseDate)?.take(4)?.takeIf { it.length == 4 }
            ?: item.year?.toString()
        val kind = kindLabel(d?.kind ?: item.kind)
        val episodes = d?.episodeCount ?: item.episodeCount
            ?: d?.localEpisodeCount ?: item.localEpisodeCount
        val meta = listOfNotNull(
            rating.takeIf { it > 0 }?.let { "%.1f 分".format(it) },
            year,
            kind.takeIf { it.isNotBlank() },
            episodes?.takeIf { it > 0 }?.let { "$it 集" },
        ).joinToString(" · ")
        val chips = listOfNotNull(
            (d?.resolution ?: item.resolution)?.takeIf { it.isNotBlank() },
            d?.colorRange?.takeIf { it.isNotBlank() },
            d?.audioType?.takeIf { it.isNotBlank() },
        )
        val subtitle = (listOf(meta) + chips).filter { it.isNotBlank() }.joinToString(" · ")
        return HeroEntry(
            hero = HomeHero(
                itemId = item.id,
                kicker = kind.takeIf { it.isNotBlank() } ?: "推荐",
                title = item.title,
                subtitle = subtitle,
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
        "video" -> "视频"
        else -> ""
    }
}

/** 「剧名 · S01E07」；电影没有剧集标签，返回 null。 */
private fun PlayRecord.seriesLabel(): String? {
    val series = seriesTitle?.takeIf { it.isNotBlank() } ?: return null
    val season = seasonNumber?.let { "S%02d".format(it) }.orEmpty()
    val episode = episodeNumber?.let { "E%02d".format(it) }.orEmpty()
    return "$series · $season$episode".trimEnd('·', ' ').ifBlank { series }
}
