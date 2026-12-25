package com.dvplayer.player

import org.junit.Assert.assertEquals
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
}