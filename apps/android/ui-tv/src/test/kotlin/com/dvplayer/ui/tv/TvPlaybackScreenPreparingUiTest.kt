package com.dvplayer.ui.tv

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import com.dvplayer.design.DvTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 播放屏准备阶段（[TvPlaybackScreen] 的 `preparing = true`）的显示路径回归：
 * 点播放直接进播放界面，媒体库取数期间界面就是播放屏本身——视频区空
 * （窗口黑底），中间浮「正在加载…」加载提示（小转圈 + 文字、无胶囊背景，
 * 与手机端同口径）；切集时顶栏立即摆现拼的新集标题
 * （episodeSwitchTopBarTitle 的产出，纯逻辑钉在 TvPlaybackActivityTest），
 * 不等新会话起播；首次打开没有标题就不摆顶栏，也不摆源徽标（源未知）。
 *
 * 标题怎么拼（季 / 集号的降级、占位过滤）是纯逻辑，钉在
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

    /**
     * 起播加载形态断言：「正在加载…」提示存在（小转圈 + 文字），且没有胶囊
     * 组件——起播期只浮文字提示，不摆深色玻璃胶囊背景。
     */
    private fun assertStartupLoadingHint() {
        compose.onNodeWithText("正在加载…").assertExists()
        compose.onNodeWithTag("tvStartupLoadingHint").assertExists()
        assertEquals(
            "起播期只应摆文字提示，不应有胶囊组件",
            0,
            compose.onAllNodesWithTag("tvBufferingPill").fetchSemanticsNodes().size,
        )
    }

    @Test
    fun `切集准备阶段顶栏立即显示新集标题`() {
        // 切到第 2 集时准备阶段拿到的标题（episodeSwitchTopBarTitle 的产出，
        // 桌面端格式「剧名  SxxExx」）。
        render(title = "泪雨王国  S01E02")
        compose.onNodeWithText("泪雨王国  S01E02").assertExists()
        // 准备阶段照旧浮「正在加载…」加载提示（无胶囊背景）。
        assertStartupLoadingHint()
    }

    @Test
    fun `无标题准备阶段只摆加载提示不摆顶栏`() {
        // 首次打开 / 拼不出：没有标题可摆，界面只有加载提示，没有顶栏。
        render(title = "")
        assertStartupLoadingHint()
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
    fun `会话建立后加载提示文案连续不变`() {
        // 准备态 → 会话建立（preparing = false、占位状态未起播）：加载提示
        // 仍是同一文案「正在加载…」（无胶囊背景），跨阶段连续、无文案切换。
        render(title = "", preparing = false)
        assertStartupLoadingHint()
    }

    @Test
    fun `起播后加载提示收掉`() {
        // 内核报 started 后 loadingNow 收，加载提示淡出（播放中缓冲另显
        // 同形态「正在缓冲…」提示，钉在 TvPlaybackScreenUiTest）。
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
                        title = "泪雨王国  S01E02",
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