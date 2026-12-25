package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.CoreException
import com.dvplayer.core.FilterDefinition
import com.dvplayer.core.FilterOption
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.ui.LocalRepo
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 分类页自定义源 v2 筛选的 scoped 请求口径：
 * - 首屏按（sourceId, libraryId 作为 scope, 当前已选条件）取定义；
 * - 选中上游值变化重取定义，请求里带上已选条件；
 * - 新定义作废已失效的选中值，网格按裁剪后的条件重拉；
 * - 能力缺失 / 请求失败不阻断网格；
 * - 进详情返回不重取定义。
 *
 * 取数走测试替身注入（核心 JNI 在 JVM 不可用，与 [CategoryScreenRetentionUiTest]
 * 同一口径）。每个用例用独立的 sourceId / libraryId：状态缓存按（源, 库）寄存。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CategoryScreenScopedFiltersTest {

    @get:Rule
    val compose = createComposeRule()

    private class FakeRepo(context: Context) : DvRepository(context) {
        data class FilterCall(val sourceId: String, val scopeId: String, val query: ListQuery?)

        val filterCalls = mutableListOf<FilterCall>()
        var filterResult: List<FilterDefinition> = emptyList()
        var filterError: Boolean = false
        val itemQueries = mutableListOf<ListQuery?>()

        override suspend fun customFiltersScoped(
            sourceId: String,
            scopeId: String,
            query: ListQuery?,
        ): List<FilterDefinition> {
            filterCalls += FilterCall(sourceId, scopeId, query)
            if (filterError) throw CoreException("unsupported_protocol: filters")
            return filterResult
        }

        override suspend fun items(
            libraryId: String,
            page: Int,
            pageSize: Int,
            query: ListQuery?,
        ): Page<MediaItem> {
            itemQueries += query
            return Page(
                items = listOf(
                    MediaItem(id = "it-1", title = "条目1", kind = "movie", sourceId = libraryId),
                ),
                total = 1,
                page = page,
                pageSize = pageSize,
                hasMore = false,
            )
        }
    }

    private fun customRepo(sourceId: String): FakeRepo {
        val repo = FakeRepo(RuntimeEnvironment.getApplication())
        repo.addSource(SourceConfig(id = sourceId, name = "custom", kind = "custom", base = "http://x"))
        return repo
    }

    private fun setScreen(repo: FakeRepo, sourceId: String) {
        compose.setContent {
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    CategoryScreen(
                        repo = repo,
                        sourceId = sourceId,
                        libraryId = "$sourceId:lib-1",
                        title = "测试库",
                        onBack = {},
                        onOpenDetail = {},
                    )
                }
            }
        }
    }

    private fun genreFilter(vararg values: String) = FilterDefinition(
        key = "genre",
        label = "题材",
        options = values.map { FilterOption(it, it) },
    )

    @Test
    fun `first screen requests scoped filters with library scope`() {
        val repo = customRepo("src-scope")
        repo.filterResult = listOf(genreFilter("drama"))
        setScreen(repo, "src-scope")
        compose.waitForIdle()

        assertEquals(1, repo.filterCalls.size)
        val call = repo.filterCalls.single()
        assertEquals("src-scope", call.sourceId)
        assertEquals("src-scope:lib-1", call.scopeId)
        assertEquals(emptyMap<String, JsonElement>(), call.query?.filters)
        // 定义渲染成筛选项。
        compose.onNodeWithText("题材 · drama").assertExists()
    }

    @Test
    fun `selecting an upstream value refreshes definitions with current filters`() {
        val repo = customRepo("src-upstream")
        val year = FilterDefinition(
            key = "year",
            label = "年份",
            dependsOn = "genre",
            options = listOf(FilterOption("2024", "2024"), FilterOption("2023", "2023")),
        )
        repo.filterResult = listOf(genreFilter("drama", "comedy"), year)
        setScreen(repo, "src-upstream")
        compose.waitForIdle()
        assertEquals(1, repo.filterCalls.size)

        // 源按「已选题材」收窄年份选项；选中上游值后重取定义。
        repo.filterResult = listOf(
            genreFilter("drama", "comedy"),
            year.copy(options = listOf(FilterOption("2024", "2024"))),
        )
        compose.onNodeWithText("题材 · drama").performClick()
        compose.waitForIdle()

        assertEquals(2, repo.filterCalls.size)
        val call = repo.filterCalls.last()
        assertEquals("src-upstream:lib-1", call.scopeId)
        assertEquals(JsonPrimitive("drama"), call.query?.filters?.get("genre"))
        // 网格也按新选中值重拉。
        assertEquals(JsonPrimitive("drama"), repo.itemQueries.last()?.filters?.get("genre"))
    }

    @Test
    fun `definitions refresh drops selections they no longer offer`() {
        val repo = customRepo("src-prune")
        // year 依赖 genre：genre 是上游键，选中它才会触发定义重取。
        val year = FilterDefinition(
            key = "year",
            label = "年份",
            dependsOn = "genre",
            options = listOf(FilterOption("2024", "2024")),
        )
        repo.filterResult = listOf(genreFilter("drama", "comedy"), year)
        setScreen(repo, "src-prune")
        compose.waitForIdle()

        // 源对「已选 drama」的 scoped 查询不再返回 drama 选项。
        repo.filterResult = listOf(genreFilter("comedy"), year)
        compose.onNodeWithText("题材 · drama").performClick()
        compose.waitForIdle()

        // 选中值被新定义裁掉：最终网格请求不带 genre 条件，定义请求收敛不再重试。
        val lastQuery = repo.itemQueries.last()
        assertTrue(lastQuery?.filters?.containsKey("genre") != true)
        assertEquals(3, repo.filterCalls.size)
        assertEquals(emptyMap<String, JsonElement>(), repo.filterCalls.last().query?.filters)
    }

    @Test
    fun `filter capability failure keeps the grid working`() {
        val repo = customRepo("src-fail")
        repo.filterError = true
        setScreen(repo, "src-fail")
        compose.waitForIdle()

        compose.onNodeWithText("条目1").assertExists()
        assertEquals(1, repo.filterCalls.size)
        assertEquals(1, repo.itemQueries.size)
    }

    @Test
    fun `returning from detail does not refetch filter definitions`() {
        val repo = customRepo("src-return")
        repo.filterResult = listOf(genreFilter("drama"))
        var showing by mutableStateOf(true)
        compose.setContent {
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    if (showing) {
                        CategoryScreen(
                            repo = repo,
                            sourceId = "src-return",
                            libraryId = "src-return:lib-1",
                            title = "测试库",
                            onBack = {},
                            onOpenDetail = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        assertEquals(1, repo.filterCalls.size)

        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()

        assertEquals(1, repo.filterCalls.size)
        compose.onNodeWithText("题材 · drama").assertExists()
    }

    // ---------------------------------------------------------------- 选中值裁剪（纯函数）

    @Test
    fun `retain drops keys and values missing from new definitions`() {
        val definitions = listOf(
            genreFilter("drama"),
            FilterDefinition(key = "tag", label = "标签"),
        )
        val current = mapOf(
            "genre" to listOf("drama", "comedy"),
            "year" to listOf("2024"),
            "tag" to listOf("x"),
        )
        // genre 只保留仍在选项里的 drama；year 整键移除；tag 选项为空 → 选中失效。
        assertEquals(
            mapOf("genre" to listOf("drama")),
            retainValidFilterSelection(current, definitions),
        )
    }

    @Test
    fun `retain clears downstream chain when upstream key disappears`() {
        val definitions = listOf(
            FilterDefinition(
                key = "year",
                label = "年份",
                dependsOn = "genre",
                options = listOf(FilterOption("2024", "2024")),
            ),
        )
        val current = mapOf("genre" to listOf("drama"), "year" to listOf("2024"))
        assertEquals(
            emptyMap<String, List<String>>(),
            retainValidFilterSelection(current, definitions),
        )
    }

    @Test
    fun `retain is idempotent and keeps valid selections`() {
        val definitions = listOf(
            genreFilter("drama"),
            FilterDefinition(
                key = "year",
                label = "年份",
                dependsOn = "genre",
                options = listOf(FilterOption("2024", "2024")),
            ),
        )
        val current = mapOf("genre" to listOf("drama"), "year" to listOf("2024"))
        val once = retainValidFilterSelection(current, definitions)
        assertEquals(current, once)
        assertEquals(once, retainValidFilterSelection(once, definitions))
        assertEquals(
            emptyMap<String, List<String>>(),
            retainValidFilterSelection(emptyMap(), definitions),
        )
    }
}
