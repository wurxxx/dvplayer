package com.dvplayer.ui.phone.player

import com.dvplayer.core.AudioInfo
import com.dvplayer.core.AudioTrack
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaInfo
import com.dvplayer.core.PlaySource
import com.dvplayer.core.SubtitleInfo
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 播放页顶栏标题：对齐桌面端 `DisplayTitle` 口径（见 [PlayerUiModelFactory.displayTitle]）。
 *
 * 回归背景：源对未刮削条目 play.title / detail.title 都给空，顶栏原来直接显示
 * 「未命名」；飞牛服务端刮削失败自己写「（未命名）」、核心层兜「(未命名)」，
 * 这些占位标题也要过滤，剧集改用「剧名 + 第 N 集」拼装。
 */
class PlayerUiModelFactoryTest {

    private fun play(title: String) = PlaySource(
        itemId = "fnos:1",
        title = title,
        url = "http://nas.test/v/api/v1/media/range/x",
    )

    private fun titleOf(
        playTitle: String,
        detailTitle: String? = null,
        seriesTitle: String? = null,
        episodes: List<PlayerEpisode> = emptyList(),
        currentEpisodeNumber: Int? = null,
    ): String = PlayerUiModelFactory.from(
        detail = detailTitle?.let {
            MediaDetail(id = "fnos:1", title = it, kind = "episode")
        },
        play = play(playTitle),
        info = null,
        sourceName = "测试源",
        sourceKind = "fnos",
        episodes = episodes,
        seriesTitle = seriesTitle,
        currentEpisodeNumber = currentEpisodeNumber,
    ).title

    @Test
    fun `真标题直接用`() {
        assertEquals("漫长的季节", titleOf("漫长的季节"))
        // play.title 是占位时退 detail.title。
        assertEquals("漫长的季节", titleOf("（未命名）", "漫长的季节"))
    }

    @Test
    fun `未命名未知占位被过滤`() {
        // 飞牛全角括号 / 核心半角括号 / 裸「未命名」：都不算数，也不许再顶出来。
        assertEquals("正在播放", titleOf("（未命名）"))
        assertEquals("正在播放", titleOf("(未命名)"))
        assertEquals("正在播放", titleOf("未知"))
    }

    @Test
    fun `play与detail都空时按剧名集号拼装`() {
        // 未刮削条目：两条标题都空。有剧名和当前集 → 「剧名  第 N 集」。
        assertEquals(
            "漫长的季节  第 3 集",
            titleOf("", "", seriesTitle = "漫长的季节", currentEpisodeNumber = 3),
        )
        // 没有剧名（单集 / 电影入口）：集号标签也比占位强。
        assertEquals("第 3 集", titleOf("", "", currentEpisodeNumber = 3))
    }

    @Test
    fun `剧集拼剧名集号而不是集自己的标题`() {
        // 桌面端口径：有剧名就拼，哪怕集有真标题（分集名在选集面板里看）。
        assertEquals(
            "漫长的季节  第 3 集",
            titleOf("旧案重提", null, seriesTitle = "漫长的季节", currentEpisodeNumber = 3),
        )
        // 选集列表里当前那条的「第 N 集」优先于集号参数。
        assertEquals(
            "漫长的季节  第 3 集",
            titleOf(
                "", null, seriesTitle = "漫长的季节",
                episodes = listOf(
                    PlayerEpisode(id = "e2", title = "第 2 集", duration = ""),
                    PlayerEpisode(id = "e3", title = "第 3 集", duration = "", current = true),
                ),
            ),
        )
    }

    @Test
    fun `最终兜底是正在播放`() {
        // 没标题、没剧名、没集号：桌面端同一文案，不再显示「未命名」。
        assertEquals("正在播放", titleOf(""))
        // 剧名自己是占位时不参与拼装。
        assertEquals(
            "正在播放",
            titleOf("", "", seriesTitle = "（未命名）", currentEpisodeNumber = null),
        )
    }

    @Test
    fun `直播频道名不受拼装影响`() {
        // 直播没有选集 / 剧名：频道名照用。
        assertEquals("CCTV-1", titleOf("CCTV-1"))
        // 直播标题为空时也有兜底。
        assertEquals("正在播放", titleOf(""))
    }

    // —— 选项第二行说明（item 224）——

    private fun modelOf(info: MediaInfo?, streams: PlaySource = play("片名")) =
        PlayerUiModelFactory.from(
            detail = null,
            play = streams,
            info = info,
            sourceName = "测试源",
            sourceKind = "fnos",
        )

    @Test
    fun `音轨detail组合编码与声道`() {
        val model = modelOf(
            MediaInfo(
                audios = listOf(
                    AudioInfo(language = "chi", title = "国语音轨", codec = "DTS", channels = 6),
                    AudioInfo(language = "eng", codec = "AAC", channels = 2),
                ),
            ),
        )
        // 语言在轨名里，detail 只放编码 / 声道这类详情。
        assertEquals("DTS · 5.1", model.audios[0].detail)
        assertEquals("AAC · 2.0", model.audios[1].detail)
    }

    @Test
    fun `音轨编码照用服务器表规整名`() {
        // item 251（对齐桌面端）：工厂路径的编码始终取服务器表（规整名如
        // 「DTS-HD MA」，不编内核名）；起播后内核轨路径在
        // TrackLabels.audioDetail 里同样服务器表优先、内核 ffmpeg 名兜底，
        // 同一条音轨起播前后的 detail 才一致。
        val model = modelOf(
            MediaInfo(
                audios = listOf(
                    AudioInfo(language = "chi", title = "国语音轨", codec = "DTS-HD MA", channels = 6),
                ),
            ),
        )
        assertEquals("DTS-HD MA · 5.1", model.audios[0].detail)
    }

    @Test
    fun `音轨detail没有字段时为空不占位`() {
        val model = modelOf(
            MediaInfo(
                audios = listOf(AudioInfo(language = "chi", title = "国语音轨")),
            ),
        )
        // 不写「未提供」占位；detail 为空时面板不画第二行。
        assertEquals("", model.audios[0].detail)
    }

    @Test
    fun `无服务器表时按播放源流信息拼detail`() {
        val model = modelOf(
            null,
            streams = play("片名").copy(
                audioStreams = listOf(
                    AudioTrack(guid = "a1", language = "chi", codec = "AC3", profile = "Dolby", channels = 6),
                ),
            ),
        )
        assertEquals("AC3 · Dolby · 5.1", model.audios[0].detail)
    }

    @Test
    fun `字幕detail组合格式与标记`() {
        val model = modelOf(
            MediaInfo(
                subtitles = listOf(
                    SubtitleInfo(language = "chi", title = "简体中文", codec = "PGS", isBitmap = true),
                    SubtitleInfo(language = "eng", format = "SRT", isExternal = true),
                    SubtitleInfo(language = "jpn", title = "日语"),
                ),
            ),
        )
        // subtitles 第 0 项是「关闭字幕」，真实字幕从第 1 项起。
        assertEquals("PGS · 图形", model.subtitles[1].detail)
        assertEquals("SRT · 外挂", model.subtitles[2].detail)
        assertEquals("", model.subtitles[3].detail)
    }
}
