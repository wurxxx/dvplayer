package com.dvplayer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 音轨 / 字幕标签。
 *
 * 回归重点来自真机：飞牛把音轨语言写成 `zz-unknown`、标题写「国语音轨」
 * 「粤语音轨」，结果详情页「选择音轨」弹窗两条都显示成 `zz-unknown`。
 */
class TrackLabelsTest {

    @Test
    fun `未知语言码不算语言名`() {
        // 飞牛给的是 `zz-unknown`，核心只把 `und` / `unknown` 当没识别出来。
        assertEquals(null, TrackLabels.languageName("zz-unknown"))
        assertEquals(null, TrackLabels.languageName("zz"))
        assertEquals(null, TrackLabels.languageName("und"))
        assertEquals(null, TrackLabels.languageName("unknown"))
        assertEquals(null, TrackLabels.languageName(""))
        assertEquals(null, TrackLabels.languageName(null))
    }

    @Test
    fun `国语粤语算中文轨`() {
        // 「国语音轨」「粤语音轨」是这类片源的常见写法，都含中文但不是关键词。
        assertTrue(TrackLabels.isChinese(null, "国语音轨"))
        assertTrue(TrackLabels.isChinese(null, "粤语音轨"))
        assertTrue(TrackLabels.isChinese("zz-unknown", "国语"))
        assertTrue(TrackLabels.isChinese(null, "普通话"))
        assertTrue(TrackLabels.isChinese(null, "中文字幕"))
    }

    @Test
    fun `中文标题优先于未知语言码`() {
        // 真机那条：语言码是 zz-unknown，标题是国语音轨。
        assertEquals("国语音轨", TrackLabels.audioName("zz-unknown", "国语音轨", "AC3"))
        assertEquals("粤语音轨", TrackLabels.audioName("zz-unknown", "粤语音轨", "AC3"))
    }

    @Test
    fun `未知语言码不该露给用户`() {
        // 没有标题时至少别显示 zz-unknown，退到编码。
        val name = TrackLabels.audioName("zz-unknown", null, "AC3")
        assertFalse(name.contains("zz"))
        assertEquals("AC3", name)
    }

    @Test
    fun `语言码归一化成中文名`() {
        assertEquals("英语", TrackLabels.audioName("eng", null, "AAC"))
        assertEquals("中文", TrackLabels.audioName("chi", null, "AAC"))
        assertEquals("日语", TrackLabels.audioName("jpn", null, "AAC"))
        // 已经是中文名就原样用。
        assertEquals("英语", TrackLabels.audioName("英语", null, "AAC"))
    }

    @Test
    fun `没有语言也没有标题时退到编码再退到默认`() {
        assertEquals("DTS", TrackLabels.audioName(null, null, "DTS"))
        assertEquals("默认", TrackLabels.audioName(null, null, null))
    }

    @Test
    fun `同名音轨补序号`() {
        val labels = TrackLabels.audioLabels(
            listOf(
                Triple("zz-unknown", "国语音轨", "AC3"),
                Triple("zz-unknown", "国语音轨", "AC3"),
            ),
        )
        assertEquals(listOf("国语音轨 1", "国语音轨 2"), labels)
    }

    @Test
    fun `不同名音轨不补序号`() {
        val labels = TrackLabels.audioLabels(
            listOf(
                Triple("zz-unknown", "国语音轨", "AC3"),
                Triple("zz-unknown", "粤语音轨", "AC3"),
            ),
        )
        assertEquals(listOf("国语音轨", "粤语音轨"), labels)
    }

    @Test
    fun `编码标签不算标题`() {
        assertTrue(TrackLabels.isCodecLabel("DTS"))
        assertTrue(TrackLabels.isCodecLabel("HDMV PGS_SUBTITLE"))
        assertFalse(TrackLabels.isCodecLabel("国语音轨"))
    }

    @Test
    fun `字幕标签带简繁`() {
        assertEquals("中文 · 简体", TrackLabels.subtitleLabel("chi", "简体中文"))
        assertEquals("中文 · 繁体", TrackLabels.subtitleLabel("chi", "繁体中文"))
        assertEquals("英语", TrackLabels.subtitleLabel("eng", null))
    }

    @Test
    fun `CHS CHT 短标记识别简繁且双语轨标明英语`() {
        assertTrue(TrackLabels.isSimplified("chi", "CHS"))
        assertTrue(TrackLabels.isSimplified("chi", "CHS&ENG"))
        assertTrue(TrackLabels.isTraditional("chi", "CHT"))
        assertTrue(TrackLabels.isTraditional("chi", "CHT&ENG"))
        assertEquals("中文 · 简体", TrackLabels.subtitleLabel("chi", "CHS"))
        assertEquals("中文 · 繁体", TrackLabels.subtitleLabel("chi", "CHT"))
        assertEquals("中文 · 简体 + 英语", TrackLabels.subtitleLabel("chi", "CHS&ENG"))
        assertEquals("中文 · 繁体 + 英语", TrackLabels.subtitleLabel("chi", "CHT&ENG"))
    }

    @Test
    fun `声道数转习惯叫法`() {
        // 音轨选项第二行说明：播放页两条映射路径共用这份格式。
        assertEquals("5.1", TrackLabels.channelsLabel(6))
        assertEquals("7.1", TrackLabels.channelsLabel(8))
        assertEquals("2.0", TrackLabels.channelsLabel(2))
        assertEquals("1.0", TrackLabels.channelsLabel(1))
        assertEquals("4ch", TrackLabels.channelsLabel(4))
        // null / 0 = 源没给，不显示。
        assertEquals(null, TrackLabels.channelsLabel(null))
        assertEquals(null, TrackLabels.channelsLabel(0))
    }

    @Test
    fun `音轨编码来源服务器表优先内核兜底`() {
        // 对齐桌面端：服务器轨道表的规整名优先；服务器表缺失才退
        // 内核的 ffmpeg 名。旧口径（内核优先）会让起播前后同一条音轨翻名。
        assertEquals("DTS-HD MA", TrackLabels.audioCodec("DTS-HD MA", "dts"))
        // 服务器表 codec 空串视同缺失，退内核。
        assertEquals("dts", TrackLabels.audioCodec("", "dts"))
        assertEquals("dts", TrackLabels.audioCodec("   ", "dts"))
        assertEquals("dts", TrackLabels.audioCodec(null, "dts"))
        // 两边都没有就不显示编码。
        assertEquals(null, TrackLabels.audioCodec(null, null))
        assertEquals(null, TrackLabels.audioCodec("", ""))
    }

    @Test
    fun `同一条音轨起播前后detail一致`() {
        // 起播前（工厂路径）：只有服务器表，没有内核来源。
        val beforeStart = TrackLabels.audioDetail(
            serverCodec = "DTS-HD MA", profile = "MHA",
            channels = 6, layout = "L R C LFE Lb Rb",
        )
        // 起播后（内核轨路径）：内核给 ffmpeg 名 `dts`，服务器表给规整名。
        val afterStart = TrackLabels.audioDetail(
            serverCodec = "DTS-HD MA", kernelCodec = "dts", profile = "MHA",
            channels = 6, layout = "L R C LFE Lb Rb",
        )
        // 同一条音轨起播前后 detail 必须一致，不能从「DTS-HD MA」翻成「dts」。
        assertEquals(beforeStart, afterStart)
        assertTrue(afterStart.startsWith("DTS-HD MA"))
        // 服务器表缺失（本地源）时退内核名。
        assertEquals("dts · 2.0", TrackLabels.audioDetail(serverCodec = null, kernelCodec = "dts", channels = 2))
        // 外挂标记：内核轨路径传了才渲染；工厂路径不传、不渲染（三端现状，另案）。
        assertEquals("DTS · 外挂", TrackLabels.audioDetail(serverCodec = "DTS", external = true))
        assertEquals("DTS", TrackLabels.audioDetail(serverCodec = "DTS", external = false))
    }
}
