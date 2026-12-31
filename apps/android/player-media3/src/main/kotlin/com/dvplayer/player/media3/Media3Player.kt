package com.dvplayer.player.media3

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.SurfaceView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.ui.SubtitleView
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.AssHandlerConfig
import io.github.peerless2012.ass.media.extractor.AssMatroskaExtractor
import io.github.peerless2012.ass.media.factory.AssRenderersFactory
import io.github.peerless2012.ass.media.parser.AssSubtitleParserFactory
import io.github.peerless2012.ass.media.type.AssRenderType
import io.github.peerless2012.ass.media.widget.AssSubtitleView
import com.dvplayer.core.DvUserAgent
import com.dvplayer.player.AudioPassthrough
import com.dvplayer.player.CacheBudget
import com.dvplayer.player.ChapterInfo
import com.dvplayer.player.DisplayHdr
import com.dvplayer.player.DisplayHdrProbe
import com.dvplayer.player.EngineId
import com.dvplayer.player.HdrType
import com.dvplayer.player.Mp4RotationProbe
import com.dvplayer.player.OutputInfo
import com.dvplayer.player.PlaybackState
import com.dvplayer.player.PlayerEngine
import com.dvplayer.player.PlayerEvent
import com.dvplayer.player.TrackInfo
import com.dvplayer.player.TrackKind
import android.widget.FrameLayout
import java.io.File
import java.util.ArrayList
import kotlin.concurrent.thread

/**
 * Media3（ExoPlayer）内核，实现 [PlayerEngine] 契约（A6）。
 *
 * Media3 的价值在 HDR：平台 MediaCodec 从 SEI 里解析出 HDR10+（ST2094-40）动态
 * 元数据，随 output buffer 交给 SurfaceFlinger / HWC。mpv 走 EGL 没有公开的写入
 * 接口，所以 HDR10+ 只能在这个内核里真正生效。
 *
 * 状态推送用主线程 250ms 轮询（ExoPlayer 要求在主线程访问），和 mpv 侧的
 * 200ms 轮询行为一致。
 */
@UnstableApi
class Media3Player(
    context: Context,
    /**
     * 预读预算（字节）：[com.dvplayer.player.CacheBudget] 按
     * min(MB 硬上限, 估算码率 × 「缓存时长」分钟数) 算好的值。
     *
     * LoadControl 建好后不可改，所以 Media3 没有运行时精化（那只在 mpv 侧有）；
     * 切内核 / 换集会新建会话，按最新元数据重算预算。
     *
     * 真正下发给 Media3 时还会按 Java 堆安全上限封顶（见
     * [CacheBudget.media3TargetBufferBytes] 与 [effectiveBufferBytes]），
     * 避免小堆设备被预读撑爆。
     */
    bufferBytes: Long = 512L * 1024 * 1024,
    /**
     * 音频直通开关（TV 设置「音频直通」）。默认 true：Media3 的 AudioSink 按
     * 当前输出设备声明的编码自动直通 AC3 / EAC3 / DTS / DTS-HD / TrueHD，
     * 设备没有对应解码器时也能出声；false 时包一层 sink 禁止旁路、强制解码。
     */
    private val audioPassthrough: Boolean = true,
    /**
     * 隧道播放（Android TV）：设备和解码器都声明支持时，音视频交给系统同一
     * 时钟（tunneled playback），动态元数据 / 音画同步更稳；不支持时自动不启用。
     */
    enableTunneling: Boolean = false,
    /**
     * 自己接管音频焦点（TV 会话没有独立的焦点控制；手机侧有
     * PlaybackAudioControl，保持 false 避免双重处理）。
     */
    handleAudioFocus: Boolean = false,
    /** 用户设置里的「HDR 直出」；关闭时输出标签按 SDR 回报，不再声称文件 HDR 格式。 */
    private val hdrPassthrough: Boolean = true,
    /**
     * TV 专用：把播放器应用线程放到专用 HandlerThread（"media3-app"）。
     *
     * ExoPlayer 的全部 API（含所有 getter）与 listener 回调都只允许在应用
     * looper 线程访问，[ExoPlayer.release] 还同步阻塞等渲染器收尾（默认上限
     * 500ms）——默认应用线程是主线程，退出时主线程跟着等。开关打开后这些
     * 调用改走 media3-app 线程，主线程不再等 release；壳层经
     * [PlayerEngine.commandHandler] 把命令投到同一线程。
     *
     * 默认 false：应用线程保持主线程（手机 / 调试页行为与接入前一致）。
     */
    private val dedicatedAppThread: Boolean = false,
) : PlayerEngine {

    override val id: EngineId = EngineId.MEDIA3

    private val appContext = context.applicationContext

    /** 显示端能力快照（懒加载一次）；拿不到时全按未知，标签保守降级。 */
    private val displayHdr: DisplayHdr by lazy {
        runCatching { DisplayHdrProbe.probe(appContext) }.getOrElse { DisplayHdr() }
    }

    /** 统一身份头：源自带 User-Agent 优先，缺省时 Media3 不再落回 Dalvik 默认 UA。 */
    private val userAgent = DvUserAgent.of(appContext)

    private fun withDefaultUserAgent(headers: List<Pair<String, String>>): List<Pair<String, String>> =
        if (headers.any { it.first.equals(DvUserAgent.Name, ignoreCase = true) }) headers
        else headers + (DvUserAgent.Name to userAgent)

    /**
     * HTTP(S) 数据源。WebDAV / 局域网 NAS 需要认证时把 Authorization 头挂在
     * 这里；否则 Media3 只能播匿名可读的地址（mpv 走 `http-header-fields`）。
     */
    private val httpDataSource = DefaultHttpDataSource.Factory()
        .setDefaultRequestProperties(mapOf(DvUserAgent.Name to userAgent))

    /**
     * 不能直接把 [httpDataSource] 交给 MediaSourceFactory：那样本地 `file://`
     * 也会被当成 HTTP 打开（`FileURLConnection cannot be cast to
     * HttpURLConnection`）。用 [DefaultDataSource] 按 scheme 分派。
     */
    private val dataSourceFactory = DefaultDataSource.Factory(context, httpDataSource)

    /**
     * 渲染器工厂：
     * - 解码器回退打开：硬解失败时自动换下一个解码器（TV 盒子上兼容性更好）；
     * - 音频扩展打开：MediaCodec 不支持的音频（如设备无 AC3 解码器、无直通时的
     *   AC3 / EAC3 / DTS / TrueHD）回落到 `FfmpegAudioRenderer` 软解成 PCM
     *   （`player-media3-ffmpeg` 提供；设备不支持时自动跳过）；
     * - 「音频直通」关闭时给 AudioSink 包一层，禁止压缩格式旁路直通、强制走
     *   解码（设备没有解码器时会报错，由用户重新打开直通）。
     */
    /**
     * io.github.peerless2012:ass-media（libass 官方 Media3 扩展）。
     * API 28（Android 9）按官方与 Wholphin 推荐用 OVERLAY_CANVAS：内嵌 ASS 由 AssMatroskaExtractor +
     * AssTrackOutput 直接喂给 AssHandler，AssRenderer 在 ExoPlayer 播放循环中按主时钟渲染 libass，
     * 输出到 SubtitleView 内的 AssSubtitleView（Canvas 叠层）。
     */
    private val assHandler = AssHandler(
        AssRenderType.OVERLAY_CANVAS,
        AssHandlerConfig(maxRenderPixels = 1920 * 1080),
    )
    private val assSubtitleParserFactory = AssSubtitleParserFactory(assHandler)

    /**
     * 组合解析工厂（同时传给 MKV AssMatroskaExtractor 与 MediaSourceFactory）：
     * - ASS/SSA → `ass-media`（libass 原生渲染特效）；
     * - 内嵌 PGS → `supportsFormat=false` 跳过抽取期位图 Parcel 打包（防拉流线程满载频繁缓冲），
     *   原始样本直通 TextRenderer 在解码线程用 [PgssubMemDecoderFactory]（FFmpeg pgssub）解码；
     * - 外挂 .sup（`SupSubtitleParser`）与 SRT 等 → 原 `DvSubtitleParserFactory`。
     */
    private val assMediaParserFactory: SubtitleParser.Factory = object : SubtitleParser.Factory {
        private val fallback = DvSubtitleParserFactory()
        private fun isExternal(format: Format): Boolean =
            format.id != null && subtitles.any { it.id == format.id }

        override fun supportsFormat(format: Format): Boolean =
            when {
                format.sampleMimeType == MimeTypes.APPLICATION_PGS -> isExternal(format)
                format.sampleMimeType == MimeTypes.TEXT_SSA -> assSubtitleParserFactory.supportsFormat(format)
                else -> fallback.supportsFormat(format)
            }

        override fun getCueReplacementBehavior(format: Format): Int =
            if (format.sampleMimeType == MimeTypes.TEXT_SSA) {
                assSubtitleParserFactory.getCueReplacementBehavior(format)
            } else {
                fallback.getCueReplacementBehavior(format)
            }

        override fun create(format: Format): SubtitleParser =
            if (format.sampleMimeType == MimeTypes.TEXT_SSA) {
                assSubtitleParserFactory.create(format)
            } else {
                fallback.create(format)
            }
    }

    /** 与 ass-media 官方 withAssMkvSupport 一致（原位替换 MKV 提取器），但传组合解析工厂让内嵌 PGS 直通解码线程。 */
    private val assExtractorsFactory: ExtractorsFactory = ExtractorsFactory {
        val extractors = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)
            .createExtractors()
        for (i in extractors.indices) {
            if (extractors[i] is MatroskaExtractor) {
                extractors[i] = AssMatroskaExtractor(assMediaParserFactory, assHandler)
            }
        }
        extractors
    }

    private val baseRenderersFactory: DefaultRenderersFactory =
        object : DefaultRenderersFactory(appContext) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink? {
                val sink = super.buildAudioSink(
                    context,
                    enableFloatOutput,
                    enableAudioTrackPlaybackParams,
                ) ?: return null
                return if (audioPassthrough) sink else DecodeOnlyAudioSink(sink)
            }

            override fun buildVideoRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                eventHandler: Handler,
                eventListener: VideoRendererEventListener,
                allowedJoiningTimeMs: Long,
                out: ArrayList<Renderer>,
            ) {
                super.buildVideoRenderers(
                    context,
                    extensionRendererMode,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    eventHandler,
                    eventListener,
                    allowedJoiningTimeMs,
                    out,
                )
                // 显示端不支持 DV（或片源为 P7）时把 DV 轨道归一化到基础层编码，
                // 避免 Media3 1.11 对 profile 5 / 7 找不到解码器导致视频轨不被选中。
                replaceWithDolbyVisionRenderer(
                    context = context,
                    mediaCodecSelector = mediaCodecSelector,
                    enableDecoderFallback = enableDecoderFallback,
                    eventHandler = eventHandler,
                    eventListener = eventListener,
                    allowedJoiningTimeMs = allowedJoiningTimeMs,
                    out = out,
                    codecAdapterFactory = getCodecAdapterFactory(),
                    displaySupportsDolbyVision = {
                        HdrType.DOLBY_VISION in displayHdr.types
                    },
                )
            }

            override fun buildTextRenderers(
                context: Context,
                textOutput: TextOutput,
                outputLooper: android.os.Looper,
                extensionRendererMode: Int,
                out: ArrayList<Renderer>,
            ) {
                // 官方 TextRenderer（开启 legacy 解码以接收内嵌 PGS 原始样本）：
                // PGS 在解码线程由 PgssubMemDecoderFactory（FFmpeg pgssub）解码，显隐调度与时钟由
                // TextRenderer 主时钟驱动，字幕位图由 Media3 SubtitleView 绘制；ASS/SRT 走 cues 通道。
                out.add(
                    TextRenderer(textOutput, outputLooper, PgssubMemDecoderFactory()).apply {
                        experimentalSetLegacyDecodingEnabled(true)
                    },
                )
            }
        }.apply {
            setEnableDecoderFallback(true)
            // 扩展渲染器打开：MediaCodec 不支持的音频（AC3 / EAC3 / DTS / TrueHD）
            // 回落到 FfmpegAudioRenderer 软解成 PCM。没打进 libffmpegJNI.so 的构建
            // 里 FfmpegLibrary.isAvailable() 为 false → FfmpegAudioRenderer
            // 声明不支持任何格式，ExoPlayer 不会选它，行为等同纯 MediaCodec。
            if (FfmpegLibrary.isAvailable()) {
                setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            }
            Log.i(
                TAG,
                "音频渲染：ffmpegJNI=${FfmpegLibrary.isAvailable()}，" +
                    "extensionMode=${if (FfmpegLibrary.isAvailable()) "ON" else "OFF"}",
            )
        }

    private val assRenderersFactory = AssRenderersFactory(assHandler, baseRenderersFactory)

    private val trackSelector = DefaultTrackSelector(appContext).apply {
        setParameters(
            buildUponParameters()
                .setTunnelingEnabled(enableTunneling)
                .build(),
        )
    }

    /** 实际下发的预读字节：受 Java 堆上限约束，见 [CacheBudget.media3TargetBufferBytes]。 */
    private val effectiveBufferBytes: Long =
        CacheBudget.media3TargetBufferBytes(bufferBytes, Runtime.getRuntime().maxMemory())

    /**
     * 专用应用线程（仅 [dedicatedAppThread] 打开时创建）：ExoPlayer 的
     * application looper 落在这里，release 的同步等待（最长 500ms）不再占
     * 主线程。关闭时为 null，应用线程仍是主线程。close 完成后退出（不关
     * 会随会话重建泄漏线程）。
     */
    private val appThread: HandlerThread? =
        if (dedicatedAppThread) HandlerThread("media3-app").apply { start() } else null

    /**
     * 引擎调用必须执行的线程（[PlayerEngine.commandHandler] 实现）：开关
     * 打开时是 media3-app，否则主线程。壳层的命令 / 状态读取 / [close] 都
     * 投到这个 Handler（单队列 FIFO，与 attach / detach 等保序）。
     */
    override val commandHandler: Handler =
        if (appThread != null) Handler(appThread.looper) else Handler(Looper.getMainLooper())

    /** 主线程 Handler：专用模式下字幕 cue 回主线程交 View 绘制（View 只能主线程动）。 */
    private val mainHandler = Handler(Looper.getMainLooper())

    private val player: ExoPlayer = ExoPlayer.Builder(context).apply {
        // 专用应用线程：全部 ExoPlayer 调用与 listener 回调都走 media3-app。
        if (appThread != null) setLooper(appThread.looper)
    }
        .setRenderersFactory(assRenderersFactory)
        .setTrackSelector(trackSelector)
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(dataSourceFactory, assExtractorsFactory)
                .setSubtitleParserFactory(assMediaParserFactory),
        )
        // 缓冲预算跟着「缓存时长 × 码率」估算走（见 bufferBytes），再按 Java 堆
        // 上限封顶（小堆 TV 直接给 512MB 会 OOM）；这个 API 以字节为单位收 Int，
        // 最大只到约 2 GB，超过的部分压回上限。
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setTargetBufferBytes(effectiveBufferBytes.toInt())
                .build(),
        )
        .apply {
            if (handleAudioFocus) {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(),
                    true,
                )
            }
        }
        .build()

    /** setListener 在主线程写、listener 回调在引擎线程读（专用模式跨线程）。 */
    @Volatile private var listener: PlayerEngine.Listener? = null
    private var surfaceView: SurfaceView? = null
    /** 当前交给 ExoPlayer 的 Surface（与壳层 SurfaceView 绑定），用于判断是否已 attach。 */
    private var currentSurface: Surface? = null

    /** 画面裁切模式；[attachView] 之后要重新套一次（换 Surface 会丢）。 */
    private var resizeMode: Int = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
    private var currentUrl: String? = null
    private val subtitles = mutableListOf<MediaItem.SubtitleConfiguration>()
    @Volatile private var lastState: PlaybackState? = null
    private var lastTracks: List<TrackInfo> = emptyList()
    /** setListener / close 与 tick 跨线程读写（专用模式：主线程 ↔ media3-app）。 */
    @Volatile private var polling = false

    /** 最近一次视频显示比例（含 PAR / 旋转）；还没拿到视频参数时为 null。 */
    @Volatile
    private var videoAspect: Float? = null

    /**
     * 容器权威旋转（起播前探测 tkhd Display Matrix 得到，见 [Mp4RotationProbe]）：
     * 90 / 270 时按它换算显示比例，不依赖解码器是否兑现 [android.media.MediaFormat.KEY_ROTATION]。
     * null = 没探到（非 MP4 / 探测失败 / 非整 90° 旋转），维持内核自报口径。
     */
    @Volatile
    private var containerRotation: Int? = null

    /** 容器旋转探测带的视频轨编码宽高（tkhd 16.16 定点还原）；0 = 不可用。 */
    @Volatile
    private var containerCodedWidth: Int = 0

    @Volatile
    private var containerCodedHeight: Int = 0

    /** 内核最近一次报的 [androidx.media3.common.VideoSize]（容器旋转晚到时重算用）。 */
    private var lastVideoWidth: Int = 0
    private var lastVideoHeight: Int = 0
    private var lastVideoPar: Float = 1f
    private var lastVideoUnappliedRotation: Int = 0

    /** 网络源旋转探测要带的鉴权头（与播放链路同一套，见 [setHttpHeaders] / [setHttpCredentials]）。 */
    @Volatile
    private var httpProbeHeaders: List<Pair<String, String>> = emptyList()

    /** reload 后等轨道就绪再恢复的音轨 id。 */
    private var pendingAudioRestore: String? = null
    /** reload 后要选中的外部字幕（内嵌轨会抢默认选中）。用 label 精确定位。 */
    private var pendingSubtitleLabel: String? = null
    private var lastCueCount = 0

    /** 视频轨的 [Format]（含 colorInfo），用于验证页显示。 */
    var videoFormat: Format? = null
        private set

    /** 实际选中的解码器名（`onDecoderInitialized` 回报），用来判断硬解 / 软解。 */
    private var decoderName: String? = null



    /** 字幕 cue（含 PGS 位图），由 UI 交给 SubtitleView 渲染。 */
    var onCues: ((CueGroup) -> Unit)? = null

    /**
     * 原始解码帧尺寸回调（像素，不含 PAR / 旋转）。手机会话不再拿它定比例：
     * 方向判定走 [PlaybackState.videoAspect]（含 PAR / 旋转，轮询上报），
     * 避免竖屏短剧（90° 旋转元数据）被原始宽高先误判；TV 端拿它当「解码器
     * 出过帧」信号（起播看门狗）。
     */
    var onVideoSize: ((Int, Int) -> Unit)? = null

    /** 渲染侧累计掉帧数（调试页显示）。 */
    var droppedTotal: Long = 0L
        private set

    /** 调试页显示：最近一次 cue 的数量 / 位图数 / 文本。 */
    var debugCue: String = "-"
        private set

    /** 上次打印「pos + 掉帧」的时间片，5 秒一条，便于长时间观察稳定态。 */
    private var lastLogSlot = -1L

    private val tick = object : Runnable {
        override fun run() {
            if (!polling) return
            val state = state()
            val slot = state.positionMs / 5_000
            if (slot != lastLogSlot) {
                lastLogSlot = slot
                Log.i(TAG, "pos ${state.positionMs}ms · drops $droppedTotal")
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
            commandHandler.postDelayed(this, 250)
        }
    }

    init {
        // 官方接线顺序：ExoPlayer build 完成后调用 assHandler.init(player)，并挂进 SubtitleView。
        assHandler.init(player)
        if (effectiveBufferBytes != bufferBytes) {
            val mb = 1024L * 1024L
            Log.i(
                TAG,
                "缓冲预算：请求 ${bufferBytes / mb}MB → 按堆上限封顶 ${effectiveBufferBytes / mb}MB" +
                    "（maxHeap ${Runtime.getRuntime().maxMemory() / mb}MB）",
            )
        }
        // 注意：不可在此调用 setVideoFrameMetadataListener——ass-media 的 AssHandler.init 依赖它接视频帧时间。
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                Log.i(TAG, "state=${playbackStateName(playbackState)}")
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "playback error", error)
                listener?.onPlayerEvent(PlayerEvent.Error(error.errorCodeName))
            }

            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    lastVideoWidth = videoSize.width
                    lastVideoHeight = videoSize.height
                    lastVideoPar = videoSize.pixelWidthHeightRatio
                    lastVideoUnappliedRotation = videoSize.unappliedRotationDegrees
                    recomputeVideoAspect()
                    onVideoSize?.invoke(videoSize.width, videoSize.height)
                }
            }

            override fun onCues(cueGroup: CueGroup) {
                if (cueGroup.cues.size != lastCueCount) {
                    lastCueCount = cueGroup.cues.size
                    val bitmaps = cueGroup.cues.count { it.bitmap != null }
                    val texts = cueGroup.cues.count { !it.text.isNullOrEmpty() }
                    debugCue = "cue ${cueGroup.cues.size} 位图 $bitmaps 文本 $texts"
                    Log.i(TAG, "onCues $debugCue posMs=${player.currentPosition}")
                }
                // cue 消费方是 SubtitleView（View 只能主线程动）：默认模式
                // listener 本就在主线程回调，直调；专用模式 listener 在
                // media3-app 线程，回主线程投递（FIFO，保序）。
                if (appThread != null) {
                    mainHandler.post { onCues?.invoke(cueGroup) }
                } else {
                    onCues?.invoke(cueGroup)
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                // reload 之后新轨道就绪，这时才能按新 group 恢复音轨选择。
                pendingAudioRestore?.let {
                    pendingAudioRestore = null
                    selectTrack(TrackKind.AUDIO, it)
                }
                // 外部字幕也一样：reload 后内嵌轨会重新抢到默认选中，
                // 这里按 MIME 找回刚加进来的外挂轨并强制选中它。
                pendingSubtitleLabel?.let { label ->
                    // 外挂轨可能比内嵌轨晚一次事件才出现，没找到就留着下次再试。
                    if (selectSubtitleByLabel(tracks, label)) pendingSubtitleLabel = null
                }
            }
        })
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: DecoderReuseEvaluation?,
            ) {
                videoFormat = format
                Log.i(TAG, "video format: $format")
            }

            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                this@Media3Player.decoderName = decoderName
                Log.i(TAG, "decoder: $decoderName")
            }

            override fun onRenderedFirstFrame(
                eventTime: AnalyticsListener.EventTime,
                output: Any,
                renderTimeMs: Long,
            ) {
                Log.i(TAG, "first frame rendered")
            }

            /**
             * 渲染侧掉帧（送进 Surface 之后没赶上显示）。mpv 侧有
             * `frame-drop-count`，Media3 只能从这里拿，验证页显示在状态行。
             */
            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long,
            ) {
                droppedTotal += droppedFrames
                Log.i(TAG, "dropped +$droppedFrames / ${elapsedMs}ms（累计 $droppedTotal）")
            }
        })
    }

    /** A9：给 HTTP 源加 Basic 认证（必须在 [load] 之前调用）。 */
    fun setHttpCredentials(user: String, password: String) {
        val token = android.util.Base64.encodeToString(
            "$user:${password.orEmpty()}".toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP,
        )
        val headers = withDefaultUserAgent(
            listOf("Authorization" to "Basic $token"),
        )
        httpDataSource.setDefaultRequestProperties(headers.toMap())
        httpProbeHeaders = headers
    }

    /**
     * 源鉴权头（和播放链路同一套，必须在 [load] 之前调用）：
     * [DefaultHttpDataSource] 每次请求统一带上。缺了头源站会回一页 JSON 错误，
     * ExoPlayer 会报 PARSING_CONTAINER_UNSUPPORTED。
     *
     * 注意：[DefaultHttpDataSource.setDefaultRequestProperties] 是**整体替换**、不是合并
     * ——调用后默认请求头就等于 `headers`。因此它与 [setHttpCredentials] **互斥**：先后
     * 调用时后一次会把前一次整体盖掉（setHttpCredentials 只留一条 Authorization）。某源
     * 既要 Basic 认证、又要其它自定义头时，得拼成一次 [setHttpHeaders] 传入，别拆成两次。
     * 将来若再加单独的 setAuthToken 之类接口，也受同一约束（同样走整体替换）。
     */
    fun setHttpHeaders(headers: List<Pair<String, String>>) {
        if (headers.isEmpty()) return
        val effective = withDefaultUserAgent(headers)
        httpDataSource.setDefaultRequestProperties(effective.toMap())
        httpProbeHeaders = effective
    }

    override fun attach(surface: Surface, width: Int, height: Int) {
        // 把 SurfaceView 的 Surface 直接交给 ExoPlayer（裸 Surface 路径，没有视频
        // 缩放器）：解码帧直接铺满 SurfaceView，setVideoScalingMode 不参与缩放
        //（手机侧实测五档比例选项渲染相同）。因此画面比例由壳层给 SurfaceView
        // 定尺寸控制（与 TV 端 embedAspectRatio 同一做法）：壳层按目标比例把
        // SurfaceView 定尺寸并居中，多出的区域露出窗口黑底。
        // 注意不能改用 setVideoSurfaceView——那走缩放器的缩放路径，SurfaceView
        // 怎么变都只做等比适配 / 裁切，不会拉伸，强制比例无法实现。
        // 必须在主线程调（setVideoSurface 会碰 ExoPlayer 的 ApplicationLooper）。
        surfaceView = null
        currentSurface = surface
        player.setVideoScalingMode(resizeMode)
        player.setVideoSurface(surface)
        if (width > 0 && height > 0) assHandler.onSurfaceSizeChanged(width, height)
        Log.i(TAG, "attach surface ${width}x$height")
    }

    /**
     * 画面直出（裸 Surface）：[attach] 已把 Surface 交给 ExoPlayer，这里不消费
     * View 参数（保留是为了不用 setVideoSurfaceView——那会切回缩放器的缩放
     * 路径，SurfaceView 尺寸变化不生效）。强制 16:9 / 4:3 / 拉伸填满由手机 /
     * TV 壳层改 SurfaceView 尺寸实现（见 [attach]）。
     */
    fun attachView(view: SurfaceView) {
        // no-op：见上方说明。
    }

    /**
     * 映射到 Media3 缩放模式：Fill → SCALE_TO_FIT_WITH_CROPPING，其余 →
     * SCALE_TO_FIT。注意手机 / TV 的 attach 都走裸 Surface（没有缩放器），
     * 该模式不参与缩放——画面比例由壳层给 SurfaceView 定尺寸控制（见
     * [attach]）；映射保留给走缩放器的路径（setVideoSurfaceView）用。
     */
    override fun setAspect(keepAspect: Boolean, panscan: Float, aspectOverride: String) {
        val mode = if (panscan > 0f && keepAspect) {
            C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
        } else {
            C.VIDEO_SCALING_MODE_SCALE_TO_FIT
        }
        resizeMode = mode
        if (currentSurface != null) player.setVideoScalingMode(mode)
    }

    override fun detach() {
        player.clearVideoSurface()
        currentSurface = null
        surfaceView = null
    }

    override fun load(url: String, startPositionMs: Long) {
        currentUrl = url
        subtitles.clear()
        chapters = if (url.contains("://")) emptyList() else Mp4Chapters.parse(File(url))
        // 重新 load 后强制下一轮轮询重新上报 State / Tracks，重试与切集时
        // 轨道恢复 / 默认字幕才会再走一遍。
        lastState = null
        lastTracks = emptyList()
        videoAspect = null
        // 起播前探测容器旋转（tkhd Display Matrix）：与内核 / 解码器无关的权威旋转，
        // 供方向决策用（见 [recomputeVideoAspect]）。本地文件同步读（只取 moov 前部
        // 几 KB，与上面 Mp4Chapters 同口径）；网络源异步探，探不到 / 没赶上降级现状。
        containerRotation = null
        containerCodedWidth = 0
        containerCodedHeight = 0
        lastVideoWidth = 0
        lastVideoHeight = 0
        lastVideoPar = 1f
        lastVideoUnappliedRotation = 0
        if (url.contains("://")) {
            probeContainerRotationAsync(url)
        } else {
            applyContainerRotation(Mp4RotationProbe.probe(url))
        }
        // 起播位置前置：setMediaItem(item, startPositionMs) 让 ExoPlayer 从续播点
        // 起播（起点随源准备一并解析，首帧不会渲染续播点之前的内容），续播不再
        // 先闪 00:00 首帧再跳。与 reloadKeepingPosition 同一套机制。
        if (startPositionMs > 0) {
            player.setMediaItem(buildItem(url), startPositionMs)
        } else {
            player.setMediaItem(buildItem(url))
        }
        player.prepare()
        player.playWhenReady = true
    }

    /** 记下容器旋转探测结果；视频尺寸已知时立刻按新旋转重算显示比例。 */
    private fun applyContainerRotation(info: Mp4RotationProbe.Info) {
        containerRotation = info.rotationDegrees
        containerCodedWidth = info.codedWidth ?: 0
        containerCodedHeight = info.codedHeight ?: 0
        recomputeVideoAspect()
    }

    /** 网络源后台探测旋转：不阻塞 [load]，结果回来再重算显示比例。 */
    private fun probeContainerRotationAsync(url: String) {
        // 直链源没有自定义头时 httpProbeHeaders 为空，补统一 UA（与播放链路同口径），
        // 避免 HttpURLConnection 落回 Dalvik 默认 UA 被源站挡掉 / 误识别。
        val headers = withDefaultUserAgent(httpProbeHeaders)
        thread(name = "dv-rotation-probe", isDaemon = true) {
            val info = runCatching { Mp4RotationProbe.probe(url, headers) }.getOrNull() ?: return@thread
            applyContainerRotation(info)
        }
    }

    /**
     * 用「容器权威旋转 + 内核报的 VideoSize」重算显示比例。容器探到 90 / 270 旋转时
     * 按容器编码宽高 + 该旋转换算（不依赖解码器是否真转了画面）；否则维持内核自报的
     * unappliedRotationDegrees 口径。视频尺寸还没报时不动（等 [onVideoSizeChanged]）。
     */
    private fun recomputeVideoAspect() {
        if (lastVideoWidth <= 0 || lastVideoHeight <= 0) return
        val (width, height, rotation) = resolveVideoAspectInputs(
            containerRotation = containerRotation,
            containerCodedWidth = containerCodedWidth,
            containerCodedHeight = containerCodedHeight,
            reportedWidth = lastVideoWidth,
            reportedHeight = lastVideoHeight,
            reportedUnappliedRotation = lastVideoUnappliedRotation,
        )
        videoAspect = media3VideoAspect(width, height, lastVideoPar, rotation)
    }

    override fun play() {
        player.play()
    }

    override fun pause() {
        player.pause()
    }

    override fun togglePause() {
        if (player.playWhenReady) player.pause() else player.play()
    }

    override fun seekTo(positionMs: Long) {
        player.seekTo(positionMs.coerceAtLeast(0))
    }

    /** ExoPlayer 的 `volume` 就是 0–1 的线性倍数。 */
    override fun setVolume(scale: Float) {
        player.volume = scale.coerceIn(0f, 1f)
    }

    override fun setSpeed(speed: Float) {
        player.setPlaybackSpeed(speed)
    }

    override fun addSubtitle(path: String) {
        val mime = subtitleMime(path)
        Log.i(TAG, "addSubtitle $path mime=$mime")
        val uri = uriOf(path)
        // 内嵌 PGS 与外部 PGS 的 MIME 相同，用 label 把外挂轨标记出来，
        // reload 之后按 label 找回并强制选中。
        val label = path.substringAfterLast('/')
        subtitles += MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(mime)
            .setLabel(label)
            // Format.id 会带上它：壳层据此认出内核报出的外挂字幕轨（handoff
            // 保留外挂选择，面板也不重复合成行）。
            .setId(path)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        pendingSubtitleLabel = label
        reloadKeepingPosition()
    }

    /**
     * 选中刚加载的外部字幕轨，并把同类型的其它文本 group 置空，
     * 避免内嵌字幕继续叠加渲染。
     */
    private fun selectSubtitleByLabel(tracks: Tracks, label: String): Boolean {
        val target = tracks.groups.indexOfLast { group ->
            group.type == C.TRACK_TYPE_TEXT &&
                (0 until group.length).any { group.getTrackFormat(it).label == label }
        }
        if (target < 0) {
            Log.i(TAG, "外部字幕轨还没出现 label=$label")
            return false
        }
        val builder = player.trackSelectionParameters.buildUpon()
        tracks.groups.forEachIndexed { index, group ->
            if (group.type != C.TRACK_TYPE_TEXT) return@forEachIndexed
            val indices = if (index == target) listOf(0) else emptyList()
            builder.addOverride(TrackSelectionOverride(group.mediaTrackGroup, indices))
        }
        player.trackSelectionParameters = builder.build()
        Log.i(TAG, "选中外部字幕 group=$target label=$label")
        return true
    }

    override fun selectTrack(kind: TrackKind, trackId: String) {
        if (kind == TrackKind.SUB && trackId == "no") {
            // 字幕面板的「关」行：关闭文本轨，别把 "no" 当 group 下标吞掉。
            // clearOverridesOfType 别漏：之前选轨留下的 override 会盖过「禁用文本轨」。
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            return
        }
        val parts = trackId.split(':')
        val groupIndex = parts.getOrNull(1)?.toIntOrNull() ?: return
        val trackIndex = parts.getOrNull(2)?.toIntOrNull() ?: return
        val group = player.currentTracks.groups.getOrNull(groupIndex) ?: return
        val expected = when (kind) {
            TrackKind.VIDEO -> C.TRACK_TYPE_VIDEO
            TrackKind.AUDIO -> C.TRACK_TYPE_AUDIO
            TrackKind.SUB -> C.TRACK_TYPE_TEXT
        }
        if (group.type != expected) return
        val override = TrackSelectionOverride(group.mediaTrackGroup, trackIndex)
        val builder = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(override)
        if (kind == TrackKind.SUB) builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
        player.trackSelectionParameters = builder.build()
    }

    override fun state(): PlaybackState {
        val duration = player.duration
        val position = player.currentPosition.coerceAtLeast(0)
        return PlaybackState(
            positionMs = position,
            durationMs = if (duration == C.TIME_UNSET || duration < 0) 0 else duration,
            paused = !player.playWhenReady,
            speed = player.playbackParameters.speed,
            ended = player.playbackState == Player.STATE_ENDED,
            // 暂停时 ExoPlayer 也可能停在 STATE_BUFFERING（起播前暂停 / 暂停中 seek
            // 到未缓冲处），这时画面是暂停的，不该报「正在缓冲」。
            buffering = player.playbackState == Player.STATE_BUFFERING && player.playWhenReady,
            // READY 才表示起播完成；直播 HLS 的 duration 是 TIME_UNSET，只能看这个。
            started = player.playbackState == Player.STATE_READY ||
                player.playbackState == Player.STATE_ENDED,
            // ExoPlayer 只给缓存到的位置，没有「字节 / 秒」；速度条留给 mpv 显示。
            bufferedMs = player.bufferedPosition.coerceAtLeast(position),
            videoAspect = videoAspect,
        )
    }

    override fun tracks(): List<TrackInfo> {
        val out = mutableListOf<TrackInfo>()
        val externalIds = subtitles.mapNotNull { it.id }.toSet()
        player.currentTracks.groups.forEachIndexed { groupIndex, group ->
            val kind = when (group.type) {
                C.TRACK_TYPE_VIDEO -> TrackKind.VIDEO
                C.TRACK_TYPE_AUDIO -> TrackKind.AUDIO
                C.TRACK_TYPE_TEXT -> TrackKind.SUB
                else -> return@forEachIndexed
            }
            for (trackIndex in 0 until group.length) {
                val format = group.getTrackFormat(trackIndex)
                val externalId = format.id?.takeIf { it in externalIds }
                out += TrackInfo(
                    id = "${group.type}:$groupIndex:$trackIndex",
                    kind = kind,
                    title = format.label
                        ?: format.language
                        ?: "${kindLabel(kind)} $trackIndex",
                    language = format.language,
                    // 调试页用：字幕轨没有 codecs，退回显示 MIME，便于核对外部字幕类型。
                    codec = format.codecs ?: format.sampleMimeType ?: format.id,
                    selected = group.isTrackSelected(trackIndex),
                    external = externalId != null,
                    externalFilename = externalId,
                )
            }
        }
        return out
    }

    /** 把 ass-media 的叠层 View 挂到 Media3 的 SubtitleView 里（重复调用幂等）。 */
    fun attachAssSubtitleView(subtitleView: SubtitleView) {
        if (subtitleView.findViewWithTag<android.view.View>(ASS_MEDIA_VIEW_TAG) != null) return
        val view = AssSubtitleView(subtitleView.context, assHandler)
        view.tag = ASS_MEDIA_VIEW_TAG
        view.isClickable = false
        view.isFocusable = false
        // 与 Wholphin PlaybackPage 一致：FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, gravity=CENTER)
        subtitleView.addView(
            view,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                android.view.Gravity.CENTER,
            ),
        )
    }

    /**
     * ExoPlayer 1.11 不解析 MP4 章节，这里自己读 `moov/udta/chpl`（见 [Mp4Chapters]）。
     * 网络 URL 暂不解析。
     */
    override fun chapters(): List<ChapterInfo> = chapters

    /** 本地文件的章节缓存；`load` 时刷新。 */
    private var chapters: List<ChapterInfo> = emptyList()

    override fun hardwareDecode(): Boolean? {
        val name = decoderName?.lowercase() ?: return null
        // 平台软解器一般是 OMX.google.* / c2.android.*；其余当硬解。
        val software = name.startsWith("omx.google.") ||
            name.startsWith("c2.android.") ||
            name.startsWith("c2.google.") ||
            name.contains("software")
        return !software
    }

    /**
     * 实际输出标签（信息层用）：
     * - 视频：`videoFormat` 的 MIME / colorTransfer（DV / HDR10 / HLG / SDR）；
     *   Media3 不解 DV 元数据，走平台解码器直接交给显示端。
     * - 音频：当前选中音轨编码 + 按输出设备能力判断直通 / 解码（与 AudioSink
     *   的旁路判断同源：`AudioCapabilities.isPassthroughPlaybackSupported`）。
     */
    override fun outputInfo(): OutputInfo? {
        val video = videoOutputLabel()
        val audio = audioOutputLabel()
        return if (video == null && audio == null) null else OutputInfo(video = video, audio = audio)
    }

    private fun videoOutputLabel(): String? {
        val format = videoFormat ?: return null
        val transfer = format.colorInfo?.colorTransfer
        val dv = DolbyVisionFormats.sourceInfo(format)
        return when {
            dv != null -> {
                val profile = dv.profile
                val tag = if (profile != null) "DV P$profile" else "DV"
                when {
                    // 没有该 profile 的 DV 显示 / 解码能力：平台只解 BL，别把文件声称的
                    // Dolby Vision 当实际输出。
                    profile != null && !displayHdr.canOutputDv(profile) -> "$tag → 只播 BL"
                    profile == null && !displayHdr.dvCapable -> "$tag → 只播 BL"
                    !hdrPassthrough -> "$tag → SDR"
                    profile != null -> "$tag 直出"
                    else -> "Dolby Vision"
                }
            }
            transfer == C.COLOR_TRANSFER_ST2084 ->
                if (hdrPassthrough && displayHdr.hdr10Capable) "HDR10" else "HDR10 → SDR"
            transfer == C.COLOR_TRANSFER_HLG ->
                if (hdrPassthrough && displayHdr.hlgCapable) "HLG" else "HLG → SDR"
            else -> "SDR"
        }
    }

    private fun audioOutputLabel(): String? {
        val tracks = player.currentTracks
        val group = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO } ?: return null
        val index = (0 until group.length).firstOrNull { group.isTrackSelected(it) } ?: return null
        val format = group.getTrackFormat(index)
        val raw = format.sampleMimeType ?: format.codecs ?: return null
        val name = when (raw) {
            MimeTypes.AUDIO_AC3 -> "AC3"
            MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "EAC3"
            MimeTypes.AUDIO_DTS -> "DTS"
            MimeTypes.AUDIO_DTS_HD -> "DTS-HD"
            MimeTypes.AUDIO_TRUEHD -> "TrueHD"
            MimeTypes.AUDIO_AAC -> "AAC"
            MimeTypes.AUDIO_FLAC -> "FLAC"
            MimeTypes.AUDIO_OPUS -> "Opus"
            else -> AudioPassthrough.prettyCodec(raw.substringAfter('/'))
        }
        val passthrough = audioPassthrough && runCatching {
            AudioCapabilities.getCapabilities(appContext).isPassthroughPlaybackSupported(format)
        }.getOrDefault(false)
        return if (passthrough) "$name 直通" else "$name 解码"
    }

    override fun setListener(listener: PlayerEngine.Listener?) {
        this.listener = listener
        if (listener != null && !polling) {
            polling = true
            // 轮询在引擎调用线程上跑（专用模式 = media3-app）：state / tracks
            // 是 ExoPlayer getter，有应用线程校验。
            commandHandler.post(tick)
        }
    }

    /**
     * 释放内核。必须在 [commandHandler] 的线程调用：assHandler.release
     * （removeListener）与 player.release 都有应用线程校验，且 release 同步
     * 阻塞等渲染器收尾（最长 500ms）——专用模式该等待发生在 media3-app
     * 线程，不占主线程；默认模式即主线程（与接入前一致）。
     */
    override fun close() {
        polling = false
        commandHandler.removeCallbacks(tick)
        subtitles.clear()
        runCatching { assHandler.release() }
        // release 抛错（ExoPlayer 设计为安全，概率极低）也必退专用线程：
        // 否则 media3-app 线程残留，随会话重建每次异常积一条（会话层
        // runCatching 保流程不断，影响仅线程泄漏）。finally 兜底。
        try {
            player.release()
        } finally {
            // 专用线程在 release 完成后退出（quitSafely：先排空已投递的消息，
            // release 之后到达的都是 no-op）；不关会随会话重建泄漏线程。
            appThread?.quitSafely()
        }
    }

    private fun reloadKeepingPosition() {
        val url = currentUrl ?: return
        val position = player.currentPosition
        val wasPlaying = player.playWhenReady
        // reload 会回到默认轨道，记下当前音轨，prepare 之后恢复。
        val audio = tracks().firstOrNull { it.kind == TrackKind.AUDIO && it.selected }
        player.setMediaItem(buildItem(url), position)
        player.prepare()
        player.playWhenReady = wasPlaying
        if (audio != null) {
            // 轨道还没就绪，等 onTracksChanged 再恢复。
            pendingAudioRestore = audio.id
        }
    }

    private fun buildItem(url: String): MediaItem =
        MediaItem.Builder()
            .setUri(uriOf(url))
            .apply { if (subtitles.isNotEmpty()) setSubtitleConfigurations(subtitles) }
            .build()

    private fun uriOf(path: String): Uri =
        if (path.contains("://")) Uri.parse(path) else Uri.fromFile(File(path))

    private fun subtitleMime(path: String): String = when (path.substringAfterLast('.').lowercase()) {
        "srt" -> MimeTypes.APPLICATION_SUBRIP
        "ass", "ssa" -> MimeTypes.TEXT_SSA
        "vtt" -> MimeTypes.TEXT_VTT
        "ttml", "xml" -> MimeTypes.APPLICATION_TTML
        // PGS 是位图字幕，Media3 用 media3-extractor 的 PgsParser 解析。
        "sup" -> MimeTypes.APPLICATION_PGS
        else -> MimeTypes.APPLICATION_SUBRIP
    }

    private fun kindLabel(kind: TrackKind): String = when (kind) {
        TrackKind.VIDEO -> "视频"
        TrackKind.AUDIO -> "音轨"
        TrackKind.SUB -> "字幕"
    }

    private fun playbackStateName(state: Int): String = when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> state.toString()
    }

    private companion object {
        const val ASS_MEDIA_VIEW_TAG = "dv_ass_media_subtitle_view"
        const val TAG = "DvMedia3"
    }
}

/**
 * Media3 `VideoSize` → 显示宽高比（已按 PAR / 旋转换算，如 2.39 宽银幕、
 * 90° 旋转的竖屏短剧）。宽高非法时返回 null；壳层按它给 SurfaceView 定尺寸
 * （和 mpv embed 同一口径），手机会话经 `PlaybackState.videoAspect` 上报、
 * 播放页拿它选方向。
 */
internal fun media3VideoAspect(
    width: Int,
    height: Int,
    pixelWidthHeightRatio: Float,
    rotationDegrees: Int,
): Float? {
    if (width <= 0 || height <= 0) return null
    val par = pixelWidthHeightRatio.takeIf { it.isFinite() && it > 0f } ?: 1f
    val rotated = ((rotationDegrees % 180) + 180) % 180 == 90
    val aspect = if (rotated) {
        height.toFloat() / (width * par)
    } else {
        (width * par) / height
    }
    return aspect.takeIf { it.isFinite() && it > 0f }
}

/**
 * 显示比例换算的入参决策（纯函数，可单测）：容器权威旋转（[Mp4RotationProbe] 探测
 * tkhd 得到）优先于内核自报的 unappliedRotationDegrees。
 *
 * 背景：部分 Android 9 设备的解码器不兑现 `KEY_ROTATION`，ExoPlayer 又误报
 * unappliedRotationDegrees=0，竖屏旋转片源被报成横屏尺寸。容器 tkhd 的旋转与解码器
 * 行为无关，探到 90 / 270 且容器编码宽高可用时就按「容器编码宽高 + 该旋转」换算——
 * 不管解码器实际有没有转画面，算出的显示比例都是内容本来的方向；也避免在已旋转的
 * VideoSize 上二次旋转。
 *
 * 容器没探到旋转（null）、非 90 / 270（0 / 180 不改变横竖）、或探到旋转但编码宽高
 * 缺失时，维持内核自报口径，行为与接入前一致——编码宽高缺失时无法区分解码器是否
 * 真旋转，叠加容器旋转会在正常旋转的设备上二次旋转，故不猜。
 *
 * @return (宽, 高, 旋转角) 三元组，交给 [media3VideoAspect] 换算。
 */
internal fun resolveVideoAspectInputs(
    containerRotation: Int?,
    containerCodedWidth: Int,
    containerCodedHeight: Int,
    reportedWidth: Int,
    reportedHeight: Int,
    reportedUnappliedRotation: Int,
): Triple<Int, Int, Int> {
    val rotation = containerRotation
    val oddQuarterTurn = rotation != null && ((rotation % 180) + 180) % 180 == 90
    if (oddQuarterTurn && containerCodedWidth > 0 && containerCodedHeight > 0) {
        // 容器编码宽高可用时按它换算（与解码器是否旋转无关）。
        return Triple(containerCodedWidth, containerCodedHeight, rotation!!)
    }
    // 编码宽高缺失时维持内核自报口径：无法区分解码器是否真旋转了，正常旋转的设备
    // reported 已是旋转后尺寸、unapplied=0，再叠加容器旋转会二次旋转把竖屏误判横屏；
    // 维持自报与接入前一致，不引入新误判面。
    return Triple(reportedWidth, reportedHeight, reportedUnappliedRotation)
}

/**
 * 禁止音频直通的 AudioSink 包装：用户关掉「音频直通」时，让压缩格式
 * （AC3 / EAC3 / DTS / DTS-HD / TrueHD）不再旁路直通，强制 MediaCodec 解码。
 *
 * Media3 的旁路判定在 `MediaCodecAudioRenderer.shouldUseBypass` →
 * `AudioSink.supportsFormat`；sink 自带的 AudioCapabilities 会随输出设备
 * 热更新（AudioCapabilitiesReceiver），没法在构造时关掉，所以包一层最直接。
 */
@UnstableApi
private class DecodeOnlyAudioSink(delegate: AudioSink) : ForwardingAudioSink(delegate) {

    override fun supportsFormat(format: Format): Boolean =
        if (isCompressedAudio(format)) false else super.supportsFormat(format)

    override fun getFormatSupport(format: Format): Int {
        val support = super.getFormatSupport(format)
        return if (isCompressedAudio(format) && support == AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY) {
            AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING
        } else {
            support
        }
    }

    private fun isCompressedAudio(format: Format): Boolean = when (format.sampleMimeType) {
        MimeTypes.AUDIO_AC3,
        MimeTypes.AUDIO_E_AC3,
        MimeTypes.AUDIO_E_AC3_JOC,
        MimeTypes.AUDIO_DTS,
        MimeTypes.AUDIO_DTS_HD,
        MimeTypes.AUDIO_TRUEHD,
        -> true
        else -> false
    }
}
