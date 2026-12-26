package com.dvplayer.ui.tv

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import com.dvplayer.design.DvTheme
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 播放屏准备阶段（[TvPlaybackScreen] 的 `preparing = true`）的显示路径回归：
 * 点播放直接进播放界面，媒体库取数期间界面就是播放屏本身——视频区空、中间
 * 浮「正在加载…」大胶囊，且该文案跨准备 → 会话建立连续不变（与手机端同
 * 口径，避免两段文案切换的换屏感）；切集时顶栏立即摆现拼的新集标题
 * （episodeSwitchTopBarTitle 的产出，纯逻辑钉在 TvPlaybackActivityTest），
 * 不等新会话起播；首次打开没有标题就不摆顶栏，也不摆源徽标（源未知）。
 *
 * 标题怎么拼（季 / 集号 / 集名的降级、占位过滤）是纯逻辑，钉在
 * TvPlaybackActivityTest 的 episodeSwitchTopBarTitle 用例。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvPlaybackScreenPreparingUiTest : TvScreenTestBase() {

    private fun render(
        title: String = "",
        sourceId: String = "",
        preparing: Boolean = true,
        state: TvPlaybackState = TvPlaybackState(),
    ) {
        val ui = TvPlaybackUi()
        val repo = FakeDvRepo(context)
        if (sourceId.isNotBlank()) repo.seedSource(sourceId, "源一")
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvPlaybackScreen(
                        ui = ui,
                        title = title,
                        sourceId = sourceId,
                        state = state,
                        error = null,
                        onRetry = {},
                        onSeek = {},
                        onTogglePause = {},
                        onCycleAudio = {},
                        onToggleSubtitle = {},
                        seasons = emptyList(),
                        activeSeason = 0,
                        episodes = emptyList(),
                        onSeasonSelect = {},
                        onPlayEpisode = {},
                        spec = null,
                        onSelectTrack = { _, _ -> },
                        preparing = preparing,
                        video = {},
                    )
                }
            }
        }
        settle()
        advanceFrames()
    }

    @Test
    fun `切集准备阶段顶栏立即显示新集标题`() {
        // 切到第 2 集时准备阶段拿到的标题（episodeSwitchTopBarTitle 的产出）。
        render(title = "泪雨王国（第1季 第2集 决斗：复仇）")
        compose.onNodeWithText("泪雨王国（第1季 第2集 决斗：复仇）").assertExists()
        // 加载胶囊照常在界面内浮着。
        compose.onNodeWithText("正在加载…").assertExists()
    }

    @Test
    fun `无标题准备阶段只有加载胶囊不摆顶栏`() {
        // 首次打开 / 拼不出：没有标题可摆，界面只有加载胶囊。
        render(title = "")
        compose.onNodeWithText("正在加载…").assertExists()
        // 控制层初始隐藏：标签行 / 进度条都不出现。
        compose.onNodeWithText("原画").assertDoesNotExist()
        compose.onNodeWithText("信息").assertDoesNotExist()
    }

    @Test
    fun `准备阶段源未知不摆源徽标`() {
        // 源 id 还没解析出来（准备阶段恒空）：不显示「源」占位徽标。
        render(title = "某片", sourceId = "")
        compose.onNode(hasText("源")).assertDoesNotExist()
    }

    @Test
    fun `会话建立后胶囊文案连续不变`() {
        // 准备态 → 会话建立（preparing = false、占位状态未起播）：加载胶囊
        // 仍是同一文案「正在加载…」，跨阶段连续、无文案切换（手机同口径）。
        render(title = "", preparing = false)
        compose.onNodeWithText("正在加载…").assertExists()
    }

    @Test
    fun `起播后加载胶囊收掉`() {
        // 内核报 started 后 loadingNow 收，大胶囊淡出（缓冲另显小胶囊）。
        render(
            title = "",
            preparing = false,
            state = TvPlaybackState(positionMs = 5_000, durationMs = 60_000, started = true),
        )
        compose.onNodeWithText("正在加载…").assertDoesNotExist()
    }

    @Test
    fun `准备阶段按下一唤出控制层但不落焦标签行`() {
        // 准备阶段允许唤出控制层（交互门控），但焦点请求不进标签行
        // （loadingNow 期间 focusBarRequested 被清），面板内容不展开。
        val ui = TvPlaybackUi().apply { controlsVisible = true }
        val repo = FakeDvRepo(context)
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvPlaybackScreen(
                        ui = ui,
                        title = "",
                        sourceId = "",
                        state = TvPlaybackState(),
                        error = null,
                        onRetry = {},
                        onSeek = {},
                        onTogglePause = {},
                        onCycleAudio = {},
                        onToggleSubtitle = {},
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
                }
            }
        }
        settle()
        ui.focusBarRequested = true
        settle()
        advanceFrames()
        // 焦点请求被清掉，没有送进标签行。
        assertTrue(!ui.focusBarRequested)
        assertTrue(!ui.panelOpen)
        // 控制层本身照常显示（标签行可见）。
        compose.onNodeWithText("原画").assertExists()
    }

    /**
     * 观感留证：设 `DV_EVIDENCE_DIR` 才落盘，常规测试跑静默跳过
     * （与 DetailSkeletonUiTest 同一约定）。切集准备阶段顶栏摆新集名的
     * 整屏截图（点播放直进播放界面、加载在界面内的形态）。
     */
    @Test
    fun `dump preparing png for evidence when env set`() {
        val dir = System.getenv("DV_EVIDENCE_DIR") ?: return
        var root: android.view.View? = null
        compose.setContent {
            val v = androidx.compose.ui.platform.LocalView.current
            androidx.compose.runtime.LaunchedEffect(v) { root = v }
            val repo = FakeDvRepo(context)
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvPlaybackScreen(
                        ui = TvPlaybackUi(),
                        title = "泪雨王国（第1季 第2集 决斗：复仇）",
                        sourceId = "",
                        state = TvPlaybackState(),
                        error = null,
                        onRetry = {},
                        onSeek = {},
                        onTogglePause = {},
                        onCycleAudio = {},
                        onToggleSubtitle = {},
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
                }
            }
        }
        settle()
        advanceFrames()
        val view = root ?: error("root view not captured")
        val image = android.graphics.Bitmap.createBitmap(
            view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888,
        )
        view.draw(android.graphics.Canvas(image))
        java.io.File(dir, "02-tv-preparing-switch-title.png").outputStream().use {
            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}