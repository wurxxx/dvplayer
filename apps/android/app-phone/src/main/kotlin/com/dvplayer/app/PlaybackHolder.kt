package com.dvplayer.app

import android.content.Context
import android.util.Log
import com.dvplayer.core.PlaySource
import com.dvplayer.player.EngineId
import com.dvplayer.player.MediaSessionController
import com.dvplayer.player.PlaybackForegroundService
import com.dvplayer.data.DvRepoHolder
import com.dvplayer.data.PlaybackEvents
import com.dvplayer.ui.phone.player.PlayerPlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import com.dvplayer.data.runCatchingNoCancellation

/**
 * 进程级的播放持有者：让播放不跟着 Activity 走。
 *
 * 之前的做法是 `PlaybackSession` 活在 Compose 的 `remember` 里，Activity 一被
 * 回收（旋转、进后台、系统回收）就 `close()`，播放立刻停。这里把 session
 * 提到单例上：
 *
 * - 播放页只负责把 Surface 交进来 / 拿走，不再创建内核
 * - Activity 销毁时只 detach Surface，音频继续；回到前台重新 attach 就恢复出画
 * - 顺带接上 [MediaSessionController]（通知栏 / 锁屏 / 蓝牙按键都能控制）和
 *   前台服务（后台不被杀）
 * - 真正「退出播放」由用户点关闭 / 返回触发，这时才 [close]
 *
 * 单例只在主线程访问；内核自己管线程。
 */
object PlaybackHolder {

    private const val TAG = "DvPlaybackHolder"

    /** 当前会话；null 表示没在播。 */
    private var session: PlaybackSession? = null

    /** 当前会话的标识，用来判断 Activity 重进时是不是同一部片。 */
    private var currentUrl: String? = null

    /**
     * 当前会话的条目 id：退出播放时告诉详情页「刚播的是哪一集」（item 177）。
     * 详情页的媒体信息要跟着刚播的那集走——续播集挑选会跳过已看完的集，
     * 只按续播集挑会停在不一致的旧集上。
     */
    private var currentItemId: String? = null

    /** 当前会话走的代理；同一个 URL 换了代理也要重建内核。 */
    private var currentProxy: String? = null

    /**
     * 是否已经真正退出过。[close] 在返回键路径上会被调两次（先 close 再 finish，
     * `onDestroy` 里 `isFinishing` 又兜一次）：第二次 session 已经是 null，
     * 不能再发一次「播放结束」——那会在第一次的「等上报落地再通知」之前
     * 就触发详情页重取，读回旧的续播点。下一轮 [open] 建新会话时复位。
     */
    private var closed = false

    /**
     * 切内核时被「挂起」的旧会话。
     *
     * 以前切内核直接 `close()` 旧会话，新内核起不来再切回去时只能从零重新
     * 打开流——4K 网络流要重新缓冲十几秒，画面全黑，用户以为卡死。现在切换
     * 期间旧会话只是暂停 + 断开画面，解复用缓冲全留着；确认新内核能播才真正
     * 关掉它，新内核失败就直接接回去，几乎立刻出画。
     *
     * 同一时刻最多挂一个：连续切内核时更早的那个直接关掉。
     */
    private var suspended: PlaybackSession? = null

    /** 挂起前是否在播；回滚接回去时按它恢复，别把用户主动暂停的片弄响。 */
    private var suspendedWasPlaying = false

    /** 通知 / 锁屏控制。跟着 session 一起建。 */
    private var mediaSession: MediaSessionController? = null

    private var scope: CoroutineScope? = null
    private var ticker: Job? = null

    /** 最近一次的内核状态；Activity 重建时先用它渲染，避免闪一下 0:00。 */
    var lastState: PlayerPlaybackState? = null
        private set

    /** 当前会话的播放状态流；没有会话时为 null。 */
    val state: StateFlow<PlayerPlaybackState>?
        get() = session?.state

    val videoAspect: StateFlow<Float?>?
        get() = session?.videoAspect

    val isActive: Boolean
        get() = session != null

    /**
     * 打开一个播放会话。同一个 url + 同一个内核时直接复用（Activity 重建、
     * 旋转都不会打断播放）；换片 / 换内核才重建。
     */
    fun open(
        context: Context,
        source: PlaySource,
        engineId: EngineId,
        dvProfile: Int?,
        startPositionMs: Long,
        proxy: String = "",
        mediaInfo: com.dvplayer.core.MediaInfo? = null,
        allowSelfSigned: Boolean = true,
        /** 弹幕匹配：剧名（电影用片名）。 */
        danmakuTitle: String? = null,
        /** 弹幕匹配：集号；null 表示电影。 */
        danmakuEpisode: Int? = null,
        /** 弹幕匹配：年份（可选）。 */
        danmakuYear: Int? = null,
        /** 播放地址里已知的时长（毫秒）：短视频不自动加载弹幕。 */
        mediaDurationMs: Long = 0,
        /**
         * 轨道偏好的键（媒体条目 id）：音轨 / 字幕偏好按条目存（桌面版同口径），
         * 起播时按这一条存的身份套。null = 不按偏好套（测试入口等）。
         */
        trackItemId: String? = null,
        /**
         * 通知栏 / 锁屏标题：调用方传播放页顶栏的规整结果（同源），缺省用源标题。
         */
        notificationTitle: String = source.title,
    ): PlaybackSession {
        val appContext = context.applicationContext
        val proxyValue = proxy.trim()
        session?.let { existing ->
            val sameSource = currentUrl == source.url &&
                existing.engineId == engineId &&
                currentProxy == proxyValue
            if (sameSource) {
                Log.i(TAG, "复用已有会话：${source.url}")
                return existing
            }
            if (currentUrl == source.url) {
                // 同一个片换内核：挂起而不是关掉，见 [suspended]。
                Log.i(TAG, "换内核，挂起旧会话：${existing.engineId} -> $engineId")
                suspendCurrent(existing)
            } else {
                Log.i(TAG, "换片，关闭旧会话")
                close()
            }
        }

        Log.i(TAG, "新建会话：${source.url} · $engineId")
        // 播放缓冲 / 缓存时长在 open() 时读设置：改动从下一次新建会话生效，
        // 播放中不热切换（播放页也进不了设置）。
        val playbackPrefs = com.dvplayer.data.PlaybackPrefs(appContext)
        val created = PlaybackSession(
            appContext,
            source,
            engineId,
            dvProfile,
            startPositionMs,
            preferredAudioIdentity = trackItemId?.let {
                com.dvplayer.data.TrackPrefs.audioIdentity(appContext, it)
            },
            preferredSubtitleIdentity = trackItemId?.let {
                com.dvplayer.data.TrackPrefs.subtitleIdentity(appContext, it)
            },
            proxy = proxyValue,
            bufferSizeMb = playbackPrefs.bufferSizeMb,
            cacheMinutes = playbackPrefs.cacheMinutes,
            serverInfo = mediaInfo,
            allowSelfSigned = allowSelfSigned,
            danmakuTitle = danmakuTitle,
            danmakuEpisode = danmakuEpisode,
            danmakuYear = danmakuYear,
            mediaDurationMs = mediaDurationMs,
            notificationTitle = notificationTitle,
        )
        session = created
        closed = false
        currentUrl = source.url
        currentProxy = proxyValue
        currentItemId = source.itemId

        // 起播对账（T6-O1）：新会话意味着条目进入播放，按核心当前的已看状态
        // 重置它的「播放完成」翻转计数。PlaySource 上的进度是核心 play_source
        // 直读进度文件的新鲜值，本地源据此算出与核心 finished_entry 同口径的
        // 判定；否则上一轮的计数状态会把「取消已看 / 外部改过进度 → 重看到
        // ≥95%」的翻转吃掉，首页不重拉（T6 真机回归观察 O1）。复用会话
        // （同一片回到播放页）不进这里：期间状态若有变化，setWatched / 进度
        // 保存各自已对账。
        DvRepoHolder.repo?.notePlaybackStarted(
            source.itemId, source.positionSeconds, source.durationSeconds,
        )

        // 通知栏 / 锁屏控制 + 前台服务。标题与顶栏同源（规整后的），不再是裸 source.title。
        runCatching {
            val controller = MediaSessionController(
                appContext, created.engine, created.notificationTitle,
                positionMs = { created.state.value.positionMs },
                onSeekTo = created::seekTo,
            )
            mediaSession = controller
            PlaybackForegroundService.start(appContext, controller.notification())
            startTicker(appContext, created, controller)
        }.onFailure { Log.w(TAG, "媒体会话 / 前台服务启动失败：${it.message}") }

        return created
    }

    /** 每次拿到内核状态就同步给通知栏；顺带缓存给 Activity 重建用。 */
    private fun startTicker(
        context: Context,
        session: PlaybackSession,
        controller: MediaSessionController,
    ) {
        ticker?.cancel()
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        scope = newScope
        ticker = newScope.launch {
            session.state.collect { s ->
                lastState = s
                controller.update(
                    MediaSessionController.PlaybackStateSnapshot(
                        positionMs = s.positionMs,
                        durationMs = s.durationMs,
                        paused = s.paused,
                        speed = s.speed,
                    ),
                )
            }
        }
    }

    /**
     * 把当前会话挂起：暂停、断开画面、留着解复用缓冲。
     *
     * 暂停是必须的：新内核接管 Surface 之前旧内核还在出声音，两个声音会叠一起。
     */
    private fun suspendCurrent(existing: PlaybackSession) {
        suspended?.let { stale ->
            runCatching { stale.close() }
        }
        suspendedWasPlaying = !existing.state.value.paused
        runCatching { existing.pause() }
        runCatching { existing.detach() }
        suspended = existing
    }

    /**
     * 新内核确认能播：挂起的旧会话可以真关了。
     *
     * 由播放页在新内核报出时长时调用（切换完成的那一刻）。
     */
    fun commitSwitch() {
        suspended?.let { old ->
            Log.i(TAG, "新内核已起播，关闭挂起的旧会话")
            runCatching { old.close() }
        }
        suspended = null
        suspendedWasPlaying = false
    }

    /**
     * 新内核起不来：丢掉它，把挂起的旧会话接回来。
     *
     * 返回接回来的会话；没有可回滚的（比如本来就只有一个内核）返回 null。
     * 旧会话的解复用缓冲还在，所以这里不需要重新打开流，画面很快就回来。
     */
    fun rollback(): PlaybackSession? {
        val old = suspended ?: return null
        Log.i(TAG, "新内核失败，回滚到挂起的会话：${old.engineId}")
        // 丢掉失败的新会话。它的 Surface 已经在 detach，关掉不会影响画面。
        ticker?.cancel()
        ticker = null
        scope?.cancel()
        scope = null
        mediaSession?.release()
        mediaSession = null
        runCatching { session?.close() }

        suspended = null
        session = old
        currentUrl = old.sourceUrl
        currentProxy = old.proxyValue
        lastState = old.state.value
        if (suspendedWasPlaying) runCatching { old.play() }
        suspendedWasPlaying = false

        // 通知栏 / 前台服务挂回旧会话。
        runCatching {
            val controller = MediaSessionController(
                AppContextHolder.get(),
                old.engine,
                old.notificationTitle,
                positionMs = { old.state.value.positionMs },
                onSeekTo = old::seekTo,
            )
            mediaSession = controller
            PlaybackForegroundService.start(AppContextHolder.get(), controller.notification())
            startTicker(AppContextHolder.get(), old, controller)
        }.onFailure { Log.w(TAG, "回滚后媒体会话恢复失败：${it.message}") }

        return old
    }

    /** Activity 销毁：只断开画面，播放继续。 */
    fun detachSurface() {
        session?.detach()
    }

    /** 用户真正退出播放：存进度、停服务、释放内核。 */
    fun close() {
        if (closed) return
        closed = true
        ticker?.cancel()
        ticker = null
        scope?.cancel()
        scope = null
        // 先释放媒体会话：不 release 的话通知栏 / 锁屏那条会一直残留，
        // MediaSession 也还挂着「正在播放」，系统面板会显示过期状态。
        mediaSession?.release()
        mediaSession = null
        // 退出时那次「上报停止」的 Job：要等它落地再通知详情页刷新，否则
        // 「回详情重取」和「写续播点」并发，网络慢时会读回旧的续播点
        // （桌面版 PlayerWindow 关窗时也是先 await 上报再发通知）。
        val stopReport = session?.let { s ->
            // close 里要 JNI / 释放播放器，异常不能把整个退出路径带下去：退出通知
            // 和后面的前台服务停止都还得做（挂起会话的关闭也是这么兜的）。
            runCatching { s.close() }
            s.stopReportJob
        }
        // 刚播完的条目 id 要在 session 清空前拿走：详情页刷新时靠它把选中集
        // 切到这一集（item 177）。
        val playedItemId = currentItemId
        session = null
        suspended?.let { runCatching { it.close() } }
        suspended = null
        suspendedWasPlaying = false
        currentUrl = null
        currentProxy = null
        currentItemId = null
        lastState = null
        runCatching { PlaybackForegroundService.stop(AppContextHolder.get()) }
        notifyPlaybackClosed(stopReport, playedItemId)
    }

    /**
     * 上报落地后通知详情页「播放结束了」。
     *
     * 没有上报（位置 / 时长还是 0）就直接发：那种情况下服务端本来就没变化。
     */
    private fun notifyPlaybackClosed(stopReport: Job?, itemId: String?) {
        if (stopReport == null) {
            PlaybackEvents.notifyPlaybackClosed(itemId)
            return
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatchingNoCancellation { stopReport.join() }
            PlaybackEvents.notifyPlaybackClosed(itemId)
        }
    }
}

/**
 * 前台服务停止需要一个 Context，而 [PlaybackHolder.close] 可能从任何地方调用。
 * 由 Activity 在启动时塞进来。
 */
object AppContextHolder {
    private var context: Context? = null

    fun set(context: Context) {
        this.context = context.applicationContext
    }

    fun get(): Context = requireNotNull(context) { "AppContextHolder 未初始化" }
}
