package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 详情页加载骨架屏：加载态出骨架（testTag `detail-skeleton`）而不是
 * 「加载中…」纯文字；详情回来后骨架撤下、内容上屏；失败态保留原错误
 * 文字、不出骨架。
 *
 * 详情用 [CompletableDeferred] 把门：不完成 = 详情一直不回（加载态），
 * 完成 = 数据落地。取数走 [FakeRepo] 注入（核心 JNI 在 JVM 不可用，
 * 与 SourceHomeCacheTest 同一注入口径）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class DetailSkeletonUiTest {

    @get:Rule
    val compose = createComposeRule()

    /** 取数替身：detail 过门控，其余取数口回空。 */
    private class FakeRepo(context: Context) : DvRepository(context) {
        val gate = CompletableDeferred<MediaDetail>()
        val versionCalls = mutableListOf<String>()
        var failWith: String? = null

        override suspend fun detail(itemId: String): MediaDetail {
            failWith?.let { throw CoreException(it) }
            return gate.await()
        }

        override suspend fun children(
            parentId: String,
            page: Int,
            pageSize: Int,
            query: ListQuery?,
        ): Page<MediaItem> = Page()

        override suspend fun records(): List<PlayRecord> = emptyList()

        override suspend fun people(itemId: String): List<Person> = emptyList()

        override suspend fun detailVersions(
            itemId: String,
            currentOnly: Boolean,
            privateSessionSourceId: String?,
        ): List<ItemSource> {
            synchronized(versionCalls) { versionCalls += itemId }
            return emptyList()
        }
    }

    private fun render(repo: FakeRepo, itemId: String = "item-1") {
        compose.setContent {
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    DetailScreen(
                        repo = repo,
                        itemId = itemId,
                        onBack = {},
                        onPlay = { _, _, _, _, _ -> },
                        onOpenDetail = {},
                    )
                }
            }
        }
    }

    @Test
    fun `loading shows skeleton instead of plain text`() {
        val repo = FakeRepo(RuntimeEnvironment.getApplication())
        render(repo)
        compose.waitForIdle()
        // 加载态：骨架在、旧的「加载中…」纯文字撤下；上半区也有可见的海报骨架
        //（详情未回时不再只有近黑纯底）。
        compose.onNodeWithTag("detail-skeleton").assertExists()
        compose.onNodeWithTag("detail-loading-poster").assertExists()
        compose.onNodeWithText("加载中…").assertDoesNotExist()
    }

    @Test
    fun `version lookup waits until detail lands`() {
        val repo = FakeRepo(RuntimeEnvironment.getApplication())
        render(repo)
        compose.waitForIdle()
        // 主详情还在路上：不提前发起跨源版本发现（会重复请求并占核心查询槽位）。
        assertTrue(repo.versionCalls.isEmpty())

        repo.gate.complete(MediaDetail(id = "item-1", title = "测试电影", kind = "movie"))
        compose.waitForIdle()
        compose.onNodeWithTag("detail-loading-poster").assertDoesNotExist()
        compose.onNodeWithText("测试电影").assertExists()
        // 详情落地后才开始查版本。
        assertTrue(repo.versionCalls.contains("item-1"))
    }

    @Test
    fun `skeleton gives way to content when detail lands`() {
        val repo = FakeRepo(RuntimeEnvironment.getApplication())
        render(repo)
        compose.waitForIdle()
        compose.onNodeWithTag("detail-skeleton").assertExists()

        repo.gate.complete(
            MediaDetail(id = "item-1", title = "测试电影", kind = "movie"),
        )
        compose.waitForIdle()
        // 数据落地：骨架撤下，片名上屏。
        compose.onNodeWithTag("detail-skeleton").assertDoesNotExist()
        compose.onNodeWithText("测试电影").assertExists()
    }

    @Test
    fun `error keeps the error text and skips the skeleton`() {
        val repo = FakeRepo(RuntimeEnvironment.getApplication()).apply {
            failWith = "断网"
        }
        render(repo)
        compose.waitForIdle()
        // 失败态保留原有错误展示，骨架 / 加载海报都不在。
        compose.onNodeWithText("断网").assertExists()
        compose.onNodeWithTag("detail-skeleton").assertDoesNotExist()
        compose.onNodeWithTag("detail-loading-poster").assertDoesNotExist()
    }

    /**
     * 真机/模拟器上健康网络的详情首视图都命中核心缓存（< 200ms，180ms 淡入
     * 到全亮前即被替换），骨架屏在 UI 上无法长时间亮相；观感截图改由本用例
     * 用同一套 Compose 代码路径渲染导出。设 `DV_EVIDENCE_DIR` 才落盘，
     * 常规测试跑静默跳过。
     */
    @Test
    fun `dump skeleton png for evidence when env set`() {
        val dir = System.getenv("DV_EVIDENCE_DIR") ?: return
        val repo = FakeRepo(RuntimeEnvironment.getApplication())
        var root: android.view.View? = null
        compose.setContent {
            val v = LocalView.current
            LaunchedEffect(v) { root = v }
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    DetailScreen(
                        repo = repo,
                        itemId = "item-1",
                        onBack = {},
                        onPlay = { _, _, _, _, _ -> },
                        onOpenDetail = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("detail-skeleton").assertExists()
        // Robolectric NATIVE 下把组合根 View 画进位图：观感截图与真机同一套代码。
        val view = root ?: error("root view not captured")
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(image))
        java.io.File(dir, "08-detail-skeleton.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}