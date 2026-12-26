package com.dvplayer.app.tv

import com.dvplayer.core.SubtitleInfo
import com.dvplayer.player.TrackInfo
import com.dvplayer.player.TrackKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 默认字幕选择单测（resolveAutoSubtitle 纯函数）：口径照手机端
 * PlaybackSession.resolveAutoSubtitle——简体 → 繁体 → 任意中文 → 服务器表
 * （外挂轨滤掉后按下标取内核轨）→ 首条中文；无中文可挑返回 null。
 */
class TvAutoSubtitleTest {

    private fun sub(id: String, lang: String? = null, title: String? = null) =
        TrackInfo(id = id, kind = TrackKind.SUB, title = title.orEmpty(), language = lang)

    @Test
    fun `无字幕返回null`() {
        assertNull(resolveAutoSubtitle(emptyList()))
    }

    @Test
    fun `简体优先于繁体与英文`() {
        val tracks = listOf(
            sub("1", lang = "en", title = "English"),
            sub("2", lang = "zh-TW", title = "繁體中文"),
            sub("3", lang = "zh-CN", title = "简体中文"),
        )
        assertEquals("3", resolveAutoSubtitle(tracks)?.id)
    }

    @Test
    fun `无简体时繁体优先`() {
        val tracks = listOf(
            sub("1", lang = "en", title = "English"),
            sub("2", lang = "zh", title = "中文"),
            sub("3", lang = "zh-HK", title = "繁體"),
        )
        assertEquals("3", resolveAutoSubtitle(tracks)?.id)
    }

    @Test
    fun `只有任意中文也能选中`() {
        val tracks = listOf(
            sub("1", lang = "en", title = "English"),
            sub("2", lang = "zh", title = "国语"),
        )
        assertEquals("2", resolveAutoSubtitle(tracks)?.id)
    }

    @Test
    fun `全英文不硬开`() {
        val tracks = listOf(
            sub("1", lang = "en", title = "English"),
            sub("2", lang = "ja", title = "Japanese"),
        )
        assertNull(resolveAutoSubtitle(tracks))
    }

    @Test
    fun `Dune 双语轨默认选中时优先纯简体 CHS`() {
        // 沙丘2：CHS&ENG 是容器默认轨，但默认字幕应落到纯简体 CHS，别选中英双语。
        val tracks = listOf(
            sub("1", lang = "chi", title = "CHS&ENG"),
            sub("2", lang = "chi", title = "CHT&ENG"),
            sub("3", lang = "chi", title = "CHS"),
            sub("4", lang = "chi", title = "CHT"),
            sub("5", lang = "eng", title = "ENG"),
        )
        assertEquals("3", resolveAutoSubtitle(tracks)?.id)
    }

    @Test
    fun `轨上认不出时借服务器表按下标取`() {
        // 原盘 remux：轨只有占位标题、lang 为空，按轨认不出中文；服务器表
        // 下标 1 是中文 → 取内核同下标的轨。
        val tracks = listOf(
            sub("11", title = "HDMV PGS_SUBTITLE"),
            sub("12", title = "HDMV PGS_SUBTITLE"),
        )
        val server = listOf(
            SubtitleInfo(title = "PGS", language = null),
            SubtitleInfo(title = "中文字幕", language = "zh"),
        )
        assertEquals("12", resolveAutoSubtitle(tracks, server)?.id)
    }

    @Test
    fun `服务器表的外挂轨滤掉后下标才对位`() {
        // 服务器表下标 0 是外挂轨（内核轨表里没有它）：滤掉后中文落在下标 0，
        // 对应内核第 1 条轨，不取错。
        val tracks = listOf(
            sub("11", title = "HDMV PGS_SUBTITLE"),
            sub("12", title = "HDMV PGS_SUBTITLE"),
        )
        val server = listOf(
            SubtitleInfo(title = "ass", language = "zh", isExternal = true),
            SubtitleInfo(title = "中文字幕", language = "zh"),
        )
        assertEquals("11", resolveAutoSubtitle(tracks, server)?.id)
    }

    @Test
    fun `服务器表也没有中文返回null`() {
        val tracks = listOf(sub("11", title = "HDMV PGS_SUBTITLE"))
        val server = listOf(SubtitleInfo(title = "English", language = "en"))
        assertNull(resolveAutoSubtitle(tracks, server))
    }
}
