package com.dvplayer.ui.tv

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.HomeFeed
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.SearchPrefs
import com.dvplayer.data.TvKeyboardPrefs
import com.dvplayer.data.TvSourcePrefs
import com.dvplayer.data.discover.DiscoverStore
import com.dvplayer.design.DvTheme
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 直播页签的导航与空态覆盖：抽屉六页签（直播插首页之后）、直播路由到
 * 空态、BACK 两级语义（弹层先收、再回首页）。「添加订阅」开表单的链路
 * 在这里只验到表单上屏与 BACK 收合；表单内部交互见
 * [TvLiveFormDialogUiTest]，有订阅时的频道列表 / 订阅管理见
 * [TvLiveListUiTest]。
 *
 * 与 [TvRootUiTest] 同款底座：FakeDvRepo + 断网夹具 + 空的直播数据替身
 * （无订阅 → 空态）；抽屉补间动画用 [advanceFrames] 走完再断言。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvLiveUiTest : TvScreenTestBase() {

    @Before
    fun setUp() {
        clearTvTestState(context)
        blockNetworkFast()
    }

    private fun renderRoot() {
        val repo = FakeDvRepo(context)
        val sourcePrefs = TvSourcePrefs(context)
        repo.makeReady()
        val feed = HomeFeed(repo) { sourcePrefs.activeSourceId.ifBlank { null } }
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvRoot(
                        feed,
                        sourcePrefs,
                        DiscoverPrefs(context),
                        DiscoverStore(context, repo),
                        AppearancePrefs(context),
                        PlaybackPrefs(context),
                        SearchPrefs(context),
                        TvKeyboardPrefs(context),
                        onOpenDetail = {},
                        onPlayItem = {},
                        liveStore = FakeTvLiveStore(),
                    )
                }
            }
        }
        settle()
    }

    /** 菜单键开抽屉后点「直播」页签，进入动画走完。 */
    private fun openLiveTab() {
        TvKeyHook.onMenuKey!!.invoke()
        advanceFrames()
        compose.onNodeWithText("直播").performClick()
        advanceFrames()
    }

    @Test
    fun `drawer lists six tabs with live after home`() {
        renderRoot()
        TvKeyHook.onMenuKey!!.invoke()
        advanceFrames()
        // 六页签齐（直播插首页之后），源管理入口仍在。
        compose.onNodeWithText("首页").assertExists()
        compose.onNodeWithText("直播").assertExists()
        compose.onNodeWithText("观看").assertExists()
        compose.onNodeWithText("发现").assertExists()
        compose.onNodeWithText("搜索").assertExists()
        compose.onNodeWithText("设置").assertExists()
        compose.onNodeWithText("源管理").assertExists()
    }

    @Test
    fun `live tab routes to the empty state`() {
        renderRoot()
        openLiveTab()
        // 空态骨架：提示 + 引导按钮都在，首页退场。
        compose.onNodeWithText("还没有直播订阅").assertExists()
        compose.onNode(hasText("添加订阅") and hasClickAction()).assertExists()
        compose.onNodeWithText("先添加一个媒体源，首页才会展示内容。").assertDoesNotExist()
    }

    @Test
    fun `back from live tab returns home`() {
        renderRoot()
        openLiveTab()
        compose.onNodeWithText("还没有直播订阅").assertExists()
        // 第二级 BACK：非首页回首页（直播页签同样吃这条语义）。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        advanceFrames()
        compose.onNodeWithText("先添加一个媒体源，首页才会展示内容。").assertExists()
        compose.onNodeWithText("还没有直播订阅").assertDoesNotExist()
    }

    @Test
    fun `add subscription opens the form and back closes it first`() {
        renderRoot()
        openLiveTab()
        compose.onNode(hasText("添加订阅") and hasClickAction()).performClick()
        settle()
        // 表单上屏：第一个字段行在（弹层标题与按钮重名，用字段标签断言）。
        compose.onNodeWithText("配置链接 · 必填").assertExists()
        // BACK 先收表单，留在直播页。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        compose.onNodeWithText("配置链接 · 必填").assertDoesNotExist()
        compose.onNodeWithText("还没有直播订阅").assertExists()
        // 再 BACK 回首页。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        advanceFrames()
        compose.onNodeWithText("先添加一个媒体源，首页才会展示内容。").assertExists()
        compose.onNodeWithText("还没有直播订阅").assertDoesNotExist()
    }
}