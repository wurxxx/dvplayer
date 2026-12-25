package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.ui.LocalRepo
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.IOException

/**
 * 分类页（库内宫格）无限滚动：滚动接近底部自动取下一页；
 * in-flight 去重；末页停止；自动加载失败后手动「加载更多」兜底。
 *
 * 取数走 [FakeRepo] 注入（核心 JNI 在 JVM 不可用，与
 * [CategoryScreenRetentionUiTest] 同一注入口径）。每个用例用独立的
 * sourceId / libraryId：状态缓存按（源, 库）寄存，避免用例之间串状态。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CategoryScreenAutoLoadUiTest {

    @get:Rule
    val compose = createComposeRule()

    /**
     * 取数替身：记录每次请求的页码；第 2 页是末页（hasMore=false）。
     * [failFirstPages] 里的页码首次请求抛错（模拟网络断一次）；
     * [gate] 非空时第 2 页及以后挂在门上，模拟在飞请求。
     */
    private class FakeRepo(
        context: Context,
        private val failFirstPages: MutableSet<Int> = mutableSetOf(),
        private val gate: CompletableDeferred<Unit>? = null,
    ) : DvRepository(context) {
        val requests = mutableListOf<Int>()

        override suspend fun items(
            libraryId: String,
            page: Int,
            pageSize: Int,
            query: ListQuery?,
        ): Page<MediaItem> {
            requests += page
            if (page in failFirstPages && failFirstPages.remove(page)) {
                throw IOException("网络断开")
            }
            if (page > 1) gate?.await()
            return Page(
                items = (1..pageSize).map {
                    MediaItem(
                        id = "$libraryId-$page-$it",
                        title = "条目${page}-$it",
                        kind = "movie",
                        sourceId = "src",
                    )
                },
                total = 200,
                page = page,
                pageSize = pageSize,
                hasMore = page < 2,
            )
        }
    }

    private fun render(repo: FakeRepo, sourceId: String, libraryId: String) {
        compose.setContent {
            DvTheme(darkTheme = true) {
                // PosterCard 的图加载读 LocalRepo，测试里必须提供（同留存测试口径）。
                CompositionLocalProvider(LocalRepo provides repo) {
                    CategoryScreen(
                        repo = repo,
                        sourceId = sourceId,
                        libraryId = libraryId,
                        title = "测试库",
                        onBack = {},
                        onOpenDetail = {},
                    )
                }
            }
        }
    }

    /** 把网格滚到文本进视口（lazy 容器里未组合的节点也能滚到）。 */
    private fun scrollToNode(text: String) {
        compose.onNodeWithTag("category-grid").performScrollToNode(hasText(text))
    }

    private fun awaitCondition(desc: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (true) {
            compose.waitForIdle()
            if (condition()) return
            if (System.currentTimeMillis() >= deadline) fail("等待条件超时：$desc")
            Thread.sleep(25)
        }
    }

    @Test
    fun `scrolling near the bottom auto-loads the next page`() {
        val repo = FakeRepo(RuntimeEnvironment.getApplication())
        render(repo, "src-auto", "lib-auto")
        compose.waitForIdle()
        assertEquals(listOf(1), repo.requests)

        // 滚到首页底部 → 自动取第 2 页。
        scrollToNode("条目1-60")
        awaitCondition("第 2 页自动加载") { repo.requests == listOf(1, 2) }
    }

    @Test
    fun `last page stops further auto-loads`() {
        val repo = FakeRepo(RuntimeEnvironment.getApplication())
        render(repo, "src-last", "lib-last")
        compose.waitForIdle()

        // 先滚到首页底部，让第 2 页（末页）自动加载。
        scrollToNode("条目1-60")
        awaitCondition("第 2 页自动加载") { repo.requests == listOf(1, 2) }

        // 再滚到末页底部：hasMore=false，不应再有第 3 页请求。
        scrollToNode("条目2-60")
        compose.waitForIdle()
        Thread.sleep(500)
        compose.waitForIdle()
        assertEquals(listOf(1, 2), repo.requests)
    }

    @Test
    fun `in-flight load is not requested twice`() {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeRepo(RuntimeEnvironment.getApplication(), gate = gate)
        render(repo, "src-flight", "lib-flight")
        compose.waitForIdle()

        // 滚到首页底部：第 2 页进入在飞（挂在门上）。
        scrollToNode("条目1-60")
        awaitCondition("第 2 页请求发出") { repo.requests == listOf(1, 2) }

        // 在飞期间 effect 被反复唤醒，也不应把同一页再发一遍。
        compose.waitForIdle()
        Thread.sleep(300)
        compose.waitForIdle()
        assertEquals(listOf(1, 2), repo.requests)

        gate.complete(Unit)
        compose.waitForIdle()
        assertEquals(listOf(1, 2), repo.requests)
    }

    @Test
    fun `re-entering the library clears a stuck loading flag and paging recovers`() {
        val repo = FakeRepo(
            RuntimeEnvironment.getApplication(),
            failFirstPages = mutableSetOf(2),
        )
        // 预置「卡死」状态：loading=true 模拟协程启动前被取消的帧级时序；
        // 首屏指纹与观看修订命中快路径（重进不重拉首屏）。
        val stuck = CategoryState().apply {
            items = (1..60).map {
                MediaItem(id = "stuck-$it", title = "条目1-$it", kind = "movie", sourceId = "src")
            }
            total = 200
            page = 1
            hasMore = true
            loadedKey = "全部|||added|true"
            watchedRevision = repo.watchedRevision
            loading = true
        }
        categoryStates["src-reenter/lib-reenter"] = stuck
        render(repo, "src-reenter", "lib-reenter")
        compose.waitForIdle()
        // 快路径早退不重拉首屏；卡死标记在重进组合时复位。
        assertEquals(emptyList<Int>(), repo.requests)
        assertFalse(stuck.loading)

        // 滚到底部 → 自动加载恢复可用：请求第 2 页（首次失败）。
        scrollToNode("条目1-60")
        awaitCondition("重进后自动加载可用") { repo.requests == listOf(2) }
        Thread.sleep(600)
        compose.waitForIdle()
        assertEquals(listOf(2), repo.requests)

        // 手动入口恢复可用：点「加载更多」重试第 2 页成功。
        scrollToNode("加载更多")
        compose.onNodeWithText("加载更多").performClick()
        awaitCondition("重进后手动重试可用") { repo.requests == listOf(2, 2) }
    }

    @Test
    fun `failed auto-load stops retrying and manual entry still works`() {
        val repo = FakeRepo(
            RuntimeEnvironment.getApplication(),
            failFirstPages = mutableSetOf(2),
        )
        render(repo, "src-fail", "lib-fail")
        compose.waitForIdle()

        // 自动取第 2 页失败：停止自动重试，不在底部空转。
        scrollToNode("条目1-60")
        awaitCondition("第 2 页自动失败") { repo.requests == listOf(1, 2) }
        Thread.sleep(600)
        compose.waitForIdle()
        assertEquals(listOf(1, 2), repo.requests)

        // 手动入口还在：滚到底部点「加载更多」，重试第 2 页成功。
        scrollToNode("加载更多")
        compose.onNodeWithText("加载更多").performClick()
        awaitCondition("手动重试成功") { repo.requests == listOf(1, 2, 2) }
    }
}