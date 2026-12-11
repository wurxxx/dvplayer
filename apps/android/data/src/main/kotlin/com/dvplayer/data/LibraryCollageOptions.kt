package com.dvplayer.data

import java.text.BreakIterator
import java.util.Locale

enum class LibraryCollageStyle(
    val storedValue: String,
    val label: String,
    val posterCount: Int,
    val backdropCount: Int,
) {
    Slice("slice", "斜切色幕", 9, 0),
    Tilt("tilt", "经典斜影", 9, 0),
    CinemaGallery("cinemaGallery", "光影长廊", 6, 2),
    DiagonalHero("diagonalHero", "锋芒", 1, 1),
    AuroraFan("auroraFan", "流光叠影", 0, 4),
    CinemaSlash("cinemaSlash", "银幕裂变", 6, 0),
    EditorialCinema("editorialCinema", "电影杂志", 6, 2),
    InfinityWall("infinityWall", "无限长廊", 8, 0),
    VintageFilm("vintageFilm", "胶片时代", 5, 3),
    MirrorCinema("mirrorCinema", "镜面影院", 6, 0),
    TripleScreen("tripleScreen", "三联巨幕", 3, 1),
    MemoryAlbum("memoryAlbum", "时光相册", 0, 7),
    ComicPanels("comicPanels", "漫画分镜", 1, 6),
    CollectorStack("collectorStack", "典藏书架", 8, 2),
    HexaMosaic("hexaMosaic", "蜂巢万象", 21, 3),
    OrbitCinema("orbitCinema", "星环影院", 7, 6),
    IsometricGrid("isometricGrid", "等距画廊", 0, 20);

    companion object {
        fun fromStored(value: String?): LibraryCollageStyle =
            entries.firstOrNull { it.storedValue == value } ?: Slice
    }
}

/**
 * 合集卡默认开启：参考图 `ref-my-media-collections.png` 就是「左侧色块 + 库名 +
 * 右侧斜切海报拼贴」。不打开这个开关，卡片只能退回三格海报，和参考图不一致。
 *
 * 用户在设置里关掉仍然生效（存的是 false）。
 */
data class LibraryCollageOptions(
    val enabled: Boolean = true,
    val style: LibraryCollageStyle = LibraryCollageStyle.Slice,
)

data class LibraryCoverKey(
    val sourceId: String,
    val libraryId: String,
    val title: String,
    val style: LibraryCollageStyle,
    val posters: List<String>,
    val backdrops: List<String>,
    val revision: Int,
    val refreshGeneration: Int,
    val templateVersion: Int = 3,
)

internal fun collageArtPaths(paths: List<String>, limit: Int): List<String> =
    paths.asSequence().filter(String::isNotBlank).distinct().take(limit).toList()

/**
 * 库卡「三格回退」的取图：拼贴没生成 / 没启用时，卡片用前几张图拼三格。
 *
 * PR #25 把素材拆成 posters / backdrops 两列后，三格一度只吃海报，海报不足
 * 3 张的库兜底卡会缺格。这里恢复补位口径：先放海报，不足再用 backdrop 补，
 * 跳过空白与重复图，最多 [slots] 格。两列都空时返回空表，调用方走渐变占位。
 */
fun libraryFallbackArts(
    posters: List<String>,
    backdrops: List<String>,
    slots: Int = 3,
): List<String> {
    if (slots <= 0) return emptyList()
    val arts = ArrayList<String>(slots)
    fun addFrom(paths: List<String>) {
        for (path in paths) {
            if (arts.size == slots) return
            if (path.isNotBlank() && !arts.contains(path)) arts.add(path)
        }
    }
    addFrom(posters)
    addFrom(backdrops)
    return arts
}

/**
 * Plex 统一回退图判据（三端同一口径）：「拼贴未启用 + plex」才显示品牌回退图。
 *
 * 不能用「封面 key 为空」当判据：connecting / reconnecting / 源未就绪时 key
 * 也为空，拼贴开着也会闪过回退图；macOS（!collage.enabled）与 Windows
 * （!options.Enabled）就是这个口径。
 */
fun usePlexLibraryFallback(collageEnabled: Boolean, sourceKind: String?): Boolean =
    !collageEnabled && sourceKind.equals("plex", ignoreCase = true)

internal fun ellipsizeLibraryTitle(
    title: String,
    maxWidth: Float,
    measure: (String) -> Float,
): String {
    if (maxWidth <= 0f) return ""
    if (measure(title) <= maxWidth) return title
    val ellipsis = "…"
    if (measure(ellipsis) > maxWidth) return ""
    val characters = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(title) }
    // Binary search the character boundaries: long server-provided names remain bounded.
    val boundaries = mutableListOf(0)
    var next = characters.next()
    while (next != BreakIterator.DONE) {
        boundaries += next
        next = characters.next()
    }
    var low = 0
    var high = boundaries.lastIndex
    while (low < high) {
        val middle = (low + high + 1) / 2
        if (measure(title.substring(0, boundaries[middle]) + ellipsis) <= maxWidth) {
            low = middle
        } else {
            high = middle - 1
        }
    }
    return title.substring(0, boundaries[low]) + ellipsis
}
