package com.dvplayer.app

import android.app.PictureInPictureParams
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import org.json.JSONArray
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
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
import com.dvplayer.core.MediaHub
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.MediaInfo
import com.dvplayer.core.SubtitleStyle
import com.dvplayer.core.PlaySource
import com.dvplayer.core.config.SourceStore
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToastDuration
import com.dvplayer.design.DvToastHost
import com.dvplayer.design.DvToasts
import com.dvplayer.player.DolbyVisionProbe
import com.dvplayer.player.EngineId
import com.dvplayer.player.EngineRouter
import com.dvplayer.player.PlaybackMemory
import com.dvplayer.player.TrackKind
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DvRepoHolder
import com.dvplayer.data.NextEpisodePrefetch
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.childrenAll
import com.dvplayer.data.download.DownloadIndex
import com.dvplayer.ui.phone.data.SubtitleStylePrefs
import com.dvplayer.ui.phone.cast.CastController
import com.dvplayer.ui.phone.cast.CastSheet
import com.dvplayer.ui.phone.cast.CastUiState
import com.dvplayer.ui.phone.cast.CastingScreen
import com.dvplayer.ui.phone.player.PlaybackBrightnessCache
import com.dvplayer.ui.phone.player.PlayerDemo
import com.dvplayer.ui.phone.player.PlayerEpisode
import com.dvplayer.ui.phone.player.PlayerPanel
import com.dvplayer.ui.phone.player.PlayerUiModelFactory
import com.dvplayer.ui.phone.player.PlayerScreen
import com.dvplayer.ui.phone.player.SkipMarker
import com.dvplayer.ui.phone.player.SkipMarkerStore
import com.dvplayer.ui.phone.player.recordSeriesTitleFor
import com.dvplayer.ui.phone.player.skipMarkerKey
import com.dvplayer.ui.phone.player.withEpisodeRecords
import com.dvplayer.ui.phone.ui.isItemWatched
import com.dvplayer.ui.phone.ui.LocalStillLoader
import com.dvplayer.ui.phone.ui.runtimeLabel
import com.dvplayer.ui.phone.player.PlayerUiModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.io.File
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.dvplayer.data.runCatchingNoCancellation

/**
 * 手机播放页。
 *
 * 两种进入方式：
 * - 演示（默认）：用 [PlayerDemo] 的假数据，用来验收布局。
 * - 真实条目：`--es item <sourceId:itemId>`，从 `SourceStore` 读源配置，登录后
 *   取 `detail / playSource / mediaInfo` 再映射成同一个 UI 模型。
 *
 *   adb shell am start -n com.dvplayer.app/.PlaybackActivity \
 *       --es item local-smoke:/path/to/movie.mkv
 *
 *   调试时还可以用 `--es config '<SourceConfig JSON>'` 临时加一个源（不落盘）。
 *
 * 布局验收参数：`--es mode landscape|portrait|info|menu|audio|subtitle|episodes`
 * 和 `--ez no_hide true`（关掉 3 秒自动淡出）。
 */
@OptIn(UnstableApi::class)
class PlaybackActivity : ComponentActivity() {

    private companion object {
        const val TAG = "DvPlayback"

        /**
         * 窗口亮度覆盖：-1 = 跟随系统（BRIGHTNESS_OVERRIDE_NONE）。
         * 起播时设为缓存的调整值或 1f（见 [PlaybackBrightnessCache]），退出时还原成这个值。
         */
        const val BrightnessFollowSystem = -1f

        /** 续播门槛，和桌面版 `PlayerSession.resumeThreshold` 一致（5 秒）。 */
        const val RESUME_MIN_MS = 5_000L

        /**
         * 慢加载软提示阈值：起播取数超过这么久还没就绪，转圈下方小字改
         * 「网络较慢，仍在加载…」并露出轻量「重试」入口。不做硬超时自动
         * 失败——慢源可能只是慢，等不等由用户定。
         */
        const val SlowLoadHintMs = 12_000L

        /**
         * 「点小窗 × 关闭」的确认宽限：退出 PiP 后这么久仍没回到前台，就判定用户点了 ×。
         * 正常路径由 [onStop] 立即停播，这里只是 onStop 不来时的兜底；取值要明显大于
         * 「点小窗回全屏」onResume 的常见延迟，避免误关。
         */
        const val PIP_EXIT_GRACE_MS = 1200L

        /**
         * 切内核交接阶段一等 surfaceDestroyed 的兜底超时：SurfaceView 移出组合后
         * 正常 1–2 帧内回调；极端情况（窗口不可见等）可能不来，超时照走，
         * 不让切换卡死。
         */
        const val SURFACE_GONE_TIMEOUT_MS = 500L

        /**
         * 位置更新静默窗口等几帧：SurfaceView 位置更新以渲染线程异步任务下发，
         * 通常 1 帧内跑完；surfaceDestroyed 落地后再等 2 帧才进阶段二，
         * 保证切换窗口里没有未跑完的位置更新（见 [EngineSwitchHandoff]）。
         */
        const val SURFACE_DRAIN_FRAMES = 2
    }

    /** 最近一次内核报出的视频宽高比，PiP 窗口按它定形状。 */
    private var videoAspect: Float = 16f / 9f

    /** 用户自己转过屏：之后不再被视频比例自动改回去。 */
    private var manualRotation = false

    /** 当前是不是已经进了 PiP（决定是否隐藏控制层）。Compose 要观察它。 */
    private val inPipState = androidx.compose.runtime.mutableStateOf(false)
    private var inPip: Boolean
        get() = inPipState.value
        set(value) {
            inPipState.value = value
        }

    /** 起播之后才允许按 Home 自动进 PiP，加载页 / 错误页不进。 */
    private var playbackReady = false

    /**
     * 「点小窗 × 关闭」判定状态机：组合 onStop / onResume / onPictureInPictureModeChanged
     * 判定「退了 PiP 又没回前台」才停播，不依赖单一回调的先后（系统不保证顺序）。
     * 逻辑在 [PipExitGate]（纯 Kotlin，可单测），这里只负责驱动和执行。
     */
    private val pipExitGate = PipExitGate()

    /** 「点小窗 × 关闭」延迟兜底用的主线程 handler。 */
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 「点小窗 × 关闭」的延迟兜底：宽限期后仍没回到前台，判定用户点了 ×。
     * 不主动释放的话引擎 / 前台服务 / MediaSession 都会残留，音频在后台继续放。
     * 正常由 [onStop] 先命中立即停；这里兜的是 onStop 不来的情形（如进 PiP 时已 STOPPED）。
     */
    private val pipExitConfirm = Runnable {
        // lifecycle 已 RESUMED 说明其实回了全屏（onResume 晚到的边界），不停。
        val inForeground = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        if (pipExitGate.onGraceElapsed(inForeground)) {
            android.util.Log.i(TAG, "点小窗 × 关闭，停播退出（延迟兜底）")
            PlaybackHolder.close()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppContextHolder.set(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // Compose 的播放页根节点是透明的，黑底由窗口提供，SurfaceView 才能透出来。
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        // 起播窗口亮度：用户本次进程内调整过就沿用调整值（[PlaybackBrightnessCache]，
        // 进程级内存、不落盘），没调整过拉到最亮——暗场景 / HDR 在低亮度下观感发灰。
        // 用窗口级覆盖，不改系统设置；退出时还原成跟随系统（见 onDestroy）。
        val startBrightness = PlaybackBrightnessCache.startBrightness
        window.attributes = window.attributes.apply { screenBrightness = startBrightness }
        android.util.Log.d(TAG, "起播窗口亮度：$startBrightness")

        val mode = intent.getStringExtra("mode").orEmpty()
        val landscape = when (mode) {
            "portrait" -> false
            "landscape" -> true
            else -> resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        }

        // 截图 / 验收时给一个确定的方向；正常进入跟随重力。
        requestedOrientation = when (mode) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }

        // 系统返回键（API 33+ 走分发器）：先停播再退出。
        registerBackToStopPlayback()

        applySystemBars(hide = true)

        // 面板可以单独指定，这样横屏（固定 landscape）也能截到面板。
        val panelName = intent.getStringExtra("panel") ?: mode
        val panel = when (panelName) {
            "info" -> PlayerPanel.Info
            "audio" -> PlayerPanel.Audio
            "subtitle" -> PlayerPanel.Subtitle
            "substyle" -> PlayerPanel.SubtitleStyle
            "episodes" -> PlayerPanel.Episodes
            // 验收截图用：直接打开章节 / 弹幕 / 片头片尾面板。
            "chapters" -> PlayerPanel.Chapters
            "danmaku" -> PlayerPanel.Danmaku
            "markers" -> PlayerPanel.Markers
            else -> PlayerPanel.None
        }
        // 横屏默认展示电影；要看剧集选集就加 `--es demo episode`。
        val demo = intent.getStringExtra("demo")
        val noHide = intent.getBooleanExtra("no_hide", false)
        val menuOpen = mode == "menu" || intent.getBooleanExtra("menu", false)
        val itemId = intent.getStringExtra("item")?.takeIf { it.isNotBlank() }
        // 从头播放（详情页「从头播放」钮）：忽略续播点，从 0 起播。
        val fromStart = intent.getBooleanExtra("from_start", false)
        // 跨源 / Trakt 续播合并意见（秒）：没有 = null（按自然续播点起）；
        // 0 = 别处已看完、从头播；>0 = 起播候选（与自然续播点取较晚，不回退）。
        val mergedStartMs = if (intent.hasExtra("resume_ms")) {
            intent.getLongExtra("resume_ms", -1L)
        } else {
            null
        }
        // 详情页点击播放时带过来的片名：打开阶段的播放器壳顶栏就有标题，
        // 和真正播放页同一份标题，不会先出现一个空白的「正在连接」页。
        val playTitle = intent.getStringExtra("title")?.takeIf { it.isNotBlank() }
        // IPTV 直播：直链 + 订阅请求头，不经过媒体库 core。
        val liveUrl = intent.getStringExtra("live_url")?.takeIf { it.isNotBlank() }
        val liveTitle = intent.getStringExtra("live_title")?.takeIf { it.isNotBlank() } ?: "直播"
        val liveProxy = intent.getStringExtra("live_proxy").orEmpty()

        setContent {
            // 播放页固定深色，但强调色跟着设置走（进度条、选中 chip 都由调色板取色）。
            DvTheme(darkTheme = true, accent = AppearancePrefs.accentOf(this@PlaybackActivity)) {
                // 剧照走主界面那个仓库的位图缓存；拿不到就退回占位色块。
                CompositionLocalProvider(
                    LocalStillLoader provides { path -> DvRepoHolder.repo?.bitmap(path) },
                ) {
                    Box(Modifier.fillMaxSize()) {
                        if (liveUrl != null) {
                            LivePlayback(
                                url = liveUrl,
                                title = liveTitle,
                                headers = liveHeaders(intent.getStringExtra("live_headers")),
                                proxy = liveProxy,
                                panel = panel,
                                menuOpen = menuOpen,
                                autoHide = !noHide,
                                onBack = { finish() },
                                onRotate = ::rotateScreen,
                                onPip = ::enterPip,
                            )
                        } else if (itemId == null) {
                            // 演示 / 截图：读本地弹幕设置，总开关的文案与面板状态跟真实入口一致。
                            val demoDanmaku = remember {
                                com.dvplayer.ui.phone.danmaku.DanmakuPrefs(this@PlaybackActivity)
                            }
                            PlayerScreen(
                                model = when (demo) {
                                    "episode" -> PlayerDemo.episode
                                    "film" -> PlayerDemo.film
                                    else -> if (landscape) PlayerDemo.film else PlayerDemo.episode
                                },
                                onBack = { finish() },
                                onRotate = ::rotateScreen,
                                danmakuSettings = demoDanmaku.settings,
                                initialPanel = panel,
                                initialMenuOpen = menuOpen,
                                autoHide = !noHide,
                            )
                        } else {
                            RealPlayback(
                                itemId = itemId,
                                fromStart = fromStart,
                                mergedStartMs = mergedStartMs,
                                initialTitle = playTitle,
                                panel = panel,
                                menuOpen = menuOpen,
                                autoHide = !noHide,
                                onBack = { finish() },
                                onRotate = ::rotateScreen,
                            )
                        }
                        // 统一暗色应用内通知的宿主：播放页里的弹幕导入 / 投屏失败等
                        // 提示经 DvToasts.show 在此显示（替代系统 Toast 的白底卡片）；
                        // 底部居中、最顶层、不参与焦点、不拦截播放控制条按键。
                        DvToastHost(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 56.dp),
                        )
                    }
                }
            }
        }
    }

    /**
     * 返回键 = 退出播放。这里必须显式停播：播放器在 [PlaybackHolder] 上，
     * 只把 Activity 移走的话音频会一直在后台放。
     *
     * API 33+ 的系统返回键不再走 [onBackPressed]，而是 [onBackPressedDispatcher]，
     * 所以要在 onCreate 里注册回调（见 [registerBackToStopPlayback]）。
     * 这个 override 只留给旧版本 / 直接调用 super 的路径。
     */
    @Deprecated("ComponentActivity 的 onBackPressed 在 API 33 之后走 OnBackPressedDispatcher")
    override fun onBackPressed() {
        PlaybackHolder.close()
        super.onBackPressed()
    }

    /**
     * 注册返回键回调：先停播再退出。
     *
     * 之前只在 `onBackPressed()` 里 close，API 33+ 的系统返回键绕过了它，
     * 结果 Activity 退出了、播放器还在后台放（实测按返回后 MediaSession 仍是
     * PLAYING、前台服务也还在）。这里走官方分发器，所有版本都能收到。
     */
    private fun registerBackToStopPlayback() {
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    PlaybackHolder.close()
                    finish()
                }
            },
        )
    }

    /**
     * 退出播放页：窗口淡出交还主界面。
     *
     * 所有退出路径（返回键、关闭按钮、定时关闭）都走 [finish]，统一在这里套
     * 窗口级淡出；系统关闭动画时 [PlaybackTransitions.close] 自动退化为直接切换。
     * 起播 / 停播不等这个动画。
     */
    override fun finish() {
        super.finish()
        PlaybackTransitions.close(this)
    }

    /**
     * 退出 PiP 后回到前台 = 点小窗回全屏：继续播放，撤销「点 × 关窗」的停播确认。
     * [onResume] 与 [onPictureInPictureModeChanged] 的先后系统不保证；无论哪个先到，
     * 延迟兜底里还会再核对一次 lifecycle 状态，不会误关。
     */
    override fun onResume() {
        super.onResume()
        if (pipExitGate.onResume()) {
            android.util.Log.i(TAG, "退出 PiP 后回全屏，继续播放")
            mainHandler.removeCallbacks(pipExitConfirm)
        }
    }

    /**
     * 退出 PiP 后进后台（没回前台）= 用户点了 × 关小窗：立即停播退出。
     * 只按 Home 进后台、或正常后台（没退 PiP）时 pending 为 false，不走这里。
     *
     * 非退 PiP 的普通进后台（HOME / 息屏 / 锁屏 / 切应用）：暂停播放
     * （[PlaybackHolder.pauseForBackground]，保留进度，回前台自动恢复）。
     * 画中画里小窗还在用户眼前，不算退场，不暂停。退页（isFinishing）
     * 也不暂停——onDestroy 直接关会话。
     */
    override fun onStop() {
        super.onStop()
        android.util.Log.i(TAG, "onStop finishing=$isFinishing pending=${pipExitGate.pending} inPip=$inPip")
        if (pipExitGate.onStop(isFinishing)) {
            mainHandler.removeCallbacks(pipExitConfirm)
            android.util.Log.i(TAG, "点小窗 × 关闭，停播退出（onStop）")
            PlaybackHolder.close()
            finish()
        } else if (!isFinishing && !inPip) {
            PlaybackHolder.pauseForBackground()
        }
    }

    /**
     * 回前台（首次进入 / 从 HOME / 息屏回来）：只恢复「进后台时替用户暂停的」
     * 播放（[PlaybackHolder.resumeFromBackground] 判定，用户手选的暂停不动）。
     */
    override fun onStart() {
        super.onStart()
        PlaybackHolder.resumeFromBackground()
    }

    override fun onDestroy() {
        // 清掉「点 × 关窗」的延迟兜底任务：正常路径（onResume / onStop）已撤销它，
        // 这里是兜底——避免 Activity 销毁后 Handler 仍短暂持有它、任务也不会在销毁后再执行。
        mainHandler.removeCallbacks(pipExitConfirm)
        // 只有真正退出（finish）才停播。旋转 / 进后台也会走到 onDestroy，
        // 那时 isFinishing 是 false，播放要继续（画面由 detachSurface 断开）。
        // 这里再兜一次底：无论从哪条路 finish（关闭按钮、定时关闭、返回键），
        // 都保证内核被释放，不会留下后台音频。
        if (isFinishing) {
            PlaybackHolder.close()
            // 真正退出播放页：预取的地址和服务器会话不再留着（同桌面端关窗）。
            NextEpisodePrefetch.clear()
        }
        // 亮度还原成跟随系统，即进入播放页之前的亮度。会话亮度缓存不清：
        // 本进程内再进播放页仍沿用用户调整过的值（见 PlaybackBrightnessCache）。
        runCatching {
            window.attributes = window.attributes.apply {
                screenBrightness = BrightnessFollowSystem
            }
        }
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applySystemBars(hide = true)
    }

    /**
     * 进入画中画。
     *
     * 比例取内核报的视频比例：横屏片是宽窗口，竖屏短剧是窄窗口，
     * 系统给 PiP 的默认形状（近正方形）会把两种都裁掉。
     *
     * API 31+ 这里也必须手动调 enterPictureInPictureMode：系统只在
     * 「PAUSING + autoEnter 启用」时才跳过客户端请求（Home 键 auto-enter 那条路），
     * 按钮主动点击时 Activity 还是 RESUMED，不会被跳过。旧实现在 31+ 直接 return，
     * 12+ 上点按钮就毫无反应（7ed1080 引入的回归）；auto-enter 只接管「按 Home 离开」。
     */
    private fun enterPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        if (inPip) return
        // API 31+ 顺手刷一遍 auto-enter 注册：退出小窗后按 Home 还要能自动进。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) syncAutoEnterPip()
        val ok = runCatching { enterPictureInPictureMode(pipParams(auto = playbackReady && !inPip)) }.getOrDefault(false)
        android.util.Log.i(TAG, "进入 PiP -> $ok（比例 ${"%.3f".format(videoAspect)}）")
    }

    /** API 31+ 的 auto-enter：媒体就绪才注册，加载中/出错时撤销，避免黑屏小窗。 */
    private fun syncAutoEnterPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val ok = runCatching {
            setPictureInPictureParams(pipParams(auto = playbackReady && !inPip))
        }.isSuccess
        android.util.Log.i(
            TAG,
            "PiP auto-enter=${playbackReady && !inPip} 已提交 -> $ok（比例 ${"%.3f".format(videoAspect)}）",
        )
    }

    /** PiP 参数：按真实视频比例取常见宽高比。 */
    private fun pipParams(auto: Boolean): PictureInPictureParams {
        val aspect = videoAspect.takeIf { it > 0.1f && it < 10f } ?: (16f / 9f)
        // 用 16:9 / 4:3 / 9:16 这类常见比例近似，避免 Rational 化简出 1:1。
        val (num, den) = when {
            aspect >= 1.9f -> 21 to 9      // 2.35:1 这类宽银幕，PiP 窗口有上限
            aspect >= 1.6f -> 16 to 9
            aspect >= 1.4f -> 3 to 2
            aspect >= 1.2f -> 4 to 3
            aspect >= 1.0f -> 1 to 1
            aspect >= 0.7f -> 3 to 4
            else -> 9 to 16                 // 竖屏短剧
        }
        val builder = PictureInPictureParams.Builder().setAspectRatio(Rational(num, den))
        // setAutoEnterEnabled 是 API 31 才有的（Android 12）。minSdk 26 上直接调
        // 会 NoSuchMethodError，所以必须按版本判断。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) builder.setAutoEnterEnabled(auto)
        return builder.build()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        android.util.Log.i(TAG, "PiP 模式：$isInPictureInPictureMode pending=${pipExitGate.pending}")
        // PiP 里不显示系统栏，退出时按方向恢复。
        if (!isInPictureInPictureMode) {
            applySystemBars(hide = true)
            // 退出 PiP 有两种后续：点小窗回全屏（接着 onResume，继续播），或点 × 关窗
            // （Activity 停在后台，需停播）。置 pending，由 onResume 撤销 / onStop 立即停 /
            // 延迟兜底确认。已在退出流程（finish）里就不必再判定。
            if (pipExitGate.onPipExit(isFinishing)) {
                mainHandler.removeCallbacks(pipExitConfirm)
                mainHandler.postDelayed(pipExitConfirm, PIP_EXIT_GRACE_MS)
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // API 31+ 按 Home 由 auto-enter 接管（参数已在 syncAutoEnterPip 注册）；
        // 这里再手动调只会在 PAUSING 态被系统跳过，白刷一条警告。
        // 26–30 才手动进（加载中 / 错误页不进，避免把小窗留成黑屏）。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return
        if (playbackReady) enterPip()
    }

    private fun rotateScreen() {
        manualRotation = true
        requestedOrientation =
            if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                // SENSOR_LANDSCAPE：横屏后手机翻 180° 画面跟着转，和桌面端一致。
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
    }

    private fun applySystemBars(hide: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hide) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            controller.isAppearanceLightStatusBars = false
        }
    }

    /** 回到前台 / 弹过系统 UI 之后重新进沉浸，横竖屏都一样。 */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applySystemBars(hide = true)
    }

    /** IPTV 直播：把直链和请求头交给同一个播放页，不读媒体库。 */
    @Composable
    private fun LivePlayback(
        url: String,
        title: String,
        headers: List<HttpHeader>,
        proxy: String,
        panel: PlayerPanel,
        menuOpen: Boolean,
        autoHide: Boolean,
        onBack: () -> Unit,
        onRotate: () -> Unit,
        onPip: () -> Unit,
    ) {
        val play = remember(url, headers) {
            PlaySource(
                itemId = "live:$url",
                title = title,
                url = url,
                headers = headers,
                isDirect = true,
            )
        }
        val model = remember(url, title) {
            PlayerUiModelFactory.from(
                detail = null,
                play = play,
                info = null,
                sourceName = "直播",
                sourceKind = "iptv",
                engine = "mpv",
            )
        }
        RealPlayerScreen(
            model = model,
            play = play,
            engineId = EngineId.MPV,
            dvProfile = null,
            proxy = proxy,
            allowSelfSigned = true,
            mediaInfo = null,
            markerKey = "live:$url",
            danmakuTitle = null,
            danmakuEpisode = null,
            danmakuYear = null,
            // IPTV 直播没有选集，不用拉观看记录。
            episodeRecords = null,
            onEpisodePanelOpened = {},
            panel = panel,
            menuOpen = menuOpen,
            autoHide = autoHide,
            onBack = onBack,
            onRotate = onRotate,
            onPip = onPip,
            onPlayEpisode = {},
        )
    }

    /** 直播请求头：`[{name,value}]`；解析失败就当没有。 */
    private fun liveHeaders(raw: String?): List<HttpHeader> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val name = item.optString("name")
                val value = item.optString("value")
                if (name.isBlank()) null else HttpHeader(name, value)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    // —— 真实条目 ——

    private sealed interface Load {
        data object Loading : Load
        data class Ready(
            val model: PlayerUiModel,
            val play: PlaySource,
            val engine: EngineId,
            val dvProfile: Int?,
            /** 这个源的 HTTP 代理；空表示直连。 */
            val proxy: String,
            /** 源配置的「允许自签名证书」；false 时播放会话打开 TLS 校验。 */
            val allowSelfSigned: Boolean,
            /**
             * 服务器的媒体信息（ffprobe 读到的轨道表）。
             *
             * 原盘 remux 的 mpv 轨常常只有容器标题（`HDMV PGS_SUBTITLE`）、
             * `lang` 也是空的，光看内核轨分不出中文。桌面端就是拿这份表按轨序
             * 补语言、并按它决定默认选哪条字幕，这里照搬。
             */
            val info: MediaInfo?,
            /** 片头片尾标记的键：剧用剧名（同一部剧所有集通用），电影用它自己的条目 id。 */
            val markerKey: String,
            /** 弹幕匹配的剧名（电影为片名）。 */
            val danmakuTitle: String?,
            /** 弹幕匹配的集号；null 表示电影。 */
            val danmakuEpisode: Int?,
            /** 年份（有就带上，匹配时优先同年）。 */
            val danmakuYear: Int?,
            /** 弹幕匹配：播放源当前集的标题（综艺的日期 / 期号 / 上/下标记）。 */
            val danmakuEpisodeTitle: String? = null,
            /** 弹幕匹配：播放源集数（索引兜底护栏用）。 */
            val danmakuEpisodeCount: Int? = null,
            /** 本会话使用的 hub；仓库长期 hub 只借用，自带 hub 由播放器关闭。 */
            val mediaHub: MediaHub? = null,
            val ownsMediaHub: Boolean = false,
            /**
             * Trakt 观看记录上报的条目元数据；null = 不上报（直播 / 本地文件 /
             * 核心不可用）。总开关与登录态在组装时判掉（会话创建读快照）。
             */
            val traktInfo: com.dvplayer.data.trakt.TraktScrobbleInfo? = null,
        ) : Load

        data class Failed(val message: String) : Load
    }

    @Composable
    private fun RealPlayback(
        itemId: String,
        fromStart: Boolean = false,
        /** 跨源 / Trakt 续播合并意见（秒）：null 无意见、0 从头播、>0 起播候选。 */
        mergedStartMs: Long? = null,
        initialTitle: String? = null,
        panel: PlayerPanel,
        menuOpen: Boolean,
        autoHide: Boolean,
        onBack: () -> Unit,
        onRotate: () -> Unit,
    ) {
        // 选集：点了另一集就换 itemId 重新取播放源，不用退出播放页。
        var playingItemId by remember(itemId) { mutableStateOf(itemId) }
        // 切集期间显示的标题：切集意图一确定就用当前选集表现拼新集名（见
        // [PlayerUiModelFactory.episodeSwitchTitle]），准备态顶栏立刻换新——
        // 不等新集 load 完成，否则切换期间顶栏一直顶着起播时的旧集标题。
        var switchingTitle by remember(itemId) { mutableStateOf<String?>(null) }
        // 重跑取数次数：慢加载软提示的「重试」与加载失败蒙层的「重试」都靠它。
        var retryNonce by remember(itemId) { mutableStateOf(0) }
        val state by produceState<Load>(Load.Loading, playingItemId, retryNonce) {
            // produceState 换 key 只重启 producer、不会把 state 重置回 initialValue；
            // 不先清回 Loading 的话，整段取地址期间旧播放页会残留（旧会话已关）。
            value = Load.Loading
            value = withContext(Dispatchers.IO) { load(playingItemId) }
        }

        // 慢加载软提示：取数超过 [SlowLoadHintMs] 还没就绪，胶囊文案改「网络较
        // 慢，仍在加载…」并露出「重试」入口。不做硬超时自动失败——慢源可能
        // 只是慢，用户自己决定等还是重试。key 带 retryNonce：点了重试后取数
        // 重跑（state 还是同一个 Loading 对象、key 不变），计时要重新起。
        var slowLoad by remember(playingItemId, retryNonce) { mutableStateOf(false) }
        LaunchedEffect(state, retryNonce) {
            slowLoad = false
            if (state is Load.Loading) {
                delay(SlowLoadHintMs)
                slowLoad = true
            }
        }

        // 选集面板的观看记录：和「观看」页继续观看同源（核心 records()）。
        // 起播时不拉——records() 是服务器请求（Emby /Items/Resume、飞牛
        // /play/list），拉它会拖慢起播；起播就绪后在后台先拉一份，选集面板
        // 每次打开再刷一次（「打开即最新」）。失败 / 核心没就绪就当没有记录，
        // 只是不显示进度，不挡播放。换集时 remember 归零，随新 load 重拉。
        var episodeRecords by remember(playingItemId) { mutableStateOf<List<PlayRecord>?>(null) }
        val recordScope = rememberCoroutineScope()
        val refreshEpisodeRecords: () -> Unit = {
            recordScope.launch {
                val repo = DvRepoHolder.repo
                val fresh = withContext(Dispatchers.IO) {
                    runCatchingNoCancellation { repo?.records() }.getOrNull()
                }
                // 拿到才覆盖：核心没就绪 / 请求失败时保留上一份快照。
                // 历史上下文只放行非隐私源记录；正在播放的隐私源自身记录照常放行。
                if (fresh != null) {
                    val currentSourceId = playingItemId.substringBefore(':')
                    episodeRecords = if (repo != null) {
                        fresh.filter { !repo.isPrivateSource(it.sourceId) || it.sourceId == currentSourceId }
                    } else {
                        fresh
                    }
                }
            }
        }
        // 有选集才值得拉：电影没有集，面板也不会停在选集上。
        val hasEpisodes = (state as? Load.Ready)?.model?.episodes?.isNotEmpty() == true
        LaunchedEffect(hasEpisodes, playingItemId) {
            if (hasEpisodes) refreshEpisodeRecords()
        }

        // 准备态 / 失败页的返回也要先释放可能仍活着的会话（例如 Activity 重建时
        // 旧会话还在 PlaybackHolder 里播放），不能只 finish()。
        val closeAndBack: () -> Unit = {
            PlaybackHolder.close()
            onBack()
        }

        // 单屏状态机：点播放 / 切集都留在播放页里——取数期间是准备态壳
        // （顶栏 + 交互门控控制条 + 轻量转圈），失败盖页内错误蒙层；数据就绪后
        // 同一屏换成带内核的播放页。不再有「加载壳 → 播放页」的整页换页。
        val ready = state as? Load.Ready
        if (ready != null) {
            RealPlayerScreen(
                model = ready.model,
                fromStart = fromStart,
                mergedStartMs = mergedStartMs,
                traktInfo = ready.traktInfo,
                play = ready.play,
                engineId = ready.engine,
                dvProfile = ready.dvProfile,
                proxy = ready.proxy,
                allowSelfSigned = ready.allowSelfSigned,
                mediaInfo = ready.info,
                mediaHub = ready.mediaHub,
                ownsMediaHub = ready.ownsMediaHub,
                markerKey = ready.markerKey,
                danmakuTitle = ready.danmakuTitle,
                danmakuEpisode = ready.danmakuEpisode,
                danmakuYear = ready.danmakuYear,
                danmakuEpisodeTitle = ready.danmakuEpisodeTitle,
                danmakuEpisodeCount = ready.danmakuEpisodeCount,
                episodeRecords = episodeRecords,
                onEpisodePanelOpened = refreshEpisodeRecords,
                panel = panel,
                menuOpen = menuOpen,
                autoHide = autoHide,
                onBack = closeAndBack,
                onRotate = onRotate,
                onPip = ::enterPip,
                onPlayEpisode = { id ->
                    if (id != playingItemId) {
                        // 先停旧会话：新的一集要重新登录取直链，别让上一集继续响。
                        PlaybackHolder.close()
                        // 旧会话关了就不再是「可进 PiP」的状态：重置就绪标记并
                        // 撤销 auto-enter 注册，避免准备期按 Home 把黑屏缩成小窗。
                        playbackReady = false
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) syncAutoEnterPip()
                        // 新集标题先拼好：切集意图一确定，准备态顶栏立刻显示
                        // 新集名，不等 load 完成（拼不出时保持 null，退回原
                        // 标题，与修复前一致）。
                        switchingTitle = PlayerUiModelFactory.episodeSwitchTitle(
                            (state as? Load.Ready)?.model,
                            id,
                        )
                        playingItemId = id
                    }
                },
            )
        } else {
            PlayerPreparingShell(
                title = switchingTitle ?: initialTitle,
                slow = slowLoad && state is Load.Loading,
                error = (state as? Load.Failed)?.message,
                onRetry = { retryNonce++ },
                onBack = closeAndBack,
                onRotate = onRotate,
                autoHide = autoHide,
            )
        }
    }

    /**
     * 准备中 / 加载失败的壳：单屏状态机的一半。界面始终是播放页（顶栏 + 交互
     * 门控控制条 + 黑视频区），中间浮轻量转圈；超过慢阈值露出「重试」，失败盖
     * 页内错误蒙层。顶栏关闭钮任何时候可点。
     */
    @Composable
    private fun PlayerPreparingShell(
        title: String?,
        slow: Boolean,
        error: String?,
        onRetry: () -> Unit,
        onBack: () -> Unit,
        onRotate: () -> Unit,
        autoHide: Boolean,
    ) {
        val model = remember(title) { PlayerUiModelFactory.placeholder(title) }
        PlayerScreen(
            model = model,
            onBack = onBack,
            onRotate = onRotate,
            autoHide = autoHide,
            preparing = true,
            slowLoad = slow,
            onRetryLoad = onRetry,
            loadError = error,
            // 根节点透明，黑底由窗口提供；准备期没有视频 surface，就是黑底。
            background = androidx.compose.ui.graphics.Color.Transparent,
            video = {},
        )
    }

    /** 带真内核的播放页：SurfaceView 出画，进度 / 暂停 / 倍速 / 轨道都走内核。 */
    @Composable
    private fun RealPlayerScreen(
        model: PlayerUiModel,
        // 从头播放：忽略续播点从 0 起播（详情页「从头播放」钮经 intent 传入）。
        fromStart: Boolean = false,
        // 跨源 / Trakt 续播合并意见（秒）：null 无意见、0 从头播、>0 起播候选。
        mergedStartMs: Long? = null,
        /** Trakt 观看记录上报的条目元数据；null = 不上报（直播 / 本地文件）。 */
        traktInfo: com.dvplayer.data.trakt.TraktScrobbleInfo? = null,
        play: PlaySource,
        engineId: EngineId,
        dvProfile: Int?,
        proxy: String,
        allowSelfSigned: Boolean,
        mediaInfo: MediaInfo?,
        /** 本会话借用的核心 hub；自定义源的动态媒体代理会话挂在它上面。 */
        mediaHub: MediaHub? = null,
        ownsMediaHub: Boolean = false,
        markerKey: String,
        danmakuTitle: String?,
        danmakuEpisode: Int?,
        danmakuYear: Int?,
        /** 播放源当前集的标题（综艺的日期 / 期号）：弹幕按集对齐用。 */
        danmakuEpisodeTitle: String? = null,
        /** 播放源集数：弹幕索引兜底护栏用。 */
        danmakuEpisodeCount: Int? = null,
        /** 选集面板的观看记录快照；null = 还没拉到 / 拉失败。 */
        episodeRecords: List<PlayRecord>?,
        /** 选集面板被打开：再刷一次记录（打开即最新）。 */
        onEpisodePanelOpened: () -> Unit,
        panel: PlayerPanel,
        menuOpen: Boolean,
        autoHide: Boolean,
        onBack: () -> Unit,
        onRotate: () -> Unit,
        onPip: () -> Unit,
        onPlayEpisode: (String) -> Unit,
    ) {
        val context = LocalContext.current

        // 当前内核：菜单里切换会重建 session（同一个 play / 位置继续）。
        var currentEngine by remember(play.url) { mutableStateOf(engineId) }
        // 回滚时 [PlaybackHolder] 会把挂起的旧会话挂回来，但 Compose 的 remember
        // 不会自己重跑。加一个版本号当 key，回滚后强制重新取一次 session——那时
        // open() 发现「同一个片 + 同一个内核」会直接返回挂回来那个，不会重新打开流。
        var sessionVersion by remember(play.url) { mutableStateOf(0) }
        // 切内核重建 session 时，用这个把位置接上。
        var lastKnownPositionMs by remember(play.url) { mutableStateOf(0L) }

        // 切内核两阶段交接：null = 没有交接在途，SurfaceView 照常跟随 session。
        // 时序说明见 [EngineSwitchHandoff]。
        var handoff by remember(play.url) { mutableStateOf<EngineSwitchHandoff?>(null) }
        // 阶段一静默信号：被摘除的 SurfaceView 的 surfaceDestroyed 已落地。
        // 交接开始时复位、SurfaceView 回调销毁时写入、交接协程等待它。
        val surfaceGone = remember { mutableStateOf(false) }

        // 切内核交接主流程：阶段一（摘除旧 SurfaceView → 等 surfaceDestroyed →
        // 等位置更新静默）与阶段二（重建 session / 回滚 + 新 SurfaceView attach）
        // 严格串行，消除 SurfaceView 重建与位置更新事务并发的竞态。各步打时序
        // 日志，验收时据此确认切换窗口已串行化。
        LaunchedEffect(handoff) {
            val h = handoff ?: return@LaunchedEffect
            val what = if (h.targetEngine == null) "回滚" else "切到 ${h.targetEngine}"
            val t0 = android.os.SystemClock.elapsedRealtime()
            android.util.Log.i(TAG, "切换交接 · 阶段一：$what · 旧 SurfaceView 已移出组合，等 surfaceDestroyed t=$t0")
            val gone = withTimeoutOrNull(SURFACE_GONE_TIMEOUT_MS) {
                snapshotFlow { surfaceGone.value }.first { it }
                true
            }
            val t1 = android.os.SystemClock.elapsedRealtime()
            if (gone == null) {
                android.util.Log.w(
                    TAG,
                    "切换交接 · ${SURFACE_GONE_TIMEOUT_MS}ms 内未收到 surfaceDestroyed（极端情况），按超时继续 t=$t1",
                )
            } else {
                android.util.Log.i(TAG, "切换交接 · surfaceDestroyed 已落地 t=$t1（+${t1 - t0}ms）")
            }
            // 静默窗口：等渲染线程在途的位置更新任务跑完（见 SURFACE_DRAIN_FRAMES）。
            repeat(SURFACE_DRAIN_FRAMES) { withFrameNanos { } }
            val t2 = android.os.SystemClock.elapsedRealtime()
            android.util.Log.i(
                TAG,
                "切换交接 · 静默完成 t=$t2（+${t2 - t1}ms）· 阶段二：" +
                    (if (h.targetEngine == null) "回滚接回旧会话" else "重建 session → ${h.targetEngine}"),
            )
            val target = h.targetEngine
            if (target == null) {
                // 回滚：丢掉失败的新会话，把挂起的旧会话接回来。它的解复用缓冲
                // 还在，不用重新打开流，画面很快就回来。
                val back = PlaybackHolder.rollback()
                if (back != null) {
                    currentEngine = back.engineId
                    sessionVersion++
                }
            } else {
                currentEngine = target
            }
            handoff = null
        }

        // 选集播放记录：按 itemId 映射到集上（与「观看」页继续观看同源、
        // 同阈值）。记录还没拉到时原样返回，面板只是暂不显示进度。
        val episodesWithRecords = remember(model.episodes, episodeRecords) {
            withEpisodeRecords(model.episodes, episodeRecords.orEmpty())
        }

        // 续播：本地记录和服务端记录取较晚的那个。
        // 桌面版只读服务端（`PlayerSession.resumePoint(for:)` 用 `source.positionSeconds`，
        // 门槛 `resumeThreshold` = 5 秒）。Android 另有本地 `PlaybackMemory`，按
        // 完整 URL 存、退出时写；取较晚的那个既不会丢掉服务端的进度（换线路 /
        // 换设备后本地 key 对不上），也不会因为服务端上报慢半拍而回退。
        // 不能走 PlaybackController.resume：local 源首播的 durationSeconds 是 0，
        // 会被它当成「时长未知」直接放弃续播。
        val startMs = remember(play.url, play.positionSeconds, fromStart, mergedStartMs) {
            val local = PlaybackMemory(context).position(play.url)
            val server = play.positionSeconds.coerceAtLeast(0) * 1000
            val saved = maxOf(local, server)
            // 停在片尾就从头放，和桌面版同一个意图（`start >= duration - 1` 秒）。
            // 时长用 [model.durationMs]：它已经是「play.durationSeconds →
            // detail.runtimeSeconds」的兜底结果；仍是 0 表示服务端没给时长，
            // 这时不做片尾判断（桌面版也是 `source.durationSeconds > 0` 才算）。
            // 飞牛短剧集常常两个都没值，那种情况由内核报出时长后，在
            // [PlaybackSession] 的 pendingSeek 里再兜一次。
            val knownDuration = model.durationMs
            val nearEnd = knownDuration > 0 && saved >= knownDuration - 5_000
            val result = saved.takeIf { it >= RESUME_MIN_MS && !nearEnd } ?: 0L
            // 跨源 / Trakt 合并意见：0 = 别处已看完、从头播；>0 = 起播候选，
            // 与自然续播点取较晚（别处看得更多才前进，不回退本地 / 服务端进度）。
            val merged = if (fromStart) {
                0L
            } else if (mergedStartMs == null) {
                result
            } else if (mergedStartMs == 0L) {
                0L
            } else {
                maxOf(result, mergedStartMs * 1000)
            }
            android.util.Log.i(
                TAG,
                "续播位置 local=$local server=$server duration=$knownDuration " +
                    "nearEnd=$nearEnd merged=$mergedStartMs -> $merged",
            )
            merged
        }
        // 片头片尾标记：先读出来，起播位置要按片头标记调整。会话本身已经在
        // 第一次拿到时长时处理 pendingSeek，这里把目标位置交给它，避免 UI
        // 在 mpv loading 阶段抢先 seek（会丢）。
        val markerStore = remember { SkipMarkerStore(File(context.filesDir, "skip-markers.json")) }
        var marker by remember(markerKey) { mutableStateOf(markerStore.marker(markerKey)) }
        val launchStartMs = remember(play.url, marker.introEndMs, startMs) {
            marker.introTarget(startMs, model.durationMs) ?: startMs
        }
        // 起播时跳没跳片头只算一次：中途标记 / 切内核不能补弹「已跳过片头」，
        // 那时播放位置已经在走了。
        val startNotice = remember(play.url) {
            if (launchStartMs > startMs) "已跳过片头" else null
        }
        // 用 State 包一层，让 remember 的 key 只跟内核走，读到的是最新位置。
        val resumePosition by rememberUpdatedState(lastKnownPositionMs)
        // 会话在 PlaybackHolder 上（进程级）：Activity 被回收 / 旋转都不中断播放，
        // 这里只是拿一个引用。
        // 代理变了也要重建内核：mpv 的 http-proxy 只在打开流时读一次。
        val session = remember(play.url, currentEngine, proxy, sessionVersion) {
            // 切内核时从当前位置接着播，不要跳回片头。
            val resumeMs = if (currentEngine == engineId) launchStartMs else resumePosition
            PlaybackHolder.open(
                context = context,
                source = play,
                engineId = currentEngine,
                dvProfile = dvProfile,
                startPositionMs = resumeMs,
                proxy = proxy,
                mediaInfo = mediaInfo,
                allowSelfSigned = allowSelfSigned,
                danmakuTitle = danmakuTitle,
                danmakuEpisode = danmakuEpisode,
                danmakuYear = danmakuYear,
                danmakuEpisodeTitle = danmakuEpisodeTitle,
                danmakuEpisodeCount = danmakuEpisodeCount,
                mediaDurationMs = model.durationMs,
                // 轨道偏好按播放的条目存（桌面版同口径）：详情页选的音轨 /
                // 字幕起播时套到这一条上，不串到别的片。
                trackItemId = play.itemId,
                // 通知栏标题与顶栏同源（规整后的），不再是可能为空的裸 source.title。
                notificationTitle = model.title,
                playbackHub = mediaHub,
                ownsPlaybackHub = ownsMediaHub,
                traktInfo = traktInfo,
            )
        }

        // 字幕外观：设置页和播放页「字幕 → 样式」共用这一份；改完立即推给内核。
        val subtitleStylePrefs = remember { SubtitleStylePrefs(context) }
        var subtitleStyle by remember { mutableStateOf(subtitleStylePrefs.style) }
        fun updateSubtitleStyle(next: SubtitleStyle) {
            val normalized = next.normalized()
            subtitleStyle = normalized
            subtitleStylePrefs.update(normalized)
            session.applySubtitleStyle(normalized)
        }

        // Activity 销毁只断开画面，播放继续（音频不断）。
        // 带上会话身份：切集瞬间新旧会话可能重叠，旧层 dispose 时不能误摘
        // 新会话（detachSurface 只在目标仍是当前会话时才摘）。
        DisposableEffect(session) {
            onDispose { PlaybackHolder.detachSurface(session) }
        }

        // 画面比例的真身在内核里。这里留一份供菜单显示，并保证：
        // - 切内核后新引擎重套一次（新实例默认是「适应」）；
        // - Activity 重建后从会话恢复（会话在 PlaybackHolder 上还在）。
        var aspectMode by remember(play.url) { mutableStateOf(session.aspect) }
        LaunchedEffect(session) { session.setAspect(aspectMode) }

        // 进后台写回进度；进程被回收也有记录。
        val activity = context as? ComponentActivity
        DisposableEffect(activity) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) session.save()
            }
            activity?.lifecycle?.addObserver(observer)
            onDispose { activity?.lifecycle?.removeObserver(observer) }
        }

        val playback by session.state.collectAsState()
        val reportedAspect by session.videoAspect.collectAsState()
        // 章节快照：进度条刻度用；无章节为空列表（不画刻度，交互不变）。
        val chapters by session.chapters.collectAsState()
        // 内核打不开这个片时给一层提示，别让画面停在黑屏。
        val playbackError by session.error.collectAsState()
        // 弹幕：设置 / 排版 / 搜索状态都由会话持有，UI 只读最新的并回调改它。
        val danmakuSettings by session.danmakuSettings.collectAsState()
        val danmakuItemEnabled by session.danmakuItemEnabled.collectAsState()
        val danmakuPlan by session.danmakuPlan.collectAsState()
        val danmakuStatus by session.danmakuStatus.collectAsState()
        val danmakuSearching by session.danmakuSearching.collectAsState()
        val danmakuSearchResults by session.danmakuSearchResults.collectAsState()
        val danmakuSearchError by session.danmakuSearchError.collectAsState()

        // 导入：系统文件选择器；只读弹幕文件，不碰媒体。大小上限在解析层再兜一次。
        val importScope = rememberCoroutineScope()
        val importDanmaku = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument(),
        ) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            importScope.launch {
                val loaded = withContext(Dispatchers.IO) {
                    runCatching {
                        val name = uri.lastPathSegment.orEmpty()
                        val input = context.contentResolver.openInputStream(uri)
                            ?: return@runCatching null
                        input.use { stream ->
                            val out = ByteArrayOutputStream()
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = stream.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                if (out.size() > com.dvplayer.ui.phone.danmaku.DanmakuImport.MAX_BYTES) {
                                    return@runCatching null
                                }
                            }
                            name to out.toByteArray()
                        }
                    }.getOrNull()
                }
                if (loaded == null) {
                    DvToasts.show("读不到这个文件（超过 20 MB 或没有权限）", DvToastDuration.LONG_MS)
                    return@launch
                }
                session.importDanmaku(loaded.first, loaded.second)
            }
        }
        // 自动连播和跳过片尾共用同一个目标，包括源指定的下一季首集。
        val autoNext = remember { PlaybackPrefs(context).autoNext }
        LaunchedEffect(playback.ended) {
            if (!playback.ended || !autoNext) return@LaunchedEffect
            model.nextItemId?.let(onPlayEpisode)
        }

        // 预加载下一集（设置 → 播放 →「预加载下一集」，同桌面端）：本集快播完
        // 时后台把下一集的地址取好并预热连接；切集时 load() 直接吃缓存，省掉
        // 一次取地址的往返。开关播放页进入时读一次（同自动连播）；网盘直链
        // 只在用户明确点播放时解析，这里不代取。
        val prefetchEnabled = remember { PlaybackPrefs(context).prefetchNextEpisode }
        val prefetchScope = rememberCoroutineScope()
        LaunchedEffect(playback.positionMs, playback.ended) {
            val target = NextEpisodePrefetch.nextToPrefetch(
                enabled = prefetchEnabled,
                ended = playback.ended,
                disc = play.disc,
                positionMs = playback.positionMs,
                durationMs = playback.durationMs,
                // 片尾标记关闭时全部不生效（同标记本身的语义），剩余时长按整片算。
                outroStartMs = marker.outroStartMs.takeIf { marker.enabled },
                nextItemId = model.nextItemId,
            ) ?: return@LaunchedEffect
            val hub = mediaHub ?: return@LaunchedEffect
            if (!NextEpisodePrefetch.canStart(target)) return@LaunchedEffect
            val isCloud = NextEpisodePrefetch.isCloudItemId(
                target, DvRepoHolder.repo?.configs.orEmpty(),
            )
            // 预取跑在独立 scope：位置每次变化都会重启上面的 effect，不能让
            // 在途的预取跟着被取消；同一集只跑一份由预取服务自己保证。
            prefetchScope.launch {
                NextEpisodePrefetch.prefetch(target, isCloud, resolve = { hub.playSource(target) })
            }
        }

        // 片头片尾：按剧记在本地 json 里（同一部剧所有集通用，电影用条目 id）。
        // 标记改了要立刻反映到菜单和浮层，所以放 State。
        fun saveMarker(next: SkipMarker) {
            marker = next
            markerStore.save(markerKey, next)
        }
        // 跳过片尾：有下一集就直接切（和桌面端一致），没有就跳到接近末尾，
        // 交给正常的「播完」逻辑停在最后一帧。
        val skipOutro: () -> Unit = {
            val nextId = model.nextItemId
            if (nextId != null) {
                onPlayEpisode(nextId)
            } else {
                val duration = playback.durationMs
                if (duration > 0) session.seekTo(duration - 400)
            }
        }
        LaunchedEffect(playback.positionMs) {
            if (playback.positionMs > 0) lastKnownPositionMs = playback.positionMs
        }

        // 「自动跳过」片尾：进了片尾区间直接走 skipOutro（切下一集 / 到末尾）。
        // 每集只触发一次——自动跳走后位置就出去了，这个标记兜住拖动回看。
        var outroAutoSkipped by remember(play.url) { mutableStateOf(false) }
        LaunchedEffect(playback.positionMs, playback.durationMs, marker.enabled, marker.autoOutro) {
            if (outroAutoSkipped || !marker.enabled || !marker.autoOutro) return@LaunchedEffect
            if (!marker.inOutro(playback.positionMs, playback.durationMs)) return@LaunchedEffect
            outroAutoSkipped = true
            android.util.Log.i(TAG, "片尾自动跳过：${playback.positionMs}ms")
            skipOutro()
        }

        // PiP 的窗口形状用内核报的真实比例；起播拿到时长（或内核已起播）后才允许
        // 按 Home 进 PiP。
        LaunchedEffect(reportedAspect, playback.durationMs, playback.started) {
            reportedAspect?.let { if (it > 0.1f) videoAspect = it }
            playbackReady = playback.started || playback.durationMs > 0
            // API 31+：注册 auto-enter 后系统自己接管 Home 键进 PiP；
            // 媒体没就绪前要关掉，否则会把加载中的黑屏缩成小窗。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) syncAutoEnterPip()
        }

        // 按画面显示比例自动选方向：竖屏短剧保持竖屏，16:9 电影转横屏。
        // 大屏（sw>=600dp）不请求固定方向、交用户 / 系统（否则被系统兼容策略
        // letterbox / freeform 成小窗，见 [OrientationPolicy]）。启动参数显式
        // 指定了 mode（截图 / 验收）或用户手动转过，就不动。比例用内核算好的
        // 显示比例（含 PAR / 旋转，见 [VideoAspectGate]）：90° 旋转元数据的
        // 竖屏短剧不再被原始宽高误判成 16:9 强横。屏幅变化（折叠屏展开）也重判。
        val smallestScreenWidthDp = LocalConfiguration.current.smallestScreenWidthDp
        LaunchedEffect(reportedAspect, smallestScreenWidthDp) {
            val largeScreen = smallestScreenWidthDp >= 600
            val orientation = OrientationPolicy.requestedOrientationFor(
                reportedAspect = reportedAspect,
                largeScreen = largeScreen,
                explicitMode = !intent.getStringExtra("mode").isNullOrEmpty(),
                manualRotation = manualRotation,
            ) ?: return@LaunchedEffect
            android.util.Log.i(
                TAG,
                if (largeScreen) "大屏：方向交用户 / 系统，不请求固定方向"
                else "按画面比例自动选方向：${"%.3f".format(reportedAspect)}",
            )
            requestedOrientation = orientation
        }

        // 投屏控制器：屏幕常亮要同时看「本地在播」和「正在投屏」，所以先建它。
        val cast = remember { CastController(context) }
        val castState by cast.state.collectAsState()
        val casting = castState as? CastUiState.Casting
        val castActive = casting != null || castState is CastUiState.Connecting

        // 播放中保持屏幕常亮；暂停 / 播完就放开，别让用户放着不动也耗电。
        // 投屏时本地已经暂停，但手机这时候是媒体服务器——屏幕一睡 Wi-Fi 进省电，
        // 电视拉到一半会卡住，所以投屏（含连接中）也常亮。
        val activityWindow = (context as? ComponentActivity)?.window
        LaunchedEffect(playback.paused, playback.ended, castActive) {
            if (activityWindow == null) return@LaunchedEffect
            if (castActive || (!playback.paused && !playback.ended)) {
                activityWindow.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                activityWindow.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        DisposableEffect(activityWindow, session) {
            onDispose {
                // 切集瞬间新旧会话可能重叠，旧层的 onDispose 不能把新会话刚
                // 挂上的常亮标志清掉；只有没有别的活跃会话时才清。
                if (!PlaybackHolder.hasOtherSession(session)) {
                    activityWindow?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }

        val surfaceView = remember(session) {
            SurfaceView(context).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        val t = android.os.SystemClock.elapsedRealtime()
                        android.util.Log.i(
                            TAG,
                            "SurfaceView surfaceCreated：内核=${session.engineId} ${width}x$height t=$t",
                        )
                        session.attach(holder.surface, width, height)
                        // 画面走 attach 的裸 Surface；Media3 不消费 View
                        // （见 Media3Player.attachView），调用保留对称。
                        session.attachView(this@apply)
                    }

                    override fun surfaceChanged(
                        holder: SurfaceHolder,
                        format: Int,
                        w: Int,
                        h: Int,
                    ) {
                        session.attach(holder.surface, w, h)
                    }

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        session.detach()
                        // 阶段一静默信号：被摘除的 SurfaceView 已彻底离场
                        // （见 [EngineSwitchHandoff]）。
                        surfaceGone.value = true
                        val t = android.os.SystemClock.elapsedRealtime()
                        android.util.Log.i(TAG, "SurfaceView surfaceDestroyed：内核=${session.engineId} t=$t")
                    }
                })
            }
        }

        // Media3 的文本 / PGS 字幕由 SubtitleView 画；mpv 自己画进 Surface，
        // 这里只在 Media3 内核时叠一层，避免两个内核各画一份。
        val subtitleView = remember(session, currentEngine) {
            if (currentEngine != EngineId.MEDIA3) {
                null
            } else {
                SubtitleView(context).apply {
                    isClickable = false
                    isFocusable = false
                    importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
            }
        }
        DisposableEffect(session, subtitleView) {
            session.setOnCues { cues -> subtitleView?.setCues(cues.cues) }
            onDispose {
                session.setOnCues(null)
                subtitleView?.setCues(emptyList())
            }
        }
        LaunchedEffect(subtitleView, subtitleStyle) {
            subtitleView?.applySubtitleStyle(subtitleStyle)
        }

        // 投屏：发现设备 → 手机当媒体桥 → 电视直接拉流。控制器跟着播放页生死。
        DisposableEffect(cast) {
            onDispose { cast.release() }
        }
        var castSheet by remember { mutableStateOf(false) }
        // 开始投屏前本地是不是在播；停止投屏 / 连接失败时按它决定要不要恢复。
        var resumeLocalAfterCast by remember { mutableStateOf(true) }
        val stopCast: () -> Unit = {
            cast.stop()
            if (resumeLocalAfterCast) session.play()
        }
        // 投屏真正开始后收起设备列表；停止投屏时不要再弹回来。
        LaunchedEffect(casting != null) {
            if (casting != null) castSheet = false
        }
        // 连接失败 / 电视那头结束：把本地播放接回来，否则画面会一直停在
        // 开始投屏时的暂停帧。本来就在暂停的，就别替用户按播放。
        // 投屏开始后设备卡片已收起，失败原因只有这里能看到，补一条提示。
        LaunchedEffect(castState) {
            val failed = castState as? CastUiState.Failed ?: return@LaunchedEffect
            if (resumeLocalAfterCast) session.play()
            if (!castSheet) DvToasts.show(failed.message)
        }

        if (casting != null) {
            CastingScreen(
                title = model.title,
                deviceName = casting.device.name,
                paused = casting.paused,
                positionMs = casting.positionMs,
                durationMs = casting.durationMs,
                onToggle = cast::togglePause,
                onSeek = cast::seekTo,
                onStop = stopCast,
            )
        } else {
            PlayerScreen(
                // 内核报出的真实比例仍交给 model：横竖屏判断和 Demo 预览要用。
                // mpv 路径视频区是整屏、画面形状由内核按内容比例居中决定；
                // Media3 直出由壳层按它给 SurfaceView 定尺寸（见 video 槽）。
                // 这里不再用它收窄 PlayerScreen 容器（那样超宽屏会多留一圈黑边）。
                model = model.copy(
                    videoAspect = reportedAspect ?: model.videoAspect,
                    episodes = episodesWithRecords,
                ),
                onBack = onBack,
                onRotate = onRotate,
                onPip = onPip,
                onCast = {
                    castSheet = true
                    cast.scan()
                },
                onPlayEpisode = onPlayEpisode,
                // 选集面板打开即刷记录；电影没有集，不用刷。
                onEpisodePanelOpened = if (model.episodes.isEmpty()) null else onEpisodePanelOpened,
                inPip = inPipState.value,
                initialPanel = panel,
                initialMenuOpen = menuOpen,
                autoHide = autoHide,
                playback = playback,
                live = play.itemId.startsWith("live:"),
                playbackError = playbackError,
                onRetry = session::retry,
                onSeek = session::seekTo,
                chapters = chapters,
                onTogglePause = session::togglePause,
                onSetSpeed = session::setSpeed,
                onSelectAudio = { session.selectTrack(TrackKind.AUDIO, it) },
                onSelectSubtitle = { session.selectTrack(TrackKind.SUB, it) },
                subtitleStyle = subtitleStyle,
                onSubtitleStyleChange = ::updateSubtitleStyle,
                onResetSubtitleStyle = { updateSubtitleStyle(SubtitleStyle()) },
                danmakuSettings = danmakuSettings,
                danmakuItemEnabled = danmakuItemEnabled,
                danmakuPlan = danmakuPlan,
                danmakuAvailable = session.danmakuSupported,
                danmakuStatus = danmakuStatus,
                danmakuSearching = danmakuSearching,
                danmakuSearchResults = danmakuSearchResults,
                danmakuSearchError = danmakuSearchError,
                danmakuSearchTitle = danmakuTitle,
                danmakuSearchEpisode = danmakuEpisode,
                onDanmakuToggle = session::setDanmakuEnabled,
                onDanmakuChange = session::updateDanmakuSettings,
                onDanmakuSearch = session::searchDanmaku,
                onDanmakuPickResult = session::loadDanmakuResult,
                onDanmakuImport = {
                    // 弹幕文件的 MIME 不统一（ass 常是 octet-stream），放开选。
                    importDanmaku.launch(arrayOf("*/*"))
                },
                onSwitchEngine = { name ->
                    val target = if (name.contains("Media3", ignoreCase = true)) {
                        EngineId.MEDIA3
                    } else {
                        EngineId.MPV
                    }
                    // 阶段一：先把旧 SurfaceView 移出组合，等 surfaceDestroyed
                    // 与位置更新静默后，阶段二再重建 session（见
                    // LaunchedEffect(handoff)）。交接在途时忽略重复请求。
                    if (handoff == null && target != currentEngine) {
                        surfaceGone.value = false
                        handoff = EngineSwitchHandoff(target)
                    }
                },
                // 新内核确实出画了：挂起的旧会话可以真关掉，释放它的缓冲。
                onEngineSettled = { PlaybackHolder.commitSwitch() },
                // 新内核播不了：回滚同样走切内核交接——阶段一先摘掉失败内核的
                // SurfaceView 并等它离场静默，阶段二再接回挂起的旧会话。它的
                // 解复用缓冲还在，不用重新打开流，不会再有十几秒黑屏。
                onRollbackEngine = {
                    if (handoff == null) {
                        surfaceGone.value = false
                        handoff = EngineSwitchHandoff(targetEngine = null)
                    }
                },
                onAspectChanged = { mode ->
                    aspectMode = mode
                    session.setAspect(mode)
                },
                initialAspect = aspectMode,
                onSleepTimerFired = onBack,
                marker = marker,
                startNotice = startNotice,
                noticeKey = play.url,
                onMarkIntro = { at -> saveMarker(marker.copy(introEndMs = at)) },
                onClearIntro = { saveMarker(marker.copy(introEndMs = null)) },
                onMarkOutro = { at -> saveMarker(marker.copy(outroStartMs = at)) },
                onClearOutro = { saveMarker(marker.copy(outroStartMs = null)) },
                onClearMarkers = { saveMarker(SkipMarker()) },
                onSetSkipEnabled = { on -> saveMarker(marker.copy(enabled = on)) },
                onSetAutoOutro = { auto -> saveMarker(marker.copy(autoOutro = auto)) },
                onSkipOutro = skipOutro,
                // 根节点透明，黑底由窗口提供：SurfaceView 的视频才透得出来。
                background = androidx.compose.ui.graphics.Color.Transparent,
                video = {
                    if (handoff != null) {
                        // 阶段一：不组合任何 SurfaceView——旧 SurfaceView 已随组合
                        // 移离层级，新 SurfaceView 等阶段二再上。黑屏过渡与现有切
                        // 内核的黑屏一致（根节点透明，黑底由窗口提供）。
                        Box(Modifier.fillMaxSize())
                    } else {
                        // AndroidView 的 factory 只跑一次：换集 / 换内核后 session 变了，
                        // 必须把 View 一起换掉，否则新的 mpv 拿不到 Surface（日志里是
                        // 「GL 未就绪，暂存」），画面停在上一集的最后一帧。
                        key(session) {
                            // Media3 直出（裸 Surface：解码帧铺满 SurfaceView，无 VO 缩放、
                            // scaling mode 不参与）：壳层按用户选的比例给 SurfaceView 定
                            // 尺寸并居中，多出的区域露出窗口黑底（与 TV 端 embed / Media3
                            // 同一做法）。mpv GL 自己在 Surface 里按比例居中，保持整屏。
                            val shellSizing = currentEngine == EngineId.MEDIA3
                            BoxWithConstraints(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                val sizing = if (shellSizing) {
                                    aspectMode.directOutputSizing(reportedAspect)
                                } else {
                                    null
                                }
                                val videoModifier = when {
                                    sizing == null -> Modifier.fillMaxSize()
                                    // 填充：按目标比例盖满窗口（放大裁切），
                                    // 溢出窗口的部分由窗口裁掉。
                                    sizing.cover -> {
                                        val boxAspect = maxWidth.value / maxHeight.value
                                        if (sizing.aspect > boxAspect) {
                                            Modifier.requiredSize(
                                                maxHeight * sizing.aspect,
                                                maxHeight,
                                            )
                                        } else {
                                            Modifier.requiredSize(
                                                maxWidth,
                                                maxWidth / sizing.aspect,
                                            )
                                        }
                                    }
                                    else -> Modifier.aspectRatio(sizing.aspect)
                                }
                                AndroidView(
                                    factory = { surfaceView },
                                    modifier = videoModifier,
                                )
                                if (subtitleView != null) {
                                    // 字幕层保持整屏：PGS 位图坐标按 View 宽高计算（同 TV 端口径）。
                                    AndroidView(
                                        factory = { subtitleView },
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                            }
                        }
                    }
                },
            )

            if (castSheet) {
                CastSheet(
                    state = castState,
                    onScan = cast::scan,
                    onPick = { renderer ->
                        // 电视开始拉流之前先停本地，避免两边同时出声。
                        resumeLocalAfterCast = !playback.paused
                        session.pause()
                        cast.castTo(
                            renderer = renderer,
                            play = play,
                            startPositionMs = playback.positionMs,
                            // 桥和 mpv 用同一套网络策略：自签名、代理都要跟过来。
                            allowSelfSigned = allowSelfSigned,
                            proxy = proxy,
                        )
                    },
                    onStop = stopCast,
                    onDismiss = {
                        castSheet = false
                        // 连接途中点「关闭」要真的取消，否则几秒后画面会突然跳到投屏页；
                        // 本来在播的，把本地播放接回来，别停在暂停帧。
                        if (castState is CastUiState.Connecting) {
                            cast.stop()
                            if (resumeLocalAfterCast) session.play()
                        }
                    },
                )
            }
        }
    }

    /**
     * 网络 DV 候选的起播前定案：`/stream` 没给 profile 而条目有 DV 嫌疑（条目级
     * DV 标志，或 HEVC 家族编码——服务器元数据缺失或把 DV 报成 SDR 时标志会撒谎，编码是
     * 仅剩的嫌疑信号，见 [DolbyVisionProbe.needsRemoteProbe]）时，用 HTTP Range
     * 读码流头尾扫 dvcC / dvvC，起播前就定下软解 / 硬解——否则只能赌起播后的
     * 补判窗（赶上也是首帧附近的事，赶不上整片硬解 DV 偏色）。
     *
     * 只对 [DolbyVisionProbe.needsRemoteProbe] 认定的候选跑：普通源不付这份起播
     * 延迟。探测失败（不支持 Range、超时、源要代理——这里不走代理）返回 null，
     * 落回补判，不产生副作用。跑在 load 的 IO 线程上，阻塞无妨。
     */
    private fun remoteProbeDv(play: PlaySource, allowSelfSigned: Boolean): Int? {
        if (
            !DolbyVisionProbe.needsRemoteProbe(
                play.url,
                play.dvProfile,
                play.dolbyVision,
                play.videoCodec,
            )
        ) {
            return null
        }
        val startedAt = System.currentTimeMillis()
        val info = runCatching {
            DolbyVisionProbe.probeRemote(
                play.url,
                play.headers.map { it.name to it.value },
                allowSelfSigned,
            )
        }.getOrNull()
        android.util.Log.i(
            TAG,
            "DV 候选起播前远端探测：${info?.let { "P${it.profile}" } ?: "未发现 DV 标记"}" +
                "（${System.currentTimeMillis() - startedAt}ms）",
        )
        return info?.profile
    }

    private suspend fun load(itemId: String): Load {
        val startedAt = System.currentTimeMillis()
        val sourceId = itemId.substringBefore(':', "")
        // 命令行临时源 / 没有长期仓库时，播放页才自建临时 hub；其余情况复用
        // 主界面的长期 hub：既省掉重复登录全部源，也让自定义源的原生媒体
        // 代理会话挂在一个不会随 Activity 销毁的 hub 上。
        val ephemeralConfig = intent.getStringExtra("config") != null
        val repo = if (ephemeralConfig) null else DvRepoHolder.repo
        val repoConnection = if (repo != null && sourceId.isNotEmpty()) repo.connections[sourceId] else null
        val useRepo = repo != null && repoConnection != null
        val hub = if (useRepo) {
            repo!!.playbackHub() ?: return Load.Failed("核心不可用：MediaHub.open 返回 null")
        } else {
            MediaHub.open() ?: return Load.Failed("核心不可用：MediaHub.open 返回 null")
        }
        var handOff = false
        return try {
            val media = hub
            val configs = if (useRepo) {
                repo!!.configs.map {
                    if (it.dataDir.isBlank()) it.copy(dataDir = filesDir.absolutePath) else it
                }
            } else {
                resolveConfigs()
            }
            if (configs.isEmpty()) {
                return Load.Failed(
                    "还没有配置源。先用 --es config '<SourceConfig JSON>' 启动，\n" +
                        "或在设置页里添加源。",
                )
            }

            if (useRepo) {
                val connection = repoConnection
                if (connection?.ok != true) {
                    return Load.Failed("源 $sourceId 未连上：${connection?.error ?: "登录失败"}")
                }
            } else {
                // 临时 hub 只连接正在播放的源，不为了一次起播把别的大型源全登一遍。
                val targetConfigs = if (sourceId.isNotEmpty()) {
                    configs.filter { it.id == sourceId }
                } else {
                    configs
                }
                if (sourceId.isNotEmpty() && targetConfigs.isEmpty()) {
                    return Load.Failed("源 $sourceId 不在配置里")
                }
                val connections = media.addMany(targetConfigs)
                val okIds = connections.filter { it.ok }.map { it.id }.toSet()
                if (okIds.isEmpty()) {
                    val detail = connections.joinToString("\n") { "${it.name}：${it.error ?: "登录失败"}" }
                    return Load.Failed("所有源都连不上：\n$detail")
                }
                if (sourceId.isNotEmpty() && sourceId !in okIds) {
                    val failed = connections.firstOrNull { it.id == sourceId }
                    return Load.Failed("源 $sourceId 未连上：${failed?.error ?: "不在配置里"}")
                }
            }

            coroutineScope {
                // —— 起播放数据并行取 ——
                // 所有请求互不依赖，一起起跑：playSource 是起播必需（直链 / 续播点），
                // 但 detail / mediaInfo / sources 不依赖它，不必排在它后面。选集链
                // 依赖 detail，观看记录链依赖 detail + 选集，串在依赖后面；DV 探测
                // 与引擎路由依赖 playSource，在各自协程里 await。引擎 / DV 的定案
                // 在返回前完成（会话在 [Load.Ready] 之后才打开，起播前定案不变）。
                // 启动参数只描述首播条目；跨季切集后不能继续读取旧季的选集表。
                val seriesId = intent.getStringExtra("series")?.takeIf {
                    it.isNotBlank() && itemId == intent.getStringExtra("item")
                }
                // 下一集可能已经预取过：直接用缓存，省掉一次取地址的往返
                // （同桌面端）。取走即删；没命中就照常解析。
                val cachedPlay = NextEpisodePrefetch.take(itemId)
                // 下载副本优先（省流量 / 离线可播）：有副本时起播不依赖网络
                // 地址解析成功——在线拿 playSource 补续播点与元信息，断网解析
                // 失败就用索引直接构造；无副本行为与现态一致。
                val localEntry = DownloadIndex.localEntryFor(itemId)
                // 没命中预取 / 本地副本时一次取全（媒体信息 + 播放源）：Emby /
                // Jellyfin / 飞牛在核心里共用一轮响应，起播少发请求。
                val bundleDeferred = if (cachedPlay == null && localEntry == null) {
                    async {
                        timed {
                            runCatching { media.mediaBundle(itemId) }.getOrNull()
                        }
                    }
                } else {
                    null
                }
                val playDeferred = async {
                    when {
                        localEntry != null -> {
                            val base = cachedPlay ?: runCatching { media.playSource(itemId) }.getOrNull()
                            android.util.Log.i(TAG, "[LocalCopy] 用本地副本 $itemId")
                            DvToasts.show("播放本地下载副本")
                            Timed(DownloadIndex.asLocalPlaySource(base, localEntry, itemId), 0)
                        }
                        cachedPlay != null -> {
                            android.util.Log.i(TAG, "[Prefetch] 用缓存 $itemId")
                            Timed(cachedPlay, 0)
                        }
                        else -> {
                            val bt = bundleDeferred!!.await()
                            val play = bt.value?.play
                            if (play != null) {
                                Timed(play, bt.ms)
                            } else {
                                // bundle 没取到播放源（失败 / 网盘源不预取直链）：
                                // 照原路调用拿真实错误或直链。
                                timed { media.playSource(itemId) }
                            }
                        }
                    }
                }
                val detailDeferred = async {
                    timed { runCatching { media.detail(itemId) }.getOrNull() }
                }
                val infoDeferred = async {
                    if (bundleDeferred != null) {
                        val bt = bundleDeferred.await()
                        val info = bt.value?.info
                        if (info == null) {
                            // bundle 失败 / 旧核心 / 网盘源无媒体信息：回退原来的
                            // mediaInfo 路径，别因为合并取数丢掉轨道与 DV 信息。
                            timed { runCatching { media.mediaInfo(itemId) }.getOrNull() }
                        } else {
                            Timed(info, bt.ms)
                        }
                    } else {
                        timed { runCatching { media.mediaInfo(itemId) }.getOrNull() }
                    }
                }
                val sourcesDeferred = async {
                    timed { runCatching { media.sources() }.getOrDefault(emptyList()) }
                }
                val episodesDeferred = async {
                    val detail = detailDeferred.await().value
                    timed {
                        runCatching { loadEpisodes(media, seriesId, detail, itemId) }
                            .getOrDefault(EpisodeList(emptyList(), null))
                    }
                }
                // 观看记录只给片头片尾键补剧名用：和选集链并行（以前串在选集后面，
                // 每集起播多等一整次 records 往返）；非单集 / 已经能从详情拿到剧名
                // 的源不发请求。
                val recordsDeferred = async {
                    val detail = detailDeferred.await().value
                    val needRecords = detail?.kind == "episode" &&
                        detail.seriesName.isNullOrBlank() &&
                        (seriesId == null || !detail.seriesId.isNullOrBlank())
                    if (needRecords) {
                        timed {
                            runCatchingNoCancellation { media.records() }.getOrDefault(emptyList())
                        }
                    } else {
                        Timed(emptyList(), 0)
                    }
                }
                val config = configs.firstOrNull { it.id == sourceId }
                val dvDeferred = async {
                    val play = playDeferred.await().value
                    timed {
                        // DV 的 profile 决定解码方式：P5（IPTPQc2）必须软解，P7 / P8 走硬解。
                        // 本地文件起播前探一次；网络源用核心 play_source 带出来的 profile
                        // （飞牛 dv_profile / Emby / Jellyfin 的 dolby_vision_profile）：拿得到
                        // 就在 load 前定下软解 / SDR 呈现，不再等起播后的补判闪窗口。
                        // 拿不到（null）分两种：有 DV 嫌疑（条目级 DV 标志，或 HEVC 家族
                        // 编码——服务器元数据缺失或把 DV 报成 SDR 时标志会撒谎）→ 起播前远端探测码流
                        // 头尾定案（只这一类源付探测延迟）；连嫌疑都没有 → 不额外读码流，
                        // 由 mpv 打开文件后从容器头里报补判兜住。
                        if (play.url.contains("://")) {
                            play.dvProfile ?: remoteProbeDv(play, config?.allowSelfSigned ?: true)
                        } else {
                            runCatching { DolbyVisionProbe.probe(play.url)?.profile }.getOrNull()
                        }
                    }
                }
                // 设置里的「HDR10+ 切 Media3」关掉时直接给 mpv，省掉解码探测。
                val hdr10PlusToMedia3 = PlaybackPrefs(this@PlaybackActivity).hdr10PlusToMedia3
                val engineHint = intent.getStringExtra("engine")
                    ?.takeIf { it == "mpv" || it == "Media3" }
                val engineDeferred = async {
                    val play = playDeferred.await().value
                    timed {
                        when {
                            engineHint == "mpv" -> EngineId.MPV
                            engineHint == "Media3" -> EngineId.MEDIA3
                            // 原盘 / 受保护媒体只有 mpv 认识；其余走路由（HDR10+ → Media3）。
                            play.disc || !play.decryptionKey.isNullOrEmpty() || !play.audioUrl.isNullOrEmpty() -> EngineId.MPV
                            else -> runCatching {
                                EngineRouter(this@PlaybackActivity)
                                    .choose(play.url, hdr10PlusToMedia3 = hdr10PlusToMedia3).engine
                            }.getOrDefault(EngineId.MPV)
                        }
                    }
                }

                val playT = playDeferred.await()
                val play = playT.value
                val detailT = detailDeferred.await()
                val detail = detailT.value
                val infoT = infoDeferred.await()
                val info = infoT.value
                val episodesT = episodesDeferred.await()
                val episodeList = episodesT.value
                val episodes = episodeList.items
                val sourcesT = sourcesDeferred.await()
                val sources = sourcesT.value
                val source = sources.firstOrNull { it.id == sourceId }
                // 源配置里的代理（设置页 / 抽屉里填的）；没配就是空串，直连。
                val proxy = config?.proxy.orEmpty()
                // 片头片尾按剧名记（和桌面端一致）。播放记录的 parentId 只到季，
                // 直接拿季标题会把同一部剧按季拆成几个键，所以剧名优先取记录里的
                // seriesTitle；当前集没记录时用同季任一记录补，最后才退回选集标题
                // （剧 id 入口就是剧名）和条目 id。从剧 id 进来时选集标题已经是
                // 剧名，不用再拉一次记录。
                val recordsT = if (detail?.kind == "episode" && episodeList.containerKind != "series") {
                    recordsDeferred.await()
                } else {
                    Timed(emptyList(), 0)
                }
                val episodeRecords = recordsT.value
                val currentRecord = episodeRecords.firstOrNull { it.itemId == itemId }
                val recordSeriesTitle = recordSeriesTitleFor(episodeRecords, itemId, seriesId)
                val markerKey = skipMarkerKey(
                    itemId = itemId,
                    episodeSeriesTitle = episodeList.seriesTitle,
                    recordSeriesTitle = recordSeriesTitle,
                    recordTitle = currentRecord?.title?.takeIf { currentRecord?.episodeNumber != null },
                )
                val engineT = engineDeferred.await()
                val engineId = engineT.value
                val dvT = dvDeferred.await()
                val dvProfile = dvT.value

                // Trakt 观看记录元数据：直播 / 本地文件没有真实条目，不上报；
                // 其余按「剧名 + 季 / 集号」（剧集）或片名（电影）组装，与弹幕
                // 匹配同一口径。总开关与登录态在会话创建时读快照（桌面端同语义：
                // 播放中改动不热切换）。
                val traktClient = com.dvplayer.data.trakt.TraktClient.shared(this@PlaybackActivity)
                val traktInfo = if (detail != null &&
                    !itemId.startsWith("file:", ignoreCase = true) &&
                    !itemId.startsWith("live:")
                ) {
                    com.dvplayer.data.trakt.TraktScrobbleInfo(
                        title = (
                            episodeList.rootSeriesTitle
                                ?: episodeList.seriesTitle
                                ?: detail.title
                                ?: play.title
                            ).takeIf { it.isNotBlank() }.orEmpty(),
                        year = detail.releaseDate?.take(4)?.toIntOrNull(),
                        series = episodeList.currentEpisodeNumber != null,
                        tmdbId = detail.tmdbId,
                        imdbId = detail.imdbId,
                        season = detail.seasonNumber,
                        episode = episodeList.currentEpisodeNumber,
                        enabled = traktClient.prefs.scrobbleEnabled &&
                            runCatching { traktClient.isLoggedIn() }.getOrDefault(false),
                    )
                } else {
                    null
                }

                // 起播链路汇总打点：各阶段耗时 + 总耗时。「转半天」类反馈从
                // 这一条日志就能读出慢在哪段（服务器请求 / DV 探测 / 路由）。
                android.util.Log.i(
                    TAG,
                    "起播链路共 ${System.currentTimeMillis() - startedAt}ms | " +
                        "playSource=${playT.ms} detail=${detailT.ms} info=${infoT.ms} " +
                        "episodes=${episodesT.ms} sources=${sourcesT.ms} records=${recordsT.ms} " +
                        "dv=${dvProfile ?: "无"}(${dvT.ms}) engine=$engineId(${engineT.ms})",
                )

                Load.Ready(
                    model = PlayerUiModelFactory.from(
                        detail = detail,
                        play = play,
                        info = info,
                        sourceName = source?.name ?: sourceId.ifEmpty { "未知源" },
                        sourceKind = source?.kind ?: detail?.kind ?: "",
                        subtitle = subtitleOf(detail),
                        engine = if (engineId == EngineId.MPV) "mpv" else "Media3",
                        episodes = episodes,
                        containerNextItemId = episodeList.containerNextItemId,
                        // 顶栏标题：剧集拼「剧名 + 第 N 集」。多季时 seriesTitle 是季名，
                        // 优先用整部剧名（和弹幕匹配同一口径）。
                        seriesTitle = episodeList.rootSeriesTitle
                            ?: episodeList.seriesTitle,
                        currentEpisodeNumber = episodeList.currentEpisodeNumber,
                    ),
                    play = play,
                    engine = engineId,
                    dvProfile = dvProfile,
                    proxy = proxy,
                    info = info,
                    allowSelfSigned = config?.allowSelfSigned ?: true,
                    markerKey = markerKey,
                    // 弹幕按「剧名 + 集号」匹配；多季时 seriesTitle 是季名，优先用整部剧名。
                    // 电影没有集号，用片名找剧场版。
                    danmakuTitle = (
                        episodeList.rootSeriesTitle
                            ?: episodeList.seriesTitle
                            ?: detail?.title
                            ?: play.title
                        ).takeIf { it.isNotBlank() },
                    danmakuEpisode = episodeList.currentEpisodeNumber,
                    danmakuYear = detail?.releaseDate?.take(4)?.toIntOrNull(),
                    danmakuEpisodeTitle = episodeList.currentEpisodeTitle,
                    danmakuEpisodeCount = episodeList.episodeCount
                        .takeIf { it > 0 },
                    mediaHub = hub,
                    ownsMediaHub = !useRepo,
                    traktInfo = traktInfo,
                ).also {
                    if (!useRepo) handOff = true
                }
            }
        } catch (err: Exception) {
            Load.Failed("${err.javaClass.simpleName}：${err.message ?: "未知错误"}")
        } finally {
            // 自建 hub 移交给了播放器（由 PlaybackHolder 关闭）或已失败释放；
            // 借用的仓库 hub 永远不在这里关闭。
            if (!useRepo && !handOff) runCatching { hub.close() }
        }
    }

    /** 打点包装：一段取数 / 探测的结果 + 耗时毫秒。 */
    private data class Timed<T>(val value: T, val ms: Long)

    /** 跑一段并记耗时（起播链路汇总打点用）；块里可以调挂起函数。 */
    private suspend fun <T> timed(block: suspend () -> T): Timed<T> {
        val t = System.currentTimeMillis()
        val value = block()
        return Timed(value, System.currentTimeMillis() - t)
    }

    /** 选集加载结果：集列表，以及它们所属的剧名（电影 / 单集为 null）。 */
    private data class EpisodeList(
        val items: List<PlayerEpisode>,
        val seriesTitle: String?,
        /** `seriesTitle` 取自哪个容器：`series` 是剧名，`season` 是季名，空是未知。 */
        val containerKind: String? = null,
        val containerNextItemId: String? = null,
        /** 当前这一集的集号（弹幕按「剧名 + 集号」匹配时用）。 */
        val currentEpisodeNumber: Int? = null,
        /**
         * 整部剧的剧名。多季时 [seriesTitle] 是季名（「第 3 季」），弹幕要的是
         * 剧名（「星球大战：幻境」）；这里从季再上溯一级拿父级标题。
         */
        val rootSeriesTitle: String? = null,
        /**
         * 播放源当前集的标题（媒体库原文，综艺常为「20261220期」「加更版」这类）：
         * 弹幕匹配按日期 / 期号对齐候选集、按上/下标记二次筛选用。
         */
        val currentEpisodeTitle: String? = null,
        /** 播放源的集数：弹幕索引兜底护栏（与弹弹play 分集数一致才启用）。 */
        val episodeCount: Int = 0,
    )

    /** 选集第一层：容器详情、剧名与这一层子项（剧集 → 季列表）的并行结果。 */
    private data class EpisodeContext(
        val firstDetail: MediaDetail?,
        val seriesTitle: String?,
        val containerKind: String?,
        val directRootTitle: String?,
        val kids: List<com.dvplayer.core.MediaItem>,
    )

    /**
     * 选集：剧集先拿季、再拿这一季的集；电影返回空表。
     * 和详情页走同一条路（DetailScreen 里的加载逻辑）。
     */
    private suspend fun loadEpisodes(
        media: MediaHub,
        seriesId: String?,
        detail: MediaDetail?,
        itemId: String,
    ): EpisodeList {
        if (detail?.kind?.equals("channel", ignoreCase = true) == true) {
            return EpisodeList(emptyList(), null)
        }
        // Emby / Jellyfin 单集详情自带 SeriesId / SeriesName / SeasonName：
        // 直接按季取集，省掉季详情、剧详情两次串行请求（选集链以前每集多等两轮）。
        val detailSeriesId = detail?.seriesId?.takeIf { it.isNotBlank() }
        val embyEpisode = detail?.kind == "episode" &&
            detailSeriesId != null &&
            !detail?.parentId.isNullOrBlank()
        // 单集的 detail 自己没有子节点：上溯一级（parentId = 季 / 剧）再取分集，
        // 不然切集后选集面板会空着（「这部片没有选集」）。
        val first = if (embyEpisode) {
            detail?.parentId
        } else {
            seriesId
                ?: detail?.singleChildId
                ?: detail?.parentId
                ?: detail?.id
        } ?: return EpisodeList(emptyList(), null)
        // 剧名用来判断「分集名」是不是只是把剧名重复了一遍（飞牛这些源就是这么给的）。
        // 顺手记下容器的类型：`series` 说明拿到的标题就是剧名，不用再去查播放记录。
        // 非 Emby 单集：容器详情和这一层的子项互不依赖（飞牛详情是 GET /item/剧，
        // 子项是季列表），一起发出去，别让详情串在子项前面白等一轮 RTT。
        var fetchedRootTitle: String? = null
        val ctx = coroutineScope {
            val firstDetailDeferred = if (embyEpisode) {
                null
            } else {
                async { runCatching { media.detail(first) }.getOrNull() }
            }
            val kidsDeferred = async { media.childrenAll(first, pageSize = 200) }
            val firstDetail = firstDetailDeferred?.await()
            val seriesTitle = if (embyEpisode) {
                detail?.seriesName?.takeIf { it.isNotBlank() }
                    ?: detail?.seasonName?.takeIf { it.isNotBlank() }
                    ?: detail?.seasonNumber?.let { "第 $it 季" }
                    ?: detail?.title
            } else {
                firstDetail?.title ?: detail?.title
            }
            val containerKind = if (embyEpisode) {
                if (!detail?.seriesName.isNullOrBlank()) "series" else "season"
            } else {
                firstDetail?.kind
            }
            val directRootTitle = if (embyEpisode) detail?.seriesName?.takeIf { it.isNotBlank() } else null
            val rootParentId = when {
                embyEpisode -> if (directRootTitle == null) detailSeriesId else null
                containerKind == "season" -> firstDetail?.parentId
                else -> null
            }
            // 整部剧名和本季集列表互不依赖：一起发出去（以前剧名要等集列表拿完再查）。
            val rootDeferred = rootParentId?.let { parent ->
                async { runCatching { media.detail(parent) }.getOrNull()?.title }
            }
            val page = kidsDeferred.await()
            fetchedRootTitle = rootDeferred?.await()
            EpisodeContext(
                firstDetail = firstDetail,
                seriesTitle = seriesTitle,
                containerKind = containerKind,
                directRootTitle = directRootTitle,
                kids = page,
            )
        }
        val firstDetail = ctx.firstDetail
        val seriesTitle = ctx.seriesTitle
        val containerKind = ctx.containerKind
        val directRootTitle = ctx.directRootTitle
        val kids = ctx.kids
        // 统一走 childrenAll 分批取全：游标源第一页可能不足 200 条但仍有下一页。
        val list = if (kids.any { it.kind == "season" }) {
            // 分批取全（合并按 Id 去重）：单季可能超一页，以前一次取 500 会截断丢集。
            media.childrenAll(kids.first().id)
        } else {
            kids
        }
        val playable = list
            .filter { it.kind == "episode" || it.isPlayable }
            .sortedBy { it.episodeNumber ?: Int.MAX_VALUE }
        val items = playable.mapIndexed { index, ep ->
            PlayerEpisode(
                id = ep.id,
                title = "第 ${ep.episodeNumber ?: index + 1} 集",
                duration = runtimeLabel(ep.runtimeSeconds).orEmpty(),
                current = ep.id == itemId,
                watched = isItemWatched(ep),
                stillPath = ep.backdropPath ?: ep.posterPath,
                // 去掉重复的剧名前缀；剩不下东西就不显示（卡片上退化成时长）。
                subtitle = ep.title.trim()
                    .removePrefix(seriesTitle.orEmpty())
                    .trim(' ', '-', '：', ':', '·')
                    .takeIf { it.isNotBlank() },
            )
        }
        // 多季：seriesTitle 是季名，弹幕要的是整部剧的剧名，从季的 parentId 再上溯一级。
        val rootSeriesTitle = directRootTitle ?: fetchedRootTitle
        // 有选集才算剧集；电影 / 单集视频即使详情有标题，也不该按标题共享标记。
        // 源没给 episodeNumber 时按选集顺序补一个，别把剧集误当电影去找剧场版。
        val currentIndex = playable.indexOfFirst { it.id == itemId }
        val currentEpisodeNumber = playable.getOrNull(currentIndex)?.episodeNumber
            ?: (currentIndex + 1).takeIf { currentIndex >= 0 }
        return EpisodeList(
            items = items,
            seriesTitle = seriesTitle?.takeIf { items.isNotEmpty() },
            containerKind = containerKind,
            containerNextItemId = firstDetail?.nextItemId,
            currentEpisodeNumber = currentEpisodeNumber,
            rootSeriesTitle = rootSeriesTitle,
            // 弹幕按集对齐用媒体库的原始集标题（综艺的日期 / 期号 / 上/下标记）。
            currentEpisodeTitle = playable.getOrNull(currentIndex)
                ?.title?.takeIf { it.isNotBlank() },
            episodeCount = playable.size,
        )
    }

    /** `SourceStore` + 命令行临时源；同 id 时命令行优先。 */
    private fun resolveConfigs(): List<SourceConfig> {
        val stored = SourceStore(this).load()
        val extra = intent.getStringExtra("config")?.let { SourceStore.parse(it) }
        val merged = buildList {
            addAll(stored)
            extra?.let { injected ->
                removeAll { it.id == injected.id }
                add(injected)
            }
        }
        return merged.map {
            if (it.dataDir.isBlank()) it.copy(dataDir = filesDir.absolutePath) else it
        }
    }

    private fun subtitleOf(detail: com.dvplayer.core.MediaDetail?): String? {
        val season = detail?.seasonCount?.takeIf { it > 1 }?.let { "共 $it 季" }
        val year = detail?.releaseDate?.take(4)?.takeIf { it.length == 4 }
        return listOfNotNull(season, year).joinToString(" · ").ifBlank { null }
    }
}

/**
 * 切内核两阶段交接的状态。
 *
 * 切内核会重建 session，播放页的 SurfaceView 随 session 销毁重建；老系统
 * （Android 9）上 SurfaceView 的位置更新事务与被摘除视图的 SurfaceControl
 * 释放跨线程竞态（UAF 崩溃）。为消除这一并发，切换拆成两个阶段：
 *
 * - 阶段一（release）：把旧 SurfaceView 移出组合，等它的 surfaceDestroyed
 *   落地、再等渲染线程在途的位置更新静默。这个窗口里没有任何 SurfaceView，
 *   也没有位置更新。
 * - 阶段二（acquire）：重建 session（[PlaybackHolder.open] 挂起旧会话）或
 *   回滚接回旧会话（[PlaybackHolder.rollback]），组合新的 SurfaceView 并
 *   attach 新内核。
 *
 * 两阶段严格串行，由播放页驱动（见 PlaybackActivity 的 LaunchedEffect(handoff)）。
 *
 * @param targetEngine 切换的目标内核；null = 回滚（目标由 [PlaybackHolder.rollback] 决定）。
 */
private data class EngineSwitchHandoff(val targetEngine: EngineId?)
