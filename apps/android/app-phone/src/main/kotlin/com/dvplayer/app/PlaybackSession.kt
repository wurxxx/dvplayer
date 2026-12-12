package com.dvplayer.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.SurfaceView
import androidx.media3.common.text.CueGroup
import com.dvplayer.core.PlaySource
import com.dvplayer.core.SubtitleStyle
import com.dvplayer.player.CacheBudget
import com.dvplayer.player.EngineId
import com.dvplayer.player.PlaybackMemory
import com.dvplayer.player.PlayerEngine
import com.dvplayer.player.PlayerEvent
import com.dvplayer.player.TrackInfo
import com.dvplayer.player.TrackKind
import com.dvplayer.player.media3.Media3Player
import com.dvplayer.player.mpv.MpvPlayer
import com.dvplayer.data.DvRepoHolder
import com.dvplayer.data.TrackLabels
import com.dvplayer.data.TrackPrefs
import com.dvplayer.ui.phone.data.SubtitleStylePrefs
import com.dvplayer.ui.phone.danmaku.DanmakuAccess
import com.dvplayer.ui.phone.danmaku.DanmakuAccessPolicy
import com.dvplayer.ui.phone.danmaku.DanmakuAss
import com.dvplayer.ui.phone.danmaku.DanmakuComment
import com.dvplayer.ui.phone.danmaku.DanmakuImport
import com.dvplayer.ui.phone.danmaku.DanmakuPrefs
import com.dvplayer.ui.phone.danmaku.DanmakuSearchResult
import com.dvplayer.ui.phone.danmaku.DanmakuService
import com.dvplayer.ui.phone.player.PlayerAspect
import com.dvplayer.ui.phone.player.PlayerPlaybackState
import com.dvplayer.ui.phone.player.PlayerTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import com.dvplayer.data.runCatchingNoCancellation

/**
 * 播放页和内核之间的一层薄壳。
 *
 * 只做三件事：创建内核、把 [PlayerEngine] 的事件翻成界面状态、
 * 退出时把进度写回 [PlaybackMemory]。UI 不直接碰 `:player`。
 */
class PlaybackSession(
    context: Context,
    private val source: PlaySource,
    /** 当前内核；切内核时整个 session 会被重建。 */
    val engineId: EngineId,
    dvProfile: Int?,
    /** 续播位置（0 表示从头）。 */
    startPositionMs: Long,
    /** 详情页选过的音轨身份（下标 + 语言 / 标题）；null = 不指定。 */
    private val preferredAudioIdentity: TrackPrefs.Identity? = null,
    /** 详情页选过的字幕身份（index 可能是 SUBTITLE_OFF）；null = 不指定。 */
    private val preferredSubtitleIdentity: TrackPrefs.Identity? = null,
    /** 这个源的 HTTP 代理；空表示直连。网络源只有 mpv 一条路，所以只设给 mpv。 */
    private val proxy: String = "",
    /** 播放缓冲上限（MB），跟设置里的「播放缓冲」一个值；现在是硬上限。 */
    private val bufferSizeMb: Int = 512,
    /**
     * 「缓存时长」档位（分钟），见 [com.dvplayer.data.PlaybackPrefs]；
     * 0 = 无限制（只受 [bufferSizeMb] 硬上限约束，旧行为）。
     * 预读预算 = min(MB 硬上限, 估算码率 × 本档位)，见 [CacheBudget]。
     */
    private val cacheMinutes: Int = 0,
    /**
     * 服务器的媒体信息（ffprobe 读到的轨道表）。
     *
     * 原盘 remux 的 mpv 轨常常只有容器标题、`lang` 为空，光看内核轨认不出中文。
     * 桌面端 `PlayerSession` 用这份表按轨序补语言、并按它决定默认选哪条字幕，
     * 这里照同一套逻辑。
     */
    private val serverInfo: com.dvplayer.core.MediaInfo? = null,
    /** 源配置里的「允许自签名证书」；false 时给 mpv 打开证书校验。 */
    private val allowSelfSigned: Boolean = true,
    /** 弹幕匹配用的剧名（桌面端按「剧名 + 集号」查找）。null 表示不加载弹幕。 */
    private val danmakuTitle: String? = null,
    /** 当前集号；null 表示电影（按片名找剧场版）。 */
    private val danmakuEpisode: Int? = null,
    /** 年份：开着「匹配时带年份」时优先同年（±1）的候选。 */
    private val danmakuYear: Int? = null,
    /** 播放地址里已知的时长（毫秒）：判断「短视频不自动加载」。 */
    private val mediaDurationMs: Long = 0,
    /**
     * 通知栏 / 锁屏标题：与播放页顶栏同源（[com.dvplayer.ui.phone.player.PlayerUiModelFactory]
     * 规整后的结果），不再是可能为空的裸 source.title。
     */
    val notificationTitle: String = source.title,
) : AutoCloseable {

    private companion object {
        const val TAG = "DvTracks"

        /** 进度上报间隔，和桌面端 `PlayerSession.reportEvery` 一致。 */
        const val REPORT_EVERY_MS = 10_000L
    }

    private val appContext = context.applicationContext
    private val memory = PlaybackMemory(appContext)
    private val subtitleStylePrefs = SubtitleStylePrefs(appContext)

    /** 进度上报的后台 scope；[close] 时取消。 */
    private val reportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // —— 弹幕（弹弹play → Compose 排版，两个内核共用）——

    private val danmakuPrefs = DanmakuPrefs(appContext)

    /** 弹幕设置（总开关 / 显示 / 源 / 关键词）；设置页和播放页共用。 */
    private val _danmakuSettings = MutableStateFlow(danmakuPrefs.settings)
    val danmakuSettings: StateFlow<com.dvplayer.core.DanmakuSettings> = _danmakuSettings

    /**
     * 本集运行时开关：只影响这一次播放，不写设置。
     * 实际是否显示 = 设置页总开关 && 本集开关（[com.dvplayer.core.DanmakuSettings.isVisible]）。
     */
    private val _danmakuItemEnabled = MutableStateFlow(true)
    val danmakuItemEnabled: StateFlow<Boolean> = _danmakuItemEnabled

    private val isDanmakuVisible: Boolean
        get() = _danmakuSettings.value.isVisible(_danmakuItemEnabled.value)

    /** 设置页是另一个 [DanmakuPrefs] 实例：监听总开关 / 换源并同步到本会话。 */
    private val danmakuPrefsObserver = danmakuPrefs.observeChanges { value ->
        applyDanmakuPrefs(value)
    }

    /** 加载状态 / 失败原因（"弹幕 123" / "没匹配到这一集"）。 */
    private val _danmakuStatus = MutableStateFlow<String?>(null)
    val danmakuStatus: StateFlow<String?> = _danmakuStatus

    /** 手动搜索：进行中 / 结果 / 失败原因。 */
    private val _danmakuSearching = MutableStateFlow(false)
    val danmakuSearching: StateFlow<Boolean> = _danmakuSearching
    private val _danmakuSearchResults = MutableStateFlow<List<DanmakuSearchResult>>(emptyList())
    val danmakuSearchResults: StateFlow<List<DanmakuSearchResult>> = _danmakuSearchResults
    private val _danmakuSearchError = MutableStateFlow<String?>(null)
    val danmakuSearchError: StateFlow<String?> = _danmakuSearchError

    /**
     * 排版结果：由 App 按播放时间在 Compose 里画，mpv / Media3 都走这一份，
     * 不再交给 libass 或 Media3 的 SubtitleView，字号和位置因此完全一致。
     */
    private val _danmakuPlan = MutableStateFlow<DanmakuAss.Plan?>(null)
    val danmakuPlan: StateFlow<DanmakuAss.Plan?> = _danmakuPlan

    /** 两个内核都支持：弹幕是 UI 层绘制，与内核无关。 */
    val danmakuSupported: Boolean get() = true

    private val danmakuScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var danmakuJob: Job? = null
    private var danmakuSearchJob: Job? = null
    /** 关弹幕 / 换集时自增；联网 job 回来时凭它丢弃过期结果。 */
    @Volatile private var danmakuGeneration = 0
    @Volatile private var danmakuEpisodeId: Int? = null
    @Volatile private var danmakuComments: List<DanmakuComment> = emptyList()
    /** 这份弹幕是不是本地导入的（导入后改设置只重排，不重新联网覆盖）。 */
    @Volatile private var danmakuImported = false
    /** 时长：优先用播放地址里已知的，内核报出后再兜底。 */
    @Volatile private var knownDurationMs = mediaDurationMs

    /** 上次上报的时间和位置：暂停时位置不动，不重复上报同一个点。 */
    @Volatile private var lastReportAtMs = 0L
    @Volatile private var lastReportedMs = -1L

    private val progress = PlaybackProgress(startPositionMs)
    private val closed: Boolean get() = progress.isClosed

    /**
     * 退出播放时那次「上报停止」的 Job。`PlaybackHolder` 等它落地后再通知
     * 详情页刷新（对齐桌面版：先写完续播点再重取，免得读回旧值）。
     * 值为 null 表示没有需要上报的进度（位置或时长还是 0）。
     */
    @Volatile
    var stopReportJob: Job? = null
        private set

    /** 挂起 / 回滚时 [PlaybackHolder] 要按原样把这些挂回去。 */
    val sourceUrl: String get() = source.url
    val proxyValue: String get() = proxy

    /**
     * 音频焦点 + 耳机拔出。播放页通常已经持有一个，这里默认自己建一个，
     * 方便 `PlaybackSession` 单独使用（验证页 / 测试）。
     */
    private val audioControl: PlaybackAudioControl = PlaybackAudioControl(
        context,
        onPause = { engine.pause() },
        onResume = { engine.play() },
        onVolumeScale = { engine.setVolume(it) },
    )

    /**
     * 起播前的码率估算（bit/s），见 [CacheBudget.estimateBitRateBps]：
     * 服务器报的流码率优先；拿不到时用「文件大小 ÷ 时长」（sizeBytes 来自
     * Rust core 的 size_bytes，本地源是 stat）；再拿不到走保守默认码率，
     * 起播后 MpvPlayer 按 file-size / duration 的真实码率精化一次。
     */
    private val estimatedBitRateBps: Long? = CacheBudget.estimateBitRateBps(
        serverInfo?.video?.bitRate,
        serverInfo?.sizeBytes,
        maxOf(mediaDurationMs, source.durationSeconds * 1000L),
    )

    /** 内核实例。`PlaybackHolder` 要把同一个实例交给通知栏控制。 */
    val engine: PlayerEngine = when (engineId) {
        EngineId.MEDIA3 -> Media3Player(
            context.applicationContext,
            CacheBudget.budgetBytes(bufferSizeMb, cacheMinutes, estimatedBitRateBps),
        )
        EngineId.MPV -> MpvPlayer()
    }

    init {
        // 起播前先摆好字幕样式；mpv 的 sub-* 属性随时可改，Media3 的
        // SubtitleView 在 Activity 里按同一份样式初始化。
        applySubtitleStyle(subtitleStylePrefs.style)
    }

    /** 播放中改样式：mpv 立即生效；Media3 由壳层的 SubtitleView 负责。 */
    fun applySubtitleStyle(style: SubtitleStyle) {
        val normalized = style.normalized()
        (engine as? MpvPlayer)?.applySubtitleStyle(normalized)
    }

    /** Media3 的 cue 回调；mpv 自己把字画进画面，不需要壳层。 */
    fun setOnCues(listener: ((CueGroup) -> Unit)?) {
        (engine as? Media3Player)?.onCues = listener
    }

    private val _state = MutableStateFlow(
        PlayerPlaybackState(
            positionMs = startPositionMs,
            durationMs = 0,
            paused = true,
            engine = if (engineId == EngineId.MPV) "mpv" else "Media3",
        ),
    )
    val state: StateFlow<PlayerPlaybackState> = _state

    /**
     * 播放失败的原因（已翻成中文）。null = 正常。
     *
     * 画面黑了但没有任何提示是最难排查的状态：mpv 打开失败时只会打日志，
     * 界面停在黑屏。内核（mpv 的起播看门狗、Media3 的 onPlayerError）把原因
     * 推上来，播放页盖一层「播放失败 + 原因 + 重试」。
     */
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    /** Media3 报告的真实视频比例；mpv 在自己的 FBO 里做黑边，不需要。 */
    private val _videoAspect = MutableStateFlow<Float?>(null)
    val videoAspect: StateFlow<Float?> = _videoAspect

    /**
     * 用户选的画面比例。内核属性才是真正生效的那个，这里留一份让播放页在
     * Activity 重建后能恢复，并在换集 / 重试后重套。
     *
     * `@Volatile`：主线程写，mpv 的轮询线程在 `Tracks` 事件里读，避免读到
     * 旧值把刚选的模式盖回去。
     */
    @Volatile
    var aspect: PlayerAspect = PlayerAspect.Fit
        private set

    /**
     * 起播位置。mpv 在文件打开前 seek 会被丢掉，所以等第一次拿到时长再 seek。
     */
    @Volatile private var pendingSeekMs = startPositionMs

    /** 详情页的音轨 / 字幕偏好只在第一次拿到轨道列表时应用。 */
    private var appliedPreferredTracks = false

    /** 语言码 / 标题里能不能认出中文。判定逻辑和桌面版共用 [TrackLabels]。 */
    private fun isChinese(language: String?, title: String?): Boolean =
        TrackLabels.isChinese(language, title)

    /** 简中优先：zh-CN / chs / 简体 / 简英双语 这类。 */
    private fun isSimplified(track: TrackInfo): Boolean =
        TrackLabels.isSimplified(track.language, track.title)

    /** 按详情页存的序号取轨道；音轨越界时退回第一条（保证有声音），字幕越界就不选。 */
    /**
     * 按存的身份找轨（桌面版 matchedAudioTrack / matchedSubtitleTrack 同口径）：
     * 下标还有效且语言 / 标题对得上就直接用下标；语言 / 标题对不上（各集轨道
     * 布局不同）就按语言 + 标题找、退而按语言找；下标越界时只按语言找。
     */
    private fun matchedTrack(tracks: List<TrackInfo>, identity: TrackPrefs.Identity?): TrackInfo? {
        identity ?: return null
        val language = identity.language?.takeIf { it.isNotEmpty() }
        val title = identity.title ?: ""
        val byIndex = tracks.getOrNull(identity.index)
        fun byLanguage(): TrackInfo? =
            tracks.firstOrNull { it.language == language && it.title == title }
                ?: tracks.firstOrNull { it.language == language }
        if (byIndex == null) {
            return if (language == null) null else byLanguage()
        }
        if (language == null) return byIndex
        return tracks.firstOrNull { it.language == language && it.title == title }
            ?: tracks.firstOrNull { it.language == language }
            ?: byIndex
    }

    init {
        if (engine is MpvPlayer) {
            // 播完停在最后一帧：否则 mpv 会 unload 文件，duration 归零、画面变黑。
            engine.setProperty("keep-open", "yes")
            // 预读预算要在 load 之前设：mpv 打开流时才读 demuxer 缓存选项。
            // 预算 = min(「播放缓冲」MB 硬上限, 估算码率 × 「缓存时长」)；
            // 起播后 MpvPlayer 还会按 file-size / duration 的真实码率精化一次。
            engine.setCacheBudget(bufferSizeMb, cacheMinutes, estimatedBitRateBps)
            // 屏幕峰值：判断 HDR10 直出靠不靠谱（手机屏 500–1000 nit，母版按
            // 1000–4000 nit 制作，直出会暗部死黑）。
            //
            // 只能走 DisplayManager：`context.display` 在非 visual Context 上
            // 不是返回 null 而是抛 UnsupportedOperationException（真机实测
            // 播放页直接闪退回首页）。这里的 context 可能是 applicationContext，
            // 所以连读都不读它。
            val displayManager = context.getSystemService(Context.DISPLAY_SERVICE)
                as? android.hardware.display.DisplayManager
            val display = runCatching {
                displayManager?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
            }.getOrNull()
            engine.displayHdrPeakNits = display?.hdrCapabilities
                ?.desiredMaxLuminance?.toFloat() ?: -1f
            // 手机默认 SDR 前置：峰值不够（或未知）就在 load 前定下 SDR，首帧
            // 即 tone-map，消掉 HDR10/HLG 的起步直出窗口。判据与属性时序见
            // MpvPlayer.preDecideHdrOutput；电视（峰值够）这里空转。
            engine.preDecideHdrOutput()
            // DV：P5 软解（IPTPQc2 少了 RPU 发绿紫），P7 / P8 硬解，见 MpvPlayer。
            engine.setDolbyVisionProfile(dvProfile)

            if (source.headers.isNotEmpty()) {
                val fields = source.headers.joinToString(",") { "${it.name}: ${it.value}" }
                engine.setProperty("http-header-fields", fields)
            }
            // 代理必须赶在 load 之前设：mpv 打开流时才读 http-proxy。
            // 只写 127.0.0.1:7890 也认，补成 http://；空串就是直连（新会话默认如此）。
            val address = proxy.trim()
            if (address.isNotEmpty()) {
                engine.setProperty(
                    "http-proxy",
                    if (address.contains("://")) address else "http://$address",
                )
            }
            // 源关闭了「允许自签名证书」：打开 mpv 的校验，并给内置 Mozilla CA。
            // 默认不走到这里，native 的 tls-verify=no 保持原行为（自签名可播）。
            if (!allowSelfSigned) {
                val ca = runCatching {
                    com.dvplayer.core.net.SystemCa.ensure(context).absolutePath
                }.onFailure {
                    Log.w(TAG, "内置 CA 包不可用，这次退回不校验（mbedTLS 没有系统 CA 路径）", it)
                }.getOrNull()
                // 没有 CA 包时不能只开 verify：Android 上 mbedTLS 读不到系统 CA，
                // 开了就是所有 https 都失败，宁可退回原来的「不校验」并留日志。
                if (ca != null) engine.setTlsVerification(true, ca)
            }
        }
        // ExoPlayer 必须拿到 View 才能把解码帧送进 Surface；mpv 用 attach(surface)。
        (engine as? Media3Player)?.onVideoSize = { w, h ->
            if (w > 0 && h > 0) _videoAspect.value = w.toFloat() / h
        }
        engine.setListener(::onEvent)
        engine.load(source.url)
        audioControl.start()
        engine.play()
        // 上次开着弹幕就自动加载（有剧名时有意义；短视频规则只在自动加载时生效）。
        if (isDanmakuVisible && danmakuSupported) loadDanmaku(manual = false)
    }

    fun attach(surface: Surface, width: Int, height: Int) {
        engine.attach(surface, width, height)
    }

    /** Media3 专用：把 SurfaceView 交给 ExoPlayer（mpv 走 [attach]）。 */
    fun attachView(view: SurfaceView) {
        (engine as? Media3Player)?.attachView(view)
    }

    fun detach() = engine.detach()

    /**
     * 画面比例：交给内核真正裁切 / 拉伸 / 强制比例。
     *
     * 播放页的视频区是整屏，内核按内容比例居中，至少有一边贴满；
     * 只改 Compose 容器尺寸不够 —— 那样超宽屏会多留一圈边框。
     *
     * 这里留一份当前值：`video-aspect-override` 是逐文件属性，换集 / 重试后
     * mpv 会重置，拿到新的轨道列表时按这个值重套一次。
     */
    fun setAspect(aspect: PlayerAspect) {
        this.aspect = aspect
        applyAspect()
    }

    private fun applyAspect() {
        engine.setAspect(aspect.keepAspect, aspect.panscan, aspect.aspectOverride)
    }

    fun seekTo(positionMs: Long) {
        if (closed) return
        // keep-open 播完后再 seek 回来，mpv 会重新进入播放；但要显式取消暂停，
        // 否则停在第一帧不动（eof 时 pause 可能已被内核置位）。
        val wasEnded = _state.value.ended
        pendingSeekMs = 0
        val target = progress.seekTo(positionMs)
        _state.value = _state.value.copy(positionMs = target.positionMs, ended = false)
        engine.seekTo(target.positionMs)
        if (wasEnded) engine.play()
    }

    fun togglePause() {
        engine.togglePause()
        // 让焦点逻辑知道这次是用户自己的意图，别被后续焦点事件反着改。
        audioControl.setWantsPlay(engine.state().paused.not())
    }

    fun play() {
        engine.play()
        audioControl.setWantsPlay(true)
    }

    fun pause() {
        engine.pause()
        audioControl.setWantsPlay(false)
    }

    /**
     * 失败后重试：清掉错误，重新打开同一个地址，并从上次的位置续上。
     *
     * mpv 在打开失败后已经退回 idle，直接再 loadfile 即可；Media3 重新
     * prepare 会重建轨道，所以 [appliedPreferredTracks] 也要复位，让详情页
     * 选的音轨 / 字幕重新套一遍。
     */
    fun retry() {
        if (closed || _error.value == null) return
        _error.value = null
        appliedPreferredTracks = false
        pendingSeekMs = progress.snapshot().positionMs
        _state.value = _state.value.copy(paused = false, ended = false)
        engine.load(source.url)
        engine.play()
        // 重开后内核的轨道被清空，弹幕要重挂（用内存里的弹幕，不重新联网）。
        if (isDanmakuVisible && danmakuSupported) loadDanmaku(manual = true)
    }

    fun setSpeed(speed: Float) = engine.setSpeed(speed)

    fun selectTrack(kind: TrackKind, id: String) = engine.selectTrack(kind, id)

    // —— 弹幕 ——

    /**
     * 开关本集弹幕：只影响这一次播放，不写设置。关闭时清掉画面上的弹幕
     * （内存里的弹幕保留，重新打开本集开关直接重排，不再联网）。
     */
    fun setDanmakuEnabled(enabled: Boolean) {
        if (_danmakuItemEnabled.value == enabled) return
        _danmakuItemEnabled.value = enabled
        if (!enabled) {
            danmakuJob?.cancel()
            _danmakuPlan.value = null
        } else if (_danmakuSettings.value.enabled) {
            loadDanmaku(manual = true)
        }
    }

    /**
     * 写回弹幕设置：改显示项只重排；换源 / 换简繁会清掉旧弹幕重新联网。
     * 持久化由 [DanmakuPrefs] 负责；设置页改了总开关会经 [danmakuPrefsObserver] 进来。
     */
    fun updateDanmakuSettings(value: com.dvplayer.core.DanmakuSettings) {
        val old = _danmakuSettings.value
        val next = value.normalized()
        if (next == old) return
        _danmakuSettings.value = next
        danmakuPrefs.update(next)
        applyDanmakuSettingsChange(old, next)
    }

    /** 设置页写入了新设置（总开关 / 源 / 显示项）：同步到正在播放的会话。 */
    private fun applyDanmakuPrefs(value: com.dvplayer.core.DanmakuSettings) {
        val old = _danmakuSettings.value
        val next = value.normalized()
        if (next == old) return
        _danmakuSettings.value = next
        applyDanmakuSettingsChange(old, next)
    }

    private fun applyDanmakuSettingsChange(
        old: com.dvplayer.core.DanmakuSettings,
        next: com.dvplayer.core.DanmakuSettings,
    ) {
        if (next.enabled != old.enabled) {
            if (next.enabled) {
                if (_danmakuItemEnabled.value) loadDanmaku(manual = true)
            } else {
                danmakuJob?.cancel()
                danmakuSearchJob?.cancel()
                _danmakuSearching.value = false
                _danmakuSearchResults.value = emptyList()
                _danmakuPlan.value = null
                _danmakuStatus.value = null
            }
            return
        }
        // 换源 / 换简繁：已经拿到的弹幕是按旧参数取的，作废重取。
        // 本集开关关着时也要清缓存，否则重新打开会拿旧源的弹幕重排。
        if (next.activeSourceUrl != old.activeSourceUrl || next.convert != old.convert) {
            clearDanmaku()
            if (isDanmakuVisible) loadDanmaku(manual = true)
            return
        }
        if (!isDanmakuVisible) {
            _danmakuPlan.value = null
            return
        }
        regeneratePlan()
    }

    /**
     * 拉弹幕：已有内存里的弹幕（改设置 / 换集）就直接重排，不再联网。
     *
     * [manual] 为 false 时是「打开播放页自动加载」，受「短视频不自动加载」限制；
     * 用户手动开开关 / 搜索 / 导入不受影响。
     */
    private fun loadDanmaku(manual: Boolean) {
        val settings = _danmakuSettings.value
        if (!isDanmakuVisible) return
        val seconds = maxOf(knownDurationMs, _state.value.durationMs) / 1000.0
        if (!manual && settings.skipsShortVideo(seconds)) {
            _danmakuStatus.value = "视频不足 10 分钟，未自动加载弹幕"
            return
        }
        val title = danmakuTitle ?: return
        if (danmakuComments.isNotEmpty() && (danmakuImported || danmakuEpisodeId != null)) {
            regeneratePlan()
            return
        }
        val access = DanmakuAccessPolicy.resolve(
            settings,
            DanmakuCredential.appId,
            DanmakuCredential.appSecret,
        )
        if (access is DanmakuAccess.SkipMissingBuiltInCredential) {
            _danmakuStatus.value = "此版本未内置弹幕凭据"
            return
        }
        access as DanmakuAccess.Send
        danmakuJob?.cancel()
        val generation = danmakuGeneration
        _danmakuStatus.value = "加载弹幕…"
        Log.i(TAG, "弹幕加载：$title 第 ${danmakuEpisode ?: "电影"} 集")
        danmakuJob = danmakuScope.launch {
            try {
                val result = DanmakuService(settings.activeSourceUrl).fetch(
                    title = title,
                    episode = danmakuEpisode,
                    year = danmakuYear,
                    settings = settings,
                    appId = access.appId,
                    appSecret = access.appSecret,
                )
                // cancel() 拦不住阻塞中的 OkHttp；用 generation 兜住过期回包。
                if (generation != danmakuGeneration || !isDanmakuVisible) return@launch
                danmakuEpisodeId = result.episodeId
                danmakuComments = result.comments
                danmakuImported = false
                Log.i(TAG, "弹幕已获取 ${result.comments.size} 条 episodeId=${result.episodeId}")
                regeneratePlan()
                _danmakuStatus.value = "弹幕 ${result.comments.size}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "弹幕失败：${e.message}")
                if (generation == danmakuGeneration) {
                    _danmakuStatus.value = e.message ?: "弹幕加载失败"
                }
            }
        }
    }

    /** 手动搜索：结果列在播放页面板里，选中后走 [loadDanmakuResult]。 */
    fun searchDanmaku(title: String, episode: Int?, year: Int?) {
        val settings = _danmakuSettings.value
        if (!settings.enabled) return
        val access = DanmakuAccessPolicy.resolve(
            settings,
            DanmakuCredential.appId,
            DanmakuCredential.appSecret,
        )
        if (access is DanmakuAccess.SkipMissingBuiltInCredential) {
            _danmakuSearchError.value = "此版本未内置弹幕凭据"
            return
        }
        access as DanmakuAccess.Send
        danmakuSearchJob?.cancel()
        _danmakuSearching.value = true
        _danmakuSearchError.value = null
        _danmakuSearchResults.value = emptyList()
        danmakuSearchJob = danmakuScope.launch {
            try {
                val results = DanmakuService(settings.activeSourceUrl).search(
                    title = title,
                    episode = episode,
                    year = year,
                    settings = settings,
                    appId = access.appId,
                    appSecret = access.appSecret,
                )
                _danmakuSearchResults.value = results
                if (results.isEmpty()) _danmakuSearchError.value = "没有搜到结果"
                recordHistory(title, episode, year)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "弹幕搜索失败：${e.message}")
                _danmakuSearchError.value = e.message ?: "搜索失败"
            } finally {
                _danmakuSearching.value = false
            }
        }
    }

    /** 选中一条搜索结果：取这一集的弹幕，替换当前弹幕。 */
    fun loadDanmakuResult(result: DanmakuSearchResult) {
        val settings = _danmakuSettings.value
        if (!settings.enabled) return
        val access = DanmakuAccessPolicy.resolve(
            settings,
            DanmakuCredential.appId,
            DanmakuCredential.appSecret,
        )
        if (access is DanmakuAccess.SkipMissingBuiltInCredential) {
            _danmakuStatus.value = "此版本未内置弹幕凭据"
            return
        }
        access as DanmakuAccess.Send
        _danmakuItemEnabled.value = true
        danmakuJob?.cancel()
        danmakuGeneration += 1
        val generation = danmakuGeneration
        danmakuJob = danmakuScope.launch {
            try {
                _danmakuStatus.value = "加载弹幕…"
                val comments = DanmakuService(settings.activeSourceUrl).comments(
                    episodeId = result.episodeId,
                    settings = settings,
                    appId = access.appId,
                    appSecret = access.appSecret,
                )
                if (generation != danmakuGeneration) return@launch
                danmakuEpisodeId = result.episodeId
                danmakuComments = comments
                danmakuImported = false
                regeneratePlan()
                _danmakuStatus.value = "弹幕 ${comments.size}"
                recordHistory(result.animeTitle, null, result.year, result.episodeId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "弹幕加载失败：${e.message}")
                if (generation == danmakuGeneration) {
                    _danmakuStatus.value = e.message ?: "弹幕加载失败"
                }
            }
        }
    }

    /** 导入本地 xml / json / ass：只影响本次播放，不写设置、不联网。 */
    fun importDanmaku(fileName: String, bytes: ByteArray) {
        // 总开关关闭时播放器没有弹幕入口；兜底不让导入把总开关打开。
        if (!_danmakuSettings.value.enabled) return
        _danmakuItemEnabled.value = true
        danmakuJob?.cancel()
        danmakuGeneration += 1
        val generation = danmakuGeneration
        danmakuJob = danmakuScope.launch {
            try {
                val comments = DanmakuImport.parse(fileName, bytes)
                if (generation != danmakuGeneration) return@launch
                danmakuComments = comments
                danmakuEpisodeId = null
                danmakuImported = true
                regeneratePlan()
                _danmakuStatus.value = "导入 ${comments.size} 条"
                Log.i(TAG, "弹幕导入 ${fileName.substringAfterLast('.')} ${comments.size} 条")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "弹幕导入失败：${e.message}")
                if (generation == danmakuGeneration) {
                    _danmakuStatus.value = e.message ?: "导入失败"
                }
            }
        }
    }

    private fun recordHistory(title: String, episode: Int?, year: Int?, episodeId: Int? = null) {
        val settings = _danmakuSettings.value
        if (!settings.saveHistory) return
        updateDanmakuSettings(
            settings.addingHistory(
                com.dvplayer.core.DanmakuHistoryEntry(title, episode, year, episodeId),
            ),
        )
    }

    /** 按当前设置重排；纯计算，不联网、不碰内核。 */
    private fun regeneratePlan() {
        val settings = _danmakuSettings.value
        if (!isDanmakuVisible || danmakuComments.isEmpty()) {
            _danmakuPlan.value = null
            return
        }
        _danmakuPlan.value = DanmakuAss.plan(danmakuComments, settings)
    }

    private fun clearDanmaku() {
        danmakuGeneration += 1
        danmakuJob?.cancel()
        danmakuComments = emptyList()
        danmakuEpisodeId = null
        danmakuImported = false
        _danmakuPlan.value = null
    }

    /** 写回本地续播位置（退出、进后台时调用）。 */
    fun save() {
        if (closed) return
        val (position, duration) = progress.snapshot()
        if (duration > 0) memory.save(source.url, position, duration)
    }

    override fun close() {
        // No engine property reads: a stalled mpv poll cannot block progress capture.
        val (position, duration) = progress.closeSnapshot() ?: return
        engine.setListener(null)
        if (duration > 0) memory.save(source.url, position, duration)
        reportStopped(position, duration)
        danmakuPrefsObserver()
        reportScope.cancel()
        danmakuScope.cancel()
        audioControl.release()
        engine.close()
    }

    /**
     * 上报播放进度。桌面端每 10 秒一次，暂停时位置不动就不重复报。
     *
     * 服务端 `records()` / `play_source()` 的 `ts` 靠这个更新：本地记录按
     * 完整 URL 存，换线路 / 换设备后对不上，续播点只能从服务端拿。
     */
    private fun reportProgress(positionMs: Long, durationMs: Long) {
        // 位置为 0 / 时长未知时不报：起播那一瞬间内核还没 seek 到续播点，
        // 这时上报会把服务端刚读出来的续播点清成 0。
        if (positionMs <= 0 || durationMs <= 0) return
        // 续播 seek 还没落地（`pendingSeekMs` 非 0）也不报，理由同上。
        if (pendingSeekMs > 0) return
        // 单调时钟：墙钟被 NTP / 手动改时间时不会把节流算错。
        val now = SystemClock.elapsedRealtime()
        if (now - lastReportAtMs < REPORT_EVERY_MS) return
        if (lastReportedMs >= 0 && kotlin.math.abs(positionMs - lastReportedMs) < 1_000) return
        lastReportAtMs = now
        lastReportedMs = positionMs
        val itemId = source.itemId
        val position = positionMs / 1000
        val duration = durationMs / 1000
        Log.i(TAG, "上报进度 $itemId pos=$position dur=$duration")
        reportScope.launch {
            runCatchingNoCancellation { DvRepoHolder.repo?.reportProgress(itemId, position, duration) }
        }
    }

    /**
     * 退出播放时的最后一次上报。
     *
     * 用独立 scope：close 会取消 [reportScope]，这次上报不能跟着丢。退出播放
     * 只是回到列表，进程还在，异步发完即可（不像桌面退出 App 要同步等）。
     */
    private fun reportStopped(positionMs: Long, durationMs: Long) {
        if (positionMs < 0 || durationMs <= 0) return
        val itemId = source.itemId
        val position = positionMs / 1000
        val duration = durationMs / 1000
        Log.i(TAG, "上报停止 $itemId pos=$position dur=$duration")
        stopReportJob = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatchingNoCancellation { DvRepoHolder.repo?.reportStopped(itemId, position, duration) }
        }
    }

    private fun onEvent(event: PlayerEvent) {
        if (closed) return
        when (event) {
            is PlayerEvent.State -> {
                val s = event.state
                val revision = progress.seekRevision()
                var observed = progress.observe(s.positionMs, s.durationMs, revision)
                if (pendingSeekMs > 0 && s.durationMs > 0) {
                    // 片尾 5 秒内当已看完：从头播。服务端 ts 可能停在片尾
                    // （上一轮播到结尾），不这么兜会直接落在最后一帧。
                    val target = if (pendingSeekMs >= s.durationMs - 5_000) 0L else pendingSeekMs
                    observed = progress.seekTo(target)
                    engine.seekTo(target)
                    // 上报的起点跟着实际 seek 走：否则「起播即 0」会把服务端
                    // 刚读出来的续播点覆盖掉。这一次事件里的位置还是 seek 前的
                    // （可能是 0~999ms），节流时钟也从这里起算，对齐桌面版
                    // 「从 load 开始计 10 秒」，10 秒后位置才是真的。
                    lastReportedMs = target
                    lastReportAtMs = SystemClock.elapsedRealtime()
                    pendingSeekMs = 0
                }
                val (position, duration) = observed
                _state.value = _state.value.copy(
                    positionMs = position,
                    durationMs = duration,
                    paused = s.paused,
                    speed = s.speed,
                    ended = s.ended,
                    bufferedMs = maxOf(s.bufferedMs, position),
                    bufferSpeedBps = s.cacheSpeedBps,
                )

                // 每 10 秒回写一次服务端进度（暂停时位置不动，不重复报）。
                reportProgress(position, duration)

                // 解码方式一般不中途变：还没报过就问一次，拿到就写进状态（规格行 HW/SW）。
                if (_state.value.hardwareDecode == null) {
                    engine.hardwareDecode()?.let { hw ->
                        _state.value = _state.value.copy(hardwareDecode = hw)
                    }
                }

                // mpv 不像 Media3 那样主动报视频尺寸：解出画面后补一次，播放页用它选方向。
                if (_videoAspect.value == null) {
                    engine.videoSize()?.let { (w, h) ->
                        if (w > 0 && h > 0) _videoAspect.value = w.toFloat() / h
                    }
                }
            }

            is PlayerEvent.Tracks -> {
                val video = event.tracks.firstOrNull { it.kind == TrackKind.VIDEO }

                // 音轨 / 字幕：先按轨序用服务器表补上内核缺的语言 / 标题，再谈选哪条。
                //
                // 原盘 remux 的 mpv 轨只有容器标题（`DTS`、`HDMV PGS_SUBTITLE`），
                // `lang` 是空的，光看内核轨分不出英语 / 西班牙语 / 法语。桌面端
                // `refreshSubtitleLabels` 做的就是「按轨序、只补缺的」，这里照搬，
                // 音轨和字幕都要补（以前只补了字幕，音轨就全显示成「音轨 1」）。
                val serverAudios = serverInfo?.audios.orEmpty()
                val audios: List<TrackInfo> = event.tracks
                    .filter { it.kind == TrackKind.AUDIO }
                    .mapIndexed { index, track ->
                        val server = serverAudios.getOrNull(index)
                        track.withServerLabels(server?.language, null)
                    }
                val serverSubs = serverInfo?.subtitles.orEmpty()
                val subtitles: List<TrackInfo> = event.tracks
                    .filter { it.kind == TrackKind.SUB }
                    .mapIndexed { index, track ->
                        val server = serverSubs.getOrNull(index)
                        track.withServerLabels(server?.language, server?.title)
                    }

                // 详情页里选的音轨 / 字幕：拿到轨道后自动套上，只做一次。
                // 按存的身份找（下标有效且语言 / 标题对得上就用下标；布局变了
                // 就按语言 / 标题重找），和桌面版 matchedAudioTrack /
                // matchedSubtitleTrack 同口径，不再把旧下标硬套到别的轨上。
                if (!appliedPreferredTracks && (audios.isNotEmpty() || subtitles.isNotEmpty())) {
                    appliedPreferredTracks = true
                    val audio = matchedTrack(audios, preferredAudioIdentity)
                    val preferredSubtitleIndex = preferredSubtitleIdentity?.index ?: -1
                    // -2 = 详情页里选了「关闭字幕」，起播就明确关掉（MPV 的 sid=no）。
                    val subtitlesOff = preferredSubtitleIndex == TrackPrefs.SUBTITLE_OFF
                    val autoSubtitle = if (preferredSubtitleIndex == -1) {
                        resolveAutoSubtitle(subtitles)
                    } else {
                        null
                    }
                    val subtitle = matchedTrack(subtitles, preferredSubtitleIdentity)
                        ?: autoSubtitle
                    if (audio != null || subtitle != null || subtitlesOff) {
                        // 引擎的选轨要落在主线程（Media3 的 TrackSelectionOverride 就是）。
                        Handler(Looper.getMainLooper()).post {
                            if (closed) return@post
                            audio?.let {
                                Log.i(TAG, "应用音轨偏好：${it.title} (${it.id})")
                                engine.selectTrack(TrackKind.AUDIO, it.id)
                            }
                            if (subtitlesOff) {
                                Log.i(TAG, "应用字幕偏好：关闭字幕")
                                engine.selectTrack(TrackKind.SUB, "no")
                            } else {
                                subtitle?.let {
                                    Log.i(TAG, "应用字幕偏好：${it.title} (${it.id})")
                                    engine.selectTrack(TrackKind.SUB, it.id)
                                }
                            }
                        }
                    } else {
                        Log.i(
                            TAG,
                            "没有可应用的轨道偏好（音轨 ${preferredAudioIdentity?.index}，" +
                                "字幕 $preferredSubtitleIndex）",
                        )
                    }
                }

                // 字幕标签：「语言 · 标题」，重名的补序号（`中文 1` / `中文 2`）。
                val subLabels = TrackLabels.subtitleLabels(
                    subtitles.map { it.language to it.title },
                )
                _state.value = _state.value.copy(
                    audios = audios.mapIndexed { index, track ->
                        track.toUi(
                            fallback = "音轨 ${track.id}",
                            kind = TrackKind.AUDIO,
                            serverAudio = serverAudios.getOrNull(index),
                        )
                    },
                    subtitles = subtitles.mapIndexed { index, track ->
                        track.toUi(
                            fallback = "字幕 ${index + 1}",
                            kind = TrackKind.SUB,
                            label = subLabels.getOrNull(index),
                            serverSubtitle = serverSubs.getOrNull(index),
                        )
                    },
                    videoCodec = video?.codec ?: _state.value.videoCodec,
                )
                // 新文件已打开（起播 / 换集 / 重试都会重新报一次轨道）。
                // `video-aspect-override` 是逐文件属性，mpv 打开新文件时会重置，
                // 这里把用户选的比例重套一次，避免画面回到默认而菜单还显示旧值。
                applyAspect()
            }

            is PlayerEvent.Error -> {
                val reason = describePlaybackError(event.message)
                Log.w(TAG, "播放失败：$reason")
                // 只留第一条：重试过程中内核可能连报好几条。
                if (_error.value == null) {
                    _error.value = reason
                    _state.value = _state.value.copy(paused = true)
                }
            }
            is PlayerEvent.Log -> Unit
        }
    }

    /**
     * 用服务器的轨道表补内核缺的语言 / 标题（按轨序，只补缺的）。
     *
     * 原盘 remux 的 mpv 轨只有容器标题（`DTS`、`HDMV PGS_SUBTITLE`），`lang`
     * 是空的，光看内核轨分不出英语 / 西班牙语 / 法语。桌面端
     * `refreshSubtitleLabels` 做的就是这件事，音轨和字幕同一套规则。
     *
     * [server] 为 null（服务器没这条轨 / 表比内核短）时原样返回。
     */
    private fun TrackInfo.withServerLabels(
        serverLanguage: String?,
        serverTitle: String?,
    ): TrackInfo {
        if (serverLanguage == null && serverTitle == null) return this
        return copy(
            language = if (TrackLabels.languageName(language) == null) {
                serverLanguage
            } else {
                language
            },
            // 内核常把编码当标题（`DTS`、`HDMV PGS_SUBTITLE`），那不是真标题。
            title = if (TrackLabels.isCodecLabel(title)) {
                serverTitle ?: title
            } else {
                title
            },
        )
    }

    /**
     * 没手动选过时自动挑一条字幕。
     *
     * 照桌面端 `PlayerSession.applyTrackPrefsIfNeeded` 的顺序：
     * 1. mpv 轨上有语言 / 标题时，直接按轨判断（简体 → 繁体 → 中文 → 服务器默认）；
     * 2. 原盘 remux 的轨只有 `HDMV PGS_SUBTITLE`、`lang` 为空，按轨根本认不出中文，
     *    这时借服务器的字幕表（和详情页同一套规则）算出下标，再取同一轨的 id。
     */
    private fun resolveAutoSubtitle(subtitles: List<TrackInfo>): TrackInfo? {
        if (subtitles.isEmpty()) return null

        val hasLanguage = subtitles.any {
            !it.language.isNullOrBlank() || !it.title.isNullOrBlank()
        }
        if (hasLanguage) {
            var simplified: TrackInfo? = null
            var traditional: TrackInfo? = null
            var chinese: TrackInfo? = null
            for (track in subtitles) {
                if (chinese == null && isChinese(track.language, track.title)) chinese = track
                if (simplified == null && isSimplified(track)) simplified = track
                if (traditional == null &&
                    TrackLabels.isTraditional(track.language, track.title)
                ) {
                    traditional = track
                }
            }
            val chosen = simplified ?: traditional ?: chinese
            if (chosen != null) return chosen
        }

        // 轨上认不出语言：借服务器字幕表。轨序和服务器表一致（都是容器里的顺序）。
        val server = serverInfo?.subtitles.orEmpty()
        if (server.isNotEmpty()) {
            val index = TrackLabels.resolveSubtitle(
                saved = preferredSubtitleIdentity?.index ?: -1,
                subtitles = server,
            )
            return subtitles.getOrNull(index)
        }

        return subtitles.firstOrNull { isChinese(it.language, it.title) }
    }

    /**
     * 内核的错误翻成用户能看懂的一句话。
     *
     * mpv 侧已经是中文 / FFmpeg 原文（如 "Failed to recognize file format."）；
     * Media3 侧是 `ERROR_CODE_*`，直接显示没意义，按大类翻译。
     */
    private fun describePlaybackError(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) return "内核没有给出原因"
        // mpv / FFmpeg 的原文（英文）也翻一下；认不出来的保留原文，
        // 至少比一句「播放失败」能查。
        when {
            text.contains("recognize file format", ignoreCase = true) ->
                return "无法识别文件格式，文件可能损坏或不是视频"
            text.equals("loading failed", ignoreCase = true) ->
                return "打不开这个文件或播放地址"
            text.contains("Failed to open", ignoreCase = true) ->
                return "打不开这个文件或播放地址：$text"
            text.contains("HTTP error", ignoreCase = true) ->
                return "服务器拒绝了播放请求：$text"
        }
        if (!text.startsWith("ERROR_CODE_")) return text
        return when {
            text.contains("FILE_NOT_FOUND") || text.contains("IO_FILE") ->
                "文件不存在或已被移动"
            text.contains("BAD_HTTP_STATUS") ->
                "服务器返回错误（HTTP 状态异常），检查源地址或登录状态"
            text.contains("NETWORK_CONNECTION") || text.contains("NETWORK") ->
                "网络断开，检查网络或源的代理设置"
            text.contains("PARSING_CONTAINER") || text.contains("PARSING_MANIFEST") ->
                "无法识别文件格式，容器或编码不受支持"
            text.contains("DECODING") -> "解码失败，这个片的编码可能不支持"
            text.contains("DRM") -> "受 DRM 保护，无法播放"
            else -> text
        }
    }

    /**
     * 内核轨道 → 界面轨道。
     *
     * 字幕名走 `语言 · 标题`（`中文 · 简体`），音轨走 [TrackLabels.audioName]，
     * 和桌面版一致。以前一律 `语言名 ?: 标题`，奥德赛那 4 条 `chi` + `HDMV
     * PGS_SUBTITLE` 就全显示成「中文」，根本分不出哪条是哪条。
     *
     * [label] 只在字幕里用：同名的按序号补 `中文 1` / `中文 2`。
     *
     * 第二行说明（item 224/251）：内核轨只有 codec / external，服务器轨道表里还有
     * profile / 声道 / 布局 / 格式 / 图形等字段，按轨序补上（与
     * [withServerLabels] 补语言同一套对齐规则）：
     * - 音轨：编码 · profile · 声道 · 声道布局 · 外挂，组装与工厂路径共用
     *   [TrackLabels.audioDetail]；编码来源服务器表优先、内核轨兜底（item 251，
     *   对齐桌面端服务器表口径），起播前后同一条音轨的 detail 才一致；
     * - 字幕：格式 / 编码 · 图形 · 外挂，编码来源本就服务器表优先（不动）。
     * 轨名里已经有语言 / 标题，detail 不再重复语言。一个字段都没有时为空串，
     * 面板据此不画第二行（不留空行）。
     */
    private fun TrackInfo.toUi(
        fallback: String,
        kind: TrackKind,
        label: String? = null,
        serverAudio: com.dvplayer.core.AudioInfo? = null,
        serverSubtitle: com.dvplayer.core.SubtitleInfo? = null,
    ): PlayerTrack {
        val name = label
            ?: if (kind == TrackKind.SUB) {
                TrackLabels.subtitleLabel(language, title)
            } else {
                TrackLabels.audioName(language, title, codec)
            }
        val detail = if (kind == TrackKind.SUB) {
            listOfNotNull(
                // 服务器的格式 / 编码是规整过的（`PGS`）；本地源没有服务器表，
                // 退回内核的 ffmpeg 编码名（`subrip`）。
                serverSubtitle?.format?.ifBlank { null }
                    ?: serverSubtitle?.codec?.ifBlank { null }
                    ?: codec?.ifBlank { null },
                if (serverSubtitle?.isBitmap == true) "图形" else null,
                if (external || serverSubtitle?.isExternal == true) "外挂" else null,
            ).distinct().joinToString(" · ")
        } else {
            TrackLabels.audioDetail(
                serverCodec = serverAudio?.codec,
                kernelCodec = codec,
                profile = serverAudio?.profile,
                channels = serverAudio?.channels,
                layout = serverAudio?.layout,
                external = external || serverAudio?.isExternal == true,
            )
        }
        return PlayerTrack(
            title = name.ifBlank { fallback },
            detail = detail,
            selected = selected,
            id = id,
        )
    }
}
