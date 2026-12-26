package com.dvplayer.player

/**
 * Android TV 端的解码器路由（纯决策，JVM 单测钉住）。
 *
 * 背景（2026-12 真机结论，SY900Pro / RK3528 / Mali-450）：
 * - Media3 的 MKV 抽取器不认部分文件的索引 / 索引缺失时 SeekMap 是 Unseekable，
 *   快进静默回片头；所以「能快进」的 MKV 不能交给 Media3。
 * - mpv 在 TV 盒子上硬解要选对加载方式：默认 GL（libmpv render API + ffmpeg
 *   mediacodec-copy）会被厂商 OMX 缺陷打崩 / 落软解 / 黑屏；`vo=mediacodec_embed`
 *   + `hwdec=mediacodec`（MediaCodec 直出 Surface，不经 GPU）在真机上能稳定出帧、
 *   pos 推进、HDR 直通、不丢帧。
 * - Media3（MediaCodec 直出）对 MP4 / TS / 有索引的 MKV 更稳，且能带字幕 / DV。
 * - 都不行时最后兜底是 mpv 软解。
 *
 * 优先级（[DecodePreference.AUTO] 自动）：
 * 1. **mpv 硬解**（[DecodeMode.MPV_HW]）：非 DV、非原盘、片源编码有平台硬解、
 *    片源是「Media3 不可靠 seek」的容器（MKV）、且设备不支持 GL ES 3.0 但支持
 *    embed VO（[Device.mpvEmbed]）→ mpv 走 `vo=mediacodec_embed` + `hwdec=mediacodec`。
 *    支持 GL ES 3.0 的设备（[Device.glEs3]）走 **GL 硬解**（`vo=libmpv` +
 *    `mediacodec,auto-safe`）：embed 直出没有色彩管理，DV / HDR 片源偏色；GL3
 *    设备的 GL 链路由 libplacebo 做色彩管理。MKV 即使有索引也优先 mpv（Media3
 *    的 MKV seek 在 RK 上不可靠）。
 * 2. **Media3**（[DecodeMode.MEDIA3]）：其余有平台硬解的非 DV 片源（MP4 / TS /
 *    其他容器且非 MKV / 非原盘 / 无代理），以及设备真能输出 DV 的 P5 / P8。
 *    无 DV 能力的设备不交 Media3：平台解码器丢 DV 元数据，直出正是紫图来源。
 * 3. **mpv 软解**（[DecodeMode.MPV_SOFT]）：DV P5（IPTPQc2 少了 RPU 硬解发绿紫，
 *    平台解码同样不行）、没平台硬解，或片源没有硬解能力（或关闭 HDR 直出时的
 *    HDR10+ SDR 需求）。软解是兜底，不参与 embed。
 *
 * DV 回落：设备无 DV 能力（或关闭 HDR 直出）时 DV 一律留 mpv 整形——P5 软解、
 * P7 / P8 硬解（in-band RPU 已按 PTS 注入成 DOVI side data，libplacebo
 * reshape 后走 SDR tone-map）。原盘、带代理的源也留 mpv（Media3 不认识
 * 盘结构 / 不走代理）。
 *
 * 手动选择（设置页「解码方式」）：
 * - [DecodePreference.AUTO]：按上面规则自动。
 * - [DecodePreference.MPV_EMBED]：一律 mpv 硬解直出（embed）；Media3 的 DV 直出 / 字幕
 *   也放弃，由用户显式承担。
 * - [DecodePreference.MEDIA3]：非原盘、无代理、且 Media3 能可靠 seek 的片源一律
 *   Media3（含 MKV）；原盘 / 代理 / 缺索引的 MKV 退回 mpv 并写明原因。
 * - [DecodePreference.MPV_GL]：一律 mpv GL（libmpv 渲染 API，硬解优先）。
 * - [DecodePreference.MPV_SOFT]：一律 mpv 软解（`hwdec=no`）。
 */
object TvRoutePolicy {

    data class Device(
        val dvDisplay: Boolean = false,
        val dvDecoder: Boolean = false,
        /**
         * 平台 DV 解码器覆盖的 profile 集合（[DisplayHdr.dvDecoderProfiles]）；
         * 空集 = 未知，退回「有任意 DV 解码器」的旧口径。
         */
        val dvProfiles: Set<Int> = emptySet(),
        /**
         * 设备有平台硬件解码器的视频编码（归一编码名集合，键为 [AVCodec] 的
         * 枚举名，如 `H264` / `HEVC`；由 [VideoDecoderProbe] 探测）。
         */
        val hardwareDecoders: Set<String> = emptySet(),
        /**
         * 片源是 Matroska（MKV）容器（[MatroskaProbe.probeInfo] 判定）。MKV 的
         * seek 在 Media3 上不可靠（缺 Cues 是 Unseekable 直接回片头；有 Cues 在
         * RK 盒子上也会失败），优先 mpv。true = MKV；false = 确认非 MKV（默认，
         * 未探测也按非 MKV）；null = 探测失败 / 未知容器，保守按 mpv 优先。
         */
        val matroska: Boolean? = false,
        /**
         * 片源在 Media3 下能不能可靠 seek（[MatroskaProbe] 判定：只对 MKV 有意义，
         * 有 Cues → true；缺 Cues → false。非 MKV 留 null，按容器正常走）。
         */
        val media3Seekable: Boolean? = null,
        /**
         * 片源带字幕轨（内嵌或服务端外挂）。MKV 走 mpv embed 时字幕画不出来，
         * 所以可 seek 且带字幕的 MKV 自动路由到 Media3（字幕 / 选轨可用）。
         */
        val hasSubtitles: Boolean = false,
        /** mpv 是否支持 `vo=mediacodec_embed` 硬解直出（设备能力探测）。 */
        val mpvEmbed: Boolean = false,
        /**
         * 设备是否支持 OpenGL ES 3.0（[GlesProbe]）。自动路由里 embed 直出只在
         * 不支持 GL3 的设备上用；GL3 设备走 GL 渲染（libplacebo 色彩管理），
         * 否则 DV / HDR 直出偏色。默认 false = 老设备口径（embed 可用）。
         */
        val glEs3: Boolean = false,
    )

    data class Decision(
        val engine: EngineId,
        /**
         * mpv 会话是否用 vo=mediacodec_embed（仅 engine=MPV 时有意义）。
         * 自动与手动（[DecodePreference.MPV_EMBED]）都会按设备能力置位。
         */
        val mpvEmbed: Boolean = false,
        /** mpv 会话是否强制软解（仅 engine=MPV 时有意义）。 */
        val forceSoftDecode: Boolean = false,
        /**
         * 实际生效的解码方式（展示 / 日志用）：`mpv 硬解（embed）` / `mpv 硬解` /
         * `Media3 硬解` / `mpv 软解`；走 Media3 时是 [DecodeMode.MEDIA3]。
         */
        val mode: DecodeMode? = null,
        /**
         * 非降级说明（如 `DV 原盘 → mpv 整形`），播放页「说明」行 / chips 显示；
         * 无特殊说明为 null。
         */
        val note: String?,
        /**
         * 降级说明（如 `DV P5 → SDR（需代理）`），播放页「降级」行 / chips 显示；
         * 没降级为 null。
         */
        val degradation: String? = null,
    )

    fun decide(
        disc: Boolean,
        dvProfile: Int?,
        hasProxy: Boolean,
        device: Device,
        hdrEnabled: Boolean = true,
        videoCodec: String? = null,
        preference: DecodePreference = DecodePreference.AUTO,
        hdr10PlusToMedia3: Boolean = true,
    ): Decision {
        val codec = avCodecOf(videoCodec)
        // 片源编码未知（如本地源无编码元数据）/ 硬解集合为空（探测失败）时能力算
        // 「未知」：不武断软解，按硬解起播；软解只在明确探测到没有该编码硬解时兜底。
        val hwKnown = device.hardwareDecoders.isNotEmpty() && codec != null
        val hasHw = hwKnown && codec!!.name in device.hardwareDecoders
        // 自动路由的 embed 闸门：设备支持 GL ES 3.0 时走 GL 渲染（libplacebo 色彩
        // 管理 / tone mapping），embed 直出没有色彩管理、DV / HDR 偏色，只在
        // 不支持 GL3 的设备（老盒子 GL 链路会崩）上才用。手动档不受此闸门限制
        // （用户显式选 embed 由用户承担）。
        val autoAllowEmbed = hdrEnabled && !device.glEs3
        // ---- 手动解码方式优先（用户显式选择） ----
        when (preference) {
            DecodePreference.MPV_SOFT -> return Decision(
                EngineId.MPV, mpvEmbed = false, forceSoftDecode = true,
                mode = DecodeMode.MPV_SOFT, note = "手动：mpv 软解",
            )
            DecodePreference.MPV_GL -> {
                // 只走 GL（不 embed）；DV P5 / 没硬解时降软解，note 跟实际模式一致。
                val d = mpvDecision(
                    device, dvProfile, videoCodec = videoCodec, note = null, allowEmbed = false,
                )
                return d.copy(
                    note = if (d.mode == DecodeMode.MPV_SOFT) {
                        "手动：mpv 软解" + softReasonSuffix(dvProfile, device, codec)
                    } else {
                        "手动：mpv 硬解（GL）"
                    },
                )
            }
            DecodePreference.MPV_EMBED -> {
                // 用户显式要 mpv 硬解直出：优先 mpv embed；HDR 直出关闭时 embed 不能
                // tone-map 到 SDR，退回 GL。DV P5 / 缺硬解仍落软解（note 写清原因）。
                val d = mpvDecision(
                    device, dvProfile, videoCodec = videoCodec, note = null,
                    allowEmbed = hdrEnabled,
                )
                return d.copy(
                    note = when (d.mode) {
                        DecodeMode.MPV_EMBED -> "手动：mpv 硬解（embed）"
                        DecodeMode.MPV_HW -> "手动：mpv 硬解（GL）"
                        else -> "手动：mpv 软解" + softReasonSuffix(dvProfile, device, codec)
                    },
                )
            }
            DecodePreference.MEDIA3 -> {
                // 手动选 Media3：原盘 / 带代理 / MKV 缺索引没法用 Media3：
                // 原盘结构 Media3 不认识，代理 Media3 不走，缺 Cues 时 Media3
                // SeekMap.Unseekable 快进回片头 → 退回 mpv（写清原因）。
                if (disc || hasProxy) {
                    return mpvDecision(
                        device, dvProfile, videoCodec = videoCodec,
                        note = if (disc) "原盘需 mpv 整形" else "代理仅 mpv 支持",
                        allowEmbed = hdrEnabled,
                    )
                }
                if (device.media3Seekable == false) {
                    val d = mpvDecision(
                        device, dvProfile, videoCodec = videoCodec, note = null,
                        allowEmbed = hdrEnabled,
                    )
                    return d.copy(
                        note = if (d.mode == DecodeMode.MPV_SOFT) {
                            "MKV 无索引 → mpv 软解（seek 可靠）"
                        } else {
                            "MKV 无索引 → mpv 硬解（seek 可靠）"
                        },
                    )
                }
                return Decision(EngineId.MEDIA3, mode = DecodeMode.MEDIA3, note = "手动：Media3 硬解")
            }
            DecodePreference.AUTO -> Unit
        }

        // ---- 自动：按设备能力 ----
        // 1. 原盘 / 带代理：Media3 处理不了，一律 mpv（embed 可用且 HDR 直出开启时
        //    embed 硬解；关闭 HDR 直出时用 GL 才能做 SDR tone mapping）。
        //    原盘是 DV 时说明「DV 原盘 → mpv 整形」（不是降级）；带代理只有 P5 标
        //    降级 SDR（P7 / P8 留 mpv 走 RPU 注入 + SDR tone-map，不写降级）。
        if (disc || hasProxy) {
            return mpvDecision(
                device, dvProfile, videoCodec = videoCodec,
                note = if (disc && dvProfile != null) "DV 原盘 → mpv 整形" else null,
                degradation = if (dvProfile == 5 && hasProxy) "DV P5 → SDR（需代理）" else null,
                allowEmbed = autoAllowEmbed,
            )
        }

        // 2. DV：设备真能输出 DV 且 HDR 直出开启 → P5 / P8 交 Media3 直出。
        //    其余（无 DV 能力、或关闭 HDR 直出）一律回落 mpv 整形：P5 软解
        //    （IPTPQc2 少了 RPU 硬解 / 平台解码都发绿紫），P7 / P8 硬解
        //    （in-band RPU 已按 PTS 注入成 DOVI side data，libplacebo
        //    reshape 后走 SDR tone-map）。
        //    平台 MediaCodec 丢 DV 元数据直出正是紫图来源，
        //    无 DV 能力的设备不交给它。
        if (dvProfile != null) {
            val dvCapable = device.dvDisplay && device.dvDecoder
            val dvProfileCovered = device.dvProfiles.isEmpty() || dvProfile in device.dvProfiles
            val dvDirect = dvCapable && dvProfileCovered
            if (hdrEnabled && dvDirect && (dvProfile == 5 || dvProfile == 8)) {
                return Decision(EngineId.MEDIA3, mode = DecodeMode.MEDIA3, note = null)
            }
            // P7 带字幕例外（2026-12-26 真机实测）：非 DV 直出且不支持 GL ES 3.0
            // 的设备（RK3528 等老盒子）P7 会落 mpv embed（vo=mediacodec_embed），
            // 而 embed 完全不渲染字幕 / OSD，TvPlaybackSession 也会拦截字幕切换，
            // 导致内嵌与外挂字幕都不可用。若片源带字幕、容器 seek 可靠
            // （MKV 需确认有 Cues；已知非 MKV 如 MP4 也可；容器未知保守跳过）
            // 且平台有该编码硬解，改交 Media3：Media3 在无 DV 显示设备上按 BL
            // 硬解 P7（DolbyVisionBaseLayerVideoRenderer），字幕由 SubtitleView
            // （文本 / PGS 位图）渲染并支持服务端外挂字幕；Media3 失败再回退
            // mpv embed（TvPlaybackActivity 的 engineFallback 路径）。
            // 无字幕 P7 / GL3 设备（走 MPV GL 有字幕渲染）/ 真 DV 直出设备不变。
            // hdrEnabled=false（用户关「HDR 直出」）时不交 Media3：与非 DV 分支
            // 同口径（Media3 没有强制 SDR tone-map 手段，不自动接管关闭直出的源）。
            if (dvProfile == 7 && hdrEnabled && !dvDirect && hasHw &&
                !device.glEs3 && device.mpvEmbed && device.hasSubtitles &&
                (device.matroska == false ||
                    (device.matroska == true && device.media3Seekable == true))
            ) {
                return Decision(
                    EngineId.MEDIA3, mode = DecodeMode.MEDIA3,
                    note = "DV P7 带字幕 → Media3 硬解",
                )
            }
            return mpvDecision(
                device, dvProfile, videoCodec = videoCodec, note = null,
                allowEmbed = autoAllowEmbed,
            )
        }

        // 3. 非 DV：按设备能力与容器选：
        //    - MKV（Media3 的 MKV seek 不可靠）或容器探测失败 / 未知（保守留 mpv）→
        //      mpv；HDR 直出关闭 / 关闭「HDR10+ 切 Media3」也留 mpv（Media3 没有
        //      强制 SDR 手段，开关关闭时也不该自动接管）。
        //    - 其余有平台硬解 → Media3 硬解。
        //    - 平台明确探测到没有该编码硬解 → mpv 软解兜底并写降级说明。
        if (isMpvPreferred(device) || !hdrEnabled || !hdr10PlusToMedia3) {
            val d = mpvDecision(
                device, null, videoCodec = videoCodec, note = null,
                allowEmbed = autoAllowEmbed,
            )
            val containerNote = when {
                device.media3Seekable == false -> if (d.mode == DecodeMode.MPV_SOFT) {
                    "MKV 无索引 → mpv 软解（seek 可靠）"
                } else {
                    "MKV 无索引 → mpv 硬解（seek 可靠）"
                }
                device.matroska == true -> when (d.mode) {
                    DecodeMode.MPV_EMBED -> "MKV → mpv 硬解（embed 直出）"
                    DecodeMode.MPV_HW -> "MKV → mpv 硬解（seek 可靠）"
                    else -> null
                }
                device.matroska == null -> when (d.mode) {
                    DecodeMode.MPV_EMBED -> "容器未知 → mpv 硬解（embed 直出）"
                    DecodeMode.MPV_HW -> "容器未知 → mpv 硬解"
                    else -> null
                }
                else -> null
            }
            val hdrNote = when {
                !hdrEnabled -> "HDR 直出关闭 → mpv SDR"
                !hdr10PlusToMedia3 -> "已关闭 HDR10+ 切 Media3 → mpv"
                else -> null
            }
            return d.copy(note = listOfNotNull(containerNote, hdrNote).joinToString(" · ").ifBlank { null })
        }
        if (hasHw) {
            // 设备有该编码硬解：交 Media3 硬解（DV 规则已先判）。
            val note = if (device.matroska == true && device.hasSubtitles) {
                "MKV 字幕 → Media3 硬解"
            } else {
                "${codec!!.label} → Media3 硬解"
            }
            return Decision(EngineId.MEDIA3, mode = DecodeMode.MEDIA3, note = note)
        }
        if (!hwKnown) {
            // 编码未知 / 硬解探测失败：不武断软解，交 mpv 硬解起播（有 embed 用 embed）。
            return mpvDecision(
                device, null, videoCodec = videoCodec, note = null,
                allowEmbed = autoAllowEmbed,
            )
        }
        // 平台明确没有该编码硬解：mpv 软解兜底并写清降级原因。
        return Decision(
            EngineId.MPV, mpvEmbed = false, forceSoftDecode = true,
            mode = DecodeMode.MPV_SOFT, note = null,
            degradation = "${codec!!.label} 无平台硬解 → mpv 软解",
        )
    }

    /**
     * 片源是否优先走 mpv：
     * - MKV 容器、容器探测失败（matroska=null，保守按未知 → mpv），或 Media3
     *   seek 明确不可靠（缺 Cues，media3Seekable=false）；
     * - MKV 带字幕且确认有 Cues 时例外：交给 Media3 才能渲染字幕 / 选轨；
     *   无字幕的 MKV 维持 mpv embed（实测 seek / 直出更稳）。
     * 探明是非 MKV（matroska=false）且 seek 无异常时不触发这里。
     */
    private fun isMpvPreferred(device: Device): Boolean =
        device.media3Seekable == false ||
            device.matroska == null ||
            (device.matroska == true && (!device.hasSubtitles || device.media3Seekable != true))

    /**
     * mpv 侧的决策：硬解优先；设备有 embed 能力且允许 embed 且硬解可用时用
     * embed，否则面向 GL；DV P5 或明确缺该编码硬解时软解兜底。
     */
    private fun mpvDecision(
        device: Device,
        dvProfile: Int?,
        note: String?,
        degradation: String? = null,
        videoCodec: String? = null,
        allowEmbed: Boolean = true,
    ): Decision {
        // DV P5 走 mpv 软解（IPTPQc2 少了 RPU 会发绿紫）；其余硬解优先。
        // 硬解能力未知（编码未知或 hardwareDecoders 空集 = 探测失败）时不武断软解，
        // 按硬解起播（软解只在明确探测到没有该编码硬解时兜底）。
        val codec = avCodecOf(videoCodec)
        val hwKnown = device.hardwareDecoders.isNotEmpty() && codec != null
        val hasHw = !hwKnown || codec!!.name in device.hardwareDecoders
        if (dvProfile == 5 || !hasHw) {
            val softDegradation = if (!hasHw) {
                "${codec!!.label} 无平台硬解 → mpv 软解"
            } else {
                null
            }
            return Decision(
                EngineId.MPV, mpvEmbed = false, forceSoftDecode = true,
                mode = DecodeMode.MPV_SOFT, note = note,
                degradation = degradation ?: softDegradation,
            )
        }
        val embed = allowEmbed && device.mpvEmbed
        return Decision(
            EngineId.MPV, mpvEmbed = embed, forceSoftDecode = false,
            mode = if (embed) DecodeMode.MPV_EMBED else DecodeMode.MPV_HW,
            note = note, degradation = degradation,
        )
    }

    /** 手动档落软解时的括号原因；没有明确原因返回空串。 */
    private fun softReasonSuffix(dvProfile: Int?, device: Device, codec: AVCodec?): String = when {
        dvProfile == 5 -> "（DV P5 需软解）"
        device.hardwareDecoders.isNotEmpty() && codec != null &&
            codec.name !in device.hardwareDecoders -> "（${codec.label} 无平台硬解）"
        else -> ""
    }

    /** 片源编码归一到 [AVCodec]（各源写法不一：`h264` / `avc1` / `H.265` / `x265` / `mpeg2video`）。 */
    internal fun avCodecOf(codec: String?): AVCodec? {
        val normalized = codec?.trim()?.uppercase()?.replace(".", "")?.replace("-", "")
            ?.replace("_", "") ?: return null
        return when (normalized) {
            "H264", "AVC", "AVC1", "X264" -> AVCodec.H264
            "H265", "HEVC", "X265" -> AVCodec.HEVC
            "VP8" -> AVCodec.VP8
            "VP9" -> AVCodec.VP9
            "AV1", "AV01" -> AVCodec.AV1
            "MPEG2", "MPEG2VIDEO" -> AVCodec.MPEG2
            "MPEG4", "MPEG4VIDEO", "MP4V" -> AVCodec.MPEG4
            "VC1", "WVC1" -> AVCodec.VC1
            "WMV3" -> AVCodec.WMV3
            else -> null
        }
    }

    /**
     * 「解码方式」行右侧的当前值（设置页）：枚举名 → 中文标签。
     */
    fun decodePreferenceLabel(name: String): String = when (name) {
        "MPV_EMBED" -> "mpv 硬解（embed）"
        "MEDIA3" -> "Media3 硬解"
        "MPV_GL" -> "mpv 硬解（GL）"
        "MPV_SOFT" -> "mpv 软解"
        else -> "自动"
    }
}

/** 用户设置里的「解码方式」（TV 设置页）。默认 [AUTO]。 */
enum class DecodePreference(val label: String) {
    AUTO("自动（按设备能力）"),
    MPV_EMBED("mpv 硬解（embed 直出）"),
    MEDIA3("Media3 硬解"),
    MPV_GL("mpv 硬解（GL 渲染）"),
    MPV_SOFT("mpv 软解"),
    ;

    companion object {
        fun fromName(name: String?): DecodePreference =
            entries.firstOrNull { it.name == name } ?: AUTO
    }
}

/**
 * 路由结果的解码方式（实际生效的那个，显示 / 日志用）。
 */
enum class DecodeMode(val label: String) {
    MPV_EMBED("mpv 硬解（embed）"),
    MPV_HW("mpv 硬解"),
    MPV_SOFT("mpv 软解"),
    MEDIA3("Media3 硬解"),
    ;
}

/** 视频编码：展示名（规格行 / 路由说明）+ MediaCodec MIME（[VideoDecoderProbe] 探测）。 */
enum class AVCodec(val label: String, val mime: String) {
    H264("H.264", "video/avc"),
    HEVC("HEVC", "video/hevc"),
    VP8("VP8", "video/x-vnd.on2.vp8"),
    VP9("VP9", "video/x-vnd.on2.vp9"),
    AV1("AV1", "video/av01"),
    MPEG2("MPEG-2", "video/mpeg2"),
    MPEG4("MPEG-4", "video/mp4v-es"),
    VC1("VC-1", "video/wvc1"),
    WMV3("WMV3", "video/x-ms-wmv"),
    ;

    companion object {
        /** 所有支持的编码（[VideoDecoderProbe] 逐项探测用）。 */
        val ALL: List<AVCodec> = entries
    }
}
