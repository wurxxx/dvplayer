package com.dvplayer.player.media3

import android.content.Context
import android.net.Uri
import android.os.Handler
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
import com.dvplayer.player.AudioPassthrough
import com.dvplayer.player.CacheBudget
import com.dvplayer.player.ChapterInfo
import com.dvplayer.player.DisplayHdr
import com.dvplayer.player.DisplayHdrProbe
import com.dvplayer.player.EngineId
import com.dvplayer.player.HdrType
import com.dvplayer.player.OutputInfo
import com.dvplayer.player.PlaybackState
import com.dvplayer.player.PlayerEngine
import com.dvplayer.player.PlayerEvent
import com.dvplayer.player.TrackInfo
import com.dvplayer.player.TrackKind
import java.io.File
import java.util.ArrayList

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
) : PlayerEngine {

    override val id: EngineId = EngineId.MEDIA3

    private val appContext = context.applicationContext

    /** 显示端能力快照（懒加载一次）；拿不到时全按未知，标签保守降级。 */
    private val displayHdr: DisplayHdr by lazy {
        runCatching { DisplayHdrProbe.probe(appContext) }.getOrElse { DisplayHdr() }
    }

    /**
     * HTTP(S) 数据源。WebDAV / 局域网 NAS 需要认证时把 Authorization 头挂在
     * 这里；否则 Media3 只能播匿名可读的地址（mpv 走 `http-header-fields`）。
     */
    private val httpDataSource = DefaultHttpDataSource.Factory()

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
    private val renderersFactory: DefaultRenderersFactory =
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

    private val player: ExoPlayer = ExoPlayer.Builder(context)
        .setRenderersFactory(renderersFactory)
        .setTrackSelector(trackSelector)
        // 裸 .sup 需要自己的解析器；其余格式仍交给 Media3 默认实现。
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(dataSourceFactory)
                .setSubtitleParserFactory(DvSubtitleParserFactory()),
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
    private val mainHandler = Handler(Looper.getMainLooper())

    private var listener: PlayerEngine.Listener? = null
    private var surfaceView: SurfaceView? = null
    /** 当前交给 ExoPlayer 的 Surface（与壳层 SurfaceView 绑定），用于判断是否已 attach。 */
    private var currentSurface: Surface? = null

    /** 画面裁切模式；[attachView] 之后要重新套一次（换 Surface 会丢）。 */
    private var resizeMode: Int = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
    private var currentUrl: String? = null
    private val subtitles = mutableListOf<MediaItem.SubtitleConfiguration>()
    private var lastState: PlaybackState? = null
    private var lastTracks: List<TrackInfo> = emptyList()
    private var polling = false

    /** 最近一次视频显示比例（含 PAR / 旋转）；还没拿到视频参数时为 null。 */
    private var videoAspect: Float? = null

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
     * 视频尺寸（像素）。解码输出交给 Surface，由 `setVideoScalingMode` 决定
     * 等比自适应还是裁切，壳层不再按这个比例收窄 View。这里只用于横竖屏判断。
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
            mainHandler.postDelayed(this, 250)
        }
    }

    init {
        if (effectiveBufferBytes != bufferBytes) {
            val mb = 1024L * 1024L
            Log.i(
                TAG,
                "缓冲预算：请求 ${bufferBytes / mb}MB → 按堆上限封顶 ${effectiveBufferBytes / mb}MB" +
                    "（maxHeap ${Runtime.getRuntime().maxMemory() / mb}MB）",
            )
        }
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
                    videoAspect = media3VideoAspect(
                        width = videoSize.width,
                        height = videoSize.height,
                        pixelWidthHeightRatio = videoSize.pixelWidthHeightRatio,
                        rotationDegrees = videoSize.unappliedRotationDegrees,
                    )
                    onVideoSize?.invoke(videoSize.width, videoSize.height)
                }
            }

            override fun onCues(cueGroup: CueGroup) {
                if (cueGroup.cues.size != lastCueCount) {
                    lastCueCount = cueGroup.cues.size
                    val bitmaps = cueGroup.cues.count { it.bitmap != null }
                    val texts = cueGroup.cues.count { !it.text.isNullOrEmpty() }
                    debugCue = "cue ${cueGroup.cues.size} 位图 $bitmaps 文本 $texts"
                    Log.i(TAG, "onCues $debugCue")
                }
                onCues?.invoke(cueGroup)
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
        httpDataSource.setDefaultRequestProperties(mapOf("Authorization" to "Basic $token"))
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
        httpDataSource.setDefaultRequestProperties(headers.toMap())
    }

    override fun attach(surface: Surface, width: Int, height: Int) {
        // 直接把 SurfaceView 的 Surface 交给 ExoPlayer：默认缩放按 Surface 尺寸等比
        // 居中并保留黑边（和 mpv VO 一样），壳层按目标比例缩 SurfaceView 就能强制
        // 16:9 / 4:3 / 拉伸填满。注意不能改用 setVideoSurfaceView——那走 TextureView
        // 缩放，SurfaceView 怎么变都只是画面裁切 / letterbox，不会拉伸。
        // 必须在主线程调（setVideoSurface 会碰 ExoPlayer 的 ApplicationLooper）。
        surfaceView = null
        currentSurface = surface
        player.setVideoScalingMode(resizeMode)
        player.setVideoSurface(surface)
        Log.i(TAG, "attach surface ${width}x$height")
    }

    /**
     * 画面比例：Media3 内核不做比例缩放（[setAspect] 只映射裁切），
     * 强制 16:9 / 4:3 / 拉伸填满由 TV 壳层改 SurfaceView 尺寸实现。
     */
    fun attachView(view: SurfaceView) {
        // 画面走 [attach] 的裸 Surface，不再用 setVideoSurfaceView（它会把
        // 缩放模式切回适配 TextureView 的行为，SurfaceView 尺寸变化不生效）。
    }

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

    override fun load(url: String) {
        currentUrl = url
        subtitles.clear()
        chapters = if (url.contains("://")) emptyList() else Mp4Chapters.parse(File(url))
        // 重新 load 后强制下一轮轮询重新上报 State / Tracks，重试与切集时
        // 轨道恢复 / 默认字幕才会再走一遍。
        lastState = null
        lastTracks = emptyList()
        videoAspect = null
        player.setMediaItem(buildItem(url))
        player.prepare()
        player.playWhenReady = true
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
            mainHandler.post(tick)
        }
    }

    override fun close() {
        polling = false
        mainHandler.removeCallbacks(tick)
        subtitles.clear()
        player.release()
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
        const val TAG = "DvMedia3"
    }
}

/**
 * Media3 `VideoSize` → 显示宽高比（已按 PAR / 旋转换算，如 2.39 宽银幕）。
 * 宽高非法时返回 null；TV 壳层按它给 SurfaceView 定尺寸（和 mpv embed 同一口径）。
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
