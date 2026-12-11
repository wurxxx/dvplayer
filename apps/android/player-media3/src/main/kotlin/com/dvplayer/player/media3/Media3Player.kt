package com.dvplayer.player.media3

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.SurfaceView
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
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.dvplayer.player.ChapterInfo
import com.dvplayer.player.EngineId
import com.dvplayer.player.PlaybackState
import com.dvplayer.player.PlayerEngine
import com.dvplayer.player.PlayerEvent
import com.dvplayer.player.TrackInfo
import com.dvplayer.player.TrackKind
import java.io.File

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
     */
    bufferBytes: Long = 512L * 1024 * 1024,
) : PlayerEngine {

    override val id: EngineId = EngineId.MEDIA3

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

    private val player: ExoPlayer = ExoPlayer.Builder(context)
        // 裸 .sup 需要自己的解析器；其余格式仍交给 Media3 默认实现。
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(dataSourceFactory)
                .setSubtitleParserFactory(DvSubtitleParserFactory()),
        )
        // 缓冲预算跟着「缓存时长 × 码率」估算走（见 bufferBytes）。
        // 这个 API 以字节为单位收 Int，最大只到约 2 GB，超过的部分压回上限。
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setTargetBufferBytes(bufferBytes.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt())
                .build(),
        )
        .build()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var listener: PlayerEngine.Listener? = null
    private var surfaceView: SurfaceView? = null

    /** 画面裁切模式；[attachView] 之后要重新套一次（换 Surface 会丢）。 */
    private var resizeMode: Int = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
    private var currentUrl: String? = null
    private val subtitles = mutableListOf<MediaItem.SubtitleConfiguration>()
    private var lastState: PlaybackState? = null
    private var lastTracks: List<TrackInfo> = emptyList()
    private var polling = false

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
    @Volatile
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
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "playback error", error)
                listener?.onPlayerEvent(PlayerEvent.Error(error.errorCodeName))
            }

            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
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
        // ExoPlayer 需要 View 才能正确处理屏幕旋转 / 尺寸变化；这里由
        // [attachView] 传入 SurfaceView，保持与 mpv 的 attach 语义一致。
        Log.i(TAG, "attach surface ${width}x$height（用 attachView 接管画面）")
    }

    /** SurfaceView 交给 ExoPlayer；它自己管理 Surface 生命周期。 */
    fun attachView(view: SurfaceView) {
        surfaceView = view
        player.setVideoSurfaceView(view)
        player.setVideoScalingMode(resizeMode)
    }

    /**
     * 画面比例。Media3 的缩放模式只有「保持比例」和「保持比例 + 裁切」两种，
     * 没有拉伸，也没有强制比例：这两种模式在 Media3 上退化为适应。
     * DV 走 mpv，HDR10+ 片源和手动切内核会走这里。
     */
    override fun setAspect(keepAspect: Boolean, panscan: Float, aspectOverride: String) {
        val mode = if (panscan > 0f && keepAspect) {
            C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
        } else {
            C.VIDEO_SCALING_MODE_SCALE_TO_FIT
        }
        resizeMode = mode
        surfaceView?.let { player.setVideoScalingMode(mode) }
    }

    override fun detach() {
        surfaceView?.let { player.clearVideoSurfaceView(it) }
        surfaceView = null
    }

    override fun load(url: String) {
        currentUrl = url
        subtitles.clear()
        chapters = if (url.contains("://")) emptyList() else Mp4Chapters.parse(File(url))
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
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(override)
            .build()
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
            // ExoPlayer 只给缓存到的位置，没有「字节 / 秒」；速度条留给 mpv 显示。
            bufferedMs = player.bufferedPosition.coerceAtLeast(position),
        )
    }

    override fun tracks(): List<TrackInfo> {
        val out = mutableListOf<TrackInfo>()
        player.currentTracks.groups.forEachIndexed { groupIndex, group ->
            val kind = when (group.type) {
                C.TRACK_TYPE_VIDEO -> TrackKind.VIDEO
                C.TRACK_TYPE_AUDIO -> TrackKind.AUDIO
                C.TRACK_TYPE_TEXT -> TrackKind.SUB
                else -> return@forEachIndexed
            }
            for (trackIndex in 0 until group.length) {
                val format = group.getTrackFormat(trackIndex)
                out += TrackInfo(
                    id = "${group.type}:$groupIndex:$trackIndex",
                    kind = kind,
                    title = format.label
                        ?: format.language
                        ?: "${kindLabel(kind)} $trackIndex",
                    language = format.language,
                    // 调试页用：字幕轨没有 codecs，退回显示 MIME，便于核对外部字幕类型。
                    codec = format.codecs ?: format.id ?: format.sampleMimeType,
                    selected = group.isTrackSelected(trackIndex),
                    external = false,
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

    private companion object {
        const val TAG = "DvMedia3"
    }
}
