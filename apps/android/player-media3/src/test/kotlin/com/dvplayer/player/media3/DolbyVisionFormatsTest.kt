package com.dvplayer.player.media3

import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DolbyVisionFormatsTest {

    private fun dvFormat(
        codecs: String?,
        mime: String? = MimeTypes.VIDEO_DOLBY_VISION,
        colorInfo: ColorInfo? = null,
    ): Format = Format.Builder()
        .setId("v:0:0")
        .setSampleMimeType(mime)
        .setCodecs(codecs)
        .setWidth(3840)
        .setHeight(2160)
        .setColorInfo(colorInfo)
        .setInitializationData(listOf(byteArrayOf(1, 2, 3, 4)))
        .build()

    @Test
    fun `P5 归一化为基础层 HEVC 并保留原信息`() {
        val color = ColorInfo.Builder()
            .setColorSpace(androidx.media3.common.C.COLOR_SPACE_BT2020)
            .setColorTransfer(androidx.media3.common.C.COLOR_TRANSFER_ST2084)
            .setColorRange(androidx.media3.common.C.COLOR_RANGE_LIMITED)
            .build()
        val source = dvFormat("dvhe.05.06", colorInfo = color)

        val normalized = DolbyVisionFormats.normalizeForBaseLayer(
            source,
            displaySupportsDolbyVision = false,
        )
        assertNotNull(normalized)
        normalized!!
        assertEquals(MimeTypes.VIDEO_H265, normalized.sampleMimeType)
        assertNull(normalized.codecs)
        assertEquals(3840, normalized.width)
        assertEquals(2160, normalized.height)
        assertEquals(color, normalized.colorInfo)
        assertTrue(normalized.initializationData[0].contentEquals(byteArrayOf(1, 2, 3, 4)))
        assertEquals(
            DolbyVisionSourceInfo(5, "dvhe.05.06", MimeTypes.VIDEO_DOLBY_VISION),
            normalized.customData,
        )
    }

    @Test
    fun `P7 与 P8 归一化为基础层 HEVC`() {
        for (codecs in listOf("dvhe.07.06", "dvh1.07.06", "dvhe.08.06", "dvh1.08.06")) {
            val normalized = DolbyVisionFormats.normalizeForBaseLayer(
                dvFormat(codecs),
                displaySupportsDolbyVision = false,
            )
            assertNotNull(codecs, normalized)
            assertEquals(codecs, MimeTypes.VIDEO_H265, normalized!!.sampleMimeType)
            assertNull(codecs, normalized.codecs)
            val expectedProfile = if (codecs.contains(".07.")) 7 else 8
            assertEquals(codecs, expectedProfile, DolbyVisionFormats.dvProfile(normalized))
        }
    }

    @Test
    fun `AVC 与 AV1 前缀映射到对应基础层`() {
        val avc = DolbyVisionFormats.normalizeForBaseLayer(
            dvFormat("dvav.09.06"),
            displaySupportsDolbyVision = false,
        )!!
        assertEquals(MimeTypes.VIDEO_H264, avc.sampleMimeType)
        assertEquals(9, DolbyVisionFormats.dvProfile(avc))

        val dva1 = DolbyVisionFormats.normalizeForBaseLayer(
            dvFormat("dva1.09.06"),
            displaySupportsDolbyVision = false,
        )!!
        assertEquals(MimeTypes.VIDEO_H264, dva1.sampleMimeType)

        val av1 = DolbyVisionFormats.normalizeForBaseLayer(
            dvFormat("dav1.10.06"),
            displaySupportsDolbyVision = false,
        )!!
        assertEquals(MimeTypes.VIDEO_AV1, av1.sampleMimeType)
        assertEquals(10, DolbyVisionFormats.dvProfile(av1))
    }

    @Test
    fun `codecs 大写与多余空白仍能识别`() {
        val normalized = DolbyVisionFormats.normalizeForBaseLayer(
            dvFormat("  DVHE.08.06 "),
            displaySupportsDolbyVision = false,
        )
        assertNotNull(normalized)
        assertEquals(MimeTypes.VIDEO_H265, normalized!!.sampleMimeType)
        assertEquals(8, (normalized.customData as DolbyVisionSourceInfo).profile)
    }

    @Test
    fun `显示端支持 DV 时 P5 与 P8 保持原格式`() {
        for (codecs in listOf("dvhe.05.06", "dvhe.08.06")) {
            val source = dvFormat(codecs)
            assertNull(
                codecs,
                DolbyVisionFormats.normalizeForBaseLayer(source, displaySupportsDolbyVision = true),
            )
        }
    }

    @Test
    fun `显示端支持 DV 时 P7 仍归一化到基础层`() {
        val source = dvFormat("dvhe.07.06")
        val normalized = DolbyVisionFormats.normalizeForBaseLayer(
            source,
            displaySupportsDolbyVision = true,
        )
        assertNotNull(normalized)
        assertEquals(MimeTypes.VIDEO_H265, normalized!!.sampleMimeType)
        assertNull(normalized.codecs)
    }

    @Test
    fun `非 DV、空 codecs 或未知前缀都保持原格式`() {
        assertNull(
            DolbyVisionFormats.normalizeForBaseLayer(
                dvFormat("hvc1.2.4.L150", mime = MimeTypes.VIDEO_H265),
                displaySupportsDolbyVision = false,
            ),
        )
        assertNull(
            DolbyVisionFormats.normalizeForBaseLayer(
                dvFormat(null),
                displaySupportsDolbyVision = false,
            ),
        )
        assertNull(
            DolbyVisionFormats.normalizeForBaseLayer(
                dvFormat("dvxx.08.06"),
                displaySupportsDolbyVision = false,
            ),
        )
    }

    @Test
    fun `已归一化的格式再次归一化是幂等的`() {
        val normalized = DolbyVisionFormats.normalizeForBaseLayer(
            dvFormat("dvhe.05.06"),
            displaySupportsDolbyVision = false,
        )!!
        assertNull(
            DolbyVisionFormats.normalizeForBaseLayer(
                normalized,
                displaySupportsDolbyVision = false,
            ),
        )
    }

    @Test
    fun `sourceInfo 同时支持归一化格式和原始 DV 格式`() {
        val source = dvFormat("dvh1.08.06")
        val fromSource = DolbyVisionFormats.sourceInfo(source)
        assertEquals(
            DolbyVisionSourceInfo(8, "dvh1.08.06", MimeTypes.VIDEO_DOLBY_VISION),
            fromSource,
        )

        val normalized = DolbyVisionFormats.normalizeForBaseLayer(source, false)!!
        assertEquals(fromSource, DolbyVisionFormats.sourceInfo(normalized))

        val sdr = dvFormat("hvc1.2.4.L150", mime = MimeTypes.VIDEO_H265)
        assertNull(DolbyVisionFormats.sourceInfo(sdr))
        assertFalse(DolbyVisionFormats.isDolbyVision(sdr))
    }

    @Test
    fun `dvProfile 解析边界`() {
        assertEquals(5, DolbyVisionFormats.dvProfileOfCodecString("dvhe.05.06"))
        assertEquals(8, DolbyVisionFormats.dvProfileOfCodecString("DVH1.08.06"))
        assertEquals(10, DolbyVisionFormats.dvProfileOfCodecString("dav1.10.06"))
        assertNull(DolbyVisionFormats.dvProfileOfCodecString(null))
        assertNull(DolbyVisionFormats.dvProfileOfCodecString("dvhe"))
        assertNull(DolbyVisionFormats.dvProfileOfCodecString("dvhe.xx.06"))
        assertNull(DolbyVisionFormats.dvProfileOfCodecString("hvc1.2.4.L150"))
    }
}
