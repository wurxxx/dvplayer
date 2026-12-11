package com.dvplayer.ui.phone.cast

import android.content.Context
import android.util.Log
import com.dvplayer.core.PlaySource
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.thread
import com.dvplayer.data.runCatchingNoCancellation

/** 投屏页面的状态。 */
sealed interface CastUiState {
    data object Idle : CastUiState

    data class Scanning(
        val devices: List<DlnaRenderer> = emptyList(),
        val busy: Boolean = true,
    ) : CastUiState

    data class Connecting(val device: DlnaRenderer) : CastUiState

    data class Casting(
        val device: DlnaRenderer,
        val paused: Boolean = false,
        val positionMs: Long = 0,
        val durationMs: Long = 0,
    ) : CastUiState

    data class Failed(
        val message: String,
        val devices: List<DlnaRenderer> = emptyList(),
    ) : CastUiState
}

/**
 * 投屏控制器：发现设备 → 开局域网媒体桥 → AVTransport 播放 → 轮询进度。
 *
 * 生命周期跟着播放页：页面销毁（[release]）时停掉电视并关桥；投屏期间手机端
 * 本地播放由调用方暂停，避免两边同时出声。
 */
class CastController(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow<CastUiState>(CastUiState.Idle)
    val state: StateFlow<CastUiState> = _state

    private var scanJob: Job? = null
    private var pollJob: Job? = null
    private var server: LanMediaServer? = null
    private var client: DlnaClient? = null

    /** 防止「连接中按了停止 / 又选了另一台」时旧的连接把状态写回来。 */
    private var generation = 0

    fun scan() {
        scanJob?.cancel()
        _state.value = CastUiState.Scanning(busy = true)
        scanJob = scope.launch {
            val devices = withContext(Dispatchers.IO) {
                runCatchingNoCancellation { DlnaDiscovery(appContext).discover() }.getOrDefault(emptyList())
            }
            _state.value = CastUiState.Scanning(devices = devices, busy = false)
        }
    }

    fun castTo(
        renderer: DlnaRenderer,
        play: PlaySource,
        startPositionMs: Long,
        /** 源配置的「允许自签名证书」：桥对源站也要用同一套策略。 */
        allowSelfSigned: Boolean = true,
        /** 源配置的 HTTP 代理；空串直连。 */
        proxy: String = "",
    ) {
        scanJob?.cancel()
        val gen = ++generation
        _state.value = CastUiState.Connecting(renderer)
        scope.launch {
            var started: LanMediaServer? = null
            try {
                val media = castMedia(play, allowSelfSigned, proxy)
                started = LanMediaServer(media).also { it.start() }
                val dlna = DlnaClient(renderer)
                val mediaUrl = started.url
                withContext(Dispatchers.IO) {
                    dlna.setAvTransportUri(mediaUrl)
                    if (startPositionMs > 3_000) dlna.seek(startPositionMs)
                    dlna.play()
                }
                if (gen != generation) {
                    // 用户连接中取消了（或又选了另一台）：把电视按停、关桥。
                    // 收尾放独立线程——这里回到主线程了，直接调 SOAP 会触发
                    // NetworkOnMainThreadException，被 runCatching 吞掉，电视就一直播。
                    thread(name = "dv-cast-cancel", isDaemon = true) {
                        started.close()
                        runCatching { dlna.stop() }
                    }
                    return@launch
                }
                server = started
                client = dlna
                _state.value = CastUiState.Casting(
                    device = renderer,
                    paused = false,
                    positionMs = startPositionMs.coerceAtLeast(0),
                )
                startPolling(dlna, gen)
            } catch (err: Exception) {
                Log.w(TAG, "投屏失败", err)
                started?.close()
                if (gen == generation) {
                    _state.value = CastUiState.Failed(err.message ?: "投屏失败")
                }
            }
        }
    }

    fun togglePause() {
        val current = _state.value as? CastUiState.Casting ?: return
        val dlna = client ?: return
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    if (current.paused) dlna.play() else dlna.pause()
                }.isSuccess
            }
            if (!ok) return@launch
            val now = _state.value as? CastUiState.Casting ?: return@launch
            _state.value = now.copy(paused = !current.paused)
        }
    }

    fun seekTo(positionMs: Long) {
        val current = _state.value as? CastUiState.Casting ?: return
        val dlna = client ?: return
        val target = positionMs.coerceIn(0, current.durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
        scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { dlna.seek(target) }.isSuccess }
            if (!ok) return@launch
            val now = _state.value as? CastUiState.Casting ?: return@launch
            _state.value = now.copy(positionMs = target)
        }
    }

    fun stop() {
        generation++
        pollJob?.cancel()
        val oldClient = client
        val oldServer = server
        client = null
        server = null
        _state.value = CastUiState.Idle
        // 收尾用独立线程：紧接着页面销毁时会 scope.cancel()，协程可能还没跑到
        // 关桥就被取消，桥会留到进程结束。
        thread(name = "dv-cast-stop", isDaemon = true) {
            runCatching { oldClient?.stop() }
            oldServer?.close()
        }
    }

    /** 页面销毁：不再回到投屏页，清掉资源即可。 */
    fun release() {
        generation++
        scanJob?.cancel()
        pollJob?.cancel()
        val oldClient = client
        val oldServer = server
        client = null
        server = null
        _state.value = CastUiState.Idle
        thread(name = "dv-cast-release", isDaemon = true) {
            runCatching { oldClient?.stop() }
            oldServer?.close()
        }
        scope.cancel()
    }

    private fun startPolling(dlna: DlnaClient, gen: Int) {
        pollJob?.cancel()
        pollJob = scope.launch {
            var failures = 0
            var stoppedPolls = 0
            var polls = 0
            // 起播阶段不少电视会先报 STOPPED / NO_MEDIA_PRESENT 缓冲，见过一次
            // PLAYING 才算真的播过，之后连续三轮 STOPPED 才收摊。
            var playedOnce = false
            while (isActive) {
                delay(2_000)
                if (gen != generation) break
                val snapshot = withContext(Dispatchers.IO) {
                    runCatching { dlna.transportInfo() to dlna.positionInfo() }.getOrNull()
                }
                if (snapshot == null) {
                    // 电视偶尔回一次超时不代表掉线；连续三次就收摊，回到手机播放。
                    if (++failures >= 3) {
                        endCast("和电视的连接断了")
                        break
                    }
                    continue
                }
                failures = 0
                polls++
                val transport = snapshot.first.state
                if (transport == "PLAYING") playedOnce = true
                stoppedPolls = if (transport == "STOPPED" || transport == "NO_MEDIA_PRESENT") {
                    stoppedPolls + 1
                } else {
                    0
                }
                if (playedOnce && stoppedPolls >= 3) {
                    endCast("电视已停止播放")
                    break
                }
                // 一直没播起来（源不对、电视解不了码）：30 秒后别再干等。
                if (!playedOnce && polls >= 15) {
                    endCast("电视一直没有开始播放")
                    break
                }
                val current = _state.value as? CastUiState.Casting ?: break
                _state.value = current.copy(
                    paused = transport != "PLAYING",
                    positionMs = snapshot.second.positionMs.takeIf { it > 0 }
                        ?: current.positionMs,
                    durationMs = snapshot.second.durationMs.takeIf { it > 0 }
                        ?: current.durationMs,
                )
            }
        }
    }

    /**
     * 电视那头结束（播完 / 被遥控器停掉 / 断网）：收掉桥和会话，状态交给
     * [CastUiState.Failed]；Activity 会按「投屏前是否在播」决定要不要恢复本地。
     */
    private fun endCast(message: String) {
        generation++
        pollJob?.cancel()
        val oldClient = client
        val oldServer = server
        client = null
        server = null
        _state.value = CastUiState.Failed(message)
        thread(name = "dv-cast-end", isDaemon = true) {
            runCatching { oldClient?.stop() }
            oldServer?.close()
        }
    }

    private fun castMedia(play: PlaySource, allowSelfSigned: Boolean, proxy: String): CastMedia {
        // 原盘（ISO / BDMV）电视不认识，也不能按普通文件喂过去。
        if (play.disc) throw IllegalStateException("原盘暂时不能投屏")
        val url = play.url
        if (url.contains("://")) {
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
                throw IllegalStateException("这个源暂时不能投屏：只支持本地文件和 HTTP(S)")
            }
            return CastMedia.Remote(url, play.headers, allowSelfSigned, proxy)
        }
        val file = File(url)
        if (!file.isFile) throw IllegalStateException("本地文件不存在，无法投屏")
        return CastMedia.LocalFile(file)
    }

    private companion object {
        const val TAG = "DvCast"
    }
}
