package com.dvplayer.player

import android.view.Surface

/**
 * 两个内核（mpv / Media3）共用的播放器契约（A4「引擎契约」）。
 *
 * 壳层只依赖这个接口，A7 的「按能力路由 / 切换内核 / 重播」才有一个统一的落点。
 * 约定：
 * - 所有方法可以从主线程调用；实现内部自己排队，不阻塞调用方。
 * - [state] / [tracks] / [chapters] 是快照，随时可读。
 * - 时间单位统一毫秒。
 */
interface PlayerEngine : AutoCloseable {

    val id: EngineId

    /**
     * 引擎命令 / 状态读取必须投递到的线程（[android.os.Handler]）；null 表示
     * 壳层可以走自己的命令线程。
     *
     * Media3（ExoPlayer）只允许在它的 application looper 线程访问（线程校验
     * 不过会抛 IllegalStateException，release 还同步阻塞最长 500ms）：
     * 专用线程开关打开时是 media3-app 线程，否则是主线程。mpv 的同步调用攥
     * libmpv 核心锁，返回 null 让壳层走命令守护线程（内核活锁时不吊死调用方）。
     * [close] 同样必须在该线程调用（removeListener / release 有线程校验）。
     */
    val commandHandler: android.os.Handler? get() = null

    /** 把 Surface 交给内核；可以重复调用（Surface 重建）。 */
    fun attach(surface: Surface, width: Int, height: Int)

    fun detach()

    /**
     * 起播一个地址（本地路径或 URL）。
     *
     * [startPositionMs] 是起播位置（毫秒）：内核应直接从该位置起播，首帧不得渲染
     * 它之前的内容——续播靠它消掉「先闪 00:00 首帧再跳到续播点」的闪烁（mpv 用
     * `start` 选项在打开文件时定位，Media3 用 setMediaItem 的起点参数）。
     * 0 = 从头起播。实现必须在打开流之前接受该位置；做不到时忽略即可（调用方
     * 仍有起播后补 seek 的兜底）。
     */
    fun load(url: String, startPositionMs: Long = 0)

    fun play()

    fun pause()

    fun togglePause()

    fun seekTo(positionMs: Long)

    fun setSpeed(speed: Float)

    /**
     * 内核输出音量，1f 为原始音量。只用于 duck（导航播报 / 来电时压低），
     * 系统媒体音量仍由 AudioManager 管，两者相乘。
     */
    fun setVolume(scale: Float)

    /** 加载外部字幕并选中（mpv: sub-add；Media3: 重新装载字幕配置）。 */
    fun addSubtitle(path: String)

    fun selectTrack(kind: TrackKind, id: String)

    fun state(): PlaybackState

    fun tracks(): List<TrackInfo>

    fun chapters(): List<ChapterInfo>

    /**
     * 光盘标题表（原盘）：mpv `edition-list` 经 [DiscEditions] 解析的结果；
     * 非盘片源、内核还没解析出标题表时返回空列表。
     */
    fun discTitles(): List<DiscTitle> = emptyList()

    /** 当前标题在 [discTitles] 里的索引；-1 = 未知 / 非盘片源。 */
    fun currentDiscEdition(): Int = -1

    /** 切到光盘标题 [index]（[discTitles] 里的索引；菜单项也在表里）。 */
    fun switchDiscTitle(index: Int) {}

    /**
     * 盘内菜单模式：开启后光盘按「进盘菜单」打开（对齐桌面端 HDMV 语义）；
     * 只对 load 之前的设置生效（内核打开光盘时读它）。无菜单 / BD-J 无 Java
     * 环境时内核自动回落直接播正片。
     */
    fun setDiscMenuMode(enabled: Boolean) {}

    /** 盘内菜单当前是否可见（键转发与进度抑制用；非盘片源恒 false）。 */
    fun discMenuActive(): Boolean = false

    /** 盘内菜单导航（HDMV 按钮）：up / down / left / right / select / prev。 */
    fun discNav(action: String) {}

    /**
     * 内核报的视频尺寸（宽 x 高，解码帧尺寸）；还没解出来时返回 null。
     * 播放页拿它决定横屏 / 竖屏，Media3 自己会报，mpv 读容器属性。
     */
    fun videoSize(): Pair<Int, Int>? = null

    /**
     * 画面比例交给内核处理，和 Mac 端一致：
     *
     * - [keepAspect]：保持宽高比。false 时拉伸铺满（会变形）。
     * - [panscan]：0..1，裁切量。1 是把画面放大到填满一个方向、裁掉黑边。
     * - [aspectOverride]：强制比例（"16:9" / "4:3"）；空串表示不覆盖。
     *
     * 播放页的视频区始终是整屏，由内核按内容比例居中 —— 这样无论屏幕多宽，
     * 至少有一边贴满，黑边只来自内容本身。若播放页自己按帧比例收窄容器，
     * 手机这类超宽屏会先留一圈左右黑边，内核再留上下黑边，就成了四周黑。
     */
    fun setAspect(keepAspect: Boolean, panscan: Float, aspectOverride: String) {}

    /**
     * 当前是不是硬件解码（规格行的 HW / SW）。
     * 内核还没解出画面、或这个内核没有这个概念时返回 null。
     */
    fun hardwareDecode(): Boolean? = null

    /**
     * 内核此刻的实际输出（播放页信息层 / 规格 chips 用）：实际动态范围与音频
     * 输出（直通 / 解码）。拿不到或还没解出参数时返回 null 或字段为 null。
     */
    fun outputInfo(): OutputInfo? = null

    fun setListener(listener: Listener?)

    fun interface Listener {
        /** 状态 / 轨道有变化时回调；实现可以按自己的节奏推送。 */
        fun onPlayerEvent(event: PlayerEvent)
    }
}

/** 内核实际输出快照（见 [PlayerEngine.outputInfo]）。 */
data class OutputInfo(
    /** 实际视频输出，如 `HDR10` / `DV P8 → HDR10` / `HLG → SDR` / `SDR`。 */
    val video: String? = null,
    /** 实际音频输出，如 `EAC3 直通` / `EAC3 解码 · 5.1`。 */
    val audio: String? = null,
)

enum class EngineId { MPV, MEDIA3 }

enum class TrackKind { VIDEO, AUDIO, SUB }

data class TrackInfo(
    val id: String,
    val kind: TrackKind,
    val title: String,
    val language: String? = null,
    val codec: String? = null,
    val selected: Boolean = false,
    val external: Boolean = false,
    /**
     * 外挂轨的来源文件名 / 地址（mpv `track-list/N/external-filename`）。
     * 壳层拿它把 sub-add 进去的外挂字幕和服务端字幕表对上，避免面板重复行。
     * 内核没报时为 null。
     */
    val externalFilename: String? = null,
)

data class ChapterInfo(
    val index: Int,
    val title: String,
    val startMs: Long,
)

data class PlaybackState(
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val paused: Boolean = true,
    val speed: Float = 1f,
    val ended: Boolean = false,
    /** 内核正在等缓存 / 缓冲（mpv `paused-for-cache`、Media3 `STATE_BUFFERING`）。 */
    val buffering: Boolean = false,
    /**
     * 内核已经起播（Media3 进入 `STATE_READY` / mpv 播放位置开始推进）。
     * 用来判定打开阶段结束：直播等无时长流 `durationMs` 恒为 0，不能靠时长。
     */
    val started: Boolean = false,
    /** demuxer 缓存到的位置（毫秒）；0 = 未知或本地文件已经没有缓冲。 */
    val bufferedMs: Long = 0,
    /** 网络缓存 / 下载速度（字节每秒）；0 = 没在缓冲（本地文件或已缓存完）。 */
    val cacheSpeedBps: Long = 0,
    /**
     * 视频显示宽高比（已按 PAR / 旋转换算成显示形状，如 2.39 宽银幕）；
     * 还没有视频参数时为 null。mpv 读 `video-out-params/aspect`（含旋转）。
     */
    val videoAspect: Float? = null,
) {
    val hasMedia: Boolean get() = durationMs > 0
}

sealed interface PlayerEvent {
    data class State(val state: PlaybackState) : PlayerEvent
    data class Tracks(val tracks: List<TrackInfo>) : PlayerEvent
    data class Error(val message: String) : PlayerEvent
    data class Log(val line: String) : PlayerEvent
}
