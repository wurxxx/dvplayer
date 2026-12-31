package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.dvplayer.core.CoreException
import com.dvplayer.core.ItemSource
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page
import com.dvplayer.core.Person
import com.dvplayer.core.PlayRecord
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.ui.LocalRepo
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 详情页点播放必须立刻起播：起播不等待跨源版本发现（[DvRepository.detailVersions]
 * 会走 item_sources / 跨源搜索，可能很慢），也不能拿上一个目标（剧级 / 旧选集）
 * 残留的版本行给新目标解析版本。
 *
 * 回归场景：详情刚打开时点「播放」没反应——旧实现里 startPlay 在版本行未就绪
 * 时会重新 await 一次 detailVersions，按钮没有 loading 态，点击像被吞掉。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h1200dp")
class DetailPlayClickUiTest {

    @get:Rule
    val compose = createComposeRule()

    private class FakeRepo(context: Context) : DvRepository(context) {
        val details = mutableMapOf<String, MediaDetail>()
        val childPages = mutableMapOf<String, List<MediaItem>>()
        val versionRows = mutableMapOf<String, List<ItemSource>>()
        val versionGates = mutableMapOf<String, CompletableDeferred<List<ItemSource>>>()
        val versionCalls = mutableListOf<String>()
        val versionDone = mutableSetOf<String>()
        var peopleGate: CompletableDeferred<Unit>? = null

        override suspend fun detail(itemId: String): MediaDetail =
            details[itemId] ?: throw CoreException("没有夹具：$itemId")

        override suspend fun children(
            parentId: String,
            page: Int,
            pageSize: Int,
            query: ListQuery?,
        ): Page<MediaItem> {
            val items = childPages[parentId].orEmpty()
            return Page(items = items, total = items.size.toLong(), page = page, pageSize = pageSize)
        }

        override suspend fun records(): List<PlayRecord> = emptyList()

        override suspend fun people(itemId: String): List<Person> {
            peopleGate?.await()
            return emptyList()
        }

        override suspend fun detailVersions(
            itemId: String,
            currentOnly: Boolean,
            privateSessionSourceId: String?,
        ): List<ItemSource> {
            synchronized(versionCalls) { versionCalls += itemId }
            val rows = versionGates[itemId]?.await() ?: versionRows[itemId].orEmpty()
            synchronized(versionDone) { versionDone += itemId }
            return rows
        }
    }

    private fun awaitText(text: String) {
        val deadline = System.currentTimeMillis() + 30_000
        while (true) {
            compose.waitForIdle()
            if (compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()) return
            if (System.currentTimeMillis() >= deadline) {
                compose.onNodeWithText(text).assertExists()
            }
            Thread.sleep(25)
        }
    }

    private fun awaitCondition(desc: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (true) {
            compose.waitForIdle()
            if (condition()) return
            if (System.currentTimeMillis() >= deadline) error("等待条件超时：$desc")
            Thread.sleep(25)
        }
    }

    private fun render(repo: FakeRepo, itemId: String, played: MutableList<String>) {
        compose.setContent {
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    DetailScreen(
                        repo = repo,
                        itemId = itemId,
                        onBack = {},
                        onPlay = { id, _, _, _, _ -> played += id },
                        onOpenDetail = {},
                    )
                }
            }
        }
    }

    @Test
    fun `clicking play right after detail opens does not wait for slow version lookup`() {
        val repo = FakeRepo(RuntimeEnvironment.getApplication())
        val movieId = "play-click-movie"
        repo.details[movieId] = MediaDetail(id = movieId, title = "秒点电影", kind = "movie")
        // 跨源版本发现挂起不返回：起播不能等它。
        repo.versionGates[movieId] = CompletableDeferred()
        val played = mutableListOf<String>()
        render(repo, movieId, played)

        awaitText("秒点电影")
        compose.onNodeWithText("播放").performScrollTo().performClick()
        compose.waitForIdle()

        assertEquals(listOf(movieId), played)
    }

    @Test
    fun `clicking play on selected episode ignores stale version rows from series target`() {
        val repo = FakeRepo(RuntimeEnvironment.getApplication())
        val seriesId = "play-click-series"
        val e1 = "$seriesId-e1"
        repo.details[seriesId] = MediaDetail(id = seriesId, title = "秒点剧", kind = "series")
        repo.childPages[seriesId] = listOf(
            MediaItem(
                id = e1,
                title = "第1集",
                kind = "episode",
                sourceId = "s1",
                episodeNumber = 1,
            ),
        )
        // 剧级版本行先回来（itemId 是整部剧 id），选集版本行挂起：选集详情落地后
        // sources 里留着剧级旧行，起播不能拿它当选集版本，也不能等挂起的选集查询。
        repo.versionRows[seriesId] = listOf(
            ItemSource(itemId = seriesId, sourceId = "s1", sourceName = "源甲"),
        )
        repo.versionGates[e1] = CompletableDeferred()
        val peopleGate = CompletableDeferred<Unit>()
        repo.peopleGate = peopleGate
        val played = mutableListOf<String>()
        render(repo, seriesId, played)

        awaitText("秒点剧")
        // 等剧级版本行落地（sources 有旧行），再放行选集加载让选中集落定。
        awaitCondition("剧级版本行落地") {
            synchronized(repo.versionDone) { seriesId in repo.versionDone }
        }
        peopleGate.complete(Unit)
        awaitText("E1")
        awaitCondition("选集版本查询已发起") {
            synchronized(repo.versionCalls) { e1 in repo.versionCalls }
        }

        compose.onNodeWithText("播放").performScrollTo().performClick()
        compose.waitForIdle()

        assertEquals(listOf(e1), played)
    }

    @Test
    fun `clicking play with loaded version rows follows version preference`() {
        val repo = FakeRepo(RuntimeEnvironment.getApplication())
        val movieId = "play-click-versioned"
        val altId = "$movieId-alt"
        repo.details[movieId] = MediaDetail(id = movieId, title = "多版本电影", kind = "movie")
        val altRow = ItemSource(itemId = altId, sourceId = "s2", sourceName = "源乙")
        repo.versionRows[movieId] = listOf(
            ItemSource(itemId = movieId, sourceId = "s1", sourceName = "源甲"),
            altRow,
        )
        // 用户之前明确选过另一个版本：版本行已加载时应按记住的版本起播。
        repo.versionPrefs.remember("movie:title:多版本电影:0", altRow)
        val played = mutableListOf<String>()
        render(repo, movieId, played)

        awaitText("多版本电影")
        awaitText("源乙")
        compose.onNodeWithText("播放").performScrollTo().performClick()
        compose.waitForIdle()

        assertEquals(listOf(altId), played)
    }
}
