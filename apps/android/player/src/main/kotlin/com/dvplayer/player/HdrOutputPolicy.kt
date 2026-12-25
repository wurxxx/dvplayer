package com.dvplayer.player

/** 显示端声明的 HDR 类型（与 Android `Display.HdrCapabilities.HDR_TYPE_*` 对应）。 */
enum class HdrType { HDR10, HLG, DOLBY_VISION, HDR10_PLUS }

/**
 * 平台 Dolby Vision 解码器按 profile 的覆盖情况（[DisplayHdrProbe] 从
 * `MediaCodecList` 的 `profileLevels` 归并，JVM 单测钉住）。
 *
 * @param any 设备有任意 `video/dolby-vision` 解码器（含无法归并 profile 的）
 * @param profiles 平台解码器声明的 DV profile 集合（5 / 7 / 8 / 9…）
 */
data class DvDecoderSupport(
    val any: Boolean = false,
    val profiles: Set<Int> = emptySet(),
) {
    /** 有没有能解 [profile] 的平台解码器；null profile（未知）只看 [any]。 */
    fun supports(profile: Int?): Boolean =
        if (profile == null) any else profile in profiles
}

/**
 * 显示端 HDR 能力快照（[DisplayHdrProbe] 采集）。
 *
 * @param types 显示端声明的 HDR 类型；空集且 [typesKnown]=false 表示拿不到（API < 24
 *   或探测失败），此时退回旧的「峰值亮度 ≥ 1000 nit」判据
 * @param peakNits `desiredMaxLuminance`（nit）；拿不到为 -1
 * @param hasDolbyVisionDecoder 设备有平台 Dolby Vision 解码器（`video/dolby-vision`）
 * @param dvDecoderProfiles 平台解码器声明的 DV profile 集合（`MediaCodecInfo.profileLevels`）
 * @param typesKnown 是否成功拿到显示端的类型声明；成功但列表为空 = 明确不支持任何 HDR
 */
data class DisplayHdr(
    val types: Set<HdrType> = emptySet(),
    val peakNits: Float = -1f,
    val hasDolbyVisionDecoder: Boolean = false,
    val typesKnown: Boolean = types.isNotEmpty(),
    val dvDecoderProfiles: Set<Int> = emptySet(),
) {
    /**
     * 能不能按 HDR10 直出：显示端声明了 HDR10 即可（电视由显示端按自己的曲线
     * 映射）；拿不到类型声明（手机 / 老设备）时退回旧的峰值判据（≥ 1000 nit）。
     */
    val hdr10Capable: Boolean
        get() = if (typesKnown) {
            HdrType.HDR10 in types
        } else {
            peakNits >= HdrOutputPolicy.HDR_CAPABLE_PEAK_NITS
        }

    /** 能不能按 HLG 直出：同上，类型声明优先，拿不到才看峰值。 */
    val hlgCapable: Boolean
        get() = if (typesKnown) {
            HdrType.HLG in types
        } else {
            peakNits >= HdrOutputPolicy.HDR_CAPABLE_PEAK_NITS
        }

    /** 能不能真正输出 Dolby Vision：显示端支持 DV 且设备有平台 DV 解码器。 */
    val dvCapable: Boolean
        get() = HdrType.DOLBY_VISION in types && hasDolbyVisionDecoder

    /** 平台 DV 解码器按 profile 的支持（见 [DvDecoderSupport]）。 */
    val dvDecoderSupport: DvDecoderSupport
        get() = DvDecoderSupport(any = hasDolbyVisionDecoder, profiles = dvDecoderProfiles)

    /**
     * 能不能把 [profile] 的 DV 直出：显示端声明 DV 且有能解该 profile 的平台解码器。
     * 未知 profile（null）退回「有任意 DV 解码器」的旧口径。
     */
    fun canOutputDv(profile: Int?): Boolean =
        dvCapable && dvDecoderSupport.supports(profile)
}

/**
 * HDR / Dolby Vision 输出策略（纯决策，JVM 单测钉住）。
 *
 * 背景：
 * - mpv 走 EGL，只能通过 surface dataspace / colorspace 把 PQ / HLG 交给显示端，
 *   写不了 DV 的 RPU / 动态元数据（显示端不认 DV）。
 * - P5 的 BL 是 IPTPQc2，没有 HDR10 兼容层，只能 SDR tone map。
 * - P7 / P8：DV 要经 RPU 整形后才能正确呈现；手机显示端不是 DV 屏，因此
 *   一律 SDR tone map。硬解帧已按 PTS 注入 in-band RPU（decoder format
 *   `dolbyvision`），BL-only 时代的固定补偿已移除。
 * - 非 DV 的 HDR10 / HLG：显示端声明支持对应类型就直出，否则 SDR tone map。
 */
object HdrOutputPolicy {

    /** 拿不到显示端 HDR 类型声明时的峰值门槛（手机 / 老设备旧判据）。 */
    const val HDR_CAPABLE_PEAK_NITS = 1000f

    data class Decision(
        /** true = 把 PQ / HLG 交给显示端；false = mpv 做 SDR tone mapping。 */
        val passthrough: Boolean,
        /** 实际输出标签，如 `HDR10` / `DV P8 → HDR10` / `HLG → SDR` / `SDR`。 */
        val output: String,
        val reason: String,
    )

    /**
     * 起播前预判：显示端有没有任何 HDR 直出能力（不按片源）。
     * false 时调用方应在 load 前把 mpv 置为 SDR，消掉首帧直出窗口。
     */
    fun canPassthrough(display: DisplayHdr, hdrEnabled: Boolean): Boolean {
        if (!hdrEnabled) return false
        return display.hdr10Capable || display.hlgCapable
    }

    /**
     * 片源色彩参数就绪后的输出决策。
     *
     * @param gamma mpv `video-params/gamma`：`pq` / `hlg` / 其它（SDR）
     * @param dvProfile 已知的 DV profile（5 / 7 / 8…）；非 DV 为 null
     * @param display 显示端能力
     * @param hdrEnabled 用户设置里的「HDR 直出」
     */
    fun decide(
        gamma: String?,
        dvProfile: Int?,
        display: DisplayHdr,
        hdrEnabled: Boolean,
    ): Decision {
        if (!hdrEnabled) {
            return Decision(false, "SDR", "已关闭 HDR 直出")
        }
        val g = gamma?.trim()?.lowercase().orEmpty()
        if (g != "pq" && g != "hlg") {
            return Decision(false, "SDR", "SDR 片源")
        }
        if (dvProfile != null) {
            if (dvProfile == 5) {
                return Decision(false, "DV P5 → SDR", "P5 是 IPTPQc2，没有 HDR10 兼容层")
            }
            // DV 要经 RPU 整形后才能正确呈现；手机显示端不是 DV 屏，
            // P7 / P8 一律 SDR tone map。硬解帧已按 PTS 注入 in-band RPU
            // （decoder format `dolbyvision`），BL-only 时代的固定补偿已移除。
            return Decision(
                false,
                "DV P$dvProfile → SDR",
                "DV 需整形后 tone map 到 SDR",
            )
        }
        if (g == "hlg") {
            return if (display.hlgCapable) {
                Decision(true, "HLG", "显示端支持 HLG，直出")
            } else {
                Decision(false, "HLG → SDR", "显示端不支持 HLG，SDR tone mapping")
            }
        }
        return if (display.hdr10Capable) {
            Decision(true, "HDR10", "显示端支持 HDR10，直出")
        } else {
            Decision(false, "HDR10 → SDR", "显示端不支持 HDR10，SDR tone mapping")
        }
    }

    /**
     * 播放页「实际输出」标签：以 native 实际生效的直通状态为准（mpv 的
     * `target-colorspace-hint` 在直出时是 `yes`，SDR 回退 / 无 EGL colorspace
     * 强制 SDR 时是 `no`）。
     *
     * @return 还没解出视频参数（gamma 为空）时返回 null
     */
    fun outputLabel(gamma: String?, dvProfile: Int?, passthroughActive: Boolean): String? {
        val g = gamma?.trim()?.lowercase().orEmpty()
        if (g.isEmpty()) return null
        if (g != "pq" && g != "hlg") return "SDR"
        if (dvProfile != null) {
            return when {
                passthroughActive -> "DV P$dvProfile → HDR10"
                dvProfile == 5 -> "DV P5 → SDR"
                else -> "DV P$dvProfile → SDR"
            }
        }
        return when (g) {
            "hlg" -> if (passthroughActive) "HLG" else "HLG → SDR"
            else -> if (passthroughActive) "HDR10" else "HDR10 → SDR"
        }
    }
}
