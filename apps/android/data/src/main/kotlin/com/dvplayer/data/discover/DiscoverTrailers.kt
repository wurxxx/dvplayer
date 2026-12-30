package com.dvplayer.data.discover

import com.dvplayer.core.CatalogRequest
import com.dvplayer.core.CloudCatalogApi
import com.dvplayer.data.DiscoverPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 豆瓣 subject 页上的一条预告片（核心 `doubanTrailers` op 返回）。 */
@Serializable
data class DoubanTrailerRow(
    val trailerId: String = "",
    val cover: String = "",
    val duration: String = "",
)

/** 核心 `doubanTrailers` op 的返回：按标题 + 年份在豆瓣搜到的匹配结果。 */
@Serializable
data class DoubanTrailersResult(
    val matched: Boolean = false,
    val subjectId: String = "",
    val subjectTitle: String = "",
    val score: Double = 0.0,
    val trailers: List<DoubanTrailerRow> = emptyList(),
)

/** TMDB `/videos` 里的一条 YouTube 视频（核心 `tmdbVideos` op 返回，外链回退用）。 */
@Serializable
data class YoutubeVideoRow(
    val key: String = "",
    val name: String = "",
    val type: String = "",
    val official: Boolean = false,
)

@Serializable
data class TmdbVideosResult(val videos: List<YoutubeVideoRow> = emptyList())

/** 核心 `doubanTrailerUrl` op 的返回：实时解析出的 mp4 直链（签名临时链接）。 */
@Serializable
data class DoubanTrailerUrlResult(val url: String = "", val poster: String = "")

/** 详情页「预告片」区要展示的内容：豆瓣列表或 YouTube 外链二选一。 */
data class DiscoverTrailersLoadResult(
    val trailers: List<DoubanTrailerRow>,
    val youtube: List<YoutubeVideoRow>,
)

/**
 * 详情页「预告片」区的数据加载：
 * 1. 豆瓣链路（核心 `doubanTrailers`）：中文标题 + 年份 → 预告片列表；
 * 2. 豆瓣无匹配 / 失败时回退 TMDB `/videos`（核心 `tmdbVideos`）出 YouTube 外链。
 *
 * 豆瓣是国内站，核心里直连、不走 TMDB 代理；这里只管把结果接进 UI。
 */
object DiscoverTrailers {

    suspend fun load(
        prefs: DiscoverPrefs,
        title: String,
        year: Int?,
        tmdbId: String?,
        kind: String,
    ): DiscoverTrailersLoadResult? = withContext(Dispatchers.IO) {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return@withContext null

        val query = buildJsonObject {
            put("op", "doubanTrailers")
            put("title", trimmed)
            year?.let { put("year", it) }
        }
        val douban = runCatching {
            CloudCatalogApi.query(request(prefs, query), DoubanTrailersResult.serializer())
        }.getOrNull()
        if (douban?.matched == true && douban.trailers.isNotEmpty()) {
            return@withContext DiscoverTrailersLoadResult(douban.trailers, emptyList())
        }

        // 回退：TMDB videos（YouTube key 外链）。只有拿得到 TMDB 编号的条目才有。
        if (tmdbId.isNullOrBlank()) return@withContext null
        val videosQuery = buildJsonObject {
            put("op", "tmdbVideos")
            put("tmdbId", tmdbId)
            put("kind", kind)
        }
        val videos = runCatching {
            CloudCatalogApi.query(request(prefs, videosQuery), TmdbVideosResult.serializer())
        }.getOrNull()?.videos.orEmpty()
        if (videos.isEmpty()) return@withContext null
        return@withContext DiscoverTrailersLoadResult(emptyList(), videos)
    }

    /** 实时解析豆瓣 trailer 页拿 mp4 直链；null = 失败（调用方提示）。 */
    suspend fun resolveUrl(prefs: DiscoverPrefs, trailerId: String): String? =
        withContext(Dispatchers.IO) {
            val query = buildJsonObject {
                put("op", "doubanTrailerUrl")
                put("trailerId", trailerId)
            }
            runCatching {
                CloudCatalogApi.query(request(prefs, query), DoubanTrailerUrlResult.serializer())
                    .url
            }.getOrNull()?.ifBlank { null }
        }

    /** 预告片 op 不碰媒体库 / 源配置：sources 空、dir 空即可。 */
    private fun request(prefs: DiscoverPrefs, query: JsonObject) = CatalogRequest(
        dir = "",
        sources = emptyList(),
        query = query,
        tmdbKey = prefs.tmdbApiKey.trim(),
        proxy = prefs.tmdbProxy.trim(),
    )
}