package com.dvplayer.app.tv

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.dvplayer.core.MediaInfo
import com.dvplayer.core.PlaySource
import com.dvplayer.data.DvRepository
import com.dvplayer.data.TrackLabels
import com.dvplayer.player.EngineId
import com.dvplayer.player.PlaybackMemory
import com.dvplayer.player.PlayerEngine
import com.dvplayer.player.PlayerEvent
import com.dvplayer.player.TrackInfo
import com.dvplayer.player.TrackKind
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

/**
 * TV 播放页和内核之间的薄壳（手机侧 [com.dvplayer.app.PlaybackSession] 的 TV 精简版）。
 *
 * 只保留：创建内核、事件翻界面状态、轨道标签、续播写回与进度上报。
 * 弹幕 / 投屏 / PiP / 片头片尾标记都不在 TV 范围（见 docs/M2-ANDROID.md §10）。
 */
class TvPlaybackSession(
    context: Context,
    private val repo: DvRepository,
    private val source: PlaySource,
    engineId: EngineId,
    dvProfile: Int?,
    startPositionMs: Long,
    private val proxy: String,
    private val mediaInfo: MediaInfo?,
    private val allowSelfSigned: Boolean,
) : AutoCloseable {

    private companion object {
        const val TAG = "DvTvPlayback"
        const val REPORT_EVERY_MS = 10_000L

        /** 命令线程的退出信号（FIFO 里排到它才退）。 */
        val POISON = Runnable { }
    }

    private val appContext = context.applicationContext
    private val memory = PlaybackMemory(appContext)
    private val reportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
        commandQueue.offer(Runnable { block() })
    }

    /** 进度上报节流用的单调时钟。 */
    @Volatile private var lastReportAtMs = 0L
    @Volatile private var lastReportedMs = -1L
    @Volatile private var closed = false
    @Volatile private var lastDurationMs = 0L
    @Volatile private var lastPositionMs = startPositionMs
    /** 起播位置：mpv 打开文件前 seek 会丢，等第一次拿到时长再 seek。 */
    @Volatile private var pendingSeekMs = startPositionMs

    /** Media3 出过视频尺寸 = 解码器出过帧；黑屏看门狗靠它判断。 */
    @Volatile private var videoSizeSeen = false

    private val _state = MutableStateFlow(TvPlaybackState(positionMs = startPositionMs))
    val state: StateFlow<TvPlaybackState> = _state

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    val engine: PlayerEngine = when (engineId) {
        // TV 骨架暂未接「缓存时长」设置：固定 512MB 预算（等价旧行为）。
        EngineId.MEDIA3 -> Media3Player(appContext, 512L * 1024 * 1024)
        EngineId.MPV -> MpvPlayer()
    }

    init {
        if (engine is Media3Player) {
            // 鉴权头：Media3 走自己 DataSource 的默认头（mpv 走 http-header-fields）。
            engine.setHttpHeaders(source.headers.map { it.name to it.value })
            engine.onVideoSize = { _, _ -> videoSizeSeen = true }
        }
        // 黑屏看门狗：起播 8s 内核始终没出视频就置 noVideo，界面解释原因
        // （B3 老设备降级：4K 碟在这类设备上两个内核都黑屏）。判定写日志，
        // 事后能查。
        reportScope.launch {
            delay(8_000)
            if (closed) return@launch
            val noVideo = when (engine) {
                // Media3：onVideoSize 没响过 = 解码器从没出帧。
                is Media3Player -> _error.value == null && !videoSizeSeen
                // mpv：4K 落到软解（硬解不可用 / DV P5 强制）——老设备软解 4K
                // 不出画，有声无黑屏就靠这层说清。
                is MpvPlayer -> engine.hardwareDecode() == false &&
                    (mediaInfo?.video?.height ?: 0) >= 2160
                else -> false
            }
            Log.i(TAG, "黑屏看门狗：noVideo=$noVideo（engine=${engine.javaClass.simpleName}）")
            if (noVideo) _state.value = _state.value.copy(noVideo = true)
        }
        if (engine is MpvPlayer) {
            // 播完停最后一帧，别 unload 文件（同手机端）。
            engine.setProperty("keep-open", "yes")
            engine.setCacheSizeMb(512)
            val displayManager = appContext.getSystemService(Context.DISPLAY_SERVICE)
                as? android.hardware.display.DisplayManager
            // hdrCapabilities / desiredMaxLuminance 要 API 24：显式守卫（lint NewApi
            // 认 SDK_INT 比较，认不出 runCatching 兜底）；runCatching 留作 binder
            // 异常兜底。24 以下拿不到峰值亮度，按无 HDR 处理（-1）。
            val peakNits: Float? =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    runCatching {
                        displayManager?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
                            ?.hdrCapabilities?.desiredMaxLuminance?.toFloat()
                    }.getOrNull()
                } else {
                    null
                }
            engine.displayHdrPeakNits = peakNits ?: -1f
            engine.setDolbyVisionProfile(dvProfile)
            if (source.headers.isNotEmpty()) {
                val fields = source.headers.joinToString(",") { "${it.name}: ${it.value}" }
                engine.setProperty("http-header-fields", fields)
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
        }
        engine.setListener(::onEvent)
        engine.load(source.url)
        engine.play()
    }

    // attach 与 detach 同走命令队列：mpv 的 attach 是攥核心锁的同步 native 调用，
    // 而 surfaceCreated / surfaceChanged 都在主线程回调，直调等于把 UI 押在内核锁上
    // （内核冻住时主线程跟着死，正是命令队列要防的 ANR）。时序上调用方不等待 attach
    // 返回、也不依赖它同步生效——它只是把输出 surface 交给引擎，排队后命令线程空闲时
    // 立即执行，首帧至多晚几毫秒。Media3 的 engine.attach 是 no-op（画面走 attachView，
    // ExoPlayer 自管线程、轻量），保持直调即可。
    fun attach(surface: android.view.Surface, width: Int, height: Int) =
        postCommand { engine.attach(surface, width, height) }

    fun attachView(view: android.view.SurfaceView) {
        (engine as? Media3Player)?.attachView(view)
    }

    fun detach() = postCommand { engine.detach() }

    fun seekTo(positionMs: Long) {
        val wasEnded = _state.value.ended
        postCommand {
            engine.seekTo(positionMs)
            if (wasEnded) engine.play()
        }
    }

    fun togglePause() = postCommand { engine.togglePause() }

    /** 失败后重试：清错误、重开同一地址，从上次位置续上。 */
    fun retry() {
        if (_error.value == null) return
        _error.value = null
        pendingSeekMs = lastPositionMs
        postCommand {
            engine.load(source.url)
            engine.play()
        }
    }

    /** 音轨循环切换（↑ 键）；返回是否有多于一条音轨。 */
    fun cycleAudio(): Boolean {
        val audios = _state.value.audios
        if (audios.size < 2) return false
        // 从当前选中轨推下一条：面板选轨（selectTrack 直达引擎）不走这里，
        // 独立游标会跟面板选中脱节，直接读 state 才不跳错轨。
        val current = audios.indexOfFirst { it.selected }
        val next = audios[(if (current < 0) 0 else current + 1) % audios.size]
        postCommand { engine.selectTrack(TrackKind.AUDIO, next.id) }
        return true
    }

    fun selectTrack(kind: TrackKind, id: String) =
        postCommand { engine.selectTrack(kind, id) }

    /** 字幕开 / 关：有选中的就关（`no`），没选中的就开第一条。 */
    fun toggleSubtitle(): Boolean {
        val subs = _state.value.subtitles
        if (subs.isEmpty()) return false
        val target = if (subs.any { it.selected }) "no" else subs.first().id
        postCommand { engine.selectTrack(TrackKind.SUB, target) }
        return true
    }

    /** 退出 / 进后台写回本地续播位置。 */
    fun save() {
        if (closed) return
        postCommand {
            runCatching {
                val (position, duration) = snapshot()
                if (duration > 0) memory.save(source.url, position, duration)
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

    override fun close() {
        if (closed) return
        closed = true
        reportScope.cancel()
        // 整段投命令线程：close 常在主线程被调（DisposableEffect onDispose / 退出
        // 路径），而 snapshot() 要读 mpv 属性（攥核心锁）、engine.close() 要等内核
        // 线程收尾——内核冻住时主线程会跟着死（2026-12 实测换集 ANR + 杀进程）。
        // 绕过 postCommand 的 closed 守卫，直接入队。
        commandQueue.offer(Runnable {
            runCatching {
                val (position, duration) = snapshot()
                if (duration > 0) {
                    memory.save(source.url, position, duration)
                    // 退出时的最后一次上报用独立 scope：reportStopped 是 suspend。
                    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                        runCatchingNoCancellation { repo.reportStopped(source.itemId, position / 1000, duration / 1000) }
                    }
                }
            }
            runCatching { engine.close() }
        })
        commandQueue.offer(POISON)
    }

    private fun reportProgress(positionMs: Long, durationMs: Long) {
        if (positionMs <= 0 || durationMs <= 0) return
        if (pendingSeekMs > 0) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastReportAtMs < REPORT_EVERY_MS) return
        if (lastReportedMs >= 0 && kotlin.math.abs(positionMs - lastReportedMs) < 1_000) return
        lastReportAtMs = now
        lastReportedMs = positionMs
        reportScope.launch {
            runCatchingNoCancellation { repo.reportProgress(source.itemId, positionMs / 1000, durationMs / 1000) }
        }
    }

    private fun onEvent(event: PlayerEvent) {
        when (event) {
            is PlayerEvent.State -> {
                val s = event.state
                if (pendingSeekMs > 0 && s.durationMs > 0) {
                    val target = if (pendingSeekMs >= s.durationMs - 5_000) 0L else pendingSeekMs
                    engine.seekTo(target)
                    lastReportedMs = target
                    lastReportAtMs = SystemClock.elapsedRealtime()
                    pendingSeekMs = 0
                }
                val duration = if (s.durationMs > 0) s.durationMs else lastDurationMs
                lastDurationMs = duration
                val unknown = s.durationMs <= 0 && s.positionMs <= 0
                val position = if (unknown) lastPositionMs else s.positionMs
                lastPositionMs = position
                _state.value = _state.value.copy(
                    positionMs = position,
                    durationMs = duration,
                    paused = s.paused,
                    ended = s.ended,
                    bufferedMs = maxOf(s.bufferedMs, position),
                )
                reportProgress(position, duration)
            }

            is PlayerEvent.Tracks -> {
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
                val subs = event.tracks.filter { it.kind == TrackKind.SUB }.mapIndexed { i, t ->
                    val server = serverSubs.getOrNull(i)
                    if (server != null && TrackLabels.languageName(t.language) == null) {
                        t.copy(language = server.language)
                    } else if (server != null && TrackLabels.isCodecLabel(t.title)) {
                        t.copy(title = server.title ?: t.title)
                    } else {
                        t
                    }
                }
                _state.value = _state.value.copy(
                    audios = audios.map {
                        TvTrack(
                            id = it.id,
                            title = TrackLabels.audioName(it.language, it.title, it.codec).ifBlank { "音轨 ${it.id}" },
                            selected = it.selected,
                        )
                    },
                    subtitles = subs.map {
                        TvTrack(
                            id = it.id,
                            title = TrackLabels.subtitleLabel(it.language, it.title).ifBlank { "字幕 ${it.id}" },
                            selected = it.selected,
                        )
                    },
                    videoCodec = event.tracks.firstOrNull { it.kind == TrackKind.VIDEO }?.codec
                        ?: _state.value.videoCodec,
                )
            }

            is PlayerEvent.Error -> {
                Log.w(TAG, "播放失败：${event.message}")
                if (_error.value == null) {
                    _error.value = event.message
                    _state.value = _state.value.copy(paused = true)
                }
            }

            is PlayerEvent.Log -> Unit
        }
    }
}