package com.dvplayer.ui.tv

import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.dvplayer.core.MediaItem
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.Page
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.HomeFeed
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.SearchPrefs
import com.dvplayer.data.TvKeyboardPrefs
import com.dvplayer.data.TvSourcePrefs
import com.dvplayer.data.discover.DiscoverStore
import com.dvplayer.design.DvTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * TV 根骨架的交互覆盖：tab 路由（抽屉项 / 源胶囊 / 设置键 / 无源引导）、
 * 抽屉开合（菜单键 / 蒙层 / BACK）、BACK 两级语义、TvApp 整包冒烟。
 *
 * 菜单键 / 设置键经 [TvKeyHook] 直调——与 Activity window.callback 包装层
 * 是同一条回调契约；抽屉补间动画（180ms 进 / 140ms 出）用 [advanceFrames]
 * 走完再断言，避免动画中间态误判。设置页的组合会触发更新检查（网络），
 * 整类走 [blockNetworkFast] 快速断网。
 *
 * 焦点相关点（抽屉首项落焦、设置键 focusTick 送焦进媒体源区块）不在
 * Robolectric 断言范围（触摸模式 focusRequester 静默失败），需真盒验证。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvRootUiTest : TvScreenTestBase() {

    @Before
    fun setUp() {
        clearTvTestState(context)
        blockNetworkFast()
    }

    @org.junit.After
    fun tearDown() {
        // 与 TvSettingsUiTest 同款收尾：设置页组合即发更新检查（IO 线程），先
        // 等它收敛再还原代理——漏到 unblock 之后会发真实请求，结果进
        // UpdateChecker 的 TTL 缓存，污染同沙箱后续用例。
        compose.waitForIdle()
        Thread.sleep(200)
        unblockNetwork()
    }

    private fun renderRoot(
        seed: (FakeDvRepo, TvSourcePrefs) -> Unit = { repo, _ -> repo.makeReady() },
        onOpenDetail: (String) -> Unit = {},
        onPlayItem: (String) -> Unit = {},
    ) {
        val repo = FakeDvRepo(context)
        val sourcePrefs = TvSourcePrefs(context)
        seed(repo, sourcePrefs)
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
                        onOpenDetail,
                        onPlayItem,
                    )
                }
            }
        }
        settle()
    }

    /** 菜单键弹抽屉：TvKeyHook 直调 + 进入动画走完。 */
    private fun openDrawer() {
        TvKeyHook.onMenuKey!!.invoke()
        advanceFrames()
    }

    @Test
    fun `menu key opens the nav drawer`() {
        renderRoot()
        // 首页基线：无源引导在。
        compose.onNodeWithText("先添加一个媒体源，首页才会展示内容。").assertExists()
        openDrawer()
        compose.onNodeWithText("DVPlayer").assertExists()
        compose.onNodeWithText("首页").assertExists()
        compose.onNodeWithText("设置").assertExists()
        compose.onNodeWithText("源管理").assertExists()
        compose.onNodeWithText("菜单键开合抽屉").assertExists()
        // 再按一次菜单键收起。
        TvKeyHook.onMenuKey!!.invoke()
        advanceFrames()
        compose.onNodeWithText("DVPlayer").assertDoesNotExist()
    }

    @Test
    fun `drawer item routes to the tab and closes the drawer`() {
        renderRoot()
        openDrawer()
        compose.onNodeWithText("观看").performClick()
        advanceFrames()
        // 抽屉收起、观看页上屏、首页退场。
        compose.onNodeWithText("DVPlayer").assertDoesNotExist()
        compose.onNodeWithText("没有继续观看的内容").assertExists()
        compose.onNodeWithText("先添加一个媒体源，首页才会展示内容。").assertDoesNotExist()
    }

    @Test
    fun `drawer scrim click closes the drawer`() {
        renderRoot()
        openDrawer()
        // 抽屉列只占左侧 208dp：右半屏的点落在蒙层上。
        compose.onRoot().performTouchInput {
            click(Offset(width * 0.8f, height * 0.5f))
        }
        advanceFrames()
        compose.onNodeWithText("DVPlayer").assertDoesNotExist()
        // 仍在首页。
        compose.onNodeWithText("先添加一个媒体源，首页才会展示内容。").assertExists()
    }

    @Test
    fun `back closes the drawer first without changing the tab`() {
        renderRoot()
        openDrawer()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        advanceFrames()
        // BACK 先收抽屉：抽屉没了、tab 没动。
        compose.onNodeWithText("DVPlayer").assertDoesNotExist()
        compose.onNodeWithText("先添加一个媒体源，首页才会展示内容。").assertExists()
    }

    @Test
    fun `back from a non-home tab returns home`() {
        renderRoot()
        openDrawer()
        compose.onNodeWithText("观看").performClick()
        advanceFrames()
        compose.onNodeWithText("没有继续观看的内容").assertExists()
        // 第二级 BACK：非首页回首页。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        advanceFrames()
        compose.onNodeWithText("先添加一个媒体源，首页才会展示内容。").assertExists()
        compose.onNodeWithText("没有继续观看的内容").assertDoesNotExist()
    }

    @Test
    fun `home back double press exits with hint on first press`() {
        renderRoot()
        // 首页第一下 BACK：只弹暗色应用内提示「再按一次退出」，不退出。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        compose.onNodeWithText(TvBackExitGate.HINT_TEXT).assertExists()
        assertFalse(compose.activity.isFinishing)
        // 提示时长对齐双击窗口：窗口期满自动消失。
        compose.mainClock.advanceTimeBy(TvBackExitGate.WINDOW_MS)
        settle()
        compose.onNodeWithText(TvBackExitGate.HINT_TEXT).assertDoesNotExist()
        // 窗口内第二下 BACK（真实间隔仍小于 2s 门窗口）：退出应用。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue(compose.activity.isFinishing)
    }

    @Test
    fun `closing drawer then backing starts fresh exit confirmation`() {
        renderRoot()
        openDrawer()
        // 第一下 BACK 收抽屉（逐层语义，不算退出双击）。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        advanceFrames()
        compose.onNodeWithText("DVPlayer").assertDoesNotExist()
        assertFalse(compose.activity.isFinishing)
        // 再按：退出双击的第一下 → 暗色提示（不是直接退出）。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        compose.onNodeWithText(TvBackExitGate.HINT_TEXT).assertExists()
        assertFalse(compose.activity.isFinishing)
        // 第三下：退出。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue(compose.activity.isFinishing)
    }

    @Test
    fun `exit confirmation resets after drawer round trip following hint`() {
        renderRoot()
        // 第一下 BACK：暗色提示。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        compose.onNodeWithText(TvBackExitGate.HINT_TEXT).assertExists()
        // 提示后开抽屉再收抽屉（状态变化 = 用户另有意图，门重置）。
        openDrawer()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        advanceFrames()
        compose.onNodeWithText("DVPlayer").assertDoesNotExist()
        // 再按：应是新的第一下（提示），不是直接退出。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        compose.onNodeWithText(TvBackExitGate.HINT_TEXT).assertExists()
        assertFalse(compose.activity.isFinishing)
    }

    @Test
    fun `settings key opens the settings page`() {
        renderRoot()
        TvKeyHook.onSettingsKey!!.invoke()
        settle()
        compose.onNodeWithText("媒体源").assertExists()
        // 首页退场。
        compose.onNodeWithText("先添加一个媒体源，首页才会展示内容。").assertDoesNotExist()
    }

    @Test
    fun `source chip shows all sources and jumps to settings`() {
        renderRoot()
        // 无源 / 未选源：胶囊标「全部源」。
        compose.onNodeWithText("全部源").assertExists()
        compose.onNode(hasText("全部源") and hasClickAction()).performClick()
        settle()
        // 设置页也有「全部源 / 还没有源」字样，进页断言用设置页独有的区块标题。
        compose.onNodeWithText("媒体源").assertExists()
    }

    @Test
    fun `source chip shows the active source name`() {
        renderRoot(seed = { repo, prefs ->
            repo.seedSource("s1", "源一")
            prefs.setActive("s1")
        })
        compose.onNodeWithText("源一").assertExists()
        compose.onNodeWithText("全部源").assertDoesNotExist()
    }

    @Test
    fun `no source guide button jumps to settings`() {
        // 引导的条件是 ready 且无源：空配置 connect 提前返回置 ready。
        renderRoot(seed = { repo, _ -> repo.makeReady() })
        compose.onNodeWithText("还没有源").assertExists()
        compose.onNodeWithText("先添加一个媒体源，首页才会展示内容。").assertExists()
        compose.onNode(hasText("添加源") and hasClickAction()).performClick()
        settle()
        compose.onNodeWithText("媒体源").assertExists()
    }

    @Test
    fun `drawer manage sources jumps to settings`() {
        renderRoot()
        openDrawer()
        compose.onNodeWithText("源管理").performClick()
        advanceFrames()
        compose.onNodeWithText("媒体源").assertExists()
        compose.onNodeWithText("DVPlayer").assertDoesNotExist()
    }

    @Test
    fun `cover card opens the library grid and back returns home without refetch`() {
        // 首页封面卡 OK → 宫格页覆盖层（「重新扫描」是宫格页特有文案；首页
        // 仍在组合中，断言须用它）；BACK 关覆盖层回首页。首页数据在覆盖层
        // 开合间不重拉（catalog LaunchedEffect 键未变）——613「返回不重拉」
        // 语义迁移到根路由层。
        val homeCalls = java.util.concurrent.atomic.AtomicInteger(0)
        renderRoot(seed = { repo, _ ->
            repo.seedSource("s1", "源一")
            repo.makeReady()
            repo.catalog.gateway = { payload ->
                when {
                    payload.contains("\"op\":\"home\"") -> {
                        homeCalls.incrementAndGet()
                        """{"ok":true,"data":{"shortcuts":[],"libraries":[{"id":7,"name":"琅琊榜馆","count":42,"mode":"tv"}]}}"""
                    }
                    payload.contains("\"op\":\"status\"") ->
                        """{"ok":true,"data":{"running":false,"message":"","files":0,"dirs":0,"scraped":0}}"""
                    payload.contains("\"op\":\"list\"") ->
                        """{"ok":true,"data":{"items":[],"more":false}}"""
                    else -> """{"ok":true,"data":{}}"""
                }
            }
        })
        awaitUi { hasNode("琅琊榜馆") }
        assertEquals("首页首拉一次 home", 1, homeCalls.get())
        compose.onNode(hasText("琅琊榜馆") and hasClickAction()).performClick()
        settle()
        awaitUi { hasNode("重新扫描") }
        awaitUi { homeCalls.get() >= 2 }
        // BACK：覆盖层关、宫格页退场，首页回屏。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        awaitUi { !hasNode("重新扫描") }
        compose.onNodeWithText("媒体库").assertExists()
        compose.onNodeWithText("管理").assertExists()
        // 回首页不得重拉（首页 catalog 键未变；宫格页的取数不回填首页）。
        compose.waitForIdle()
        Thread.sleep(150)
        compose.waitForIdle()
        assertEquals("BACK 回首页不得重拉 home", 2, homeCalls.get())
    }

    @Test
    fun `hub library card opens the hub library page and back returns home`() {
        // 飞牛源场景：hub 管线有库（libraryOf 回飞牛 /mediadb/list 形状）、
        // catalog 管线空——首页媒体库行显示服务器库卡（空态不得出现）；卡 OK
        // 开内容页覆盖层（「刷新」是内容页头部特有控件；首页仍在组合中）；
        // BACK 关覆盖层回首页。
        renderRoot(seed = { repo, _ ->
            repo.seedSource("s1", "飞牛")
            repo.makeReady()
            repo.markConnected("s1")
            repo.libraryResult = listOf(
                MediaLibrary(id = "fnos-guid-1", title = "飞牛电影库", sourceId = "s1"),
            )
            repo.catalog.gateway = { payload ->
                if (payload.contains("\"op\":\"home\"")) {
                    """{"ok":true,"data":{"shortcuts":[],"libraries":[]}}"""
                } else {
                    """{"ok":true,"data":{}}"""
                }
            }
            repo.itemsResult = Page(
                items = listOf(
                    MediaItem(id = "m1", title = "沙丘", kind = "movie", sourceId = "s1"),
                ),
                total = 1,
                page = 1,
                pageSize = 60,
            )
        })
        awaitUi { hasNode("飞牛电影库") }
        // 接口真返回了库：空态引导不得出现。
        compose.onNodeWithText("还没有媒体库。").assertDoesNotExist()
        compose.onNode(hasText("飞牛电影库") and hasClickAction()).performClick()
        settle()
        // 内容页：头部条目数 + 条目卡上屏。
        awaitUi { hasNode("1 个条目") }
        awaitUi { hasNode("刷新") }
        // BACK：覆盖层关、内容页退场，首页媒体库行回屏。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        awaitUi { !hasNode("刷新") }
        compose.onNodeWithText("飞牛电影库").assertExists()
        compose.onNodeWithText("媒体库").assertExists()
    }

    /** awaitUi 的轮询条件用：文案节点在屏（组合还在跑时 fetch 可能抛，吞掉）。 */
    private fun hasNode(text: String): Boolean = runCatching {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }.getOrDefault(false)

    @Test
    fun `tv app smoke converges to the no-source guide`() {
        // 整包入口：自建真仓库（空配置），connect 与 feed 首拉都在后台线程，
        // 收敛到引导上屏为止；全程不应炸（hub 的 JNI 失败被兜底吞掉）。
        compose.setContent {
            TvApp(onOpenDetail = {}, onPlayItem = {})
        }
        awaitUi {
            compose.onAllNodes(hasText("还没有源")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("全部源").assertExists()
        // 抽屉 hook 由 TvRoot 挂接：TvApp 链路下菜单键同样能弹抽屉。
        TvKeyHook.onMenuKey!!.invoke()
        advanceFrames()
        compose.onNodeWithText("DVPlayer").assertExists()
    }
}
