package com.dvplayer.ui.tv

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.HttpHeader
import com.dvplayer.core.IptvChannel
import com.dvplayer.core.IptvChannels
import com.dvplayer.core.IptvGroup
import com.dvplayer.core.IptvList
import com.dvplayer.core.IptvPlayPlan
import com.dvplayer.core.IptvProgramme
import com.dvplayer.core.IptvSubscription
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 直播频道列表与订阅管理的种子数据覆盖：频道行渲染（含 EPG 预览行与延迟
 * 值）、分组 chips 过滤、仅收藏、搜索收窄、行 MENU 键收藏、行 OK 起播
 * （解析计划 → onPlayLive 回调 / 失败落错误条）、订阅管理弹层
 * （开合 / 启用 / 刷新 / 删除确认 / 默认节目单）、进页 refreshDue 补刷与
 * 表单保存后的列表重载。
 *
 * 数据全走 [FakeTvLiveStore]（种子订阅 + 种子频道，不碰 JNI 与网络）；
 * 底座与 [TvLiveUiTest] 同款：TvRoot + FakeDvRepo + 断网夹具。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvLiveListUiTest : TvScreenTestBase() {

    private lateinit var store: FakeTvLiveStore

    /** 频道行 OK 起播经 onPlayLive 交出的参数（url / title / headersJson / proxy）。 */
    private data class LivePlayCall(
        val url: String,
        val title: String,
        val headersJson: String,
        val proxy: String,
    )

    private val playedLive = mutableListOf<LivePlayCall>()

    // ------------------------------------------------------------ 种子数据

    private fun subscription(
        id: String,
        name: String,
        active: Boolean,
        favoriteCount: Int = 0,
    ) = IptvSubscription(
        id = id,
        name = name,
        url = "http://seed/$id/live.m3u",
        urlMasked = "http://seed/$id/live.m3u",
        active = active,
        channelCount = 4,
        groupCount = 2,
        favoriteCount = favoriteCount,
        autoRefresh = true,
        refreshMinutes = 1440,
        lastRefreshMs = 1_700_000_000_000L,
        lastStatus = "ready",
    )

    private fun seedChannels(): IptvChannels = IptvChannels(
        groups = listOf(IptvGroup("央视", 2), IptvGroup("卫视", 2)),
        channels = listOf(
            IptvChannel(id = "c1", name = "CCTV-1 综合", groups = listOf("央视"), number = "1"),
            IptvChannel(id = "c2", name = "CCTV-2 财经", groups = listOf("央视"), number = "2"),
            IptvChannel(id = "c3", name = "湖南卫视", groups = listOf("卫视"), number = "3", favorite = true),
            IptvChannel(id = "c4", name = "东方卫视", groups = listOf("卫视"), number = "4"),
        ),
        total = 4,
    )

    private fun buildStore(
        dueOnEntry: List<IptvSubscription> = emptyList(),
        playPlans: Map<String, IptvPlayPlan> = mapOf(
            // 只给 c1 备起播计划：其余频道点起播走失败路径（解析不出计划）。
            "c1" to IptvPlayPlan(
                url = "http://seed/c1/live.ts",
                headers = listOf(HttpHeader("User-Agent", "DvPlayerTV")),
                proxy = "127.0.0.1:7890",
                title = "CCTV-1 综合",
            ),
        ),
    ): FakeTvLiveStore {
        val now = System.currentTimeMillis()
        val epg = mapOf(
            "c1" to listOf(
                IptvProgramme(
                    title = "新闻联播",
                    startMs = now - 1_800_000L,
                    endMs = now + 1_800_000L,
                ),
            ),
        )
        return FakeTvLiveStore(
            initial = IptvList(
                activeId = "sub-1",
                subscriptions = listOf(subscription("sub-1", "测试订阅", active = true)),
            ),
            seedChannels = mutableMapOf("sub-1" to seedChannels()),
            epgProgrammes = epg,
            probeLatency = mapOf("c1" to 120L, "c3" to 650L),
            dueOnEntry = dueOnEntry,
            playPlans = playPlans,
        )
    }

    @Before
    fun setUp() {
        clearTvTestState(context)
        blockNetworkFast()
        playedLive.clear()
        store = buildStore()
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
                        liveStore = store,
                        onPlayLive = { url, title, headersJson, proxy ->
                            playedLive += LivePlayCall(url, title, headersJson, proxy)
                        },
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

    /** 等频道行上屏（进页装载是异步的）。 */
    private fun awaitChannelRows() {
        awaitUi { compose.onAllNodes(hasText("CCTV-1 综合")).fetchSemanticsNodes().isNotEmpty() }
    }

    /** 等初始焦点落定（首行焦点重试与菜单键动作注册都是异步的）。 */
    private fun settleInitialFocus() {
        compose.mainClock.advanceTimeBy(1_600)
        settle()
    }

    /**
     * 逐键点击：键盘在弹层窗口、层级里排在页面之后——频道行整体可点后
     * 行内同号文本（频道号 / 徽标）也是可点节点，取最后一个才是键盘键。
     */
    private fun typeKeys(vararg keys: String) {
        keys.forEach { key ->
            compose.onAllNodes(hasText(key) and hasClickAction()).onLast().performClick()
            settle()
        }
    }

    // ------------------------------------------------------------ 列表渲染

    @Test
    fun `seed subscription renders channel rows with epg and latency`() {
        renderRoot()
        openLiveTab()
        awaitChannelRows()
        // 四个频道行齐；分组 chips（可点节点）与摘要在。行整体可点后行
        // 节点也带分组标签文本，chips 在层级里排前面，按首个可点节点取。
        compose.onNodeWithText("CCTV-2 财经").assertExists()
        compose.onNodeWithText("湖南卫视").assertExists()
        compose.onNodeWithText("东方卫视").assertExists()
        compose.onNode(hasText("全部") and hasClickAction()).assertExists()
        compose.onAllNodes(hasText("央视") and hasClickAction())[0].assertExists()
        compose.onAllNodes(hasText("卫视") and hasClickAction())[0].assertExists()
        compose.onNode(hasText("当前 4 个频道")).assertExists()
        // EPG 预览行（带起止钟点，子串匹配）+ 延迟值。
        compose.onNode(hasText("正在播：新闻联播", substring = true)).assertExists()
        compose.onNode(hasText("120 ms")).assertExists()
        compose.onNode(hasText("650 ms")).assertExists()
    }

    @Test
    fun `group chip filters the channel list`() {
        renderRoot()
        openLiveTab()
        awaitChannelRows()
        // 分组 chip 可点：行整体可点后行节点也匹配分组文本，chips 在层级
        // 里排前面，首个可点节点即 chip。
        compose.onAllNodes(hasText("央视") and hasClickAction())[0].performClick()
        awaitUi { store.channelsCalls.any { it.group == "央视" } }
        // 卫视频道被过滤掉。
        compose.onNodeWithText("湖南卫视").assertDoesNotExist()
        compose.onNodeWithText("东方卫视").assertDoesNotExist()
        compose.onNodeWithText("CCTV-1 综合").assertExists()
        // 切回全部。
        compose.onNode(hasText("全部") and hasClickAction()).performClick()
        awaitUi { compose.onAllNodes(hasText("湖南卫视")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `favorites only pill filters the list`() {
        renderRoot()
        openLiveTab()
        awaitChannelRows()
        compose.onNodeWithText("仅收藏").performClick()
        awaitUi { store.channelsCalls.any { it.favoritesOnly } }
        // 只剩收藏的湖南卫视。
        compose.onNodeWithText("湖南卫视").assertExists()
        compose.onNodeWithText("CCTV-1 综合").assertDoesNotExist()
        compose.onNode(hasText("当前 1 个频道")).assertExists()
    }

    @Test
    fun `search dialog narrows the list via query`() {
        renderRoot()
        openLiveTab()
        awaitChannelRows()
        compose.onNodeWithText("搜索").performClick()
        settle()
        // 输入弹层：标题 + 键盘回显区。
        compose.onNodeWithText("搜索频道").assertExists()
        typeKeys("1")
        compose.onNodeWithText("完成").performClick()
        settle()
        // 搜索词防抖窗口走虚拟时钟：推进过 280ms 再等装载落定。
        compose.mainClock.advanceTimeBy(400)
        settle()
        awaitUi { store.channelsCalls.any { it.query == "1" } }
        // 名称含「1」的只剩 CCTV-1；摘要带搜索词标注（子串匹配）。
        compose.onNodeWithText("CCTV-1 综合").assertExists()
        compose.onNodeWithText("CCTV-2 财经").assertDoesNotExist()
        compose.onNode(hasText("当前 1 个频道", substring = true)).assertExists()
        compose.onNode(hasText("搜索「1」", substring = true)).assertExists()
    }

    @Test
    fun `menu key on focused row favorites the channel`() {
        renderRoot()
        openLiveTab()
        awaitChannelRows()
        settleInitialFocus()
        // 菜单键经 TvRoot 的动态路由落到聚焦行（首行 CCTV-1，未收藏）。
        TvKeyHook.onMenuKey!!.invoke()
        awaitUi { store.favoriteCalls.isNotEmpty() }
        org.junit.Assert.assertEquals(listOf(Triple("sub-1", "c1", true)), store.favoriteCalls)
        // 收藏后频道重取：列表重载（listCalls 增加）。
        awaitUi { store.listCalls >= 2 }
    }

    @Test
    fun `menu key with dialog open toggles drawer instead of favoriting`() {
        renderRoot()
        openLiveTab()
        awaitChannelRows()
        settleInitialFocus()
        // 订阅管理弹层开着：菜单键不做行内收藏，回开合抽屉的既有语义。
        compose.onNodeWithText("订阅").performClick()
        settle()
        TvKeyHook.onMenuKey!!.invoke()
        settle()
        compose.onNodeWithText("源管理").assertExists()
        assert(store.favoriteCalls.isEmpty()) { "弹层开着时不应触发行收藏" }
        // 再按一次收起抽屉，复位。
        TvKeyHook.onMenuKey!!.invoke()
        settle()
    }

    // ------------------------------------------------------------ 行 OK 起播

    @Test
    fun `channel row ok hands the play plan to the live callback`() {
        renderRoot()
        openLiveTab()
        awaitChannelRows()
        // 点 CCTV-1 行（种子备了它的起播计划）。
        compose.onNode(hasText("CCTV-1 综合") and hasClickAction()).performClick()
        awaitUi { playedLive.isNotEmpty() }
        assertEquals(listOf("sub-1" to "c1"), store.playCalls)
        val call = playedLive.single()
        assertEquals("http://seed/c1/live.ts", call.url)
        assertEquals("CCTV-1 综合", call.title)
        assertEquals("127.0.0.1:7890", call.proxy)
        // 请求头序列化成手机同款 extras 形状。
        val array = org.json.JSONArray(call.headersJson)
        assertEquals(1, array.length())
        assertEquals("User-Agent", array.getJSONObject(0).optString("name"))
        assertEquals("DvPlayerTV", array.getJSONObject(0).optString("value"))
    }

    @Test
    fun `channel row play failure surfaces the error banner`() {
        renderRoot()
        openLiveTab()
        awaitChannelRows()
        // CCTV-2 没有备起播计划：解析失败落页顶错误条，不起播。
        compose.onNode(hasText("CCTV-2 财经") and hasClickAction()).performClick()
        awaitUi { compose.onAllNodes(hasText("播放失败", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        assert(playedLive.isEmpty()) { "解析失败不应交出起播参数" }
    }

    // ------------------------------------------------------------ 订阅管理

    @Test
    fun `manager dialog opens, lists subscriptions and closes with back`() {
        renderRoot()
        openLiveTab()
        awaitChannelRows()
        compose.onNodeWithText("订阅").performClick()
        settle()
        compose.onNodeWithText("订阅管理").assertExists()
        compose.onNodeWithText(" · 使用中").assertExists()
        compose.onNodeWithText("默认节目单").assertExists()
        // BACK 先收管理弹层，留在直播页。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        compose.onNodeWithText("订阅管理").assertDoesNotExist()
        compose.onNodeWithText("CCTV-1 综合").assertExists()
    }

    @Test
    fun `delete asks confirm and removes the subscription`() {
        renderRoot()
        openLiveTab()
        awaitChannelRows()
        compose.onNodeWithText("订阅").performClick()
        settle()
        compose.onNodeWithText("删除").performClick()
        settle()
        // 确认弹层：标题 + 消息（子串匹配）；确认按钮与卡片的「删除」
        // 重名，弹层组合在后取最后一个。
        compose.onNodeWithText("删除订阅").assertExists()
        compose.onNode(hasText("将被移除", substring = true)).assertExists()
        compose.onAllNodesWithText("删除").onLast().performClick()
        awaitUi { store.removed == listOf("sub-1") }
        // 关掉管理弹层：直播页回空态。
        compose.onNodeWithText("关闭").performClick()
        settle()
        compose.onNodeWithText("还没有直播订阅").assertExists()
    }

    @Test
    fun `refresh card records the call`() {
        renderRoot()
        openLiveTab()
        awaitChannelRows()
        compose.onNodeWithText("订阅").performClick()
        settle()
        compose.onNodeWithText("刷新").performClick()
        awaitUi { store.refreshed == listOf("sub-1") }
    }

    @Test
    fun `global epg row writes through the input dialog`() {
        renderRoot()
        openLiveTab()
        awaitChannelRows()
        compose.onNodeWithText("订阅").performClick()
        settle()
        compose.onNodeWithText("默认节目单").performClick()
        settle()
        compose.onNodeWithText("设置默认节目单").assertExists()
        typeKeys("a")
        compose.onNodeWithText("完成").performClick()
        settle()
        awaitUi { store.globalEpgWrites == listOf("a") }
    }

    // ------------------------------------------------------------ 接线点

    @Test
    fun `entry refresh due reloads the list once more`() {
        store = buildStore(
            dueOnEntry = listOf(subscription("sub-1", "测试订阅", active = true)),
        )
        renderRoot()
        openLiveTab()
        awaitChannelRows()
        // 进页：list 装载 + refreshDue 补刷（有到期 → channels 清空再重载）。
        awaitUi { store.refreshDueCalls == 1 && store.listCalls >= 2 }
    }

    @Test
    fun `add form save persists through the store and reloads`() {
        renderRoot()
        openLiveTab()
        awaitChannelRows()
        compose.onNodeWithText("添加订阅").performClick()
        settle()
        // 键盘输一个合法链接：字母 → 符号层（: /）→ 回字母层 → 尾段。
        compose.onNodeWithText("https://example.com/live.m3u").performClick()
        settle()
        typeKeys("h", "t", "t", "p")
        compose.onNodeWithText("符号").performClick()
        settle()
        typeKeys(":", "/", "/")
        compose.onNodeWithText("字母").performClick()
        settle()
        typeKeys("a")
        compose.onNodeWithText("完成").performClick()
        settle()
        compose.onNodeWithText("仅保存").performClick()
        awaitUi { store.current.subscriptions.any { it.url == "http://a" } }
        // 保存链路走完：列表重载（reload 再拉一次 list）。
        awaitUi { store.listCalls >= 2 }
    }
}