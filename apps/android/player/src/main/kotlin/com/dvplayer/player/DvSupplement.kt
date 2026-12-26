package com.dvplayer.player

/**
 * DV 补判读到 profile 后的处理动作（纯逻辑，可单测）。
 *
 * 背景：网络源的 DV profile 靠 mpv 打开文件后从容器头报出
 * （`current-tracks/video/dolby-vision-profile`）。P5 按既有规则退回软解
 * （IPTPQc2；软解自带 RPU，链路最稳）。P7 / P8 保持硬解：in-band RPU
 * 已按 PTS 注入成 DOVI side data，软硬解同一条 reshape 路径，呈现走
 * SDR tone-map——手机显示端不是 DV 屏，DV 要经整形再 tone map。
 *
 * 但补判执行时可能已经是软解：P5 可能在起播前就切好（本地 / 远端探测命中），
 * 用户也可能手动切过软解。这时动作是「保持」（不用再切、不用重建视频链），
 * 日志文案必须按实际解码状态分支——对着软解说「保持硬解」与实际行为相反，
 * 误导现场排查。
 *
 * 分支（按实际解码状态）：
 * - hwdec 已是 no → 保持软解（与 profile 无关）；
 * - hwdec 是硬解且 profile ≠ 5 → 保持硬解（P7 / P8 不为正确性切软解，
 *   呈现走 SDR tone-map）；
 * - hwdec 是硬解且 profile = 5 → 切软解 + 重建视频链。
 */
object DvSupplement {

    /** 补判处理动作。 */
    enum class Action {
        /** 保持硬解（P7 / P8：硬解帧已注入 RPU、libplacebo reshape，呈现走 SDR tone-map）。 */
        KEEP_HWDEC,

        /** 保持软解（补判前已是软解：起播前探测命中或用户手切，无需重建视频链）。 */
        KEEP_SOFT,

        /** 切软解 + 重建视频链（P5：IPTPQc2 按既有规则切软解，软解自带 RPU）。 */
        SWITCH_SOFT,
    }

    /**
     * @param profile 容器报出的 DV profile（5 / 7 / 8）
     * @param hwdec mpv `hwdec` 属性当前值；null = 读不到（按硬解对待，P5 仍尝试切）
     */
    fun decide(profile: Int, hwdec: String?): Action = when {
        hwdec == "no" -> Action.KEEP_SOFT
        profile != 5 -> Action.KEEP_HWDEC
        else -> Action.SWITCH_SOFT
    }

    /**
     * mpv embed（`vo=mediacodec_embed`）下是否需要关闭 `hwdec-software-fallback`。
     *
     * P7 双轨的 EL 增强层和 BL 共用同一个 Surface，EL 硬解配置必然失败
     * （`connect: already connected`）。若允许软件回退，EL 会起一个 1080p 10-bit
     * HEVC 软解，`f_enhancement_pair` 在等到匹配 EL 帧之前不会放行 BL，embed VO
     * 就迟迟拿不到首帧；而 `vo=mediacodec_embed` 本身又不消费 enhancement_layer。
     * 关闭软件回退后 EL 解码失败置 `force_eof`；配合 mpv 补丁 0002（检测
     * forced EOF 时不建 pair）走 BL-only 降级。单靠 EOF 本身并不会让上游
     * pair filter 放行 BL（EOF 传不进 pair，反而扣住 BL 帧导致卡死）。
     *
     * 只限 embed + P7；其它情况保留默认软解回退（普通片源 hwdec 失败还能兜底）。
     */
    fun embedDisablesSoftwareFallback(embed: Boolean, profile: Int?): Boolean =
        embed && profile == 7
}