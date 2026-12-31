package com.dvplayer.data

import android.content.Context
import android.graphics.Bitmap
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 图片加载批（取图并发化 / 尺寸化取图 / 拼贴键收敛 / 首屏预取）的语义钉桩：
 *
 * 1. **单飞**：同一缓存键的并发请求只取一次图，共享同一份结果；
 * 2. **有界并发**：不同键按 [DvRepository.imageLoadConcurrency] 限流，
 *    上限不可突破（首页 270+ 张图不再全局串行，也不打爆服务器）；
 * 3. **缓存语义**：内存命中不再取图；取图失败不落缓存、下次重试；
 *    缓存键带宽度（同图不同宽度分开存）；
 * 4. **预取**：[DvRepository.prefetchImages] 与卡片取图走同一通道，
 *    同键共享在途任务，不重复下载；
 * 5. **键收敛**：拼贴封面键不含「刷新增益」维度——重复调用 / 页面 tick
 *    不动键，只有内容修订（[DvRepository.saveLibraryCollage] 等）换键；
 *    拼贴素材与海报行同 URL 同宽度（[homePosterFetchWidthPx]）共键，
 *    素材缓存命名空间为空；
 * 6. **宽度口径**：2 倍显示宽（104dp 海报卡 → 338px @260dpi 等）。
 *
 * 核心 JNI 在 JVM 上不可用：覆写 [DvRepository.loadImageOnce] 注入闸门 /
 * 延迟 / 失败，与 `DvRepositoryReconnectTest.reconnectOnce` 同一注入口径。
 * 拼贴渲染断言走 Robolectric native graphics（与 [LibraryCollageRenderTest]
 * 相同声明）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class DvRepositoryImageLoadTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    /** 取图替身：记录每次取图的键 / 路径 / 宽度，可挂闸门、限并发观测、注入失败。 */
    private class ProbeRepo(
        context: Context,
        concurrency: Int = 4,
    ) : DvRepository(context) {
        override val imageLoadConcurrency: Int = concurrency

        /** loadImageOnce 的调用记录：缓存键 → 路径 → 取图宽度。 */
        val loadCalls = mutableListOf<Triple<String, String, Int>>()

        /** bitmap() 的入参记录：路径 → 取图宽度 → 命名空间（拼贴共键断言用）。 */
        val bitmapCalls = mutableListOf<Triple<String?, Int, String>>()

        /** 置 true 后每次取图都挂在 [gate] 上，直到测试放行。 */
        var holdGate = false
        val gate = CompletableDeferred<Unit>()

        /** 置 true 后第一次取图返回 null（失败不落缓存的验证）。 */
        var failFirst = false

        var active = 0
            private set
        var maxActive = 0
            private set

        override suspend fun bitmap(
            path: String?,
            targetWidth: Int,
            cacheNamespace: String,
        ): Bitmap? {
            bitmapCalls.add(Triple(path, targetWidth, cacheNamespace))
            return super.bitmap(path, targetWidth, cacheNamespace)
        }

        override suspend fun loadImageOnce(
            key: String,
            path: String,
            targetWidth: Int,
        ): Bitmap? {
            synchronized(loadCalls) { loadCalls.add(Triple(key, path, targetWidth)) }
            synchronized(this) {
                active++
                if (active > maxActive) maxActive = active
            }
            try {
                if (holdGate) gate.await()
                val isFirst = synchronized(loadCalls) { loadCalls.size == 1 }
                if (failFirst && isFirst) return null
                delay(30)
                return Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888)
            } finally {
                synchronized(this) { active-- }
            }
        }
    }

    private fun server(id: String) = SourceConfig(
        id = id,
        name = id.uppercase(),
        kind = "emby",
        base = "http://10.0.0.11:8096",
    )

    private fun okConn(id: String) = SourceConnection(
        id = id,
        name = id.uppercase(),
        kind = "emby",
        ok = true,
    )

    private fun library(id: String = "movies", sourceId: String = "s1") = MediaLibrary(
        id = id,
        title = "电影",
        sourceId = sourceId,
    )

    /** 轮询等条件成立（取图任务在 IO 线程上跑，没有确定性完成信号）。 */
    private suspend fun waitFor(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!cond()) delay(10)
        }
    }

    @Before
    fun clearStores() {
        context.getSharedPreferences("dv_sources", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("dv_library_covers_v1", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    // ---------------------------------------------------------------- 并发与单飞

    @Test
    fun concurrentSameKeyLoadsExactlyOnce() = runBlocking {
        val repo = ProbeRepo(context)
        repo.holdGate = true
        val callers = (1..6).map { async { repo.bitmap("p1", 338) } }
        waitFor { synchronized(repo.loadCalls) { repo.loadCalls.size == 1 } }
        repo.gate.complete(Unit)
        val results = callers.map { it.await() }

        assertEquals("同键并发只允许取一次图", 1, repo.loadCalls.size)
        assertEquals("一路失败不能株连其他共享者", 0, results.count { it == null })
        assertTrue("共享者必须拿到同一份位图", results.all { it === results[0] })
    }

    @Test
    fun distinctKeysRespectConcurrencyCap() = runBlocking {
        val repo = ProbeRepo(context, concurrency = 2)
        val callers = (1..8).map { i -> async { repo.bitmap("p$i", 338) } }
        val results = callers.map { it.await() }

        assertEquals(8, repo.loadCalls.size)
        assertEquals(0, results.count { it == null })
        assertTrue(
            "并发上限 2 不可突破（实际峰值 ${repo.maxActive}）",
            repo.maxActive <= 2,
        )
        assertTrue(
            "不同键必须真并发（峰值 ${repo.maxActive}），否则又退回全局串行",
            repo.maxActive >= 2,
        )
    }

    @Test
    fun memoryHitSkipsLoadAndWidthSeparatesKeys() = runBlocking {
        val repo = ProbeRepo(context)
        assertNotNull(repo.bitmap("p1", 338))
        assertNotNull("内存命中必须直接返回，不再取图", repo.bitmap("p1", 338))
        assertEquals(1, repo.loadCalls.size)

        // 宽度进缓存键：同图不同宽度各取一份（hero 大图与卡片小图互不挤占）。
        assertNotNull(repo.bitmap("p1", 1600))
        assertEquals(2, repo.loadCalls.size)
        assertEquals("p1@1600", repo.loadCalls[1].first)
    }

    @Test
    fun failedLoadIsNotCachedAndRetries() = runBlocking {
        val repo = ProbeRepo(context)
        repo.failFirst = true
        assertNull(repo.bitmap("p1", 338))
        assertNotNull("失败不落缓存，下次必须重试", repo.bitmap("p1", 338))
        assertEquals(2, repo.loadCalls.size)
    }

    @Test
    fun prefetchSharesInflightLoad() = runBlocking {
        val repo = ProbeRepo(context)
        repo.holdGate = true
        val card = async { repo.bitmap("p1", 338) }
        waitFor { synchronized(repo.loadCalls) { repo.loadCalls.size == 1 } }

        // 首屏预取与卡片组合撞上同一张图：共享在途任务，不得重复下载。
        repo.prefetchImages(listOf("p1"), 338)
        delay(150)
        assertEquals("预取同键必须共享在途任务", 1, repo.loadCalls.size)

        repo.gate.complete(Unit)
        assertNotNull(card.await())
    }

    // ---------------------------------------------------------------- 键收敛

    @Test
    fun coverLeaderCancellationDoesNotFailWaiters() = runBlocking {
        val repo = ProbeRepo(context)
        repo.addSource(server("s1"))
        repo.connections["s1"] = okConn("s1")
        val key = repo.libraryCoverKey(library(), listOf("p1"), listOf("b1"))
        assertNotNull(key)
        val coverKey = key!!

        // leader 开始拼贴并卡在素材取图；同键第二个调用共享同一在途任务。
        repo.holdGate = true
        val leader = async { repo.libraryCover(coverKey) }
        waitFor { synchronized(repo.loadCalls) { repo.loadCalls.isNotEmpty() } }
        val waiter = async { repo.libraryCover(coverKey) }
        delay(50)

        // leader 调用方被取消（页面离开 / 重组）：在途拼贴应继续完成，
        // 等待者不能拿到被当成成功结果的 null。
        leader.cancel()
        leader.join()
        repo.gate.complete(Unit)

        assertNotNull("leader 取消后等待者仍应拿到拼贴结果", waiter.await())
    }

    @Test
    fun coverKeyHasNoRefreshDimensionAndBumpsOnContentChange() = runBlocking {
        val repo = ProbeRepo(context)
        repo.addSource(server("s1"))
        repo.connections["s1"] = okConn("s1")
        val lib = library()
        val posters = listOf("p1", "p2", "p3", "p4", "p5")
        val backdrops = listOf("b1", "b2", "b3")

        val key = repo.libraryCoverKey(lib, posters, backdrops)
        assertNotNull(key)
        // 重复调用（下拉刷新 / 页面 tick 都只是重组）不动键：
        // 键里没有「刷新增益」维度，只有内容修订才换键。
        assertEquals(key, repo.libraryCoverKey(lib, posters, backdrops))

        // 内容真变（拼贴设置保存 / 源增删改 / 切线 / 重连）→ revision 升 → 换键。
        repo.saveLibraryCollage("s1", LibraryCollageOptions(true, LibraryCollageStyle.Slice))
        assertNotEquals(key, repo.libraryCoverKey(lib, posters, backdrops))

        // 用户关掉拼贴 → 不再出键。
        repo.saveLibraryCollage("s1", LibraryCollageOptions(false, LibraryCollageStyle.Slice))
        assertNull(repo.libraryCoverKey(lib, posters, backdrops))
    }

    @Test
    fun collageMaterialsSharePosterRowCacheKey() = runBlocking {
        val repo = ProbeRepo(context)
        repo.addSource(server("s1"))
        repo.connections["s1"] = okConn("s1")
        val lib = library()
        val key = repo.libraryCoverKey(lib, listOf("p1", "p2", "p3"), listOf("b1", "b2"))
        assertNotNull(key)

        val cover = repo.libraryCover(key!!)
        assertNotNull("拼贴必须能合成", cover)

        // 素材取图与首页海报行共键：命名空间为空 + 宽度 = homePosterFetchWidthPx，
        // 同 URL 同宽度命中同一份缓存，首拉不再各下一份。
        val expectedWidth = homePosterFetchWidthPx(
            context.resources.displayMetrics.density,
        )
        assertTrue("拼贴必须真的去取了素材", repo.bitmapCalls.isNotEmpty())
        repo.bitmapCalls.forEach { (path, width, namespace) ->
            assertNotNull(path)
            assertEquals("素材宽度必须与海报行一致（共键前提）", expectedWidth, width)
            assertEquals("素材命名空间必须为空（与海报行共键）", "", namespace)
        }
    }

    // ---------------------------------------------------------------- 宽度口径

    @Test
    fun posterFetchWidthIsTwiceDisplayWidth() {
        // 2 倍显示宽：104dp 海报卡在各密度下的取图宽度。
        assertEquals(208, homePosterFetchWidthPx(1f))
        assertEquals(312, homePosterFetchWidthPx(1.5f))
        assertEquals(338, homePosterFetchWidthPx(1.625f)) // 260dpi
        assertEquals(416, homePosterFetchWidthPx(2f))
        assertEquals(546, homePosterFetchWidthPx(2.625f)) // 420dpi
    }

    @Test
    fun cacheKeySeparatesWidthsAndDefaultsToPath() {
        assertEquals("p@338", imageCacheKey("p", 338))
        assertEquals("宽度 0 = 按核心默认取图，键就是路径", "p", imageCacheKey("p", 0))
        assertNotEquals(imageCacheKey("p", 338), imageCacheKey("p", 1600))
        assertEquals(imageCacheKey("p", 338), imageCacheKey("p", 338))
    }
}