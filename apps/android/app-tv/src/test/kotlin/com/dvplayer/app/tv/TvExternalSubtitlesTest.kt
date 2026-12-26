package com.dvplayer.app.tv

import com.dvplayer.core.SubtitleTrack
import com.dvplayer.player.TrackInfo
import com.dvplayer.player.TrackKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 服务端外挂字幕面板行合成规则单测（[TvExternalSubtitles] 纯函数）：
 * 口径照手机端 ExternalSubtitleRulesTest——外挂、带直链、内核没报出来的才合成；
 * 行 id 与 subtitleStreams 下标互逆。
 */
class TvExternalSubtitlesTest {

    private fun track(
        guid: String,
        language: String? = "zh",
        isExternal: Boolean = true,
        url: String? = "http://x/$guid.srt",
    ) = SubtitleTrack(guid = guid, language = language, isExternal = isExternal, url = url)

    @Test
    fun `只合成外挂带直链且内核未报出的轨`() {
        val streams = listOf(
            track("a"),                                  // 合成
            track("b"),                                  // 内核已报出
            track("c", isExternal = false, url = null),  // 内嵌轨：不合成
            track("d", url = ""),                        // 无直链：不合成
            track("e", url = null),                      // 无直链：不合成
        )
        val eligible = TvExternalSubtitles.eligible(streams, setOf("http://x/b.srt"))
        // 保留 subtitleStreams 下标（行 id 用它生成）
        assertEquals(listOf(0), eligible.map { it.first })
        assertEquals("http://x/a.srt", eligible[0].second.url)
    }

    @Test
    fun `全部被内核报出时不再合成`() {
        val streams = listOf(track("a"), track("b"))
        val eligible = TvExternalSubtitles.eligible(streams, setOf("http://x/a.srt", "http://x/b.srt"))
        assertEquals(emptyList<Pair<Int, SubtitleTrack>>(), eligible)
    }

    @Test
    fun `行id与下标互逆`() {
        assertEquals("external:3", TvExternalSubtitles.trackId(3))
        assertEquals(3, TvExternalSubtitles.streamIndex("external:3"))
    }

    @Test
    fun `内核轨id与关字幕不解析为外挂行`() {
        assertNull(TvExternalSubtitles.streamIndex("2"))
        assertNull(TvExternalSubtitles.streamIndex("no"))
        assertNull(TvExternalSubtitles.streamIndex("external:abc"))
    }

    @Test
    fun `选中外挂合成行或内核已报出的外挂轨都能找回外挂直链`() {
        val streams = listOf(track("a"), track("b"))
        // 合成行：按 external:<下标> 从 subtitleStreams 取直链。
        assertEquals(
            "http://x/b.srt",
            TvExternalSubtitles.urlForSelection("external:1", emptyList(), streams),
        )
        // 内核已报出的外挂轨（mpv external-filename / Media3 SubtitleConfiguration id）。
        val kernel = listOf(
            TrackInfo(
                id = "text:0:0",
                kind = TrackKind.SUB,
                title = "b.srt",
                external = true,
                externalFilename = "http://x/b.srt",
            ),
            TrackInfo(id = "1", kind = TrackKind.SUB, title = "ENG"),
        )
        assertEquals(
            "http://x/b.srt",
            TvExternalSubtitles.urlForSelection("text:0:0", kernel, streams),
        )
        assertNull(TvExternalSubtitles.urlForSelection("1", kernel, streams))
        assertNull(TvExternalSubtitles.urlForSelection("no", kernel, streams))
        assertNull(TvExternalSubtitles.urlForSelection("external:9", kernel, streams))
    }

    @Test
    fun `纯外挂源合成行且选中态凭挂起直链`() {
        val streams = listOf(track("a", language = "zh-CN"))
        val eligible = TvExternalSubtitles.eligible(streams, emptySet())

        val idle = buildSubtitleRows(emptyList(), eligible, pendingExternalSubtitleUrl = null)
        assertEquals(1, idle.size)
        assertEquals("external:0", idle[0].id)
        assertEquals(false, idle[0].selected)
        assertTrue(idle[0].title.startsWith("中文"))

        val pending = buildSubtitleRows(emptyList(), eligible, "http://x/a.srt")
        assertEquals(true, pending[0].selected)

        // 挂起的直链对不上（内核没报这条）：合成行不显示选中
        val other = buildSubtitleRows(emptyList(), eligible, "http://x/other.srt")
        assertEquals(false, other[0].selected)
    }

    @Test
    fun `内核行在前外挂合成行在后且统一编号`() {
        val kernel = listOf(
            TrackInfo(id = "1", kind = TrackKind.SUB, title = "", language = "zh-CN", selected = true),
        )
        val streams = listOf(track("a", language = "zh-CN"))
        val eligible = TvExternalSubtitles.eligible(streams, emptySet())

        val rows = buildSubtitleRows(kernel, eligible, pendingExternalSubtitleUrl = null)
        assertEquals(listOf("1", "external:0"), rows.map { it.id })
        // 两条都叫中文：统一编号补序号区分，内核行选中态照内核报
        assertTrue(rows[0].title != rows[1].title)
        assertTrue(rows[0].selected)
        assertEquals(false, rows[1].selected)
    }
}