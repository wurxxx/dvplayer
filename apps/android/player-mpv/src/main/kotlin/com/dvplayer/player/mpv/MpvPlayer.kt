package com.dvplayer.player.mpv

import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.dvplayer.player.AudioPassthrough
import com.dvplayer.player.CacheBudget
import com.dvplayer.player.ChapterInfo
import com.dvplayer.player.DisplayHdr
import com.dvplayer.player.DiscEditions
import com.dvplayer.player.DiscTitle
import com.dvplayer.player.DvProfileWindow
import com.dvplayer.player.DvSupplement
import com.dvplayer.player.EngineId
import com.dvplayer.player.HdrOutputPolicy
import com.dvplayer.player.HdrType
import com.dvplayer.player.OutputInfo
import com.dvplayer.player.PlaybackState
import com.dvplayer.player.PlayerEngine
import com.dvplayer.player.PlayerEvent
import com.dvplayer.core.SubtitleStyle
import com.dvplayer.player.TrackInfo
import com.dvplayer.player.TrackKind
import java.util.Locale

/**
 * mpv 内核，实现 [PlayerEngine] 契约（A4）。
 *
 * `command` / `setProperty` / `getProperty` 内部走 libmpv 的命令队列，可以从主线程
 * 调用；`attach` / `detach` 只是投递 Surface，也是非阻塞的。
 *
 * 状态推送用 200ms 的轮询线程读 mpv 属性（libmpv 的属性读取本身是线程安全的），
 * 比再往 native 里加一套事件回调简单，也足够驱动进度条。
 */
class MpvPlayer(
    private val verbose: Boolean = false,
    /**
     * 走 vo=mediacodec_embed（MediaCodec 直出 Surface，不经 EGL/GPU）。TV 盒子
     * （RK / Mali）上规避 GPU 采样黑屏与 4K 丢帧，见 docs §10.1。
     */
    val embed: Boolean = false,
) : PlayerEngine {

    override val id: EngineId = EngineId.MPV

    private companion object {
        const val TAG = "DvMpv"

        /**
         * 起播宽限。网络源（尤其是加了代理的 NAS）打开流可能要几秒，
         * 超过这个时间还没有时长 / 位置 / 轨道，就当打不开。
         * 15 秒会误伤慢源：有些外网源建连就要十几秒，在这儿掐断用户
         * 反而看到失败蒙层；放宽到 30 秒，代价只是真死流的报错晚一点。
         */
        const val StartupTimeoutMs = 30_000L

        /** 打开失败时 mpv 会退回 idle；刚提交 loadfile 的短暂 idle 不算。 */
        const val IdleGraceMs = 1_500L

        /**
         * 拿不到显示端 HDR 类型声明时的峰值门槛（旧判据，见 [HdrOutputPolicy]）。
         */
        const val HdrCapablePeakNits = HdrOutputPolicy.HDR_CAPABLE_PEAK_NITS

        /**
         * 「系统默认」字体下发给 mpv 的字族。mpv 的 `sub-font` 是粘性属性，
         * 默认值就是 `sans-serif`；为空时跳过会让播放中切回默认字体不生效。
         */
        const val DefaultSubFontFamily = "sans-serif"

        /** 缓存预算运行时精化的等待上限：直播流没有 duration，30 秒后放弃。 */
        const val CacheRefineTimeoutMs = 30_000L
    }

    private var handle: Long = MpvNative.create(verbose, embed)

    /** [load] 的时间点（elapsedRealtime）；起播看门狗用。0 = 还没 load 过。 */
    @Volatile
    private var loadAtMs = 0L

    /** 这一次 load 是否已经起播：读到时长 / 位置 / 轨道即算。 */
    @Volatile
    private var loadStarted = false

    /** 错误只报一次，避免每 200ms 重复推给界面。 */
    @Volatile
    private var errorReported = false

    /** 轮询线程心跳：pollLoop 每圈顶部刷新。活锁时属性读永挂、心跳停摆。 */
    @Volatile
    private var lastPollAtMs = 0L

    /**
     * 轮询线程心跳是否停摆超过 [staleAfterMs]：硬解活锁时 libmpv 属性读攥锁
     * 永挂，mpv-state 线程回不到循环顶部，心跳停；健康慢源轮询照走（值不变
     * 也刷心跳）。读是单个 @Volatile 读，零锁——活锁时任何 libmpv 调用都会
     * 跟着挂。轮询没起（handle=0，已 close）按健康处理，不误报。
     */
    fun pollHeartbeatStalled(staleAfterMs: Long): Boolean {
        if (handle == 0L) return false
        return SystemClock.elapsedRealtime() - lastPollAtMs >= staleAfterMs
    }

    /**
     * `vo-configured` 的缓存值：pollLoop 每圈刷新。主线程 / Compose 协程读它
     * 是单个 @Volatile 读，零锁——活锁时直接调 [getProperty] 会攥着 mpv dispatch
     * 锁永挂（ANR），缓存值最多旧 200ms，且活锁时旧值也不影响判定（见
     * [TvPlaybackSession.reattachStalledSurfaceIfNeeded] 的心跳闸门）。
     */
    @Volatile
    private var cachedVoConfigured: Boolean = false

    /** 非阻塞读 `vo-configured`；活锁时返回最后一次轮询的缓存值。 */
    fun isVoConfigured(): Boolean = cachedVoConfigured

    /**
     * 本次 load 起播前强制软解。硬解活锁时引擎救不活（任何同步调用攥着
     * dispatch 锁永挂），只能重建实例以本旗标起播；口径同 DV P5 软解兜底。
     * 默认 false，正常路径零影响。
     */
    @Volatile
    var forceSoftDecode: Boolean = false

    /** 连续几次轮询都看到 idle-active=yes：一次可能是 loadfile 还没生效。 */
    @Volatile
    private var idlePolls = 0

    // —— 缓存预算（见 setCacheBudget / maybeRefineCacheBudget）——

    /** 「播放缓冲」MB 硬上限；0 = 没调过 setCacheBudget。 */
    @Volatile
    private var cacheCapMb = 0

    /** 「缓存时长」档位（分钟）；≤ 0 = 无限制。 */
    @Volatile
    private var cacheWindowMinutes = 0

    /** setCacheBudget 是否调用过；没调用就不做运行时精化。 */
    @Volatile
    private var cacheBudgetConfigured = false

    /** 本次 load 的预算是否已精化过（每个文件一次）。 */
    @Volatile
    private var cacheBudgetRefined = true

    /** 当前生效的预算字节数（精化比较用）。 */
    @Volatile
    private var appliedBudgetBytes = 0L

    @Volatile
    private var listener: PlayerEngine.Listener? = null

    /**
     * 起播后尽快读到 `container-fps` 并回调一次。MediaExtractor 对 mkv 不填
     * `KEY_FRAME_RATE`（帧率在 EBML 的 DefaultDuration 里），`FrameRateProbe`
     * 读不到，所以用 50ms 轮询补这条路径；越早切显示模式，起播丢帧越少。
     */
    @Volatile
    var onFrameRate: ((Double) -> Unit)? = null

    private var fpsThread: Thread? = null

    @Volatile
    private var running = true

    private var poller: Thread? = null

    /** 起播前请求、等文件打开后再执行的字幕。 */
    @Volatile
    private var pendingSubtitle: String? = null

    val isValid: Boolean get() = handle != 0L

    override fun attach(surface: Surface, width: Int, height: Int) {
        if (handle != 0L) MpvNative.attach(handle, surface, width, height)
    }

    override fun detach() {
        if (handle != 0L) MpvNative.detach(handle)
    }

    fun command(vararg args: String): String? =
        if (handle == 0L) "player 已释放" else MpvNative.command(handle, Array(args.size) { args[it] })

    fun setProperty(name: String, value: String): String? =
        if (handle == 0L) "player 已释放" else MpvNative.setProperty(handle, name, value)

    fun getProperty(name: String): String? =
        if (handle == 0L) null else MpvNative.getProperty(handle, name)

    /**
     * 字幕外观：字号 / 位置 / 字体 / 粗体 / 透明度 / 描边 / 阴影。
     *
     * 内嵌 ASS 默认只吃 `sub-ass-override=scale`（缩放 + 位置）；用户打开
     * 「覆盖 ASS 样式」后才切 force，把其余样式强加上去。`shadowSize` 没有
     * 独立的 mpv 阴影大小，映射为 `sub-blur`（边框高斯模糊）。
     */
    fun applySubtitleStyle(style: SubtitleStyle) {
        val normalized = style.normalized()
        setProperty("sub-scale", fmt(normalized.size))
        setProperty("sub-pos", fmt(normalized.position))
        setProperty("sub-bold", if (normalized.bold) "yes" else "no")
        setProperty("sub-color", normalized.textColorHex)
        setProperty("sub-outline-size", fmt(normalized.outlineSize))
        setProperty("sub-outline-color", normalized.outlineColor)
        setProperty("sub-shadow-offset", fmt(normalized.shadowOffset))
        setProperty("sub-shadow-color", normalized.shadowColor)
        setProperty("sub-blur", fmt(normalized.shadowSize))
        setProperty("sub-ass-override", if (normalized.assOverride) "force" else "scale")
        // `sub-font` 是粘性属性：为空（「系统默认」）时也要显式下发默认族，
        // 否则同一次播放里从其它字体切回默认不会生效。
        setProperty(
            "sub-font",
            normalized.resolvedFontFamily.ifEmpty { DefaultSubFontFamily },
        )
        setProperty("secondary-sub-scale", fmt(normalized.size * normalized.secondaryRatio))
        setProperty("secondary-sub-pos", fmt(normalized.secondaryPosition))
    }

    private fun fmt(value: Double): String = String.format(Locale.US, "%.3f", value)

    /**
     * HDR 直出开关（A5）。`false` 时 mpv 在 gpu VO 里做 HDR→SDR tone mapping，
     * EGLSurface 固定 sRGB；`true`（默认）把 PQ / HLG 交给显示端。
     */
    fun setHdrPassthrough(enabled: Boolean) {
        if (handle != 0L) MpvNative.setHdrPassthrough(handle, enabled)
    }

    /**
     * 屏幕的 HDR 峰值亮度（nit）；拿不到返回 -1。
     *
     * 直出时 mpv 只写 dataspace，真正的 tone mapping 由显示端按自己报的
     * 峰值做。手机屏通常只有 500–1000 nit，而 HDR10 母版按 1000–4000 nit
     * 制作、`max-luma` 往往是 PQ 名义的 10000，显示端只能硬压——暗部死黑、
     * 高光过曝、整体发灰发青。这个值用来判断「直出到底靠不靠谱」。
     */
    var displayHdrPeakNits: Float = -1f

    /**
     * 显示端声明的 HDR 类型（[com.dvplayer.player.DisplayHdrProbe] 采集）。
     * 空集 = 拿不到（手机 / 老设备），判定退回峰值亮度口径，见 [HdrOutputPolicy]。
     */
    var displayHdrTypes: Set<HdrType> = emptySet()

    /**
     * 是否成功拿到显示端的 HDR 类型声明（[DisplayHdr.typesKnown]）。取到且空集 =
     * 明确 SDR 屏，不能退回峰值阈值。
     */
    var displayHdrTypesKnown: Boolean = false

    /** 用户设置里的「HDR 直出」；关闭后 HDR10 / HLG / DV 一律 SDR tone mapping。 */
    var hdrPassthroughEnabled: Boolean = true

    private fun displayHdr(): DisplayHdr =
        DisplayHdr(
            types = displayHdrTypes,
            peakNits = displayHdrPeakNits,
            typesKnown = displayHdrTypesKnown || displayHdrTypes.isNotEmpty(),
        )

    /**
     * 音频直通（TV）：按设备声明的编码生成 mpv `audio-spdif`；必须在 [load]
     * 之前调用（音频链在打开文件时初始化）。输出端不支持时 mpv 回落解码。
     */
    fun setAudioPassthrough(enabled: Boolean, deviceEncodings: Set<String> = emptySet()) {
        if (handle == 0L) return
        val spdif = AudioPassthrough.mpvSpdif(deviceEncodings, enabled)
        val err = setProperty("audio-spdif", spdif)
        Log.i(
            TAG,
            "音频直通=${if (enabled) "开" else "关"} audio-spdif=\"$spdif\" -> ${err ?: "ok"}",
        )
    }

    /**
     * 起播后按「片源是不是 HDR」+「屏幕接不接得住」决定直出还是 SDR tone map。
     *
     * 只在非 DV 的 HDR10 / HLG 上生效（DV 已经由 [applyDolbyVisionRendering]
     * 固定走 SDR）。
     *
     * 判据是屏幕峰值：HDR10 母版按 1000–4000 nit 制作，容器又常常不带
     * MaxCLL / MaxFALL（奥德赛实测：79 条 SEI 里没有 MDCV / CLLI），这时
     * mpv 只写 dataspace，显示端拿不到内容亮度，只能按 PQ 名义峰值硬压。
     * 手机屏报 500–700 nit，压完就是暗部死黑、发青蓝——和 Mac 的 SDR 参考
     * 差到一眼可见。峰值够（≥1000 nit，电视这类）就照旧直出，让显示端按
     * 自己的曲线映射；不够就走 libplacebo 的 mobius，和 Mac 同一条路。
     */
    private fun maybeDecideHdrOutput() {
        if (hdrOutputDecided || hdrDecisionOverride) return
        val gamma = getProperty("video-params/gamma") ?: return
        hdrOutputDecided = true
        // SDR 片源：直出不成立，mpv 自己转 sRGB 即可。
        if (gamma != "pq" && gamma != "hlg") return
        val decision = HdrOutputPolicy.decide(
            gamma = gamma,
            dvProfile = dvProfile,
            display = displayHdr(),
            hdrEnabled = hdrPassthroughEnabled,
        )
        Log.i(
            TAG,
            "HDR 片源：gamma=$gamma dv=${dvProfile ?: "-"} 显示端=" +
                (if (displayHdr().typesKnown) displayHdr().types.joinToString("/") else "未知") +
                " 峰值=" + (if (displayHdrPeakNits > 0f) "${displayHdrPeakNits} nit" else "未知") +
                " -> ${decision.output}（${decision.reason}）",
        )
        // DV 的直通 / SDR 已由 applyDolbyVisionRendering 按同一策略
        // 定过，这里只按片源 gamma 确认；重复写会覆盖 native 的 target-peak。
        if (dvProfile != null) return
        setHdrPassthrough(decision.passthrough)
    }

    /**
     * 起播前的 HDR 输出预判（手机默认 SDR 前置）。
     *
     * [maybeDecideHdrOutput] 只能起播后判——片源的 gamma 要文件打开才就绪，而
     * native 在 gamma 就绪的那一刻就切 PQ 直出（mpv_gl.cpp 的 update_colorspace）。
     * 手机屏峰值不足 1000 nit 时首帧可能先落到 PQ surface 上、判定跟过来才切回
     * SDR：起步窗口里暗部死黑、发青蓝。这里趁起播前屏幕峰值已知先定下来：
     * 不够（或未知）就 [setHdrPassthrough]（false），首帧即 tone-map。
     * SDR 片不受影响：tone-mapping 属性对 SDR 输入是空转，update_colorspace
     * 本来就恒给 SDR 片 sRGB surface。
     *
     * 峰值够的设备（电视）这里什么都不做：保持默认直出，起播后由
     * [maybeDecideHdrOutput] 按片源确认——它退化成确认逻辑，判定口径不变。
     *
     * 属性时序：[MpvNative.create] 已同步完成 mpv_initialize（handle 在构造器里
     * 就建好），本调用是 initialize 之后的 JNI，不是 create 之前的 option 写入。
     * 即使 gpu-next 的属性要等 render context 建好才认，native 的 hdr_passthrough
     * 原子标志此刻也已置位——片源参数就绪时 update_colorspace 读它，恒按 SDR
     * 走（hint=no + sRGB surface），首帧不会再上 PQ surface。本地 DV 的起播前
     * 前置（setDolbyVisionProfile → setHdrPassthrough(false)）走的就是同一条时序。
     */
    fun preDecideHdrOutput() {
        if (hdrDecisionOverride) return
        if (HdrOutputPolicy.canPassthrough(displayHdr(), hdrPassthroughEnabled)) return
        setHdrPassthrough(false)
        Log.i(
            TAG,
            "显示端不支持 HDR 直出或已关闭：SDR 前置（首帧即 tone-map，无直出窗口）",
        )
    }

    /** GL 就绪前的调用会被 native 侧暂存，等 render context 建好再真正加载。 */
    /** 起播前就知道的 DV profile（本地文件的 `dvcC` / `dvvC`）。 */
    private var dvProfile: Int? = null

    /** 打开文件后只查一次 mpv 报的 DV profile。 */
    private var dvChecked = false

    /**
     * DV 判定是否已有结果：起播前已知 profile（本地探测 / 服务器元数据 / 远端
     * 探测命中），或文件打开后的补判已出结果（命中或放弃）。播放页的解码指示
     * 日志用它区分「指示还可能随补判切换变化」与「判定已有结果」。
     */
    val dvDecisionSettled: Boolean
        get() = dvProfile != null || dvChecked

    /**
     * mpv 真正打开当前文件的时刻（elapsedRealtime）；0 = 还没打开。
     * DV 补判窗的锚：loadfile 要等 GL 就绪 / 暂存释放 / HTTP open，从 load()
     * 起算 5 秒余量太少（实测 0.47s）；FILE_LOADED 事件起算才贴着容器头解析。
     */
    @Volatile
    private var fileOpenAtMs = 0L

    /** HDR 直出 / SDR 的判定只做一次（片源色彩属性起播后才就绪）。 */
    private var hdrOutputDecided = false

    /**
     * 验证页用：强制按调用方给的直出开关，跳过自动判定。
     *
     * `--es hdr_force 1` 复现「HDR 直出暗部死黑」，`--es force_sdr 1` 强制 SDR；
     * 正式播放路径不动它。
     */
    var hdrDecisionOverride = false

    /** P5 切了软解：本轮轮询结束后重建视频链（`vid` 关掉再打开）。 */
    private var rebuildVideoPending = false

    /** embed VO 是否要关闭 mpv 软件回退（仅 P7 双轨，见 [DvSupplement.embedDisablesSoftwareFallback]）。 */
    @Volatile
    private var embedSoftwareFallbackDisabled = false

    private fun applyEmbedSoftwareFallback(profile: Int?) {
        if (!embed || handle == 0L) return
        val disable = DvSupplement.embedDisablesSoftwareFallback(embed, profile) &&
            !forceSoftDecode
        if (disable == embedSoftwareFallbackDisabled) return
        val err = setProperty(
            "hwdec-software-fallback",
            // 恢复写 "3"（mpv 默认回退次数）："yes" 在 vd_lavc 里映射为 1。
            if (disable) "no" else "3",
        )
        Log.i(
            TAG,
            "DV P${profile ?: "-"} embed：${if (disable) "关闭" else "恢复"}软件回退 -> ${err ?: "ok"}",
        )
        // 写失败不置位，下次 load / 补判还能重试。
        if (err == null) embedSoftwareFallbackDisabled = disable
    }

    /**
     * A7：DV 的 profile 决定走硬解还是软解。
     *
     * **P5 必须软解**：像素是 IPTPQc2，按既有规则切软解（软解自带 RPU，
     * 链路最稳）。
     *
     * **P7 / P8 走硬解**：in-band RPU 由解码侧解析并按 PTS 注入成 DOVI
     * side data，硬解帧与软解同一条 reshape 路径（decoder format
     * `dolbyvision`）；呈现一律 SDR tone-map——手机显示端不是 DV 屏，
     * DV 要经 RPU 整形再 tone map。之前另一次「硬解偏色」（整幅按 10000
     * 尼特压暗、实测平均亮度只有软解的 40%）是 `apply_static_hdr()` 把
     * libplacebo 给缺失元数据填的 10000 尼特当成真峰值写给显示端，
     * 2026-11-30 已修：没有 MaxCLL / MaxFALL 的「推断值」不再写 EGL
     * 元数据，交给显示端按默认约 1000 尼特处理。
     *
     * 网络源起播前不读码流，profile 由 [load] 之后 mpv 从容器里报的
     * `current-tracks/video/dolby-vision-profile` 补判。
     */
    fun setDolbyVisionProfile(profile: Int?) {
        dvProfile = profile
        // 先告诉 native 是不是 DV 及 profile，再切 SDR：native 已不再叠
        // BL-only 固定补偿（硬解帧已注入 RPU，软硬解同一条 reshape 路径）。
        if (handle != 0L) MpvNative.setDolbyVision(handle, profile != null, profile ?: -1)
        applyEmbedSoftwareFallback(profile)
        if (profile != null) applyDolbyVisionRendering(profile)
    }

    /** DV 的 SDR 呈现只配一次，起播前和运行时补判都可能走到。 */
    private var dvRenderingApplied = false

    /**
     * 手机上 DV 片的呈现：一律交给 libplacebo 做 HDR→SDR，算子跟 Mac 产品播放器
     * 一致（`tone-mapping=mobius`）。
     *
     * 为什么不做 HDR 直出：
     * - 硬解（P7 / P8）只给 BL 的 10bit PQ，RPU 和增强层都丢了，显示端没有 DV 的
     *   映射曲线，按名义 PQ 压缩会把整片压暗、过饱和（同一帧平均亮度实测只有软解的
     *   40%，用户一眼看出「颜色不对」）。
     * - 软解（P5）有 RPU，手机屏也不是 DV 屏，最终仍要 tone map 到 SDR。
     *
     * 曲线、白点放在 native 的 `setHdrPassthrough(false)` 里设，
     * 不在这里再设：网络源的 profile 是**起播后**才判出来的，本函数会被调第二次，
     * 一旦在这里又写一遍 `target-peak`，就会把 native 的值覆盖掉（踩过这个坑）。
     *
     * 历史：Android 的 MediaCodec 原本只给 BL（`nv12`、没有 DOVI 元数据），
     * 同一套 mobius 下裸 PQ 的 BL 色度只有一半、暗部整体抬起，native 曾按
     * Mac 参考帧的直方图做 BL-only 固定补偿。现在 in-band RPU 已按 PTS 注入
     * 成 DOVI side data，硬解帧与软解同一条 reshape 路径，固定补偿已移除
     * （reshape 之上再叠只会放大偏差，实测偏艳）。
     */
    private fun applyDolbyVisionRendering(profile: Int) {
        if (dvRenderingApplied) return
        dvRenderingApplied = true
        if (hdrDecisionOverride) return
        // 与 HDR10 / HLG 同一套策略：P5 固定 SDR（IPTPQc2 没有兼容层）；
        // P7 / P8 也一律 SDR——手机显示端不是 DV 屏，DV 要经 RPU 整形
        // 再 tone map（硬解帧已按 PTS 注入 RPU）。
        val decision = HdrOutputPolicy.decide(
            gamma = "pq",
            dvProfile = profile,
            display = displayHdr(),
            hdrEnabled = hdrPassthroughEnabled,
        )
        setHdrPassthrough(decision.passthrough)
        Log.i(TAG, "DV P$profile：${decision.output}（${decision.reason}）")
    }

    /**
     * TLS 证书校验（可选）。默认在 native 层设成 `tls-verify=no`——Android
     * 的系统 CA 不在 mbedTLS 的默认路径里，开校验会让所有 https 直接失败。
     *
     * 打开校验时把 CA bundle / 自签证书传给 mpv；必须在 [load] 之前调用
     * （`tls-verify` / `tls-ca-file` 是流打开时读的选项）。
     */
    fun setTlsVerification(verify: Boolean, caFile: String? = null) {
        setProperty("tls-verify", if (verify) "yes" else "no")
        if (!caFile.isNullOrEmpty()) setProperty("tls-ca-file", caFile)
        Log.i(TAG, "TLS 校验=${if (verify) "开" else "关"}${caFile?.let { " CA=$it" } ?: ""}")
    }

    /**
     * demuxer 缓存预算。
     *
     * 旧版只有一个「播放缓冲」MB：几百兆的小片会被一次性整文件拉进缓存。
     * 现在预算 = min(MB 硬上限, 估算码率 × 「缓存时长」分钟数)，由
     * [CacheBudget] 统一计算（mpv / Media3 共用同一份）。
     *
     * `cache` 让网络流走 packet cache；`demuxer-max-bytes` 是预读上限；
     * 回看缓存保持 `max(64MB, 预算/2)` 的现有比例语义。必须在 [load] 之前设。
     *
     * @param capMb 「播放缓冲」设置（128–8192MB 硬上限）
     * @param windowMinutes 「缓存时长」档位（分钟）；≤ 0 = 无限制（仅 MB 上限，旧行为）
     * @param estimatedBitRateBps 起播前的码率估算（bit/s）；null = 用保守默认码率
     */
    fun setCacheBudget(capMb: Int, windowMinutes: Int, estimatedBitRateBps: Long?) {
        cacheCapMb = capMb.coerceIn(128, 8192)
        cacheWindowMinutes = windowMinutes
        appliedBudgetBytes = CacheBudget.budgetBytes(cacheCapMb, windowMinutes, estimatedBitRateBps)
        applyCacheBudget(appliedBudgetBytes)
        // 起播后拿 file-size / duration 的真实码率再精化一次（见 maybeRefineCacheBudget）。
        cacheBudgetConfigured = true
        cacheBudgetRefined = windowMinutes <= 0
    }

    /**
     * 兼容入口：无限制档（仅 MB 硬上限），等价于旧的「播放缓冲」行为。
     * 手机端播放路径走 [setCacheBudget]；TV 骨架仍用这个。
     */
    fun setCacheSizeMb(mb: Int) {
        setCacheBudget(mb, 0, null)
    }

    private fun applyCacheBudget(bytes: Long) {
        setProperty("cache", "yes")
        setProperty("demuxer-max-bytes", bytes.toString())
        setProperty("demuxer-max-back-bytes", CacheBudget.backBytes(bytes).toString())
    }

    /**
     * 运行时预算精化：起播后 mpv 报出 `file-size` / `duration`，真实码率 =
     * file-size × 8 / duration，比元数据估算更准——也覆盖起播前时长未知、
     * 只能按默认码率给预算的情况（本地源首播常见）。`demuxer-max-bytes`
     * 可以运行时改（mpv 0.42 实测：改后立即约束预读，已缓存的包播放消费后释放）。
     *
     * 每个文件只做一次；直播流没有 duration，[CacheRefineTimeoutMs] 后放弃。
     */
    private fun maybeRefineCacheBudget() {
        if (!cacheBudgetConfigured || cacheBudgetRefined) return
        if (SystemClock.elapsedRealtime() - loadAtMs > CacheRefineTimeoutMs) {
            cacheBudgetRefined = true
            return
        }
        val durationS = propSeconds("duration")
        if (durationS <= 0) return
        val fileSize = getProperty("file-size")?.trim()?.toLongOrNull() ?: return
        if (fileSize <= 0) return
        val actualBps = (fileSize * 8 / durationS).toLong()
        val refined = CacheBudget.budgetBytes(cacheCapMb, cacheWindowMinutes, actualBps)
        cacheBudgetRefined = true
        if (refined != appliedBudgetBytes) {
            Log.i(
                TAG,
                "缓存预算精化：码率 ${actualBps / 1000}kbps（size=${fileSize / (1024 * 1024)}MB" +
                    " duration=${durationS}s）预算 ${appliedBudgetBytes / (1024 * 1024)}MB" +
                    " -> ${refined / (1024 * 1024)}MB",
            )
            appliedBudgetBytes = refined
            applyCacheBudget(refined)
        }
    }

    override fun load(url: String) {
        if (handle == 0L) return
        // 硬解优先：解码热切切回硬解 / 同一实例重开时，把之前强制设置的 hwdec=no
        // 恢复默认（否则 load 不会改回，界面显示硬解实际仍在软解）。
        // 默认值要和 native mpv_gl.cpp 的 create() 一致：Android 上先试 mediacodec
        // （aimagereader，直出 OES 纹理），不行再 auto-safe。
        if (!forceSoftDecode && dvProfile != 5 && getProperty("hwdec") == "no") {
            // embed VO 下 auto-safe 会把 mediacodec-copy 也当候选（RK 上必崩），只认 mediacodec。
            val err = setProperty("hwdec", if (embed) "mediacodec" else "mediacodec,auto-safe")
            Log.i(TAG, "硬解优先：恢复默认硬件解码 -> ${err ?: "ok"}")
        }
        // 软解兜底重建实例：起播前切软解（新引擎没在活锁里，setProperty 不会挂）。
        if (forceSoftDecode && getProperty("hwdec") != "no") {
            val err = setProperty("hwdec", "no")
            Log.i(TAG, "软解重试：起播前切软解 -> ${err ?: "ok"}")
        }
        // 本地文件起播前就知道 profile：P5 直接软解，不用先闪一帧绿紫。
        // P7 / P8 保持硬解，颜色由静态元数据的修正保证（见 apply_static_hdr）。
        if (dvProfile == 5 && getProperty("hwdec") != "no") {
            val err = setProperty("hwdec", "no")
            Log.i(TAG, "DV P5：切软解（IPTPQc2 少了 RPU 会发绿紫） -> ${err ?: "ok"}")
        }
        // 起播前已经知道 profile（本地探测 / TV 路由远端探测）：load 会清掉上一部片
        // 留下的 DV 状态，这里记下来在重置后重新应用（重试同片也一样）。
        val pendingDvProfile = dvProfile
        dvChecked = false
        fileOpenAtMs = 0L
        rebuildVideoPending = false
        hdrOutputDecided = false
        // 换片源要清掉上一部片的 DV 标志：否则上一部 DV 片的 profile 会
        // 串到这部片的 HDR 输出决策上。
        dvRenderingApplied = false
        dvProfile = null
        if (handle != 0L) MpvNative.setDolbyVision(handle, false, -1)
        if (pendingDvProfile != null) {
            setDolbyVisionProfile(pendingDvProfile)
        } else {
            applyEmbedSoftwareFallback(null)
        }
        loadAtMs = SystemClock.elapsedRealtime()
        loadStarted = false
        errorReported = false
        idlePolls = 0
        // 缓存预算精化状态复位：新文件要重新按 file-size / duration 算一次
        // （无限制档 / 没配预算时直接置真，跳过精化）。
        cacheBudgetRefined = cacheWindowMinutes <= 0
        MpvNative.play(handle, url)
        startFrameRateProbe()
    }

    /**
     * 起播看门狗。
     *
     * mpv 打开失败时不会给 Kotlin 任何事件（`end-file` 的 error 只在 native 侧
     * 打日志），界面就永远停在黑屏。这里补两条判据：
     * - loadfile 已经交给 mpv，却连续几次看到 `idle-active`——文件被退回，
     *   说明打不开（格式不支持、路径失效、HTTP 失败）；
     * - 超过 [StartupTimeoutMs] 还没有时长 / 位置 / 轨道——流卡住。
     * 错误原因从 native 的最近一条错误日志拿（如 "Failed to recognize file format."）。
     */
    private fun checkStartup(state: PlaybackState, tracks: List<TrackInfo>) {
        if (loadAtMs == 0L || loadStarted || errorReported) return
        if (state.durationMs > 0 || state.positionMs > 0 || tracks.isNotEmpty()) {
            loadStarted = true
            return
        }
        val elapsed = SystemClock.elapsedRealtime() - loadAtMs
        val idle = MpvNative.fileIssued(handle) && getProperty("idle-active") == "yes"
        idlePolls = if (idle) idlePolls + 1 else 0
        if (idlePolls >= 3 && elapsed >= IdleGraceMs) {
            fail("源没有给出可播放的流（文件损坏、路径失效或格式不支持）")
            return
        }
        if (elapsed >= StartupTimeoutMs) {
            fail("起播超时：30 秒内没有画面，检查网络、代理或播放地址")
        }
    }

    /**
     * 文件打开后补判 DV profile。
     *
     * 网络源起播前不读码流，profile 靠 mpv 从容器头里报的
     * `current-tracks/video/dolby-vision-profile`（MKV 的 `dvcC` / `dvvC`，
     * MP4 由 ffmpeg 解析）。P5 按既有规则退回软解（IPTPQc2；软解自带 RPU，
     * 链路最稳）；P7 / P8 保持硬解：in-band RPU 已按 PTS 注入成 DOVI side
     * data，软硬解同一条 reshape 路径，呈现走 SDR tone-map。
     *
     * 运行时改 `hwdec` 时 mpv 会原地 reinit 解码器，但 filter / VO 还是硬解
     * 那套，实测整屏发绿；所以要连视频链一起重建（见下面 `vid` 关掉再打开）。
     *
     * 放弃窗的锚是「mpv 真正打开文件」（[fileOpenAtMs]，native 的 FILE_LOADED
     * 事件置位），不是 load()：loadfile 本身要等 GL 就绪 / 暂存释放 / HTTP
     * open，从 load() 起算 5 秒实测只剩 0.47s 余量，慢机必越窗。并且放弃不
     * 得早于首帧——切软解只有首帧前才来得及；具体规则见 [DvProfileWindow]。
     */
    private fun checkDolbyVisionProfile(tracks: List<TrackInfo>) {
        if (dvChecked) return
        if (fileOpenAtMs == 0L && MpvNative.fileLoaded(handle)) {
            fileOpenAtMs = SystemClock.elapsedRealtime()
            Log.i(
                TAG,
                "DV 补判：文件已打开（+${fileOpenAtMs - loadAtMs}ms），5s 判定窗从此起算",
            )
        }
        val profile = getProperty("current-tracks/video/dolby-vision-profile")?.toIntOrNull()
        if (profile == null) {
            // 容器没给 / 还没解析出来：按窗口规则决定要不要放弃（首帧前不放弃）。
            val giveUp = DvProfileWindow.decideGiveUp(
                nowMs = SystemClock.elapsedRealtime(),
                loadAtMs = loadAtMs,
                fileOpenAtMs = fileOpenAtMs,
                firstFrameCount = MpvNative.videoFrameCount(handle),
                tracksKnown = tracks.isNotEmpty(),
                hasVideoTrack = tracks.any { it.kind == TrackKind.VIDEO },
            )
            if (giveUp != null) {
                dvChecked = true
                Log.i(
                    TAG,
                    "DV 补判放弃：${giveUp.label}（容器没给 DV 标记，保持当前解码方式）",
                )
            }
            return
        }
        dvChecked = true
        // 补判路径也必须置 native 的 is_dolby_vision 标志：setDolbyVisionProfile
        // 先告诉 native 是不是 DV、再切 SDR 呈现，和起播前路径
        // （PlaybackSession.init → setDolbyVisionProfile）同一套。以前这里只调
        // applyDolbyVisionRendering，native 拿不到 DV 标志，呈现策略不同步。
        // 顺带把 dvProfile 置上：maybeDecideHdrOutput 见到非 null 就不会在峰值
        // ≥ 1000 nit 的设备上把 DV 翻回直出。
        setDolbyVisionProfile(profile)
        val hwdec = getProperty("hwdec")
        when (DvSupplement.decide(profile, hwdec)) {
            DvSupplement.Action.KEEP_HWDEC -> Log.i(
                TAG,
                "DV P$profile：保持硬解（硬解帧已注入 RPU、libplacebo reshape，呈现走 SDR tone-map）" +
                    " · hwdec ${hwdec ?: "?"}",
            )
            DvSupplement.Action.KEEP_SOFT -> Log.i(
                TAG,
                "DV P$profile：保持软解（补判前已是软解，无需重建视频链） · hwdec $hwdec",
            )
            DvSupplement.Action.SWITCH_SOFT -> {
                // P5 是 IPTPQc2，硬解少了 RPU 会发绿紫。只改 hwdec 不够：实测整屏发绿
                // （解码格式变成 dolbyvision，但 filter / VO 还是硬解那套）。把视频轨
                // 关掉再打开，等于重建整条链，与「起播前就设软解」等价。
                val err = setProperty("hwdec", "no")
                setProperty("vid", "no")
                rebuildVideoPending = true
                Log.i(TAG, "DV P5：切软解 + 重建视频链 -> ${err ?: "ok"}")
            }
        }
    }

    private fun fail(fallback: String) {
        errorReported = true
        val reason = MpvNative.takeLastError(handle)?.trim()?.takeIf { it.isNotEmpty() }
        Log.w(TAG, "播放失败：${reason ?: fallback}")
        listener?.onPlayerEvent(PlayerEvent.Error(reason ?: fallback))
    }

    private fun startFrameRateProbe() {
        if (fpsThread != null) return
        fpsThread = Thread({
            for (i in 0 until 60) {          // 最多约 3 秒
                if (!running) break
                val fps = getProperty("container-fps")?.toDoubleOrNull()
                if (fps != null && fps > 1.0) {
                    onFrameRate?.invoke(fps)
                    break
                }
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "mpv-fps").apply {
            isDaemon = true
            start()
        }
    }

    override fun play() {
        setProperty("pause", "no")
    }

    override fun pause() {
        setProperty("pause", "yes")
    }

    override fun togglePause() {
        val paused = getProperty("pause") != "no"
        setProperty("pause", if (paused) "no" else "yes")
    }

    override fun seekTo(positionMs: Long) {
        command("seek", "%.3f".format(positionMs / 1000.0), "absolute")
    }

    override fun setSpeed(speed: Float) {
        setProperty("speed", speed.toString())
    }

    /** mpv 的 `volume` 是 0–100 的百分比，1f 对应 100。 */
    override fun setVolume(scale: Float) {
        setProperty("volume", (scale.coerceIn(0f, 1f) * 100f).toString())
    }

    /**
     * 加载外部字幕。`loadfile` 之后立刻 `sub-add` 会赶在文件打开之前，mpv 会
     * 拒绝（"no file"）；所以还没拿到时长时先挂起，等 [pollLoop] 看到片长再补。
     */
    override fun addSubtitle(path: String) {
        if (state().durationMs <= 0) {
            pendingSubtitle = path
        } else {
            command("sub-add", path, "select")
        }
    }

    override fun videoSize(): Pair<Int, Int>? {
        // 解码帧尺寸，播放页拿它决定横竖屏。注意它不是画面内容的显示比例：
        // 3840×2160 的容器里可能是 2.39:1 的宽银幕内容，上下带着片源黑边。
        // 容器形状由 [setAspect] 交给 mpv 自己按内容比例居中处理。
        val w = getProperty("width")?.trim()?.toIntOrNull() ?: return null
        val h = getProperty("height")?.trim()?.toIntOrNull() ?: return null
        return if (w > 0 && h > 0) w to h else null
    }

    /**
     * 画面比例：和 Mac 端 `MpvEngine.setAspect` 同一套属性。
     *
     * `keepaspect=no` 是拉伸铺满；`panscan=1` 是裁边铺满；`video-aspect-override`
     * 强制一个比例。三者都只影响 VO 的缩放，不碰解码。
     *
     * 注意 `panscan` 只对「视频矩形超出窗口」的裁切有效，认不出片源自带的
     * 上下黑边（2.39:1 内容装在 16:9 帧里时高度方向的留边裁不掉）；要裁那部分
     * 得用 `video-crop` 或 `video-zoom`，本播放器不追求彻底去黑边。
     *
     * `vo=mediacodec_embed` 不走缩放：MediaCodec 直接把帧输出到 Surface，上面这些
     * 属性全部被 VO 忽略（画面会按 Surface 尺寸拉伸）。embed 的画面比例由 TV 壳层
     * 按 [PlaybackState.videoAspect] 调整 SurfaceView 尺寸实现，这里不下发属性，
     * 避免切回 libmpv 时残留 `video-zoom` / `video-aspect-override`。
     */
    override fun setAspect(keepAspect: Boolean, panscan: Float, aspectOverride: String) {
        if (embed) return
        setProperty("keepaspect", if (keepAspect) "yes" else "no")
        setProperty("panscan", panscan.coerceIn(0f, 1f).toString())
        setProperty("video-aspect-override", aspectOverride.ifEmpty { "no" })
    }

    /** `hwdec-current` 是 mpv 当前真正在用的解码方式；"no" 就是软解。 */
    override fun hardwareDecode(): Boolean? {
        val mode = getProperty("hwdec-current")?.trim().orEmpty()
        if (mode.isEmpty()) return null
        return mode != "no"
    }

    /**
     * 当前视频轨的编码 profile（如 HEVC `Main 10`、H.264 `High 10`）；
     * 轨道还没就绪或容器没带 profile 时返回 null。
     */
    fun videoCodecProfile(): String? =
        getProperty("current-tracks/video/codec-profile")?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * 实际输出：
     * - 视频：`video-params/gamma` + native 实际生效的 `target-colorspace-hint`
     *   （直出时是 `yes`；SDR 回退 / 设备给不了 HDR surface 时是 `no`）+
     *   DV profile，经 [HdrOutputPolicy.outputLabel] 生成标签。
     * - 音频：`audio-out-params/format` 是 `spdif-*` 即真在直通，否则按
     *   `audio-codec-name` 显示解码与声道（mpv 不支持时已自动回落解码）。
     */
    override fun outputInfo(): OutputInfo? {
        if (handle == 0L) return null
        val gamma = getProperty("video-params/gamma")?.trim()
        val video = if (embed) {
            // embed VO 直出 MediaCodec（不经 GPU / EGL）：没有 target-colorspace-hint，
            // 按片源传递函数 + 显示端能力 / HDR 直出设置给出实际标签。DV 只输出 BL，
            // 标签一律 `DV Px → SDR`，不声称 DV 直出；音频标签照常回报
            // （embed 走 ao=audiotrack，属性同样可读）。
            if (gamma.isNullOrEmpty()) null
            else HdrOutputPolicy.decide(gamma, dvProfile, displayHdr(), hdrPassthroughEnabled).output
        } else {
            val passthrough = getProperty("target-colorspace-hint")?.trim() == "yes"
            HdrOutputPolicy.outputLabel(gamma, dvProfile, passthrough)
        }
        val audio = audioOutputLabel()
        return if (video == null && audio == null) null else OutputInfo(video = video, audio = audio)
    }

    private fun audioOutputLabel(): String? {
        val outFormat = getProperty("audio-out-params/format")?.trim().orEmpty()
        val codec = getProperty("audio-codec-name")?.trim().orEmpty()
        if (outFormat.isEmpty() && codec.isEmpty()) return null
        val spdif = outFormat.startsWith("spdif-")
        val raw = if (spdif) outFormat.removePrefix("spdif-") else codec
        val name = AudioPassthrough.prettyCodec(raw)
        if (name.isEmpty()) return null
        if (spdif) return "$name 直通"
        val channels = getProperty("audio-out-params/channels")?.trim().orEmpty()
        return if (channels.isNotEmpty()) "$name 解码 · $channels" else "$name 解码"
    }

    override fun selectTrack(kind: TrackKind, trackId: String) {
        val name = when (kind) {
            TrackKind.VIDEO -> "vid"
            TrackKind.AUDIO -> "aid"
            TrackKind.SUB -> "sid"
        }
        setProperty(name, trackId)
    }

    override fun state(): PlaybackState {
        val positionMs = (propSeconds("time-pos") * 1000).toLong()
        val duration = propSeconds("duration")
        // demuxer-cache-time 是缓存到的绝对位置（秒），demuxer-cache-duration 是
        // 缓存领先播放的秒数。不同协议 / mpv 版本只保证其中一个有值，所以两个都用，
        // 再和当前位置取大——「已缓冲」那一段永远不应该短于已播。
        val cacheTimeMs = (propSeconds("demuxer-cache-time") * 1000).toLong()
        val cacheAheadMs = (propSeconds("demuxer-cache-duration") * 1000).toLong()
        val cacheSpeed = getProperty("cache-speed")?.toDoubleOrNull()
            ?.takeIf { !it.isNaN() && it > 0 } ?: 0.0
        // 显示比例（含 PAR / 旋转）。embed 直出 VO 不缩放，TV 壳层按它给 SurfaceView
        // 定尺寸；非 embed 路径由 mpv 自己按比例居中，这里只是顺手带上。
        val videoAspect = getProperty("video-params/aspect")?.trim()?.toFloatOrNull()
            ?.takeIf { it.isFinite() && it > 0f }
        return PlaybackState(
            positionMs = positionMs,
            durationMs = (duration * 1000).toLong(),
            paused = getProperty("pause") != "no",
            speed = getProperty("speed")?.toFloatOrNull()?.takeIf { it > 0f } ?: 1f,
            ended = getProperty("eof-reached") == "yes",
            buffering = getProperty("paused-for-cache") == "yes",
            // 播放位置真的开始推进 = 已起播；直播 / 无时长流也适用。
            started = positionMs > 0,
            bufferedMs = maxOf(cacheTimeMs, positionMs + cacheAheadMs, positionMs),
            cacheSpeedBps = cacheSpeed.toLong(),
            videoAspect = videoAspect,
        )
    }

    override fun tracks(): List<TrackInfo> {
        val count = getProperty("track-list/count")?.toIntOrNull() ?: return emptyList()
        return (0 until count).mapNotNull { i ->
            val type = getProperty("track-list/$i/type") ?: return@mapNotNull null
            val kind = when (type) {
                "video" -> TrackKind.VIDEO
                "audio" -> TrackKind.AUDIO
                "sub" -> TrackKind.SUB
                else -> return@mapNotNull null
            }
            val trackId = getProperty("track-list/$i/id") ?: return@mapNotNull null
            TrackInfo(
                id = trackId,
                kind = kind,
                title = getProperty("track-list/$i/title")
                    ?.takeIf { it.isNotBlank() }
                    ?: kindLabel(kind, trackId),
                language = getProperty("track-list/$i/lang")?.takeIf { it.isNotBlank() },
                codec = getProperty("track-list/$i/codec")?.takeIf { it.isNotBlank() },
                selected = getProperty("track-list/$i/selected") == "yes",
                external = getProperty("track-list/$i/external") == "yes",
                // sub-add 进去的外挂字幕靠它对回服务端字幕表（面板去重 / 补标签）。
                externalFilename = getProperty("track-list/$i/external-filename")
                    ?.takeIf { it.isNotBlank() },
            )
        }
    }

    override fun chapters(): List<ChapterInfo> {
        val count = getProperty("chapter-list/count")?.toIntOrNull() ?: return emptyList()
        return (0 until count).map { i ->
            ChapterInfo(
                index = i,
                title = getProperty("chapter-list/$i/title")?.takeIf { it.isNotBlank() } ?: "章节 ${i + 1}",
                startMs = (propSeconds("chapter-list/$i/time") * 1000).toLong(),
            )
        }
    }

    // ---- 原盘（光盘标题 / 盘内菜单）----
    //
    // mpv 侧的能力（本仓 build/android-mpv 源码核对过）：
    // - `edition-list`：盘 demuxer 把每个标题变成一个 edition，TITLE 元数据
    //   形如 `title: 1 (01:42:00.000) (00000.mpls)`；菜单可用时末尾追加合成项
    //   「Disc Menu」。GET_STRING 读回是 JSON 数组（解析见 [DiscEditions]）。
    // - `edition` SET：盘流上直接切标题（运行中不重载）；索引等于标题数时
    //   进盘菜单。
    // - `disc-menu` 选项：打开光盘时进 HDMV 菜单模式（load 之前设）；BD-J
    //   无 Java 环境时内核自动回落默认标题。
    // - `disc-menu-active` + `discnav` 命令：菜单可见性与按钮导航。

    override fun discTitles(): List<DiscTitle> =
        DiscEditions.parseEditionList(getProperty("edition-list"))

    override fun currentDiscEdition(): Int =
        getProperty("current-edition")?.trim()?.toIntOrNull() ?: -1

    override fun switchDiscTitle(index: Int) {
        setProperty("edition", index.toString())
    }

    override fun setDiscMenuMode(enabled: Boolean) {
        setProperty("disc-menu", if (enabled) "yes" else "no")
    }

    override fun discMenuActive(): Boolean =
        getProperty("disc-menu-active")?.trim() == "yes"

    override fun discNav(action: String) {
        command("discnav", action)
    }

    override fun setListener(listener: PlayerEngine.Listener?) {
        this.listener = listener
        if (listener != null && poller == null) {
            poller = Thread(::pollLoop, "mpv-state").apply {
                isDaemon = true
                lastPollAtMs = SystemClock.elapsedRealtime()
                start()
            }
        }
    }

    override fun close() {
        running = false
        poller?.interrupt()
        poller = null
        val h = handle
        handle = 0L
        if (h != 0L) MpvNative.destroy(h)
    }

    private fun pollLoop() {
        var lastState: PlaybackState? = null
        var lastTracks: List<TrackInfo> = emptyList()
        // 每 5 秒打一条「实际解码帧 / 丢帧 / 位置」：低端机上判断软解够不够快，
        // 只看 CPU 占用看不出是掉帧还是音画不同步。
        var lastLogAt = 0L
        var lastDrops = 0L
        while (running && handle != 0L) {
            lastPollAtMs = SystemClock.elapsedRealtime()
            // 缓存 vo-configured 供主线程零锁读取（活锁时 getProperty 会永挂）。
            cachedVoConfigured = getProperty("vo-configured")?.trim() == "yes"
            if (rebuildVideoPending) {
                rebuildVideoPending = false
                setProperty("vid", "auto")
            }
            val state = state()
            val now = System.currentTimeMillis()
            if (now - lastLogAt >= 5_000) {
                lastLogAt = now
                val drops = getProperty("frame-drop-count")?.toLongOrNull() ?: 0L
                val decoded = getProperty("decoder-frame-drop-count")?.toLongOrNull() ?: 0L
                Log.i(
                    TAG,
                    "pos ${state.positionMs}ms · 缓冲 ${state.bufferedMs}ms" +
                        " · 速度 ${state.cacheSpeedBps}B/s" +
                        " · 渲染丢帧 ${drops - lastDrops} · 解码丢帧 $decoded" +
                        " · hwdec ${getProperty("hwdec-current") ?: "?"}" +
                        " · ${getProperty("video-params/w")}x${getProperty("video-params/h")}",
                )
                lastDrops = drops
            }
            // 文件打开后再补上起播前请求的外挂字幕（embed VO 不渲染字幕，不加载）。
            val pending = pendingSubtitle
            if (pending != null && state.durationMs > 0 && !embed) {
                pendingSubtitle = null
                command("sub-add", pending, "select")
            }
            if (state != lastState) {
                lastState = state
                listener?.onPlayerEvent(PlayerEvent.State(state))
            }
            val tracks = tracks()
            if (tracks != lastTracks) {
                lastTracks = tracks
                listener?.onPlayerEvent(PlayerEvent.Tracks(tracks))
            }
            checkStartup(state, tracks)
            // 缓存预算运行时精化：起播后按 file-size / duration 的真实码率再算一次。
            maybeRefineCacheBudget()
            // 网络源的 DV profile 只有打开文件后才报得出来（本地文件起播前已探）。
            // 这段以前漏了调用：P5 的软解兜底和 DV 的 SDR 呈现对网络源都没生效。
            checkDolbyVisionProfile(tracks)
            // 非 DV 的 HDR10 / HLG：起播后按片源属性决定直出还是 SDR tone map。
            maybeDecideHdrOutput()
            try {
                Thread.sleep(200)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    /** mpv 的浮点属性可能是 `nan`，统一吞掉。 */
    private fun propSeconds(name: String): Double =
        getProperty(name)?.toDoubleOrNull()?.takeIf { !it.isNaN() } ?: 0.0

    private fun kindLabel(kind: TrackKind, id: String): String = when (kind) {
        TrackKind.VIDEO -> "视频 $id"
        TrackKind.AUDIO -> "音轨 $id"
        TrackKind.SUB -> "字幕 $id"
    }
}

internal object MpvNative {
    init {
        System.loadLibrary("dvplayer_mpv")
    }

    /** [verbose] 打开 libmpv 的 v 级日志（照进 logcat 的 `DvMpv`）；[embed] 走 vo=mediacodec_embed。 */
    external fun create(verbose: Boolean, embed: Boolean): Long

    /** loadfile 是否已经真正交给 mpv（GL 就绪前会暂存，此时是 false）。 */
    external fun fileIssued(handle: Long): Boolean

    /** mpv 是否真的打开了当前文件（FILE_LOADED 事件）；play() 复位。DV 补判窗的锚。 */
    external fun fileLoaded(handle: Long): Boolean

    /** 实际渲染出的视频帧数（不含重画旧缓冲区）；play() 清零。补判的首帧闸门用。 */
    external fun videoFrameCount(handle: Long): Long

    /** 取走最近一次打开 / 播放失败的原因；没有就返回 null。 */
    external fun takeLastError(handle: Long): String?

    external fun attach(handle: Long, surface: Surface, width: Int, height: Int)

    external fun play(handle: Long, url: String)

    external fun detach(handle: Long)

    external fun command(handle: Long, args: Array<String>): String?

    external fun setProperty(handle: Long, name: String, value: String): String?

    external fun getProperty(handle: Long, name: String): String?

    external fun setHdrPassthrough(handle: Long, enabled: Boolean)

    external fun setDolbyVision(handle: Long, enabled: Boolean, profile: Int)

    external fun destroy(handle: Long)
}
