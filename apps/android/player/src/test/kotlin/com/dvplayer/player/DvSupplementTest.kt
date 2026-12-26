package com.dvplayer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DV 补判动作（[DvSupplement]）的分支测试。
 *
 * 回归背景（真机实测）：补判读到 P5 而 hwdec 已是 no（起播前探测已切软解）时，
 * 旧文案打「保持硬解」，与实际行为（保持软解）相反，误导现场排查。
 * 现在按实际解码状态分支：已是软解就说保持软解，与 profile 无关。
 */
class DvSupplementTest {

    @Test
    fun `P5 已是软解时保持软解`() {
        // 起播前本地 / 远端探测命中 P5 已切软解，补判只是确认——动作是保持。
        assertEquals(DvSupplement.Action.KEEP_SOFT, DvSupplement.decide(5, "no"))
    }

    @Test
    fun `P7 P8 已是软解时也说保持软解`() {
        // 用户手切软解后补判读到 P7 / P8：文案同样不能对着软解说「保持硬解」。
        assertEquals(DvSupplement.Action.KEEP_SOFT, DvSupplement.decide(7, "no"))
        assertEquals(DvSupplement.Action.KEEP_SOFT, DvSupplement.decide(8, "no"))
    }

    @Test
    fun `P5 在硬解上时切软解`() {
        assertEquals(DvSupplement.Action.SWITCH_SOFT, DvSupplement.decide(5, "mediacodec"))
        assertEquals(
            DvSupplement.Action.SWITCH_SOFT,
            DvSupplement.decide(5, "mediacodec,auto-safe"),
        )
    }

    @Test
    fun `P5 属性读不到时仍尝试切软解`() {
        // hwdec 读不到（null）按硬解对待：P5 宁可再切一次，不能留在硬解上偏色。
        assertEquals(DvSupplement.Action.SWITCH_SOFT, DvSupplement.decide(5, null))
    }

    @Test
    fun `P7 P8 在硬解上时保持硬解`() {
        // P7 / P8 不为正确性切软解；呈现走 SDR tone-map。
        assertEquals(DvSupplement.Action.KEEP_HWDEC, DvSupplement.decide(7, "mediacodec"))
        assertEquals(DvSupplement.Action.KEEP_HWDEC, DvSupplement.decide(8, "auto-safe"))
    }

    @Test
    fun `仅 embed 下的 P7 关闭软件回退`() {
        // P7 双轨 EL 无法在同一 Surface 硬解：embed 下若软件回退会起 EL 软解，
        // 把 BL 卡在配对 filter 里；关掉回退让 EL 置 force_eof，配合 mpv 0002
        // 不建 pair、只渲 BL（EOF 本身不会放行上游 pair）。其余组合保持默认回退。
        assertTrue(DvSupplement.embedDisablesSoftwareFallback(embed = true, profile = 7))
        assertFalse(DvSupplement.embedDisablesSoftwareFallback(embed = true, profile = 5))
        assertFalse(DvSupplement.embedDisablesSoftwareFallback(embed = true, profile = 8))
        assertFalse(DvSupplement.embedDisablesSoftwareFallback(embed = true, profile = null))
        assertFalse(DvSupplement.embedDisablesSoftwareFallback(embed = false, profile = 7))
    }
}