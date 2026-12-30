package com.dvplayer.data.discover

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.dvplayer.core.SearchResult
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.DvRepository
import com.dvplayer.data.runCatchingNoCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 发现页的状态与缓存。规则照桌面端「每日推荐」：
 * - 按天缓存到 discover_daily.json，当天进入只补匹配，不重复抓；
 * - 手动「刷新」强制重抓，但保留上次的匹配 / 订阅状态；
 * - 榜单条目与本地媒体源按「归一化标题 + 类型 + 年份」匹配，命中就带 matchedItemId。
 */
class DiscoverStore(
    context: Context,
    private val repo: DvRepository,
    /** 榜单抓取入口：默认走 [DiscoverApi.loadFeed]；测试注入假数据源避免真实外网。 */
    private val loadFeed: suspend (DiscoverPrefs) -> FeedResult = DiscoverApi::loadFeed,
) {
    private val cacheFile = File(context.applicationContext.filesDir, "discover_daily.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val detailCache = mutableMapOf<String, DiscoverItem>()

    var feed by mutableStateOf(loadCache())
        private set
    var loading by mutableStateOf(false)
        private set
    var matching by mutableStateOf(false)
        private set

    /** 当前选中的栏目：从详情页返回发现页时仍是刚才那一栏。 */
    var section by mutableStateOf(DiscoverSection.HotMovie)

    private fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())

    private fun loadCache(): DiscoverFeed = runCatching {
        if (!cacheFile.exists()) return@runCatching DiscoverFeed()
        json.decodeFromString<DiscoverFeed>(cacheFile.readText())
    }.getOrDefault(DiscoverFeed())

    private suspend fun saveCache() = withContext(Dispatchers.IO) {
        runCatching { cacheFile.writeText(json.encodeToString(DiscoverFeed.serializer(), feed)) }
    }

    suspend fun refresh(prefs: DiscoverPrefs, force: Boolean) {
        if (!force && feed.date == today() && feed.items.isNotEmpty()) {
            matchAll()
            return
        }
        loading = true
        val result = loadFeed(prefs)
        val keepSubscribed = feed.subscribedIds
        val keepMatched = feed.matchedIds
        var keptStaleDouban = false
        val items = result.sections.map { (section, list) ->
            val fresh = list.map { item ->
                val matched = keepMatched[item.id]
                if (matched == null) {
                    item.copy(subscribed = item.id in keepSubscribed)
                } else {
                    item.copy(
                        matchedItemId = matched,
                        matchedTitle = keepMatched["$matched:title"],
                        subscribed = item.id in keepSubscribed,
                    )
                }
            }
            // 豆瓣路失败（含风控冷却）：上一份豆瓣数据不清空，放回该栏目并按
            // 归一化标题去重；抓取成功才整栏覆盖。否则当天缓存被空结果冲掉，
            // 同日再进又命中缓存不重试，豆瓣数据要等到次日才回来。
            val final = if (section !in result.doubanFailed) {
                fresh
            } else {
                val merged = keepStaleDoubanItems(
                    fresh,
                    feed.items[section.name].orEmpty(),
                    section.itemKind(),
                )
                if (merged == null) fresh
                else {
                    keptStaleDouban = true
                    merged
                }
            }
            section.name to final
        }.toMap()
        val error = buildString {
            append(result.error.orEmpty())
            if (keptStaleDouban) {
                if (isNotEmpty()) append("；")
                append("豆瓣沿用上次数据，可能过期")
            }
        }.ifBlank { null }
        feed = DiscoverFeed(
            date = today(),
            fetchedAt = System.currentTimeMillis(),
            items = items,
            tmdbError = error,
            subscribedIds = keepSubscribed,
            matchedIds = keepMatched,
        )
        loading = false
        saveCache()
        matchAll()
    }

    /** 逐条搜本地媒体源。逐条写回 UI，不用等全部搜完。最多 40 条，避免一次打开就打爆源。 */
    suspend fun matchAll() = withContext(Dispatchers.IO) {
        if (!repo.ready || repo.connectedCount() == 0) return@withContext
        matching = true
        val pending = feed.items.values.flatten()
            .filter { it.matchedItemId == null && it.title.isNotBlank() }
            .take(40)
        for (item in pending) {
            val hit = matchOne(item) ?: continue
            applyMatch(item.id, hit.first, hit.second)
        }
        matching = false
        saveCache()
    }

    /** 点卡片时对还没匹配过的条目补一次即时查找。 */
    suspend fun matchNow(item: DiscoverItem): DiscoverItem? = withContext(Dispatchers.IO) {
        if (item.matchedItemId != null) return@withContext current(item.id) ?: item
        val hit = matchOne(item) ?: return@withContext null
        applyMatch(item.id, hit.first, hit.second)
        saveCache()
        current(item.id)
    }

    internal suspend fun matchOne(item: DiscoverItem): Pair<String, String>? {
        val result: SearchResult = runCatchingNoCancellation { repo.search(item.title) }.getOrNull() ?: return null
        val wantedKind = if (item.kind == DiscoverKind.Tv) {
            setOf("series", "tv", "folder")
        } else {
            setOf("movie", "folder")
        }
        val candidates = result.items.filter { it.kind.lowercase() in wantedKind && !repo.isPrivateSource(it.sourceId) }
        val key = DiscoverApi.normalizeTitle(item.title)
        val year = item.year?.toIntOrNull()
        // 先看同名 + 年份差 ≤1，再退到同名 / 互相包含。
        val exact = candidates.filter { DiscoverApi.normalizeTitle(it.title) == key }
        val byYear = if (year == null) null else exact.firstOrNull {
            it.year?.let { y -> kotlin.math.abs(y - year) <= 1 } == true
        }
        val picked = byYear ?: exact.firstOrNull() ?: candidates.firstOrNull {
            val k = DiscoverApi.normalizeTitle(it.title)
            // 互相包含只在两边都够长、长度也接近时才信；否则「电影」会命中「你是电影」。
            if (k.length < 4 || key.length < 4) return@firstOrNull false
            val short = minOf(k.length, key.length)
            val long = maxOf(k.length, key.length)
            short >= long * 0.4 && (k.contains(key) || key.contains(k))
        }
        return picked?.let { it.id to it.title }
    }

    private fun applyMatch(id: String, itemId: String, title: String) {
        val matched = feed.matchedIds.toMutableMap()
        matched[id] = itemId
        matched["$itemId:title"] = title
        feed = feed.copy(
            matchedIds = matched,
            items = feed.items.mapValues { (_, list) ->
                list.map { if (it.id == id) it.copy(matchedItemId = itemId, matchedTitle = title) else it }
            },
        )
    }

    fun current(id: String): DiscoverItem? =
        feed.items.values.flatten().firstOrNull { it.id == id }

    suspend fun detail(item: DiscoverItem, prefs: DiscoverPrefs): Pair<DiscoverItem, String?> {
        detailCache[item.id]?.let { return it to null }
        val (full, error) = DiscoverApi.detail(item, prefs)
        detailCache[item.id] = full
        return full to error
    }

    suspend fun subscribe(item: DiscoverItem, prefs: DiscoverPrefs): String? {
        val error = DiscoverApi.subscribe(item, prefs)
        if (error != null) return error
        val ids = feed.subscribedIds + item.id
        feed = feed.copy(
            subscribedIds = ids,
            items = feed.items.mapValues { (_, list) ->
                list.map { if (it.id == item.id) it.copy(subscribed = true) else it }
            },
        )
        saveCache()
        return null
    }
}

/** 栏目条目类型：与 loadFeed 合并去重同一口径（即将上映只来自 TMDB 电影）。 */
private fun DiscoverSection.itemKind(): DiscoverKind = when (this) {
    DiscoverSection.HotMovie, DiscoverSection.Anime, DiscoverSection.Upcoming -> DiscoverKind.Movie
    DiscoverSection.HotTv, DiscoverSection.Bangumi -> DiscoverKind.Tv
}

/**
 * 豆瓣失败兜底：把上一份豆瓣条目放回失败栏目，与本轮列表按 id + 归一化标题
 * 去重（TMDB 在前优先）；没有可保留的旧数据时返回 null。抽成纯函数便于单测。
 */
internal fun keepStaleDoubanItems(
    fresh: List<DiscoverItem>,
    stale: List<DiscoverItem>,
    kind: DiscoverKind,
): List<DiscoverItem>? {
    val kept = stale.filter { old ->
        old.id.startsWith("douban:") && fresh.none { it.id == old.id }
    }
    if (kept.isEmpty()) return null
    return DiscoverApi.merge(fresh + kept, kind)
}
