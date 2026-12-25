package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.dvplayer.core.DiscoveryResult
import com.dvplayer.core.MediaItem
import com.dvplayer.core.SearchMeta
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.DvRepository
import com.dvplayer.data.SearchPrefs
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.ui.LocalRepo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 搜索范围切换的回归：范围 chip 与实际发出的 discover 参数必须严格一致。
 *
 * 覆盖的契约：
 * - 选单源 → 切回「所有媒体库」：必须重新发起 sources / libraries 都为空的
 *   全量搜索，chip 同步回到「范围：所有媒体库」；
 * - 单源在飞时切范围：旧范围的迟到结果不得覆盖新范围的结果（世代号口径）；
 * - 全部范围下单源失败：部分结果照常展示，失败源只出自己的行内提示；
 * - 全部范围零命中且单源失败：主消息仍是「没有找到」，失败源行内提示，
 *   不得整屏只剩失败报错（否则与「范围仍停在旧单源」无法区分）。
 *
 * 取数走 [FakeRepo] 的 discover 覆写（JVM 上 JNI 不可用），调用参数落
 * [RequestGate] 的 payload；防抖窗口用 mainClock 显式跨过。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class SearchScopeSwitchUiTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var context: Context
    private lateinit var searchPrefs: SearchPrefs

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        searchPrefs = SearchPrefs(context)
    }

    /** discover 取数替身：调用参数序列化进 [gate]，返回 / 抛错可控。 */
    private class FakeRepo(context: Context) : DvRepository(context) {
        val gate = RequestGate()
        var result: DiscoveryResult = DiscoveryResult()
        var error: Throwable? = null

        /** 非空时 discover 挂起到 complete（模拟慢源，钉竞态）。 */
        var hold: CompletableDeferred<Unit>? = null

        override suspend fun discover(
            query: String,
            sources: List<String>,
            libraries: List<String>,
            offset: Int,
            limit: Int,
            filters: Map<String, JsonElement>,
            sort: String?,
            descending: Boolean,
            cursor: String?,
        ): DiscoveryResult {
            gate.record("q=$query|sources=$sources|libs=$libraries")
            hold?.await()
            error?.let { throw it }
            return result
        }

        fun seed(id: String, name: String) {
            addSource(SourceConfig(id = id, name = name, kind = "plex", base = "http://127.0.0.1:8096"))
        }
    }

    private val editableField = SemanticsMatcher("editable text field") { node ->
        SemanticsProperties.EditableText in node.config
    }

    private fun render(repo: DvRepository) {
        compose.setContent {
            CompositionLocalProvider(LocalRepo provides repo) {
                DvTheme(darkTheme = true) {
                    SearchScreen(repo = repo, search = searchPrefs, onOpenDetail = {})
                }
            }
        }
        compose.waitForIdle()
    }

    /** 敲入查询词并跨过 280ms 防抖窗口，等一轮 discover 落账。 */
    private fun typeAndSearch(word: String) {
        compose.onNode(editableField).performTextInput(word)
        compose.mainClock.advanceTimeBy(350)
        compose.waitForIdle()
    }

    /** 打开范围弹层并点选一个按钮，然后关闭弹层；跨过防抖窗口让重搜落账。 */
    private fun pickScope(buttonText: String) {
        compose.onNodeWithText("范围：", substring = true).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(buttonText).performClick()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(350)
        compose.waitForIdle()
        compose.onNodeWithText("关闭").performClick()
        compose.waitForIdle()
    }

    @Test
    fun `switching scope back to all re-issues a full search`() {
        val repo = FakeRepo(context).apply {
            seed("s-hongguo", "红果")
            seed("s-other", "另一源")
        }
        render(repo)

        // 初始即全部范围：敲词后第一轮 discover 必须不带任何源限定。
        typeAndSearch("沙丘")
        assertTrue(
            "全部范围的首轮搜索应不带源限定",
            repo.gate.awaitPayload(compose, { it == "q=沙丘|sources=[]|libs=[]" }),
        )

        // 选单源：discover 带且只带该源。
        pickScope("整个源 · 红果")
        assertTrue(
            "单源范围的搜索应只带该源",
            repo.gate.awaitPayload(compose, { it == "q=沙丘|sources=[s-hongguo]|libs=[]" }),
        )

        // 切回全部：必须重新发起全量搜索——这是复现路径的核心断言。
        compose.onNodeWithText("范围：红果").assertExists()
        pickScope("所有媒体库")
        assertTrue(
            "切回全部后必须重新发起 sources/libraries 皆空的全量搜索",
            repo.gate.awaitPayload(compose, { it == "q=沙丘|sources=[]|libs=[]" }),
        )
        // chip 显示与实际 scope 严格一致。
        compose.onNodeWithText("范围：所有媒体库").assertExists()
    }

    @Test
    fun `late result of the old scope never overwrites the new scope`() {
        val repo = FakeRepo(context).apply {
            seed("s-hongguo", "红果")
            seed("s-other", "另一源")
        }
        render(repo)
        typeAndSearch("沙丘")
        assertTrue(repo.gate.awaitPayload(compose, { it == "q=沙丘|sources=[]|libs=[]" }))

        // 单源搜索挂起在飞：旧请求的响应故意晚到。
        val hold = CompletableDeferred<Unit>()
        repo.hold = hold
        repo.result = DiscoveryResult(
            items = listOf(MediaItem(id = "s-hongguo:m1", title = "红果独占结果", kind = "movie", sourceId = "s-hongguo")),
        )
        pickScope("整个源 · 红果")
        compose.mainClock.advanceTimeBy(350)
        compose.waitForIdle()
        assertTrue(repo.gate.awaitPayload(compose, { it == "q=沙丘|sources=[s-hongguo]|libs=[]" }))

        // 旧请求还挂着就切回全部：新一轮全量搜索立即返回别的源的结果。
        repo.hold = null
        repo.result = DiscoveryResult(
            items = listOf(MediaItem(id = "s-other:m2", title = "另一源结果", kind = "movie", sourceId = "s-other")),
        )
        pickScope("所有媒体库")
        compose.mainClock.advanceTimeBy(350)
        compose.waitForIdle()
        assertTrue(repo.gate.awaitPayload(compose, { it == "q=沙丘|sources=[]|libs=[]" }))

        // 放旧请求进来：它的迟到结果不得顶掉新范围的结果。
        hold.complete(Unit)
        compose.mainClock.advanceTimeBy(350)
        compose.waitForIdle()
        compose.onNodeWithText("另一源结果").assertExists()
        compose.onNodeWithText("红果独占结果").assertDoesNotExist()
        compose.onNodeWithText("范围：所有媒体库").assertExists()
    }

    @Test
    fun `switching back to all before typing searches every source`() {
        val repo = FakeRepo(context).apply {
            seed("s-hongguo", "红果")
            seed("s-other", "另一源")
        }
        render(repo)

        // 选单源（空词）：进入该源的浏览态。
        pickScope("整个源 · 红果")
        assertTrue(
            "空词单源应浏览该源",
            repo.gate.awaitPayload(compose, { it == "q=|sources=[s-hongguo]|libs=[]" }),
        )

        // 切回全部（空词）：不发搜索只复位，chip 回到全部。
        compose.onNodeWithText("范围：红果").assertExists()
        pickScope("所有媒体库")
        compose.onNodeWithText("范围：所有媒体库").assertExists()

        // 这时才输入关键词：第一轮搜索必须是全量（复现路径的原始顺序）。
        typeAndSearch("沙丘")
        assertTrue(
            "切回全部后再输入关键词必须发起全量搜索",
            repo.gate.awaitPayload(compose, { it == "q=沙丘|sources=[]|libs=[]" }),
        )
    }

    @Test
    fun `empty search shows partial index coverage without claiming a result count`() {
        val repo = FakeRepo(context).apply {
            seed("s-index", "示例源")
            result = DiscoveryResult(
                meta = SearchMeta(indexedCount = 7, totalCount = 20, indexing = true, degraded = true),
            )
        }
        render(repo)
        typeAndSearch("pending")
        awaitText(compose, "已索引 7 / 20 · 正在更新索引 · 搜索结果可能不完整")
        compose.onNodeWithText("没有找到「pending」").assertExists()
        compose.onNodeWithText("7 个结果").assertDoesNotExist()
    }

    @Test
    fun `single source failure annotates instead of masking the no-results message`() {
        val repo = FakeRepo(context).apply {
            seed("s-hongguo", "红果")
            seed("s-other", "另一源")
            // 全部范围：所有源零命中、红果失败——复现截图的状态。
            result = DiscoveryResult(errors = listOf("红果：暂时无法读取，请重试"))
        }
        render(repo)
        typeAndSearch("zzzqqq")
        assertTrue(repo.gate.awaitPayload(compose, { it == "q=zzzqqq|sources=[]|libs=[]" }))

        // 主消息仍是搜索结论（搜遍了全部没找到），失败源只作行内提示；
        // 若失败顶替主消息（旧行为），「没有找到」断言失败。
        compose.onNodeWithText("没有找到「zzzqqq」").assertExists()
        compose.onNodeWithText("红果：暂时无法读取，请重试").assertExists()
    }

    @Test
    fun `all-scope search keeps partial results when one source fails`() {
        val repo = FakeRepo(context).apply {
            seed("s-hongguo", "红果")
            seed("s-other", "另一源")
            // 全部范围：另一源出结果，红果失败只进 errors（核心口径）。
            result = DiscoveryResult(
                items = listOf(MediaItem(id = "s-other:m2", title = "另一源结果", kind = "movie", sourceId = "s-other")),
                errors = listOf("红果：暂时无法读取，请重试"),
            )
        }
        render(repo)
        typeAndSearch("沙丘")
        assertTrue(repo.gate.awaitPayload(compose, { it == "q=沙丘|sources=[]|libs=[]" }))

        // 部分结果照常上屏，失败源的行内提示同屏但不掩盖结果。
        compose.onNodeWithText("1 个结果").assertExists()
        compose.onNodeWithText("另一源结果").assertExists()
        compose.onNodeWithText("红果：暂时无法读取，请重试").assertExists()
    }
}