package com.dvplayer.ui.tv

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.Page
import com.dvplayer.core.PlayRecord
import com.dvplayer.data.HomeCard
import com.dvplayer.data.HomeFeed
import com.dvplayer.data.HomeRow
import com.dvplayer.data.PlaybackEvents
import com.dvplayer.data.TvSourcePrefs
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.concurrent.thread

/**
 * 首页的无源引导 / Hero 渲染与回调 / 续播回退帧 / 卡片行路由 / 加载态与错误态
 * （全源失败）覆盖。
 *
 * 取数走 [FakeDvRepo]：feed 是真实的 [HomeFeed]（行 / hero 只能经 load()
 * 写入），候选 / 库 / 记录都由 fake 喂；hero 详情补全走 fake 的 detail 口
 * （默认抛错，管线按失败跳过）。加载管线跑在 IO / 后台线程，落点时机用
 * [awaitUi] 收敛。
 *
 * 轮播换帧（6s）与初始焦点重试循环在测试时钟下挂起，不影响断言；
 * 焦点落点（播放钮初始焦点）不在 Robolectric 断言范围，需真盒验证。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvHomeUiTest : TvScreenTestBase() {

    @Before
    fun setUp() {
        clearTvTestState(context)
        blockNetworkFast()
    }

    private fun mediaItem(
        id: String,
        title: String,
        sourceId: String = "s1",
        poster: String? = "/p/$id.jpg",
    ) = MediaItem(id = id, title = title, kind = "movie", sourceId = sourceId, posterPath = poster)

    private fun playRecord(
        itemId: String,
        title: String,
        sourceId: String = "s1",
        position: Long = 300,
        duration: Long = 1200,
        lastPlayed: Long? = null,
    ) = PlayRecord(
        itemId = itemId,
        title = title,
        sourceId = sourceId,
        positionSeconds = position,
        durationSeconds = duration,
        lastPlayed = lastPlayed,
    )

    private fun library(sourceId: String = "s1") =
        MediaLibrary(id = "lib-$sourceId", title = "库", sourceId = sourceId)

    private fun render(
        repo: FakeDvRepo,
        feed: HomeFeed,
        onOpenDetail: (String) -> Unit = {},
        onPlayItem: (String) -> Unit = {},
        onAddSource: () -> Unit = {},
        sourceLabel: String = "全部源",
        onOpenLibrary: (Long, String) -> Unit = { _, _ -> },
        activeSourceId: String? = null,
        onOpenHubLibrary: (String, String) -> Unit = { _, _ -> },
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    HomeScreen(
                        feed, onOpenDetail, onPlayItem, onAddSource,
                        FocusRequester(), sourceLabel, onOpenLibrary = onOpenLibrary,
                        activeSourceId = activeSourceId,
                        onOpenHubLibrary = onOpenHubLibrary,
                    )
                }
            }
        }
        settle()
    }

    /** 假核心转发：按 op 回信封；[librariesJson] 是 home 的库数组。 */
    private fun catalogGateway(librariesJson: String): (String) -> String = { payload ->
        when {
            payload.contains("\"op\":\"home\"") ->
                """{"ok":true,"data":{"shortcuts":[],"libraries":$librariesJson}}"""
            payload.contains("\"op\":\"status\"") ->
                """{"ok":true,"data":{"running":false,"message":"","files":0,"dirs":0,"scraped":0}}"""
            payload.contains("\"op\":\"list\"") ->
                """{"ok":true,"data":{"items":[],"more":false}}"""
            else -> """{"ok":true,"data":{}}"""
        }
    }

    /** 两个测试库（id 7 剧集 42 条 / id 8 电影 120 条）的 home 信封。 */
    private val twoLibrariesJson =
        """
        [
          {"id":7,"name":"琅琊榜馆","count":42,"mode":"tv"},
          {"id":8,"name":"电影库","count":120,"mode":"movie"}
        ]
        """.trimIndent()

    private fun readyRepo(librariesJson: String = twoLibrariesJson): FakeDvRepo =
        FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            makeReady()
            catalog.gateway = catalogGateway(librariesJson)
        }

    @Test
    fun `library cover cards render and open the target library`() {
        // 有源态行区首行渲染封面卡（标题 + 数量 meta）；OK 带库 id / 显示名
        // 走 onOpenLibrary（宿主开该库宫格页）。
        val repo = readyRepo()
        var openedId = 0L
        var openedTitle = ""
        render(
            repo,
            HomeFeed(repo),
            onOpenLibrary = { id, title ->
                openedId = id
                openedTitle = title
            },
        )
        awaitUi { hasNode("琅琊榜馆") }
        compose.onNodeWithText("2 个库").assertExists()
        compose.onNodeWithText("琅琊榜馆").assertExists()
        compose.onNodeWithText("42 个视频 · 剧集").assertExists()
        compose.onNodeWithText("电影库").assertExists()
        compose.onNodeWithText("120 个视频 · 电影").assertExists()
        compose.onNode(hasText("琅琊榜馆") and hasClickAction()).performClick()
        assertEquals(7L, openedId)
        assertEquals("琅琊榜馆", openedTitle)
    }

    @Test
    fun `library cover row stays hidden until catalog lands`() {
        // feed 已发布但 catalog 还挂着（在途且一张卡都没有）：封面卡行整行
        // 不组合——不抢闪「还没有媒体库。」空态、也无骨架占位；数据到达
        // 整行原位淡入真卡片。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            // 源连上但没有库：本轮不是错误态（库列表正常、只是空），
            // 封面行只等 catalog 管线。
            markConnected("s1")
            makeReady()
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        assertFalse(feed.loadAllFailed)
        val gate = CompletableDeferred<Unit>()
        repo.catalog.gateway = { payload ->
            if (payload.contains("\"op\":\"home\"")) {
                // 挂起在假核心里，钉住封面卡行的加载态（home 在 IO 线程跑）。
                runBlocking { gate.await() }
                """{"ok":true,"data":{"shortcuts":[],"libraries":[{"id":7,"name":"琅琊榜馆","count":42,"mode":"tv"}]}}"""
            } else {
                """{"ok":true,"data":{}}"""
            }
        }
        render(repo, feed)
        compose.onNodeWithText("媒体库").assertDoesNotExist()
        compose.onNodeWithText("琅琊榜馆").assertDoesNotExist()
        gate.complete(Unit)
        awaitUi { hasNode("琅琊榜馆") }
        // 错误态下封面行整行不组合（错误文案与库卡同屏矛盾）。
        // 这里源连上、库在，本轮不是错误态，封面行照常显示。
        assertFalse(feed.loadAllFailed)
        compose.onNodeWithText("内容加载失败").assertDoesNotExist()
        compose.onNodeWithText("媒体库").assertExists()
        compose.onNodeWithText("42 个视频 · 剧集").assertExists()
    }

    @Test
    fun `hub libraries show on the media library row when catalog is empty`() {
        // 飞牛源场景回归钉：hub 管线有库（libraryOf 返回飞牛
        // /mediadb/list 形状的库——guid 字符串 id + 海报），catalog 管线回空
        // （没有网盘源）——媒体库行显示服务器库，不再误显示「还没有媒体库」空态。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "飞牛")
            makeReady()
            markConnected("s1")
            libraryResult = listOf(
                MediaLibrary(
                    id = "fnos-guid-1",
                    title = "飞牛电影库",
                    sourceId = "s1",
                    posterPath = "/p/f1.jpg",
                ),
                MediaLibrary(id = "fnos-guid-2", title = "飞牛剧集库", sourceId = "s1"),
            )
            catalog.gateway = catalogGateway("[]")
        }
        render(repo, HomeFeed(repo))
        awaitUi { hasNode("飞牛电影库") }
        // 计数 = 服务器库数（catalog 空）。
        compose.onNodeWithText("2 个库").assertExists()
        compose.onNodeWithText("飞牛电影库").assertExists()
        compose.onNodeWithText("飞牛剧集库").assertExists()
        // 空态不得出现（接口真返回了库）。
        compose.onNodeWithText("还没有媒体库。").assertDoesNotExist()
    }

    @Test
    fun `empty state shows only when hub and catalog are both empty`() {
        // 空态只在两条管线都真空时显示：hub 无库（飞牛接口回空）且 catalog 回空。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "飞牛")
            makeReady()
            markConnected("s1")
            catalog.gateway = catalogGateway("[]")
        }
        render(repo, HomeFeed(repo))
        awaitUi { hasNode("还没有媒体库。") }
        compose.onNodeWithText("可在设置页的网盘工作台浏览网盘文件，并新建媒体库。")
            .assertExists()
    }

    @Test
    fun `cloud category hub libraries stay off the row`() {
        // 网盘源的根伪库（category=cloud）由 catalog 管线承载，不在服务器库
        // 卡里重复出现（Windows / 手机搜索范围 / macOS scope catalog 同口径）。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "网盘")
            makeReady()
            markConnected("s1")
            libraryResult = listOf(
                MediaLibrary(id = "root", title = "云盘根目录", sourceId = "s1", category = "cloud"),
            )
            catalog.gateway = catalogGateway("[]")
        }
        render(repo, HomeFeed(repo))
        awaitUi { hasNode("还没有媒体库。") }
        compose.onNodeWithText("云盘根目录").assertDoesNotExist()
    }

    @Test
    fun `active source scopes hub libraries on the row`() {
        // 手动切到单源：行只收当前源的服务器库（Windows sourceOk 过滤同口径）。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "飞牛")
            seedSource("s2", "Emby")
            makeReady()
            markConnected("s1")
            markConnected("s2")
            libraryResult = listOf(
                MediaLibrary(id = "g1", title = "飞牛库", sourceId = "s1"),
                MediaLibrary(id = "g2", title = "Emby库", sourceId = "s2"),
            )
            catalog.gateway = catalogGateway("[]")
        }
        render(repo, HomeFeed(repo), activeSourceId = "s1")
        awaitUi { hasNode("飞牛库") }
        compose.onNodeWithText("Emby库").assertDoesNotExist()
        compose.onNodeWithText("1 个库").assertExists()
    }

    @Test
    fun `hub library card click routes to the hub library page`() {
        // 服务器库卡 OK：带库 id + 标题走 onOpenHubLibrary（宿主开内容页）。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "飞牛")
            makeReady()
            markConnected("s1")
            libraryResult = listOf(
                MediaLibrary(id = "fnos-guid-1", title = "飞牛电影库", sourceId = "s1"),
            )
            catalog.gateway = catalogGateway("[]")
        }
        var openedId = ""
        var openedTitle = ""
        render(
            repo,
            HomeFeed(repo),
            onOpenHubLibrary = { id, title ->
                openedId = id
                openedTitle = title
            },
        )
        awaitUi { hasNode("飞牛电影库") }
        compose.onNode(hasText("飞牛电影库") and hasClickAction()).performClick()
        assertEquals("fnos-guid-1", openedId)
        assertEquals("飞牛电影库", openedTitle)
    }

    @Test
    fun `hidden libraries stay off the home row`() {
        // 本机偏好隐藏一个库：首页行只剩另一个（偏好只改本机显示）。
        TvHomeLibraryPrefs(context).setHidden(
            listOf(tvCatalogLibraryKey(7), tvCatalogLibraryKey(8)),
            tvCatalogLibraryKey(7),
            true,
        )
        val repo = readyRepo()
        render(repo, HomeFeed(repo))
        awaitUi { hasNode("电影库") }
        compose.onNodeWithText("琅琊榜馆").assertDoesNotExist()
        compose.onNodeWithText("1 个库").assertExists()
    }

    @Test
    fun `manager dialog hides a library and the home row follows`() {
        // 管理弹层：第一行「隐藏」→ 弹层内落「已隐藏」组；关弹层后首页行
        // 只剩未隐藏的库。两库各有一枚「隐藏」钮，点第一行那枚（取首个）。
        val repo = readyRepo()
        render(repo, HomeFeed(repo))
        awaitUi { hasNode("琅琊榜馆") }
        compose.onNode(hasText("管理") and hasClickAction()).performClick()
        compose.onNodeWithText("管理媒体库").assertExists()
        compose.onAllNodesWithText("隐藏")[0].performClick()
        // 弹层即时反映：落「已隐藏」组、给「显示」钮（恢复入口）。
        compose.onNodeWithText("已隐藏（1）").assertExists()
        compose.onNodeWithText("显示").assertExists()
        compose.onNodeWithText("关闭").performClick()
        // 回首页：被隐藏的库退场，另一个还在，计数收一。
        compose.onNodeWithText("琅琊榜馆").assertDoesNotExist()
        compose.onNodeWithText("电影库").assertExists()
        compose.onNodeWithText("1 个库").assertExists()
    }

    @Test
    fun `manager dialog renames a library through the keyboard`() {
        // 改名链路：管理 → 第一行「改名」（两库各一枚，取首个 = 琅琊榜馆）
        // → 屏幕键盘点字母（初始英文态，字母键小写）→ 「完成」→ 关弹层后
        // 首页卡题变别名（原名退场）。
        val repo = readyRepo()
        render(repo, HomeFeed(repo))
        awaitUi { hasNode("琅琊榜馆") }
        compose.onNode(hasText("管理") and hasClickAction()).performClick()
        compose.onAllNodesWithText("改名")[0].performClick()
        compose.onNodeWithText("重命名「琅琊榜馆」").assertExists()
        compose.onNodeWithText("q").performClick()
        compose.onNodeWithText("w").performClick()
        compose.onNodeWithText("完成").performClick()
        // 输入弹层收起、回管理弹层（改名后留在管理列表，同手机侧口径）：
        // 别名已同步。关弹层后首页卡题变别名（原名退场）。
        compose.onNodeWithText("管理媒体库").assertExists()
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("qw").assertExists()
        compose.onNodeWithText("琅琊榜馆").assertDoesNotExist()
    }

    /** 只有服务器库（catalog 空）的仓库：Owner 场景——首页有 hub 库卡、无网盘库。 */
    private fun hubOnlyRepo(): FakeDvRepo = FakeDvRepo(context).apply {
        seedSource("s1", "飞牛")
        makeReady()
        markConnected("s1")
        libraryResult = listOf(
            MediaLibrary(id = "fnos-guid-1", title = "飞牛电影库", sourceId = "s1"),
        )
        catalog.gateway = catalogGateway("[]")
    }

    @Test
    fun `manager dialog covers hub libraries instead of empty state`() {
        // Owner 直报回归钉：TV 只有服务器库、无网盘库时，管理弹层不再是
        // 「还没有媒体库」空态——首页所见的 hub 库进弹层、可排序 / 改名 / 隐藏。
        val repo = hubOnlyRepo()
        render(repo, HomeFeed(repo))
        awaitUi { hasNode("飞牛电影库") }
        compose.onNode(hasText("管理") and hasClickAction()).performClick()
        compose.onNodeWithText("管理媒体库").assertExists()
        // 弹层内有 hub 库行（标题 + 管理钮），不是空态。首页卡在弹层底下
        // 仍组合，同名文本两个节点：取首个断存在。
        assertTrue(hasNode("飞牛电影库"))
        compose.onNodeWithText("还没有媒体库。").assertDoesNotExist()
        compose.onNodeWithText("隐藏").assertExists()
        compose.onNodeWithText("关闭").performClick()
    }

    @Test
    fun `manager dialog hides a hub library and the home row follows`() {
        // hub 库在弹层里隐藏：弹层落「已隐藏」组；关弹层后首页行出全隐藏占位
        // （偏好只改本机首页显示，两条管线同口径）。
        val repo = hubOnlyRepo()
        render(repo, HomeFeed(repo))
        awaitUi { hasNode("飞牛电影库") }
        compose.onNode(hasText("管理") and hasClickAction()).performClick()
        compose.onAllNodesWithText("隐藏")[0].performClick()
        compose.onNodeWithText("已隐藏（1）").assertExists()
        compose.onNodeWithText("显示").assertExists()
        compose.onNodeWithText("关闭").performClick()
        // 回首页：hub 库退场，唯一库被隐藏 → 全隐藏占位（不是空态引导）。
        compose.onNodeWithText("1 个媒体库不在首页显示").assertExists()
        compose.onNodeWithText("还没有媒体库。").assertDoesNotExist()
    }

    @Test
    fun `manager dialog renames a hub library and the home card follows`() {
        // hub 库改名链路：弹层第一行「改名」→ 屏幕键盘输入 → 关弹层后
        // 首页卡题变别名（拼贴 displayTitle 同口径带别名）。
        val repo = hubOnlyRepo()
        render(repo, HomeFeed(repo))
        awaitUi { hasNode("飞牛电影库") }
        compose.onNode(hasText("管理") and hasClickAction()).performClick()
        compose.onNodeWithText("重命名「飞牛电影库」").assertDoesNotExist()
        compose.onAllNodesWithText("改名")[0].performClick()
        compose.onNodeWithText("重命名「飞牛电影库」").assertExists()
        compose.onNodeWithText("q").performClick()
        compose.onNodeWithText("w").performClick()
        compose.onNodeWithText("完成").performClick()
        compose.onNodeWithText("管理媒体库").assertExists()
        // 弹层内显示名已同步别名（首页卡在弹层底下同名，取首个）。
        assertTrue(hasNode("qw"))
        compose.onNodeWithText("关闭").performClick()
        // 回首页：卡题变别名，原名退场。
        compose.onNodeWithText("qw").assertExists()
        compose.onNodeWithText("飞牛电影库").assertDoesNotExist()
    }

    @Test
    fun `hub and catalog libraries share one ordered manager list`() {
        // 两管线合并：弹层一份列表（hub 在前、网盘库在后，无配置默认序），
        // 隐藏第一行（hub 库）后首页只藏它、网盘库照显。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "飞牛")
            makeReady()
            markConnected("s1")
            libraryResult = listOf(
                MediaLibrary(id = "fnos-guid-1", title = "飞牛电影库", sourceId = "s1"),
            )
            catalog.gateway = catalogGateway(twoLibrariesJson)
        }
        render(repo, HomeFeed(repo))
        awaitUi { hasNode("琅琊榜馆") }
        compose.onNode(hasText("管理") and hasClickAction()).performClick()
        compose.onNodeWithText("管理媒体库").assertExists()
        // 合并列表：hub 库 + 两个网盘库都在（3 行 3 枚「隐藏」钮）。
        // 弹层底下的首页卡同名，文本取首个。
        assertTrue(hasNode("飞牛电影库"))
        assertTrue(hasNode("琅琊榜馆"))
        assertTrue(hasNode("电影库"))
        compose.onAllNodesWithText("隐藏").fetchSemanticsNodes().let { assertEquals(3, it.size) }
        compose.onAllNodesWithText("隐藏")[0].performClick()
        compose.onNodeWithText("关闭").performClick()
        // 首页：hub 库藏了，两个网盘库还在，计数收一（3 → 2）。
        compose.onNodeWithText("飞牛电影库").assertDoesNotExist()
        compose.onNodeWithText("琅琊榜馆").assertExists()
        compose.onNodeWithText("2 个库").assertExists()
    }

    @Test
    fun `no source guide hides the library entry card`() {
        // 无源引导态不渲染行区，入口卡也不出现（引导占满视口）；
        // 引导不是加载态，加载胶囊也不出现。
        val repo = FakeDvRepo(context).apply { makeReady() }
        render(repo, HomeFeed(repo))
        compose.onNodeWithText("还没有源").assertExists()
        compose.onNodeWithText("媒体库").assertDoesNotExist()
        compose.onNodeWithTag("tvHomeLoadingPill").assertDoesNotExist()
    }

    @Test
    fun `no source guide shows and add source fires the callback`() {
        // 引导条件：ready 且无源——空配置 connect 提前返回置 ready。
        val repo = FakeDvRepo(context).apply { makeReady() }
        var added = false
        render(repo, HomeFeed(repo), onAddSource = { added = true })
        compose.onNodeWithText("还没有源").assertExists()
        compose.onNodeWithText("先添加一个媒体源，首页才会展示内容。").assertExists()
        compose.onNode(hasText("添加源") and hasClickAction()).performClick()
        assertTrue(added)
    }

    @Test
    fun `source chip overlays the home and fires the callback`() {
        // 胶囊悬浮盖在 Hero 左上、随内容滚动（自定义标签上屏），OK 走 onAddSource。
        val repo = FakeDvRepo(context).apply { makeReady() }
        var added = false
        render(repo, HomeFeed(repo), sourceLabel = "源一", onAddSource = { added = true })
        compose.onNodeWithText("源一").assertExists()
        compose.onNode(hasText("源一") and hasClickAction()).performClick()
        assertTrue(added)
    }

    @Test
    fun `hero renders enriched data and routes play and detail`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            libraryResult = listOf(library())
            itemsResult = Page(items = listOf(mediaItem("s1:m1", "沙丘")))
            detailResult = MediaDetail(
                id = "s1:m1",
                title = "沙丘",
                kind = "movie",
                overview = "厄拉科斯的故事",
                rating = 8.6,
                genres = listOf("科幻"),
                backdropPath = "/bd1.jpg",
            )
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        var played: String? = null
        var opened: String? = null
        render(repo, feed, onOpenDetail = { opened = it }, onPlayItem = { played = it })
        // 详情补全的字段上屏：简介 / 评分徽章 / 类型 chips。
        compose.onNodeWithText("厄拉科斯的故事").assertExists()
        compose.onNodeWithText("★ 8.6").assertExists()
        compose.onNodeWithText("科幻").assertExists()
        // 播放 / 详情两钮各自路由（候选池只有一条，首帧确定）。
        compose.onNodeWithText("播放").performClick()
        assertEquals("s1:m1", played)
        compose.onNodeWithText("详情").performClick()
        assertEquals("s1:m1", opened)
    }

    @Test
    fun `folder kind items stay out of the hero carousel`() {
        // 飞牛的 Directory 是未刮削目录：有竖版海报、没有横版图 / 简介。
        // 桌面 hero 排除 isFolder（LibrariesPage.buildHeroPool），TV 同口径——
        // 候选池只留内容条目；「最近添加」行不动（桌面 / 手机的库行同样
        // 不过滤目录，三端一致）。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            libraryResult = listOf(library())
            itemsResult = Page(
                items = listOf(
                    mediaItem("s1:m1", "电影一部"),
                    MediaItem(
                        id = "s1:f1",
                        title = "未刮削目录",
                        kind = "folder",
                        sourceId = "s1",
                        posterPath = "/p/f1.jpg",
                    ),
                ),
            )
            // detail 不设：hero 补全管线按失败跳过，只断基础卡。
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        // hero 只有一张基础卡，目录条目不在其中。
        assertEquals(listOf("s1:m1"), feed.heroes.map { it.itemId })
        // 行口径不变：目录条目照常进「最近添加」。
        val recent = feed.rows.first { it.key == "recent" }.cards.map { it.itemId }
        assertEquals(listOf("s1:m1", "s1:f1"), recent)
    }

    @Test
    fun `resume records fall back into the hero carousel`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            recordsResult = listOf(
                playRecord("s1:r1", "某剧 第七集").copy(
                    seriesTitle = "某剧",
                    seasonNumber = 1,
                    episodeNumber = 7,
                ),
            )
            // items 为空：hero 候选池空，回退续播卡。
            libraryResult = listOf(library())
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        var played: String? = null
        render(repo, feed, onPlayItem = { played = it })
        // 回退帧带播放 / 详情两钮（常规行卡没有），播放直进记录条目。
        compose.onNodeWithText("播放").assertExists()
        compose.onNodeWithText("详情").assertExists()
        compose.onNodeWithText("播放").performClick()
        assertEquals("s1:r1", played)
    }

    @Test
    fun `resume row card click plays the item`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            // 无已连源：最近添加行为空；续播行带卡，hero 候选池空回退续播帧。
            recordsResult = listOf(playRecord("s1:r1", "追到一半", "s1", position = 300, duration = 1200))
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        var played: String? = null
        render(repo, feed, onPlayItem = { played = it })
        // 续播卡的剩余时间角标在可点击盒内（与观看页同口径）。
        compose.onNode(hasText(remainingLabel(900)) and hasClickAction()).performClick()
        assertEquals("s1:r1", played)
    }

    @Test
    fun `recent row card click opens detail`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s2", "源二")
            markConnected("s2")
            libraryResult = listOf(library("s2"))
            // 无图：hero 候选池空、无回退帧，行区贴顶完整在首屏内。
            itemsResult = Page(items = listOf(mediaItem("s2:m1", "最近添加的片", "s2", poster = null)))
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        var opened: String? = null
        render(repo, feed, onOpenDetail = { opened = it })
        // 经源徽标点卡 → 详情页（非续播行的路由约定）。
        compose.onNode(hasText("源二") and hasClickAction()).performClick()
        assertEquals("s2:m1", opened)
    }

    @Test
    fun `recent row cards show watched badge per existing criteria`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            libraryResult = listOf(library())
            itemsResult = Page(
                items = listOf(
                    mediaItem("s1:m1", "未看片"),
                    mediaItem("s1:m2", "已看片").copy(isWatched = true),
                    mediaItem("s1:m3", "看完进度片").copy(progress = 0.995),
                ),
            )
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        render(repo, feed)
        // 口径同库列表 / 详情页选集卡：isWatched true 或进度 ≥ 0.995 出角标。
        assertEquals(2, compose.onAllNodesWithText("已看").fetchSemanticsNodes().size)
    }

    @Test
    fun `recent row renders below resume row with focusable cards`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            libraryResult = listOf(library())
            recordsResult = listOf(playRecord("s1:r1", "追到一半"))
            itemsResult = Page(items = listOf(mediaItem("s1:m1", "最近添加的片")))
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        render(repo, feed)
        // 行区版式：「最近添加」行在「继续观看」行下方（两行同构横滑卡）。
        val resumeY = compose.onNodeWithText("继续观看")
            .fetchSemanticsNode().boundsInRoot.center.y
        val recentY = compose.onNodeWithText("最近添加")
            .fetchSemanticsNode().boundsInRoot.center.y
        assertTrue("最近添加行应位于继续观看行下方", recentY > resumeY)
        // D-pad 可达：两行卡片都是可聚焦节点（焦点环与跨行导航挂在卡上）。
        assertEquals(
            1,
            compose.onAllNodes(hasText("追到一半") and isFocusable())
                .fetchSemanticsNodes().size,
        )
        assertEquals(
            1,
            compose.onAllNodes(hasText("最近添加的片") and isFocusable())
                .fetchSemanticsNodes().size,
        )
    }

    @Test
    fun `loading hint holds until the feed lands`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            libraryResult = listOf(library())
            recordsResult = listOf(playRecord("s1:r1", "追到一半"))
            itemsResult = Page(items = listOf(mediaItem("s1:m1", "最近添加的片")))
            gate = CompletableDeferred()
        }
        val feed = HomeFeed(repo)
        // 后台线程跑加载管线：records 被闸门挂住，feed 停在 loading。
        val loader = thread { runBlocking { feed.load() } }
        render(repo, feed)
        awaitUi { feed.loading }
        compose.waitForIdle()
        // 加载态：Hero 区中央静默加载胶囊（无骨架块），真卡还不在。
        compose.onNodeWithTag("tvHomeLoadingPill").assertExists()
        compose.onNodeWithText("追到一半").assertDoesNotExist()
        // 放行：行填充、hero 基础卡上屏，胶囊原位淡出。
        repo.gate!!.complete(Unit)
        loader.join(8_000)
        compose.waitForIdle()
        compose.onNodeWithTag("tvHomeLoadingPill").assertDoesNotExist()
        compose.onNodeWithText("追到一半").assertExists()
    }

    @Test
    fun `quiet pill covers the pre-ready connect window`() {
        // 仓库未就绪（connect 进行中）：首屏只有静默加载胶囊，不是无源引导
        // 也不是空版式（行区整块不组合，无占位块）。
        val repo = FakeDvRepo(context)
        render(repo, HomeFeed(repo))
        compose.onNodeWithTag("tvHomeLoadingPill").assertExists()
        compose.onNodeWithText("还没有源").assertDoesNotExist()
        compose.onNodeWithText("媒体库").assertDoesNotExist()
    }

    @Test
    fun `empty rows show placeholders when not loading`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            libraryResult = listOf(library())
            // 记录与列表都空：两行都走空文案。
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        render(repo, feed)
        // 加载结束（行已发布、hero 无数据）：加载胶囊退场，两行各一条空文案。
        compose.onNodeWithTag("tvHomeLoadingPill").assertDoesNotExist()
        // 继续观看 / 最近添加两行各一条空文案。
        assertEquals(2, compose.onAllNodesWithText("暂无内容").fetchSemanticsNodes().size)
        // 有源（未连上）不显示无源引导。
        compose.onNodeWithText("还没有源").assertDoesNotExist()
        // 合法空态（源连上、库在、items 空）不算全源失败：错误态不出现。
        assertFalse(feed.loadAllFailed)
        compose.onNodeWithText("内容加载失败").assertDoesNotExist()
        compose.onNodeWithTag("tvHomeErrorState").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 错误态（全源失败）

    @Test
    fun `all sources failed shows error state with retry`() {
        // 全源失败（有源配置但没一个连上，等价冷启动建连全败）：一轮加载跑完
        // 后加载胶囊停转退场，Hero 区原位出错误态 + 重试按钮；两行「暂无内容」
        // 不组合（与错误文案矛盾），无源引导也不出现（有源）。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            makeReady()
            // 不 markConnected：connections 里没有 s1 的可聚合条目。
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        assertTrue(feed.loadAllFailed)
        render(repo, feed)
        compose.onNodeWithTag("tvHomeErrorState").assertExists()
        compose.onNodeWithText("内容加载失败").assertExists()
        compose.onNodeWithText("重试").assertExists()
        compose.onNodeWithTag("tvHomeLoadingPill").assertDoesNotExist()
        assertEquals(0, compose.onAllNodesWithText("暂无内容").fetchSemanticsNodes().size)
        compose.onNodeWithText("还没有源").assertDoesNotExist()
    }

    @Test
    fun `connected sources with failed items fetch show the error state`() {
        // 源连上了但 items 取数失败（服务器库条目读取全失败，等价加载全失败）：
        // 同样出错误态。与「连上但没库 / items 为空」的合法空态相区分。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            libraryResult = listOf(library())
            itemsError = java.io.IOException("connection reset")
            makeReady()
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        assertTrue(feed.loadAllFailed)
        render(repo, feed)
        compose.onNodeWithTag("tvHomeErrorState").assertExists()
        compose.onNodeWithText("内容加载失败").assertExists()
        compose.onNodeWithTag("tvHomeLoadingPill").assertDoesNotExist()
    }

    @Test
    fun `retry re-runs the load and recovers when the source connects`() {
        // 错误态重试路径：按「重试」→ retryTick → 重拉接线再跑一轮 load（与首拉
        // 同一条路：effect 单飞 + heroGeneration 世代守卫）。源恢复连接后重试，
        // 错误态原位退场、内容淡入，加载胶囊不再回来。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            makeReady()
        }
        val sourcePrefs = TvSourcePrefs(context)
        val feed = HomeFeed(repo) { sourcePrefs.activeSourceId.ifBlank { null } }
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvHomeFeedEffect(repo, sourcePrefs, feed)
                    HomeScreen(feed, {}, {}, {}, FocusRequester())
                }
            }
        }
        // 首拉仍全源失败：错误态上屏，胶囊不在。
        awaitUi { hasNode("内容加载失败") }
        compose.onNodeWithTag("tvHomeLoadingPill").assertDoesNotExist()
        val recordsBefore = repo.recordsCalls.get()
        // 源恢复：连上 + 有库有 items；按重试。
        repo.markConnected("s1")
        repo.libraryResult = listOf(library())
        repo.itemsResult = Page(items = listOf(mediaItem("s1:m1", "沙丘")))
        compose.onNodeWithText("重试").performClick()
        // 重试确实重跑了 load（records 又被拉了一次）。
        awaitUi { repo.recordsCalls.get() > recordsBefore }
        // 错误态退场、内容上屏；退场动画走完再断言节点移除。
        awaitUi { hasNode("沙丘") }
        advanceFrames()
        compose.onNodeWithText("内容加载失败").assertDoesNotExist()
        compose.onNodeWithTag("tvHomeErrorState").assertDoesNotExist()
        assertFalse(feed.loadAllFailed)
    }

    @Test
    fun `connected source with failed library fetch shows the error state with the reason`() {
        // 源连上了、登录也成功，但服务端拒绝库列表请求（如 Emby /Views 回 403）：
        // 整表库列表会跳过失败源，旧实现把它当成「没有库」的合法空态，出「还没有
        // 媒体库 / 暂无内容 ×2」且没有任何出口。现在算加载失败，错误态带上原因。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            failLibraries(mapOf("s1" to "库列表被服务端拒绝（HTTP 403）"))
            makeReady()
        }
        val feed = HomeFeed(repo) { "s1" }
        runBlocking { feed.load() }
        assertTrue(feed.loadAllFailed)
        assertEquals("库列表被服务端拒绝（HTTP 403）", feed.loadError)
        render(repo, feed, activeSourceId = "s1")
        compose.onNodeWithTag("tvHomeErrorState").assertExists()
        compose.onNodeWithText("内容加载失败").assertExists()
        compose.onNodeWithText("库列表被服务端拒绝（HTTP 403）").assertExists()
        compose.onNodeWithText("重试").assertExists()
        assertEquals(0, compose.onAllNodesWithText("暂无内容").fetchSemanticsNodes().size)
    }

    @Test
    fun `retry after failed library fetch refetches libraries and recovers`() {
        // 错误态「重试」：先重取库列表（上一轮记了失败原因），服务端恢复后同一轮
        // 里就有库有 items，内容直接上屏，不用重启应用。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            failLibraries(mapOf("s1" to "库列表被服务端拒绝（HTTP 403）"))
            makeReady()
        }
        val sourcePrefs = TvSourcePrefs(context)
        val feed = HomeFeed(repo) { sourcePrefs.activeSourceId.ifBlank { null } }
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvHomeFeedEffect(repo, sourcePrefs, feed)
                    HomeScreen(feed, {}, {}, {}, FocusRequester())
                }
            }
        }
        awaitUi { hasNode("内容加载失败") }
        compose.onNodeWithText("库列表被服务端拒绝（HTTP 403）").assertExists()
        compose.onNodeWithTag("tvHomeLoadingPill").assertDoesNotExist()

        // 源恢复：库列表能读了，重试时的那次重取把库与失败原因一起换新。
        repo.onRefreshLibraries = {
            repo.libraryResult = listOf(library())
            repo.failLibraries(emptyMap())
        }
        repo.itemsResult = Page(items = listOf(mediaItem("s1:m1", "沙丘")))
        compose.onNodeWithText("重试").performClick()

        awaitUi { hasNode("沙丘") }
        assertTrue(repo.refreshLibrariesCalls.get() > 0)
        advanceFrames()
        compose.onNodeWithText("内容加载失败").assertDoesNotExist()
        compose.onNodeWithTag("tvHomeErrorState").assertDoesNotExist()
        assertFalse(feed.loadAllFailed)
    }

    @Test
    fun `playback close reloads continue watching progress silently`() {
        // 播放页退出且最后一次上报落地后 PlaybackEvents +1：首页静默刷新两行，
        // 「继续观看」的剩余时间跟上刚看的进度；刷新在途时旧内容 / hero 原样保留，
        // 不切 loading、不出空行、不重排 hero（返回首页不整页重刷）。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1", "源一")
            makeReady()
            libraryResult = listOf(library())
            itemsResult = Page(items = listOf(mediaItem("s1:m1", "英雄一"), mediaItem("s1:m2", "英雄二")))
            recordsResult = listOf(
                playRecord("s1:r1", "追到一半", "s1", position = 300, duration = 1200),
            )
        }
        val sourcePrefs = TvSourcePrefs(context)
        val feed = HomeFeed(repo) { sourcePrefs.activeSourceId.ifBlank { null } }
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvHomeFeedEffect(repo, sourcePrefs, feed)
                    HomeScreen(feed, {}, {}, {}, FocusRequester())
                }
            }
        }
        awaitUi { hasNode(remainingLabel(900)) }
        awaitUi { feed.heroes.isNotEmpty() }
        compose.onNodeWithText(remainingLabel(900)).assertExists()
        val heroesBefore = feed.heroes
        // 播放进度推进后再关闭：记录更新，通知落地；后台刷新挂起在 records 上。
        val gate = CompletableDeferred<Unit>()
        repo.gate = gate
        repo.recordsResult = listOf(
            playRecord("s1:r1", "追到一半", "s1", position = 600, duration = 1200),
        )
        PlaybackEvents.notifyPlaybackClosed("s1:r1")
        awaitUi { repo.recordsCalls.get() >= 2 }
        settle()
        // 刷新在途：旧进度还在屏上，没有 loading / 空行闪烁，hero 没被重建。
        assertFalse(feed.loading)
        compose.onNodeWithText(remainingLabel(900)).assertExists()
        compose.onNodeWithText(remainingLabel(600)).assertDoesNotExist()
        assertSame(heroesBefore, feed.heroes)
        gate.complete(Unit)
        awaitUi { hasNode(remainingLabel(600)) }
        compose.onNodeWithText(remainingLabel(600)).assertExists()
        compose.onNodeWithText(remainingLabel(900)).assertDoesNotExist()
        assertSame(heroesBefore, feed.heroes)
    }

    @Test
    fun `silent refresh keeps old resume row when records fetch fails`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            makeReady()
            libraryResult = listOf(library())
            itemsResult = Page(items = listOf(mediaItem("s1:m1", "旧片")))
            recordsResult = listOf(
                playRecord("s1:r1", "追到一半", "s1", position = 300, duration = 1200),
            )
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        assertEquals(
            listOf("s1:r1"),
            feed.rows.first { it.key == "resume" }.cards.map { it.itemId },
        )
        // records 瞬断：静默刷新不能把失败当「没有继续观看」清空旧行；
        // 同一轮里最近添加成功照常更新。
        repo.recordsError = java.io.IOException("records down")
        repo.itemsResult = Page(items = listOf(mediaItem("s1:m2", "新片")))
        runBlocking { feed.load(silent = true) }
        assertEquals(
            listOf("s1:r1"),
            feed.rows.first { it.key == "resume" }.cards.map { it.itemId },
        )
        assertEquals(
            listOf("s1:m2"),
            feed.rows.first { it.key == "recent" }.cards.map { it.itemId },
        )
    }

    @Test
    fun `silent refresh keeps failed source cards in source order when others succeed`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            seedSource("s2", "源二")
            seedSource("s3", "源三")
            markConnected("s1")
            markConnected("s2")
            markConnected("s3")
            makeReady()
            libraryResult = listOf(library("s1"), library("s2"), library("s3"))
            itemsByLibrary = mapOf(
                "lib-s1" to Page(items = listOf(mediaItem("s1:m1", "源一片", "s1"))),
                "lib-s2" to Page(items = listOf(mediaItem("s2:m2", "源二片", "s2"))),
                "lib-s3" to Page(items = listOf(mediaItem("s3:m3", "源三片", "s3"))),
            )
            recordsResult = listOf(
                playRecord("s1:r1", "追到一半", "s1", position = 300, duration = 1200),
            )
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        assertEquals(
            setOf("s1:m1", "s2:m2", "s3:m3"),
            feed.rows.first { it.key == "recent" }.cards.map { it.itemId }.toSet(),
        )
        // 中间源二 items 失败、源一源三成功：静默刷新保留源二旧卡，只更新源一源三，
        // 且交错顺序仍按 sources 原顺序（失败源旧卡不能落到末尾）。
        repo.itemsByLibrary = mapOf(
            "lib-s1" to Page(items = listOf(mediaItem("s1:m1b", "源一新片", "s1"))),
            "lib-s3" to Page(items = listOf(mediaItem("s3:m3b", "源三新片", "s3"))),
        )
        repo.itemsErrorByLibrary = mapOf("lib-s2" to java.io.IOException("s2 down"))
        runBlocking { feed.load(silent = true) }
        // 交错顺序按 sources 原顺序重建：失败源 s2 留在原位，不能被追加到末尾。
        val expected = repo.connections.filterValues { it.ok }.keys.map { sid ->
            when (sid) {
                "s1" -> "s1:m1b"
                "s2" -> "s2:m2"
                else -> "s3:m3b"
            }
        }
        assertEquals(
            expected,
            feed.rows.first { it.key == "recent" }.cards.map { it.itemId },
        )
    }

    @Test
    fun `silent refresh success clears previous all failed error state`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            makeReady()
            libraryResult = listOf(library())
            itemsError = java.io.IOException("items down")
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        assertTrue(feed.loadAllFailed)
        repo.itemsError = null
        repo.itemsResult = Page(items = listOf(mediaItem("s1:m1", "恢复片")))
        runBlocking { feed.load(silent = true) }
        assertFalse(feed.loadAllFailed)
        assertNull(feed.loadError)
        assertEquals(
            listOf("s1:m1"),
            feed.rows.first { it.key == "recent" }.cards.map { it.itemId },
        )
    }

    @Test
    fun `silent refresh in flight is serialized with source switch reload`() {
        val prefs = TvSourcePrefs(context).apply { setActive("s1") }
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            seedSource("s2", "源二")
            markConnected("s1")
            markConnected("s2")
            makeReady()
            libraryResult = listOf(library("s1"), library("s2"))
            itemsByLibrary = mapOf(
                "lib-s1" to Page(items = listOf(mediaItem("s1:m1", "源一片", "s1"))),
                "lib-s2" to Page(items = listOf(mediaItem("s2:m2", "源二片", "s2"))),
            )
            recordsResult = listOf(
                playRecord("s1:r1", "源一续播", "s1"),
                playRecord("s2:r2", "源二续播", "s2"),
            )
        }
        val feed = HomeFeed(repo) { prefs.activeSourceId.ifBlank { null } }
        runBlocking { feed.load() }
        assertEquals(
            listOf("s1:m1"),
            feed.rows.first { it.key == "recent" }.cards.map { it.itemId },
        )
        val gate = CompletableDeferred<Unit>()
        repo.gate = gate
        val silent = thread { runBlocking { feed.load(silent = true) } }
        awaitUi { repo.recordsCalls.get() >= 2 }
        // 静默刷新还卡在旧源 records 上：切源后启动完整刷新，必须等静默轮结束，
        // 不能与它并发 publish 让旧源结果覆盖新源。
        prefs.setActive("s2")
        val main = thread { runBlocking { feed.load() } }
        Thread.sleep(300)
        assertEquals(2, repo.recordsCalls.get())
        assertEquals(
            listOf("s1:m1"),
            feed.rows.first { it.key == "recent" }.cards.map { it.itemId },
        )
        gate.complete(Unit)
        silent.join(8_000)
        main.join(8_000)
        assertEquals(
            listOf("s2:m2"),
            feed.rows.first { it.key == "recent" }.cards.map { it.itemId },
        )
        assertEquals(
            listOf("s2:r2"),
            feed.rows.first { it.key == "resume" }.cards.map { it.itemId },
        )
    }

    @Test
    fun `row card focus requesters stay bound to the same card after reorder`() {
        // 首页卡片行按「行 key + itemId」索引请求器：继续观看按 lastPlayed 重排后，
        // 同一张卡仍拿到同一个 FocusRequester，焦点还原不会落到同列的另一张卡。
        val r1 = HomeCard(itemId = "s1:r1", title = "追到一半", posterPath = null, sourceId = "s1")
        val r2 = HomeCard(itemId = "s1:r2", title = "另一部", posterPath = null, sourceId = "s1")
        val before = HomeRow("resume", "继续观看", listOf(r2, r1))
        val focusBefore = mergeRowCardFocusRequesters(emptyMap(), listOf(before))
        val r1Requester = focusBefore.getValue("resume").getValue("s1:r1")
        assertEquals(
            listOf(
                focusBefore.getValue("resume").getValue("s1:r2"),
                r1Requester,
            ),
            rowCardFocusList(focusBefore, before),
        )
        // 静默刷新重排：[追到一半, 另一部]。
        val after = HomeRow("resume", "继续观看", listOf(r1, r2))
        val focusAfter = mergeRowCardFocusRequesters(focusBefore, listOf(after))
        assertSame(r1Requester, focusAfter.getValue("resume").getValue("s1:r1"))
        assertEquals(r1Requester, rowCardFocusList(focusAfter, after)?.first())
        // 新卡尚未建请求器时整行不挂（回 null，调用方回退空列表）。
        val withNew = HomeRow(
            "resume",
            "继续观看",
            listOf(r1, HomeCard(itemId = "s1:r3", title = "新卡", posterPath = null, sourceId = "s1")),
        )
        assertNull(rowCardFocusList(focusAfter, withNew))
    }

    @Test
    fun `focus restore falls back to same column neighbor when tracked card is removed`() {
        val r1 = HomeCard(itemId = "s1:r1", title = "追到一半", posterPath = null, sourceId = "s1")
        val r2 = HomeCard(itemId = "s1:r2", title = "另一部", posterPath = null, sourceId = "s1")
        val r3 = HomeCard(itemId = "s1:r3", title = "第三部", posterPath = null, sourceId = "s1")
        val n1 = HomeCard(itemId = "s1:n1", title = "最近片", posterPath = null, sourceId = "s1")
        val resume = HomeRow("resume", "继续观看", listOf(r1, r2, r3))
        val recent = HomeRow("recent", "最近添加", listOf(n1))
        val focus = mergeRowCardFocusRequesters(emptyMap(), listOf(resume, recent))
        // 原卡还在但重排：按 itemId 命中新下标。
        val reordered = HomeRow("resume", "继续观看", listOf(r3, r1, r2))
        assertEquals(
            "resume" to 1,
            resolveHomeCardFocus(HomeCardFocus("resume", "s1:r1", 0), listOf(reordered, recent), focus),
        )
        // 播完 / 已看被移出继续观看：回退到同列邻近卡（原下标 1 的 r2 移走后 r3 补位）。
        val removed = HomeRow("resume", "继续观看", listOf(r1, r3))
        assertEquals(
            "resume" to 1,
            resolveHomeCardFocus(HomeCardFocus("resume", "s1:r2", 1), listOf(removed, recent), focus),
        )
        // 行尾被移除：下标收口到新的末列。
        val tailRemoved = HomeRow("resume", "继续观看", listOf(r1, r2))
        assertEquals(
            "resume" to 1,
            resolveHomeCardFocus(HomeCardFocus("resume", "s1:r3", 2), listOf(tailRemoved, recent), focus),
        )
        // 整行消失：回退到首个有卡的行。
        assertEquals(
            "recent" to 0,
            resolveHomeCardFocus(HomeCardFocus("resume", "s1:r3", 2), listOf(recent), focus),
        )
    }

    @Test
    fun `gap window keeps the pill and never shows the error state`() {
        // 间隙窗回归钉：ready 已翻 true 但重拉 effect 还没启动（load 一轮都没跑），
        // 仍显示加载胶囊、不出错误态——错误态只在「加载已跑完且全失败」时出现，
        // 不回空白帧（772 去 !repo.ready 限定的语义保持）。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            makeReady()
        }
        render(repo, HomeFeed(repo))
        compose.onNodeWithTag("tvHomeLoadingPill").assertExists()
        compose.onNodeWithText("内容加载失败").assertDoesNotExist()
        compose.onNodeWithText("还没有源").assertDoesNotExist()
    }

    @Test
    fun `empty source guide wins over the error state`() {
        // 源列表为空：加载轮虽空手而归（loadAllFailed），无源引导优先——错误态
        // 不出现，引导是空源态的出口（添加源后 sourcesRevision 变化自动重拉）。
        val repo = FakeDvRepo(context).apply { makeReady() }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        assertTrue(feed.loadAllFailed)
        render(repo, feed)
        compose.onNodeWithText("还没有源").assertExists()
        compose.onNodeWithText("先添加一个媒体源，首页才会展示内容。").assertExists()
        compose.onNodeWithText("内容加载失败").assertDoesNotExist()
        compose.onNodeWithTag("tvHomeErrorState").assertDoesNotExist()
        compose.onNodeWithTag("tvHomeLoadingPill").assertDoesNotExist()
    }

    /** awaitUi 的轮询条件用：文案节点在屏（组合还在跑时 fetch 可能抛，吞掉）。 */
    private fun hasNode(text: String): Boolean = runCatching {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }.getOrDefault(false)
}
