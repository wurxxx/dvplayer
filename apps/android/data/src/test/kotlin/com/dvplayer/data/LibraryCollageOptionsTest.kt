package com.dvplayer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryCollageOptionsTest {
    @Test
    fun `collage is on by default and unknown styles fall back safely`() {
        // 参考图 ref-my-media-collections.png 就是这个样式：默认开启，
        // 关闭需要用户在设置里显式关掉（存 false）。
        assertTrue(LibraryCollageOptions().enabled)
        assertEquals(LibraryCollageStyle.Slice, LibraryCollageOptions().style)
        assertEquals(LibraryCollageStyle.Slice, LibraryCollageStyle.fromStored(null))
        assertEquals(LibraryCollageStyle.Slice, LibraryCollageStyle.fromStored("unsupported"))
        assertEquals(LibraryCollageStyle.Tilt, LibraryCollageStyle.fromStored("tilt"))
    }

    @Test
    fun `all seventeen style ids stay stable and selectable`() {
        val expected = listOf(
            "slice", "tilt", "cinemaGallery", "diagonalHero", "auroraFan",
            "cinemaSlash", "editorialCinema", "infinityWall", "vintageFilm",
            "mirrorCinema", "tripleScreen", "memoryAlbum", "comicPanels",
            "collectorStack", "hexaMosaic", "orbitCinema", "isometricGrid",
        )
        assertEquals(expected, LibraryCollageStyle.entries.map { it.storedValue })
        assertTrue(LibraryCollageStyle.entries.all { it.label.isNotBlank() })
        assertEquals("斜切色幕", LibraryCollageStyle.Slice.label)
        assertEquals("经典斜影", LibraryCollageStyle.Tilt.label)
        assertTrue(LibraryCollageStyle.entries.all {
            it.posterCount in 0..21 && it.backdropCount in 0..20 &&
                it.posterCount + it.backdropCount > 0
        })
    }

    @Test
    fun `cover cache separates servers style content and connection generations`() {
        val original = LibraryCoverKey("one", "movies", "电影", LibraryCollageStyle.Slice,
            listOf("poster"), listOf("backdrop"), 1, 0)
        for (changed in listOf(
            original.copy(sourceId = "two"),
            original.copy(libraryId = "shows"),
            original.copy(title = "新电影"),
            original.copy(style = LibraryCollageStyle.Tilt),
            original.copy(posters = listOf("new-poster")),
            original.copy(backdrops = listOf("new-backdrop")),
            original.copy(revision = 2),
            original.copy(refreshGeneration = 1),
        )) {
            assertNotEquals(original, changed)
        }
        assertEquals(original, original.copy())
    }

    @Test
    fun `poster sampling is bounded distinct and preserves order`() {
        assertEquals(emptyList<String>(), collageArtPaths(listOf("", " "), 8))
        assertEquals(listOf("one"), collageArtPaths(listOf("one", "one"), 8))
        assertEquals((1..8).map { "$it" }, collageArtPaths(listOf(" ", "1") + (1..100).map { "$it" }, 8))
    }

    @Test
    fun `three slot fallback keeps posters first and fills gaps with backdrops`() {
        // 海报够三格：backdrop 不进场。
        assertEquals(listOf("p1", "p2", "p3"),
            libraryFallbackArts(listOf("p1", "p2", "p3"), listOf("b1", "b2")))
        // 海报不足：backdrop 补位（PR #25 拆两列后一度丢掉的行为）。
        assertEquals(listOf("p1", "b1", "b2"),
            libraryFallbackArts(listOf("p1"), listOf("b1", "b2", "b3")))
        // 一张海报都没有：全部由 backdrop 补。
        assertEquals(listOf("b1", "b2", "b3"),
            libraryFallbackArts(emptyList(), listOf("b1", "b2", "b3")))
        // 重复图不重复占格（海报与 backdrop 可能来自同一条目）。
        assertEquals(listOf("p1", "p2", "b2"),
            libraryFallbackArts(listOf("p1", "p2"), listOf("p1", "b2")))
        // 空白路径跳过；两列都空返回空表，调用方据此走渐变占位。
        assertEquals(listOf("p1"), libraryFallbackArts(listOf("p1", " "), listOf("")))
        assertEquals(emptyList<String>(), libraryFallbackArts(emptyList(), emptyList()))
        // 最多三格，多余的截掉。
        val filled = libraryFallbackArts((1..10).map { "p$it" }, (1..10).map { "b$it" })
        assertEquals(listOf("p1", "p2", "p3"), filled)
    }

    fun `title fitting keeps surrogate pairs and combining characters intact`() {
        val measure: (String) -> Float = { it.codePointCount(0, it.length).toFloat() }
        assertEquals("电影", ellipsizeLibraryTitle("电影", 2f, measure))
        assertEquals("🍿…", ellipsizeLibraryTitle("🍿电影", 2f, measure))
        assertEquals("…", ellipsizeLibraryTitle("e\u0301abc", 2f, measure))
        assertEquals("e\u0301…", ellipsizeLibraryTitle("e\u0301abc", 3f, measure))
        assertEquals("", ellipsizeLibraryTitle("电影", 0f, measure))
        assertEquals("", ellipsizeLibraryTitle("电影", 0.5f, measure))
    }

    @Test
    fun `long titles are fitted with bounded measurement work`() {
        var measurements = 0
        val shown = ellipsizeLibraryTitle("电影".repeat(5000), 20f) {
            measurements++
            it.length.toFloat()
        }
        assertEquals(20, shown.length)
        assertTrue(shown.endsWith("…"))
        assertTrue(measurements < 20)
    }
}
