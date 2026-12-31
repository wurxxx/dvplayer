package com.dvplayer.app.tv

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.dvplayer.core.DvUserAgent
import com.dvplayer.core.MediaInfo
import com.dvplayer.core.PlaySource
import com.dvplayer.data.DvRepository
import com.dvplayer.data.PlaybackEvents
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.TrackLabels
import com.dvplayer.data.TrackPrefs
import com.dvplayer.player.AudioOutputProbe
import com.dvplayer.player.DisplayHdrProbe
import com.dvplayer.player.DiscMenuGate
import com.dvplayer.player.DiscTitle
import com.dvplayer.player.DecodeIndicator
import com.dvplayer.player.EngineId
import com.dvplayer.player.GlesProbe
import com.dvplayer.player.PlaybackMemory
import com.dvplayer.player.PlayerEngine
import com.dvplayer.player.PlayerEvent
import java.io.File
import com.dvplayer.player.TrackInfo
import com.dvplayer.player.TrackKind
import com.dvplayer.player.UserSeekGate
import com.dvplayer.player.mpvListValue
import com.dvplayer.player.media3.Media3Player
import com.dvplayer.player.mpv.MpvPlayer
import com.dvplayer.ui.tv.TvPlaybackState
import com.dvplayer.ui.tv.TvTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.data.shouldReportPlayback

/**
 * TV 播放页和内核之间的薄壳（手机侧 [com.dvplayer.app.PlaybackSession] 的 TV 精简版）。
 *
 * 只保留：创建内核、事件翻界面状态、轨道标签、续播写回与进度上报。
 * 弹幕 / 投屏 / PiP / 片头片尾标记都不在 TV 范围（见 docs/M2-ANDROID.md §10）。
 *
 * @OptIn：[Media3Player] 等 Media3 内核类是 @UnstableApi（lint
 * UnsafeOptInUsageError），用 androidx.annotation.OptIn 显式 opt-in
 * （同手机侧 PlayerTestActivity 的写法；kotlin.OptIn 这个检查不认）。
 */
@OptIn(UnstableApi::class)
class TvPlaybackSession(
    context: Context,
    private val repo: DvRepository,
    @Volatile private var source: PlaySource,
    engineId: EngineId,
    dvProfile: Int?,
    startPositionMs: Long,
    private val proxy: String,
    private val mediaInfo: MediaInfo?,
    private val allowSelfSigned: Boolean,
    /** 起播 stall 一次性回调：播放页据此重建会话切软解；null 表示不挂兜底。 */
    private val onStallFallback: (() -> Unit)? = null,
    /**
     * Media3 播放失败时一次性回调：播放页据此改用 mpv 重建会话；null 表示不回退。
     * 参数是失败原因（[PlayerEvent.Error.message]），播放页把它摘要进降级说明，
     * 让用户看到 Media3 为何失败。
     */
    private val onEngineFallback: ((String?) -> Unit)? = null,
    /**
     * 运行期硬解失败落软解的一次性回调（mpv auto-safe / Media3 解码器回退，
     * 判据见 [runtimeSoftFallbackDue]）：播放页据此给说明行补一句，避免静默；
     * null 表示不通知。
     */
    private val onRuntimeSoftFallback: (() -> Unit)? = null,
    /**
     * GL ES 2.x 设备上 mpv GL 硬解遇到 >8-bit 视频（Mali-450 无法导入
     * AFBC / nv12_10，画面纯黑）时的一次性回调：参数是当前播放位置和
     * 可跨内核复用的偏好快照；null 表示不回退。
     */
    private val onMpvRenderIncompatible: ((Long, TvPlaybackHandoff) -> Unit)? = null,
    /** 跨内核切换 / 重建会话时带过来的播放偏好（位置由调用方经 startPositionMs 传）。 */
    handoff: TvPlaybackHandoff? = null,
    /** 本会话是否软解兜底重建实例（[com.dvplayer.player.mpv.MpvPlayer.forceSoftDecode]）。 */
    private val forceSoftDecode: Boolean = false,
    /**
     * IPTV 直播直链（同手机 LivePlayback 口径）：实时流没有续播语义——
     * 不写本地续播点、不向媒体库报进度（itemId 只是占位）。
     */
    private val live: Boolean = false,
    /** 原型开关：mpv 用 vo=mediacodec_embed（MediaCodec 直出，绕开 EGL/GPU）。 */
    private val mpvEmbed: Boolean = false,
    /**
     * Trakt 观看记录上报的条目元数据；null = 不上报（直播 / 本地文件 /
     * 演示入口）。总开关与登录态由协调器内部判断（见 [TraktScrobbler]）。
     */
    private val traktInfo: com.dvplayer.data.trakt.TraktScrobbleInfo? = null,
    /**
     * 测试注入点：跳过内核构造，用给定引擎跑会话逻辑（退出时序 / 命令路由
     * 单测）。生产路径一律 null（按 [engineId] 构造真实内核）。
     */
    engineOverride: PlayerEngine? = null,
) : AutoCloseable, TvPlaybackControls {

    private companion object {
        const val TAG = "DvTvPlayback"
        const val REPORT_EVERY_MS = 10_000L

        /** 盘片状态轮询间隔（毫秒）：标题表 / 当前标题 / 菜单可见性都从这里读。 */
        const val DISC_POLL_INTERVAL_MS = 400L

        /** 命令线程的退出信号（FIFO 里排到它才退）。 */
        val POISON = Runnable { }
    }

    private val appContext = context.applicationContext
    private val userAgent = DvUserAgent.of(appContext)

    /**
     * 会话创建时刻（[SystemClock.elapsedRealtime]）：起播 / 轨道表打点的零点。
     * 起播链路的总耗时 = load 段（Activity 的「起播链路」日志）+ 会话→起播段。
     */
    private val createdAtMs = SystemClock.elapsedRealtime()

    /** 起播信号（started）首次锁存时打一条「会话→起播」耗时；每会话只打一次。 */
    @Volatile private var startedLogged = false

    /** 轨道表（Tracks 事件）首次到达时打一条「会话→轨道」耗时；每会话只打一次。 */
    @Volatile private var tracksLogged = false

    /** 本会话 mpv 是否走 vo=mediacodec_embed（不渲染字幕 / OSD）。 */
    private val embedMpv: Boolean = mpvEmbed

    /** 设备 GL ES 版本（只在 mpv GL 的 10-bit 回退判定里读一次）。 */
    private val glEs3Device: Boolean by lazy { GlesProbe.supportsGlEs3(appContext) }
    @Volatile private var mpvRenderCheckAtMs = 0L
    @Volatile private var mpvRenderFallbackFired = false

    /** 运行期硬解失败落软解的说明只通知一次（每会话）。 */
    @Volatile private var runtimeSoftFallbackNotified = false

    /** 最近一次 attach 的 Surface / 尺寸：embed 首帧未出且 Surface 曾被 detach 时重挂。 */
    @Volatile private var attachedSurface: android.view.Surface? = null
    @Volatile private var attachedWidth: Int = 0
    @Volatile private var attachedHeight: Int = 0
    @Volatile private var attachAtMs: Long = 0L
    /** 本次 attach 之后是否收到过 detach。没有 detach 时首帧未出多为慢起播，不能重挂。 */
    @Volatile private var detachedSinceAttach: Boolean = false

    private val prefs = PlaybackPrefs(appContext)
    private val memory = PlaybackMemory(appContext)
    /** 盘会话按标题进度（独立存储；非盘源不用）。 */
    private val discProgress = DiscProgressStore.forContext(appContext)

    /** 盘名（按标题进度键的盘标识段；目录 / ISO 口径见 [DiscProgressStore.discName]）。 */
    private val discName: String by lazy {
        DiscProgressStore.discName(source.url, File(source.url).isDirectory)
    }

    /** 盘续播点：按标题存储的默认标题入口（main）；没有记录 = 从头播。 */
    private fun discResumeStart(): Long =
        discProgress.get(DiscProgressStore.mainKey(discName))?.get(0) ?: 0
    private val reportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var refreshJob: kotlinx.coroutines.Job? = null

    /**
     * Trakt 观看记录协调器（设置带元数据时才有）：状态事件驱动，
     * 退出时在 [requestClose] 里报 stop。自带 scope，不随 [reportScope]
     * 取消——stop 那次上报要发得出去（与手机侧 [PlaybackSession] 同考虑）。
     */
    private val scrobbler = traktInfo?.let {
        com.dvplayer.data.trakt.TraktScrobbler(
            com.dvplayer.data.trakt.TraktClient.shared(appContext),
            it,
        )
    }

    /**
     * 引擎命令串行队列（2026-12 ANR 复盘加）。
     *
     * mpv 的同步调用（state / setProperty / command）都走 libmpv 的 run_locked，
     * 攥核心 dispatch 锁；内核一旦活锁（mediacodec 冻住 + 线程空转，见 docs §10.1）
     * 锁就永远不放。键位分发和 DisposableEffect 都在主线程，直接调引擎等于把 UI
     * 一起吊死（实测换集 ANR + 系统杀进程）。所以所有碰引擎的命令改投这条守护线程
     * 串行执行；状态回流仍走 listener / 轮询线程，界面不依赖调用线程。
     * 命令卡住只损失这一条线程（守护，进程退出不等它）。
     */
    private val commandQueue = java.util.concurrent.LinkedBlockingQueue<Runnable>()
    private val commandThread = Thread(
        {
            while (true) {
                val task = commandQueue.take()
                if (task === POISON) break
                runCatching { task.run() }
            }
        },
        "tv-play-cmd",
    ).apply { isDaemon = true; start() }

    private fun postCommand(block: () -> Unit) {
        if (closed) return
        val handler = engine.commandHandler
        if (handler != null) {
            // Media3（ExoPlayer）只允许在它的 application looper 线程访问
            //（专用模式 = media3-app，默认 = 主线程）：错误线程直调会抛
            // IllegalStateException（被 runCatching 静默吞掉），暂停 / seek /
            // 选轨 / 倍速 / 释放全失效。Media3 的命令本身只是投递给内部播放
            // 线程，不阻塞调用线程，直接投引擎线程执行。mpv 没有 commandHandler，
            // 走下面的命令守护线程（内核活锁时不吊死主线程）。
            handler.post { if (!closed) runCatching { block() } }
            return
        }
        commandQueue.offer(Runnable { block() })
    }

    // ---- 重开（切解码方式 / 重试）时要恢复的播放偏好（都在命令线程写、命令线程读） ----
    /** 当前倍速；0f = 没设置过（走内核默认）。重开 load 后补回去。 */
    @Volatile private var speedPreference = handoff?.speed ?: 0f
    /** 当前画面比例（空串 = 适应）；重开 load 后补回去。 */
    @Volatile private var aspectPreference = handoff?.aspect.orEmpty()
    /** 当前字幕轨（"no" = 关）；null = 没选过。重开 load 后补回去。 */
    @Volatile private var subtitlePreference = if (handoff?.subtitleOff == true) "no" else null
    /** 当前音频轨；null = 没选过。重开 load 后补回去。 */
    @Volatile private var audioPreference: String? = null
    /** 最近一次内核报出的轨道表（跨内核切走时按它生成字幕 / 音轨身份）。 */
    @Volatile private var lastTracks: List<TrackInfo> = emptyList()
    /** 跨内核切换带来的字幕 / 音轨身份：等新内核轨道表到达后按语言 / 标题配对。 */
    @Volatile private var pendingSubtitleIdentity: TrackPrefs.Identity? = handoff?.subtitle
    @Volatile private var pendingAudioIdentity: TrackPrefs.Identity? = handoff?.audio
    /**
     * 刚选中、还没被内核 track-list 报出来的服务端外挂字幕直链：面板合成行凭它
     * 显示选中态；内核报出对应轨后清掉（选中态改由内核行承担，同手机端
     * `pendingExternalSubtitleUrl` 口径）。重开（retry / 切解码）清空：loadfile
     * 会重置轨表，sub-add 进去的外挂字幕跟着没了。
     */
    @Volatile private var pendingExternalSubtitleUrl: String? =
        handoff?.externalSubtitleUrl?.takeIf { it.isNotBlank() }
    /**
     * 当前选中的服务端外挂字幕直链（跨内核切换 / 运行期回退写进 handoff，新会话
     * 启动后重新 addSubtitle）。选内嵌轨 / 关字幕时清掉。
     */
    @Volatile private var selectedExternalSubtitleUrl: String? =
        handoff?.externalSubtitleUrl?.takeIf { it.isNotBlank() }
    /**
     * 重开后等待轨道表就绪再补一次字幕 / 音轨选择：load 之后立刻 selectTrack 时
     * mpv 还没解析完轨道，会落空；onEvent(Tracks) 到达时补一次。
     */
    @Volatile private var restoreTracksPending = false

    /** load 之后把倍速 / 比例 / 字幕 / 音轨补回去（新开的 mpv 实例和 Media3 都会丢这些）。 */
    private fun applyPlaybackPreferences() {
        if (engine is Media3Player) {
            if (speedPreference > 0f) engine.setSpeed(speedPreference)
            if (aspectPreference.isNotEmpty()) {
                when (aspectPreference) {
                    "fill" -> engine.setAspect(keepAspect = false, panscan = 1f, aspectOverride = "")
                    else -> engine.setAspect(keepAspect = true, panscan = 0f, aspectOverride = aspectPreference)
                }
            }
            if (subtitlePreference != null || audioPreference != null) restoreTracksPending = true
            return
        }
        if (engine !is MpvPlayer) return
        if (speedPreference > 0f) engine.setSpeed(speedPreference)
        if (aspectPreference.isNotEmpty()) {
            when (aspectPreference) {
                "fill" -> engine.setAspect(keepAspect = false, panscan = 1f, aspectOverride = "")
                else -> engine.setAspect(keepAspect = true, panscan = 0f, aspectOverride = aspectPreference)
            }
        }

        // 字幕轨独立恢复：与 selectTrack / toggleSubtitle 一致，embed VO 不渲染字幕。
        if (!embedMpv) subtitlePreference?.let { engine.selectTrack(TrackKind.SUB, it) }
        audioPreference?.let { engine.selectTrack(TrackKind.AUDIO, it) }
        if ((!embedMpv && subtitlePreference != null) || audioPreference != null) {
            restoreTracksPending = true
        }
    }

    /** 进度上报节流用的单调时钟。 */
    @Volatile private var lastReportAtMs = 0L
    @Volatile private var lastReportedMs = -1L
    @Volatile private var closed = false
    /** close 收尾（内核释放完成）通知：close 阶段/完成态都保证只触发一次。 */
    private val closeLock = Any()
    private var closeFinished = false
    private val closeWaiters = mutableListOf<() -> Unit>()
    @Volatile private var lastDurationMs = 0L
    @Volatile private var lastPositionMs = startPositionMs
    /** 起播位置：mpv 打开文件前 seek 会丢，等第一次拿到时长再 seek。 */
    @Volatile private var pendingSeekMs = startPositionMs

    /**
     * 内核时长未知期间挂起的用户 seek 目标（见 [UserSeekGate]）：←/→ 键的
     * seek 目标是 UI 按当前位置算的绝对值，内核时长未知时盲发 `seek absolute`
     * 会跳片尾。时长报出的那一刻在 [onEvent] 里落地。
     */
    @Volatile private var pendingUserSeekMs: Long? = null

    /** Media3 出过视频尺寸 = 解码器出过帧；黑屏看门狗靠它判断。 */
    @Volatile private var videoSizeSeen = false

    /** 页面是否在前台（[pauseForBackground] / [resumeFromBackground] 翻）；后台不跑 stall 兜底。 */
    @Volatile private var foreground = true

    /**
     * 进后台时是不是「我们替用户暂停的」：是才在回前台自动恢复播放；
     * 用户自己按的暂停不记，回前台保持暂停。
     */
    @Volatile private var pausedByBackground = false

    /** 默认字幕只在首次 Tracks 事件时应用一次（用户后来手选的不覆盖）。 */
    @Volatile private var autoSubtitleApplied =
        handoff?.subtitleOff == true || handoff?.subtitle != null ||
            !handoff?.externalSubtitleUrl.isNullOrBlank()

    /** 实际输出（HDR / DV / 音频直通）节流读取：mpv 每次读几个属性，1s 一次够用。 */
    @Volatile private var lastOutputPollAtMs = 0L

    private fun refreshOutput(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastOutputPollAtMs < 1_000) return
        lastOutputPollAtMs = now
        val info = runCatching { engine.outputInfo() }.getOrNull() ?: return
        val current = _state.value
        if (info.video != current.outputVideo || info.audio != current.outputAudio) {
            _state.value = current.copy(outputVideo = info.video, outputAudio = info.audio)
        }
    }

    /**
     * GL ES 2.x 设备（RK3528 / Mali-450）上 mpv GL 硬解无法导入 10-bit 输出
     * （AFBC 0x1b / nv12_10 都落 dummy_mali_image → 画面纯黑）：识别到这种组合
     * 时通知播放页回退（切回 Media3 或软解重建），只触发一次。
     */
    private fun maybeFallbackMpvRender() {
        if (closed || embedMpv || mpvRenderFallbackFired) return
        val callback = onMpvRenderIncompatible ?: return
        val mpv = engine as? MpvPlayer ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - mpvRenderCheckAtMs < 500L) return
        mpvRenderCheckAtMs = now
        val hw = mpv.hardwareDecode() ?: return
        val video = mediaInfo?.video
        val profile = mpv.videoCodecProfile() ?: video?.profile
        val unrenderable = mpvGlHighBitDepthUnrenderable(
            glEs3 = glEs3Device,
            embed = embedMpv,
            hardwareDecode = hw,
            codecProfile = profile,
            bitDepth = video?.bitDepth,
            pixelFormat = video?.pixelFormat,
        )
        if (!unrenderable) return
        mpvRenderFallbackFired = true
        Log.i(
            TAG,
            "MPV GL 硬解 10-bit 在 GL ES 2.x 上不可渲染（profile=$profile · " +
                "bitDepth=${video?.bitDepth}），触发回退",
        )
        callback(lastPositionMs, handoffSnapshot())
    }

    /**
     * 解码指示跟随实际解码状态（与手机端规格行同口径）：mpv auto-safe /
     * Media3 解码器回退可能中途把硬解切成软解，指示必须跟上，否则解码 chip
     * 还挂着硬解；读不到（解码器没起 / 视频链重建中）保持上一个值，避免闪没。
     * 「硬解 → 软解」跳变且不是己方主动切的软解（软解兜底重建 / 面板热切各有
     * 说明）时，按运行期硬解失败落软解处理，一次性通知播放页补说明
     * （判据见 [runtimeSoftFallbackDue]）。
     */
    private fun refreshDecodeIndicator() {
        val observed = engine.hardwareDecode()
        val previous = _state.value.hardwareDecode
        val next = DecodeIndicator.updated(previous, observed)
        if (next != previous) {
            Log.i(TAG, "解码指示更新：${if (next == true) "HW" else "SW"}")
            _state.value = _state.value.copy(hardwareDecode = next)
        }
        val forcedSoft = forceSoftDecode ||
            (engine as? MpvPlayer)?.forceSoftDecode == true
        if (!runtimeSoftFallbackNotified &&
            runtimeSoftFallbackDue(previous, observed, forcedSoft)
        ) {
            runtimeSoftFallbackNotified = true
            Log.i(TAG, "运行期硬解失败落软解：通知播放页补说明")
            onRuntimeSoftFallback?.invoke()
        }
    }

    /**
     * mpv 的真实出帧信号：视频输出（`vo-configured`）已创建并配置成功，且输出
     * 尺寸已知（video-out-params，即 [MpvPlayer.videoSize]）。两者任一缺失都当
     * 「视频还没出」：无视频轨 / 解码器没起来时两个信号都没有；vo=libmpv 的
     * VO reconfig 恒成功，vo-configured=yes 即渲染链路已收到画面参数。
     * 不再用「4K + 软解」猜不出画（真盒软解 4K 可以出画，只是不流畅）。
     */
    private fun mpvVideoOutputEstablished(mpv: MpvPlayer): Boolean =
        mpv.getProperty("vo-configured")?.trim() == "yes" && mpv.videoSize() != null

    private val _state = MutableStateFlow(TvPlaybackState(positionMs = startPositionMs, buffering = true))
    val state: StateFlow<TvPlaybackState> = _state

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    // ---- 原盘（光盘标题 / 盘内菜单）状态 ----

    /** 光盘标题表（mpv `edition-list` 解析；非盘片源 / 未解析出时为空）。 */
    private val _discTitles = MutableStateFlow<List<DiscTitle>>(emptyList())
    val discTitles: StateFlow<List<DiscTitle>> = _discTitles

    /** 当前标题索引（标题面板高亮用）；-1 = 未知。 */
    private val _currentDiscEdition = MutableStateFlow(-1)
    val currentDiscEdition: StateFlow<Int> = _currentDiscEdition

    /** 盘内菜单当前可见（[DiscMenuGate] 防抖后的状态）。 */
    private val _discMenuActive = MutableStateFlow(false)
    val discMenuActive: StateFlow<Boolean> = _discMenuActive

    /** [TvPlaybackControls] 的实现：当前错误文案，null = 没有错误。 */
    override val errorText: String? get() = _error.value

    /** [TvPlaybackControls] 的实现：当前播放位置。 */
    override val positionMs: Long get() = _state.value.positionMs

    val engine: PlayerEngine = engineOverride ?: when (engineId) {
        // TV 骨架暂未接「缓存时长」设置：固定 512MB 预算（等价旧行为）。
        // 音频直通 / 隧道播放 / 音频焦点走 TV 设置与会话口径（见下）。
        EngineId.MEDIA3 -> Media3Player(
            appContext,
            512L * 1024 * 1024,
            audioPassthrough = prefs.audioPassthrough,
            enableTunneling = true,
            handleAudioFocus = true,
            hdrPassthrough = prefs.hdrPassthrough,
            // 专用应用线程：退出时 release 的同步等待（最长 500ms）不再占主线程，
            // 命令 / 状态读取经 commandHandler 投到同一线程（FIFO 保序）。
            dedicatedAppThread = true,
        )
        EngineId.MPV -> MpvPlayer(embed = embedMpv)
    }

    init {
        // 盘会话起播续播：pendingSeekMs 默认就是 startPositionMs（Activity 对
        // disc 读按标题存储的 main 入口）。盘内菜单显示期间不消费（菜单没时间
        // 轴语义），菜单收起后由 onEvent 的续播路径落地；进度写回仍受菜单门控。
        if (source.disc) {
            Log.i(TAG, "盘会话：起播续播点=$startPositionMs ms（按标题存储 main 入口）")
        }
        if (engine is Media3Player) {
            // 鉴权头：Media3 走自己 DataSource 的默认头（mpv 走 http-header-fields）。
            engine.setHttpHeaders(source.headers.map { it.name to it.value })
            engine.onVideoSize = { _, _ -> videoSizeSeen = true }
        }
        // 黑屏看门狗：起播 15s 内核仍没有真实出视频就置 noVideo，界面解释原因。
        // 判定基于真实出帧信号（Media3：onVideoSize；mpv：vo-configured + 帧尺寸，
        // 口径见 [watchdogNoVideo]），不按「4K + 软解」猜——真盒实测软解 4K
        // 可以出画（只是不流畅），猜错会盖出与事实不符的解释层。置起后继续观察：
        // 画面后到（慢起播）就撤回解释层。判定与信号写日志，事后能查。
        reportScope.launch {
            delay(TvPlaybackWatchdog.CHECK_DELAY_MS)
            var followedMs = 0L
            var logged = false
            while (!closed) {
                val established = when (engine) {
                    // Media3：onVideoSize 响过 = 解码器出过帧。
                    is Media3Player -> videoSizeSeen
                    // mpv：视频输出配置成功 + 解码帧尺寸已知 = 出帧链路已建立。
                    is MpvPlayer -> mpvVideoOutputEstablished(engine)
                    else -> true
                }
                val noVideo = watchdogNoVideo(
                    errorPresent = _error.value != null,
                    sourceHasVideo = mediaInfo?.video != null,
                    videoOutputEstablished = established,
                )
                if (!logged || noVideo != _state.value.noVideo) {
                    Log.i(
                        TAG,
                        "黑屏看门狗：noVideo=$noVideo（engine=${engine.javaClass.simpleName}" +
                            " · videoOutput=$established · error=${_error.value != null}" +
                            " · sourceHasVideo=${mediaInfo?.video != null}）",
                    )
                    logged = true
                }
                if (noVideo != _state.value.noVideo) {
                    _state.value = _state.value.copy(noVideo = noVideo)
                }
                if (!noVideo || followedMs >= TvPlaybackWatchdog.FOLLOW_LIMIT_MS) break
                delay(TvPlaybackWatchdog.POLL_INTERVAL_MS)
                followedMs += TvPlaybackWatchdog.POLL_INTERVAL_MS
            }
        }
        if (engine is MpvPlayer) {
            // 软解兜底重建实例：新引擎起播前切软解（活锁引擎救不活，只能重建）。
            engine.forceSoftDecode = forceSoftDecode
            // 播完停最后一帧，别 unload 文件（同手机端）。
            engine.setProperty("keep-open", "yes")
            engine.setCacheSizeMb(512)
            // 显示端 HDR 能力：类型（HDR10 / HLG / DV）+ 峰值亮度 + 平台 DV 解码器。
            // 显式 SDK_INT 守卫在 DisplayHdrProbe 里（API 24 才有 hdrCapabilities；
            // 低版本返回空类型，判定退回峰值口径）。
            val hdr = DisplayHdrProbe.probe(appContext)
            engine.displayHdrPeakNits = hdr.peakNits
            engine.displayHdrTypes = hdr.types
            engine.displayHdrTypesKnown = hdr.typesKnown
            engine.hdrPassthroughEnabled = prefs.hdrPassthrough
            // 音频直通：按设备声明的编码生成 audio-spdif（AC3/EAC3/DTS/DTS-HD/TrueHD），
            // 必须在 load 之前设；输出端不支持时 mpv 自动回落解码。
            val audioEncodings = AudioOutputProbe.passthroughEncodings(appContext)
            // 设备只声明 PCM（HDMI Decode 模式 EDID 常见）：audio-spdif 设了也会被 mpv
            // 回落软解，而本机 mpv 的 ffmpeg 不带 AC3/EAC3/DTS/TrueHD 解码器 → 无声。
            // 这种盒子关掉直通（audio-spdif=""）；mpv 侧改走 Android AudioTrack
            // （GL/embed 都由 audio 链处理：audiotrack 把压缩码流交给系统音频服务，
            // 由系统 / 功放解码成 PCM 出 HDMI）。
            val deviceReportsPassthrough = audioEncodings.isNotEmpty()
            if (prefs.audioPassthrough && !deviceReportsPassthrough) {
                Log.w(
                    TAG,
                    "音频直通：设备未声明 AC3/EAC3/DTS/TrueHD（只报 PCM），关闭 audio-spdif",
                )
            }
            engine.setAudioPassthrough(
                enabled = prefs.audioPassthrough && deviceReportsPassthrough,
                deviceEncodings = audioEncodings,
            )
            // 起播前按显示能力预判 HDR：不支持 / 已关闭就在首帧前定 SDR，消掉直出窗口。
            engine.preDecideHdrOutput()
            engine.setDolbyVisionProfile(dvProfile)
            val headers = DvUserAgent.withDefault(source.headers, userAgent)
            if (headers.isNotEmpty()) {
                // mpv 按 , 切列表：值里带逗号（UA 的 `(KHTML, like Gecko)`、
                // Jellyfin 的 Authorization）必须转义，否则会拼出半行非法头。
                val fields = headers.joinToString(",") {
                    "${it.name}: ${mpvListValue(it.value)}"
                }
                engine.setProperty("http-header-fields", fields)
            }
            engine.setProperty(
                "demuxer-lavf-o",
                source.decryptionKey?.takeIf { it.isNotBlank() }?.let { "decryption_key=$it" } ?: "",
            )
            // 只在真有伴音轨文件时才下发：空字符串会让 mpv 尝试 open 空路径
            // （日志 `Cannot open file ''` / `Failed to open .`），白占一次打开失败。
            source.audioUrl?.takeIf { it.isNotBlank() }?.let {
                engine.setProperty("audio-files", it)
            }
            val address = proxy.trim()
            if (address.isNotEmpty()) {
                engine.setProperty(
                    "http-proxy",
                    if (address.contains("://")) address else "http://$address",
                )
            }
            if (!allowSelfSigned) {
                val ca = runCatching {
                    com.dvplayer.core.net.SystemCa.ensure(appContext).absolutePath
                }.onFailure { Log.w(TAG, "内置 CA 包不可用，退回不校验", it) }.getOrNull()
                if (ca != null) engine.setTlsVerification(true, ca)
            }
            if (source.disc && !embedMpv) {
                // 对齐桌面端 HDMV 语义：光盘默认进盘内菜单（标题面板选正片可
                // 直达）；BD-J 无 Java 环境的盘内核自动回落直接播正片。
                engine.setDiscMenuMode(true)
            }
        }
        // 起播 stall 兜底（硬解活锁）：活锁时 mpv-state 轮询线程攥在 libmpv 锁上
        // 永挂（属性读回不来），黑屏看门狗的出帧信号也取不到，都不能当触发器。
        // 改看轮询心跳停摆（[MpvPlayer.pollHeartbeatStalled]，零锁依赖）+ 无错误
        // + 有视频轨（[stallFallbackDue]），一次性命中就请求播放页重建会话切软解；
        // 软解重建实例不再挂（forceSoftDecode=true），防循环。
        if (engine is MpvPlayer && !forceSoftDecode && onStallFallback != null) {
            val mpv = engine
            val gate = StallFallbackGate()
            reportScope.launch {
                delay(TvPlaybackWatchdog.STALL_WINDOW_MS)
                // 进后台播放已暂停（[pauseForBackground]），轮询心跳停摆 / 无进展
                // 特征会误报——判定顺延到回前台再采（真活锁回前台照样命中）。
                while (!closed && !foreground) {
                    delay(TvPlaybackWatchdog.POLL_INTERVAL_MS)
                }
                val due = stallFallbackDue(
                    closed = closed,
                    errorPresent = _error.value != null,
                    pollStalled = mpv.pollHeartbeatStalled(
                        TvPlaybackWatchdog.POLL_STALE_MS,
                    ),
                    // 本地源的 mediaInfo 只回路径、不回轨道（core local.rs），
                    // 不能只看 video 轨；本地目录里播的就是影视文件，按有视频
                    // 处理。未知片源（mediaInfo 为 null 且非本地）不触发。
                    sourceHasVideo = mediaInfo?.video != null ||
                        repo.isLocalItem(source.itemId),
                    foreground = foreground,
                )
                if (gate.tryConsume(due)) {
                    Log.i(
                        TAG,
                        "起播 stall：${TvPlaybackWatchdog.STALL_WINDOW_MS / 1000}s 无进展，触发软解重建",
                    )
                    onStallFallback()
                }
            }
        }
        if (source.disc && engine is MpvPlayer) {
            // 盘片状态轮询：标题表 / 当前标题 / 菜单可见性（都从内核属性读，
            // 与输出轮询同一口径：IO 线程直读，不占命令队列）。
            startDiscPolling(engine)
        }
        engine.setListener(::onEvent)
        // 起播位置前置：非盘源把续播点直接交给内核（mpv 的 start 选项 / Media3 的
        // setMediaItem 起点），首帧即落在续播点，不再先闪 00:00 首帧再跳。盘源不设
        // （盘内标题 / 菜单的 seek 语义不可靠），仍走「菜单收起后补 seek」的旧路径。
        val startPlayback = {
            engine.load(source.url, if (source.disc) 0 else startPositionMs)
            engine.play()
            if (handoff != null) applyPlaybackPreferences()
            // 外挂字幕不在 track-list / MediaItem 里，跨内核重建后要重新 addSubtitle。
            handoff?.externalSubtitleUrl?.takeIf { it.isNotBlank() }?.let { url ->
                if (!embedMpv) runCatching { engine.addSubtitle(url) }
            }
        }
        val handler = engine.commandHandler
        if (handler != null) {
            // Media3：ExoPlayer 只允许应用线程访问——投引擎线程执行（与后续
            // attach / 命令同一队列 FIFO；构造里的 assHandler.init 无线程校验、
            // 已同步注册完毕）。关闭后才到达的起播不再执行。
            handler.post { if (!closed) runCatching { startPlayback() } }
        } else {
            // mpv：保持原直调（本次改动只涉及 Media3 的线程模型，mpv 命令路径不变）。
            startPlayback()
        }
    }

    /**
     * 盘片状态轮询（原盘会话专用）：
     * - `edition-list` → 标题表（菜单可用时末尾有「Disc Menu」合成项，随导航
     *   状态增减，所以持续轮询而不是读到一次就停）；
     * - `current-edition` → 当前标题索引（面板高亮）；
     * - `disc-menu-active` → 菜单可见性，经 [DiscMenuGate] 防抖（换页瞬间的
     *   false 不翻状态）。
     * 内核活锁时这里会攥在 libmpv 锁上（与既有输出轮询相同），stall 兜底看
     * 的是零锁心跳，不受影响。
     */
    private fun startDiscPolling(mpv: MpvPlayer) {
        reportScope.launch {
            val gate = DiscMenuGate()
            while (!closed) {
                val rawMenu = runCatching { mpv.discMenuActive() }.getOrDefault(false)
                val menu = gate.observe(rawMenu)
                if (menu != _discMenuActive.value) {
                    _discMenuActive.value = menu
                    Log.i(TAG, "盘内菜单：active=$menu")
                }
                val titles = runCatching { mpv.discTitles() }.getOrNull()
                if (!titles.isNullOrEmpty() && titles != _discTitles.value) {
                    _discTitles.value = titles
                }
                val current = runCatching { mpv.currentDiscEdition() }.getOrNull() ?: -1
                if (current != _currentDiscEdition.value) {
                    _currentDiscEdition.value = current
                }
                delay(DISC_POLL_INTERVAL_MS)
            }
        }
    }

    // attach 与 detach 同走命令队列：mpv 的 attach 是攥核心锁的同步 native 调用，
    // 而 surfaceCreated / surfaceChanged 都在主线程回调，直调等于把 UI 押在内核锁上
    // （内核冻住时主线程跟着死，正是命令队列要防的 ANR）。时序上调用方不等待 attach
    // 返回、也不依赖它同步生效——它只是把输出 surface 交给引擎，排队后命令线程空闲时
    // 立即执行，首帧至多晚几毫秒。Media3 的 engine.attach 是 no-op（画面走 attachView，
    // ExoPlayer 自管线程、轻量），保持直调即可。
    fun attach(surface: android.view.Surface, width: Int, height: Int) {
        attachedSurface = surface
        attachedWidth = width
        attachedHeight = height
        attachAtMs = SystemClock.elapsedRealtime()
        detachedSinceAttach = false
        postCommand { engine.attach(surface, width, height) }
    }

    /**
     * embed 路径兜底：仅当本次 attach 之后确实收到过 detach（旧层退场的
     * surfaceDestroyed→detach 落到新会话，把刚 attach 的 Surface 冲掉），且首帧
     * 迟迟未出时，才把同一 Surface 重新 attach 一次。只在 embed + mpv 下生效，
     * GL / Media3 返回 false。
     *
     * 不能只看「attach 后 1.5s 还没 vo-configured」就重挂：P7 双轨的 EL 增强层
     * 软解慢、首帧本来就晚，embed 下重挂同一个 Surface 会让渲染线程重新同步
     * `set hwdec / wid / vo`，把事件线程卡死（三条命令 3s 超时）并触发 stall 重建。
     *
     * vo-configured 读 [MpvPlayer.isVoConfigured] 缓存值而不是同步 getProperty：
     * 本函数在 Compose 主线程调用，内核活锁（如 P7 embed 核心线程攥在
     * MediaCodec.dequeueOutputBuffer）时同步 mpv_get_property 会永挂 → ANR。
     * 心跳停摆说明内核已活锁，重挂也救不活，直接跳过（交给 stall 兜底重建）。
     */
    fun reattachStalledSurfaceIfNeeded(): Boolean {
        if (!embedMpv) return false
        val s = attachedSurface ?: return false
        val mpv = engine as? MpvPlayer ?: return false
        // 内核活锁：轮询心跳停摆，任何重挂都到不了内核，跳过防 ANR / 防白重挂。
        if (mpv.pollHeartbeatStalled(TvPlaybackWatchdog.POLL_STALE_MS)) return false
        val configured = mpv.isVoConfigured()
        val sinceAttachMs = SystemClock.elapsedRealtime() - attachAtMs
        if (!embedSurfaceReattachDue(
                embed = true,
                hasSurface = true,
                voConfigured = configured,
                detachedSinceAttach = detachedSinceAttach,
                sinceAttachMs = sinceAttachMs,
            )
        ) return false
        detachedSinceAttach = false
        Log.i(TAG, "embed 首帧未出（attach 后 Surface 曾被 detach），重挂 Surface")
        attach(s, attachedWidth, attachedHeight)
        return true
    }

    fun attachView(view: android.view.SurfaceView) {
        (engine as? Media3Player)?.attachView(view)
    }

    fun detach() {
        if (attachedSurface != null) detachedSinceAttach = true
        postCommand { engine.detach() }
    }

    /** Media3 的字幕 cue 回调：mpv 自己把字画进画面，不需要壳层。 */
    fun setOnCues(listener: ((androidx.media3.common.text.CueGroup) -> Unit)?) {
        (engine as? Media3Player)?.onCues = listener
    }

    /** 把 ass-media 的 libass 叠层 View 挂进 Media3 的 SubtitleView。 */
    fun attachAssMediaSubtitleView(view: androidx.media3.ui.SubtitleView) {
        (engine as? Media3Player)?.attachAssSubtitleView(view)
    }

    /**
     * 进后台（HOME / 息屏 / 离开页面）：暂停内核并写回续播点。TV 无前台服务
     * 保活，不停的话声音漏后台；重进时后台期的 VO 拆 / 建命令还会在核心锁上
     * 排成长队（embed 直出实测黑屏链）。用户手动暂停不记 pausedByBackground，
     * 回前台不会被自动恢复（判据见 [pauseForBackgroundDue]）。
     */
    fun pauseForBackground() {
        foreground = false
        if (closed) return
        pausedByBackground = pauseForBackgroundDue(
            paused = _state.value.paused,
            ended = _state.value.ended,
        )
        postCommand {
            if (pausedByBackground) runCatching { engine.pause() }
            // 停稳后记续播点（save 内部还有一道 closed / live 守卫）。
            save()
        }
    }

    /** 回前台（onStart）：只恢复「进后台时替用户暂停的」播放；用户手选的暂停不动。 */
    fun resumeFromBackground() {
        foreground = true
        if (!resumeFromBackgroundDue(pausedByBackground, closed)) return
        pausedByBackground = false
        Log.i(TAG, "回前台：恢复后台暂停的播放")
        postCommand { runCatching { engine.play() } }
    }

    /**
     * embed VO 用 Surface 当 wid，surfaceChanged 再 attach 会重建 VO / 重开视频链；
     * 返回 true 时调用方跳过 surfaceChanged 的 attach（只认 surfaceCreated 那一次）。
     * 非 embed 或无 Surface 变化时返回 false 走原路径。
     */
    fun skipSurfaceReattach(): Boolean = embedMpv

    override fun seekTo(positionMs: Long) {
        val wasEnded = _state.value.ended
        val targetMs = positionMs.coerceAtLeast(0)
        postCommand {
            // 用户 seek 接管：续播挂起作废（用户意图比续播点新）。
            pendingSeekMs = 0
            // 内核时长未知时不盲发 seek absolute：mpv 对时长未知的流行为未定义
            // （现场报告：跳片尾），挂起等时长报出（见 UserSeekGate）。
            when (val gate = UserSeekGate.decide(engine.state().durationMs, targetMs)) {
                is UserSeekGate.Decision.SeekNow -> {
                    pendingUserSeekMs = null
                    engine.seekTo(gate.targetMs)
                }
                is UserSeekGate.Decision.Hold -> pendingUserSeekMs = gate.targetMs
            }
            if (wasEnded) engine.play()
        }
    }

    override fun togglePause() = postCommand { engine.togglePause() }

    private fun applySourceHeaders(current: PlaySource) {
        if (engine is MpvPlayer) {
            val fields = DvUserAgent.withDefault(current.headers, userAgent).joinToString(",") {
                "${it.name}: ${mpvListValue(it.value)}"
            }
            engine.setProperty("http-header-fields", fields)
            engine.setProperty(
                "demuxer-lavf-o",
                current.decryptionKey?.takeIf { it.isNotBlank() }?.let { "decryption_key=$it" } ?: "",
            )
            engine.setProperty("audio-files", current.audioUrl?.takeIf { it.isNotBlank() } ?: "")
        } else if (engine is Media3Player) {
            engine.setHttpHeaders(current.headers.map { it.name to it.value })
        }
    }

    /** 失败后重试：清错误、优先重新解析短令牌地址与请求头，再从上次位置续上。 */
    override fun retry() {
        if (closed || _error.value == null) return
        _error.value = null
        // 原盘重开按按标题续播点重定位（main 入口），非盘沿用上次位置。
        pendingSeekMs = if (source.disc) discResumeStart() else lastPositionMs
        // 重试按续播点重定位，用户挂起的 seek 作废（续播接管）。
        pendingUserSeekMs = null
        // loadfile 重置轨表，sub-add 进去的外挂字幕跟着没了（同手机端 retry 口径）。
        pendingExternalSubtitleUrl = null
        selectedExternalSubtitleUrl = null
        lastTracks = emptyList()
        // 重新打开：回到起播加载态（直播等无时长流靠 started 结束加载层）。
        _state.value = _state.value.copy(
            paused = false,
            ended = false,
            buffering = true,
            started = false,
        )
        val current = source
        // 续播点随 load 一起交给内核：非盘源作为起播位置（首帧直接落在续播点，
        // 不闪 00:00）；盘源传 0，仍由 pendingSeek 路径（等位置回退 / 菜单收起）定位。
        val reloadStartMs = if (source.disc) 0 else pendingSeekMs
        val canRefresh = !live &&
            !current.disc &&
            current.itemId.isNotBlank() &&
            !current.url.startsWith("file:", ignoreCase = true)
        if (!canRefresh) {
            postCommand {
                engine.load(current.url, reloadStartMs)
                engine.play()
                applyPlaybackPreferences()
            }
            return
        }
        refreshJob?.cancel()
        val itemId = current.itemId
        refreshJob = reportScope.launch {
            val fresh = runCatchingNoCancellation { repo.playSource(itemId) }.getOrNull()
            if (closed) return@launch
            val next = fresh ?: current
            source = next
            postCommand {
                if (fresh != null) applySourceHeaders(next)
                engine.load(next.url, reloadStartMs)
                engine.play()
                applyPlaybackPreferences()
            }
        }
    }

    /**
     * 物理停止键：停止 = 退出播放，同 BACK 的会话处理（释放内核 + 写回续播点）；
     * 页面退出由 Activity 在路由消费后收尾。close 幂等，重复调没事。
     */
    override fun stop() = close()

    /**
     * 音轨循环切换（控制条「音轨」胶囊在拿不到轨道表时的兜底；↑ 键已不切音轨，
     * 键位见 [TvKeyRouting]）。返回是否有多于一条音轨。
     */
    fun cycleAudio(): Boolean {
        val audios = _state.value.audios
        if (audios.size < 2) return false
        // 从当前选中轨推下一条：面板选轨（selectTrack 直达引擎）不走这里，
        // 独立游标会跟面板选中脱节，直接读 state 才不跳错轨。
        val current = audios.indexOfFirst { it.selected }
        val next = audios[(if (current < 0) 0 else current + 1) % audios.size]
        postCommand {
            audioPreference = next.id
            engine.selectTrack(TrackKind.AUDIO, next.id)
        }
        return true
    }

    fun selectTrack(kind: TrackKind, id: String) = postCommand {
        val externalIndex = if (kind == TrackKind.SUB) TvExternalSubtitles.streamIndex(id) else null
        val externalUrl = if (kind == TrackKind.SUB) {
            TvExternalSubtitles.urlForSelection(id, lastTracks, source.subtitleStreams)
        } else {
            null
        }
        when (kind) {
            TrackKind.AUDIO -> audioPreference = id
            // 外挂字幕（合成行或内核已报出的外挂轨）不进 subtitlePreference：重开补回
            // 走 engine.selectTrack 会落空，改由 selectedExternalSubtitleUrl 记进
            // handoff，新会话再 addSubtitle。内嵌轨 / 关字幕清掉外挂选中态。
            TrackKind.SUB -> when {
                externalIndex != null -> if (externalUrl != null) {
                    pendingExternalSubtitleUrl = externalUrl
                    selectedExternalSubtitleUrl = externalUrl
                    subtitlePreference = null
                }
                externalUrl != null -> {
                    // 内核已把 sub-add 的外挂轨报进 track-list：别清掉直链，否则
                    // 跨内核 handoff 只剩普通字幕身份、新内核也不会重新 addSubtitle。
                    pendingExternalSubtitleUrl = null
                    selectedExternalSubtitleUrl = externalUrl
                    subtitlePreference = null
                }
                else -> {
                    subtitlePreference = id
                    pendingExternalSubtitleUrl = null
                    selectedExternalSubtitleUrl = null
                }
            }
            else -> Unit
        }
        // embed VO 不能画字幕 / OSD，字幕轨无论选哪条都画不出来，直接不切。
        if (kind == TrackKind.SUB && embedMpv) return@postCommand
        if (externalIndex != null) {
            // 服务端外挂字幕不在内核 track-list 里，必须走 addSubtitle（sid 只能选
            // 已在列表里的轨）；鉴权头走全局 http-header-fields（init 里设过），
            // 子轨直链请求能带上。同手机端 PlaybackSession.selectTrack 口径。
            if (externalUrl.isNullOrBlank()) {
                Log.w(TAG, "外挂字幕轨不存在：$id")
                return@postCommand
            }
            Log.i(TAG, "加载外挂字幕：$externalUrl")
            runCatching { engine.addSubtitle(externalUrl) }
            return@postCommand
        }
        // 选内嵌轨 / 关字幕 / 内核已报出的外挂轨：挂起的合成行选中态清理掉。
        pendingExternalSubtitleUrl = null
        engine.selectTrack(kind, id)
    }

    /** 倍速（1f / 1.25f / 1.5f / 2f / 0.5f）；走命令队列，不阻塞主线程。 */
    fun setSpeed(speed: Float) = postCommand {
        speedPreference = speed
        engine.setSpeed(speed)
    }

    /**
     * 画面比例（空串 = 适应；"16:9" / "4:3" / "fill" = 拉伸填满）。
     * 走 [PlayerEngine.setAspect]：keepAspect 由比例模式决定。
     */
    fun setAspectMode(mode: String) = postCommand {
        aspectPreference = mode
        when (mode) {
            "" -> engine.setAspect(keepAspect = true, panscan = 0f, aspectOverride = "")
            "fill" -> engine.setAspect(keepAspect = false, panscan = 1f, aspectOverride = "")
            else -> engine.setAspect(keepAspect = true, panscan = 0f, aspectOverride = mode)
        }
    }

    /** [TvPlaybackControls] 实现：盘内菜单导航（菜单显示且控制层隐藏时由键路由转发）。 */
    override fun discNav(action: String) = postCommand { engine.discNav(action) }

    /** 切到光盘标题（标题面板 OK）：内核直接跳标题不重载；菜单项 = 进盘内菜单。 */
    fun switchDiscTitle(index: Int) = postCommand { engine.switchDiscTitle(index) }

    /**
     * 设置面板切解码方式：软解用 mpv 的 forceSoftDecode（起播前切 hwdec=no），
     * 硬件解码则重新 load 让内核按默认硬解起播。Media3 不支持热切：返回 false
     * （调用方据此不改界面状态）。
     */
    fun setSoftwareDecode(software: Boolean): Boolean {
        if (engine !is MpvPlayer) return false
        // embed VO 下不支持软解（MediaCodec 直出链路没有 GL 软解帧可上屏）：
        // 返回 false 让调用方保持原开关状态，不热切。
        if (mpvEmbed && software) return false
        postCommand {
            val mpv = engine as? MpvPlayer ?: return@postCommand
            // 原盘热切重开按按标题续播点重定位（同 retry 口径）。
            val resumeMs = if (source.disc) discResumeStart() else lastPositionMs
            mpv.forceSoftDecode = software
            // 重开时沿用 retry 的续播口径：把上次位置记成 pendingSeekMs，等首帧事件后由
            // onEvent 的 pendingSeek 路径定位（直接在这里 seekTo 会被 load 的异步起播冲掉）。
            pendingSeekMs = resumeMs
            // loadfile 重置轨表，sub-add 进去的外挂字幕跟着没了（同 retry 口径）。
            pendingExternalSubtitleUrl = null
            selectedExternalSubtitleUrl = null
            lastTracks = emptyList()
            // 复位进度上报节流：重开从起播位置起播，避免被上一次的节流窗口吞掉新位置。
            lastReportedMs = -1L
            // 清掉错误层：错误状态里切解码要能重新起播；回到起播加载态（与 retry 同口径）。
            _error.value = null
            _state.value = _state.value.copy(
                paused = false,
                ended = false,
                buffering = true,
                started = false,
            )
            // 重开前内核里的倍速 / 比例 / 轨道偏好要补回去，否则视觉上全丢。
            // 续播点随 load 前置（同 retry 口径）：非盘源首帧直接落在续播点。
            engine.load(source.url, if (source.disc) 0 else resumeMs)
            engine.play()
            applyPlaybackPreferences()
        }
        return true
    }

    /** 字幕开 / 关：有选中的就关（`no`），没选中的就开第一条。 */
    fun toggleSubtitle(): Boolean {
        val subs = _state.value.subtitles
        if (subs.isEmpty()) return false
        val target = if (subs.any { it.selected }) "no" else subs.first().id
        // 走 selectTrack 同一路由：外挂合成行要经 addSubtitle 分支，直调
        // engine.selectTrack 会把 external:<n> 当 sid 发出去落空。
        selectTrack(TrackKind.SUB, target)
        return true
    }

    /**
     * 切内核 / 重建会话前取一份与引擎无关的播放偏好：倍速、画面比例、字幕是否
     * 关闭、当前字幕与音轨身份（同类型下标 + 语言 + 标题）。新会话通过构造参数
     * [handoff] 套回去（轨道 id 跨内核不同，等轨道表到达后按身份配对）。
     */
    fun handoffSnapshot(): TvPlaybackHandoff {
        val tracks = lastTracks
        fun identity(kind: TrackKind, id: String?): TrackPrefs.Identity? {
            if (id.isNullOrEmpty()) return null
            val ofKind = tracks.filter { it.kind == kind }
            val index = ofKind.indexOfFirst { it.id == id }
            if (index < 0) return null
            val track = ofKind[index]
            return TrackPrefs.Identity(index, track.language, track.title)
        }
        val subtitleOff = subtitlePreference == "no"
        val externalUrl = selectedExternalSubtitleUrl?.takeIf { it.isNotBlank() }
        return TvPlaybackHandoff(
            speed = speedPreference,
            aspect = aspectPreference,
            subtitleOff = subtitleOff,
            subtitle = if (subtitleOff || externalUrl != null) {
                null
            } else {
                identity(TrackKind.SUB, subtitlePreference)
            },
            audio = identity(TrackKind.AUDIO, audioPreference),
            externalSubtitleUrl = if (subtitleOff) null else externalUrl,
        )
    }

    /** 退出 / 进后台写回本地续播位置（直播不写：实时流没有续播语义）。 */
    fun save() {
        // 盘内菜单期间不写：菜单的位置不是正片进度（桌面端同口径，避免菜单
        // 时间污染续播点）。
        if (closed || live || _discMenuActive.value) return
        postCommand {
            runCatching {
                val (position, duration) = snapshot()
                if (duration > 0) memory.save(source.url, position, duration)
                writeDiscProgress(position, duration)
            }
        }
    }

    private fun snapshot(): Pair<Long, Long> {
        val now = engine.state()
        val duration = if (now.durationMs > 0) now.durationMs else _state.value.durationMs
        val position =
            if (now.durationMs > 0 || now.positionMs > 0) now.positionMs else _state.value.positionMs
        return position to duration
    }

    override fun close() = requestClose(null)

    /**
     * 关闭并在内核真正释放完成后回调（[onClosed] 在 close 的工作线程上，
     * 调用方需要切主线程时自行 post）。用于切内核 / 回退重建会话：先让旧
     * 内核（尤其 mpv GL 渲染线程）在旧 SurfaceView 仍挂着时收尾，再换新会话，
     * 避免 Surface 先被移除导致 eglSwapBuffers 卡死/驱动崩溃。
     */
    fun closeAndThen(onClosed: () -> Unit) = requestClose(onClosed)

    private fun requestClose(onClosed: (() -> Unit)?) {
        var runNow = false
        var start = false
        synchronized(closeLock) {
            if (onClosed != null) {
                if (closeFinished) runNow = true else closeWaiters += onClosed
            }
            if (!closed) {
                closed = true
                start = true
            }
        }
        if (runNow) {
            onClosed?.invoke()
            return
        }
        if (!start) return
        reportScope.cancel()
        // 整段投命令线程：close 常在主线程被调（DisposableEffect onDispose / 退出
        // 路径），而 snapshot() 要读 mpv 属性（攥核心锁）、engine.close() 要等内核
        // 线程收尾——内核冻住时主线程会跟着死（2026-12 实测换集 ANR + 杀进程）。
        // 绕过 postCommand 的 closed 守卫，直接入队。
        val finish = Runnable {
            try {
                var reportLaunched = false
                // 直播不写续播、不上报（itemId 是 "live:" 占位，进媒体库是脏数据）；
                // 盘内菜单期间同理（菜单位置不是正片进度）。
                if (!live && !_discMenuActive.value) {
                    runCatching {
                        val (position, duration) = snapshot()
                        if (duration > 0) {
                            memory.save(source.url, position, duration)
                            writeDiscProgress(position, duration)
                            // 只报真正播过的：没起播就退出（位置 0）不报停止，
                            // 与手机 / 桌面同一口径，不记没有播放的「最后播放」。
                            if (shouldReportPlayback(position, duration)) {
                                // 退出时的最后一次上报用独立 scope：reportStopped 是 suspend。
                                val itemId = source.itemId
                                val posSec = position / 1000
                                val durSec = duration / 1000
                                Log.i(TAG, "上报停止 $itemId pos=$posSec dur=$durSec")
                                reportLaunched = true
                                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                                    runCatchingNoCancellation { repo.reportStopped(itemId, posSec, durSec) }
                                    // 与手机侧同口径：最后一次上报落地后再通知返回页刷新，
                                    // 否则详情 / 首页重取会读到写回前的旧进度。
                                    PlaybackEvents.notifyPlaybackClosed(itemId)
                                }
                            }
                        }
                        // Trakt 收尾：与上面同一位置 / 时长口径；报不报由
                        // 状态机裁决（没起播过 = idle，不报）。
                        scrobbler?.stop(position, duration)
                    }
                }
                if (!reportLaunched && !live) {
                    PlaybackEvents.notifyPlaybackClosed(source.itemId)
                }
                runCatching { engine.close() }
            } finally {
                val waiters = synchronized(closeLock) {
                    closeFinished = true
                    closeWaiters.toList().also { closeWaiters.clear() }
                }
                waiters.forEach { runCatching { it() } }
            }
        }
        val handler = engine.commandHandler
        if (handler != null) {
            // ExoPlayer.release / state 同样要求应用线程：专用模式投 media3-app，
            // release 的同步等待（最长 500ms）不再占主线程；默认模式即主线程
            // （与旧行为一致）。waiters 在 finish 完成后触发（切内核两阶段交接：
            // 旧内核释放完才建新会话），onClosed 在引擎线程回调，调用方自行跳主线程。
            handler.post(finish)
        } else {
            commandQueue.offer(finish)
        }
        commandQueue.offer(POISON)
    }

    private fun reportProgress(positionMs: Long, durationMs: Long) {
        if (live) return
        // 盘内菜单期间不上报：菜单的时间轴不是正片进度（同 save 的门控）。
        if (_discMenuActive.value) return
        if (positionMs <= 0 || durationMs <= 0) return
        if (pendingSeekMs > 0) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastReportAtMs < REPORT_EVERY_MS) return
        if (lastReportedMs >= 0 && kotlin.math.abs(positionMs - lastReportedMs) < 1_000) return
        lastReportAtMs = now
        lastReportedMs = positionMs
        writeDiscProgress(positionMs, durationMs)
        // 与手机端同口径打点：成功路径也留痕，排障时不必只看服务端 ts。
        Log.i(TAG, "上报进度 ${source.itemId} pos=${positionMs / 1000} dur=${durationMs / 1000}")
        reportScope.launch {
            runCatchingNoCancellation { repo.reportProgress(source.itemId, positionMs / 1000, durationMs / 1000) }
        }
    }

    /**
     * 盘会话按标题进度写回：当前标题 id 一条；当前是默认标题时同步写 main
     * 入口（起播续播读它）。菜单门控在调用方（save / reportProgress / close
     * 都已有 _discMenuActive 门），这里只负责写。
     */
    private fun writeDiscProgress(positionMs: Long, durationMs: Long) {
        if (!source.disc || positionMs <= 0 || durationMs <= 0) return
        // 内核没报 edition（标题表还没出来 / 内核走 lavf 回落）时记 title 0：
        // 单标题盘与回落场景也留得住续播点，好过整条不记。
        val current = if (_currentDiscEdition.value >= 0) _currentDiscEdition.value else 0
        runCatching {
            discProgress.save(
                DiscProgressStore.titleKey(discName, current),
                positionMs,
                durationMs,
            )
            // main 入口 = 默认标题的记录；标题表没出来时只有一条记录，即默认。
            val titles = _discTitles.value
            val isDefaultEntry = titles.any { it.index == current && it.isDefault } ||
                (titles.isEmpty() && current == 0)
            if (isDefaultEntry) {
                discProgress.save(DiscProgressStore.mainKey(discName), positionMs, durationMs)
            }
            Log.d(TAG, "盘按标题进度写回：title=$current pos=${positionMs}ms dur=${durationMs}ms main=$isDefaultEntry")
        }
    }

    private fun onEvent(event: PlayerEvent) {
        // 关闭防护：release 是异步的（投引擎线程），关闭窗口内内核还可能回调
        // （状态 / 轨道 / release 超时的错误事件）——此时页面已在退出 / 切内核，
        // 一律忽略，不再翻界面状态、不触发回退（与手机端 [PlaybackSession] 同口径）。
        if (closed) return
        when (event) {
            is PlayerEvent.State -> {
                val s = event.state
                if (source.disc) {
                    // 盘：内核从标题起点打开（起播位置未前置），沿用旧路径——等新
                    // 实例位置明显回到续播点之前再 seek；盘内菜单显示时不消费（菜单
                    // 段没时间轴语义），菜单收起后下一帧事件自然落地。
                    val resumeTarget = resumeLanding(
                        pendingMs = pendingSeekMs,
                        positionMs = s.positionMs,
                        durationMs = s.durationMs,
                        menuBlocked = _discMenuActive.value,
                    )
                    if (resumeTarget != null) {
                        engine.seekTo(resumeTarget)
                        lastReportedMs = resumeTarget
                        lastReportAtMs = SystemClock.elapsedRealtime()
                        pendingSeekMs = 0
                    }
                } else {
                    // 非盘：内核已按 load 的 startPositionMs 从续播点起播（首帧即
                    // 在续播点），时长就绪即消费 pending；位置已落位就不重复 seek。
                    when (val landing = engineStartResume(pendingSeekMs, s.positionMs, s.durationMs)) {
                        is EngineStartResume.Seek -> {
                            engine.seekTo(landing.targetMs)
                            lastReportedMs = landing.targetMs
                            lastReportAtMs = SystemClock.elapsedRealtime()
                            pendingSeekMs = 0
                        }
                        EngineStartResume.Landed -> {
                            // 引擎已落在续播点：只消费 pending（进度上报受
                            // pendingSeekMs > 0 门控），不再 seek。
                            lastReportedMs = pendingSeekMs
                            lastReportAtMs = SystemClock.elapsedRealtime()
                            pendingSeekMs = 0
                        }
                        EngineStartResume.Wait -> Unit
                    }
                }
                // 内核时长未知期间挂起的用户 seek：时长一报出就落地（见
                // [UserSeekGate]）。不走 resumeSeekTarget 的「片尾附近 → 从头播」
                // 兜底——那是续播专用语义，用户主动 seek 的目标照办。
                val userSeek = pendingUserSeekMs
                if (userSeek != null && s.durationMs > 0) {
                    pendingUserSeekMs = null
                    engine.seekTo(userSeek)
                    lastReportedMs = userSeek
                    lastReportAtMs = SystemClock.elapsedRealtime()
                }
                val duration = if (s.durationMs > 0) s.durationMs else lastDurationMs
                lastDurationMs = duration
                val unknown = s.durationMs <= 0 && s.positionMs <= 0
                val position = if (unknown) lastPositionMs else s.positionMs
                lastPositionMs = position
                // 起播信号锁存：直播 / 无时长流靠它结束起播加载层。
                val nowStarted = _state.value.started || s.started || duration > 0
                _state.value = _state.value.copy(
                    positionMs = position,
                    durationMs = duration,
                    paused = s.paused,
                    ended = s.ended,
                    buffering = s.buffering,
                    started = nowStarted,
                    bufferedMs = maxOf(s.bufferedMs, position),
                    videoAspect = s.videoAspect,
                )
                // 起播打点：会话创建 → 起播信号首次锁存（与 Activity 的
                // 「起播链路」日志拼出完整起播耗时）。
                if (nowStarted && !startedLogged) {
                    startedLogged = true
                    Log.i(
                        TAG,
                        "起播：会话→起播 ${SystemClock.elapsedRealtime() - createdAtMs}ms" +
                            "（duration=${duration}ms）",
                    )
                }
                reportProgress(position, duration)
                // Trakt 观看记录：状态机驱动（起播 5 秒报 start、暂停 / 恢复 /
                // 收尾各自裁决，见 TraktScrobbleGate）。状态事件是轮询来的，
                // 裁决幂等，重复驱动安全。
                scrobbler?.onFrame(position, duration, s.paused, s.ended)
                // 实际输出（HDR / DV 直出或降级、音频直通 / 解码）：起播后 gamma /
                // 音轨参数就绪才会变，按 1s 节流补到界面状态。
                refreshOutput(force = false)
                maybeFallbackMpvRender()
                refreshDecodeIndicator()
            }

            is PlayerEvent.Tracks -> {
                // 轨道表打点：会话创建 → 内核轨道表首次到达（规格 chips / 面板用）。
                if (!tracksLogged) {
                    tracksLogged = true
                    Log.i(
                        TAG,
                        "轨道表就绪：会话→轨道 ${SystemClock.elapsedRealtime() - createdAtMs}ms",
                    )
                }
                // 重开（切解码 / 重试）后轨道表才就绪：把之前选的字幕 / 音轨补回去。
                if (restoreTracksPending) {
                    restoreTracksPending = false
                    subtitlePreference?.let { engine.selectTrack(TrackKind.SUB, it) }
                    audioPreference?.let { engine.selectTrack(TrackKind.AUDIO, it) }
                }
                // 原盘 remux 的轨只有容器标题、lang 为空：按轨序用服务器表补缺
                // （和手机端 / 桌面端同一套逻辑）。
                val serverAudios = mediaInfo?.audios.orEmpty()
                val audios = event.tracks.filter { it.kind == TrackKind.AUDIO }.mapIndexed { i, t ->
                    val server = serverAudios.getOrNull(i)
                    if (server?.language != null && TrackLabels.languageName(t.language) == null) {
                        t.copy(language = server.language)
                    } else {
                        t
                    }
                }
                val serverSubs = mediaInfo?.subtitles.orEmpty()
                val kernelSubs = event.tracks.filter { it.kind == TrackKind.SUB }
                val subs = kernelSubs.mapIndexed { i, t ->
                    val server = serverSubs.getOrNull(i)
                    if (server != null && TrackLabels.languageName(t.language) == null) {
                        t.copy(language = server.language)
                    } else if (server != null && TrackLabels.isCodecLabel(t.title)) {
                        t.copy(title = server.title ?: t.title)
                    } else {
                        t
                    }
                }
                // 服务端外挂字幕：不在内核 track-list 里，合成面板行（同手机端
                // ExternalSubtitleRules 口径）；内核已报出 sub-add 进去的轨时由内核行
                // 承担，合成行退出、挂起选中态清掉。
                // 跨内核切换带来的字幕 / 音轨偏好：新内核轨道 id 与旧内核不同，
                // 按「同类型下标 + 语言 / 标题」配对（同手机端 TrackPrefs 口径）。
                lastTracks = audios + subs
                pendingAudioIdentity?.let { identity ->
                    val matched = matchedTrack(audios, identity)
                    if (matched != null) {
                        pendingAudioIdentity = null
                        audioPreference = matched.id
                        if (!matched.selected) engine.selectTrack(TrackKind.AUDIO, matched.id)
                    } else if (audios.isNotEmpty()) {
                        pendingAudioIdentity = null
                    }
                }
                pendingSubtitleIdentity?.let { identity ->
                    val matched = matchedTrack(subs, identity)
                    if (matched != null) {
                        pendingSubtitleIdentity = null
                        subtitlePreference = matched.id
                        if (!matched.selected) engine.selectTrack(TrackKind.SUB, matched.id)
                    } else if (subs.isNotEmpty()) {
                        pendingSubtitleIdentity = null
                    }
                }
                val externalEligible = TvExternalSubtitles.eligible(
                    source.subtitleStreams,
                    kernelSubs.mapNotNull { it.externalFilename }.toSet(),
                )
                pendingExternalSubtitleUrl?.let { url ->
                    if (kernelSubs.any { it.externalFilename == url }) pendingExternalSubtitleUrl = null
                }
                _state.value = _state.value.copy(
                    audios = audios.map {
                        TvTrack(
                            id = it.id,
                            title = TrackLabels.audioName(it.language, it.title, it.codec).ifBlank { "音轨 ${it.id}" },
                            selected = it.selected,
                        )
                    },
                    subtitles = buildSubtitleRows(subs, externalEligible, pendingExternalSubtitleUrl),
                    videoCodec = event.tracks.firstOrNull { it.kind == TrackKind.VIDEO }?.codec
                        ?: _state.value.videoCodec,
                )
                // 默认字幕（对齐手机 / 桌面端口径）：首次 Tracks 到达、用户没手动
                // 选过（subtitlePreference == null）时，自动挑一条中文（简体 → 繁体 →
                // 中文 → 服务器表，见 [resolveAutoSubtitle]）。Media3 会按容器默认
                // 自选一条（可能是英文 / 双语），所以 Media3 下即使内核已选也按我们
                // 的默认重选；embed VO 不渲染字幕，不自动选（选了也是白耗解码）。
                if (!autoSubtitleApplied) {
                    val media3 = engine is Media3Player
                    // Media3 轨道表可能先到一帧空的：等字幕轨出现再判定。
                    if (!media3 || subs.isNotEmpty()) {
                        autoSubtitleApplied = true
                        val kernelSelected = subs.any { it.selected }
                        if (!embedMpv && subtitlePreference == null && (media3 || !kernelSelected)) {
                            val target = resolveAutoSubtitle(subs, mediaInfo?.subtitles.orEmpty())
                            if (target != null) {
                                val already = media3 && subs.any { it.id == target.id && it.selected }
                                subtitlePreference = target.id
                                if (!already) {
                                    Log.i(TAG, "自动选默认字幕：${target.title}（${target.id}）")
                                    postCommand { runCatching { engine.selectTrack(TrackKind.SUB, target.id) } }
                                }
                            }
                        }
                    }
                }
                // 切音轨 / 轨道就绪后立即刷新音频输出标签（直通 / 解码）。
                refreshOutput(force = true)
                maybeFallbackMpvRender()
            }

            is PlayerEvent.Error -> {
                Log.w(TAG, "播放失败：${event.message}")
                val fallback = onEngineFallback
                if (fallback != null && !closed) {
                    // 跨内核兜底只做一次（Media3 → mpv）：DV 直出 / HDR10+ 路由到
                    // Media3 后平台解码器起不来时，mpv 至少还能按自己的链路播
                    // （DV 走 RPU 注入 + SDR tone-map）。失败原因一并给播放页，
                    // 摘要进降级说明（完整文本只在这里的日志里）。
                    Log.i(TAG, "Media3 播放失败，回退 mpv 重试")
                    fallback(event.message)
                    return
                }
                if (_error.value == null) {
                    _error.value = event.message
                    _state.value = _state.value.copy(paused = true)
                }
            }

            is PlayerEvent.Log -> Unit
        }
    }
}

/** 续播 seek 判定：旧实例还在重载过渡期上报旧位置时的安全余量。 */
private const val RESUME_FRESH_MARGIN_MS = 1_500L

/** embed 首帧兜底重挂判定：只认 attach 后真的发生过 detach，且宽限期过后仍未出画。 */
internal fun embedSurfaceReattachDue(
    embed: Boolean,
    hasSurface: Boolean,
    voConfigured: Boolean,
    detachedSinceAttach: Boolean,
    sinceAttachMs: Long,
): Boolean = embed && hasSurface && !voConfigured && detachedSinceAttach &&
    sinceAttachMs >= 1_500L

/**
 * reload（重试 / 解码热切）后续播 seek 的落点判定（null = 还不能 seek）。
 *
 * 旧内核实例在 `loadfile` 完成前仍会继续上报旧位置（≈ pending），如果第一帧带时长的
 * State 就消费 pending 并 seek，seek 会落在旧文件 / 未完成的 loadfile 上被吞掉，新
 * 实例随后从 0 起播。必须等新实例的位置明显回到续播点之前（从 0 附近起播）再 seek；
 * 距片尾 5s 内按从头播处理（与原口径一致）。
 */
internal fun resumeSeekTarget(pendingMs: Long, positionMs: Long, durationMs: Long): Long? {
    if (pendingMs <= 0 || durationMs <= 0) return null
    val target = if (pendingMs >= durationMs - 5_000) 0L else pendingMs
    if (target > RESUME_FRESH_MARGIN_MS && positionMs >= target - RESUME_FRESH_MARGIN_MS) {
        return null
    }
    return target
}

/**
 * 续播落点 + 盘内菜单门控：菜单显示时不消费（seek 进菜单段无意义），菜单
 * 收起后照常走 [resumeSeekTarget] 的「新实例位置回到续播点之前」判定。
 */
internal fun resumeLanding(
    pendingMs: Long,
    positionMs: Long,
    durationMs: Long,
    menuBlocked: Boolean,
): Long? {
    if (menuBlocked) return null
    return resumeSeekTarget(pendingMs, positionMs, durationMs)
}

/** 非盘源续播消费判定（引擎已按 load 的起播位置前置）。 */
internal sealed interface EngineStartResume {
    /** 无挂起续播点或时长未就绪：不动，等下一帧事件。 */
    data object Wait : EngineStartResume

    /** 引擎尚未落在续播点（或片尾兜底改了目标）：补一次 seek。 */
    data class Seek(val targetMs: Long) : EngineStartResume

    /** 引擎已落在续播点：只消费挂起，不再 seek。 */
    data object Landed : EngineStartResume
}

/**
 * 非盘源续播消费判定：起播位置已随 load 前置给内核（mpv `start` 选项 / Media3
 * setMediaItem 起点），首帧即落在续播点。时长就绪时：
 * - 距片尾 5s 内的续播点按已看完处理 → 从头播（与旧 [resumeSeekTarget] 口径一致）；
 * - 上报位置已在目标附近 → [EngineStartResume.Landed]，只消费挂起不重复 seek
 *   （重复 seek 会重建解码链，起播平白多一次缓冲顿挫）；
 * - 位置没跟上（内核忽略了起播位置 / 时长先报出）→ [EngineStartResume.Seek] 兜底。
 *
 * retry 重载过渡期旧实例仍上报旧位置（≈ 挂起点），判为 Landed 提前消费挂起是
 * 安全的：新实例已按起播位置起播，不需要再等位置回退。
 */
internal fun engineStartResume(
    pendingMs: Long,
    positionMs: Long,
    durationMs: Long,
): EngineStartResume {
    if (pendingMs <= 0 || durationMs <= 0) return EngineStartResume.Wait
    val target = if (pendingMs >= durationMs - 5_000) 0L else pendingMs
    val landed = kotlin.math.abs(positionMs - target) <= RESUME_FRESH_MARGIN_MS
    return if (landed) EngineStartResume.Landed else EngineStartResume.Seek(target)
}

/**
 * 编码 profile 是否 >8-bit：HEVC `Main 10` / H.264 `High 10` / AV1 `Main 10` /
 * VP9 `Profile 2|3` 等；文本里带 10 / 12（如 `High 4:2:2 10`）也算。
 */
internal fun isHighBitDepthProfile(profile: String?): Boolean {
    val p = profile?.trim()?.lowercase().orEmpty()
    if (p.isEmpty()) return false
    if (p.contains("main 10") || p.contains("main10") ||
        p.contains("high 10") || p.contains("high10")
    ) {
        return true
    }
    if (p.contains("profile 2") || p.contains("profile 3")) return true
    return Regex("""(^|[^0-9])(10|12)([^0-9]|$)""").containsMatchIn(p)
}

/** 像素格式是否 >8-bit：`yuv420p10le` / `p010` / `nv12_10` 等。 */
internal fun isHighBitDepthPixelFormat(pixelFormat: String?): Boolean {
    val f = pixelFormat?.trim()?.lowercase().orEmpty()
    if (f.isEmpty()) return false
    return f.contains("p010") || f.contains("p016") ||
        f.contains("p210") || f.contains("p410") ||
        f.contains("10le") || f.contains("10be") ||
        f.contains("12le") || f.contains("12be") ||
        f.contains("_10") || f.contains("10bit")
}

/** 跨内核切换（会话重建）带过去的播放偏好；播放位置由调用方另行传 `startPositionMs`。 */
data class TvPlaybackHandoff(
    val speed: Float = 0f,
    val aspect: String = "",
    val subtitleOff: Boolean = false,
    val subtitle: TrackPrefs.Identity? = null,
    val audio: TrackPrefs.Identity? = null,
    val externalSubtitleUrl: String? = null,
)

/**
 * 按身份从新内核的同类轨道里找对应轨（手机端 `PlaybackSession.matchedTrack`
 * 同口径，适配跨内核时轨道 id 不同）：语言 + 标题精确匹配 → 同下标同语言 →
 * 同语言首条 → 原下标兜底。
 */
internal fun matchedTrack(tracks: List<TrackInfo>, identity: TrackPrefs.Identity?): TrackInfo? {
    identity ?: return null
    val language = identity.language?.takeIf { it.isNotEmpty() }
    val title = identity.title.orEmpty()
    val byIndex = tracks.getOrNull(identity.index)
    if (language != null) {
        tracks.firstOrNull { it.language == language && it.title == title }?.let { return it }
        if (byIndex != null && byIndex.language == language) return byIndex
        tracks.firstOrNull { it.language == language }?.let { return it }
    }
    if (byIndex != null) return byIndex
    if (language == null && title.isNotEmpty()) {
        tracks.firstOrNull { it.title == title }?.let { return it }
    }
    return null
}

/** 视频是否 >8-bit：位深、编码 profile 或像素格式任一命中。 */
internal fun isHighBitDepthVideo(
    bitDepth: Int?,
    codecProfile: String?,
    pixelFormat: String?,
): Boolean = (bitDepth ?: 0) > 8 ||
    isHighBitDepthProfile(codecProfile) ||
    isHighBitDepthPixelFormat(pixelFormat)

/**
 * GL ES 2.x 设备上 mpv GL 硬解 >8-bit 视频不可渲染（Mali-450 把 RK3528 OMX 的
 * AFBC 0x1b / nv12_10 输出映射成 dummy_mali_image，画面纯黑）。GL ES 3 设备、
 * embed VO（MediaCodec 直出 Surface）或软解都不受此限制。
 */
internal fun mpvGlHighBitDepthUnrenderable(
    glEs3: Boolean,
    embed: Boolean,
    hardwareDecode: Boolean,
    codecProfile: String?,
    bitDepth: Int?,
    pixelFormat: String? = null,
): Boolean {
    if (glEs3 || embed || !hardwareDecode) return false
    return isHighBitDepthVideo(bitDepth, codecProfile, pixelFormat)
}
