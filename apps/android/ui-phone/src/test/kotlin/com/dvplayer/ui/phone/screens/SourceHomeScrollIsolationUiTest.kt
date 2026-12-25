package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.Page
import com.dvplayer.core.PlayRecord
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.data.HomeLibraryPrefs
import com.dvplayer.ui.phone.ui.LocalRepo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 首页与库清单页（myMediaMode）的滚动状态隔离。
 *
 * 两段画面在页面栈里先后进出组合，过渡期间若共用同一个 LazyListState，
 * 退场画面的排版 / 滚动账目会污染回到场的画面：回到首页后滚动链断到下一次
 * 数据驱动重排版为止，表现为短暂不能上下滑动。这里用「滚首页 → 进清单滚到底
 * → 回首页」验证首页滚动位置不被清单页带走（共用状态时清单的滚动量会把首页
 * 顶到别的窗口，断言失败）。
 *
 * 库清单走 [DvRepository.libraryOf] 覆写注入（核心 JNI 在 JVM 不可用，与
 * [MyMediaRetentionUiTest] 同一注入口径）。用例用独立 sourceId：状态缓存按源
 * 寄存，避免用例之间互相串状态。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class SourceHomeScrollIsolationUiTest {

    @get:Rule
    val compose = createComposeRule()

    /** 纵向可滚动节点：首页 / 清单的外层 LazyColumn（横向 LazyRow 不带纵轴语义）。 */
    private val verticalScrollable = SemanticsMatcher("vertical scrollable") { node ->
        SemanticsProperties.VerticalScrollAxisRange in node.config
    }

    /** 取数替身：固定库数 + 每库固定条目；不碰核心。 */
    private class FakeRepo(context: Context, private val libraryCount: Int) : DvRepository(context) {
        var sourceId: String = ""

        override fun libraryOf(sourceId: String): List<MediaLibrary> =
            if (sourceId == this.sourceId) {
                (1..libraryCount).map {
                    MediaLibrary(id = "$sourceId-lib$it", title = "库$it", sourceId = sourceId)
                }
            } else {
                emptyList()
            }

        override suspend fun items(
            libraryId: String,
            page: Int,
            pageSize: Int,
            query: ListQuery?,
        ): Page<MediaItem> = Page(
            items = (1..pageSize).map {
                MediaItem(id = "$libraryId-i$it", title = "条目$it", kind = "movie", sourceId = sourceId)
            },
            total = pageSize.toLong(),
        )

        override suspend fun detail(itemId: String): MediaDetail =
            throw IllegalStateException("替身不提供详情")

        override suspend fun records(): List<PlayRecord> = emptyList()

        override suspend fun bitmap(
            path: String?,
            targetWidth: Int,
            cacheNamespace: String,
        ): android.graphics.Bitmap? = null
    }

    private var myMediaMode by mutableStateOf(false)

    private fun render(repo: FakeRepo, prefs: HomeLibraryPrefs) {
        compose.setContent {
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    SourceHomeScreen(
                        repo = repo,
                        sourceId = repo.sourceId,
                        homePrefs = prefs,
                        onOpenCategory = { _, _ -> },
                        onOpenDetail = {},
                        onOpenSwitcher = {},
                        onOpenMyMedia = {},
                        onOpenWatch = {},
                        myMediaMode = myMediaMode,
                        onBack = {},
                    )
                }
            }
        }
    }

    @Test
    fun `wall scroll keeps home scroll position`() {
        val context = RuntimeEnvironment.getApplication()
        // 16 个库：清单页全量渲染（八行两列够长可滚）；首页每库一行只取前 8 个
        // 库拉数据（loadSourceHome 的 take(8)），最后一行是「库8」。
        val repo = FakeRepo(context, 16).also { it.sourceId = "src-scroll-iso" }
        val prefs = HomeLibraryPrefs(context)
        render(repo, prefs)
        compose.waitForIdle()
        awaitText(compose, "我的媒体")

        // 首页滚到最后一个库行，让「库8」的栏头进视口。
        compose.onNode(verticalScrollable).performScrollToNode(hasText("库8"))
        awaitText(compose, "库8")
        compose.onNodeWithText("库8").assertIsDisplayed()

        // 进库清单页（首页离开组合），清单滚到底（最后一行是「库15 / 库16」）。
        myMediaMode = true
        compose.waitForIdle()
        awaitText(compose, "16 个媒体库")
        compose.onNode(verticalScrollable).performScrollToNode(hasText("库16"))
        compose.waitForIdle()

        // 回首页：滚动位置应停在刚才离开的地方（「库8」仍可见）。
        // 共用 LazyListState 时首页会被清单的滚动量顶到别的窗口，这里失败。
        myMediaMode = false
        compose.waitForIdle()
        compose.onNodeWithText("库8").assertIsDisplayed()
    }
}