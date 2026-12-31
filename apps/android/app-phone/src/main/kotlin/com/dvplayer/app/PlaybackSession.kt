package com.dvplayer.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.SurfaceView
import androidx.media3.common.text.CueGroup
import com.dvplayer.core.DvUserAgent
import com.dvplayer.core.HttpHeader
import com.dvplayer.core.PlaySource
import com.dvplayer.core.SubtitleStyle
import com.dvplayer.player.CacheBudget
import com.dvplayer.player.DisplayHdrProbe
import com.dvplayer.player.DecodeIndicator
import com.dvplayer.player.EngineId
import com.dvplayer.player.PlaybackMemory
import com.dvplayer.player.PlayerEngine
import com.dvplayer.player.PlayerEvent
import com.dvplayer.player.TrackInfo
import com.dvplayer.player.TrackKind
import com.dvplayer.player.UserSeekGate
import com.dvplayer.player.mpvListValue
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
import com.dvplayer.ui.phone.danmaku.DanmakuMatchStatus
import com.dvplayer.ui.phone.danmaku.DanmakuPrefs
import com.dvplayer.ui.phone.danmaku.DanmakuSearchResult
import com.dvplayer.ui.phone.danmaku.DanmakuService
import com.dvplayer.ui.phone.player.PlayerAspect
import com.dvplayer.ui.phone.player.PlayerChapter
import com.dvplayer.ui.phone.player.PlayerPlaybackState
import com.dvplayer.ui.phone.player.PlayerTrack
import com.dvplayer.ui.phone.player.PlayerVideoProbe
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
import com.dvplayer.data.shouldReportPlayback

/**
 * 播放页和内核之间的一层薄壳。
 *
 * 只做三件事：创建内核、把 [PlayerEngine] 的事件翻成界面状态、
 * 退出时把进度写回 [PlaybackMemory]。UI 不直接碰 `:player`。
 */
class PlaybackSession(
    context: Context,
    private var source: PlaySource,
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
    /** 播放源当前集的标题（综艺的日期 / 期号 / 上/下标记）：弹幕按集对齐用。 */
    private val danmakuEpisodeTitle: String? = null,
    /** 播放源的集数：索引兜底仅在与弹弹play 分集数一致时启用（护栏）。 */
    private val danmakuEpisodeCount: Int? = null,
    /** 播放地址里已知的时长（毫秒）：判断「短视频不自动加载」。 */
    private val mediaDurationMs: Long = 0,
    /**
     * 通知栏 / 锁屏标题：与播放页顶栏同源（[com.dvplayer.ui.phone.player.PlayerUiModelFactory]
     * 规整后的结果），不再是可能为空的裸 source.title。
     */
    val notificationTitle: String = source.title,
    /**
     * 重新解析播放地址。null = 不需要刷新（本地文件 / 直播）。
     *
     * 自定义源的地址带短命令牌：open() 时那一条在原样复用几分钟后必然
     * 403/过期，重试必须换新地址。
     */
    private val refreshSource: (suspend () -> PlaySource?)? = null,
    /**
     * Trakt 观看记录上报的条目元数据；null = 不上报（直播 / 本地文件 /
     * 演示入口）。总开关与登录态由协调器内部判断（见 [TraktScrobbler]）。
     */
    private val traktInfo: com.dvplayer.data.trakt.TraktScrobbleInfo? = null,
) : AutoCloseable {

    private companion object {
        const val TAG = "DvTracks"

        /** 进度上报间隔，和桌面端 `PlayerSession.reportEvery` 一致。 */
        const val REPORT_EVERY_MS = 10_000L

        /** 探测值收集窗口（毫秒）：内核各项报出时机不同，起播后这个窗口内补读。 */
        const val PROBE_WINDOW_MS = 15_000L
    }

    private val appContext = context.applicationContext
    private val userAgent = DvUserAgent.of(appContext)
    private val memory = PlaybackMemory(appContext)
    private val subtitleStylePrefs = SubtitleStylePrefs(appContext)

    /** 进度上报的后台 scope；[close] 时取消。 */
    private val reportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Trakt 观看记录协调器（设置带元数据时才有）：状态事件驱动，
     * 退出时 [close] 里报 stop。自带 scope，不随 [reportScope] 取消——
     * stop 那次上报要发得出去（与 [stopReportJob] 同一考虑）。
     */
    private val scrobbler = traktInfo?.let {
        com.dvplayer.data.trakt.TraktScrobbler(
            com.dvplayer.data.trakt.TraktClient.shared(appContext),
            it,
        )
    }

    /** 刷新播放地址用主线程 scope；[close] 时取消。 */
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 正在进行的换址请求；新的一次 reload 开始时先取消旧的，防并发乱序覆盖 source。 */
    private var refreshJob: kotlinx.coroutines.Job? = null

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

    /** 起播时刻：探测值收集窗口（[PROBE_WINDOW_MS]）从它起算。 */
    private val startedAtMs = SystemClock.elapsedRealtime()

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
            buffering = true,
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

    /**
     * 视频显示比例（含 PAR / 旋转，内核报出；来源门控见 [VideoAspectGate]）：
     * 播放页用它选方向、定 PiP 窗口形状，Media3 直出时壳层还按它给 SurfaceView
     * 定尺寸。兜底宽高只是内核还没给显示参数时的来源；mpv 的兜底也是旋转后
     * 的输出尺寸，与显示比例同口径。
     */
    private val _videoAspect = MutableStateFlow<Float?>(null)
    val videoAspect: StateFlow<Float?> = _videoAspect

    /**
     * 当前文件的章节快照（mpv `chapter-list` / Media3 本地 MP4 `chpl`）。
     * 空 = 无章节，进度条不画刻度。章节不可变：文件加载后拉一次就不再变。
     */
    private val _chapters = MutableStateFlow<List<PlayerChapter>>(emptyList())
    val chapters: StateFlow<List<PlayerChapter>> = _chapters

    /** 章节拉过了没有：duration 首次报出时拉一次（章节不可变，不重复读）。 */
    @Volatile private var chaptersLoaded = false

    /** load 的时刻（elapsedRealtime）：解码指示日志的耗时基准。0 = 还没 load。 */
    @Volatile private var loadAtMs = 0L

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

    /**
     * 内核时长未知期间挂起的用户 seek 目标（见 [UserSeekGate]）：进度条总时长
     * 按「内核 → 服务端」兜底，UI 拦不住「服务端有、内核没有」的组合，盲发
     * `seek absolute` 会跳片尾。时长报出的那一刻在 [onEvent] 里落地。
     */
    @Volatile private var pendingUserSeekMs: Long? = null

    /**
     * 用户自己按的暂停（区别于焦点丢失 / 拔耳机这类系统挂起）。
     * [PlaybackHolder] 复用会话重进播放页时按它决定要不要自动续播：
     * 非用户挂起的接着播，用户自己暂停的不动。
     */
    @Volatile
    var userPaused: Boolean = false
        private set

    /**
     * 进后台时是不是「我们替用户暂停的」：是才在回前台自动恢复播放；
     * 用户自己按的暂停不记，回前台保持暂停（判据见 [pauseForBackgroundDue]）。
     */
    @Volatile
    private var pausedByBackground = false

    /**
     * 服务端外挂字幕直链 → 字幕表条目：内核 sub-add 后报的外挂轨
     * （`external-filename` 就是直链）凭它补语言 / 标题、面板行凭它去重。
     */
    private val externalSubTracks: Map<String, com.dvplayer.core.SubtitleTrack> =
        source.subtitleStreams
            .filter { it.isExternal && !it.url.isNullOrBlank() }
            .associateBy { it.url!! }

    /**
     * 刚选中、还没被内核 track-list 报出来的外挂字幕直链：面板合成行凭它显示
     * 选中态；内核报出对应轨后清掉（选中态改由内核轨承担）。
     */
    @Volatile private var pendingExternalSubtitleUrl: String? = null

    /** 详情页的音轨 / 字幕偏好只在第一次拿到轨道列表时应用。 */
    private var appliedPreferredTracks = false

    /** 起播失败后自动换新地址重试过一次没有；用户手动重试时复位。 */
    private var autoRetried = false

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
            // 显示端 HDR 能力三件套：类型 + 峰值亮度 + 类型声明是否已知。
            // 手机之前只采峰值亮度、漏了类型声明，HdrOutputPolicy 会把支持
            // HDR10 的屏误判成不支持（实测 DV P7 因此落进 SDR 兜底路径）。
            // 探测封装在 DisplayHdrProbe 里（内部走 DisplayManager 的
            // DEFAULT_DISPLAY，避开非 visual Context 上读 context.display
            // 抛 UnsupportedOperationException 的问题）。
            val hdr = DisplayHdrProbe.probe(context)
            engine.displayHdrPeakNits = hdr.peakNits
            engine.displayHdrTypes = hdr.types
            engine.displayHdrTypesKnown = hdr.typesKnown
            // 手机默认 SDR 前置：峰值不够（或未知）就在 load 前定下 SDR，首帧
            // 即 tone-map，消掉 HDR10/HLG 的起步直出窗口。判据与属性时序见
            // MpvPlayer.preDecideHdrOutput；电视（峰值够）这里空转。
            engine.preDecideHdrOutput()
            // DV：P5 软解（IPTPQc2 少了 RPU 发绿紫），P7 / P8 硬解，见 MpvPlayer。
            engine.setDolbyVisionProfile(dvProfile)

            applySourceHeaders()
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
        if (engine is Media3Player) {
            // 鉴权头：Media3 走自己 DataSource 的默认头（mpv 走 http-header-fields，
            // 已在上面设过）。Emby 这类源要 X-Emby-Token，缺头源站回 401 起不了播。
            // setHttpHeaders 整体替换默认请求头、与 Basic 凭据互斥，必须一次传全、
            // 且在 load 之前（见 Media3Player.setHttpHeaders）。
            engine.setHttpHeaders(media3AuthHeaders(source.headers))
            // 视频比例不再走 onVideoSize 的原始宽高：会话统一在轮询里读
            // PlaybackState.videoAspect（含 PAR / 旋转，见 [VideoAspectGate]）——
            // 竖屏短剧（90° 旋转元数据）不会被原始 1920×1080 先误判成横屏、
            // 再等显示比例纠正。onVideoSize 回调本身保留（TV 拿它做出帧信号）。
        }
        engine.setListener(::onEvent)
        loadAtMs = SystemClock.elapsedRealtime()
        // 起播位置前置：续播点直接交给内核（mpv 的 start 选项 / Media3 的
        // setMediaItem 起点），首帧即落在续播点，不再先闪 00:00 首帧再跳。
        engine.load(source.url, startPositionMs)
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
        // 用户 seek 接管：续播挂起作废（用户意图比续播点新）。
        pendingSeekMs = 0
        val targetMs = positionMs.coerceAtLeast(0)
        val target = progress.seekTo(targetMs)
        _state.value = _state.value.copy(positionMs = target.positionMs, ended = false)
        // 内核时长未知时不盲发 seek absolute：mpv 对时长未知的流行为未定义
        // （现场报告：拖进度条跳片尾），挂起等时长报出（见 UserSeekGate）。
        when (val gate = UserSeekGate.decide(engine.state().durationMs, targetMs)) {
            is UserSeekGate.Decision.SeekNow -> {
                pendingUserSeekMs = null
                engine.seekTo(gate.targetMs)
            }
            is UserSeekGate.Decision.Hold -> pendingUserSeekMs = gate.targetMs
        }
        if (wasEnded) engine.play()
    }

    fun togglePause() {
        engine.togglePause()
        val paused = engine.state().paused
        // 用户按出来的暂停 / 播放要记下来：复用会话重进播放页时不自动顶掉。
        userPaused = paused
        // 用户自己接管了播控：进后台时记下的「自动恢复」承诺作废。
        pausedByBackground = false
        // 让焦点逻辑知道这次是用户自己的意图，别被后续焦点事件反着改。
        audioControl.setWantsPlay(!paused)
    }

    fun play() {
        engine.play()
        userPaused = false
        // 用户（或通知栏等会话层入口）主动恢复：后台暂停的自动恢复不再适用。
        pausedByBackground = false
        audioControl.setWantsPlay(true)
    }

    fun pause() {
        engine.pause()
        userPaused = true
        // 用户自己按的暂停：回前台不自动播放（[resumeFromBackground] 只认后台暂停）。
        pausedByBackground = false
        audioControl.setWantsPlay(false)
    }

    /**
     * 进后台（HOME / 息屏 / 锁屏 / 切应用）：暂停内核，保留进度。
     *
     * 只暂停「正在播」的（[pauseForBackgroundDue]），并记下「替用户暂停」
     * 的标记，回前台由 [resumeFromBackground] 自动恢复；用户自己按的暂停
     * 不记，回前台保持暂停。不计入 [userPaused]：那是用户手动暂停的标记，
     * 决定 [PlaybackHolder] 复用会话时是否自动续播。画中画不进这里——
     * 小窗还在用户眼前，由调用方豁免。
     */
    fun pauseForBackground() {
        if (closed) return
        // 同步读内核状态，不读 [_state]：内核事件 200ms 轮询才刷一次，
        // 用户刚按暂停 / 播放就进后台时状态流还没跟上，会误判（误记后台
        // 暂停、或漏暂停把声音漏在后台）。与 [togglePause] 的读法同源。
        val engineState = engine.state()
        pausedByBackground = pauseForBackgroundDue(
            paused = engineState.paused,
            ended = engineState.ended,
        )
        if (pausedByBackground) {
            Log.i(TAG, "进后台：暂停播放（回前台自动恢复）")
            engine.pause()
            // 播放意图同步给焦点逻辑：后台期间焦点回来了也不抢着播。
            audioControl.setWantsPlay(false)
        }
    }

    /**
     * 回前台（onStart）：只恢复「进后台时替用户暂停的」播放
     * （[resumeFromBackgroundDue]）；用户手选的暂停不动。
     */
    fun resumeFromBackground() {
        if (!resumeFromBackgroundDue(pausedByBackground, closed)) return
        pausedByBackground = false
        Log.i(TAG, "回前台：恢复后台暂停的播放")
        // 走 play() 而不是 engine.play()：播放意图同步给焦点逻辑并重取焦点。
        play()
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
        autoRetried = false
        prepareReload()
        reload()
    }

    /** 重新打开前的状态复位：错误、轨道表、续播点与加载态。 */
    private fun prepareReload() {
        _error.value = null
        appliedPreferredTracks = false
        // loadfile 会重置轨表：sub-add 进去的外挂字幕也跟着没了，
        // 合成行的选中态挂起要一并清掉。
        pendingExternalSubtitleUrl = null
        pendingSeekMs = progress.snapshot().positionMs
        // 重试按续播点重定位，用户挂起的 seek 作废（续播接管）。
        pendingUserSeekMs = null
        _state.value = _state.value.copy(
            paused = false,
            ended = false,
            buffering = true,
            started = false,
        )
    }

    /**
     * 重新打开播放地址。
     *
     * 自定义源的地址带短命令牌（几分钟就过期）：原样复用 [source.url]
     * 重试会在令牌过期后永远 403。有 [refreshSource] 时先重新解析，拿到新
     * 地址再 load；解析失败才退回旧地址，至少给出和以前一样的反馈。
     */
    private fun applySourceHeaders() {
        if (engine is MpvPlayer) {
            val fields = DvUserAgent.withDefault(source.headers, userAgent).joinToString(",") {
                "${it.name}: ${mpvListValue(it.value)}"
            }
            engine.setProperty("http-header-fields", fields)
            engine.setProperty(
                "demuxer-lavf-o",
                source.decryptionKey?.takeIf { it.isNotBlank() }?.let { "decryption_key=$it" } ?: "",
            )
            engine.setProperty("audio-files", source.audioUrl?.takeIf { it.isNotBlank() } ?: "")
        } else if (engine is Media3Player) {
            engine.setHttpHeaders(media3AuthHeaders(source.headers))
        }
    }

    private fun reload() {
        val refresh = refreshSource
        if (refresh == null) {
            loadCurrent()
            return
        }
        refreshJob?.cancel()
        refreshJob = refreshScope.launch {
            val fresh = runCatchingNoCancellation { refresh() }.getOrNull()
            if (closed) return@launch
            if (fresh != null) {
                source = fresh
                applySourceHeaders()
            }
            loadCurrent()
        }
    }

    private fun loadCurrent() {
        // 重试同样把续播点前置给内核（prepareReload 已把它记在 pendingSeekMs）：
        // 重开直接落在原位置，不闪 00:00 首帧；pendingSeek 兜底随后落地。
        engine.load(source.url, pendingSeekMs)
        engine.play()
        // 重开后内核的轨道被清空，弹幕要重挂（用内存里的弹幕，不重新联网）。
        if (isDanmakuVisible && danmakuSupported) loadDanmaku(manual = true)
    }

    fun setSpeed(speed: Float) = engine.setSpeed(speed)

    fun selectTrack(kind: TrackKind, id: String) {
        // 外挂字幕轨：id 带直链序号（external:<subtitleStreams 下标>，见
        // [ExternalSubtitleRules]）。sid 只能选已在 track-list 里的轨，服务端
        // 外挂字幕不在里面，必须走 sub-add；鉴权头走全局的 http-header-fields，
        // 子轨直链请求能带上。
        if (kind == TrackKind.SUB && id.startsWith(ExternalSubtitleRules.ID_PREFIX)) {
            val url = id.removePrefix(ExternalSubtitleRules.ID_PREFIX).toIntOrNull()
                ?.let { source.subtitleStreams.getOrNull(it)?.url }
                ?.takeIf { it.isNotBlank() }
            if (url == null) {
                Log.w(TAG, "外挂字幕轨不存在：$id")
                return
            }
            Log.i(TAG, "加载外挂字幕：$url")
            pendingExternalSubtitleUrl = url
            engine.addSubtitle(url)
            return
        }
        // 选内嵌轨 / 关字幕：之前挂起的外挂合成行不再显示选中态。
        pendingExternalSubtitleUrl = null
        engine.selectTrack(kind, id)
    }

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
        Log.i(TAG, "弹幕加载：$title 第 ${danmakuEpisode ?: "电影"} 集" +
            danmakuEpisodeTitle?.let { "（$it）" }.orEmpty())
        danmakuJob = danmakuScope.launch {
            try {
                val result = DanmakuService(settings.activeSourceUrl).fetch(
                    title = title,
                    episode = danmakuEpisode,
                    year = danmakuYear,
                    settings = settings,
                    appId = access.appId,
                    appSecret = access.appSecret,
                    episodeTitle = danmakuEpisodeTitle,
                    sourceEpisodeCount = danmakuEpisodeCount,
                )
                // cancel() 拦不住阻塞中的 OkHttp；用 generation 兜住过期回包。
                if (generation != danmakuGeneration || !isDanmakuVisible) return@launch
                danmakuEpisodeId = result.episodeId
                danmakuComments = result.comments
                danmakuImported = false
                Log.i(
                    TAG,
                    "弹幕已获取 ${result.comments.size} 条 episodeId=${result.episodeId} " +
                        "匹配到：${result.animeTitle} ${result.episodeTitle.orEmpty()}",
                )
                regeneratePlan()
                // 状态条透明展示实际匹配到的作品 / 集，错配可被用户一眼看见。
                _danmakuStatus.value = DanmakuMatchStatus.text(
                    sourceName = danmakuSourceName(settings),
                    animeTitle = result.animeTitle,
                    episodeTitle = result.episodeTitle,
                    count = result.comments.size,
                )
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
                // 手动搜索路径同样展示选中的作品 / 集标题。
                _danmakuStatus.value = DanmakuMatchStatus.text(
                    sourceName = danmakuSourceName(settings),
                    animeTitle = result.animeTitle,
                    episodeTitle = result.episodeTitle,
                    count = comments.size,
                )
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

    /** 当前生效的弹幕源名（状态条透明展示用）；找不到退回内置源名。 */
    private fun danmakuSourceName(settings: com.dvplayer.core.DanmakuSettings): String =
        settings.sources.firstOrNull { it.url == settings.activeSourceUrl }?.name
            ?: "弹弹play"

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
        try {
            engine.setListener(null)
            // 存进度是尽力而为：本地 IO 失败只记日志，不能挡住下面的停止上报，
            // 更不能挡住 finally 里的引擎释放（进度丢失可接受，引擎泄漏不可接受）。
            if (duration > 0) {
                runCatching { memory.save(source.url, position, duration) }
                    .onFailure { Log.w(TAG, "退出保存进度失败：${it.message}") }
            }
            reportStopped(position, duration)
            // Trakt 收尾：playing / paused 才报 stop（与 reportStopped 同一
            // 位置 / 时长口径）。协调器自带 scope，这里关掉 channel 即可。
            scrobbler?.stop(position, duration)
            danmakuPrefsObserver()
        } finally {
            // 无论上面是否抛异常，都要取消 scope、释放音频焦点、关闭引擎。
            // 调用方（PlaybackHolder.close）的 runCatching 会吞掉异常，但若不放在
            // finally 里，内核和音频焦点会残留，后台继续出声（见 PiP 关窗音频泄漏）。
            reportScope.cancel()
            refreshScope.cancel()
            danmakuScope.cancel()
            // release 万一抛异常（ducked=true 时回调 setVolume、引擎异常态的极窄边界）
            // 也不能挡住下面的 engine.close()——本次修复的主题正是「释放必执行」。
            runCatching { audioControl.release() }
            engine.close()
        }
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
        // 只报真正播过的：打开播放器没起播就退出（位置还是 0）不报停止，
        // 否则服务端 / 本地会记下一条没有播放的「最后播放」。
        if (!shouldReportPlayback(positionMs, durationMs)) return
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
                // 追平窗决策日志：回归证据要能区分「追平窗拒了旧采样」与「这次
                // seek 碰巧快没触发问题」；只记拒样/追平/超时三种，不刷屏。
                when (progress.catchUpDecision) {
                    PlaybackProgress.CatchUpDecision.REJECTED -> Log.d(
                        TAG, "追平窗拒旧采样：pos=${s.positionMs} target=${progress.catchUpDecisionTargetMs}",
                    )
                    PlaybackProgress.CatchUpDecision.CAUGHT_UP -> Log.d(
                        TAG, "追平窗追平：pos=${s.positionMs} target=${progress.catchUpDecisionTargetMs}",
                    )
                    PlaybackProgress.CatchUpDecision.TIMED_OUT -> Log.d(
                        TAG, "追平窗超时兜底：pos=${s.positionMs} target=${progress.catchUpDecisionTargetMs}",
                    )
                    PlaybackProgress.CatchUpDecision.NONE -> {}
                }
                if (pendingSeekMs > 0 && s.durationMs > 0) {
                    // 片尾 5 秒内当已看完：从头播。服务端 ts 可能停在片尾
                    // （上一轮播到结尾），不这么兜会直接落在最后一帧。
                    val target = if (pendingSeekMs >= s.durationMs - 5_000) 0L else pendingSeekMs
                    observed = progress.seekTo(target)
                    // 内核已按 load 的 startPositionMs 从续播点起播（首帧即在续播点）：
                    // 上报位置已落在目标附近就不要再 seek——对同一位置重复 seek 会
                    // 重建解码链，起播平白多一次缓冲顿挫。位置还没跟上（时长先报出、
                    // 起播定位还没落地）时照发，兜底不变。
                    if (!resumeSeekLanded(s.positionMs, target)) {
                        engine.seekTo(target)
                    }
                    // 上报的起点跟着实际 seek 走：否则「起播即 0」会把服务端
                    // 刚读出来的续播点覆盖掉。这一次事件里的位置还是 seek 前的
                    // （可能是 0~999ms），节流时钟也从这里起算，对齐桌面版
                    // 「从 load 开始计 10 秒」，10 秒后位置才是真的。
                    lastReportedMs = target
                    lastReportAtMs = SystemClock.elapsedRealtime()
                    pendingSeekMs = 0
                }
                // 内核时长未知期间挂起的用户 seek：时长一报出就落地（见
                // [UserSeekGate]）。不做「片尾附近 → 从头播」的兜底——那是续播
                // 专用语义，用户主动 seek 的目标照办。
                val userSeek = pendingUserSeekMs
                if (userSeek != null && s.durationMs > 0) {
                    pendingUserSeekMs = null
                    observed = progress.seekTo(userSeek)
                    engine.seekTo(userSeek)
                    lastReportedMs = userSeek
                    lastReportAtMs = SystemClock.elapsedRealtime()
                }
                val (position, duration) = observed
                _state.value = _state.value.copy(
                    positionMs = position,
                    durationMs = duration,
                    paused = s.paused,
                    speed = s.speed,
                    ended = s.ended,
                    buffering = s.buffering,
                    // 起播信号锁存：seek / 换轨进缓冲时 started 不会回退。
                    started = _state.value.started || s.started || duration > 0,
                    bufferedMs = maxOf(s.bufferedMs, position),
                    bufferSpeedBps = s.cacheSpeedBps,
                )

                // 每 10 秒回写一次服务端进度（暂停时位置不动，不重复报）。
                reportProgress(position, duration)

                // Trakt 观看记录：状态机驱动（起播 5 秒报 start、暂停 / 恢复 /
                // 收尾各自裁决，见 TraktScrobbleGate）。状态事件是轮询来的，
                // 裁决幂等，重复驱动安全。
                scrobbler?.onFrame(position, duration, s.paused, s.ended)

                // 解码指示跟随实际解码状态（规格行 HW/SW）：内核报出的解码器会
                // 中途变——DV P5 补判可能把硬解切成软解并重建视频链，指示必须跟
                // 上，否则切了软解规格行还挂着 HW。读不到（解码器还没起 / 视频
                // 链重建中）保持上一个值，避免指示闪没；只在值变化时写状态。
                val observedDecode = engine.hardwareDecode()
                val nextDecode = DecodeIndicator.updated(_state.value.hardwareDecode, observedDecode)
                if (nextDecode != _state.value.hardwareDecode) {
                    val settled = (engine as? MpvPlayer)?.dvDecisionSettled == true
                    val elapsedMs = SystemClock.elapsedRealtime() - loadAtMs
                    Log.i(
                        TAG,
                        "解码指示更新：${if (nextDecode == true) "HW" else "SW"}" +
                            " · load 后 ${elapsedMs}ms · DV 判定${if (settled) "已出结果" else "未出结果"}",
                    )
                    _state.value = _state.value.copy(hardwareDecode = nextDecode)
                }

                // 方向判定与 PiP 形状用内核算好的显示比例（含 PAR / 旋转）：
                // mpv 读 `video-out-params/aspect`（autorotate 后的最终输出）、
                // Media3 经 `media3VideoAspect` 换算。内核还没给显示参数（起播早期 /
                // 音频流）时才退回宽高兜底，显示参数一可用就覆盖——不停在首值
                // （竖屏短剧 90° 旋转不再被误判成 16:9 横屏）。mpv 的兜底宽高同为
                // 旋转后的输出尺寸；解码没就绪时两者都空，方向判定宁可不动。
                val currentAspect = _videoAspect.value
                _videoAspect.value = VideoAspectGate.updated(
                    current = currentAspect,
                    displayAspect = s.videoAspect,
                    rawSize = if (currentAspect == null) engine.videoSize() else null,
                )

                // 章节不可变：时长首次报出（文件已加载完，chapter-list 可用）
                // 时拉一次快照；无章节拉到空列表，进度条按「无刻度」降级。
                if (!chaptersLoaded && s.durationMs > 0) {
                    chaptersLoaded = true
                    _chapters.value = engine.chapters().map {
                        PlayerChapter(index = it.index, title = it.title, startMs = it.startMs)
                    }
                }

                // 探测值补读：内核各项报出时机不同（帧率 / 码率常晚于轨道），
                // 状态事件里在窗口内继续试，收齐即停。
                collectVideoProbe()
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
                // 服务器字幕表可能含外挂轨，而内核 track-list 里没有（外挂字幕要
                // sub-add 之后才出现）：照下标硬对齐会被外挂轨错位，语言 / 标题
                // 贴到别的轨上，所以先滤掉外挂轨，再按内嵌轨序对齐。
                val serverSubs = serverInfo?.subtitles.orEmpty().filter { !it.isExternal }
                val kernelSubs = event.tracks.filter { it.kind == TrackKind.SUB }
                // 每条内核字幕轨 + 对应的服务器内嵌表条目（外挂轨不在内嵌表里，为 null）。
                val subEntries: List<Pair<TrackInfo, com.dvplayer.core.SubtitleInfo?>> =
                    buildList {
                        var embedded = 0
                        for (track in kernelSubs) {
                            if (track.external) {
                                // sub-add 进去的外挂轨：`external-filename` 就是直链，
                                // 凭它查服务端外挂字幕表补语言；外挂表没有标题，不补。
                                val server = track.externalFilename
                                    ?.let { externalSubTracks[it] }
                                add(track.withServerLabels(server?.language, null) to null)
                            } else {
                                val server = serverSubs.getOrNull(embedded)
                                embedded++
                                add(
                                    track.withServerLabels(server?.language, server?.title) to
                                        server,
                                )
                            }
                        }
                    }
                val subtitles = subEntries.map { it.first }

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

                // 刚选中、内核还没报出来的外挂字幕已被内核报出：选中态改由内核行
                // 承担，清掉挂起（合成行也按直链去重，不会再和内核行重复出现）。
                pendingExternalSubtitleUrl?.let { url ->
                    if (kernelSubs.any { it.externalFilename == url }) {
                        pendingExternalSubtitleUrl = null
                    }
                }

                // 外挂字幕合成行：服务端外挂轨不在内核 track-list 里，不合成就
                // 出不了面板；内核已报出的（刚 sub-add 进去的）由内核行承担。
                val externalEligible = ExternalSubtitleRules.eligible(
                    source.subtitleStreams,
                    kernelSubs.mapNotNull { it.externalFilename }.toSet(),
                )
                // 字幕标签：「语言 · 标题」，重名的补序号（`中文 1` / `中文 2`）。
                // 外挂合成行一并参与编号，内核行与合成行重名时也能分清。
                val subLabels = TrackLabels.subtitleLabels(
                    subEntries.map { (track, _) -> track.language to track.title } +
                        externalEligible.map { (_, track) -> track.language to null },
                )
                _state.value = _state.value.copy(
                    audios = audios.mapIndexed { index, track ->
                        track.toUi(
                            fallback = "音轨 ${track.id}",
                            kind = TrackKind.AUDIO,
                            serverAudio = serverAudios.getOrNull(index),
                        )
                    },
                    subtitles = subEntries.mapIndexed { index, (track, server) ->
                        track.toUi(
                            fallback = "字幕 ${index + 1}",
                            kind = TrackKind.SUB,
                            label = subLabels.getOrNull(index),
                            serverSubtitle = server,
                        )
                    } + ExternalSubtitleRules.rows(
                        externalEligible,
                        subLabels.drop(subEntries.size),
                        pendingExternalSubtitleUrl,
                    ),
                    videoCodec = video?.codec ?: _state.value.videoCodec,
                    videoProbe = video?.codec?.let {
                        (_state.value.videoProbe ?: PlayerVideoProbe()).copy(codec = it)
                    } ?: _state.value.videoProbe,
                )
                collectVideoProbe()
                // 新文件已打开（起播 / 换集 / 重试都会重新报一次轨道）。
                // `video-aspect-override` 是逐文件属性，mpv 打开新文件时会重置，
                // 这里把用户选的比例重套一次，避免画面回到默认而菜单还显示旧值。
                applyAspect()
            }

            is PlayerEvent.Error -> {
                val reason = describePlaybackError(event.message)
                Log.w(TAG, "播放失败：$reason")
                // 自定义源的短令牌在起播耗尽时就是一次可以避免的失败：换新地址
                // 再试一次，别让用户先看到错误层再手点「重试」。
                if (!autoRetried && refreshSource != null && _error.value == null) {
                    autoRetried = true
                    Log.i(TAG, "起播失败，换新地址自动重试一次")
                    prepareReload()
                    reload()
                    return
                }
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
        // 外挂轨要滤掉：算出的下标要回去取内核的内嵌轨序，服务器表含外挂轨时
        // 下标会错位（和 Tracks handler 的对齐同一套规则）。
        val server = serverInfo?.subtitles.orEmpty().filter { !it.isExternal }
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
     * 读内核探测值（mpv 画面参数）写进 [PlayerPlaybackState.videoProbe]。
     *
     * 本地播放没有服务端 mediaInfo，媒体信息面板的视频区块逐字段回退到这些
     * 值（与底部规格条同源，见
     * [com.dvplayer.ui.phone.player.PlayerUiModelFactory.videoSheetWithProbe]）。
     * 内核各项报出时机不同（轨道先到，帧率 / 码率随后），在 Tracks / State
     * 事件里调用，收齐或超出 [PROBE_WINDOW_MS] 就停。
     *
     * Media3 没有这些属性：探测保持空，面板维持占位（与修复前一致）。
     */
    private fun collectVideoProbe() {
        if (closed) return
        if (SystemClock.elapsedRealtime() - startedAtMs > PROBE_WINDOW_MS) return
        val current = _state.value.videoProbe ?: PlayerVideoProbe()
        // 编码 / 宽高 / 帧率 / 码率都收齐就不必读属性了（动态范围认不出时
        // 本就保持占位，不参与判定）。
        if (current.codec != null && current.width != null && current.height != null &&
            current.frameRate != null && current.bitRate != null
        ) return
        val size = engine.videoSize()
        var probe = current.copy(
            width = current.width ?: size?.first,
            height = current.height ?: size?.second,
        )
        val mpv = engine as? MpvPlayer ?: run {
            publishVideoProbe(probe)
            return
        }
        probe = probe.copy(
            frameRate = probe.frameRate ?: mpv.getProperty("container-fps")
                ?.toDoubleOrNull()?.takeIf { it > 1.0 && !it.isNaN() },
            bitRate = probe.bitRate ?: mpvBitRateBps(mpv),
            colorRange = probe.colorRange ?: gammaToColorRange(mpv.getProperty("video-params/gamma")),
        )
        publishVideoProbe(probe)
    }

    /**
     * 码率（比特每秒）：mpv 的 `video-bitrate` 优先；没报时按 file-size / duration
     * 估（与缓存预算精化同一口径，本地源首播常见）。直播流没有 file-size，估不出。
     */
    private fun mpvBitRateBps(mpv: MpvPlayer): Long? {
        val reported = mpv.getProperty("video-bitrate")?.toDoubleOrNull()
        if (reported != null && reported > 0 && !reported.isNaN()) return reported.toLong()
        val fileSize = mpv.getProperty("file-size")?.trim()?.toLongOrNull() ?: 0L
        val durationS = mpv.getProperty("duration")?.trim()?.toDoubleOrNull() ?: 0.0
        if (fileSize <= 0 || durationS <= 0 || durationS.isNaN()) return null
        return (fileSize * 8 / durationS).toLong()
    }

    /** mpv 的 gamma（传递函数）→ 动态范围标签，口径同桌面端 `OutputRange`。 */
    private fun gammaToColorRange(gamma: String?): String? = when (gamma?.trim()) {
        "pq" -> "HDR10"
        "hlg" -> "HLG"
        "bt.1886", "srgb", "bt.709" -> "SDR"
        else -> null
    }

    private fun publishVideoProbe(probe: PlayerVideoProbe) {
        if (_state.value.videoProbe == probe) return
        _state.value = _state.value.copy(videoProbe = probe)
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
     * 第二行说明：内核轨只有 codec / external，服务器轨道表里还有
     * profile / 声道 / 布局 / 格式 / 图形等字段，按轨序补上（与
     * [withServerLabels] 补语言同一套对齐规则）：
     * - 音轨：编码 · profile · 声道 · 声道布局 · 外挂，组装与工厂路径共用
     *   [TrackLabels.audioDetail]；编码来源服务器表优先、内核轨兜底（对齐
     *   桌面端服务器表口径），起播前后同一条音轨的 detail 才一致；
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

/**
 * 续播位置是否已经落位：内核按 load 的 startPositionMs 从续播点起播（首帧即在
 * 续播点），当前上报位置与目标相差在追平窗容差以内即视为已落位，调用方不必再
 * seek。容差与 [PlaybackProgress.CATCH_UP_TOLERANCE_MS] 同值：进度层判定追上的
 * 那一刻，这层守卫也恰好解除，两层不打架。
 */
internal fun resumeSeekLanded(positionMs: Long, targetMs: Long): Boolean =
    kotlin.math.abs(positionMs - targetMs) <= PlaybackProgress.CATCH_UP_TOLERANCE_MS

/**
 * Media3 的源鉴权头：请求头按 name → value 成对透传（Emby 的 X-Emby-Token 等）。
 * [Media3Player.setHttpHeaders] 整体替换数据源的默认请求头、与 Basic 凭据互斥，
 * 所以要一次传全；空列表原样返回（调用方照传，[Media3Player.setHttpHeaders]
 * 对空列表是 no-op，保持数据源默认行为）。
 */
internal fun media3AuthHeaders(headers: List<HttpHeader>): List<Pair<String, String>> =
    headers.map { it.name to it.value }
