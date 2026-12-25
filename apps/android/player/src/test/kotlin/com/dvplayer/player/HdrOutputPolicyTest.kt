package com.dvplayer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * HDR / DV 输出策略：显示端类型声明优先，拿不到类型时退回峰值亮度口径；
 * DV P5 / P7 / P8 一律 SDR（DV 要经 RPU 整形再 tone map，手机屏不是 DV 屏）。
 */
class HdrOutputPolicyTest {

    private val hdr10Tv = DisplayHdr(
        types = setOf(HdrType.HDR10, HdrType.HLG),
        peakNits = 1000f,
    )
    private val dvTv = DisplayHdr(
        types = setOf(HdrType.HDR10, HdrType.HLG, HdrType.DOLBY_VISION),
        peakNits = 800f,
        hasDolbyVisionDecoder = true,
    )
    private val sdrTv = DisplayHdr(types = emptySet(), peakNits = 250f)
    private val phone = DisplayHdr(types = emptySet(), peakNits = 600f)
    private val brightPhone = DisplayHdr(types = emptySet(), peakNits = 1200f)

    @Test
    fun `HDR10 片在 HDR10 电视直出`() {
        val d = HdrOutputPolicy.decide("pq", null, hdr10Tv, hdrEnabled = true)
        assertTrue(d.passthrough)
        assertEquals("HDR10", d.output)
    }

    @Test
    fun `HDR10 片在 SDR 电视和手机走 SDR tone mapping`() {
        val tv = HdrOutputPolicy.decide("pq", null, sdrTv, hdrEnabled = true)
        assertFalse(tv.passthrough)
        assertEquals("HDR10 → SDR", tv.output)

        val p = HdrOutputPolicy.decide("pq", null, phone, hdrEnabled = true)
        assertFalse(p.passthrough)
        assertEquals("HDR10 → SDR", p.output)
    }

    @Test
    fun `拿不到显示端类型时沿用峰值门槛`() {
        assertTrue(HdrOutputPolicy.decide("pq", null, brightPhone, true).passthrough)
        assertFalse(HdrOutputPolicy.decide("pq", null, phone, true).passthrough)
    }

    @Test
    fun `探测成功但显示端不支持任何 HDR 时不看峰值`() {
        // API 24+ 探测成功、supportedHdrTypes 为空 = 明确的 SDR 屏，不能被峰值误判直出。
        val knownSdr = DisplayHdr(types = emptySet(), peakNits = 1200f, typesKnown = true)
        val d = HdrOutputPolicy.decide("pq", null, knownSdr, hdrEnabled = true)
        assertFalse(d.passthrough)
        assertEquals("HDR10 → SDR", d.output)
        assertFalse(HdrOutputPolicy.canPassthrough(knownSdr, hdrEnabled = true))
    }

    @Test
    fun `HLG 需要显示端支持 HLG`() {
        assertTrue(HdrOutputPolicy.decide("hlg", null, hdr10Tv, true).passthrough)
        assertEquals("HLG", HdrOutputPolicy.decide("hlg", null, hdr10Tv, true).output)

        val onlyHdr10 = DisplayHdr(types = setOf(HdrType.HDR10), peakNits = 1000f)
        val d = HdrOutputPolicy.decide("hlg", null, onlyHdr10, true)
        assertFalse(d.passthrough)
        assertEquals("HLG → SDR", d.output)
    }

    @Test
    fun `DV P5 固定 SDR 即使显示端支持 DV`() {
        val d = HdrOutputPolicy.decide("pq", 5, dvTv, hdrEnabled = true)
        assertFalse(d.passthrough)
        assertEquals("DV P5 → SDR", d.output)
    }

    @Test
    fun `DV P7 P8 在任何显示端都 SDR（DV 需整形后 tone map 到 SDR）`() {
        val d8 = HdrOutputPolicy.decide("pq", 8, hdr10Tv, true)
        assertFalse(d8.passthrough)
        assertEquals("DV P8 → SDR", d8.output)

        val d7 = HdrOutputPolicy.decide("pq", 7, dvTv, true)
        assertFalse(d7.passthrough)
        assertEquals("DV P7 → SDR", d7.output)

        // 非 HDR10 显示端同样 SDR。
        val dSdr = HdrOutputPolicy.decide("pq", 8, sdrTv, true)
        assertFalse(dSdr.passthrough)
        assertEquals("DV P8 → SDR", dSdr.output)
    }

    @Test
    fun `关闭 HDR 直出后一律 SDR`() {
        val d = HdrOutputPolicy.decide("pq", 8, dvTv, hdrEnabled = false)
        assertFalse(d.passthrough)
        assertEquals("SDR", d.output)
        assertFalse(HdrOutputPolicy.canPassthrough(dvTv, hdrEnabled = false))
    }

    @Test
    fun `SDR 片源不触发直出`() {
        val d = HdrOutputPolicy.decide("bt.1886", null, hdr10Tv, true)
        assertFalse(d.passthrough)
        assertEquals("SDR", d.output)
    }

    @Test
    fun `起播前预判：电视能直出，手机不能`() {
        assertTrue(HdrOutputPolicy.canPassthrough(hdr10Tv, hdrEnabled = true))
        assertTrue(HdrOutputPolicy.canPassthrough(dvTv, hdrEnabled = true))
        assertFalse(HdrOutputPolicy.canPassthrough(phone, hdrEnabled = true))
        assertFalse(HdrOutputPolicy.canPassthrough(sdrTv, hdrEnabled = true))
        // 只有 HLG 的电视也算有直出能力（HLG 片源可直出）。
        assertTrue(HdrOutputPolicy.canPassthrough(DisplayHdr(types = setOf(HdrType.HLG), peakNits = 300f), true))
    }

    @Test
    fun `解码器 profile 给出该 profile 的 DV 直出能力`() {
        // 显示端支持 DV + 解码器覆盖 P8：P8 可直出，P5 不行。
        val dvTv = DisplayHdr(
            types = setOf(HdrType.DOLBY_VISION, HdrType.HDR10),
            hasDolbyVisionDecoder = true,
            dvDecoderProfiles = setOf(8),
        )
        assertTrue(dvTv.canOutputDv(8))
        assertFalse(dvTv.canOutputDv(5))
        // 未知 profile 退回有任意 DV 解码器的口径。
        assertTrue(dvTv.canOutputDv(null))
        // 显示端不支持 DV 时任何 profile 都不算。
        val noDvDisplay = dvTv.copy(types = setOf(HdrType.HDR10))
        assertFalse(noDvDisplay.canOutputDv(8))
        // 没有解码器时任何 profile 都不算。
        val noDecoder = dvTv.copy(hasDolbyVisionDecoder = false)
        assertFalse(noDecoder.canOutputDv(8))
    }

    @Test
    fun `Platform CodecProfileLevel 常量映射到 DV profile 号`() {
        // 官方映射（AOSP Utils.cpp getDolbyVisionProfileTable / Codec2Mapper /
        // Media3 MediaCodecUtil.dolbyVisionStringToProfile）。
        assertEquals(4, DisplayHdrProbe.dvProfileOf(16)) // DvheDtr
        assertEquals(5, DisplayHdrProbe.dvProfileOf(32)) // DvheStn
        assertEquals(6, DisplayHdrProbe.dvProfileOf(64)) // DvheDth
        assertEquals(7, DisplayHdrProbe.dvProfileOf(128)) // DvheDtb
        assertEquals(8, DisplayHdrProbe.dvProfileOf(256)) // DvheSt
        assertEquals(9, DisplayHdrProbe.dvProfileOf(512)) // DvavSe
        assertEquals(10, DisplayHdrProbe.dvProfileOf(1024)) // Dvav110
        // 老旧 profile（dvhe.der / dvhe.den / dvav.per / dvav.pen）不再被支持。
        assertNull(DisplayHdrProbe.dvProfileOf(4))
        assertNull(DisplayHdrProbe.dvProfileOf(8))
        assertNull(DisplayHdrProbe.dvProfileOf(1))
        assertNull(DisplayHdrProbe.dvProfileOf(2))
        // 非 DV profile 位（如 HEVC Main10 = 2）不误判。
        assertNull(DisplayHdrProbe.dvProfileOf(3))
        assertNull(DisplayHdrProbe.dvProfileOf(-1))
    }

    @Test
    fun `实际输出标签以 native 生效状态为准`() {
        assertNull(HdrOutputPolicy.outputLabel(null, null, false))
        assertEquals("SDR", HdrOutputPolicy.outputLabel("bt.1886", null, false))
        assertEquals("HDR10", HdrOutputPolicy.outputLabel("pq", null, true))
        assertEquals("HDR10 → SDR", HdrOutputPolicy.outputLabel("pq", null, false))
        assertEquals("HLG", HdrOutputPolicy.outputLabel("hlg", null, true))
        assertEquals("DV P8 → HDR10", HdrOutputPolicy.outputLabel("pq", 8, true))
        assertEquals("DV P8 → SDR", HdrOutputPolicy.outputLabel("pq", 8, false))
        assertEquals("DV P5 → SDR", HdrOutputPolicy.outputLabel("pq", 5, false))
    }
}
