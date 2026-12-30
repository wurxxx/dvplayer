package com.dvplayer.ui.tv

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.onAllNodesWithText
import com.dvplayer.core.PlayRecord
import com.dvplayer.data.HomeFeed
import com.dvplayer.data.TvSourcePrefs
import com.dvplayer.design.DvTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * TV 首页「继续观看」行在源增删后不自愈的竞态回归。
 *
 * 断点：删除源先同步 bump sourcesRevision，整表重连却是异步的——修订号变化
 * 立刻触发的那次重拉撞上正在重建的空 hub（records 返回空、行卡「暂无内容」），
 * 重连结束后 ready / sourcesRevision / activeSourceId 都不再变化，没有触发点
 * 再拉一轮，行卡死到下次启动。添加源是同一断点（单源重连结束后无触发点重拉），
 * 表现为陈旧非空。修复把 connecting / reconnecting 接进 [TvHomeFeedEffect] 的
 * 重拉 keys，本测试钉住「重连结束后再拉一轮」的时序。
 *
 * 取数走 [FakeDvRepo]：connecting / reconnecting 的起止在 JVM 上跑不出真
 * connect / reconnect 的可观察中间态（绑核心 hub、JNI 不可用），由测试替身的
 * [FakeDvRepo.simulateConnecting] / [FakeDvRepo.simulateReconnecting] 模拟；
 * 重拉接线本身组合的是真的 [TvHomeFeedEffect]。加载管线跑在后台线程，落点
 * 时机用 [awaitUi] 收敛。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvHomeFeedRaceTest : TvScreenTestBase() {

    @Before
    fun setUp() {
        clearTvTestState(context)
        blockNetworkFast()
    }

    private fun playRecord(itemId: String, title: String, sourceId: String) = PlayRecord(
        itemId = itemId,
        title = title,
        sourceId = sourceId,
        positionSeconds = 300,
        durationSeconds = 1200,
    )

    /** 「继续观看」行的卡片 id 列表（行流式填充，可能尚在加载）。 */
    private fun resumeCards(feed: HomeFeed): List<String> =
        feed.rows.firstOrNull { it.key == "resume" }?.cards?.map { it.itemId }.orEmpty()

    private fun render(repo: FakeDvRepo, feed: HomeFeed, sourcePrefs: TvSourcePrefs) {
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvHomeFeedEffect(repo, sourcePrefs, feed)
                    HomeScreen(feed, {}, {}, {}, FocusRequester())
                }
            }
        }
        settle()
    }

    @Test
    fun `删除源后整表重连结束，继续观看行自愈`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            seedSource("s2", "源二")
            markConnected("s1")
            markConnected("s2")
            recordsResult = listOf(playRecord("s1:r1", "旧源续播", "s1"))
            makeReady()
        }
        val sourcePrefs = TvSourcePrefs(context)
        val feed = HomeFeed(repo) { sourcePrefs.activeSourceId.ifBlank { null } }
        render(repo, feed, sourcePrefs)
        // 首拉：续播行有 s1 的记录。
        awaitUi { resumeCards(feed).contains("s1:r1") }

        // 删除 s1：sourcesRevision 变化立刻重拉；此时整表重连进行中、hub 正在
        // 重建，records 返回空——行暂时空（竞态断点现场）。
        repo.removeSource("s1")
        repo.recordsResult = emptyList()
        awaitUi { resumeCards(feed).isEmpty() }
        // 用户可见症状：两行都空文案（修复前这里会一直停住）。
        assertEquals(
            2,
            compose.onAllNodesWithText("暂无内容").fetchSemanticsNodes().size,
        )

        // 整表重连开始 → 结束：connecting 两次翻转各触发一次重拉，结束后的
        // 那次打在重建完成的 hub 上（records 已恢复）。
        repo.simulateConnecting(true)
        settle()
        repo.recordsResult = listOf(playRecord("s2:r2", "重连后续播", "s2"))
        repo.simulateConnecting(false)

        // 行自愈：续播行重新有内容。
        awaitUi { resumeCards(feed).contains("s2:r2") }
        assertTrue(
            "重连开始 / 结束应各触发一次重拉（records 至少被拉 3 次）",
            repo.recordsCalls.get() >= 3,
        )
        // UI 口径：自愈后的卡标题上屏。
        assertTrue(
            compose.onAllNodesWithText("重连后续播").fetchSemanticsNodes().isNotEmpty(),
        )
    }

    @Test
    fun `添加源后单源重连结束，行补齐新源内容`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            recordsResult = listOf(playRecord("s1:r1", "旧源续播", "s1"))
            makeReady()
        }
        val sourcePrefs = TvSourcePrefs(context)
        val feed = HomeFeed(repo) { sourcePrefs.activeSourceId.ifBlank { null } }
        render(repo, feed, sourcePrefs)
        awaitUi { resumeCards(feed).contains("s1:r1") }

        // 添加 s2：sourcesRevision 变化重拉；新源还在重连、hub 里没有它的内容，
        // 行保持旧内容（陈旧非空——与删除流的空行同一断点）。
        repo.seedSource("s2", "源二")
        // 单源重连开始 → 结束：reconnecting 两次翻转触发重拉；结束后新源已连上，
        // records 带出它的续播记录。
        repo.simulateReconnecting(setOf("s2"))
        settle()
        repo.markConnected("s2")
        repo.recordsResult = listOf(
            playRecord("s1:r1", "旧源续播", "s1"),
            playRecord("s2:r2", "重连后续播", "s2"),
        )
        repo.simulateReconnecting(emptySet())

        // 行补齐新源内容，不再停在陈旧状态。
        awaitUi { resumeCards(feed).contains("s2:r2") }
        assertTrue(
            "重连开始 / 结束应各触发一次重拉（records 至少被拉 3 次）",
            repo.recordsCalls.get() >= 3,
        )
    }
}