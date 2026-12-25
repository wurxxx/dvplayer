package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.dvplayer.core.MediaLibrary
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.data.HomeLibraryPrefs
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 「管理我的媒体」页的状态保留：进分类页返回后滚动位置、「已隐藏」展开态、
 * 编辑态都保住；只展示源明确给出的条目数。
 *
 * 「进分类页再返回」用把 MyMediaScreen 移出组合再放回模拟——与媒体栈
 * AnimatedContent 压栈 / 退栈同一机制（下层页离开组合，remember 全丢）。
 * 库清单走 [DvRepository.libraryOf] 覆写注入（核心 JNI 在 JVM 不可用，与
 * CategoryScreenRetentionUiTest 同一注入口径）。每个用例用独立的 sourceId：
 * 状态缓存按源寄存，避免用例之间互相串状态。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class MyMediaRetentionUiTest {

    @get:Rule
    val compose = createComposeRule()

    private class FakeRepo(context: Context, private val libraryCount: Int) : DvRepository(context) {
        var sourceId: String = ""

        var counts: List<Int?> = emptyList()

        override fun libraryOf(sourceId: String): List<MediaLibrary> =
            if (sourceId == this.sourceId) {
                (1..libraryCount).map {
                    MediaLibrary("$sourceId-lib$it", "库$it", sourceId, itemCount = counts.getOrNull(it - 1))
                }
            } else {
                emptyList()
            }
    }

    private fun render(repo: FakeRepo, prefs: HomeLibraryPrefs, showing: () -> Boolean) {
        compose.setContent {
            DvTheme(darkTheme = true) {
                if (showing()) {
                    MyMediaScreen(
                        repo = repo,
                        prefs = prefs,
                        sourceId = repo.sourceId,
                        onBack = {},
                        onOpenCategory = { _, _ -> },
                    )
                }
            }
        }
    }

    @Test
    fun `returning from category keeps scroll and editing state`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeRepo(context, 20).also { it.sourceId = "src-retain-mm" }
        val prefs = HomeLibraryPrefs(context)
        var showing by mutableStateOf(true)
        render(repo, prefs) { showing }
        compose.waitForIdle()
        awaitText(compose, "库1")

        // 进编辑态（头部按钮可见时点），再滚到底部让「库20」上屏。
        compose.onNodeWithText("编辑").performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("库20"))
        awaitText(compose, "库20")

        // 进分类页（本页移出组合）再返回（重新入组合）。
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        // 滚动位置保住：「库20」仍在视口里（没寄存的话会回顶部）。
        awaitText(compose, "库20")
        // 编辑态保住：底部出现「恢复默认顺序与名称」（丢了编辑态就没有这一行，
        // 滚过去会直接失败）。
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("恢复默认顺序与名称"))
        awaitText(compose, "恢复默认顺序与名称")
    }

    @Test
    fun `hidden section stays expanded on return`() {
        val context = RuntimeEnvironment.getApplication()
        // 3 个库保证「已隐藏」分组在首屏内。
        val repo = FakeRepo(context, 3).also { it.sourceId = "src-hidden-mm" }
        val prefs = HomeLibraryPrefs(context)
        // 先把「库1」藏起来：底部出现「已隐藏」分组。
        val libs = repo.libraryOf(repo.sourceId)
        prefs.setHidden(repo.sourceId, libs, libs.first().id, true)

        var showing by mutableStateOf(true)
        render(repo, prefs) { showing }
        compose.waitForIdle()
        awaitText(compose, "已隐藏")
        // 展开「已隐藏」：被藏的库上屏。
        compose.onNodeWithText("已隐藏").performClick()
        awaitText(compose, "库1")

        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        // 返回：展开态保住（寄存的 showHidden 仍为 true）。
        awaitText(compose, "库1")
    }

    @Test
    fun `only exact counts are visible including zero`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeRepo(context, 3).also {
            it.sourceId = "src-counts-mm"
            it.counts = listOf(null, -1, 0)
        }
        render(repo, HomeLibraryPrefs(context)) { true }
        awaitText(compose, "0 个")
        compose.onNodeWithText("-1 个").assertDoesNotExist()
        compose.onNodeWithText("—").assertDoesNotExist()
    }
}