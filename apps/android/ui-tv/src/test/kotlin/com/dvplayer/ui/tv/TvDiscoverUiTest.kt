package com.dvplayer.ui.tv

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.MediaItem
import com.dvplayer.core.SearchResult
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.discover.DiscoverApi
import com.dvplayer.data.discover.DiscoverStore
import com.dvplayer.data.discover.FeedResult
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 发现页的缓存渲染 / 补匹配 / 卡片点击路由 / 资料页 / 刷新态覆盖。
 *
 * 外部网络口径（实测）：DiscoverApi 的 connect() 显式用 Proxy.NO_PROXY
 * 直连，JVM 代理属性（http.proxyHost 等）拦不住豆瓣 / TMDB 请求。所以测试
 * 设计绕开对外部请求结果的依赖：
 * - [seedDiscoverCache] 预置当天缓存：进页 refresh(force=false) 短路到
 *   matchAll，零网络；
 * - 「即将上映」栏只来自 TMDB：未填 Key 时 API 层直接跳过，该栏无论网络
 *   结果如何都是空 → 确定性断言空态与 TMDB 引导；
 * - 资料页用 TMDB 条目：未填 Key 时 detail 在 API 层短路报错、零网络 →
 *   确定性断言「资料没取全」错误行；
 * - 刷新态用 [DiscoverStore] 的抓取入口注入闸门假数据源：点击后加载态同步上屏，
 *   放行闸门后加载退场，零真实外网。
 *
 * 匹配走 [FakeDvRepo] 的 search 口：matchAll / matchNow 都在 IO 线程跑，
 * 落点时机用 [awaitUi] 收敛，不靠帧数赌。
 *
 * 不覆盖的点：资料页「打开媒体详情」按钮——点卡片命中时 open() 直接走
 * onOpenDetail，资料页只在未命中时打开，该按钮经此路径不可达（生产死路，
 * 如实记录，不为测试改生产）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvDiscoverUiTest : TvScreenTestBase() {

    private lateinit var prefs: DiscoverPrefs
    private lateinit var repo: FakeDvRepo
    private lateinit var store: DiscoverStore
    private var feedLoader: (suspend (DiscoverPrefs) -> FeedResult)? = null
    private var openedId: String? = null

    @Before
    fun setUp() {
        clearTvTestState(context)
        // DiscoverApi 显式 NO_PROXY 直连、代理属性拦不住；这里兜的是其它
        // 可能走系统代理的路径。
        blockNetworkFast()
        prefs = DiscoverPrefs(context)
        repo = FakeDvRepo(context)
    }

    private fun render() {
        // store 在构造时读当天缓存——必须在 seedDiscoverCache 之后建。
        store = DiscoverStore(context, repo, feedLoader ?: DiscoverApi::loadFeed)
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvDiscoverScreen(prefs, store) { openedId = it }
                }
            }
        }
        settle()
    }

    /** 单条热门电影缓存条目。 */
    private fun movieCacheJson(title: String = "某片") =
        """{"HotMovie":[{"id":"douban:movie:1","title":"$title","kind":"Movie","source":"豆瓣","year":"2024"}]}"""

    private fun cardClick() =
        compose.onNode(hasText("豆瓣") and hasClickAction()).performClick()

    @Test
    fun `cached feed renders on entry without refetching`() {
        seedDiscoverCache(context, movieCacheJson())
        render()
        // 当天缓存直接上屏：标题 / 来源角标 / 年份 meta。
        compose.onNodeWithText("某片").assertExists()
        compose.onNodeWithText("豆瓣").assertExists()
        compose.onNodeWithText("2024").assertExists()
        // 不进加载态、不重抓：刷新钮原样。
        compose.onNodeWithText("正在加载热门…").assertDoesNotExist()
        compose.onNodeWithText("刷新").assertExists()
        compose.onNodeWithText("刷新中…").assertDoesNotExist()
    }

    @Test
    fun `header wording falls back without a fetch time`() {
        seedDiscoverCache(context, movieCacheJson(), fetchedAt = 0)
        render()
        compose.onNodeWithText("豆瓣 / TMDB 热门 · 点卡片查看媒体源或资料").assertExists()
    }

    @Test
    fun `header shows the update time when fetched`() {
        seedDiscoverCache(context, movieCacheJson(), fetchedAt = 1_700_000_000_000)
        render()
        // 时间随 locale / 时区变，只钉「更新于」子串在屏（整段是
        // 「豆瓣 / TMDB 热门 · 更新于 HH:mm:ss」，默认精确匹配不上）。
        compose.onNodeWithText("更新于", substring = true).assertExists()
    }

    @Test
    fun `matchAll marks library hits on entry`() {
        repo.seedSource("s1", "源一")
        repo.makeReady()
        repo.markConnected("s1")
        repo.searchResult = SearchResult(
            items = listOf(
                MediaItem(id = "s1:m1", title = "某片", kind = "movie", sourceId = "s1"),
            ),
        )
        seedDiscoverCache(context, movieCacheJson())
        render()
        // 进页补匹配（IO 线程）：同名命中后卡片压「在库」角标。
        awaitUi {
            compose.onAllNodes(hasText("在库")).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, repo.searchQueries.size)
    }

    @Test
    fun `card click with a match opens the media detail`() {
        // 不置 ready：进页 matchAll 跳过，点击时的即时匹配才是唯一一次 search。
        repo.searchResult = SearchResult(
            items = listOf(
                MediaItem(id = "s1:m1", title = "某片", kind = "movie", sourceId = "s1"),
            ),
        )
        seedDiscoverCache(context, movieCacheJson())
        render()
        cardClick()
        // 命中：直接回调媒体详情 id，资料页不开。
        awaitUi { openedId != null }
        assertEquals("s1:m1", openedId)
        compose.onNodeWithText("返回").assertDoesNotExist()
    }

    @Test
    fun `card click without a match opens the detail page and back closes it`() {
        // search 默认空结果：匹配不中，开外部资料页。用 TMDB 条目且不填
        // Key：detail 在 API 层短路报错、零真实网络（豆瓣 detail 是显式
        // NO_PROXY 直连，代理属性拦不住，结果会随真实网络漂）。
        seedDiscoverCache(
            context,
            """{"HotMovie":[{"id":"tmdb:movie:1","title":"某片","kind":"Movie","source":"TMDB"}]}""",
        )
        render()
        compose.onNode(hasText("TMDB") and hasClickAction()).performClick()
        // 资料页：返回钮 + 订阅钮 + 来源·类型行。
        awaitUi {
            compose.onAllNodes(hasText("添加订阅")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("返回").assertExists()
        compose.onNodeWithText("TMDB · 电影").assertExists()
        // 资料抓取短路报错：错误行上屏、已有字段照常显示。
        awaitUi {
            compose.onAllNodes(hasText("资料没取全", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        // BACK 收资料页（页内 BackHandler 先于根级）。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        compose.onNodeWithText("返回").assertDoesNotExist()
        compose.onNodeWithText("添加订阅").assertDoesNotExist()
    }

    @Test
    fun `searching state blocks duplicate card clicks`() {
        repo.gate = CompletableDeferred()
        repo.searchResult = SearchResult(
            items = listOf(
                MediaItem(id = "s1:m1", title = "某片", kind = "movie", sourceId = "s1"),
            ),
        )
        seedDiscoverCache(context, movieCacheJson())
        render()
        cardClick()
        // 第一次点击落到 search（被闸门挂住）：卡片压「查找媒体源…」。
        awaitUi { repo.searchQueries.size == 1 }
        settle()
        compose.onNodeWithText("查找媒体源…").assertExists()
        // 匹配中再点：open() 早退，不再发起第二次 search。
        cardClick()
        settle()
        assertEquals(1, repo.searchQueries.size)
        // 放行闸门：命中 → 直接进媒体详情。
        repo.gate!!.complete(Unit)
        awaitUi { openedId != null }
        assertEquals("s1:m1", openedId)
    }

    @Test
    fun `refresh button shows the loading state and restores after the fetch`() {
        // 假数据源挂在闸门上：不碰真实外网，加载态可确定性控制。
        val gate = CompletableDeferred<FeedResult>()
        feedLoader = { gate.await() }
        seedDiscoverCache(context, movieCacheJson())
        render()
        compose.onNodeWithText("刷新").performClick()
        settle()
        // loading 在抓取挂起前同步置位：点击后加载态立即可见。
        compose.onNodeWithText("刷新中…").assertExists()
        compose.onNodeWithText("刷新").assertDoesNotExist()
        // 放行闸门：加载退场、按钮还原。
        gate.complete(FeedResult(emptyMap(), null))
        awaitUi {
            compose.onAllNodes(hasText("刷新中…")).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText("刷新").assertExists()
    }

    @Test
    fun `section pill switches the grid`() {
        seedDiscoverCache(
            context,
            """{"HotMovie":[{"id":"m1","title":"电影甲","kind":"Movie","source":"豆瓣"}],""" +
                """"HotTv":[{"id":"t1","title":"剧集乙","kind":"Tv","source":"豆瓣"}]}""",
        )
        render()
        // 默认热门电影栏。
        compose.onNodeWithText("电影甲").assertExists()
        compose.onNodeWithText("剧集乙").assertDoesNotExist()
        compose.onNodeWithText("热门剧集").performClick()
        settle()
        compose.onNodeWithText("剧集乙").assertExists()
        compose.onNodeWithText("电影甲").assertDoesNotExist()
    }

    @Test
    fun `tmdb-only section shows the empty state with the api key hint`() {
        // 当天缓存短路不重抓（零网络）。「即将上映」栏只来自 TMDB，未填
        // Key 时抓取在 API 层直接跳过——该栏无论网络结果如何都是空，空态
        // + TMDB 引导文案确定性。（豆瓣列表是显式 NO_PROXY 直连，造不出
        // 稳定的「抓取失败」，空态只能从这一栏钉。）
        seedDiscoverCache(
            context,
            """{"HotMovie":[{"id":"m1","title":"电影甲","kind":"Movie","source":"豆瓣"}]}""",
        )
        render()
        compose.onNodeWithText("电影甲").assertExists()
        compose.onNodeWithText("即将上映").performClick()
        settle()
        compose.onNodeWithText("暂时没有内容").assertExists()
        compose.onNodeWithText("这一栏来自 TMDB，去设置 → 发现 填 API Key 后再刷新。").assertExists()
        // 未触发加载：刷新钮原样。
        compose.onNodeWithText("刷新").assertExists()
    }
}