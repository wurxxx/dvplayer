package com.dvplayer.app.tv

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.material3.Text
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaInfo
import com.dvplayer.core.MediaItem
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.PlaySource
import com.dvplayer.data.DvRepoHolder
import com.dvplayer.data.DvRepository
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.PlayerTitles
import com.dvplayer.data.childrenAll
import com.dvplayer.design.DvTheme
import com.dvplayer.player.DolbyVisionProbe
import com.dvplayer.player.EngineId
import com.dvplayer.player.EngineRouter
import com.dvplayer.player.PlaybackMemory
import com.dvplayer.player.TrackKind
import com.dvplayer.ui.tv.LocalDvRepo
import com.dvplayer.ui.tv.TvEpisode
import com.dvplayer.ui.tv.TvPlaybackScreen
import com.dvplayer.ui.tv.TvPlaybackState
import com.dvplayer.ui.tv.TvPlaybackUi
import com.dvplayer.ui.tv.TvSeason
import com.dvplayer.ui.tv.TvSpec
import com.dvplayer.ui.tv.TvTrackPanelKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.dvplayer.data.runCatchingNoCancellation

/**
 * TV 播放页：整屏 SurfaceView + [TvPlaybackScreen] 的层。
 *
 * 进入方式：`--es item <sourceId:itemId>`（和手机侧同一个约定）。
 * 键位（docs/UI-DESIGN §5 / 概念稿 v3）：OK 播放暂停 / 错误重试；←→ seek ±10s；
 * ↑ 音轨循环 / 收起轨道面板或选集抽屉；↓ 进控制条、条内再按一次开选集抽屉
 * （抽屉内 OK 换集，多季时焦点先落季胶囊、↓ 再进剧集行）；控制条音轨 / 字幕
 * 胶囊 OK 开轨道 / 字幕面板（OK 选中、↑ 收起）；MENU 信息层；BACK 停播退出。
 *
 * TV 不做 PiP / 投屏 / 弹幕，会话是 [TvPlaybackSession] 精简版。
 */
class TvPlaybackActivity : ComponentActivity() {

    /** 键位分发和 Compose 共用的 UI 状态。 */
    private val ui = TvPlaybackUi()

    /** 当前会话；[dispatchKeyEvent] 和退出回调都要摸它。 */
    @Volatile private var sessionRef: TvPlaybackSession? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // 根节点透明，黑底由窗口提供，SurfaceView 的视频才透得出来。
        window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.BLACK))
        window.attributes = window.attributes.apply { screenBrightness = 1f }
        goFullscreen()

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                sessionRef?.close()
                finish()
            }
        })

        val itemId = intent.getStringExtra("item").orEmpty()
        setContent {
            DvTheme(darkTheme = true) {
                TvPlaybackRoute(
                    itemId = itemId,
                    ui = ui,
                    onSession = { sessionRef = it },
                    onExit = { finish() },
                    onSeek = { delta ->
                        sessionRef?.let { s ->
                            s.seekTo((s.state.value.positionMs + delta).coerceAtLeast(0))
                        }
                    },
                    onTogglePause = { sessionRef?.togglePause() },
                    onCycleAudio = { sessionRef?.cycleAudio() },
                    onToggleSubtitle = { sessionRef?.toggleSubtitle() },
                )
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goFullscreen()
    }

    override fun onDestroy() {
        if (isFinishing) sessionRef?.close()
        runCatching { window.attributes = window.attributes.apply { screenBrightness = -1f } }
        super.onDestroy()
    }

    /** TV 遥控器的物理键在这里统一路由：抽屉关着时全部吃掉，开着时放给焦点系统。 */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        ui.controlsTick++
        val session = sessionRef
        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK -> return super.dispatchKeyEvent(event)

            KeyEvent.KEYCODE_MENU -> {
                ui.infoOpen = !ui.infoOpen
                return true
            }

            KeyEvent.KEYCODE_DPAD_CENTER -> {
                // 焦点在控制条 / 面板里时 OK 是「激活胶囊 / 选轨」，交给 Compose 焦点系统。
                if (ui.drawerOpen || ui.trackPanel != null || ui.barFocused || session == null) {
                    return super.dispatchKeyEvent(event)
                }
                if (session.error.value != null) session.retry() else session.togglePause()
                return true
            }

            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (ui.drawerOpen || ui.trackPanel != null) return super.dispatchKeyEvent(event)
                // 控制条里再按一次 ↓：开选集抽屉（B2-b）；没有选集就不开，别弹空壳。
                // 第一下 ↓ 的 requestFocus 是异步的：连按两下时第二下可能还落在
                // 「焦点请求中」，把 focusBarRequested 也当「已在条内」，
                // 不然快速双击永远只算第一下、抽屉永远不开。
                if (ui.barFocused || ui.focusBarRequested) {
                    if (ui.episodesAvailable) ui.drawerOpen = true
                    return true
                }
                // 把焦点送进控制条：屏幕等胶囊组合完再真正 requestFocus。
                ui.focusBarRequested = true
                return true
            }

            KeyEvent.KEYCODE_DPAD_UP -> {
                // 抽屉优先：抽屉从控制条里打开时 barFocused 还挂着 true，
                // 先判抽屉，不然第一下 ↑ 只清了 barFocused、抽屉收不起来。
                if (ui.drawerOpen) {
                    // 收抽屉后焦点回控制条，别悬空。
                    ui.drawerOpen = false
                    ui.barFocused = false
                    ui.focusBarRequested = true
                } else if (ui.trackPanel != null) {
                    // 收面板后焦点回控制条，别悬空。
                    ui.trackPanel = null
                    ui.barFocused = false
                    ui.focusBarRequested = true
                } else if (ui.barFocused) {
                    ui.barFocused = false
                } else {
                    session?.cycleAudio()
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (ui.drawerOpen || ui.trackPanel != null || ui.barFocused || session == null) {
                    return super.dispatchKeyEvent(event)
                }
                val delta = if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -10_000L else 10_000L
                val target = (session.state.value.positionMs + delta).coerceAtLeast(0)
                session.seekTo(target)
                ui.seekHint = if (delta < 0) "快退 10s" else "快进 10s"
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun goFullscreen() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}

private const val TAG = "DvTvPlayback"

/** 起播加载结果。 */
private sealed interface Load {
    data class Ready(
        val title: String,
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
        /** 降级原因（DV P5 改路由等），播放页规格 chips / 信息层写清；无降级为 null。 */
        val kernelNote: String?,
    ) : Load

    data class Failed(val message: String) : Load
}

@Composable
private fun TvPlaybackRoute(
    itemId: String,
    ui: TvPlaybackUi,
    onSession: (TvPlaybackSession?) -> Unit,
    onExit: () -> Unit,
    onSeek: (Long) -> Unit,
    onTogglePause: () -> Unit,
    onCycleAudio: () -> Unit,
    onToggleSubtitle: () -> Unit,
) {
    val context = LocalContext.current
    // 主界面挂过 holder 就共用同一个仓库；直接 adb 进来时自己建一个连上。
    val repo = remember {
        (DvRepoHolder.repo ?: DvRepository(context).also { DvRepoHolder.repo = it })
    }
    // 换集（B2-b）：当前条目 id 一变就重跑 load；ReadyPlayback 的会话随新 url
    // 重建，旧会话在 DisposableEffect 里 close 掉。
    var currentItemId by remember(itemId) { mutableStateOf(itemId) }
    // 换集重跑时先把值清成 null：produceState 的 state 无键，旧值会保留到
    // 新 load 完成，旧会话会继续出声（手机侧同款先停旧会话：
    // PlaybackActivity.kt:414-420）。producer 第一行清值，ReadyPlayback
    // 离场、DisposableEffect 顺带 close 旧会话。
    val loaded by produceState<Load?>(null, currentItemId) {
        value = null
        value = withContext(Dispatchers.IO) { load(repo, context, currentItemId) }
    }

    when (val current = loaded) {
        null -> LoadingNotice("正在连接媒体源…")

        is Load.Failed -> TvPlaybackScreen(
            ui = ui,
            title = "播放失败",
            sourceId = "",
            state = TvPlaybackState(),
            error = current.message,
            onRetry = onExit,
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

        is Load.Ready -> ReadyPlayback(
            current,
            repo,
            context,
            ui,
            onSession,
            onSeek,
            onTogglePause,
            onCycleAudio,
            onToggleSubtitle,
            onPlayEpisode = { id ->
                // 重选当前集也收抽屉，别留在原地；换集时 load 的 producer
                // 第一行会把值清成 null（见 produceState 处），旧集立即停。
                ui.drawerOpen = false
                if (id != currentItemId) {
                    currentItemId = id
                }
            },
        )
    }
}

@Composable
private fun LoadingNotice(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = Color.White.copy(alpha = 0.8f), fontSize = 14.sp)
    }
}

@Composable
private fun ReadyPlayback(
    load: Load.Ready,
    repo: DvRepository,
    context: Context,
    ui: TvPlaybackUi,
    onSession: (TvPlaybackSession?) -> Unit,
    onSeek: (Long) -> Unit,
    onTogglePause: () -> Unit,
    onCycleAudio: () -> Unit,
    onToggleSubtitle: () -> Unit,
    onPlayEpisode: (String) -> Unit,
) {
    val session = remember(load.play.url) {
        TvPlaybackSession(
            context = context,
            repo = repo,
            source = load.play,
            engineId = load.engineId,
            dvProfile = load.dvProfile,
            startPositionMs = load.startMs,
            proxy = load.proxy,
            mediaInfo = load.info,
            allowSelfSigned = load.allowSelfSigned,
        )
    }
    // 会话挂到 Activity 上供键位分发；离开时摘掉。换集时旧会话走这里 close：
    // 只 save 不 close 的话上一集的内核不释放、还会继续出声（手机端换集也是
    // 先停旧会话）。close 幂等，Activity 退出路径重复调也没事。
    DisposableEffect(session) {
        onSession(session)
        onDispose {
            onSession(null)
            session.close()
        }
    }

    val state by session.state.collectAsState()
    val error by session.error.collectAsState()

    // ---- 选集抽屉（B2-b）----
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

    // 实际输出规格（B2-c / §5）：内核来自路由结果，分辨率 / 帧率 / 动态范围来自
    // 服务端详情；实际解码编码在 state.videoCodec 里，屏幕层合并展示。
    val spec = remember(load) {
        val v = load.info?.video
        val resolution = if (v?.width != null && v?.height != null) {
            listOfNotNull(
                "${v.width}×${v.height}",
                v.frameRate?.takeIf { it > 0 }?.let(::fpsLabel),
            ).joinToString(" · ")
        } else {
            null
        }
        TvSpec(
            kernel = if (load.engineId == EngineId.MPV) "mpv" else "Media3",
            resolution = resolution,
            dynamicRange = if (v?.dolbyVision == true) "Dolby Vision" else null,
            note = load.kernelNote,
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
                    session.attach(holder.surface, w, h)
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    session.detach()
                }
            })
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
                // 选完关面板，焦点回控制条。
                ui.trackPanel = null
                ui.barFocused = false
                ui.focusBarRequested = true
            },
            video = {
                // AndroidView 的 factory 只跑一次：换集后 session 变了要连 View 一起换。
                key(session) {
                    AndroidView(factory = { surfaceView }, modifier = Modifier.fillMaxSize())
                }
            },
        )
    }
}

/** 帧率标签：整数显整数，否则保留到三位小数（23.976fps / 29.97fps）。 */
private fun fpsLabel(fps: Double): String =
    if (fps % 1.0 == 0.0) "${fps.toLong()}fps"
    else "%.3f".format(fps).trimEnd('0').trimEnd('.') + "fps"

/** 起播加载：直链 / 引擎路由 / 续播点，和手机侧同一套约定但只留 TV 要用的。 */
private suspend fun load(repo: DvRepository, context: Context, itemId: String): Load {
    Log.i("DvTvPlayback", "load itemId=$itemId")
    return try {
        if (!repo.ready) repo.connect()
        if (repo.connectedCount() == 0) return Load.Failed("没有已连接的媒体源")

        val sourceId = itemId.substringBefore(':', "")
        val play = repo.playSource(itemId)
        val detail = runCatchingNoCancellation { repo.detail(itemId) }.getOrNull()
        val info = repo.mediaInfo(itemId)
        val cfg = repo.configs.firstOrNull { it.id == sourceId }

        val routedEngine = if (play.disc) {
            EngineId.MPV
        } else {
            runCatching {
                EngineRouter(context).choose(
                    play.url,
                    hdr10PlusToMedia3 = PlaybackPrefs(context).hdr10PlusToMedia3,
                )
            }.getOrDefault(
                com.dvplayer.player.RoutingPolicy.Decision(EngineId.MPV, "路由失败"),
            ).engine
        }
        // 本地文件起播前探 DV profile；网络源用核心 play_source 带出来的 profile
        // （拿不到为 null），再由下面的 dvForRoute 决定是否 HTTP 探测兜底路由。
        val dvProfile = if (play.url.contains("://")) {
            play.dvProfile
        } else {
            runCatching { DolbyVisionProbe.probe(play.url)?.profile }.getOrNull()
        }
        // TV 侧覆盖（2026-12 定）：老设备 mpv 的 DV P5 软整形链路不出帧（黑屏），
        // 平台 mediacodec 对 P5 也起不来；改交 Media3 把 BL 当普通 HEVC 播——这类
        // 设备本就没有 DV 显示，丢元数据可接受。只改 TV 路由；手机侧保持
        // RoutingPolicy 规则 3（DV → mpv 整形）不动。网络源没有本地探测，用 HTTP
        // Range 头尾扫一遍拿同一个信号；探测失败保持原路由。
        // 带代理的源不切：Media3 的默认 HttpDataSource 不走代理，切了必失败。
        val dvForRoute = dvProfile
            ?: if (play.url.contains("://")) {
                runCatching {
                    DolbyVisionProbe.probeRemote(
                        play.url,
                        play.headers.map { it.name to it.value },
                        cfg?.allowSelfSigned ?: true,
                    )
                }.getOrNull()?.profile
            } else {
                null
            }
        val engineId = if (
            routedEngine == EngineId.MPV && !play.disc &&
            dvForRoute == 5 && cfg?.proxy.isNullOrBlank()
        ) {
            EngineId.MEDIA3
        } else {
            routedEngine
        }
        if (engineId != routedEngine) {
            Log.i(TAG, "DV P$dvForRoute：TV 路由改 Media3（原 $routedEngine）")
        }
        // 降级原因（B2-c / §5）：DV P5 改路由 Media3 时播放页写清，别让用户猜。
        val kernelNote = if (engineId == EngineId.MEDIA3 && routedEngine == EngineId.MPV) {
            "DV P$dvForRoute → 只播 BL"
        } else {
            null
        }

        // 续播：本地记录和服务端记录取较晚的（同手机端）；停在片尾就从头放。
        val local = PlaybackMemory(context).position(play.url)
        val server = play.positionSeconds.coerceAtLeast(0) * 1000
        val saved = maxOf(local, server)
        val durationMs = ((if (play.durationSeconds > 0) play.durationSeconds
            else detail?.runtimeSeconds ?: 0) * 1000)
        val nearEnd = durationMs > 0 && saved >= durationMs - 5_000
        val startMs = saved.takeIf { it >= 5_000L && !nearEnd } ?: 0L

        // 选集（B2-b）：和起播同一次 load 里拿，失败不挡播放（抽屉只是没得选）。
        // 门控日志：抽屉开不开全看这两个 size，静默吞失败会查无对证。
        val episodeBox = runCatchingNoCancellation { loadEpisodes(repo, detail) }
            .onFailure { Log.w(TAG, "loadEpisodes 异常：${it.message}") }
            .getOrDefault(EpisodeBox())
        Log.i(
            TAG,
            "选集门控：detail=${detail?.kind ?: "null"} seasons=${episodeBox.seasons.size} " +
                "eps=${episodeBox.episodes.size} first=${episodeBox.episodes.firstOrNull()?.title?.take(24)}",
        )
        // 选集抽屉的播放记录：和手机端选集面板、观看页继续观看同源（核心
        // records()）。TV 侧沿用「和起播同一次 load 里拿」的约定；有集才拉，
        // 失败当没有记录（抽屉只是不显示进度，不挡播放）。
        val records = if (episodeBox.episodes.isNotEmpty()) {
            runCatchingNoCancellation { repo.records() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        Load.Ready(
            // 顶栏标题过一遍共享的 PlayerTitles：飞牛 / Emby 刮削失败写的
            // 「（未命名）」「(未命名)」不算数，退到详情标题，再退到 itemId。
            title = PlayerTitles.realTitle(play.title)
                ?: PlayerTitles.realTitle(detail?.title)
                ?: itemId,
            sourceId = sourceId,
            play = play,
            engineId = engineId,
            dvProfile = dvProfile,
            proxy = cfg?.proxy.orEmpty(),
            allowSelfSigned = cfg?.allowSelfSigned ?: true,
            info = info,
            startMs = startMs,
            itemId = itemId,
            seasons = episodeBox.seasons,
            episodes = episodeBox.episodes,
            seasonIndex = episodeBox.seasonIndex,
            records = records,
            kernelNote = kernelNote,
        )
    } catch (err: Exception) {
        Load.Failed("${err.javaClass.simpleName}：${err.message ?: "未知错误"}")
    }
}

/** 选集盒子：季列表（无多季容器时为空）、当前季的集、当前季下标。 */
private data class EpisodeBox(
    val seasons: List<MediaItem> = emptyList(),
    val episodes: List<MediaItem> = emptyList(),
    val seasonIndex: Int = 0,
)

/**
 * 选集：和手机侧 PlaybackActivity.loadEpisodes 同一条路——
 * 集 → 所属季 → 整部剧拿季列表；季能上溯就用季列表 + 当前季；上溯不到
 * （单层目录）就把当前容器当集源。电影 / 拿不到详情时全空。
 */
private suspend fun loadEpisodes(repo: DvRepository, detail: MediaDetail?): EpisodeBox {
    val kind = detail?.kind.orEmpty()
    if (kind == "movie" || kind == "video") return EpisodeBox()
    val seasonId = when (kind) {
        "episode" -> detail?.parentId
        "season" -> detail?.id
        else -> null
    }
    val seriesId = when (kind) {
        "series" -> detail?.id
        "season", "episode" -> {
            val container = seasonId ?: return EpisodeBox()
            runCatchingNoCancellation { repo.detail(container).parentId }.getOrNull()
        }
        else -> null
    }
    if (seriesId != null) {
        val seasons = runCatchingNoCancellation { repo.children(seriesId, pageSize = 200).items }
            .getOrDefault(emptyList())
            .filter { it.kind == "season" }
        if (seasons.isNotEmpty()) {
            val idx = seasons.indexOfFirst { it.id == seasonId }.takeIf { it >= 0 } ?: 0
            // 分批取全（合并按 Id 去重）：单季可能超一页，以前一次取 500 会截断丢集。
            val eps = runCatchingNoCancellation { repo.childrenAll(seasons[idx].id) }
                .getOrDefault(emptyList())
            return EpisodeBox(seasons, eps, idx)
        }
    }
    val containerId = seasonId ?: detail?.singleChildId ?: detail?.id ?: return EpisodeBox()
    // 分批取全（合并按 Id 去重）：单层目录可能超一页，以前一次取 500 会截断丢集。
    val eps = runCatchingNoCancellation { repo.childrenAll(containerId) }
        .getOrDefault(emptyList())
    return EpisodeBox(episodes = eps)
}

/** 集列表 → 抽屉卡：过滤可播、按集号排、标当前集、挂观看进度。 */
private fun mapEpisodes(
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