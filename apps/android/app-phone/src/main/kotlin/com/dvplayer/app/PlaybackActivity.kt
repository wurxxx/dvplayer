package com.dvplayer.app

import android.app.PictureInPictureParams
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Toast
import org.json.JSONArray
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import com.dvplayer.player.DolbyVisionProbe
import com.dvplayer.player.EngineId
import com.dvplayer.player.EngineRouter
import com.dvplayer.player.PlaybackMemory
import com.dvplayer.player.TrackKind
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DvRepoHolder
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.childrenAll
import com.dvplayer.ui.phone.data.SubtitleStylePrefs
import com.dvplayer.ui.phone.cast.CastController
import com.dvplayer.ui.phone.cast.CastSheet
import com.dvplayer.ui.phone.cast.CastUiState
import com.dvplayer.ui.phone.cast.CastingScreen
import com.dvplayer.ui.phone.player.PlayerDemo
import com.dvplayer.ui.phone.player.PlayerErrorScreen
import com.dvplayer.ui.phone.player.PlayerLoadingScreen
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
         * 播放时拉到 1f（100%），退出时还原成这个值。
         */
        const val BrightnessFollowSystem = -1f

        /** 续播门槛，和桌面版 `PlayerSession.resumeThreshold` 一致（5 秒）。 */
        const val RESUME_MIN_MS = 5_000L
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppContextHolder.set(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // Compose 的播放页根节点是透明的，黑底由窗口提供，SurfaceView 才能透出来。
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        // 起播就把屏幕拉到最亮：暗场景 / HDR 在低亮度下观感发灰。
        // 用窗口级覆盖，不改系统设置；退出时还原成跟随系统（见 onDestroy）。
        window.attributes = window.attributes.apply { screenBrightness = 1f }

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
            // 验收截图用：直接打开弹幕 / 片头片尾面板。
            "danmaku" -> PlayerPanel.Danmaku
            "markers" -> PlayerPanel.Markers
            else -> PlayerPanel.None
        }
        // 横屏默认展示电影；要看剧集选集就加 `--es demo episode`。
        val demo = intent.getStringExtra("demo")
        val noHide = intent.getBooleanExtra("no_hide", false)
        val menuOpen = mode == "menu" || intent.getBooleanExtra("menu", false)
        val itemId = intent.getStringExtra("item")?.takeIf { it.isNotBlank() }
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
                            panel = panel,
                            menuOpen = menuOpen,
                            autoHide = !noHide,
                            onBack = { finish() },
                            onRotate = ::rotateScreen,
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

    override fun onDestroy() {
        // 只有真正退出（finish）才停播。旋转 / 进后台也会走到 onDestroy，
        // 那时 isFinishing 是 false，播放要继续（画面由 detachSurface 断开）。
        // 这里再兜一次底：无论从哪条路 finish（关闭按钮、定时关闭、返回键），
        // 都保证内核被释放，不会留下后台音频。
        if (isFinishing) {
            PlaybackHolder.close()
        }
        // 亮度还原成跟随系统，即进入播放页之前的亮度。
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
     */
    private fun enterPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        if (inPip) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // API 31+ 由 auto-enter 接管：这里不能再调 enterPictureInPictureMode，
            // 系统会以 "Skip client enterPictureInPictureMode request while pausing,
            // auto-enter-pip is enabled" 拒绝并返回 false。
            syncAutoEnterPip()
            return
        }
        // API 26–30：没有 auto-enter，必须在 onUserLeaveHint 里手动进。
        val ok = runCatching { enterPictureInPictureMode(pipParams(auto = false)) }.getOrDefault(false)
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
        android.util.Log.i(TAG, "PiP 模式：$isInPictureInPictureMode")
        // PiP 里不显示系统栏，退出时按方向恢复。
        if (!isInPictureInPictureMode) {
            applySystemBars(hide = true)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // 按 Home 自动进 PiP（加载中 / 错误页不进，避免把小窗留成黑屏）。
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
        ) : Load

        data class Failed(val message: String) : Load
    }

    @Composable
    private fun RealPlayback(
        itemId: String,
        panel: PlayerPanel,
        menuOpen: Boolean,
        autoHide: Boolean,
        onBack: () -> Unit,
        onRotate: () -> Unit,
    ) {
        // 选集：点了另一集就换 itemId 重新取播放源，不用退出播放页。
        var playingItemId by remember(itemId) { mutableStateOf(itemId) }
        val state by produceState<Load>(Load.Loading, playingItemId) {
            value = withContext(Dispatchers.IO) { load(playingItemId) }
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
                val fresh = withContext(Dispatchers.IO) {
                    runCatchingNoCancellation { DvRepoHolder.repo?.records() }.getOrNull()
                }
                // 拿到才覆盖：核心没就绪 / 请求失败时保留上一份快照。
                if (fresh != null) episodeRecords = fresh
            }
        }
        // 有选集才值得拉：电影没有集，面板也不会停在选集上。
        val hasEpisodes = (state as? Load.Ready)?.model?.episodes?.isNotEmpty() == true
        LaunchedEffect(hasEpisodes, playingItemId) {
            if (hasEpisodes) refreshEpisodeRecords()
        }

        when (val current = state) {
            Load.Loading -> PlayerLoadingScreen()
            is Load.Failed -> PlayerErrorScreen(current.message, onBack)
            is Load.Ready -> RealPlayerScreen(
                model = current.model,
                play = current.play,
                engineId = current.engine,
                dvProfile = current.dvProfile,
                proxy = current.proxy,
                allowSelfSigned = current.allowSelfSigned,
                mediaInfo = current.info,
                markerKey = current.markerKey,
                danmakuTitle = current.danmakuTitle,
                danmakuEpisode = current.danmakuEpisode,
                danmakuYear = current.danmakuYear,
                episodeRecords = episodeRecords,
                onEpisodePanelOpened = refreshEpisodeRecords,
                panel = panel,
                menuOpen = menuOpen,
                autoHide = autoHide,
                onBack = {
                    // 用户主动退出播放：存进度并释放内核（和 Activity 被回收区分开）。
                    PlaybackHolder.close()
                    onBack()
                },
                onRotate = onRotate,
                onPip = ::enterPip,
                onPlayEpisode = { id ->
                    if (id != playingItemId) {
                        // 先停旧会话：新的一集要重新登录取直链，别让上一集继续响。
                        PlaybackHolder.close()
                        playingItemId = id
                    }
                },
            )
        }
    }

    /** 带真内核的播放页：SurfaceView 出画，进度 / 暂停 / 倍速 / 轨道都走内核。 */
    @Composable
    private fun RealPlayerScreen(
        model: PlayerUiModel,
        play: PlaySource,
        engineId: EngineId,
        dvProfile: Int?,
        proxy: String,
        allowSelfSigned: Boolean,
        mediaInfo: MediaInfo?,
        markerKey: String,
        danmakuTitle: String?,
        danmakuEpisode: Int?,
        danmakuYear: Int?,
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
        val startMs = remember(play.url, play.positionSeconds) {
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
            android.util.Log.i(
                TAG,
                "续播位置 local=$local server=$server duration=$knownDuration " +
                    "nearEnd=$nearEnd -> $result",
            )
            result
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
                mediaDurationMs = model.durationMs,
                // 轨道偏好按播放的条目存（桌面版同口径）：详情页选的音轨 /
                // 字幕起播时套到这一条上，不串到别的片。
                trackItemId = play.itemId,
                // 通知栏标题与顶栏同源（规整后的），不再是可能为空的裸 source.title。
                notificationTitle = model.title,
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
        DisposableEffect(session) {
            onDispose { PlaybackHolder.detachSurface() }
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
                    android.widget.Toast.makeText(
                        context,
                        "读不到这个文件（超过 20 MB 或没有权限）",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                session.importDanmaku(loaded.first, loaded.second)
            }
        }
        // 播完自动下一集：设置里打开后，内核报结束后按选集顺序起下一集；
        // 最后一集 / 电影就停住（和之前一样停在最后一帧）。只读一次设置，
        // 播放中进不了设置页，不用热切换。
        val autoNext = remember { PlaybackPrefs(context).autoNext }
        LaunchedEffect(playback.ended) {
            if (!playback.ended || !autoNext) return@LaunchedEffect
            val index = model.episodes.indexOfFirst { it.current }
            if (index < 0) return@LaunchedEffect
            val next = model.episodes.getOrNull(index + 1) ?: return@LaunchedEffect
            val nextId = next.id?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
            android.util.Log.i(TAG, "播完自动下一集：$nextId")
            onPlayEpisode(nextId)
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
            val index = model.episodes.indexOfFirst { it.current }
            val nextId = model.episodes.getOrNull(index + 1)?.id?.takeIf { it.isNotBlank() }
            if (index >= 0 && nextId != null) {
                android.util.Log.i(TAG, "跳过片尾 → 下一集：$nextId")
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

        // PiP 的窗口形状用内核报的真实比例；起播拿到时长后才允许按 Home 进 PiP。
        LaunchedEffect(reportedAspect, playback.durationMs) {
            reportedAspect?.let { if (it > 0.1f) videoAspect = it }
            playbackReady = playback.durationMs > 0
            // API 31+：注册 auto-enter 后系统自己接管 Home 键进 PiP；
            // 媒体没就绪前要关掉，否则会把加载中的黑屏缩成小窗。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) syncAutoEnterPip()
        }

        // 按画面比例自动选方向：竖屏短剧保持竖屏，16:9 电影转横屏。
        // 启动参数显式指定了 mode（截图 / 验收）或用户手动转过，就不动。
        LaunchedEffect(reportedAspect) {
            val aspect = reportedAspect ?: return@LaunchedEffect
            if (aspect <= 0.1f) return@LaunchedEffect
            if (intent.getStringExtra("mode").isNullOrEmpty() && !manualRotation) {
                android.util.Log.i(TAG, "按画面比例自动选方向：${"%.3f".format(aspect)}")
                requestedOrientation = if (aspect < 0.95f) {
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                } else {
                    // SENSOR_LANDSCAPE：横屏后手机翻 180° 画面跟着转。
                    // 以前用固定 LANDSCAPE，翻转后画面一直停在一个方向。
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                }
            }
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
        DisposableEffect(activityWindow) {
            onDispose { activityWindow?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }

        val surfaceView = remember(session) {
            SurfaceView(context).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        session.attach(holder.surface, width, height)
                        // Media3 走 View 而不是裸 Surface；mpv 会忽略这一句。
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
            if (!castSheet) Toast.makeText(context, failed.message, Toast.LENGTH_SHORT).show()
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
                // 真内核路径下视频区是整屏，画面形状由内核按内容比例居中决定，
                // 这里不再用它收窄容器（那样超宽屏会多留一圈黑边）。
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
                playbackError = playbackError,
                onRetry = session::retry,
                onSeek = session::seekTo,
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
                    currentEngine = if (name.contains("Media3", ignoreCase = true)) {
                        EngineId.MEDIA3
                    } else {
                        EngineId.MPV
                    }
                },
                // 新内核确实出画了：挂起的旧会话可以真关掉，释放它的缓冲。
                onEngineSettled = { PlaybackHolder.commitSwitch() },
                // 新内核播不了：把挂起的旧会话接回来。它的解复用缓冲还在，不用重新
                // 打开流，所以不会再有十几秒黑屏。
                onRollbackEngine = {
                    val back = PlaybackHolder.rollback()
                    if (back != null) {
                        currentEngine = back.engineId
                        sessionVersion++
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
                    // AndroidView 的 factory 只跑一次：换集 / 换内核后 session 变了，
                    // 必须把 View 一起换掉，否则新的 mpv 拿不到 Surface（日志里是
                    // 「GL 未就绪，暂存」），画面停在上一集的最后一帧。
                    key(session) {
                        Box(Modifier.fillMaxSize()) {
                            AndroidView(
                                factory = { surfaceView },
                                modifier = Modifier.fillMaxSize(),
                            )
                            if (subtitleView != null) {
                                AndroidView(
                                    factory = { subtitleView },
                                    modifier = Modifier.fillMaxSize(),
                                )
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

    private suspend fun load(itemId: String): Load {
        val hub = MediaHub.open() ?: return Load.Failed("核心不可用：MediaHub.open 返回 null")
        return try {
            hub.use { media ->
                val configs = resolveConfigs()
                if (configs.isEmpty()) {
                    return Load.Failed(
                        "还没有配置源。先用 --es config '<SourceConfig JSON>' 启动，\n" +
                            "或在设置页里添加源。",
                    )
                }

                val connections = media.addMany(configs)
                val okIds = connections.filter { it.ok }.map { it.id }.toSet()
                if (okIds.isEmpty()) {
                    val detail = connections.joinToString("\n") { "${it.name}：${it.error ?: "登录失败"}" }
                    return Load.Failed("所有源都连不上：\n$detail")
                }

                val sourceId = itemId.substringBefore(':', "")
                if (sourceId.isNotEmpty() && sourceId !in okIds) {
                    val failed = connections.firstOrNull { it.id == sourceId }
                    return Load.Failed("源 $sourceId 未连上：${failed?.error ?: "不在配置里"}")
                }

                val play = media.playSource(itemId)
                val detail = runCatching { media.detail(itemId) }.getOrNull()
                val info = runCatching { media.mediaInfo(itemId) }.getOrNull()
                // 剧集播放时 itemId 是某一集，父级（整部剧）由详情页随 intent 带进来；
                // 没有父级就是电影 / 单集视频，选集为空。
                val seriesId = intent.getStringExtra("series")?.takeIf { it.isNotBlank() }
                val episodeList = runCatching {
                    loadEpisodes(media, seriesId, detail, itemId)
                }.getOrDefault(EpisodeList(emptyList(), null))
                val episodes = episodeList.items
                val sources = runCatching { media.sources() }.getOrDefault(emptyList())
                val source = sources.firstOrNull { it.id == sourceId }
                val config = configs.firstOrNull { it.id == sourceId }
                // 源配置里的代理（设置页 / 抽屉里填的）；没配就是空串，直连。
                val proxy = config?.proxy.orEmpty()
                // 片头片尾按剧名记（和桌面端一致）。播放记录的 parentId 只到季，
                // 直接拿季标题会把同一部剧按季拆成几个键，所以剧名优先取记录里的
                // seriesTitle；当前集没记录时用同季任一记录补，最后才退回选集标题
                // （剧 id 入口就是剧名）和条目 id。从剧 id 进来时选集标题已经是
                // 剧名，不用再拉一次记录。
                val episodeRecords = if (detail?.kind == "episode" && episodeList.containerKind != "series") {
                    runCatching { media.records() }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                val currentRecord = episodeRecords.firstOrNull { it.itemId == itemId }
                val recordSeriesTitle = recordSeriesTitleFor(episodeRecords, itemId, seriesId)
                val markerKey = skipMarkerKey(
                    itemId = itemId,
                    episodeSeriesTitle = episodeList.seriesTitle,
                    recordSeriesTitle = recordSeriesTitle,
                    recordTitle = currentRecord?.title?.takeIf { currentRecord?.episodeNumber != null },
                )
                // 设置里的「HDR10+ 切 Media3」关掉时直接给 mpv，省掉解码探测。
                val hdr10PlusToMedia3 = PlaybackPrefs(this@PlaybackActivity).hdr10PlusToMedia3

                val engineHint = intent.getStringExtra("engine")
                    ?.takeIf { it == "mpv" || it == "Media3" }
                val engineId = when {
                    engineHint == "mpv" -> EngineId.MPV
                    engineHint == "Media3" -> EngineId.MEDIA3
                    // 原盘只有 mpv 认识；其余走路由（HDR10+ → Media3）。
                    play.disc -> EngineId.MPV
                    else -> runCatching {
                        EngineRouter(this@PlaybackActivity)
                            .choose(play.url, hdr10PlusToMedia3 = hdr10PlusToMedia3).engine
                    }.getOrDefault(EngineId.MPV)
                }
                // DV 的 profile 决定解码方式：P5（IPTPQc2）必须软解，P7 / P8 走硬解。
                // 本地文件起播前探一次；网络源用核心 play_source 带出来的 profile
                // （飞牛 dv_profile / Emby / Jellyfin 的 dolby_vision_profile）：拿得到
                // 就在 load 前定下软解 / SDR 呈现，不再等起播后的补判闪窗口；拿不到
                // （null）不额外读码流（会拖慢起播），由 mpv 打开文件后从容器头里报
                // （`current-tracks/video/dolby-vision-profile`）补判兜住。
                val dvProfile = if (play.url.contains("://")) {
                    play.dvProfile
                } else {
                    runCatching { DolbyVisionProbe.probe(play.url)?.profile }.getOrNull()
                }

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
                        hasNext = episodes.indexOfFirst { it.current }
                            .let { it in 0 until episodes.size - 1 },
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
                )
            }
        } catch (err: Exception) {
            Load.Failed("${err.javaClass.simpleName}：${err.message ?: "未知错误"}")
        }
    }

    /** 选集加载结果：集列表，以及它们所属的剧名（电影 / 单集为 null）。 */
    private data class EpisodeList(
        val items: List<PlayerEpisode>,
        val seriesTitle: String?,
        /** `seriesTitle` 取自哪个容器：`series` 是剧名，`season` 是季名，空是未知。 */
        val containerKind: String? = null,
        /** 当前这一集的集号（弹幕按「剧名 + 集号」匹配时用）。 */
        val currentEpisodeNumber: Int? = null,
        /**
         * 整部剧的剧名。多季时 [seriesTitle] 是季名（「第 3 季」），弹幕要的是
         * 剧名（「星球大战：幻境」）；这里从季再上溯一级拿父级标题。
         */
        val rootSeriesTitle: String? = null,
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
        val first = seriesId
            ?: detail?.singleChildId
            ?: detail?.id
            ?: return EpisodeList(emptyList(), null)
        // 剧名用来判断「分集名」是不是只是把剧名重复了一遍（飞牛这些源就是这么给的）。
        // 顺手记下容器的类型：`series` 说明拿到的标题就是剧名，不用再去查播放记录。
        val firstDetail = runCatching { media.detail(first) }.getOrNull()
        val seriesTitle = firstDetail?.title ?: detail?.title
        val containerKind = firstDetail?.kind
        val kids = media.children(first, pageSize = 200).items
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
        val rootSeriesTitle = if (containerKind == "season") {
            firstDetail?.parentId?.let { parent ->
                runCatching { media.detail(parent) }.getOrNull()?.title
            }
        } else {
            null
        }
        // 有选集才算剧集；电影 / 单集视频即使详情有标题，也不该按标题共享标记。
        // 源没给 episodeNumber 时按选集顺序补一个，别把剧集误当电影去找剧场版。
        val currentIndex = playable.indexOfFirst { it.id == itemId }
        val currentEpisodeNumber = playable.getOrNull(currentIndex)?.episodeNumber
            ?: (currentIndex + 1).takeIf { currentIndex >= 0 }
        return EpisodeList(
            items = items,
            seriesTitle = seriesTitle?.takeIf { items.isNotEmpty() },
            containerKind = containerKind,
            currentEpisodeNumber = currentEpisodeNumber,
            rootSeriesTitle = rootSeriesTitle,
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
