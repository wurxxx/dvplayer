package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.PlayRecord
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.ui.LocalRepo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 观看页记录卡的删除交互：右上角垃圾桶 → 二次确认 → 走核心
 * [DvRepository.removeRecord]（播放单元口径）。覆盖确认前不删、确认后
 * 摘卡、取消保留、失败保留四态（核心 JNI 在 JVM 不可用，取数与删除
 * 都走 [FakeRepo] 覆写注入）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class WatchRemoveRecordUiTest {

    @get:Rule
    val compose = createComposeRule()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private class FakeRepo(context: Context) : DvRepository(context) {
        var recordsResult: List<PlayRecord> = emptyList()
        val removedRecordIds = mutableListOf<String>()
        var removeError: Throwable? = null

        override suspend fun records(): List<PlayRecord> = recordsResult

        override suspend fun removeRecord(itemId: String) {
            removedRecordIds += itemId
            removeError?.let { throw it }
        }
    }

    private fun record(itemId: String, title: String) = PlayRecord(
        itemId = itemId,
        title = title,
        sourceId = "s1",
        positionSeconds = 300,
        durationSeconds = 1200,
    )

    private fun render(repo: FakeRepo, onPlay: (String, String?, String?) -> Unit = { _, _, _ -> }) {
        compose.setContent {
            // WideCard 的 RemoteImage 经 LocalRepo 取图；不注入会在组合期抛
            // 「DvRepository 未提供」。记录无海报路径，取图不会真发起。
            CompositionLocalProvider(LocalRepo provides repo) {
                DvTheme(darkTheme = true) {
                    WatchScreen(repo, onPlay = onPlay, onOpenDetail = {})
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `trash button opens confirm dialog without deleting`() {
        val repo = FakeRepo(context).apply {
            recordsResult = listOf(record("s1:1", "追到一半的片"))
        }
        render(repo)
        compose.onNodeWithContentDescription("删除观看记录").performClick()
        // 二次确认先拦住：弹层出现，记录还在，核心没被调用。
        compose.onNodeWithText("移除这条观看记录？").assertExists()
        compose.onNodeWithText("追到一半的片").assertExists()
        assertEquals(emptyList<String>(), repo.removedRecordIds)
    }

    @Test
    fun `confirm removes only the targeted record`() {
        val repo = FakeRepo(context).apply {
            recordsResult = listOf(
                record("s1:1", "追到一半的片"),
                record("s1:2", "另一部片"),
            )
        }
        render(repo)
        // 两张卡各有一个垃圾桶：点第一条的。
        compose.onAllNodes(hasContentDescription("删除观看记录") and hasClickAction())[0]
            .performClick()
        compose.onNodeWithText("删除").performClick()
        compose.waitForIdle()
        // 走核心 removeRecord（目标 itemId），成功后只摘目标卡。
        assertEquals(listOf("s1:1"), repo.removedRecordIds)
        compose.onNodeWithText("追到一半的片").assertDoesNotExist()
        compose.onNodeWithText("另一部片").assertExists()
    }

    @Test
    fun `cancel keeps the record`() {
        val repo = FakeRepo(context).apply {
            recordsResult = listOf(record("s1:1", "追到一半的片"))
        }
        render(repo)
        compose.onNodeWithContentDescription("删除观看记录").performClick()
        compose.onNodeWithText("取消").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("移除这条观看记录？").assertDoesNotExist()
        compose.onNodeWithText("追到一半的片").assertExists()
        assertEquals(emptyList<String>(), repo.removedRecordIds)
    }

    @Test
    fun `remove failure keeps the card`() {
        val repo = FakeRepo(context).apply {
            recordsResult = listOf(record("s1:1", "追到一半的片"))
            removeError = RuntimeException("核心写失败")
        }
        render(repo)
        compose.onNodeWithContentDescription("删除观看记录").performClick()
        compose.onNodeWithText("删除").performClick()
        compose.waitForIdle()
        // 失败不吞错也不摘卡：记录还在，调用发生过（原因经 Toast 反馈）。
        assertEquals(listOf("s1:1"), repo.removedRecordIds)
        compose.onNodeWithText("追到一半的片").assertExists()
    }
}