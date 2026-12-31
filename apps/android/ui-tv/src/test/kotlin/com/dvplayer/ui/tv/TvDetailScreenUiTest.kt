package com.dvplayer.ui.tv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTextExactly
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import com.dvplayer.core.ItemSource
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page
import com.dvplayer.core.Person
import com.dvplayer.core.PlayRecord
import com.dvplayer.data.PlaybackEvents
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToastDuration
import com.dvplayer.design.DvToastHost
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 详情页的交互覆盖：收藏 / 标记已看两态切换（乐观更新 + 失败回滚 + 仓库
 * 调用契约）、播放按钮的 playItemId 路由、播放源行渲染与起播、演职人员行
 * 开作品浮层（取作品 / 空提示不进页 / 点作品跳详情 / BACK 先收浮层）、
 * 信息区缺省位与 genre 行、加载 / 失败态、剧集列表（季胶囊与选集行渲染、
 * 换季重取、点集起播、播放按钮跟续播集、电影 / 单季不渲染季行）、
 * Trakt 入口两态（未连接账号不渲染 Trakt 钮、登录入参直证显示）。
 *
 * 取数全部走 [FakeDvRepo]（detail / itemSources / people / personWorks /
 * setFavorite / setWatched 都是替身），不碰核心 JNI、不出网络。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvDetailScreenUiTest : TvScreenTestBase() {

    private val itemId = "m-1"

    @Before
    fun setUp() {
        clearTvTestState(context)
    }

    private fun detail(
        id: String = itemId,
        title: String = "某片",
        kind: String = "movie",
    ) = MediaDetail(id = id, title = title, kind = kind)

    private fun renderDetail(
        repo: FakeDvRepo,
        onPlay: (String) -> Unit = {},
        onOpenDetail: (String) -> Unit = {},
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    Box {
                        // 测试只关心播哪一集：合并意见（第二参）忽略。
                        TvDetailScreen(itemId, { id, _ -> onPlay(id) }, onOpenDetail)
                        // 应用内通知宿主：生产里在 TvRoot 根部，这里直组详情页，
                        // 宿主随组合补上（替代系统 Toast 的暗色通知在此落屏）。
                        DvToastHost(Modifier.align(Alignment.BottomCenter).padding(bottom = 56.dp))
                    }
                }
            }
        }
    }

    /** 等详情（或它带出的行）落定：后台协程写回的状态用轮询收敛。 */
    private fun awaitText(text: String) {
        awaitUi {
            compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /**
     * 把目标滚进视口再点：hero 区之下内容超高，播放源 /
     * 演职人员行折在首屏下——语义存在但视口外，直接点中心会落空。
     * 演职员行是 LazyRow，视口外条目没有布局边界（performScrollToNode
     * 定位不到、滚不动），所以直接用 ScrollBy 语义动作滚到底——内容只
     * 比视口高出一截，滚到底后 LazyRow 才把条目布局出来。页面里竖向滚动
     * 容器与演职员横向 LazyRow 都带 ScrollBy，按 VerticalScrollAxisRange
     * 键区分出竖向那个。
     */
    /** 整页竖向滚动容器滚到底：源 / 演职人员行折在首屏下，取边界 / 点击前先滚入。 */
    private fun scrollBelowTheFold() {
        val verticalScroller = hasScrollAction() and
            SemanticsMatcher("vertical scroll container") { node ->
                SemanticsProperties.VerticalScrollAxisRange in node.config
            }
        compose.onNode(verticalScroller).performSemanticsAction(
            SemanticsActions.ScrollBy,
        ) { scrollBy -> scrollBy(0f, 10_000f) }
        settle()
        advanceFrames()
    }

    private fun clickBelowTheFold(text: String) {
        scrollBelowTheFold()
        compose.onNodeWithText(text).performClick()
    }

    private fun repoWithDetail(d: MediaDetail = detail()): FakeDvRepo {
        val repo = FakeDvRepo(context)
        repo.detailResult = d
        repo.makeReady()
        return repo
    }

    // ------------------------------------------------------------ 信息区

    @Test
    fun `detail lands with kind title meta genres and overview`() {
        val repo = FakeDvRepo(context).apply {
            detailResult = MediaDetail(
                id = itemId,
                title = "某片",
                kind = "movie",
                rating = 8.5,
                releaseDate = "2024-05-01",
                genres = listOf("剧情", "犯罪"),
                overview = "一段简介。",
            )
            makeReady()
        }
        renderDetail(repo)
        awaitText("某片")
        compose.onNodeWithText("电影").assertExists()
        compose.onNodeWithText("★ 8.5").assertExists()
        compose.onNodeWithText("2024").assertExists()
        // 类型走透明标签片（逐个渲染，不再用 · 拼成一行）。
        compose.onNodeWithText("剧情").assertExists()
        compose.onNodeWithText("犯罪").assertExists()
        compose.onNodeWithText("剧情 · 犯罪").assertDoesNotExist()
        compose.onNodeWithText("一段简介。").assertExists()
        compose.onNodeWithText("播放").assertExists()
    }

    @Test
    fun `missing fields render nothing in place`() {
        // 全缺省：只有类型 / 标题 / 播放钮，meta / genre / 简介行都不占位。
        val repo = repoWithDetail()
        renderDetail(repo)
        awaitText("某片")
        compose.onNodeWithText("电影").assertExists()
        compose.onNodeWithText("★").assertDoesNotExist()
        compose.onNodeWithText(" · ").assertDoesNotExist()
    }

    @Test
    fun `original title equal to title after trim is not rendered`() {
        // 服务端 originalTitle 常带尾空格：与标题 trim 后相同就不渲染，
        // 不摆一行重复标题。
        val repo = repoWithDetail(detail().copy(originalTitle = "  某片  "))
        renderDetail(repo)
        awaitText("某片")
        compose.onAllNodes(hasText("某片")).fetchSemanticsNodes().let { nodes ->
            assertEquals("重复标题只应有一处", 1, nodes.size)
        }
    }

    @Test
    fun `different original title is rendered`() {
        val repo = repoWithDetail(
            detail().copy(originalTitle = "The Other", title = "译名"),
        )
        renderDetail(repo)
        awaitText("译名")
        compose.onNodeWithText("The Other").assertExists()
    }

    @Test
    fun `play button routes playItemId to the playback page`() {
        var played: String? = null
        val repo = repoWithDetail(detail().copy(playItemId = "ep-3"))
        renderDetail(repo, onPlay = { played = it })
        awaitText("某片")
        compose.onNodeWithText("播放").performClick()
        assertEquals("ep-3", played)
    }

    @Test
    fun `play button without playItemId routes the item id`() {
        var played: String? = null
        renderDetail(repoWithDetail(), onPlay = { played = it })
        awaitText("某片")
        compose.onNodeWithText("播放").performClick()
        assertEquals(itemId, played)
    }

    // ------------------------------------------------------------ 收藏 / 已看

    @Test
    fun `favorite button toggles both states and reaches the repo`() {
        val repo = repoWithDetail()
        renderDetail(repo)
        awaitText("收藏")
        compose.onNodeWithText("收藏").performClick()
        settle()
        compose.onNodeWithText("已收藏").assertExists()
        compose.onNodeWithText("收藏").assertDoesNotExist()
        assertEquals(listOf(itemId to true), repo.favoriteCalls.toList())
        // 再点一次取消收藏。
        compose.onNodeWithText("已收藏").performClick()
        settle()
        compose.onNodeWithText("收藏").assertExists()
        assertEquals(listOf(itemId to true, itemId to false), repo.favoriteCalls.toList())
    }

    @Test
    fun `favorite failure rolls the button back`() {
        val repo = repoWithDetail().apply { favoriteError = RuntimeException("boom") }
        renderDetail(repo)
        awaitText("收藏")
        compose.onNodeWithText("收藏").performClick()
        settle()
        // 乐观更新先上「已收藏」，仓库失败后回滚回「收藏」。
        // 「已收藏」含「收藏」子串，回滚判定必须用精确匹配。
        awaitUi {
            compose.onAllNodes(hasTextExactly("收藏"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf(itemId to true), repo.favoriteCalls.toList())
    }

    @Test
    fun `favorite initial state follows the detail`() {
        val repo = repoWithDetail(detail().copy(isFavorite = true))
        renderDetail(repo)
        awaitText("已收藏")
        compose.onNodeWithText("收藏").assertDoesNotExist()
    }

    @Test
    fun `watched button toggles label and reaches the repo`() {
        val repo = repoWithDetail()
        renderDetail(repo)
        awaitText("标记已看")
        compose.onNodeWithText("标记已看").performClick()
        settle()
        compose.onNodeWithText("已观看").assertExists()
        compose.onNodeWithText("标记已看").assertDoesNotExist()
        assertEquals(listOf(itemId to true), repo.watchedCalls.toList())
    }

    @Test
    fun `watched initial state follows the detail`() {
        val repo = repoWithDetail(detail().copy(isWatched = true))
        renderDetail(repo)
        awaitText("已观看")
        compose.onNodeWithText("标记已看").assertDoesNotExist()
    }

    @Test
    fun `watched failure rolls the button back`() {
        val repo = repoWithDetail().apply { watchedError = RuntimeException("boom") }
        renderDetail(repo)
        awaitText("标记已看")
        compose.onNodeWithText("标记已看").performClick()
        settle()
        awaitUi {
            compose.onAllNodes(hasText("标记已看")).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf(itemId to true), repo.watchedCalls.toList())
    }

    @Test
    fun `watched success refetches the source strip`() {
        val repo = repoWithDetail().apply {
            sourcesResult = listOf(
                ItemSource(itemId = "other", sourceId = "s1", sourceName = "源A"),
            )
        }
        renderDetail(repo)
        awaitText("播放源")
        val before = repo.sourcesCalls.get()
        compose.onNodeWithText("标记已看").performClick()
        // 标记成功后源卡快照要重取（口径在 onToggleWatched 的 onSuccess）。
        awaitUi { repo.sourcesCalls.get() > before }
    }

    // ------------------------------------------------------------ 播放源行

    @Test
    fun `source strip renders tags resolution progress and plays on click`() {
        var played: String? = null
        val repo = repoWithDetail().apply {
            sourcesResult = listOf(
                ItemSource(
                    itemId = "other",
                    sourceId = "s1",
                    sourceName = "源A",
                    resolution = "4K",
                    progress = 0.42,
                ),
                ItemSource(itemId = itemId, sourceId = "s2", sourceName = "源B"),
            )
        }
        renderDetail(repo, onPlay = { played = it })
        awaitText("播放源")
        compose.onNodeWithText("2 个来源").assertExists()
        compose.onNodeWithText("源A").assertExists()
        compose.onNodeWithText("源B").assertExists()
        // 首位非当前带「推荐」，条目所属源带「当前」。
        compose.onNodeWithText("推荐").assertExists()
        compose.onNodeWithText("当前").assertExists()
        compose.onNodeWithText("4K").assertExists()
        compose.onNodeWithText("看过 42%").assertExists()
        compose.onNodeWithText("未看").assertExists()
        // 点源卡用该源条目起播。
        clickBelowTheFold("源A")
        assertEquals("other", played)
    }

    /**
     * 源卡两行左右布局（四端统一口径）的边界钉：上行名左 / 「当前」标右且
     * 单行不折行，下行分辨率左 / 进度右，下行整体在上行之下。
     * 不靠肉眼读截图，折行 / 错位直接红。
     */
    @Test
    fun `source card keeps two-row left-right layout`() {
        val repo = repoWithDetail().apply {
            sourcesResult = listOf(
                ItemSource(itemId = "other", sourceId = "s1", sourceName = "源A", resolution = "4K", progress = 0.42),
                ItemSource(itemId = itemId, sourceId = "s2", sourceName = "源B", resolution = "1080p"),
            )
        }
        renderDetail(repo)
        awaitText("播放源")
        // 视口外的节点边界不落（全零），先滚进视口再取。
        scrollBelowTheFold()

        // 源卡整卡可点 → 语义合并，默认树取到的是整卡边界；逐子节点取边界
        // 要走未合并树。
        fun boundsOf(text: String) =
            compose.onNode(matcher = hasText(text), useUnmergedTree = true)
                .fetchSemanticsNode().boundsInRoot
        val name = boundsOf("源B")
        val tag = boundsOf("当前")
        val chip = boundsOf("1080p")
        val progress = boundsOf("未看")

        // 上行：名左标右、同一行。
        assertTrue("「当前」应与源名同一行 name=$name tag=$tag", verticalOverlap(name, tag))
        assertTrue("「当前」应在源名右侧 name=$name tag=$tag", tag.left >= name.right - 2f)
        // 下行：分辨率左、进度右、同一行；进度钉右（chip 与进度之间留白，
        // 不是贴着 chip——weight fill=false 不占位的回归钉在这）。
        assertTrue("分辨率与进度应同一行", verticalOverlap(chip, progress))
        assertTrue("进度应在分辨率右侧", progress.left > chip.right)
        assertTrue(
            "进度应钉在卡右而非贴着 chip：chip.right=${chip.right} progress.left=${progress.left}",
            progress.left - chip.right > 20f,
        )
        // 两行：下行在上行之下。
        assertTrue("分辨率行应在源名行之下", chip.top >= name.bottom - 1f)
        // 「当前」单行不折行：高度不超过同字号档的单行进度文字。
        assertTrue(
            "「当前」标折行了：${tag.height} vs 单行 ${progress.height}",
            tag.height <= progress.height + 2f,
        )
    }

    @Test
    fun `source card chip falls back to label when resolution missing`() {
        // 自定义源等不给分辨率：chip 退版本标签，不空着也不另占一行。
        val repo = repoWithDetail().apply {
            sourcesResult = listOf(
                ItemSource(itemId = itemId, sourceId = "s1", sourceName = "红果", label = "某短剧.第01集.mp4"),
            )
        }
        renderDetail(repo)
        awaitText("播放源")
        compose.onNodeWithText("某短剧.第01集.mp4").assertExists()
        compose.onNodeWithText("未看").assertExists()
    }

    private fun verticalOverlap(
        a: androidx.compose.ui.geometry.Rect,
        b: androidx.compose.ui.geometry.Rect,
    ) = a.top < b.bottom && b.top < a.bottom

    @Test
    fun `empty source strip renders nothing`() {
        val repo = repoWithDetail()
        renderDetail(repo)
        awaitText("某片")
        compose.onNodeWithText("播放源").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 演职人员

    @Test
    fun `cast strip renders names and roles`() {
        val repo = repoWithDetail().apply {
            peopleResult = listOf(
                Person(id = "p1", name = "甲", role = "饰 男主"),
                Person(id = "p2", name = "乙", job = "导演"),
            )
        }
        renderDetail(repo)
        awaitText("演职人员")
        compose.onNodeWithText("甲").assertExists()
        compose.onNodeWithText("饰 男主").assertExists()
        compose.onNodeWithText("乙").assertExists()
        compose.onNodeWithText("导演").assertExists()
    }

    @Test
    fun `person card opens the works overlay and jumps to a work`() {
        var opened: String? = null
        val repo = repoWithDetail().apply {
            // 作品卡的可点区是海报图 Box（标题文字在其外）；种两个源让
            // 卡内 SourceBadge 各带唯一文本，作点击锚点。
            seedSource("s1", "源一")
            seedSource("s2", "源二")
            peopleResult = listOf(Person(id = "p1", name = "甲", role = "饰 男主"))
            personWorksResult = listOf(
                MediaItem(id = "w1", title = "作品一", kind = "movie", sourceId = "s1"),
                MediaItem(id = "w2", title = "作品二", kind = "movie", sourceId = "s2"),
            )
        }
        renderDetail(repo, onOpenDetail = { opened = it })
        awaitText("演职人员")
        clickBelowTheFold("甲")
        awaitText("2 部作品")
        compose.onNodeWithText("作品一").assertExists()
        compose.onNodeWithText("作品二").assertExists()
        // 点作品卡：交详情路由并收浮层。
        compose.onNodeWithText("源一").performClick()
        settle()
        assertEquals("w1", opened)
        compose.onNodeWithText("2 部作品").assertDoesNotExist()
    }

    @Test
    fun `empty person works only hints and does not open the overlay`() {
        val repo = repoWithDetail().apply {
            peopleResult = listOf(Person(id = "p1", name = "甲"))
            personWorksResult = emptyList()
        }
        renderDetail(repo)
        awaitText("演职人员")
        clickBelowTheFold("甲")
        awaitUi { repo.personWorksCalls.get() == 1 }
        settle()
        compose.onNodeWithText("部作品").assertDoesNotExist()
        // 空作品提示走统一暗色应用内通知（替代系统 Toast 的白底卡片）。
        compose.onNodeWithText("没有找到 甲 的作品").assertExists()
        // 时长对齐原 LENGTH_SHORT 档（约 2 秒）：到期自动消失。
        compose.mainClock.advanceTimeBy(DvToastDuration.SHORT_MS)
        settle()
        compose.onNodeWithText("没有找到 甲 的作品").assertDoesNotExist()
    }

    @Test
    fun `back closes the works overlay before leaving the page`() {
        val repo = repoWithDetail().apply {
            peopleResult = listOf(Person(id = "p1", name = "甲"))
            personWorksResult = listOf(
                MediaItem(id = "w1", title = "作品一", kind = "movie", sourceId = "s1"),
            )
        }
        renderDetail(repo)
        awaitText("演职人员")
        clickBelowTheFold("甲")
        awaitText("1 部作品")
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        compose.onNodeWithText("1 部作品").assertDoesNotExist()
        // 详情页还在。
        compose.onNodeWithText("某片").assertExists()
    }

    // ------------------------------------------------------------ 加载 / 失败态

    @Test
    fun `loading state holds until the detail lands`() {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeDvRepo(context).apply {
            detailGate = gate
            detailResult = detail()
            makeReady()
        }
        renderDetail(repo)
        settle()
        compose.onNodeWithText("正在连接媒体源…").assertExists()
        gate.complete(Unit)
        awaitText("某片")
        compose.onNodeWithText("正在连接媒体源…").assertDoesNotExist()
    }

    @Test
    fun `failed detail shows the failure hint`() {
        // detailResult 未设置：替身抛错，走失败分支。
        val repo = FakeDvRepo(context).apply { makeReady() }
        renderDetail(repo)
        awaitText("详情加载失败")
        compose.onNodeWithText("按 BACK 返回").assertExists()
    }

    // ------------------------------------------------------------ 剧集列表

    private fun episode(
        id: String,
        number: Int,
        title: String = "集$id",
        progress: Double = 0.0,
    ) = MediaItem(
        id = id,
        title = title,
        kind = "episode",
        sourceId = "s1",
        episodeNumber = number,
        progress = progress,
    )

    private fun season(id: String, number: Int) = MediaItem(
        id = id,
        title = "S$number",
        kind = "season",
        sourceId = "s1",
        seasonNumber = number,
    )

    /** 两季剧种子：剧 → 季列表，每季各自的集。 */
    private fun twoSeasonRepo() = repoWithDetail(
        detail(id = "s-1", title = "泪雨王国", kind = "series"),
    ).apply {
        childrenByParent = mapOf(
            "s-1" to Page(items = listOf(season("sea-1", 1), season("sea-2", 2))),
            "sea-1" to Page(items = listOf(episode("e1", 1, "雨滴"), episode("e2", 2, "誓言"))),
            "sea-2" to Page(items = listOf(episode("e3", 1, "重逢"))),
        )
    }

    @Test
    fun `multi-season series renders season strip and episode strip`() {
        val repo = twoSeasonRepo()
        renderDetail(repo)
        awaitText("选集")
        // 尾标季号取选中季的服务器季号（与播放胶囊 S 同源，不再报容器数）；
        // 季胶囊按季号补零。
        compose.onNodeWithText("S1 · 2 集").assertExists()
        compose.onNodeWithText("S01").assertExists()
        compose.onNodeWithText("S02").assertExists()
        // 默认停在第 1 季：本季集摆出来，别季的集不混进来。
        compose.onNodeWithText("雨滴").assertExists()
        compose.onNodeWithText("誓言").assertExists()
        compose.onNodeWithText("重逢").assertDoesNotExist()
        assertTrue(repo.childrenCalls.contains("s-1"))
        assertTrue(repo.childrenCalls.contains("sea-1"))
    }

    @Test
    fun `switching season reloads that season's episodes`() {
        val repo = twoSeasonRepo()
        renderDetail(repo)
        awaitText("雨滴")
        clickBelowTheFold("S02")
        awaitText("重逢")
        compose.onNodeWithText("雨滴").assertDoesNotExist()
        // 切季后尾标季号跟着选中季走：S2 · 1 集。
        compose.onNodeWithText("S2 · 1 集").assertExists()
        assertTrue(repo.childrenCalls.contains("sea-2"))
    }

    @Test
    fun `single-season series shows no season strip`() {
        val repo = repoWithDetail(
            detail(id = "s-1", title = "泪雨王国", kind = "series"),
        ).apply {
            childrenByParent = mapOf(
                "s-1" to Page(
                    items = listOf(episode("e1", 1), episode("e2", 2), episode("e3", 3)),
                ),
            )
        }
        renderDetail(repo)
        awaitText("选集")
        compose.onNodeWithText("3 集").assertExists()
        // 单季没有可切的季：季行整行不渲染。
        compose.onNodeWithText("季").assertDoesNotExist()
    }

    @Test
    fun `episode card click plays that episode`() {
        var played: String? = null
        val repo = repoWithDetail(
            detail(id = "s-1", title = "泪雨王国", kind = "series"),
        ).apply {
            childrenByParent = mapOf(
                "s-1" to Page(
                    items = listOf(episode("e1", 1), episode("e2", 2), episode("e3", 3)),
                ),
            )
        }
        renderDetail(repo, onPlay = { played = it })
        awaitText("选集")
        compose.onNodeWithText("3 集").assertExists()
        clickBelowTheFold("第 2 集")
        // 起播走协程（版本解析现取一轮），等回调落定再断言。
        awaitUi { played != null }
        assertEquals("e2", played)
    }

    @Test
    fun `play button follows the resume episode`() {
        var played: String? = null
        val repo = repoWithDetail(
            detail(id = "s-1", title = "泪雨王国", kind = "series"),
        ).apply {
            childrenByParent = mapOf(
                "s-1" to Page(
                    items = listOf(
                        episode("e1", 1),
                        episode("e2", 2),
                        episode("e3", 3, progress = 0.4),
                    ),
                ),
            )
            recordsResult = listOf(
                PlayRecord(
                    itemId = "e2",
                    title = "",
                    sourceId = "s1",
                    positionSeconds = 30,
                    durationSeconds = 100,
                ),
            )
        }
        renderDetail(repo, onPlay = { played = it })
        awaitText("选集")
        // 播放按钮跟选中集走：续播的是第 2 集就播第 2 集。
        compose.onNodeWithText("播放").performClick()
        assertEquals("e2", played)
    }

    @Test
    fun `play button time refreshes after playback closes`() {
        val repo = repoWithDetail(
            detail(id = "s-1", title = "泪雨王国", kind = "series"),
        ).apply {
            childrenByParent = mapOf(
                "s-1" to Page(
                    items = listOf(
                        episode("e1", 1),
                        episode("e2", 2, progress = 0.25),
                        episode("e3", 3),
                    ),
                ),
            )
            recordsResult = listOf(
                PlayRecord(
                    itemId = "e2",
                    title = "",
                    sourceId = "s1",
                    positionSeconds = 30,
                    durationSeconds = 120,
                ),
            )
        }
        renderDetail(repo)
        awaitText("E2 · 00:30")
        val callsBefore = repo.recordsCalls.get()
        // 模拟从播放页返回：最后一次上报已落地（服务端进度推进），PlaybackEvents +1。
        repo.recordsResult = listOf(
            PlayRecord(
                itemId = "e2",
                title = "",
                sourceId = "s1",
                positionSeconds = 75,
                durationSeconds = 120,
            ),
        )
        repo.childrenByParent = mapOf(
            "s-1" to Page(
                items = listOf(
                    episode("e1", 1),
                    episode("e2", 2, progress = 0.625),
                    episode("e3", 3),
                ),
            ),
        )
        PlaybackEvents.notifyPlaybackClosed("e2")
        awaitUi { repo.recordsCalls.get() > callsBefore }
        awaitText("E2 · 01:15")
        compose.onNodeWithText("E2 · 00:30").assertDoesNotExist()
    }

    @Test
    fun `movie renders no episode strip`() {
        val repo = repoWithDetail()
        renderDetail(repo)
        awaitText("某片")
        compose.onNodeWithText("选集").assertDoesNotExist()
        compose.onNodeWithText("季").assertDoesNotExist()
    }

    // ------------------------------------------------------------ Trakt 入口

    @Test
    fun `trakt entry hidden when not logged in`() {
        // Trakt 账号没连接（Robolectric 缺省：token 存储为空）：控制行
        // 不渲染 Trakt 钮，播放 / 收藏 / 标记已看三钮照常。
        val repo = repoWithDetail()
        renderDetail(repo)
        awaitText("某片")
        compose.onNodeWithText("播放").assertExists()
        compose.onNodeWithText("收藏").assertExists()
        compose.onNodeWithText("标记已看").assertExists()
        compose.onNodeWithText("Trakt").assertDoesNotExist()
    }

    @Test
    fun `trakt entry shows when logged in`() {
        // 登录态整页依赖设备上的真实 token（JVM 种不进 Keystore），
        // 用 [DetailInfo] 的 traktLoggedIn 入参直证：登录时控制行
        // 渲染 Trakt 钮，切回未登录即撤下。
        val loggedIn = androidx.compose.runtime.mutableStateOf(true)
        compose.setContent {
            DvTheme(darkTheme = true) {
                DetailInfo(
                    modifier = Modifier,
                    d = detail(),
                    favorite = false,
                    onToggleFavorite = {},
                    watched = false,
                    onToggleWatched = {},
                    playDefaultId = itemId,
                    onPlay = {},
                    onOpenTrakt = {},
                    traktLoggedIn = loggedIn.value,
                )
            }
        }
        compose.onNodeWithText("Trakt").assertExists()
        compose.onNodeWithText("收藏").assertExists()
        loggedIn.value = false
        compose.waitForIdle()
        compose.onNodeWithText("Trakt").assertDoesNotExist()
        compose.onNodeWithText("收藏").assertExists()
    }

    /**
     * 观感证据：整页渲染进位图落盘（与手机侧布局测试同一落盘模式），设
     * `DV_EVIDENCE_DIR` 才导出，常规测试静默跳过——TV 盒子/模拟器不可用
     * 时的视觉审阅替代。
     */
    @Test
    fun `dump detail layout png for evidence when env set`() {
        val dir = System.getenv("DV_EVIDENCE_DIR") ?: return
        val repo = repoWithDetail(
            detail().copy(genres = listOf("剧情", "犯罪"), overview = "一段简介。"),
        ).apply {
            sourcesResult = listOf(
                ItemSource(
                    itemId = itemId,
                    sourceId = "s1",
                    sourceName = "红果",
                    resolution = "4K",
                    progress = 0.42,
                ),
                ItemSource(
                    itemId = "other",
                    sourceId = "s2",
                    sourceName = "飞牛私有云",
                    resolution = "1080p",
                ),
            )
        }
        var root: android.view.View? = null
        compose.setContent {
            val v = androidx.compose.ui.platform.LocalView.current
            androidx.compose.runtime.LaunchedEffect(v) { root = v }
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    Box {
                        TvDetailScreen(itemId, { _, _ -> }, {})
                        DvToastHost(
                            Modifier.align(Alignment.BottomCenter)
                                .padding(bottom = 56.dp),
                        )
                    }
                }
            }
        }
        awaitText("播放")
        compose.waitForIdle()
        val view = root ?: error("root view not captured")
        val image = android.graphics.Bitmap.createBitmap(
            view.width,
            view.height,
            android.graphics.Bitmap.Config.ARGB_8888,
        )
        view.draw(android.graphics.Canvas(image))
        java.io.File(dir, "tv-detail-layout.png").outputStream().use {
            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        assertTrue("证据位图不能是空图", image.width > 0 && image.height > 0)
    }
}
