package com.dvplayer.app.tv

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.SubtitleView
import com.dvplayer.core.HttpHeader
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.DvUserAgent
import com.dvplayer.core.MediaInfo
import com.dvplayer.core.MediaItem
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.PlaySource
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DvRepoHolder
import com.dvplayer.data.DvRepository
import com.dvplayer.data.NextEpisodePrefetch
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.PlayerTitles
import com.dvplayer.data.childrenAll
import com.dvplayer.design.DvTheme
import com.dvplayer.player.DecodeMode
import com.dvplayer.player.DisplayHdrProbe
import com.dvplayer.player.DolbyVisionProbe
import com.dvplayer.player.EngineId
import com.dvplayer.player.MatroskaProbe
import com.dvplayer.player.PlaybackMemory
import com.dvplayer.player.TrackKind
import com.dvplayer.player.TvRoutePolicy
import com.dvplayer.player.VideoDecoderProbe
import com.dvplayer.ui.tv.LocalDvRepo
import com.dvplayer.ui.tv.TvBackExitGate
import com.dvplayer.ui.tv.TvDensityScale
import com.dvplayer.ui.tv.TvDiscTitle
import com.dvplayer.ui.tv.TvEpisode
import com.dvplayer.ui.tv.TvExitHint
import com.dvplayer.ui.tv.TvPlaybackScreen
import com.dvplayer.ui.tv.TvPlaybackSettings
import com.dvplayer.ui.tv.TvPlaybackState
import com.dvplayer.ui.tv.TvPlaybackUi
import com.dvplayer.ui.tv.TvSeason
import com.dvplayer.ui.tv.TvSpec
import com.dvplayer.ui.tv.TvTrackPanelKind
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.dvplayer.data.runCatchingNoCancellation

/**
 * TV 播放页：整屏 SurfaceView + [TvPlaybackScreen] 的层。
 *
 * 进入方式：`--es item <sourceId:itemId>`（和手机侧同一个约定）；IPTV 直播
 * 走 `--es live_url <url> live_title <名> live_headers <json> live_proxy <代理>`
 * 直链分支（同手机 extras 约定，不经媒体库）。
 * 键位（2026-12 改：标签行聚焦即展开，docs/UI-DESIGN §5、docs/M2-ANDROID §10）：
 * - 进入播放页控制层隐藏；按上或任意其它键都不唤出（只刷新淡出计时）；
 * - 第一下 ↓ 只唤出底部纯进度控制条；第二下 ↓ 或 MENU 送焦点进底部标签行
 *   （选集 / 原画 / 字幕 / 音轨 / 倍速 / 设置 / 信息），焦点落标签自动展开内容；
 * - 标签行内 ←→ 移焦切标签、内容随之切换；↓ 进当前标签内容第一项；内容区
 *   ←→ 选值、OK 确认；↑ 逐项上移，首项再 ↑ 回标签行（内容保持展开）；BACK 隐藏控制条；
 * - 非控制态（含纯进度控制条）：OK 播放/暂停（错误时重试）、←→ seek（每步
 *   累计 ±10s，所有 UP 进合并窗口、停按后窗口期满单次 seek，直播直链禁用）；
 * - 物理媒体键始终有效：播放/暂停、快进/快退（所有 UP 进合并窗口、期满单次
 *   合并提交——单击也付出窗口延迟，按键动作期间不出现 seek；连续点按 /
 *   拆对在窗口内合并，直播禁用）、停止（= 退出播放）、下一集/上一集
 *   （无选集忽略不报错）；
 * - 控制条可见且无操作 4.5s 淡出（焦点在标签行 / 面板 / 抽屉里也照常淡出）；
 * - 暂停时屏幕中央显示大播放按钮；播完自动下一集（设置默认开）；
 * - BACK：控制层可见时只隐藏控制条；隐藏时双击退出——第一下 toast 提示
 *   「再按一次退出」，约 2s 窗口内第二下才停播退出，超窗重新起算
 *   （见 [TvBackExitGate]）。
 *
 * TV 不做 PiP / 投屏 / 弹幕，会话是 [TvPlaybackSession] 精简版。
 */
class TvPlaybackActivity : ComponentActivity() {

    /** 键位分发和 Compose 共用的 UI 状态。 */
    private val ui = TvPlaybackUi()

    /** 当前会话；[dispatchKeyEvent] 和退出回调都要摸它。 */
    @Volatile private var sessionRef: TvPlaybackSession? = null

    /** 双击 BACK 退出确认门（控制层隐藏时第一下提示、窗口内第二下退出）。 */
    private val exitGate = TvBackExitGate()

    /** 暗色退出提示的触发计数（SHOW_HINT 递增，[TvExitHint] 据此显示并自动消失）。 */
    private var exitHintTick by mutableIntStateOf(0)

    /**
     * 快进 / 快退媒体键与方向键 ←→ 共用的累计状态机（所有 UP 进合并窗口、期满
     * 单次合并提交，见 [routeMediaSeekKey]）。换会话与其它 seek 入口会 [resetMediaSeek]。
     */
    private val mediaSeek = TvSeekAccumulator(MEDIA_SEEK_STEP_MS, MEDIA_SEEK_MERGE_WINDOW_MS)

    /** seek 合并窗口定时器：松开后窗口期满提交合并的单次 seek（单击也走这里）。 */
    private val seekWindowHandler = Handler(Looper.getMainLooper())
    private val seekWindowCommit = Runnable {
        val target = mediaSeek.commitIfExpired(SystemClock.uptimeMillis()) ?: return@Runnable
        sessionRef?.seekTo(target)
        Log.d(TAG, "seek 累计窗口期满提交 seek=$target ms")
    }

    /** 换会话 / 其它 seek 入口：累计态与待提交窗口一起清（含已排定的窗口回调）。 */
    private fun resetMediaSeek() {
        seekWindowHandler.removeCallbacks(seekWindowCommit)
        mediaSeek.reset()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 页级转场：API 34+ 在本页注册 OPEN（淡入接管）/ CLOSE（淡出交还）；
        // API 34 以下由发起方 / finish() 兜底注册。
        TvTransitions.registerPlaybackTransitions(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // 根节点透明，黑底由窗口提供，SurfaceView 的视频才透得出来。
        window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.BLACK))
        window.attributes = window.attributes.apply { screenBrightness = 1f }
        goFullscreen()

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 控制层可见时 BACK 只隐藏控制条（面板一起收）。
                if (ui.controlsVisible) {
                    ui.closeControls()
                    return
                }
                // 控制层隐藏时双击 BACK 退出：第一下只暗色应用内提示
                // 「再按一次退出」（[TvExitHint]），窗口内第二下才停播退出
                // （防误触直接退页）；超窗重新起算（见 [TvBackExitGate]）。
                when (exitGate.onBack()) {
                    TvBackExitGate.Decision.SHOW_HINT -> exitHintTick++
                    TvBackExitGate.Decision.EXIT -> {
                        sessionRef?.close()
                        finish()
                    }
                }
            }
        })

        // TV 遥控器的物理键在这里统一路由：包一层 window.callback（见
        // [wrapWindowKeys]，和旧 dispatchKeyEvent 覆写同一拦截位）。抽屉关着
        // 时全部吃掉，开着时放给焦点系统。
        // BACK 不在这里拦：放行进默认链，由上面的 OnBackPressedDispatcher 统一
        // 处理（旧代码的 KEYCODE_BACK 分支也只是转发 super，语义不变；predictive
        // back 下键事件本就不派发，走 dispatcher 才是正路）。
        wrapWindowKeys(::handleTvKey)

        // IPTV 直播直链（同手机 extras 约定）：live_url 非空就走直链分支，
        // 不经过媒体库（无 repo.load / playSource / 续播 / DV 探测 / 选集）。
        val liveUrl = intent.getStringExtra("live_url")?.takeIf { it.isNotBlank() }
        val live = if (liveUrl != null) {
            LiveIntent(
                url = liveUrl,
                title = intent.getStringExtra("live_title")?.takeIf { it.isNotBlank() } ?: "直播",
                headers = parseLiveHeaders(intent.getStringExtra("live_headers")),
                proxy = intent.getStringExtra("live_proxy").orEmpty(),
            )
        } else {
            null
        }
        ui.live = live != null
        val itemId = intent.getStringExtra("item").orEmpty()
        // 跨源 / Trakt 续播合并意见（秒）：详情页算好的起播候选——null = 没有
        // （按自然续播点起）；0 = 别处已看完、从头播；>0 = 起播候选（与自然
        // 续播点取较晚，不回退）。
        val mergedStartMs = if (intent.hasExtra("resume_ms")) {
            intent.getLongExtra("resume_ms", -1L)
        } else {
            null
        }
        // 播放页设置（HDR 直出 / 音频直通 / 自动连播）：Activity 持有一个 PlaybackPrefs
        // 实例，读与写都走它（新建实例的 mutableState 互不共享，界面不会刷新）。
        val playbackPrefs = PlaybackPrefs(applicationContext)
        setContent {
            // 密度归一到 960dp 设计画布（同首页 / 详情页）。
            TvDensityScale {
                // 强调色跟着设置走（和 TvApp / 详情页同款约定）。
                DvTheme(darkTheme = true, accent = AppearancePrefs.accentOf(this)) {
                    Box(Modifier.fillMaxSize()) {
                    TvPlaybackRoute(
                        itemId = itemId,
                        mergedStartMs = mergedStartMs,
                        live = live,
                        ui = ui,
                        onSession = {
                            sessionRef = it
                            // 换会话（首播 / 切集）：快进快退的累计基准与按下态
                            // 作废，新会话从新位置起算。
                            resetMediaSeek()
                        },
                        // 旧播放层在 Crossfade 退场后 dispose 时不能把新会话的引用清掉。
                        onSessionGone = { s -> if (sessionRef === s) sessionRef = null },
                        onCloseSession = {
                            val s = sessionRef
                            sessionRef = null
                            s?.close()
                        },
                        hasOtherSession = { s -> sessionRef?.let { it !== s } == true },
                        onCurrentPositionMs = { sessionRef?.state?.value?.positionMs ?: 0L },
                        onCurrentHandoff = { sessionRef?.handoffSnapshot() },
                        onCurrentSession = { sessionRef },
                        onSeek = { delta ->
                            // 其它 seek 入口（面板 / 进度类）：快进快退的累计
                            // floor 作废，避免下次媒体键按下跳回旧目标。
                            resetMediaSeek()
                            sessionRef?.let { s ->
                                s.seekTo((s.state.value.positionMs + delta).coerceAtLeast(0))
                            }
                        },
                        onTogglePause = { sessionRef?.togglePause() },
                        onCycleAudio = { sessionRef?.cycleAudio() },
                        onToggleSubtitle = { sessionRef?.toggleSubtitle() },
                        onSetSpeed = { speed -> sessionRef?.setSpeed(speed) },
                        onSetAspect = { mode -> sessionRef?.setAspectMode(mode) },
                        onToggleHdrPassthrough = { enabled ->
                            playbackPrefs.chooseHdrPassthrough(enabled)
                        },
                        onToggleAudioPassthrough = { enabled ->
                            playbackPrefs.chooseAudioPassthrough(enabled)
                        },
                        onToggleAutoNext = { enabled ->
                            playbackPrefs.chooseAutoNext(enabled)
                        },
                        playbackPrefs = playbackPrefs,
                    )
                    // 双击 BACK 退出的暗色应用内提示：屏幕底部居中（系统 Toast
                    // 同位置），最顶层、不参与焦点、不打断按键。
                    TvExitHint(
                        text = TvBackExitGate.HINT_TEXT,
                        tick = exitHintTick,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 48.dp),
                    )
                    }
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goFullscreen()
    }

    /**
     * 回前台（首次进入 / 从 HOME 回来）：只恢复「进后台时替用户暂停的」播放
     * （会话内 [TvPlaybackSession.resumeFromBackground] 判定，用户手选的暂停不动）。
     */
    override fun onStart() {
        super.onStart()
        sessionRef?.resumeFromBackground()
    }

    /**
     * 进后台（HOME / 息屏 / 锁屏）：暂停播放并写回续播点。TV 无前台服务保活，
     * 不暂停会漏声音；系统随后销毁 Surface，后台期的 VO 拆 / 建命令还会在核心
     * 锁上排成长队（embed 直出黑屏链，2026-12 tv4k 实锤）。退页（isFinishing）
     * 不走这里——onDestroy 直接关会话。
     */
    override fun onStop() {
        if (!isFinishing) sessionRef?.pauseForBackground()
        super.onStop()
    }

    override fun finish() {
        super.finish()
        // API 34 以下的退场转场兜底（34+ 空操作，CLOSE 已在 onCreate 自注册）。
        TvTransitions.closePlaybackAfterFinish(this)
    }

    override fun onDestroy() {
        if (isFinishing) {
            sessionRef?.close()
            // 真正退出播放页：预取的地址和服务器会话不再留着（同手机 / 桌面端）。
            NextEpisodePrefetch.clear()
        }
        seekWindowHandler.removeCallbacks(seekWindowCommit)
        runCatching { window.attributes = window.attributes.apply { screenBrightness = -1f } }
        super.onDestroy()
    }

    /**
     * TV 遥控器的物理键路由（[wrapWindowKeys] 的拦截器）：判定本体在
     * [routeTvKey] 与 [routeMediaSeekKey]（纯函数，单测钉住键语义），这里把平台
     * 事件的值递进去并管 seek 累计窗口定时器。
     * - 停止键 = 退出播放：[routeTvKey] 消费后会话已 close，这里收尾退出页面
     *   （同 BACK 口径；纯函数够不到 finish）；
     * - 快进 / 快退物理键与方向键 ←→ 都不走 [routeTvKey] 的 seek：所有 UP 进合并
     *   窗口、期满单次合并提交需要 DOWN / repeat / UP 三类事件加窗口定时回调，
     *   单独递 [routeMediaSeekKey]（状态机 [mediaSeek]）；←→ 在未消费时（菜单焦点 /
     *   盘内菜单）继续落给 [routeTvKey] / 焦点系统。
     */
    private fun handleTvKey(event: KeyEvent): Boolean {
        // 快进 / 快退物理键与方向键 ←→：按住累计、停按后窗口期满单次合并 seek。
        val isSeekAccumKey = event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
            event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        if (isSeekAccumKey) {
            // 新按下取消待提交窗口（连续点按合并）；系统重复不动窗口。
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                seekWindowHandler.removeCallbacks(seekWindowCommit)
            }
            val consumed = routeMediaSeekKey(
                event.action, event.keyCode, event.repeatCount, ui, sessionRef, mediaSeek,
                SystemClock.uptimeMillis(),
                focusProbe = ::hasRealFocus,
            )
            if (event.repeatCount == 0) {
                Log.d(
                    TAG,
                    "seek 累计键：keyCode=${event.keyCode} action=${event.action}" +
                        " consumed=$consumed pressing=${mediaSeek.pressing}" +
                        " 累计=${mediaSeek.targetMs}ms pending=${mediaSeek.pendingTargetMs}ms",
                )
            }
            // 松开进合并窗口：排定窗口期满提交合并的单次 seek（以 pending 状态为准，
            // 窗口内新按下取消待提交、继续累计）。
            if (event.action == KeyEvent.ACTION_UP && mediaSeek.pendingTargetMs >= 0) {
                seekWindowHandler.removeCallbacks(seekWindowCommit)
                seekWindowHandler.postDelayed(seekWindowCommit, MEDIA_SEEK_MERGE_WINDOW_MS)
            }
            if (consumed) {
                if (ui.controlsVisible) exitGate.reset()
                return true
            }
            // 未消费（←→ 在菜单焦点 / 盘内菜单场景放行）：继续交给 routeTvKey / 焦点系统。
        }
        val consumed = routeTvKey(
            event.action, event.keyCode, ui, sessionRef,
            focusProbe = ::hasRealFocus,
        )
        // 控制层可见期间清掉待确认的退出：再隐藏后 BACK 重新从第一下起算
        // （口径要求「控制层隐藏时第一次 BACK 提示」，唤出 / 收起的来回不累积）。
        if (ui.controlsVisible) exitGate.reset()
        if (consumed && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_MEDIA_STOP
        ) {
            Log.i(TAG, "停止键：退出播放")
            finish()
        }
        return consumed
    }

    /**
     * 键路由透传守卫的焦点探针（见 [routeTvKey]）：焦点是否确实存在于可见 view。
     * 控制栏隐藏但焦点标志残留（隐藏过渡窗口）时，透传分支靠它校验：焦点已不
     * 存在则透传 = 按键被焦点系统吞掉（死状态），改按隐藏态语义处理。查询异常
     * 按「焦点存在」处理（照常透传，不误伤守卫）。
     */
    private fun hasRealFocus(): Boolean = runCatching {
        window.decorView.findFocus()?.isShown == true
    }.getOrDefault(true)

    private fun goFullscreen() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private companion object {
        /** 快进 / 快退媒体键与 ←→ 每步的累计量（每步 10s）。 */
        const val MEDIA_SEEK_STEP_MS = 10_000L

        /**
         * 连续按键的合并窗口长：所有 UP（含单击）都进此窗口，窗口内新按下
         * 续接累计（簇内不提交），窗口期满才提交单次合并 seek。取 1000ms
         * 覆盖盒子拆对按住的对间隔与人手连续点按的按间隔（数百毫秒量级，
         * 留足余量）；间隔超过它视为停按，下一次按下起全新累计。单击也付出
         * 窗口延迟（产品定案：优先保证按键动作期间不出现 seek / 缓冲）。
         */
        const val MEDIA_SEEK_MERGE_WINDOW_MS = 1_000L
    }
}

private const val TAG = "DvTvPlayback"

/** IPTV 直播直链入口参数（intent extras 解析后的形状）。 */
internal data class LiveIntent(
    val url: String,
    val title: String,
    val headers: List<HttpHeader>,
    val proxy: String,
)

/**
 * 直播请求头：`[{"name":…,"value":…}]`；解析失败就当没有（同手机口径）。
 * 用 kotlinx.serialization 而不是 org.json：Android 的 org.json 在纯 JVM
 * 单测里是 stub，真解析逻辑测不到。
 */
internal fun parseLiveHeaders(raw: String?): List<HttpHeader> {
    if (raw.isNullOrBlank()) return emptyList()
    return try {
        val element = kotlinx.serialization.json.Json.parseToJsonElement(raw)
        (element as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { item ->
                val obj = item as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                val name = obj["name"]?.let {
                    (it as? kotlinx.serialization.json.JsonPrimitive)?.content
                }.orEmpty()
                val value = obj["value"]?.let {
                    (it as? kotlinx.serialization.json.JsonPrimitive)?.content
                }.orEmpty()
                if (name.isBlank()) null else HttpHeader(name, value)
            }
            .orEmpty()
    } catch (_: Exception) {
        emptyList()
    }
}

/** 起播加载结果。 */
private sealed interface Load {
    data class Ready(
        val title: String,
        /**
         * 剧名 / 季号（当前标题里用的那份）：切集时 [episodeSwitchTopBarTitle]
         * 拿它和目标集的集号现拼新标题，准备态顶栏不必等新集 load 完成。
         * 电影 / 单集为 null。
         */
        val seriesTitle: String? = null,
        val seasonNumber: Int? = null,
        val sourceId: String,
        val play: PlaySource,
        val engineId: EngineId,
        val dvProfile: Int?,
        val proxy: String,
        val allowSelfSigned: Boolean,
        val info: MediaInfo?,
        val startMs: Long,
        /** 当前条目 id：选集抽屉标「正在播」用。 */
        val itemId: String,
        /** 多季容器下的季列表；单季 / 电影为空。 */
        val seasons: List<MediaItem>,
        /** 当前季的集列表（未过滤，[mapEpisodes] 负责）。 */
        val episodes: List<MediaItem>,
        val seasonIndex: Int,
        /** 观看记录（核心 records()，与手机端选集面板 / 观看页同源）；电影为空。 */
        val records: List<PlayRecord> = emptyList(),
        /** 解码方式展示名（路由结果的 [com.dvplayer.player.DecodeMode]；手动极简覆盖用）。 */
        val decodeMode: String? = null,
        /** 路由结果的 mpv 软解标记：切内核时据此决定是否强制软解（DV P5 / 无硬解）。 */
        val routeForceSoft: Boolean = false,
        /** 容器格式标签（探测确认 MKV 才有）；未知 / 非 MKV 为 null。 */
        val container: String? = null,
        /** 降级原因（DV P5 改路由等），播放页规格 chips / 信息层写清；无降级为 null。 */
        val kernelNote: String?,
    /** 降级说明（如 `DV P5 → SDR（需代理）`）；没降级为 null。 */
    val kernelDegradation: String?,
    /**
     * Trakt 观看记录上报的条目元数据；null = 不上报（直播 / 本地文件 /
     * 核心不可用）。总开关与登录态在组装时判掉（会话创建读快照）。
     */
    val traktInfo: com.dvplayer.data.trakt.TraktScrobbleInfo? = null,
    ) : Load

    data class Failed(val message: String) : Load
}

@Composable
private fun TvPlaybackRoute(
    itemId: String,
    /** 跨源 / Trakt 续播合并意见（秒）：null 无意见、0 从头播、>0 起播候选。 */
    mergedStartMs: Long? = null,
    ui: TvPlaybackUi,
    onSession: (TvPlaybackSession) -> Unit,
    onSessionGone: (TvPlaybackSession) -> Unit,
    onCloseSession: () -> Unit,
    hasOtherSession: (TvPlaybackSession) -> Boolean,
    onCurrentPositionMs: () -> Long = { 0L },
    onCurrentHandoff: () -> TvPlaybackHandoff? = { null },
    onCurrentSession: () -> TvPlaybackSession? = { null },
    onSeek: (Long) -> Unit,
    onTogglePause: () -> Unit,
    onCycleAudio: () -> Unit,
    onToggleSubtitle: () -> Unit,
    live: LiveIntent? = null,
    onSetSpeed: (Float) -> Unit = {},
    onSetAspect: (String) -> Unit = {},
    onToggleHdrPassthrough: (Boolean) -> Unit = {},
    onToggleAudioPassthrough: (Boolean) -> Unit = {},
    onToggleAutoNext: (Boolean) -> Unit = {},
    playbackPrefs: PlaybackPrefs? = null,
) {
    val context = LocalContext.current
    if (live != null) {
        // 直播直链：没有要异步拉的媒体库数据，直接组会话进播放层。
        DirectPlayback(
            title = live.title,
            url = live.url,
            headers = live.headers,
            proxy = live.proxy,
            ui = ui,
            onSession = onSession,
            onSessionGone = onSessionGone,
            hasOtherSession = hasOtherSession,
            onTogglePause = onTogglePause,
            onCycleAudio = onCycleAudio,
            onToggleSubtitle = onToggleSubtitle,
            onSetSpeed = onSetSpeed,
            onSetAspect = onSetAspect,
            onToggleHdrPassthrough = onToggleHdrPassthrough,
            onToggleAudioPassthrough = onToggleAudioPassthrough,
            onToggleAutoNext = onToggleAutoNext,
            playbackPrefs = playbackPrefs,
        )
        return
    }
    // 切内核 / 运行期回退：先等旧会话把内核释放完（关 mpv GL 渲染线程），再改状态
    // 重建会话。否则 Compose 先拆旧 SurfaceView 时，旧渲染线程可能卡在
    // eglSwapBuffers，3s 后泄线程并在 Mali 驱动里崩溃（10-bit 直链回退实测）。
    val switchHandler = remember { Handler(Looper.getMainLooper()) }
    // 主界面挂过 holder 就共用同一个仓库；直接 adb 进来时自己建一个连上。
    val repo = remember {
        (DvRepoHolder.repo ?: DvRepository(context).also { DvRepoHolder.repo = it })
    }
    // 换集：当前条目 id 一变就重跑 load；ReadyPlayback 的会话随新 url
    // 重建，旧会话在 DisposableEffect 里 close 掉。
    var currentItemId by remember(itemId) { mutableStateOf(itemId) }
    // 切集期间显示的标题：切集意图一确定就用当前季的集列表现拼新集名（见
    // [episodeSwitchTopBarTitle]），准备态顶栏立刻换新——不等新集 load 完成，
    // 否则切换期间顶栏一直空着，集名要等新集起播才到。
    var switchingTitle by remember(itemId) { mutableStateOf<String?>(null) }
    // 软解兜底重建计数：起播 stall 回调递增，ReadyPlayback 的会话 remember 键
    // 跟着变（复用换集机制：旧会话 close、新会话以软解起播）。每条目一次
    // （remember(itemId) 归零），软解实例不再挂 stall 回调，不循环。
    var softRetry by remember(itemId) { mutableIntStateOf(0) }
    // 内核切换手动档（设置面板「内核」行）：null = 按路由结果；非 null = 用户指定
    // 的内核（MPV / MEDIA3）。切过之后 TvRoutePolicy 仍按 AUTO 走只影响下次起播，
    // 会话按它重建并以当前位置续播（见 ReadyPlayback 的 kernelOverride / resumeMs）。
    var kernelOverride by remember(itemId) { mutableStateOf<EngineId?>(null) }
    // 切内核时要续播到的位置：onKernelSwitch 先把当前会话位置记在这里，
    // 新会话构造时把它当作 startPositionMs（新会话首帧出来前就能落位）。
    var kernelSwitchResumeMs by remember(itemId) { mutableStateOf<Long?>(null) }
    // 切内核时带过去的倍速 / 比例 / 字幕 / 音轨偏好（新会话构造时套回）。
    var kernelHandoff by remember(itemId) { mutableStateOf<TvPlaybackHandoff?>(null) }
    // 媒体库加载失败后的重试计数：递增即重新 load。
    var loadAttempt by remember(itemId) { mutableIntStateOf(0) }
    // 换集重跑时先把值清成 null：produceState 的 state 无键，旧值会保留到
    // 新 load 完成，旧会话会继续出声（手机侧同款先停旧会话：
    // PlaybackActivity.kt）。producer 第一行清值，ReadyPlayback 离场、
    // DisposableEffect 顺带 close 旧会话。
    val loaded by produceState<Load?>(null, currentItemId, loadAttempt) {
        value = null
        value = withContext(Dispatchers.IO) { load(repo, context, currentItemId, mergedStartMs) }
    }

    // 打开 / 切集阶段界面就是播放屏本身（视频区空、界面内「正在加载…」加载
    // 提示，切集时顶栏立即换新集名），加载完交叉淡入真正的播放层——点播放直接进
    // 播放界面，不再有独立的加载过渡屏（同手机 PlayerPreparingShell 口径）。
    Crossfade(
        targetState = loaded,
        animationSpec = tween(240),
        label = "tvPlaybackLoad",
    ) { current ->
        when (current) {
            // 准备阶段：媒体库数据还在取（源 / 标题 / 选集 / 路由决策），会话
            // 未建立。视频区窗口黑底、界面内浮「正在加载…」加载提示（转圈 +
            // 文字，无胶囊背景）；切集期间顶栏摆现拼的新集标题（switchingTitle），
            // 首次打开还没有任何集信息，维持无标题。
            null -> TvPlaybackScreen(
                ui = ui,
                title = switchingTitle.orEmpty(),
                sourceId = "",
                state = TvPlaybackState(),
                error = null,
                onRetry = {},
                onSeek = onSeek,
                onTogglePause = onTogglePause,
                onCycleAudio = onCycleAudio,
                onToggleSubtitle = onToggleSubtitle,
                seasons = emptyList(),
                activeSeason = 0,
                episodes = emptyList(),
                onSeasonSelect = {},
                onPlayEpisode = {},
                spec = null,
                onSelectTrack = { _, _ -> },
                preparing = true,
                video = {},
            )

            is Load.Failed -> {
                // 媒体库加载失败时还没有会话，OK 键要能重新 load（而不是死路）。
                val retryHandler: () -> Unit = remember {
                    {
                        ui.retryLoad = null
                        loadAttempt++
                    }
                }
                DisposableEffect(ui, retryHandler) {
                    ui.retryLoad = retryHandler
                    onDispose { if (ui.retryLoad === retryHandler) ui.retryLoad = null }
                }
                TvPlaybackScreen(
                    ui = ui,
                    title = "播放失败",
                    sourceId = "",
                    state = TvPlaybackState(),
                    error = current.message,
                    onRetry = retryHandler,
                    onSeek = onSeek,
                    onTogglePause = onTogglePause,
                    onCycleAudio = onCycleAudio,
                    onToggleSubtitle = onToggleSubtitle,
                    seasons = emptyList(),
                    activeSeason = 0,
                    episodes = emptyList(),
                    onSeasonSelect = {},
                    onPlayEpisode = {},
                    spec = null,
                    onSelectTrack = { _, _ -> },
                    video = {},
                )
            }

            is Load.Ready -> ReadyPlayback(
                current,
                repo,
                context,
                ui,
                onSession,
                onSessionGone,
                hasOtherSession,
                onSeek,
                onTogglePause,
                onCycleAudio,
                onToggleSubtitle,
                onPlayEpisode = { id ->
                    // 换集后收起整个控制层（面板 / 抽屉 / 标签行一起收），新一集全屏播放。
                    // 换集时先立即关掉旧会话（Crossfade 退场还有 240ms，不能让它继续
                    // 出声），再清回 null 重新 load（见 produceState 处）。
                    ui.closeControls()
                    if (id != currentItemId) {
                        // 新集标题先拼好：切集意图一确定，准备态顶栏立刻显示新集名，
                        // 不等 load 完成（拼不出时保持 null，准备态维持无标题）。
                        switchingTitle = episodeSwitchTopBarTitle(
                            seriesTitle = current.seriesTitle,
                            seasonNumber = current.seasonNumber,
                            episodes = current.episodes,
                            targetId = id,
                        )
                        onCloseSession()
                        currentItemId = id
                    }
                },
                softRetry = softRetry,
                onStallFallback = { softRetry++ },
                kernelOverride = kernelOverride,
                resumeMs = kernelSwitchResumeMs,
                handoff = kernelHandoff,
                onSwitchKernel = { target, posOverride, handoffOverride ->
                    // 读当前会话位置与播放偏好：新会话从这一点续播并套回偏好。
                    val old = onCurrentSession()
                    val pos = posOverride ?: onCurrentPositionMs()
                    val snapshot = handoffOverride ?: onCurrentHandoff()
                    val apply = {
                        kernelSwitchResumeMs = pos
                        kernelHandoff = snapshot
                        kernelOverride = if (target == EngineId.MEDIA3) EngineId.MEDIA3 else EngineId.MPV
                    }
                    // 这里先收起控制层避免旧画面继续占屏；旧会话交给 closeAndThen
                    // 收尾后再换新会话（旧 DisposableEffect 的 close 幂等）。
                    ui.closeControls()
                    if (old != null) {
                        old.closeAndThen { switchHandler.post(apply) }
                    } else {
                        apply()
                    }
                },
                onSetSpeed = onSetSpeed,
                onSetAspect = onSetAspect,
                onToggleHdrPassthrough = onToggleHdrPassthrough,
                onToggleAudioPassthrough = onToggleAudioPassthrough,
                onToggleAutoNext = onToggleAutoNext,
                playbackPrefs = playbackPrefs,
            )
        }
    }
}

// Media3 的 SubtitleView 是 @UnstableApi（同会话的 @OptIn 口径，lint 认这个）。
@OptIn(UnstableApi::class)
@Composable
private fun ReadyPlayback(
    load: Load.Ready,
    repo: DvRepository,
    context: Context,
    ui: TvPlaybackUi,
    onSession: (TvPlaybackSession) -> Unit,
    onSessionGone: (TvPlaybackSession) -> Unit,
    hasOtherSession: (TvPlaybackSession) -> Boolean,
    onSeek: (Long) -> Unit,
    onTogglePause: () -> Unit,
    onCycleAudio: () -> Unit,
    onToggleSubtitle: () -> Unit,
    onPlayEpisode: (String) -> Unit,
    softRetry: Int,
    onStallFallback: () -> Unit,
    kernelOverride: EngineId? = null,
    resumeMs: Long? = null,
    handoff: TvPlaybackHandoff? = null,
    onSwitchKernel: (EngineId, Long?, TvPlaybackHandoff?) -> Unit = { _, _, _ -> },
    onSetSpeed: (Float) -> Unit = {},
    onSetAspect: (String) -> Unit = {},
    onToggleHdrPassthrough: (Boolean) -> Unit = {},
    onToggleAudioPassthrough: (Boolean) -> Unit = {},
    onToggleAutoNext: (Boolean) -> Unit = {},
    playbackPrefs: PlaybackPrefs? = null,
) {
    // Media3 失败回退 mpv 的计数：起播 / 解码出错时递增，会话按 mpv 重建一次
    // （手机侧 PlaybackController.recovery 同口径，只 Media3 → mpv，不循环）。
    var engineFallback by remember(load.play.url) { mutableIntStateOf(0) }
    // 回退时的 Media3 失败原因（摘要进降级说明，让用户看到 Media3 为何失败）；
    // 与 engineFallback 同键，换片源归零。
    var media3FallbackReason by remember(load.play.url) { mutableStateOf<String?>(null) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    // 运行期 10-bit 回退（改用 mpv embed / 切 Media3）需要的本地状态：按片源 / 手动
    // 切核归零——手动切核会带新的 resumeMs / handoff（见 onSwitchKernel），本地旧值
    // 不能继续盖过它们。
    var mpvEmbedFallback by remember(load.play.url, kernelOverride) { mutableStateOf(false) }
    var localResumeMs by remember(load.play.url, kernelOverride) { mutableStateOf<Long?>(null) }
    var localHandoff by remember(load.play.url, kernelOverride) { mutableStateOf<TvPlaybackHandoff?>(null) }
    // 回退 / 拦截切内核时的说明（显示在设置面板与信息层）。
    var renderNote by remember(load.play.url) { mutableStateOf<String?>(null) }
    // 运行期已确认片源是 >8-bit（片源元数据缺位深时由 mpv 属性认出），
    // 之后再点切到 MPV 也按拦截处理，避免反复黑屏回退。
    var runtimeHighBitDepth by remember(load.play.url) { mutableStateOf(false) }
    val glEs3Device = remember { com.dvplayer.player.GlesProbe.supportsGlEs3(context) }
    val sourceHighBitDepth = remember(load.info) {
        isHighBitDepthVideo(
            bitDepth = load.info?.video?.bitDepth,
            codecProfile = load.info?.video?.profile,
            pixelFormat = load.info?.video?.pixelFormat,
        )
    }
    val routedEngineId = if (engineFallback > 0 && load.engineId == EngineId.MEDIA3) {
        EngineId.MPV
    } else {
        load.engineId
    }
    val requestedEngineId = kernelOverride ?: routedEngineId
    // 解码路由结果（load() 里 TvRoutePolicy 定死）：mpv embed / mpv 软解 / 硬解。
    val mpvRouted = load.engineId == EngineId.MPV
    val requestedRouteSoft = requestedEngineId == EngineId.MPV &&
        if (mpvRouted) {
            load.decodeMode == com.dvplayer.player.DecodeMode.MPV_SOFT.label
        } else {
            load.routeForceSoft
        }
    // 原路由本身可走 embed / 软解时，切回 MPV 仍走合法路径，不受 10-bit GL 封锁限制。
    // 切到 mpv（路由是 Media3，含回退 / 手动切核）统一走 GL（带 libass 字幕）；
    // 只有路由结果本身指定 embed（autoAllowEmbed=!glEs3 且落到 mpv 路由）才走 embed。
    val requestedEmbed = requestedEngineId == EngineId.MPV && !requestedRouteSoft &&
        if (mpvRouted) {
            load.decodeMode == DecodeMode.MPV_EMBED.label
        } else {
            false
        }
    // 能否在播放中切换内核：原盘（mpv 专属）不切；有选单 / 音频直链 / 加密 / 代理
    // 的源也不切（Media3 不认识盘结构、不走代理，ClearKey 固定 mpv）。
    val media3Usable = !load.play.disc &&
        load.play.decryptionKey.isNullOrEmpty() &&
        load.play.audioUrl.isNullOrEmpty() &&
        load.proxy.isBlank()
    val kernelSwitchable = listOf("MPV", "Media3").takeIf { media3Usable }.orEmpty()
    // 10-bit 自动回退只在 Media3 能正确播放时用（DV 必须留给 mpv 整形）。
    val media3FallbackUsable = media3Usable && load.dvProfile == null
    // GL ES 2.x（RK3528 / Mali-450）上 mpv GL 硬解 >8-bit 无法导入 AFBC / nv12_10
    // 输出（画面纯黑）：已知 10-bit 时别起 MPV GL，直接改用 Media3 硬解；Media3
    // 不可用（原盘 / 代理 / DV）才退回 mpv 硬解直出（embed，字幕不可用）。
    // 10-bit GL ES 2.x 封锁与回退计划（纯函数，单测见 TvPlaybackActivityTest）。
    val highBitDepth = sourceHighBitDepth || runtimeHighBitDepth
    val kernelFallbackPlan = tvKernelFallbackPlan(
        requestedEngineId = requestedEngineId,
        requestedRouteSoft = requestedRouteSoft,
        requestedEmbed = requestedEmbed,
        mpvEmbedFallback = mpvEmbedFallback,
        glEs3 = glEs3Device,
        highBitDepth = highBitDepth,
        media3FallbackUsable = media3FallbackUsable,
        engineFallback = engineFallback,
    )
    val mpvGlBlocked = kernelFallbackPlan.mpvGlBlocked
    // Media3 失败回退（engineFallback>0）后不能又被 10-bit 策略送回 Media3，否则第二次
    // 失败直接错误层；此时改走 embed 硬解直出兜底。
    val fallbackToEmbed = kernelFallbackPlan.fallbackToEmbed
    val autoEngineFallback = kernelFallbackPlan.autoEngineFallback
    val actualEngineId = if (autoEngineFallback) EngineId.MEDIA3 else requestedEngineId
    val routeSoft = actualEngineId == EngineId.MPV && requestedRouteSoft
    val softDecode = actualEngineId == EngineId.MPV && (softRetry > 0 || routeSoft)
    // 运行期硬解失败落软解（mpv auto-safe / Media3 解码器回退）：说明行补一句，
    // 不再静默；会话重建（换片源 / 软解重建 / 引擎回退 / 切核）时归零。
    var runtimeSoftFallback by remember(
        load.play.url, softRetry, engineFallback, actualEngineId,
    ) { mutableStateOf(false) }
    val embed = actualEngineId == EngineId.MPV && !softDecode &&
        (requestedEmbed || fallbackToEmbed || mpvEmbedFallback)
    val autoRenderNote = when {
        mpvGlBlocked && autoEngineFallback ->
            "10-bit 视频在此设备无法用 MPV GL 渲染，已改用 Media3 硬解"
        fallbackToEmbed ->
            "10-bit 视频在此设备无法用 MPV GL 渲染，已改用 mpv 硬解直出（不渲染字幕）"
        else -> null
    }
    val currentKernelLabel = if (actualEngineId == EngineId.MEDIA3) "Media3" else "MPV"
    // 10-bit 在 GL ES 2.x 上无法用 MPV GL 渲染（MPV 软解也不够实时）：设置页
    // 「内核」行直接写明锁定原因，点击仍回调 onSwitchKernel 弹一次提示，不再静默。
    // 目标 MPV 若是合法 embed / 软解 / 回退 embed 路径则不封锁；只有会再次被自动
    // 改回 Media3 的 GL 路径才封锁。
    val targetMpvSoft = if (mpvRouted) {
        load.decodeMode == DecodeMode.MPV_SOFT.label
    } else {
        load.routeForceSoft
    }
    val targetMpvEmbed = mpvRouted && load.decodeMode == DecodeMode.MPV_EMBED.label
    val targetMpvPlan = tvKernelFallbackPlan(
        requestedEngineId = EngineId.MPV,
        requestedRouteSoft = targetMpvSoft,
        requestedEmbed = targetMpvEmbed,
        mpvEmbedFallback = mpvEmbedFallback,
        glEs3 = glEs3Device,
        highBitDepth = highBitDepth,
        media3FallbackUsable = media3FallbackUsable,
        engineFallback = engineFallback,
    )
    val mpvGlTargetBlocked = tvMpvKernelSwitchBlocked(targetMpvPlan)
    val mpvGlBlockedMessage = "10-bit 视频在此设备无法用 MPV GL 渲染，保持 Media3 硬解"
    val kernelBlockedNote = if (mpvGlTargetBlocked && actualEngineId != EngineId.MPV) {
        mpvGlBlockedMessage
    } else {
        null
    }
    // 设置面板的「解码方式」跟实际路由 / 软解重建对齐（强制软解时不能还显示硬解优先）。
    LaunchedEffect(load.play.url, softDecode) {
        ui.softwareDecode = softDecode
    }
    // 盘续播：按标题存储的默认标题入口（main）优先于核心的 itemId 进度——
    // 核心进度是整盘维度，切过标题会被最近标题覆盖；main 是默认标题的准确
    // 记录。没有记录（老会话升级）时沿用核心给的起播点。
    val discStartMs = remember(load.play.url) {
        if (load.play.disc) {
            val store = DiscProgressStore.forContext(context)
            store.get(
                DiscProgressStore.mainKey(
                    DiscProgressStore.discName(
                        load.play.url,
                        java.io.File(load.play.url).isDirectory,
                    ),
                ),
            )?.get(0) ?: 0
        } else {
            0
        }
    }
    // 当前会话引用：运行期回退要先 closeAndThen 等旧内核收尾再改状态建新会话。
    val localSessionRef = remember { arrayOfNulls<TvPlaybackSession>(1) }
    val effectiveResumeMs = localResumeMs ?: resumeMs
    val effectiveHandoff = localHandoff ?: handoff
    val media3AutoFallbackArmed = actualEngineId == EngineId.MEDIA3 && engineFallback == 0 &&
        (autoEngineFallback || (load.engineId == EngineId.MEDIA3 && kernelOverride == null))
    val session = remember(
        load.play.url,
        softRetry,
        engineFallback,
        actualEngineId,
        effectiveResumeMs,
        effectiveHandoff,
        embed,
    ) {
        TvPlaybackSession(
            context = context,
            repo = repo,
            source = load.play,
            engineId = actualEngineId,
            dvProfile = load.dvProfile,
            startPositionMs = when {
                effectiveResumeMs != null && effectiveResumeMs > 0L -> effectiveResumeMs
                load.play.disc && discStartMs > 0 -> discStartMs
                else -> load.startMs
            },
            proxy = load.proxy,
            mediaInfo = load.info,
            allowSelfSigned = load.allowSelfSigned,
            // 切到 Media3 时 mpv 的 stall 软解兜底不适用（软解重建只救 mpv）。
            onStallFallback = if (actualEngineId == EngineId.MPV) onStallFallback else null,
            // Media3 失败回退 mpv 只在「自动 / 路由选的 Media3 且首次失败」时触发；
            // 用户手动切到 Media3 后失败不循环回退（保留用户选择）。失败原因
            // 记下来摘要进降级说明。
            onEngineFallback = if (media3AutoFallbackArmed) {
                { reason ->
                    mainHandler.post {
                        engineFallback++
                        media3FallbackReason = reason
                    }
                }
            } else {
                null
            },
            // 运行期硬解失败落软解（auto-safe / 解码器回退）：说明行补一句。
            onRuntimeSoftFallback = {
                mainHandler.post { runtimeSoftFallback = true }
            },
            // MPV GL 起播后才发现 >8-bit（片源元数据缺位深 / 直链）：自动切回
            // Media3 硬解或改用 embed 直出，并从当前位置 + 偏好续播。先等旧会话
            // 关闭（渲染线程退出）再换会话，旧 SurfaceView 在关闭前保持挂载。
            onMpvRenderIncompatible = if (actualEngineId == EngineId.MPV) {
                { positionMs, snapshot ->
                    mainHandler.post {
                        // engineFallback>0 时 tvKernelFallbackPlan 已把 10-bit 目标定为
                        // embed，不能再报“改用 Media3”，否则实际路由与说明矛盾。
                        val wantMedia3 = media3FallbackUsable && engineFallback == 0
                        val apply = {
                            runtimeHighBitDepth = true
                            localResumeMs = positionMs
                            localHandoff = snapshot
                            if (wantMedia3) {
                                renderNote =
                                    "10-bit 视频在此设备无法用 MPV GL 渲染，已自动改用 Media3 硬解"
                            } else {
                                renderNote =
                                    "10-bit 视频在此设备无法用 MPV GL 渲染，已改用 mpv 硬解直出（不渲染字幕）"
                                mpvEmbedFallback = true
                            }
                        }
                        if (wantMedia3 || !embed) {
                            val old = localSessionRef[0]
                            if (old != null) {
                                old.closeAndThen { mainHandler.post(apply) }
                            } else {
                                apply()
                            }
                        }
                    }
                }
            } else {
                null
            },
            handoff = effectiveHandoff,
            forceSoftDecode = softDecode,
            mpvEmbed = embed,
            traktInfo = load.traktInfo,
        )
    }
    localSessionRef[0] = session
    // 切内核是「重建会话」：session 的 remember 键变化后 Compose 会重建会话对象，
    // 旧会话的 DisposableEffect 在 onDispose 里 close（已幂等）；Crossfade 的
    // 240ms 退场窗口内旧层还挂着旧会话，onSwitchKernel 先收控制层避免误操作。
    // 会话挂到 Activity 上供键位分发；离开时摘掉。换集时旧会话走这里 close：
    // 只 save 不 close 的话上一集的内核不释放、还会继续出声（手机端换集也是
    // 先停旧会话）。close 幂等，Activity 退出路径重复调也没事。
    DisposableEffect(session) {
        onSession(session)
        onDispose {
            // 只摘自己：Crossfade 退场时旧层 dispose 晚于新会话挂上，
            // 不能把 sessionRef 清成 null。
            onSessionGone(session)
            session.close()
        }
    }

    val state by session.state.collectAsState()
    // embed 首帧兜底：切内核重建会话时，旧层退场的 surfaceDestroyed→detach 可能落到
    // 新会话并冲掉它刚 attach 的 embed Surface；而 embed 下 surfaceChanged 被跳过不再
    // 重挂，SurfaceView 会停在旧帧（黑屏、声音正常）。这里等一会再检查，未出画就重挂
    // 同一 Surface（只 embed+mpv 生效，GL / Media3 直接返回 false）。
    LaunchedEffect(session, embed) {
        if (!embed) return@LaunchedEffect
        delay(2_500)
        if (session.reattachStalledSurfaceIfNeeded()) {
            delay(2_000)
            session.reattachStalledSurfaceIfNeeded()
        }
    }
    val error by session.error.collectAsState()

    // ---- 原盘：标题表 / 菜单状态镜像到界面状态 ----
    val discTitles by session.discTitles.collectAsState()
    val currentDiscEdition by session.currentDiscEdition.collectAsState()
    val discMenuActive by session.discMenuActive.collectAsState()

    // 标题行 → UI 模型（当前标题高亮）。新会话的标题表从空起步：换到非盘片
    // 源时旧行自动清掉，「标题」标签不会残留。
    LaunchedEffect(session, discTitles, currentDiscEdition) {
        ui.discTitles = discTitles.map {
            TvDiscTitle(
                index = it.index,
                label = it.label,
                current = it.index == currentDiscEdition,
                isMenu = it.isMenu,
            )
        }
    }
    LaunchedEffect(discMenuActive) {
        ui.discMenuActive = discMenuActive
    }
    // 菜单接管画面：出现时收掉控制层，收起后恢复控制层（桌面端 ShowChrome
    // 语义）。只恢复「自己收掉的」：菜单显示期间用户自己唤出的控制层不重复动作。
    var hidControlsForMenu by remember { mutableStateOf(false) }
    LaunchedEffect(discMenuActive) {
        if (discMenuActive) {
            hidControlsForMenu = ui.controlsVisible
            if (ui.controlsVisible) ui.closeControls()
        } else if (hidControlsForMenu) {
            hidControlsForMenu = false
            ui.controlsVisible = true
            ui.focusBarRequested = true
        }
    }

    // 播放中保持常亮（UI-DESIGN §5 TV 行「保持常亮」）；暂停 / 播完就放开，
    // 别让用户放着不动也耗电——与手机侧 PlaybackActivity 同语义（手机投屏时
    // 也常亮，TV 无投屏）。TV 无锁概念，这里是挡盒子屏保 / 休眠打断播放。
    // 换集时本组合随旧会话离场，DisposableEffect 摘旗，新会话按状态再挂。
    val activityWindow = androidx.activity.compose.LocalActivity.current?.window
    LaunchedEffect(state.paused, state.ended) {
        if (activityWindow == null) return@LaunchedEffect
        if (!state.paused && !state.ended) {
            activityWindow.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activityWindow.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    DisposableEffect(activityWindow, session) {
        onDispose {
            // 新旧播放层重叠时旧层的 dispose 不能清掉新会话刚挂上的常亮。
            if (!hasOtherSession(session)) {
                activityWindow?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    // ---- 选集抽屉 ----
    // 季胶囊：标题空回退「第 N 季」。
    val seasons = remember(load.seasons) {
        load.seasons.mapIndexed { index, season ->
            TvSeason(
                id = season.id,
                title = season.title.ifBlank { "第 ${(season.seasonNumber ?: index + 1)} 季" },
            )
        }
    }
    // 当前季下标 + 该季的集列表。换集后 load 是新的，状态随 remember(load) 归位。
    var activeSeason by remember(load) { mutableIntStateOf(load.seasonIndex) }
    var seasonEpisodes by remember(load) { mutableStateOf(load.episodes) }
    // seasonEpisodes 是哪一季的：换季要重拉；新 load 归位时两者一致，不重拉。
    var loadedSeasonId by remember(load) {
        mutableStateOf(load.seasons.getOrNull(load.seasonIndex)?.id)
    }

    // 换季：重拉该季的集列表（repo.children 内部自带 IO 调度）。
    LaunchedEffect(activeSeason, load) {
        val season = load.seasons.getOrNull(activeSeason) ?: return@LaunchedEffect
        if (season.id == loadedSeasonId) return@LaunchedEffect
        // 分批取全（合并按 Id 去重）：单季可能超一页，以前一次取 500 会截断丢集。
        val eps = runCatchingNoCancellation { repo.childrenAll(season.id) }
            .getOrDefault(emptyList())
        loadedSeasonId = season.id
        seasonEpisodes = eps
    }

    // 有没有选集决定 ↓ 键开不开抽屉（没有就不开，别弹空壳）。
    LaunchedEffect(load) {
        ui.episodesAvailable = load.seasons.isNotEmpty() || load.episodes.isNotEmpty()
    }

    val episodes = remember(seasonEpisodes, load.itemId, load.records) {
        mapEpisodes(seasonEpisodes, load.itemId, load.records)
    }

    // 播完自动下一集（默认开）：内核报结束后按选集顺序起下一集；最后一集 /
    // 电影停住（同手机侧 PlaybackActivity 口径）。设置面板可实时开关；换集后
    // 新会话 ended 归零，不会连环触发。
    val autoNext = playbackPrefs?.autoNext ?: true
    LaunchedEffect(state.ended, autoNext, episodes) {
        if (!state.ended || !autoNext) return@LaunchedEffect
        val nextId = autoNextEpisodeId(episodes) ?: return@LaunchedEffect
        Log.i(TAG, "自动连播：当前集播完 → $nextId")
        onPlayEpisode(nextId)
    }

    // 预加载下一集（设置 → 播放 →「预加载下一集」，同手机 / 桌面端）：本集
    // 快播完时后台把下一集的地址取好并预热连接；切集时 load 直接吃缓存。
    // TV 没有片头片尾标记，剩余时长按整片长算；网盘直链只在用户明确点播放
    // 时解析，这里不代取。预取目标与自动连播同口径（当前季下一集）。
    val prefetchEnabled = playbackPrefs?.prefetchNextEpisode ?: true
    val prefetchScope = rememberCoroutineScope()
    LaunchedEffect(state.positionMs, state.ended, episodes) {
        val target = NextEpisodePrefetch.nextToPrefetch(
            enabled = prefetchEnabled,
            ended = state.ended,
            disc = load.play.disc,
            positionMs = state.positionMs,
            durationMs = state.durationMs,
            outroStartMs = null,
            nextItemId = autoNextEpisodeId(episodes),
        ) ?: return@LaunchedEffect
        if (!NextEpisodePrefetch.canStart(target)) return@LaunchedEffect
        val isCloud = NextEpisodePrefetch.isCloudItemId(target, repo.configs)
        // 预取跑在独立 scope：位置每次变化都会重启上面的 effect，不能让在途
        // 的预取跟着被取消；同一集只跑一份由预取服务自己保证。
        prefetchScope.launch {
            NextEpisodePrefetch.prefetch(target, isCloud, resolve = { repo.playSource(target) })
        }
    }

    // 物理下一集 / 上一集键入口：读最新的季列表 / 当前集 / 播放回调（换季、
    // 换集后自动跟新）；离场清掉——错误页 / 直播页没有选集，键忽略不报错。
    val navEpisodes by rememberUpdatedState(episodes)
    val navItemId by rememberUpdatedState(load.itemId)
    val navOnPlay by rememberUpdatedState(onPlayEpisode)
    val neighborHandler: (Int) -> Unit = remember(session) {
        { delta ->
            val target = neighborEpisodeId(navEpisodes, navItemId, delta)
            if (target != null) {
                Log.i(TAG, "邻集键：delta=$delta → $target")
                navOnPlay(target)
            } else {
                Log.i(TAG, "邻集键：delta=$delta 无邻集（无选集 / 已到边界），忽略")
            }
        }
    }
    DisposableEffect(ui, neighborHandler) {
        ui.playNeighborEpisode = neighborHandler
        // 只清自己：旧层退场晚于新层注册时别把新回调抹掉。
        onDispose { if (ui.playNeighborEpisode === neighborHandler) ui.playNeighborEpisode = null }
    }

    // 实际输出规格：内核 / 解码方式一词一签（MPV · 硬解 / 软解），分辨率与帧率
    // 拆成独立 chips；动态范围与实际音频输出优先用内核回报的
    // [TvPlaybackState.outputVideo] / [TvPlaybackState.outputAudio]（实际直出 /
    // 降级 / 直通 / 解码），拿不到才退回片源声称格式。实际解码编码在
    // state.videoCodec 里，屏幕层合并展示。路由长文案（kernelNote）不进 chips，
    // 只在信息层 / 设置面板展示。
    val spec = remember(
        load,
        state.outputVideo,
        state.outputAudio,
        state.hardwareDecode,
        actualEngineId,
        ui.softwareDecode,
        softRetry,
        engineFallback,
        media3FallbackReason,
        runtimeSoftFallback,
        embed,
        autoRenderNote,
        renderNote,
    ) {
        val v = load.info?.video
        TvSpec(
            kernel = if (actualEngineId == EngineId.MPV) "MPV" else "Media3",
            // 解码方式显实际生效值：优先内核回报（运行期硬解失败落软解时指示
            // 跟着变），内核还没回报（解码器未起 / 视频链重建中）退回路由 /
            // 软解重建 / 热切状态；embed / GL 等路由细节不进 chips。
            decode = when (state.hardwareDecode) {
                true -> "硬解"
                false -> "软解"
                null -> if (ui.softwareDecode) "软解" else "硬解"
            },
            container = load.container,
            resolution = if (v?.width != null && v?.height != null) "${v.width}×${v.height}" else null,
            frameRate = v?.frameRate?.takeIf { it > 0 }?.let(::fpsLabel),
            dynamicRange = state.outputVideo
                // embed 直出没有 EGL / DV 元数据：内核回报前拿不到时不能退回片源
                // 声称的 Dolby Vision（实际只输出 BL）；等 outputInfo 给真实标签。
                ?: if (v?.dolbyVision == true && !embed) "Dolby Vision" else null,
            degradation = listOfNotNull(
                load.kernelDegradation,
                if (engineFallback > 0) {
                    val reason = summarizeErrorReason(media3FallbackReason)
                    if (reason != null) "Media3 失败 → 回退 mpv（$reason）"
                    else "Media3 失败 → 回退 mpv"
                } else null,
            ).joinToString(" · ").ifBlank { null },
            note = listOfNotNull(
                load.kernelNote,
                if (softRetry > 0) "正在以软件解码重试…" else null,
                if (runtimeSoftFallback) "硬解不可用 → 已回退软解" else null,
                autoRenderNote,
                renderNote,
            ).distinct().joinToString(" · ").ifBlank { null },
            audioOutput = state.outputAudio,
        )
    }

    val surfaceView = remember(session) {
        SurfaceView(context).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    session.attach(holder.surface, width, height)
                    session.attachView(this@apply)
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                    // mpv embed 以 wid(Surface) 建 VO：每次 surfaceChanged 都重设 wid 会
                    // 重建 VO / 重开视频链；embed 只需要首次 attach 的那次 Surface。
                    if (session.skipSurfaceReattach()) return
                    session.attach(holder.surface, w, h)
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    session.detach()
                }
            })
        }
    }

    // Media3 内核的字幕叠层：文本 / PGS 字幕 cue 由 SubtitleView 画（同手机侧
    // PlaybackActivity 的接线口径）；mpv 自己把字画进 Surface，不叠（避免两个
    // 内核各画一份）。不抢焦点不吃按键，只是画。
    val subtitleView = remember(session, actualEngineId) {
        if (actualEngineId != EngineId.MEDIA3) {
            null
        } else {
            SubtitleView(context).apply {
                isClickable = false
                isFocusable = false
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setBottomPaddingFraction(0.08f)
                session.attachAssMediaSubtitleView(this)
            }

        }
    }
    // cue（文本 / PGS 位图）由 SubtitleView 画；ass-media 的 AssSubtitleView 作为其子 View 画 ASS。
    DisposableEffect(session, subtitleView) {
        session.setOnCues { cues ->
            subtitleView?.setCues(cues.cues)
        }
        onDispose {
            session.setOnCues(null)
            subtitleView?.setCues(emptyList())
        }
    }

    CompositionLocalProvider(LocalDvRepo provides repo) {
        TvPlaybackScreen(
            ui = ui,
            title = load.title,
            sourceId = load.sourceId,
            state = state,
            error = error,
            onRetry = session::retry,
            onSeek = onSeek,
            onTogglePause = onTogglePause,
            onCycleAudio = onCycleAudio,
            onToggleSubtitle = onToggleSubtitle,
            seasons = seasons,
            activeSeason = activeSeason,
            episodes = episodes,
            onSeasonSelect = { index -> activeSeason = index },
            onPlayEpisode = onPlayEpisode,
            spec = spec,
            onSelectTrack = { kind, id ->
                when (kind) {
                    TvTrackPanelKind.AUDIO ->
                        id?.let { session.selectTrack(TrackKind.AUDIO, it) }
                    TvTrackPanelKind.SUBTITLE ->
                        session.selectTrack(TrackKind.SUB, id ?: "no")
                }
            },
            onSelectDiscTitle = { index -> session.switchDiscTitle(index) },
            onSetSpeed = { speed ->
                ui.speed = speed
                onSetSpeed(speed)
            },
            onSetAspect = { mode ->
                ui.aspectMode = mode
                onSetAspect(mode)
            },
            aspectMode = ui.aspectMode,
            settings = playbackSettings(
                ui,
                spec,
                playbackPrefs,
                embed,
                kernelSwitchable = kernelSwitchable,
                currentKernel = currentKernelLabel,
                kernelBlockedNote = kernelBlockedNote,
            ),
            onToggleHdrPassthrough = onToggleHdrPassthrough,
            onToggleAudioPassthrough = onToggleAudioPassthrough,
            onToggleAutoNext = onToggleAutoNext,
            // 设置面板传的是「新的 hardwareDecode」；转成 software 再交给会话热切，
            // 成功才改界面状态（Media3 不支持热切，setSoftwareDecode 返回 false）。
            onToggleDecodeMode = { hardware ->
                val software = !hardware
                if (session.setSoftwareDecode(software)) ui.softwareDecode = software
            },
            // 播放中切内核（MPV ↔ Media3）：重建会话续播（仅普通片源，见 kernelSwitchable）。
            // GL ES 2.x 设备上 10-bit 无法用 MPV GL 渲染：直接拦截并写说明，保持
            // Media3 硬解不黑屏（片源元数据缺位深时由会话运行期回退兜住）。
            onSwitchKernel = { target ->
                if (kernelSwitchable.isNotEmpty()) {
                    val targetEngine =
                        if (target.equals("Media3", ignoreCase = true)) EngineId.MEDIA3 else EngineId.MPV
                    if (targetEngine == EngineId.MPV && mpvGlTargetBlocked) {
                        Log.i(TAG, "切内核被阻止：$mpvGlBlockedMessage")
                        renderNote = mpvGlBlockedMessage
                        ui.showNotice(mpvGlBlockedMessage)
                    } else {
                        renderNote = null
                        onSwitchKernel(targetEngine, null, null)
                    }
                }
            },
            // embed 直出（vo=mediacodec_embed）不渲染字幕 / OSD，面板顶部如实提示。
            subtitleNote = if (embed) {
                "embed 直出不渲染字幕；可在设置里把解码方式切到 Media3 后重播"
            } else {
                null
            },

            subtitleOverlay = {
                // AndroidView 的 factory 只跑一次：换集后 session 变了要连 View 一起换。
                // 必须给全屏尺寸，SubtitleView 内的 PGS 位图坐标按 View 宽高计算。
                subtitleView?.let { view ->
                    key(session) {
                        AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
                    }
                }
            },
            assSubtitleOverlay = {},
            video = {
                // AndroidView 的 factory 只跑一次：换集后 session 变了要连 View 一起换。
                key(session) {
                    // embed 直出（vo=mediacodec_embed）与 Media3 直出都不做 VO 缩放：
                    // MediaCodec 的帧会铺满 SurfaceView，所以由壳层按目标比例给
                    // SurfaceView 定尺寸并居中，多出来的区域露出窗口黑底。mpv GL
                    // 由内核自己按比例居中，SurfaceView 保持整屏。
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        val shellAspect = embed || actualEngineId == EngineId.MEDIA3
                        val targetAspect =
                            if (shellAspect) embedAspectRatio(ui.aspectMode, state.videoAspect) else null
                        AndroidView(
                            factory = { surfaceView },
                            modifier = if (targetAspect != null) {
                                Modifier.aspectRatio(targetAspect)
                            } else {
                                Modifier.fillMaxSize()
                            },
                        )
                    }
                }
            },
        )
    }
}

/**
 * 直播直链播放层：绕过媒体库的精简版 [ReadyPlayback]——无详情 / 选集 /
 * 续播 / DV 探测，引擎固定 MPV（同手机 LivePlayback 口径）、startMs=0、
 * allowSelfSigned、不写续播不报进度（[TvPlaybackSession] 的 live 口径）、
 * 无选集（↓ 不开抽屉）、不挂 stall 软解兜底（对齐手机，直播流不适用硬解
 * 活锁兜底的判定）。itemId 用 `live:$url` 占位，不进任何媒体库语义。
 */
@Composable
private fun DirectPlayback(
    title: String,
    url: String,
    headers: List<HttpHeader>,
    proxy: String,
    ui: TvPlaybackUi,
    onSession: (TvPlaybackSession) -> Unit,
    onSessionGone: (TvPlaybackSession) -> Unit,
    hasOtherSession: (TvPlaybackSession) -> Boolean,
    onTogglePause: () -> Unit,
    onCycleAudio: () -> Unit,
    onToggleSubtitle: () -> Unit,
    onSetSpeed: (Float) -> Unit = {},
    onSetAspect: (String) -> Unit = {},
    onToggleHdrPassthrough: (Boolean) -> Unit = {},
    onToggleAudioPassthrough: (Boolean) -> Unit = {},
    onToggleAutoNext: (Boolean) -> Unit = {},
    playbackPrefs: PlaybackPrefs? = null,
) {
    val context = LocalContext.current
    // 会话构造仍要一个仓库实例（直播路径不碰它）：与主界面共用 holder。
    val repo = remember {
        (DvRepoHolder.repo ?: DvRepository(context).also { DvRepoHolder.repo = it })
    }
    val play = remember(url, headers) {
        PlaySource(
            itemId = "live:$url",
            title = title,
            url = url,
            headers = headers,
            isDirect = true,
        )
    }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    // 直链固定先起 mpv GL；运行期发现 >8-bit（RK3528 GL 无法渲染）时退回
    // mpv 硬解直出（embed）并带过倍速 / 比例 / 轨道偏好；live 不续播位置。
    var embedFallback by remember(play.url) { mutableStateOf(false) }
    var handoff by remember(play.url) { mutableStateOf<TvPlaybackHandoff?>(null) }
    var renderNote by remember(play.url) { mutableStateOf<String?>(null) }
    val liveSessionRef = remember { arrayOfNulls<TvPlaybackSession>(1) }
    val session = remember(play.url, embedFallback, handoff) {
        TvPlaybackSession(
            context = context,
            repo = repo,
            source = play,
            engineId = EngineId.MPV,
            dvProfile = null,
            startPositionMs = 0,
            proxy = proxy,
            mediaInfo = null,
            allowSelfSigned = true,
            onStallFallback = null,
            onMpvRenderIncompatible = { _, snapshot ->
                mainHandler.post {
                    if (!embedFallback) {
                        val old = liveSessionRef[0]
                        val apply = {
                            renderNote = "10-bit 视频在此设备无法用 MPV GL 渲染，已改用 mpv 硬解直出（不渲染字幕）"
                            handoff = snapshot
                            embedFallback = true
                        }
                        // 先等旧 GL 会话彻底关闭（渲染线程退出）再换 embed 会话：
                        // 旧 SurfaceView 保持挂载到 close 完成，避免 eglSwapBuffers
                        // 卡在已销毁 Surface 上（timeout 泄漏后 Mali 崩溃）。
                        if (old != null) {
                            old.closeAndThen { mainHandler.post(apply) }
                        } else {
                            apply()
                        }
                    }
                }
            },
            handoff = handoff,
            forceSoftDecode = false,
            live = true,
            mpvEmbed = embedFallback,
        )
    }
    liveSessionRef[0] = session
    DisposableEffect(session) {
        onSession(session)
        onDispose {
            // 只摘自己：Crossfade 退场时旧层 dispose 晚于新会话挂上，
            // 不能把 sessionRef 清成 null。
            onSessionGone(session)
            session.close()
        }
    }

    val state by session.state.collectAsState()
    val error by session.error.collectAsState()

    // 播放中保持常亮（同 ReadyPlayback：暂停 / 出错放开）。
    val activityWindow = androidx.activity.compose.LocalActivity.current?.window
    LaunchedEffect(state.paused, state.ended) {
        if (activityWindow == null) return@LaunchedEffect
        if (!state.paused && !state.ended) {
            activityWindow.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activityWindow.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    DisposableEffect(activityWindow, session) {
        onDispose {
            // 新旧播放层重叠时旧层的 dispose 不能清掉新会话刚挂上的常亮。
            if (!hasOtherSession(session)) {
                activityWindow?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    val surfaceView = remember(session) {
        SurfaceView(context).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    session.attach(holder.surface, width, height)
                    session.attachView(this@apply)
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                    // mpv embed 以 wid(Surface) 建 VO：每次 surfaceChanged 都重设 wid 会
                    // 重建 VO / 重开视频链；embed 只需要首次 attach 的那次 Surface。
                    if (session.skipSurfaceReattach()) return
                    session.attach(holder.surface, w, h)
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    session.detach()
                }
            })
        }
    }
    // SourceBadge 等小组件要读 LocalDvRepo（同 ReadyPlayback 的包裹）。
    CompositionLocalProvider(LocalDvRepo provides repo) {
    TvPlaybackScreen(
        ui = ui,
        title = title,
        sourceId = "",
        state = state,
        error = error,
        onRetry = session::retry,
        // 直播禁 seek：控制条也不出 seek 胶囊，回调留空兜底。
        onSeek = {},
        onTogglePause = onTogglePause,
        onCycleAudio = onCycleAudio,
        onToggleSubtitle = onToggleSubtitle,
        seasons = emptyList(),
        activeSeason = 0,
        episodes = emptyList(),
        onSeasonSelect = {},
        onPlayEpisode = {},
        spec = TvSpec(
            kernel = "MPV",
            // 直播直链固定 mpv：解码方式同样按实际生效值显硬解 / 软解。
            decode = if (ui.softwareDecode) "软解" else "硬解",
            resolution = null,
            dynamicRange = state.outputVideo,
            degradation = null,
            note = renderNote,
            audioOutput = state.outputAudio,
        ),
        onSelectTrack = { kind, id ->
            when (kind) {
                TvTrackPanelKind.AUDIO ->
                    id?.let { session.selectTrack(TrackKind.AUDIO, it) }
                TvTrackPanelKind.SUBTITLE ->
                    session.selectTrack(TrackKind.SUB, id ?: "no")
            }
        },
        onSetSpeed = { speed ->
            ui.speed = speed
            onSetSpeed(speed)
        },
        onSetAspect = { mode ->
            ui.aspectMode = mode
            onSetAspect(mode)
        },
        aspectMode = ui.aspectMode,
        // 直播直链走 mpv：解码方式可热切。
        settings = playbackSettings(ui, null, playbackPrefs),
        onToggleHdrPassthrough = onToggleHdrPassthrough,
        onToggleAudioPassthrough = onToggleAudioPassthrough,
        onToggleAutoNext = onToggleAutoNext,
        onToggleDecodeMode = { hardware ->
            val software = !hardware
            if (session.setSoftwareDecode(software)) ui.softwareDecode = software
        },
        subtitleNote = if (embedFallback) "embed 直出不渲染字幕" else null,
        video = {
            key(session) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    val targetAspect =
                        if (embedFallback) embedAspectRatio(ui.aspectMode, state.videoAspect) else null
                    AndroidView(
                        factory = { surfaceView },
                        modifier = if (targetAspect != null) {
                            Modifier.aspectRatio(targetAspect)
                        } else {
                            Modifier.fillMaxSize()
                        },
                    )
                }
            }
        },
    )
    }
}

/** 帧率标签：整数显整数，否则保留到三位小数（23.976fps / 29.97fps）。 */
internal fun fpsLabel(fps: Double): String =
    if (fps % 1.0 == 0.0) "${fps.toLong()}fps"
    else "%.3f".format(fps).trimEnd('0').trimEnd('.') + "fps"

/**
 * embed 直出的目标显示比例；null 表示整屏拉伸。
 *
 * `vo=mediacodec_embed` 不做缩放：MediaCodec 的帧直接输出到 SurfaceView，View
 * 多大画面就拉伸成多大。所以按模式给 SurfaceView 定尺寸并居中（窗口黑底补边）：
 * - `""`（适应）：跟随片源显示比例（[videoAspect]，含 PAR / 旋转）；
 * - `"16:9"` / `"4:3"`：按指定比例放进屏幕（片源被拉伸到该画幅）；
 * - `"fill"`（拉伸填满）：整屏。
 * 片源比例未知（还没拿到视频参数）时返回 null，先整屏、拿到后自动收紧。
 */
internal fun embedAspectRatio(mode: String, videoAspect: Float?): Float? = when (mode) {
    "16:9" -> 16f / 9f
    "4:3" -> 4f / 3f
    "fill" -> null
    else -> videoAspect?.takeIf { it.isFinite() && it > 0f }
}

/** 10-bit 在 GL ES 2.x 上的内核回退计划（三个互斥/相关判定集中在这里，单测钉住）。 */
internal data class TvKernelFallbackPlan(
    /** 这次请求的是 mpv GL 且 10-bit 在 GL ES 2.x 上不可渲染。 */
    val mpvGlBlocked: Boolean,
    /** 改走 mpv embed 硬解直出（Media3 不可用，或 Media3 失败回退已经用过一次）。 */
    val fallbackToEmbed: Boolean,
    /** 自动改走 Media3 硬解（仅首次，未触发过 Media3 失败回退）。 */
    val autoEngineFallback: Boolean,
)

internal fun tvKernelFallbackPlan(
    requestedEngineId: EngineId,
    requestedRouteSoft: Boolean,
    requestedEmbed: Boolean,
    mpvEmbedFallback: Boolean,
    glEs3: Boolean,
    highBitDepth: Boolean,
    media3FallbackUsable: Boolean,
    engineFallback: Int,
): TvKernelFallbackPlan {
    val blocked = requestedEngineId == EngineId.MPV && !requestedRouteSoft &&
        !requestedEmbed && !mpvEmbedFallback && !glEs3 && highBitDepth
    return TvKernelFallbackPlan(
        mpvGlBlocked = blocked,
        fallbackToEmbed = blocked && (!media3FallbackUsable || engineFallback > 0),
        autoEngineFallback = blocked && media3FallbackUsable && engineFallback == 0,
    )
}

/** 手动切回 MPV 是否仍被 10-bit GL 封锁（目标路由是合法 embed / 软解 / 回退 embed 时不封锁）。 */
internal fun tvMpvKernelSwitchBlocked(targetMpvPlan: TvKernelFallbackPlan): Boolean =
    targetMpvPlan.mpvGlBlocked && !targetMpvPlan.fallbackToEmbed

/** 设置面板的开关键值（从 PlaybackPrefs 读当前值；解码方式看内核能力）。 */
@Composable
private fun playbackSettings(
    ui: TvPlaybackUi,
    spec: TvSpec?,
    prefs: PlaybackPrefs?,
    embed: Boolean = false,
    kernelSwitchable: List<String> = emptyList(),
    currentKernel: String? = null,
    kernelBlockedNote: String? = null,
): TvPlaybackSettings {
    val context = LocalContext.current
    // 读同一个 PlaybackPrefs 实例（Activity 传入）：它里面的 mutableState 才会在
    // choose* 之后触发重组；这里新建实例只会读到旧值。
    val shared = prefs ?: remember(context) { PlaybackPrefs(context.applicationContext) }
    return TvPlaybackSettings(
        hdrPassthrough = shared.hdrPassthrough,
        audioPassthrough = shared.audioPassthrough,
        autoNext = shared.autoNext,
        hardwareDecode = !ui.softwareDecode,
        // 解码方式热切只有 mpv 支持（Media3 走平台解码器）；embed 直出链路也不
        // 支持热切到软解，禁用。拿不到 spec 时按 mpv 默认放行。
        decodeSwitchable = !embed && (spec?.isMpv ?: true),
        kernelSwitchable = kernelSwitchable,
        currentKernel = currentKernel,
        kernelBlockedNote = kernelBlockedNote,
    )
}

/**
 * Media3 失败原因摘要（回退降级说明用，让用户看到 Media3 为何失败）：取首个
 * 非空行并截断；完整文本已在 logcat 的「播放失败」日志里。消息为空返回 null
 * （降级说明落通用文案）。
 */
internal fun summarizeErrorReason(message: String?, maxChars: Int = 80): String? {
    val text = message?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
        ?: return null
    return if (firstLine.length <= maxChars) firstLine else firstLine.take(maxChars) + "…"
}

/** 打点包装：一段取数 / 探测的结果 + 耗时毫秒（起播链路汇总打点用）。 */
private data class Timed<T>(val value: T, val ms: Long)

/** 跑一段并记耗时（块里可以调挂起函数）。 */
private suspend fun <T> timed(block: suspend () -> T): Timed<T> {
    val t = SystemClock.elapsedRealtime()
    val value = block()
    return Timed(value, SystemClock.elapsedRealtime() - t)
}

/**
 * DV profile 定案：原盘跳过；网络源优先用核心 play_source 带出来的 profile，
 * 拿不到再远端探测码流头尾兜底路由；本地文件起播前探一次。
 * （只这一类源付探测延迟：有 DV 嫌疑而服务器元数据缺失 / 撒谎时标志不可信。）
 */
private fun dvProfileForRoute(
    play: PlaySource,
    allowSelfSigned: Boolean,
    userAgent: String,
): Int? {
    if (play.disc) return null
    if (play.url.contains("://")) {
        return play.dvProfile ?: runCatching {
            DolbyVisionProbe.probeRemote(
                play.url,
                // 与播放 / 容器探测同口径：源自带 UA 优先，缺省补统一 UA——
                // 否则 HttpURLConnection 落回 Dalvik 默认 UA 被源站 WAF 挡掉。
                DvUserAgent.withDefault(play.headers, userAgent)
                    .map { it.name to it.value },
                allowSelfSigned,
            )
        }.getOrNull()?.profile
    }
    return runCatching { DolbyVisionProbe.probe(play.url)?.profile }.getOrNull()
}

/**
 * 起播加载：直链 / 引擎路由 / 续播点，和手机侧同一套约定但只留 TV 要用的。
 *
 * 取数并行化（同手机侧 [com.dvplayer.app.PlaybackActivity] 的 load 口径）：
 * playSource / detail / mediaInfo 互不依赖一起起跑；选集链串在 detail 后面、
 * 观看记录链串在选集后面；DV 探测与容器探测串在 playSource 后面；设备能力
 * 探测不依赖片源、与取数链并行。各段 [timed] 打点，返回前汇总成一条「起播
 * 链路」日志——「转半天」类反馈从这一条就能读出慢在哪段。引擎 / DV 的定案
 * 在返回前完成（会话在 [Load.Ready] 之后才打开，起播前定案不变）。
 */
private suspend fun load(
    repo: DvRepository,
    context: Context,
    itemId: String,
    /** 跨源 / Trakt 续播合并意见（秒）：null 无意见、0 从头播、>0 起播候选。 */
    mergedStartMs: Long? = null,
): Load {
    val startedAt = SystemClock.elapsedRealtime()
    Log.i("DvTvPlayback", "load itemId=$itemId")
    return try {
        if (!repo.ready) repo.connect()
        if (repo.connectedCount() == 0) return Load.Failed("没有已连接的媒体源")
        val userAgent = DvUserAgent.of(context)

        val sourceId = itemId.substringBefore(':', "")
        coroutineScope {
            // 下一集可能已经预取过：直接用缓存，省掉一次取地址的往返
            // （同手机 / 桌面端）。取走即删；没命中就照常解析。
            val cachedPlay = NextEpisodePrefetch.take(itemId)
            // 没命中预取时一次取全（媒体信息 + 播放源）：Emby / Jellyfin /
            // 飞牛在核心里共用一轮响应，起播少发请求。
            val bundleDeferred = if (cachedPlay == null) {
                async {
                    timed {
                        runCatchingNoCancellation { repo.mediaBundle(itemId) }.getOrNull()
                    }
                }
            } else {
                null
            }
            val playDeferred = async {
                if (cachedPlay != null) {
                    Log.i("DvTvPlayback", "[Prefetch] 用缓存 $itemId")
                    Timed(cachedPlay, 0)
                } else {
                    val bt = bundleDeferred!!.await()
                    val play = bt.value?.play
                    if (play != null) {
                        Timed(play, bt.ms)
                    } else {
                        // bundle 没取到播放源（失败 / 网盘源不预取直链）：照原路调用拿真实错误或直链。
                        timed { repo.playSource(itemId) }
                    }
                }
            }
            val detailDeferred = async {
                timed { runCatchingNoCancellation { repo.detail(itemId) }.getOrNull() }
            }
            val infoDeferred = async {
                if (bundleDeferred != null) {
                    val bt = bundleDeferred.await()
                    val info = bt.value?.info
                    if (info == null) {
                        // bundle 失败 / 旧核心 / 网盘源无媒体信息：回退原来的
                        // mediaInfo 路径，别因为合并取数丢掉轨道与 DV 信息。
                        timed { repo.mediaInfo(itemId) }
                    } else {
                        Timed(info, bt.ms)
                    }
                } else {
                    timed { repo.mediaInfo(itemId) }
                }
            }
            val episodesDeferred = async {
                val detail = detailDeferred.await().value
                // 选集：和起播同一次 load 里拿，失败不挡播放（抽屉只是没得选）。
                timed {
                    runCatchingNoCancellation { loadEpisodes(repo, detail) }
                        .onFailure { Log.w(TAG, "loadEpisodes 异常：${it.message}") }
                        .getOrDefault(EpisodeBox())
                }
            }
            // 选集抽屉的播放记录：和选集链并行（以前串在选集后面，每集起播多等
            // 一整次 records 往返）；电影 / 视频 / 直播不发请求。
            val recordsDeferred = async {
                val detail = detailDeferred.await().value
                val kind = detail?.kind.orEmpty()
                if (detail == null || kind == "movie" || kind == "video" || kind == "channel") {
                    Timed(emptyList(), 0L)
                } else {
                    timed { runCatchingNoCancellation { repo.records() }.getOrDefault(emptyList()) }
                }
            }
            val cfg = repo.configs.firstOrNull { it.id == sourceId }
            val dvDeferred = async {
                val play = playDeferred.await().value
                timed { dvProfileForRoute(play, cfg?.allowSelfSigned ?: true, userAgent) }
            }
            val probeDeferred = async {
                val play = playDeferred.await().value
                // 容器 / 索引探测（256KB 一次 Range）：MKV 一律优先 mpv（Media3 的
                // MKV seek 在 RK 盒子上不可靠：缺 Cues 是 Unseekable 直接回片头；
                // 有 Cues 也会失败）。飞牛等 HTTP 直链 URL 都不带扩展名
                // （`/media/range/<id>`），不能按后缀判断。探测失败 / 读不到时
                // isMatroska=null（未知，保守按 mpv 优先）；hasCues=null 表示头部
                // 截断无法判断，不等同于无索引。
                timed {
                    if (play.disc) {
                        null
                    } else {
                        runCatching {
                            // 与播放器同口径的身份头：飞牛等源按 UA 识别客户端，探测
                            // 缺统一 UA 时可能被挡（403）→ 容器误判未知拖到 mpv embed。
                            val probeHeaders = DvUserAgent
                                .withDefault(play.headers, userAgent)
                                .map { it.name to it.value }
                            MatroskaProbe.probeInfo(
                                play.url,
                                probeHeaders,
                                cfg?.allowSelfSigned ?: true,
                            )
                        }.getOrNull()
                    }
                }
            }
            // 设备能力探测不依赖片源：与取数链并行（显示 HDR 能力 / GL ES 版本 /
            // 平台硬解集合；mpv embed 直出 Android 上都按能装出 libmpv embed VO
            // 判断，真机 RK3528 上已验证 embed 链路可用）。
            val hdrDeferred = async { timed { DisplayHdrProbe.probe(context) } }
            val glesDeferred = async { timed { com.dvplayer.player.GlesProbe.supportsGlEs3(context) } }
            val hwDeferred = async { timed { VideoDecoderProbe.hardwareCodecs() } }

            val playT = playDeferred.await()
            val play = playT.value
            val detailT = detailDeferred.await()
            val detail = detailT.value
            val infoT = infoDeferred.await()
            val info = infoT.value
            val episodeT = episodesDeferred.await()
            val episodeBox = episodeT.value
            val dvT = dvDeferred.await()
            val dvForRoute = dvT.value
            val probeT = probeDeferred.await()
            val probe = probeT.value
            val hdrT = hdrDeferred.await()
            val hdr = hdrT.value
            val glesT = glesDeferred.await()
            val gles3 = glesT.value
            val hwT = hwDeferred.await()
            val hardwareDecoders = hwT.value
            val recordsT = recordsDeferred.await()
            val records = recordsT.value

            // 门控日志：抽屉开不开全看这两个 size，静默吞失败会查无对证。
            Log.i(
                TAG,
                "选集门控：detail=${detail?.kind ?: "null"} seasons=${episodeBox.seasons.size} " +
                    "eps=${episodeBox.episodes.size} first=${episodeBox.episodes.firstOrNull()?.title?.take(24)}",
            )

            val prefs = PlaybackPrefs(context)
            // TV 侧路由（2026-12 定，见 TvRoutePolicy；2026-12-21 起 AUTO 重建）：
            // - 设备真能输出 DV（显示端 DV + 平台 DV 解码器，无代理）且 HDR 直出开：
            //   P5 / P8 交 Media3 走 MediaCodec 直出 DV（mpv 的 EGL 路径写不了 DV 元数据）；
            // - 无 DV 能力 / 关闭 HDR 直出：一律留 mpv 整形；P5 在支持 embed 的设备上走
            //   embed 硬解保帧率（直出偏色），GL3 / 关 HDR 直出时软解；P7 / P8 硬解优先；
            // - 带代理 / 原盘的源留 mpv（Media3 不走代理 / 不认识原盘结构）；
            // - 非 DV 的 MKV / 容器未知 / 关闭 HDR 直出或 HDR10+ 切 Media3 → mpv（embed
            //   能力优先）；其余编码有平台硬解时交 Media3 硬解，没硬解 mpv 软解兜底。
            val matroska = probe?.isMatroska // 非 MKV 为 false，探测失败为 null
            val media3Seekable = probe?.takeIf { it.isMatroska == true }?.hasCues
            // 规格 chips 的容器标签：探测确认 MKV 才标；其余容器没有可靠的源级
            // 标签（HTTP 直链 URL 也不带扩展名），未知就不标。
            val container = if (matroska == true) "MKV" else null
            val hasSubtitles = info?.subtitles?.isNotEmpty() == true ||
                play.subtitleStreams.isNotEmpty() ||
                probe?.hasSubtitleTracks == true
            val videoCodec = info?.video?.codec ?: play.videoCodec ?: probe?.videoCodec
            val deviceCap = TvRoutePolicy.Device(
                dvDisplay = com.dvplayer.player.HdrType.DOLBY_VISION in hdr.types,
                dvDecoder = hdr.hasDolbyVisionDecoder,
                dvProfiles = hdr.dvDecoderProfiles,
                hardwareDecoders = hardwareDecoders,
                matroska = matroska,
                media3Seekable = media3Seekable,
                hasSubtitles = hasSubtitles,
                mpvEmbed = true,
                glEs3 = gles3,
            )
            val preference = com.dvplayer.player.DecodePreference.fromName(prefs.decodePreference)
            val routeDecision = TvRoutePolicy.decide(
                disc = play.disc,
                dvProfile = dvForRoute,
                hasProxy = !cfg?.proxy.isNullOrBlank(),
                device = deviceCap,
                hdrEnabled = prefs.hdrPassthrough,
                videoCodec = videoCodec,
                preference = preference,
                hdr10PlusToMedia3 = prefs.hdr10PlusToMedia3 && prefs.hdrPassthrough,
            )
            // ClearKey CENC 依赖 mpv 的 lavf 解封装选项，音频直链 Media3 不走：
            // 这两种源无论解码方式选什么都固定走 mpv。
            val forcedMpvReason = when {
                !play.decryptionKey.isNullOrEmpty() -> "加密源需 mpv 解码"
                !play.audioUrl.isNullOrEmpty() -> "音频直链仅 mpv 支持"
                else -> null
            }
            val engineId = if (forcedMpvReason != null) EngineId.MPV else routeDecision.engine
            // 降级 / 实际输出说明：路由改了或 DV 降级 SDR 时写清，别让用户猜。
            // 引擎被加密 / 音频直链钉在 mpv、而路由判的是 Media3 时，原 note
            // （如「手动：Media3 硬解」）与实际引擎不符，改写覆盖原因。
            val kernelNote = when {
                engineId == EngineId.MPV && routeDecision.engine == EngineId.MEDIA3 -> forcedMpvReason
                else -> routeDecision.note
            }
            Log.i(
                TAG,
                "TV 路由：pref=$preference engine=$engineId（dvProfile=$dvForRoute，" +
                    "codec=${info?.video?.codec}，matroska=$matroska，cues=${media3Seekable}，" +
                    "subs=$hasSubtitles，hw=${deviceCap.hardwareDecoders}，gles3=$gles3，embed=${routeDecision.mpvEmbed}，" +
                    "soft=${routeDecision.forceSoftDecode}）mode=${routeDecision.mode}：${kernelNote}",
            )
            // 起播链路汇总打点：各阶段耗时 + 总耗时（与手机侧同一条日志的口径）。
            Log.i(
                TAG,
                "起播链路共 ${SystemClock.elapsedRealtime() - startedAt}ms | " +
                    "playSource=${playT.ms} detail=${detailT.ms} info=${infoT.ms} " +
                    "episodes=${episodeT.ms} records=${recordsT.ms} " +
                    "dv=${dvForRoute ?: "无"}(${dvT.ms}) matroska=${probeT.ms} " +
                    "hdr=${hdrT.ms} gles=${glesT.ms} hw=${hwT.ms}",
            )
            val kernelDegradation = routeDecision.degradation
            val decodeMode = routeDecision.mode?.label

            // 续播：本地记录和服务端记录取较晚的（同手机端）；停在片尾就从头放。
            val local = PlaybackMemory(context).position(play.url)
            val server = play.positionSeconds.coerceAtLeast(0) * 1000
            val saved = maxOf(local, server)
            val durationMs = ((if (play.durationSeconds > 0) play.durationSeconds
                else detail?.runtimeSeconds ?: 0) * 1000)
            val nearEnd = durationMs > 0 && saved >= durationMs - 5_000
            val naturalStartMs = saved.takeIf { it >= 5_000L && !nearEnd } ?: 0L
            // 跨源 / Trakt 合并意见：0 = 别处已看完、从头播；>0 = 起播候选，
            // 与自然续播点取较晚（别处看得更多才前进，不回退本地 / 服务端进度）。
            val startMs = when {
                mergedStartMs == null -> naturalStartMs
                mergedStartMs == 0L -> 0L
                else -> maxOf(naturalStartMs, mergedStartMs * 1000)
            }

            // 顶栏标题：剧集拼「剧名  SxxExx」（对齐桌面端，[episodeTopBarTitle]）；
            // 电影等保持原标题链——过一遍共享的 PlayerTitles：飞牛 / Emby 刮削
            // 失败写的「（未命名）」「(未命名)」不算数，退到详情标题，再退到 itemId。
            val baseTitle = PlayerTitles.realTitle(play.title)
                ?: PlayerTitles.realTitle(detail?.title)
                ?: itemId
            val curRaw = episodeBox.episodes.firstOrNull { it.id == itemId }
            // 剧名 / 季号单独记一份进 [Load.Ready]：切集时 [episodeSwitchTopBarTitle]
            // 拿它和目标集的集号现拼新标题，准备态顶栏不必等新集 load 完成。
            val resolvedSeriesTitle = episodeBox.seriesTitle
                ?: records.firstOrNull { it.itemId == itemId }?.seriesTitle
            // 季号取当前播放集的服务器值优先，退详情、再退当前季容器（与详情页
            // 选集区尾标「选中季服务器季号」同一取数口径；第 0 季照服务器保留）。
            val resolvedSeasonNumber = curRaw?.seasonNumber
                ?: detail?.seasonNumber
                ?: episodeBox.seasons.getOrNull(episodeBox.seasonIndex)?.seasonNumber
            val title = if (detail?.kind == "episode") {
                episodeTopBarTitle(
                    seriesTitle = resolvedSeriesTitle,
                    seasonNumber = resolvedSeasonNumber,
                    episodeNumber = curRaw?.episodeNumber ?: detail?.episodeNumber,
                    fallback = baseTitle,
                )
            } else {
                baseTitle
            }

            // Trakt 观看记录元数据：本地文件没有真实条目，不上报；剧集传
            // 剧名 + 季 / 集号，电影传片名（与顶栏标题同一口径）。总开关与
            // 登录态在会话创建时读快照（桌面端同语义：播放中改动不热切换）。
            val traktClient = com.dvplayer.data.trakt.TraktClient.shared(context)
            val traktInfo = if (detail != null &&
                !itemId.startsWith("file:", ignoreCase = true)
            ) {
                com.dvplayer.data.trakt.TraktScrobbleInfo(
                    title = (resolvedSeriesTitle ?: detail.title ?: baseTitle)
                        .takeIf { it.isNotBlank() }.orEmpty(),
                    year = detail.releaseDate?.take(4)?.toIntOrNull(),
                    series = detail.kind == "episode",
                    tmdbId = detail.tmdbId,
                    imdbId = detail.imdbId,
                    season = resolvedSeasonNumber,
                    episode = curRaw?.episodeNumber ?: detail.episodeNumber,
                    enabled = traktClient.prefs.scrobbleEnabled &&
                        runCatching { traktClient.isLoggedIn() }.getOrDefault(false),
                )
            } else {
                null
            }

            Load.Ready(
                title = title,
                seriesTitle = resolvedSeriesTitle,
                seasonNumber = resolvedSeasonNumber,
                sourceId = sourceId,
                play = play,
                engineId = engineId,
                // 远端探测到的 profile 也传给会话：mpv 起播前就知道是 DV（非 embed 的 P5
                // 先切软解、P7/P8 按 SDR tone-map 呈现），不用等打开文件后补判闪一帧。
                dvProfile = dvForRoute,
                proxy = cfg?.proxy.orEmpty(),
                allowSelfSigned = cfg?.allowSelfSigned ?: true,
                info = info,
                startMs = startMs,
                itemId = itemId,
                seasons = episodeBox.seasons,
                episodes = episodeBox.episodes,
                seasonIndex = episodeBox.seasonIndex,
                records = records,
                decodeMode = decodeMode,
                routeForceSoft = routeDecision.forceSoftDecode,
                container = container,
                kernelNote = kernelNote,
                kernelDegradation = kernelDegradation,
                traktInfo = traktInfo,
            )
        }
    } catch (err: Exception) {
        Load.Failed("${err.javaClass.simpleName}：${err.message ?: "未知错误"}")
    }
}

/**
 * 选集盒子：季列表（无多季容器时为空）、当前季的集、当前季下标、剧名。
 * [seriesTitle] 是整部剧的剧名（集 → 季 → 剧上溯解析；上溯不到为 null），
 * 播放页顶栏「剧名  SxxExx」用它。
 */
private data class EpisodeBox(
    val seasons: List<MediaItem> = emptyList(),
    val episodes: List<MediaItem> = emptyList(),
    val seasonIndex: Int = 0,
    val seriesTitle: String? = null,
)

/**
 * 选集：和手机侧 PlaybackActivity.loadEpisodes 同一条路——
 * 集 → 所属季 → 整部剧拿季列表；季能上溯就用季列表 + 当前季；上溯不到
 * （单层目录）就把当前容器当集源。电影 / 拿不到详情时全空。
 */
private suspend fun loadEpisodes(repo: DvRepository, detail: MediaDetail?): EpisodeBox {
    val kind = detail?.kind.orEmpty()
    if (kind == "movie" || kind == "video" || kind == "channel") return EpisodeBox()
    val seasonId = when (kind) {
        "episode" -> detail?.parentId
        "season" -> detail?.id
        else -> null
    }
    val seriesId = when (kind) {
        "series" -> detail?.id
        // 季详情本身就是季条目：父级 id 就是所属剧集，不用再查一次季详情。
        "season" -> detail?.parentId
        // Emby / Jellyfin 单集详情自带 SeriesId，省掉季详情探测。
        "episode" -> detail?.seriesId?.takeIf { it.isNotBlank() } ?: run {
            val container = seasonId ?: return EpisodeBox()
            runCatchingNoCancellation { repo.detail(container).parentId }.getOrNull()
        }
        else -> null
    }
    if (seriesId != null) {
        // 剧名、季列表、当前季集列表互不依赖：一起发出去，串行会把三轮请求叠起来。
        return coroutineScope {
            val seasonsDeferred = async {
                // 统一走 childrenAll 分批取全：游标源第一页可能不足 200 条但仍有下一页。
                runCatchingNoCancellation { repo.childrenAll(seriesId, pageSize = 200) }
                    .getOrDefault(emptyList())
                    .filter { it.kind == "season" }
            }
            // 当前季的集列表：单集 / 季详情已经知道当前季 id，直接并行取，
            // 不必等季列表回来再按 seasons[idx] 串行发一次（以前每集多等一轮）。
            val directEpisodesDeferred: Deferred<List<MediaItem>>? = if (
                (kind == "episode" || kind == "season") && seasonId != null
            ) {
                async {
                    runCatchingNoCancellation { repo.childrenAll(seasonId) }
                        .getOrDefault(emptyList())
                }
            } else {
                null
            }
            // 剧名：季容器再上溯一级到整部剧（顶栏「剧名  SxxExx」用）。
            // Emby / Jellyfin 详情自带 SeriesName 时不用再查一次。
            // 上溯不到（单层目录等）为 null，顶栏标题再退观看记录 seriesTitle / 原标题链。
            val directTitle = if (kind != "series") detail?.seriesName?.takeIf { it.isNotBlank() } else null
            val seriesTitleDeferred: Deferred<String?>? = if (kind != "series" && directTitle == null) {
                async {
                    runCatchingNoCancellation { repo.detail(seriesId).title }.getOrNull()
                }
            } else {
                null
            }
            val seasons = seasonsDeferred.await()
            val seriesTitle = directTitle ?: seriesTitleDeferred?.await()
            if (seasons.isNotEmpty()) {
                val idx = seasons.indexOfFirst { it.id == seasonId }.takeIf { it >= 0 } ?: 0
                // 分批取全（合并按 Id 去重）：单季可能超一页，以前一次取 500 会截断丢集。
                val eps = directEpisodesDeferred?.await()
                    ?: runCatchingNoCancellation { repo.childrenAll(seasons[idx].id) }
                        .getOrDefault(emptyList())
                return@coroutineScope EpisodeBox(seasons, eps, idx, seriesTitle)
            }
            // 没有季列表（单层目录等）：继续用当前容器取集。
            val fallbackContainer = seasonId ?: detail?.singleChildId ?: detail?.id
            val eps = directEpisodesDeferred?.await() ?: if (fallbackContainer == null) {
                emptyList()
            } else {
                runCatchingNoCancellation { repo.childrenAll(fallbackContainer) }
                    .getOrDefault(emptyList())
            }
            EpisodeBox(episodes = eps, seriesTitle = seriesTitle)
        }
    }
    val containerId = seasonId ?: detail?.singleChildId ?: detail?.id ?: return EpisodeBox()
    // 分批取全（合并按 Id 去重）：单层目录可能超一页，以前一次取 500 会截断丢集。
    val eps = runCatchingNoCancellation { repo.childrenAll(containerId) }
        .getOrDefault(emptyList())
    return EpisodeBox(episodes = eps, seriesTitle = null)
}

/**
 * 剧集顶栏标题：「剧名  SxxExx」——对齐桌面端播放页（macOS
 * `PlayerSession.displayTitle` / Windows `PlayWindow.DisplayTitle`）：剧名、
 * 两个空格、季集徽标（季 / 集号两位补零，如「泪雨王国  S01E03」）。
 *
 * 徽标取 macOS 口径（季 / 集号都补零到两位——SxxExx 是媒体库与刮削命名里
 * 更通用的写法；第 0 季是有效特别篇，照服务器口径保留 S00）。降级原则
 * （数据没有就不摆，别显示怪值）：
 * - 集号缺失或非正：不摆徽标（不编造集号、不显示第0集）；剧名在只摆剧名，
 *   剧名也不在回退 [fallback]；
 * - 季号缺失：徽标只摆集段「Exx」（桌面端口径：无季不编造 S01）；
 * - 剧名缺失（或是刮削占位，见 [PlayerTitles]）：只摆徽标；
 * - 什么都拼不出：回退 [fallback]（原标题链），不摆空标题。
 */
internal fun episodeTopBarTitle(
    seriesTitle: String?,
    seasonNumber: Int?,
    episodeNumber: Int?,
    fallback: String,
): String {
    val series = PlayerTitles.realTitle(seriesTitle)
    val badge = when {
        episodeNumber == null || episodeNumber <= 0 -> null
        seasonNumber != null && seasonNumber >= 0 ->
            "S%02dE%02d".format(seasonNumber, episodeNumber)
        else -> "E%02d".format(episodeNumber)
    }
    return when {
        series != null && badge != null -> "$series  $badge"
        series != null -> series
        badge != null -> badge
        else -> fallback
    }
}

/**
 * 切集时目标集的顶栏标题：切集意图一确定就用当前季的集列表现拼，准备态顶栏
 * 立刻显示新集标题，不必等新集 load 完成——否则切换期间顶栏一直顶着旧集
 * （与手机侧播放页的切集标题同一意图）。
 *
 * 拼装规则与 [episodeTopBarTitle] 完全一致：季 / 集号缺失按它的降级原则省项。
 * 目标集自带季号优先，没有就退回当前集的季号（邻集键 / 自动连播 / 抽屉选集
 * 都在当前季内；跨季直选时目标集不在当前季列表里，拼不出返回 null，准备态
 * 维持无标题，标题随新集 Ready 页一起进来）。
 */
internal fun episodeSwitchTopBarTitle(
    seriesTitle: String?,
    seasonNumber: Int?,
    episodes: List<MediaItem>,
    targetId: String,
): String? {
    val raw = episodes.firstOrNull { it.id == targetId } ?: return null
    val title = episodeTopBarTitle(
        seriesTitle = seriesTitle,
        seasonNumber = raw.seasonNumber ?: seasonNumber,
        episodeNumber = raw.episodeNumber,
        // 拼不出有意义的内容就当没有：准备态宁可不摆标题，不摆旧集名。
        fallback = "",
    )
    return title.takeIf { it.isNotBlank() }
}

/** 集列表 → 抽屉卡：过滤可播、按集号排、标当前集、挂观看进度。 */
internal fun mapEpisodes(
    list: List<MediaItem>,
    currentId: String,
    records: List<PlayRecord> = emptyList(),
): List<TvEpisode> =
    list.filter { it.kind == "episode" || it.isPlayable }
        .sortedBy { it.episodeNumber ?: Int.MAX_VALUE }
        .mapIndexed { index, ep ->
            val numLabel = "第 ${ep.episodeNumber ?: index + 1} 集"
            TvEpisode(
                id = ep.id,
                title = numLabel,
                // 集名：服务端刮削结果在 title 里；没刮削时是文件名或空串，
                // 和集号标签同串就不重复摆第二行。
                name = ep.title.trim().takeIf { it.isNotBlank() && it != numLabel },
                image = ep.backdropPath ?: ep.posterPath,
                current = ep.id == currentId,
                // 观看记录挂在实际播放的条目 id 上（剧集就是那一集），精确
                // 匹配；parentId / seriesId 是「从记录找回容器」用的，不属于
                // 单集，不映射。无记录 = 0，卡上不画进度。
                progress = records.firstOrNull { it.itemId == ep.id }?.progress?.toFloat()
                    ?: 0f,
            )
        }
