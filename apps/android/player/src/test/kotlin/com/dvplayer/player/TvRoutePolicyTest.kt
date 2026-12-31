package com.dvplayer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TV 端解码器路由：自动（按设备能力：MKV → mpv 硬解 → Media3 硬解 → mpv 软解；
 * GL3 设备 embed 闸门关掉走 GL）、DV 规则（真 DV 设备 P5/P8 直出、无 DV 能力
 * 回落 mpv：P5 满足 embed 条件走 embed 否则软解 / P7 P8 硬解）、原盘/代理留 mpv、手动解码方式。
 */
class TvRoutePolicyTest {

    private val noDv = TvRoutePolicy.Device()
    private val dvDevice = TvRoutePolicy.Device(dvDisplay = true, dvDecoder = true)
    private val hevcDevice = TvRoutePolicy.Device(hardwareDecoders = setOf("HEVC"), mpvEmbed = true)
    private val hwAll = TvRoutePolicy.Device(
        hardwareDecoders = setOf("H264", "HEVC"),
        mpvEmbed = true,
    )
    /** 同 hwAll 但没有 embed 能力：Media3 测试要把非 MKV 的明确送 Media3。 */
    private val hwAllNoEmbed = hwAll.copy(mpvEmbed = false)

    private fun decide(
        disc: Boolean = false,
        dvProfile: Int? = null,
        hasProxy: Boolean = false,
        device: TvRoutePolicy.Device = noDv,
        hdrEnabled: Boolean = true,
        videoCodec: String? = null,
        preference: DecodePreference = DecodePreference.AUTO,
        hdr10PlusToMedia3: Boolean = true,
    ) = TvRoutePolicy.decide(
        disc, dvProfile, hasProxy, device, hdrEnabled, videoCodec,
        preference, hdr10PlusToMedia3,
    )

    // ---- DV 规则 ----

    @Test
    fun `非 DV 非 MKV 设备有硬解时由 Media3 承接`() {
        val d = decide(device = hwAllNoEmbed, videoCodec = "H264")
        assertEquals(EngineId.MEDIA3, d.engine)
        assertEquals("H.264 → Media3 硬解", d.note)
    }

    @Test
    fun `真 DV 设备 P5 P8 改交 Media3 直出`() {
        // 真 DV 设备无视频硬解且无 embed：DV 规则先判，P5/P8 仍直出 Media3。
        val p5 = decide(dvProfile = 5, device = dvDevice, videoCodec = "HEVC")
        assertEquals(EngineId.MEDIA3, p5.engine)
        // 直出不是降级：note 留空，实际输出由 Media3.outputInfo 回报（DV P5 直出）。
        assertNull(p5.note)

        val p8 = decide(dvProfile = 8, device = dvDevice, videoCodec = "HEVC")
        assertEquals(EngineId.MEDIA3, p8.engine)
        assertNull(p8.note)
    }

    @Test
    fun `只有显示端或只有解码器都不算真 DV 设备`() {
        val displayOnly = decide(dvProfile = 8, device = TvRoutePolicy.Device(dvDisplay = true))
        assertEquals(EngineId.MPV, displayOnly.engine)

        val decoderOnly = decide(dvProfile = 8, device = TvRoutePolicy.Device(dvDecoder = true))
        assertEquals(EngineId.MPV, decoderOnly.engine)
    }

    @Test
    fun `解码器不覆盖片源 profile 时不算该 profile 的真 DV 设备`() {
        // 只有 P5 解码器的设备收到 P8：不算 P8 直出，留 mpv。
        val p5Only = TvRoutePolicy.Device(dvDisplay = true, dvDecoder = true, dvProfiles = setOf(5))
        val p8 = decide(dvProfile = 8, device = p5Only)
        assertEquals(EngineId.MPV, p8.engine)
        assertNull(p8.note)

        // 只有 P8 解码器的设备收到 P5：不算 P5 直出；P5 在 TV 上留 mpv SDR 呈现。
        val p8Only = TvRoutePolicy.Device(dvDisplay = true, dvDecoder = true, dvProfiles = setOf(8))
        val p5 = decide(dvProfile = 5, device = p8Only)
        assertEquals(EngineId.MPV, p5.engine)
        assertNull(p5.note)

        // 覆盖 P5 / P8 的设备照常直出。
        val both = TvRoutePolicy.Device(dvDisplay = true, dvDecoder = true, dvProfiles = setOf(5, 8))
        assertEquals(EngineId.MEDIA3, decide(dvProfile = 5, device = both).engine)
        assertEquals(EngineId.MEDIA3, decide(dvProfile = 8, device = both).engine)
    }

    @Test
    fun `无 DV 能力时 P5 有 embed 走硬解 无 embed 回落软解 不交 Media3`() {
        // 平台 MediaCodec 丢 DV 元数据直出偏色：无 DV 能力的设备不交 Media3。
        // 支持 embed 硬解的设备（老盒子）P5 走 embed 满帧硬解；无 embed 设备走软解。
        val embedD = decide(dvProfile = 5, device = hevcDevice, videoCodec = "HEVC")
        assertEquals(EngineId.MPV, embedD.engine)
        assertFalse(embedD.forceSoftDecode)
        assertTrue(embedD.mpvEmbed)
        assertEquals(DecodeMode.MPV_EMBED, embedD.mode)

        val d = decide(dvProfile = 5, device = hevcDevice.copy(mpvEmbed = false), videoCodec = "HEVC")
        assertEquals(EngineId.MPV, d.engine)
        assertTrue(d.forceSoftDecode)
        assertFalse(d.mpvEmbed)
        assertEquals(DecodeMode.MPV_SOFT, d.mode)

        // GL3 设备自动路由允许 embed 关闭，P5 仍软解保护。
        val gl3 = decide(dvProfile = 5, device = hevcDevice.copy(glEs3 = true), videoCodec = "HEVC")
        assertEquals(DecodeMode.MPV_SOFT, gl3.mode)
        assertTrue(gl3.forceSoftDecode)
    }

    @Test
    fun `无 DV 能力时 P7 P8 回落 mpv 硬解 按 GL3 能力选 embed 或 GL`() {
        // 不支持 GL3（老盒子）：embed 直出口径不变。
        val old = decide(dvProfile = 7, device = hevcDevice, videoCodec = "HEVC")
        assertEquals(EngineId.MPV, old.engine)
        assertTrue(old.mpvEmbed)
        assertEquals(DecodeMode.MPV_EMBED, old.mode)

        // 支持 GL3：走 GL 渲染（libplacebo 色彩管理），不 embed。
        val gl3 = decide(
            dvProfile = 7,
            device = hevcDevice.copy(glEs3 = true),
            videoCodec = "HEVC",
        )
        assertEquals(EngineId.MPV, gl3.engine)
        assertFalse(gl3.mpvEmbed)
        assertFalse(gl3.forceSoftDecode)
        assertEquals(DecodeMode.MPV_HW, gl3.mode)
    }

    @Test
    fun `GL3 设备上 MKV 硬解走 GL 不 embed`() {
        val d = decide(
            device = TvRoutePolicy.Device(
                hardwareDecoders = setOf("HEVC"),
                mpvEmbed = true,
                glEs3 = true,
                matroska = true,
                media3Seekable = true,
            ),
            videoCodec = "HEVC",
        )
        assertEquals(EngineId.MPV, d.engine)
        assertFalse(d.mpvEmbed)
        assertEquals(DecodeMode.MPV_HW, d.mode)
    }

    @Test
    fun `手动 MPV 档在 GL3 设备走 GL 硬解不 embed`() {
        // 手动 MPV 档与 AUTO 同口径受 embed 闸门限制：GL3 设备不 embed。
        val d = decide(
            device = hevcDevice.copy(glEs3 = true),
            videoCodec = "HEVC",
            preference = DecodePreference.MPV,
        )
        assertEquals(EngineId.MPV, d.engine)
        assertFalse(d.mpvEmbed)
        assertEquals(DecodeMode.MPV_HW, d.mode)
        assertEquals("手动：mpv 硬解（GL）", d.note)
    }

    @Test
    fun `关闭 HDR 直出时真 DV 设备也不走 Media3 直出`() {
        val p5 = decide(dvProfile = 5, device = dvDevice, hdrEnabled = false)
        assertEquals(EngineId.MPV, p5.engine)
        assertNull(p5.note)

        val p8 = decide(dvProfile = 8, device = dvDevice, hdrEnabled = false)
        assertEquals(EngineId.MPV, p8.engine)
        assertNull(p8.note)
    }

    @Test
    fun `P7 始终留 mpv 且硬解优先`() {
        val d = decide(dvProfile = 7, device = hevcDevice, videoCodec = "HEVC")
        assertEquals(EngineId.MPV, d.engine)
        assertNull(d.note)
        // 设备支持 embed：P7 的 BL 也走 mpv embed 硬解。
        assertTrue(d.mpvEmbed)
        assertEquals(DecodeMode.MPV_EMBED, d.mode)
    }

    @Test
    fun `无 DV 直出的老盒子 P7 P8 带字幕且索引完整时交 Media3`() {
        val device = hevcDevice.copy(
            matroska = true,
            media3Seekable = true,
            hasSubtitles = true,
        )
        val d = decide(dvProfile = 7, device = device, videoCodec = "HEVC")
        assertEquals(EngineId.MEDIA3, d.engine)
        assertEquals(DecodeMode.MEDIA3, d.mode)
        assertFalse(d.mpvEmbed)
        assertFalse(d.forceSoftDecode)
        assertEquals("DV P7 带字幕 → Media3 硬解", d.note)
        assertNull(d.degradation)

        // 已知非 MKV（如 MP4）带字幕也可走 Media3（不要求 MKV Cues 标记）。
        val mp4 = decide(
            dvProfile = 7,
            device = device.copy(matroska = false, media3Seekable = null),
            videoCodec = "HEVC",
        )
        assertEquals(EngineId.MEDIA3, mp4.engine)

        // P8 同样纳入：带字幕走 Media3，note 写 P8。
        val p8Sub = decide(dvProfile = 8, device = device, videoCodec = "HEVC")
        assertEquals(EngineId.MEDIA3, p8Sub.engine)
        assertEquals(DecodeMode.MEDIA3, p8Sub.mode)
        assertEquals("DV P8 带字幕 → Media3 硬解", p8Sub.note)
    }

    @Test
    fun `P7 P8 字幕例外不影响无字幕 P5 无索引 GL3 无硬解或手动档`() {
        val subDevice = hevcDevice.copy(
            matroska = true,
            media3Seekable = true,
            hasSubtitles = true,
        )
        // 无字幕 P7：仍走 mpv embed（直出更稳）。
        val noSubs = decide(
            dvProfile = 7,
            device = subDevice.copy(hasSubtitles = false),
            videoCodec = "HEVC",
        )
        assertEquals(EngineId.MPV, noSubs.engine)
        assertTrue(noSubs.mpvEmbed)

        // MKV 缺 Cues / 无索引，或容器未知：保守留 mpv。
        for (badSeek in listOf(subDevice.copy(media3Seekable = false), subDevice.copy(media3Seekable = null))) {
            val d = decide(dvProfile = 7, device = badSeek, videoCodec = "HEVC")
            assertEquals(EngineId.MPV, d.engine)
            assertTrue(d.mpvEmbed)
        }
        val unknownContainer = decide(
            dvProfile = 7,
            device = subDevice.copy(matroska = null, media3Seekable = null),
            videoCodec = "HEVC",
        )
        assertEquals(EngineId.MPV, unknownContainer.engine)

        // P5 无 DV 能力时不套 P7/P8 字幕例外，走 mpv embed 硬解（不交 Media3）。
        val p5 = decide(dvProfile = 5, device = subDevice, videoCodec = "HEVC")
        assertEquals(EngineId.MPV, p5.engine)
        assertFalse(p5.forceSoftDecode)
        assertTrue(p5.mpvEmbed)

        // P8 无字幕时不纳入字幕例外，维持原 mpv embed 路径；缺索引时也不抢去 Media3。
        val p8NoSubs = decide(
            dvProfile = 8,
            device = subDevice.copy(hasSubtitles = false),
            videoCodec = "HEVC",
        )
        assertEquals(EngineId.MPV, p8NoSubs.engine)
        assertTrue(p8NoSubs.mpvEmbed)
        val p8NoCues = decide(
            dvProfile = 8,
            device = subDevice.copy(media3Seekable = false),
            videoCodec = "HEVC",
        )
        assertEquals(EngineId.MPV, p8NoCues.engine)

        // GL3 设备走 MPV GL（本身有 libass / pgssub 字幕渲染），不抢去 Media3。
        val gl3 = decide(
            dvProfile = 7,
            device = subDevice.copy(glEs3 = true),
            videoCodec = "HEVC",
        )
        assertEquals(EngineId.MPV, gl3.engine)
        assertFalse(gl3.mpvEmbed)

        // 平台明确无 HEVC 硬解：不送 Media3。
        val noHw = decide(dvProfile = 7, device = subDevice.copy(hardwareDecoders = setOf("H264")), videoCodec = "HEVC")
        assertEquals(EngineId.MPV, noHw.engine)

        // 真 DV 显示 + DV 解码设备且开 HDR 直出：不算「非 DV 直出」，不触发本例外。
        val dvTv = decide(
            dvProfile = 7,
            device = subDevice.copy(dvDisplay = true, dvDecoder = true),
            videoCodec = "HEVC",
        )
        assertEquals(EngineId.MPV, dvTv.engine)

        // 带代理 / 原盘：仍留 mpv。
        assertEquals(EngineId.MPV, decide(dvProfile = 7, hasProxy = true, device = subDevice, videoCodec = "HEVC").engine)
        assertEquals(EngineId.MPV, decide(disc = true, dvProfile = 7, device = subDevice, videoCodec = "HEVC").engine)

        // 关闭「HDR 直出」时不交 Media3（Media3 无强制 SDR tone-map，且标签会误报 SDR）。
        val hdrOff = decide(dvProfile = 7, device = subDevice, videoCodec = "HEVC", hdrEnabled = false)
        assertEquals(EngineId.MPV, hdrOff.engine)
        assertFalse(hdrOff.mpvEmbed)

        // 手动档不受 AUTO 例外影响：MPV 档一律留 mpv（字幕例外只属于 AUTO）。
        assertEquals(
            EngineId.MPV,
            decide(dvProfile = 7, device = subDevice, videoCodec = "HEVC", preference = DecodePreference.MPV).engine,
        )
    }

    @Test
    fun `带代理的源不切 Media3`() {
        val p5 = decide(dvProfile = 5, hasProxy = true, device = dvDevice)
        assertEquals(EngineId.MPV, p5.engine)
        assertEquals("DV P5 → SDR（需代理）", p5.degradation)
        assertNull(p5.note)

        // 带代理的源：原盘 / 代理一律留 mpv，不写 DV 说明（note=null）；
        // P8 留 mpv 走 RPU 注入 + SDR tone-map（note=null、degradation=null），P5 标降级。
        val p8 = decide(dvProfile = 8, hasProxy = true, device = dvDevice)
        assertEquals(EngineId.MPV, p8.engine)
        assertNull(p8.note)
        assertNull(p8.degradation)
    }

    @Test
    fun `原盘 DV 留 mpv 且是说明不是降级`() {
        val d = decide(disc = true, dvProfile = 8, device = dvDevice)
        assertEquals(EngineId.MPV, d.engine)
        assertNull(d.degradation)
        assertEquals("DV 原盘 → mpv 整形", d.note)
    }

    // ---- 自动：硬解可用 ----

    @Test
    fun `非 MKV 有平台硬解时交 Media3 硬解`() {
        val hevc = decide(device = hevcDevice.copy(mpvEmbed = false), videoCodec = "HEVC")
        assertEquals(EngineId.MEDIA3, hevc.engine)
        assertEquals("HEVC → Media3 硬解", hevc.note)
        assertNull(hevc.degradation)
        assertEquals(DecodeMode.MEDIA3, hevc.mode)
        assertFalse(hevc.mpvEmbed)

        // 各源编码名写法不一：h265 / H.265 / x265 也算 HEVC。
        assertEquals(EngineId.MEDIA3, decide(device = hevcDevice.copy(mpvEmbed = false), videoCodec = "h265").engine)
        assertEquals(EngineId.MEDIA3, decide(device = hevcDevice.copy(mpvEmbed = false), videoCodec = " H.265 ").engine)

        // H.264 同理（本机 4K H.264 在 mpv 上会撞 Rockchip OMX 崩溃落软解）。
        val h264 = decide(device = hwAllNoEmbed, videoCodec = "H264")
        assertEquals(EngineId.MEDIA3, h264.engine)
        assertEquals("H.264 → Media3 硬解", h264.note)
        assertEquals(EngineId.MEDIA3, decide(device = hwAllNoEmbed, videoCodec = "avc1").engine)
        assertEquals(EngineId.MEDIA3, decide(device = hwAllNoEmbed, videoCodec = "x264").engine)
    }

    @Test
    fun `没有平台硬解时走 mpv 软解兜底并写降级说明`() {
        // 设备只有 HEVC 硬解，H.264 走 mpv 软解。
        val h264 = decide(device = hevcDevice, videoCodec = "H264")
        assertEquals(EngineId.MPV, h264.engine)
        assertTrue(h264.forceSoftDecode)
        assertEquals(DecodeMode.MPV_SOFT, h264.mode)
        assertEquals("H.264 无平台硬解 → mpv 软解", h264.degradation)

        val av1 = decide(device = hevcDevice, videoCodec = "AV1")
        assertEquals(EngineId.MPV, av1.engine)
        assertTrue(av1.forceSoftDecode)
        assertEquals("AV1 无平台硬解 → mpv 软解", av1.degradation)
    }

    @Test
    fun `编码未知或硬解探测失败时不武断软解`() {
        // 本地源没有编码元数据（videoCodec=null）：按硬解起播（embed 能力优先），不软解。
        val localUnknown = TvRoutePolicy.Device(
            hardwareDecoders = setOf("H264", "HEVC"),
            mpvEmbed = true,
        )
        val unknown = decide(device = localUnknown, videoCodec = null)
        assertEquals(EngineId.MPV, unknown.engine)
        assertFalse(unknown.forceSoftDecode)
        assertEquals(DecodeMode.MPV_EMBED, unknown.mode)
        assertTrue(unknown.mpvEmbed)
        assertNull(unknown.degradation)

        // 平台硬解集合为空（探测失败）：同样不武断软解。
        val emptyHw = decide(device = noDv, videoCodec = "H264")
        assertEquals(EngineId.MPV, emptyHw.engine)
        assertFalse(emptyHw.forceSoftDecode)
        assertEquals(DecodeMode.MPV_HW, emptyHw.mode)
        assertFalse(emptyHw.mpvEmbed)
        assertNull(emptyHw.degradation)
    }

    @Test
    fun `关闭 HDR 直出时非 DV 也留 mpv 且不用 embed`() {
        val d = decide(device = hwAll, videoCodec = "HEVC", hdrEnabled = false)
        assertEquals(EngineId.MPV, d.engine)
        assertFalse(d.mpvEmbed)
        assertFalse(d.forceSoftDecode)
        assertEquals(DecodeMode.MPV_HW, d.mode)
        assertEquals("HDR 直出关闭 → mpv SDR", d.note)

        // MKV + 关闭 HDR 直出：容器说明与 SDR 说明合并。
        val mkv = decide(
            device = hwAll.copy(matroska = true, media3Seekable = true),
            videoCodec = "HEVC",
            hdrEnabled = false,
        )
        assertEquals(EngineId.MPV, mkv.engine)
        assertFalse(mkv.mpvEmbed)
        assertEquals("MKV → mpv 硬解（seek 可靠） · HDR 直出关闭 → mpv SDR", mkv.note)
    }

    @Test
    fun `关闭 HDR 直出时无 DV 能力的 P5 也不再交 Media3`() {
        val d = decide(dvProfile = 5, device = noDv, videoCodec = "HEVC", hdrEnabled = false)
        assertEquals(EngineId.MPV, d.engine)
        assertEquals(DecodeMode.MPV_SOFT, d.mode)
        assertTrue(d.forceSoftDecode)
        assertFalse(d.mpvEmbed)
    }

    @Test
    fun `关闭 HDR10+ 切 Media3 时非 DV 留 mpv`() {
        val d = decide(
            device = hwAll, videoCodec = "HEVC", hdr10PlusToMedia3 = false,
        )
        assertEquals(EngineId.MPV, d.engine)
        assertTrue(d.mpvEmbed)
        assertEquals(DecodeMode.MPV_EMBED, d.mode)
        assertEquals("已关闭 HDR10+ 切 Media3 → mpv", d.note)
        assertNull(d.degradation)
    }

    @Test
    fun `原盘或带代理仍留 mpv 硬解`() {
        val disc = decide(disc = true, device = hwAll, videoCodec = "HEVC")
        assertEquals(EngineId.MPV, disc.engine)
        // 原盘但非 DV：不带 DV 说明，note 为空。
        assertNull(disc.note)
        assertFalse(disc.forceSoftDecode)
        assertTrue(disc.mpvEmbed)
        assertEquals(EngineId.MPV, decide(disc = true, device = hwAll, videoCodec = "H264").engine)

        val proxy = decide(hasProxy = true, device = hwAll, videoCodec = "HEVC")
        assertEquals(EngineId.MPV, proxy.engine)
        assertNull(proxy.note)
        assertTrue(proxy.mpvEmbed)
        assertEquals(EngineId.MPV, decide(hasProxy = true, device = hwAll, videoCodec = "H264").engine)
    }

    @Test
    fun `关闭 HDR 直出时真 DV 设备 P7 P8 也不用 embed`() {
        val d = decide(dvProfile = 8, device = hevcDevice, videoCodec = "HEVC", hdrEnabled = false)
        assertEquals(EngineId.MPV, d.engine)
        assertFalse(d.mpvEmbed)
        assertFalse(d.forceSoftDecode)
        assertEquals(DecodeMode.MPV_HW, d.mode)
    }

    @Test
    fun `DV 规则先于 MKV 规则`() {
        // 无 DV 能力设备的 P8：DV 规则留 mpv（embed 硬解），不因 HEVC 有硬解改交
        // Media3，也不写 MKV 容器说明。
        val p8 = decide(
            dvProfile = 8,
            device = hevcDevice.copy(matroska = true, media3Seekable = true),
            videoCodec = "HEVC",
            hdrEnabled = true,
        )
        assertEquals(EngineId.MPV, p8.engine)
        assertTrue(p8.mpvEmbed)
        assertEquals(DecodeMode.MPV_EMBED, p8.mode)
        assertNull(p8.note)
    }

    // ---- MKV 规则 ----

    @Test
    fun `MKV 有 Cues 也优先 mpv 硬解 embed（Media3 的 MKV seek 不可靠）`() {
        val mkv = hevcDevice.copy(matroska = true, media3Seekable = true)
        val d = decide(device = mkv, videoCodec = "HEVC")
        assertEquals(EngineId.MPV, d.engine)
        assertTrue(d.mpvEmbed)
        assertFalse(d.forceSoftDecode)
        assertEquals(DecodeMode.MPV_EMBED, d.mode)
        assertEquals("MKV → mpv 硬解（embed 直出）", d.note)
        assertNull(d.degradation)

        // 没有 embed 能力的设备：MKV 走 mpv GL 硬解。
        val gl = hevcDevice.copy(mpvEmbed = false, matroska = true, media3Seekable = true)
        val dgl = decide(device = gl, videoCodec = "HEVC")
        assertEquals(EngineId.MPV, dgl.engine)
        assertFalse(dgl.mpvEmbed)
        assertEquals(DecodeMode.MPV_HW, dgl.mode)
    }

    @Test
    fun `MKV 带字幕且确认有 Cues 时交 Media3 渲染字幕`() {
        // 沙丘2 这类 10-bit HEVC MKV：有 Cues 且有 PGS 字幕，mpv embed 画不出字幕，
        // 交 Media3 直出才能渲染 / 切换字幕（真机 seek 正常）。
        val mkv = hevcDevice.copy(matroska = true, media3Seekable = true, hasSubtitles = true)
        val d = decide(device = mkv, videoCodec = "HEVC")
        assertEquals(EngineId.MEDIA3, d.engine)
        assertFalse(d.mpvEmbed)
        assertEquals(DecodeMode.MEDIA3, d.mode)
        assertEquals("MKV 字幕 → Media3 硬解", d.note)
        assertNull(d.degradation)
    }

    @Test
    fun `MKV 带字幕但缺 Cues 仍留 mpv 保 seek`() {
        val noCues = hevcDevice.copy(
            matroska = true,
            media3Seekable = false,
            hasSubtitles = true,
        )
        val d = decide(device = noCues, videoCodec = "HEVC")
        assertEquals(EngineId.MPV, d.engine)
        assertTrue(d.mpvEmbed)
        assertEquals(DecodeMode.MPV_EMBED, d.mode)
        assertEquals("MKV 无索引 → mpv 硬解（seek 可靠）", d.note)
    }

    @Test
    fun `MKV 缺 Cues 索引时即使有平台硬解也留 mpv embed`() {
        val noCues = hevcDevice.copy(matroska = true, media3Seekable = false)
        val d = decide(device = noCues, videoCodec = "HEVC")
        assertEquals(EngineId.MPV, d.engine)
        assertTrue(d.mpvEmbed)
        assertEquals(DecodeMode.MPV_EMBED, d.mode)
        assertEquals("MKV 无索引 → mpv 硬解（seek 可靠）", d.note)
        assertNull(d.degradation)
    }

    @Test
    fun `MKV 非硬解编码走 mpv 软解兜底`() {
        // 设备探测到硬解集合里没有 HEVC（硬解集合非空但缺该编码）→ mpv 软解。
        val mkv = hevcDevice.copy(
            hardwareDecoders = setOf("H264"),
            matroska = true,
            media3Seekable = true,
        )
        val d = decide(device = mkv, videoCodec = "HEVC")
        assertEquals(EngineId.MPV, d.engine)
        assertTrue(d.forceSoftDecode)
        assertFalse(d.mpvEmbed)
        assertEquals(DecodeMode.MPV_SOFT, d.mode)
        assertNull(d.note)
        assertEquals("HEVC 无平台硬解 → mpv 软解", d.degradation)
    }

    @Test
    fun `MKV 缺索引且无该编码硬解也是 mpv 软解`() {
        val mkv = hevcDevice.copy(
            hardwareDecoders = setOf("H264"),
            matroska = true,
            media3Seekable = false,
        )
        val d = decide(device = mkv, videoCodec = "HEVC")
        assertEquals(EngineId.MPV, d.engine)
        assertTrue(d.forceSoftDecode)
        assertEquals(DecodeMode.MPV_SOFT, d.mode)
    }

    @Test
    fun `硬解能力未知（探测失败）时 mpv 不武断降软解`() {
        val mkv = TvRoutePolicy.Device(matroska = true, media3Seekable = true, mpvEmbed = false)
        val d = decide(device = mkv, videoCodec = "HEVC")
        assertEquals(EngineId.MPV, d.engine)
        assertFalse(d.forceSoftDecode)
        assertEquals(DecodeMode.MPV_HW, d.mode)
    }

    @Test
    fun `容器探测失败未知时保守优先 mpv`() {
        // 读取失败 / 头部被截断：matroska=null（未知）→ 无字幕时保守 mpv embed。
        val unknown = hevcDevice.copy(matroska = null, media3Seekable = null)
        val d = decide(device = unknown, videoCodec = "HEVC")
        assertEquals(EngineId.MPV, d.engine)
        assertTrue(d.mpvEmbed)
        assertEquals(DecodeMode.MPV_EMBED, d.mode)
        assertEquals("容器未知 → mpv 硬解（embed 直出）", d.note)

        // 确认非 MKV（matroska=false）且索引探测失败（null）不影响路由：交 Media3。
        val nonMkv = hevcDevice.copy(matroska = false, media3Seekable = null, mpvEmbed = false)
        assertEquals(EngineId.MEDIA3, decide(device = nonMkv, videoCodec = "HEVC").engine)
    }

    @Test
    fun `容器或索引未知但带字幕且有平台硬解时交 Media3 渲染字幕`() {
        // 飞牛直链无扩展名且 Range 探测失败：matroska=null 但片源带字幕。
        // RK3528 的 mpv embed 完全不渲染字幕，自动模式必须交 Media3。
        val unknownContainer = hevcDevice.copy(
            matroska = null,
            media3Seekable = null,
            hasSubtitles = true,
        )
        val d = decide(device = unknownContainer, videoCodec = "H265")
        assertEquals(EngineId.MEDIA3, d.engine)
        assertFalse(d.mpvEmbed)
        assertEquals(DecodeMode.MEDIA3, d.mode)
        assertEquals("字幕 → Media3 硬解", d.note)

        // MKV 带字幕但 Cues 探测失败（头部截断，未知而非确认缺失）：同样交 Media3。
        val unknownCues = hevcDevice.copy(
            matroska = true,
            media3Seekable = null,
            hasSubtitles = true,
        )
        assertEquals(EngineId.MEDIA3, decide(device = unknownCues, videoCodec = "HEVC").engine)
    }

    // ---- 手动解码方式 ----

    @Test
    fun `手动 MPV 档一律 mpv 有平台硬解也不交 Media3`() {
        // 设备有该编码硬解（AUTO 会交 Media3）：手动 MPV 档仍留 mpv。
        val d = decide(
            device = hwAllNoEmbed, videoCodec = "HEVC",
            preference = DecodePreference.MPV,
        )
        assertEquals(EngineId.MPV, d.engine)
        assertFalse(d.forceSoftDecode)
        assertEquals(DecodeMode.MPV_HW, d.mode)
        assertEquals("手动：mpv 硬解（GL）", d.note)

        // 老设备（有 embed 能力、非 GL3）：硬解走 embed 直出。
        val embedD = decide(
            device = hwAll, videoCodec = "HEVC",
            preference = DecodePreference.MPV,
        )
        assertEquals(EngineId.MPV, embedD.engine)
        assertTrue(embedD.mpvEmbed)
        assertEquals(DecodeMode.MPV_EMBED, embedD.mode)
        assertEquals("手动：mpv 硬解（embed）", embedD.note)
    }

    @Test
    fun `手动 MPV 档关闭 HDR 直出时 embed 退回 GL`() {
        // embed 不能 tone-map 到 SDR：关闭「HDR 直出」走 GL（与 AUTO 同口径）。
        val d = decide(
            device = hwAll, videoCodec = "HEVC", hdrEnabled = false,
            preference = DecodePreference.MPV,
        )
        assertEquals(EngineId.MPV, d.engine)
        assertFalse(d.mpvEmbed)
        assertFalse(d.forceSoftDecode)
        assertEquals(DecodeMode.MPV_HW, d.mode)
        assertEquals("手动：mpv 硬解（GL）", d.note)
    }

    @Test
    fun `手动 MPV 档 DV P5 有硬解走 embed 缺硬解落软解并写原因`() {
        // DV P5 满足 embed 硬解条件（有硬解 + 闸门允许 + embed 能力）走 embed。
        val p5 = decide(
            dvProfile = 5, device = hwAll, videoCodec = "HEVC",
            preference = DecodePreference.MPV,
        )
        assertEquals(EngineId.MPV, p5.engine)
        assertTrue(p5.mpvEmbed)
        assertEquals(DecodeMode.MPV_EMBED, p5.mode)
        assertEquals("手动：mpv 硬解（embed）", p5.note)

        // GL3 设备 embed 闸门关闭：P5 落软解（与 AUTO 的 P5 口径一致）。
        val gl3 = decide(
            dvProfile = 5, device = hevcDevice.copy(glEs3 = true), videoCodec = "HEVC",
            preference = DecodePreference.MPV,
        )
        assertEquals(DecodeMode.MPV_SOFT, gl3.mode)
        assertTrue(gl3.forceSoftDecode)
        assertEquals("手动：mpv 软解（DV P5 需软解）", gl3.note)

        // 明确探测到没有该编码硬解：落软解，note / 降级都如实写。
        val noHw = decide(
            device = hevcDevice, videoCodec = "H264",
            preference = DecodePreference.MPV,
        )
        assertEquals(DecodeMode.MPV_SOFT, noHw.mode)
        assertTrue(noHw.forceSoftDecode)
        assertEquals("手动：mpv 软解（H.264 无平台硬解）", noHw.note)
        assertEquals("H.264 无平台硬解 → mpv 软解", noHw.degradation)
    }

    @Test
    fun `手动 Media3 非原盘无代理一律 Media3（含 MKV）；缺索引退回 mpv`() {
        // 可 seek 的 MKV：手动选 Media3 就交 Media3。
        val mkv = hevcDevice.copy(matroska = true, media3Seekable = true)
        val d = decide(
            device = mkv, videoCodec = "HEVC",
            preference = DecodePreference.MEDIA3,
        )
        assertEquals(EngineId.MEDIA3, d.engine)
        assertEquals(DecodeMode.MEDIA3, d.mode)
        assertEquals("手动：Media3 硬解", d.note)

        // 无索引 MKV：Media3 会快进回片头，退回 mpv 硬解。
        val noIndex = decide(
            device = hevcDevice.copy(matroska = true, media3Seekable = false),
            videoCodec = "HEVC",
            preference = DecodePreference.MEDIA3,
        )
        assertEquals(EngineId.MPV, noIndex.engine)
        assertEquals("MKV 无索引 → mpv 硬解（seek 可靠）", noIndex.note)
        assertFalse(noIndex.forceSoftDecode)

        // 无索引且没有该编码硬解：退回 mpv 软解，note / 降级都如实写。
        val noIndexSoft = decide(
            device = hevcDevice.copy(
                hardwareDecoders = setOf("H264"),
                matroska = true,
                media3Seekable = false,
            ),
            videoCodec = "HEVC",
            preference = DecodePreference.MEDIA3,
        )
        assertEquals(EngineId.MPV, noIndexSoft.engine)
        assertEquals(DecodeMode.MPV_SOFT, noIndexSoft.mode)
        assertTrue(noIndexSoft.forceSoftDecode)
        assertEquals("MKV 无索引 → mpv 软解（seek 可靠）", noIndexSoft.note)
        assertEquals("HEVC 无平台硬解 → mpv 软解", noIndexSoft.degradation)

        // 原盘 / 带代理只能 mpv：退回 mpv 并说明原因。
        val disc = decide(
            disc = true, device = hwAll, videoCodec = "HEVC",
            preference = DecodePreference.MEDIA3,
        )
        assertEquals(EngineId.MPV, disc.engine)
        assertEquals("原盘需 mpv 整形", disc.note)

        val proxy = decide(
            hasProxy = true, device = hwAll, videoCodec = "HEVC",
            preference = DecodePreference.MEDIA3,
        )
        assertEquals(EngineId.MPV, proxy.engine)
        assertEquals("代理仅 mpv 支持", proxy.note)
    }

    @Test
    fun `默认自动与旧档位值迁移`() {
        assertEquals(DecodePreference.AUTO, DecodePreference.fromName(null))
        assertEquals(DecodePreference.AUTO, DecodePreference.fromName("bogus"))
        assertEquals(DecodePreference.MPV, DecodePreference.fromName("MPV"))
        assertEquals(DecodePreference.MEDIA3, DecodePreference.fromName("MEDIA3"))
        // 旧五档的 mpv 子档收敛到 MPV（硬解 / 软解按设备能力自动切换），
        // Media3 意图原样保留。
        assertEquals(DecodePreference.MPV, DecodePreference.fromName("MPV_EMBED"))
        assertEquals(DecodePreference.MPV, DecodePreference.fromName("MPV_GL"))
        assertEquals(DecodePreference.MPV, DecodePreference.fromName("MPV_SOFT"))
        assertEquals("自动", TvRoutePolicy.decodePreferenceLabel("AUTO"))
        assertEquals("mpv", TvRoutePolicy.decodePreferenceLabel("MPV"))
        assertEquals("Media3", TvRoutePolicy.decodePreferenceLabel("MEDIA3"))
        // 旧档位名不再有独立标签：一律落到 mpv / 自动。
        assertEquals("自动", TvRoutePolicy.decodePreferenceLabel("MPV_EMBED"))
    }
}
