package com.dvplayer.ui.phone.screens.cloud

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.DiscoveryResult
import com.dvplayer.core.MediaItem
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.screens.RequestGate
import com.dvplayer.ui.phone.screens.awaitAtLeast
import com.dvplayer.ui.phone.screens.awaitPayload
import com.dvplayer.ui.phone.screens.awaitText
import com.dvplayer.ui.phone.ui.LocalRepo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.atomic.AtomicInteger

/**
 * 自建媒体库页的状态保留：进详情返回后管理列表 / 海报墙不重拉、内容原样
 * 还在；换筛选时照常重拉；目录修订变化（notifyCatalogChanged）后返回
 * 静默重拉。
 *
 * 「进详情再返回」用把 CloudLibraryScreen 移出组合再放回模拟——与媒体栈
 * AnimatedContent 压栈 / 退栈同一机制。catalog 取数走
 * [com.dvplayer.data.CloudCatalogRepository.gateway] 假核心转发、海报墙走
 * [DvRepository.discover] 覆写（JVM 上 JNI 不可用）。每个用例用独立的
 * libraryId / sourceId：状态缓存按库寄存，避免用例之间互相串状态。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CloudLibraryRetentionUiTest {

    @get:Rule
    val compose = createComposeRule()

    /** 取数替身：海报墙 discover 计次并回一条作品。 */
    private class FakeRepo(context: Context) : DvRepository(context) {
        val discoverCalls = AtomicInteger()

        override suspend fun discover(
            query: String,
            sources: List<String>,
            libraries: List<String>,
            offset: Int,
            limit: Int,
            filters: Map<String, kotlinx.serialization.json.JsonElement>,
            sort: String?,
            descending: Boolean,
            cursor: String?,
        ): DiscoveryResult {
            discoverCalls.incrementAndGet()
            return DiscoveryResult(
                items = listOf(
                    MediaItem(id = "wall-item-1", title = "墙作品1", kind = "movie", sourceId = "wall-src"),
                ),
                total = 1,
                more = false,
            )
        }
    }

    private fun homeJson(libraryId: Long, sourceId: String) =
        """{"ok":true,"data":{"shortcuts":[],"libraries":[{"id":$libraryId,"name":"网盘库","count":1,""" +
            """"roots":[{"source":"$sourceId","raw":"0","name":"根目录","kind":"folder",""" +
            """"itemId":"$sourceId:root"}]}]}}"""

    private fun listJson() =
        """{"ok":true,"data":{"items":[{"node":{"source":"s","raw":"a1","name":"作品1","kind":"video",""" +
            """"itemId":"s:a1"},"title":"作品1","asset":11,"state":"matched","kind":"movie","count":1,"details":{}}],""" +
            """"more":false}}"""

    /**
     * 管理工作台模式的网关：home / list 各自用 [RequestGate] 计次
     * （两个 op 的请求可能同时在 IO 线程上到达，计次必须并发安全），
     * status 只回空信封。
     */
    private inner class ManagerGateway(val libraryId: Long, val sourceId: String) {
        val homeGate = RequestGate()
        val listGate = RequestGate()
        val fn = { payload: String ->
            when {
                payload.contains("\"op\":\"home\"") -> {
                    homeGate.record()
                    homeJson(libraryId, sourceId)
                }
                payload.contains("\"op\":\"list\"") -> {
                    listGate.record(payload)
                    listJson()
                }
                payload.contains("\"op\":\"status\"") ->
                    """{"ok":true,"data":{"running":false,"message":"","files":0,"dirs":0,"scraped":0}}"""
                else -> """{"ok":true,"data":{}}"""
            }
        }
    }

    @Test
    fun `returning from detail keeps manager list without refetching`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = DvRepository(context)
        val gateway = ManagerGateway(90001L, "src-retain-cl")
        repo.catalog.gateway = gateway.fn
        compose.setContent {
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    CloudLibraryScreen(
                        repo = repo,
                        libraryId = 90001L,
                        initialTitle = "网盘库",
                        initialManager = true,
                        onBack = {},
                        onOpenDetail = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        // home / list 各拉一次（事件驱动等落账，非轮询）。
        assertTrue("管理台首组合应发出 home 请求", gateway.homeGate.awaitAtLeast(compose, 1))
        assertTrue("管理台首组合应发出 list 请求", gateway.listGate.awaitAtLeast(compose, 1))
        awaitText(compose, "作品1")
        assertEquals(1, gateway.homeGate.count())
        assertEquals(1, gateway.listGate.count())

        // 进详情（本页移出组合）再返回：元信息与列表都复用缓存，不重拉。
        var showing by mutableStateOf(true)
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        assertEquals(1, gateway.homeGate.count())
        assertEquals(1, gateway.listGate.count())
        awaitText(compose, "作品1")
    }

    @Test
    fun `changing status filter still refetches the list`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = DvRepository(context)
        val gateway = ManagerGateway(90002L, "src-filter-cl")
        repo.catalog.gateway = gateway.fn
        compose.setContent {
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    CloudLibraryScreen(
                        repo = repo,
                        libraryId = 90002L,
                        initialTitle = "网盘库",
                        initialManager = true,
                        onBack = {},
                        onOpenDetail = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        assertTrue("管理台首组合应发出 list 请求", gateway.listGate.awaitAtLeast(compose, 1))
        awaitText(compose, "作品1")
        assertEquals(1, gateway.listGate.count())

        // 切「待匹配」筛选：照常重拉，且请求带上新状态。
        compose.onNodeWithText("待匹配").performClick()
        assertTrue("筛选切换应触发 list 重拉", gateway.listGate.awaitAtLeast(compose, 2))
        assertTrue(
            "重拉请求应带上新状态",
            gateway.listGate.awaitPayload(compose, { it.contains("\"status\":\"unmatched\"") }),
        )
        assertEquals(2, gateway.listGate.count())
        assertTrue(gateway.listGate.recorded().last().contains("\"status\":\"unmatched\""))
    }

    @Test
    fun `catalog revision change refetches list`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = DvRepository(context)
        val gateway = ManagerGateway(90003L, "src-rev-cl")
        repo.catalog.gateway = gateway.fn
        compose.setContent {
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    CloudLibraryScreen(
                        repo = repo,
                        libraryId = 90003L,
                        initialTitle = "网盘库",
                        initialManager = true,
                        onBack = {},
                        onOpenDetail = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        assertTrue("管理台首组合应发出 list 请求", gateway.listGate.awaitAtLeast(compose, 1))
        awaitText(compose, "作品1")
        val firstRound = gateway.listGate.count()

        // 扫描完成等会 bump catalogRevision：静默重拉一次，让列表跟上。
        repo.notifyCatalogChanged()
        assertTrue("修订变化应触发 list 静默重拉", gateway.listGate.awaitAtLeast(compose, firstRound + 1))
        awaitText(compose, "作品1")
    }

    @Test
    fun `returning from detail keeps wall without refetching`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeRepo(context)
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"home\"") -> homeJson(90004L, "src-wall-cl")
                payload.contains("\"op\":\"status\"") ->
                    """{"ok":true,"data":{"running":false,"message":"","files":0,"dirs":0,"scraped":0}}"""
                else -> """{"ok":true,"data":{}}"""
            }
        }
        var showing by mutableStateOf(true)
        compose.setContent {
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    if (showing) {
                        CloudLibraryScreen(
                            repo = repo,
                            libraryId = 90004L,
                            initialTitle = "网盘库",
                            onBack = {},
                            onOpenDetail = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        awaitText(compose, "墙作品1")
        val firstRound = repo.discoverCalls.get()
        assertTrue(firstRound >= 1)

        // 进详情（本页移出组合）再返回：海报墙复用缓存，不重拉。
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        assertEquals(firstRound, repo.discoverCalls.get())
        awaitText(compose, "墙作品1")
    }
}