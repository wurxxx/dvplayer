package com.dvplayer.ui.phone.player

import com.dvplayer.core.AudioInfo
import com.dvplayer.core.AudioTrack
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaInfo
import com.dvplayer.core.PlaySource
import com.dvplayer.core.SubtitleInfo
import com.dvplayer.core.VideoInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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

    // —— 切集标题：切集意图确定即更新，不等 load ——
    //
    // 回归背景：切集时旧会话即关、准备态立即顶上来，顶栏标题原来用起播时
    // intent 带入的旧集标题，新集名要等 load() 完成才到——从第 1 集放、
    // 自动切 2/3 集，切的瞬间顶栏一直显示第 1 集。现在切集意图一确定就用
    // 当前选集表现拼新标题。

    private val seriesEpisodes = listOf(
        PlayerEpisode(id = "e1", title = "第 1 集", duration = "", current = true),
        PlayerEpisode(id = "e2", title = "第 2 集", duration = ""),
        PlayerEpisode(id = "e3", title = "第 3 集", duration = ""),
    )

    @Test
    fun `季内按选集顺序播放且仅末集续播下一季`() {
        fun next(current: String, target: String? = null, container: String? = null) =
            PlayerUiModelFactory.from(
                detail = MediaDetail(current, "分集", "episode", nextItemId = target),
                play = play("分集").copy(itemId = current),
                info = null,
                sourceName = "测试源",
                sourceKind = "custom",
                episodes = seriesEpisodes.map { it.copy(current = it.id == current) },
                containerNextItemId = container,
            ).nextItemId

        val seasonTwo = "source:encoded-next"
        assertEquals("e2", next("e1", seasonTwo))
        assertEquals(seasonTwo, next("e3", seasonTwo))
        assertEquals(seasonTwo, next("e3", container = seasonTwo))
        assertNull(next("unknown", container = seasonTwo))
        assertNull(next("e3", "e3"))
        assertNull(next("e3"))
    }

    /** 正在播第 [current] 集的模型：剧名「漫长的季节」，选集表三条。 */
    private fun seriesModel(current: String = "e1"): PlayerUiModel =
        PlayerUiModelFactory.from(
            detail = MediaDetail(id = current, title = "旧案重提", kind = "episode"),
            play = play("旧案重提").copy(itemId = current),
            info = null,
            sourceName = "测试源",
            sourceKind = "fnos",
            seriesTitle = "漫长的季节",
            episodes = seriesEpisodes.map {
                if (it.id == current) it.copy(current = true) else it.copy(current = false)
            },
        )

    @Test
    fun `切集标题用剧名加目标集标签`() {
        // 切集意图确定即拼出「剧名  第 2 集」：与顶栏常规拼装同口径
        // （剧名 + 两空格 + 集标签），不等新集 load。
        assertEquals(
            "漫长的季节  第 2 集",
            PlayerUiModelFactory.episodeSwitchTitle(seriesModel(), "e2"),
        )
        assertEquals(
            "漫长的季节  第 3 集",
            PlayerUiModelFactory.episodeSwitchTitle(seriesModel(), "e3"),
        )
    }

    @Test
    fun `切集标题与新集load完成后的标题一致`() {
        // 时序断言：切集瞬间拼出的标题 == 新集 load 完成后 Ready 页的标题。
        // 提前更新不丢信息，准备态 → 播放页的交接处顶栏也不会二次跳变。
        val switching = PlayerUiModelFactory.episodeSwitchTitle(seriesModel("e1"), "e2")
        val readyEp2 = PlayerUiModelFactory.from(
            detail = MediaDetail(id = "e2", title = "旧案重提", kind = "episode"),
            play = play("旧案重提").copy(itemId = "e2"),
            info = null,
            sourceName = "测试源",
            sourceKind = "fnos",
            seriesTitle = "漫长的季节",
            episodes = seriesEpisodes.map { it.copy(current = it.id == "e2") },
        )
        assertEquals(readyEp2.title, switching)
        // 模型上的剧名就是拼装来源（回归时钉住字段映射）。
        assertEquals("漫长的季节", readyEp2.seriesTitle)
    }

    @Test
    fun `无剧名时切集标题只摆集标签`() {
        // 新集自己的 play.title 要等 load 才有，先不猜：有集标签就摆集标签。
        val model = PlayerUiModelFactory.from(
            detail = null,
            play = play("旧案重提"),
            info = null,
            sourceName = "测试源",
            sourceKind = "fnos",
            episodes = seriesEpisodes,
        )
        assertEquals("第 2 集", PlayerUiModelFactory.episodeSwitchTitle(model, "e2"))
    }

    @Test
    fun `剧名是刮削占位时不参与切集拼装`() {
        // 「（未命名）」这类占位剧名过滤（与 PlayerTitles.realTitle 同口径），
        // 退回只摆集标签。
        val model = seriesModel().copy(seriesTitle = "（未命名）")
        assertEquals("第 2 集", PlayerUiModelFactory.episodeSwitchTitle(model, "e2"))
    }

    @Test
    fun `目标集不在列表或无模型时拼不出返回null`() {
        // 拼不出由调用方退回原标题（准备态维持原标题），不摆错集名。
        assertNull(PlayerUiModelFactory.episodeSwitchTitle(seriesModel(), "e9"))
        assertNull(PlayerUiModelFactory.episodeSwitchTitle(null, "e2"))
        // 电影 / 单集没有选集表：本来也不会切集，拼不出。
        assertNull(PlayerUiModelFactory.episodeSwitchTitle(seriesModel().copy(episodes = emptyList()), "e2"))
    }

    // —— 选项第二行说明 ——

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
        // 对齐桌面端：工厂路径的编码始终取服务器表（规整名如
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

    // —— 媒体信息面板视频区块：逐字段回退 ——
    //
    // 口径同桌面端 InfoPanelContentTests：服务端有值用服务端的、缺的回退内核
    // 探测值（与底部规格条同源）、都没有才保持「未提供」占位。

    /** 服务端快照的视频区块；info 为 null 时全「未提供」（本地播放场景）。 */
    private fun sheetOf(info: MediaInfo?) = modelOf(info).video

    /** 内核探测值全收齐：编码 mpeg4 / 720p24 / 2Mbps / SDR。 */
    private val fullProbe = PlayerVideoProbe(
        codec = "mpeg4",
        width = 1280,
        height = 720,
        frameRate = 24.0,
        bitRate = 2_000_000,
        colorRange = "SDR",
    )

    @Test
    fun `服务端齐全时探测不参与`() {
        // 在线正常路径：服务端字段齐全，探测值再全也不参与，输出逐行不变。
        val server = sheetOf(
            MediaInfo(
                video = VideoInfo(
                    codec = "hevc",
                    profile = "Main 10",
                    width = 3840,
                    height = 2160,
                    frameRate = 23.976,
                    bitRate = 40_000_000,
                    colorRange = "HDR10",
                    bitDepth = 10,
                ),
            ),
        )
        val merged = PlayerUiModelFactory.videoSheetWithProbe(server, fullProbe)
        assertEquals("hevc Main 10", merged.codec)
        assertEquals("3840 × 2160", merged.resolution)
        assertEquals("HDR10", merged.colorRange)
        assertEquals("23.98 fps", merged.frameRate)
        assertEquals("40.0 Mbps", merged.bitRate)
        assertEquals("10 bit", merged.bitDepth)
    }

    @Test
    fun `本地播放无服务端时全字段回退探测`() {
        // 用户实测场景：本地播放没有服务端 mediaInfo，视频区块吃探测值。
        val merged = PlayerUiModelFactory.videoSheetWithProbe(sheetOf(null), fullProbe)
        assertEquals("MPEG4", merged.codec)
        assertEquals("1280 × 720", merged.resolution)
        assertEquals("SDR", merged.colorRange)
        assertEquals("24 fps", merged.frameRate)
        assertEquals("2.0 Mbps", merged.bitRate)
        // 位深没有内核探测源（mpv 不报该属性）：保持占位。
        assertEquals("未提供", merged.bitDepth)
        // 动态范围被探测补上后，warning 行不再出现。
        assertNull(merged.warning)
    }

    @Test
    fun `服务端部分缺失时缺的字段回退探测`() {
        // 逐字段回退的核心：服务端给了的字段保持服务端的，缺的吃探测值。
        val merged = PlayerUiModelFactory.videoSheetWithProbe(
            sheetOf(MediaInfo(video = VideoInfo(codec = "h264", width = 1920, height = 1080))),
            fullProbe,
        )
        assertEquals("h264", merged.codec)
        assertEquals("1920 × 1080", merged.resolution)
        assertEquals("24 fps", merged.frameRate)
        assertEquals("2.0 Mbps", merged.bitRate)
    }

    @Test
    fun `探测为null时原样返回`() {
        // 预览 / 没接内核：合并不生效，面板维持服务端快照。
        val server = sheetOf(null)
        assertSame(server, PlayerUiModelFactory.videoSheetWithProbe(server, null))
    }

    @Test
    fun `探测缺字段时保持占位`() {
        // 内核只报了编码：其余字段维持「未提供」，不编。
        val merged = PlayerUiModelFactory.videoSheetWithProbe(
            sheetOf(null),
            PlayerVideoProbe(codec = "hevc"),
        )
        assertEquals("HEVC", merged.codec)
        assertEquals("未提供", merged.resolution)
        assertEquals("未提供", merged.colorRange)
        assertEquals("未提供", merged.frameRate)
        assertEquals("未提供", merged.bitRate)
        // 色彩范围最终没值：warning 行语义保持。
        assertEquals(
            "源未提供「色彩范围」，动态范围以设备实际输出为准",
            merged.warning,
        )
    }

    @Test
    fun `动态范围服务端优先于探测`() {
        val merged = PlayerUiModelFactory.videoSheetWithProbe(
            sheetOf(MediaInfo(video = VideoInfo(colorRange = "HLG"))),
            fullProbe,
        )
        assertEquals("HLG", merged.colorRange)
        assertNull(merged.warning)
    }

    // —— 准备态占位模型（单屏状态机） ——

    @Test
    fun `占位模型用传入标题`() {
        val model = PlayerUiModelFactory.placeholder("漫长的季节  第 2 集")
        assertEquals("漫长的季节  第 2 集", model.title)
    }

    @Test
    fun `占位模型无标题退正在播放`() {
        // 首次打开 intent 还没带标题 / 空白标题：兜底文案与桌面端一致。
        assertEquals("正在播放", PlayerUiModelFactory.placeholder(null).title)
        assertEquals("正在播放", PlayerUiModelFactory.placeholder("  ").title)
    }

    @Test
    fun `占位模型进度时长为零且无选集`() {
        // 控制条禁用态的判据：时长 0（时间码 0:00）、无选集（选集按钮不出）。
        val model = PlayerUiModelFactory.placeholder("某片")
        assertEquals(0L, model.positionMs)
        assertEquals(0L, model.durationMs)
        assertEquals(0f, model.progress)
        assertTrue(model.episodes.isEmpty())
        assertTrue(model.chips.isEmpty())
    }
}
