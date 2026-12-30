package com.dvplayer.app.tv

import android.os.Handler
import android.os.HandlerThread
import com.dvplayer.core.PlaySource
import com.dvplayer.data.DvRepository
import com.dvplayer.player.ChapterInfo
import com.dvplayer.player.EngineId
import com.dvplayer.player.PlaybackState
import com.dvplayer.player.PlayerEngine
import com.dvplayer.player.PlayerEvent
import com.dvplayer.player.TrackInfo
import com.dvplayer.player.TrackKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 播放会话退出时序单测（Media3 专用应用线程改造的回归锚点）。
 *
 * 覆盖三块：
 * 1. 路由：有 [PlayerEngine.commandHandler] 的引擎（Media3 专用线程形态），
 *    关闭收尾（snapshot / 续播写回 / release）真的在引擎线程执行、不在主
 *    线程——ANR 修复的核心语义；waiters 在收尾完成后才触发（切内核两阶段
 *    交接的会话侧保证）；
 * 2. 交错：release 在途（被门控挂起）时再次 close / closeAndThen——收尾只
 *    执行一次、waiter 按注册顺序各触发一次、收尾完成后的 closeAndThen 立
 *    即回调；
 * 3. mpv 形态（commandHandler = null）仍走会话命令守护线程，行为不变。
 *
 * 引擎用 [FakeEngine] 注入（[TvPlaybackSession] 的 engineOverride 测试缝），
 * 不构造真实内核。Robolectric 下 HandlerThread 是真实线程（looper 真实运
 * 行），所以：
 * - 「收尾在哪执行」直接断言 [FakeEngine.closeThreadName]（引擎线程名），
 *   这是 release 不占主线程的最直接证据；
 * - 异步完成用 CountDownLatch / [waitUntil] 轮询等待，不依赖 shadow 队列
 *   手动排空（会与真实线程竞态）；
 * - 「release 在途」的交错窗口用门控 latch 在 [FakeEngine.close] 内挂起，
 *   保证注册第二个 waiter 时收尾必然未完成（确定性，无竞态）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TvPlaybackSessionCloseTest {

    // ------------------------------------------------------------ 测试夹具

    /**
     * 记录调用形态的假内核。
     *
     * [dedicated] = true 模拟 Media3 专用应用线程形态：自带一条
     * HandlerThread（Robolectric 下真实运行），[commandHandler] 落在它的
     * looper 上，命令 / 收尾都投这里；false 模拟 mpv 形态：
     * [commandHandler] = null，壳层走自己的命令守护线程。
     *
     * [closeGate] 非空时 [close] 在其中挂起——用于制造「release 在途」窗口，
     * 测交错时序。
     */
    private class FakeEngine(
        val dedicated: Boolean,
        val closeGate: CountDownLatch? = null,
    ) : PlayerEngine {
        override val id: EngineId = EngineId.MEDIA3

        /** 专用形态的引擎线程（mpv 形态为 null）。 */
        val appThread: HandlerThread? =
            if (dedicated) HandlerThread("fake-engine").apply { start() } else null

        override val commandHandler: Handler? = appThread?.let { Handler(it.looper) }

        val loaded = mutableListOf<Pair<String, Long>>()
        var playCalls = 0

        @Volatile
        var closeCalls = 0

        /** [close] 被调用时的线程名：引擎线程名 = release 不在主线程的证据。 */
        @Volatile
        var closeThreadName: String? = null

        var currentListener: PlayerEngine.Listener? = null

        override fun attach(surface: android.view.Surface, width: Int, height: Int) = Unit
        override fun detach() = Unit
        override fun load(url: String, startPositionMs: Long) {
            loaded += url to startPositionMs
        }

        override fun play() {
            playCalls++
        }

        override fun pause() = Unit
        override fun togglePause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun setSpeed(speed: Float) = Unit
        override fun setVolume(scale: Float) = Unit
        override fun addSubtitle(path: String) = Unit
        override fun selectTrack(kind: TrackKind, id: String) = Unit
        override fun state(): PlaybackState = PlaybackState()
        override fun tracks(): List<TrackInfo> = emptyList()
        override fun chapters(): List<ChapterInfo> = emptyList()
        override fun setListener(listener: PlayerEngine.Listener?) {
            this.currentListener = listener
        }

        override fun close() {
            closeCalls++
            closeThreadName = Thread.currentThread().name
            closeGate?.await()
        }
    }

    private val engines = mutableListOf<FakeEngine>()

    @After
    fun tearDown() {
        engines.forEach { it.appThread?.quitSafely() }
        engines.clear()
    }

    private fun newEngine(dedicated: Boolean, closeGate: CountDownLatch? = null): FakeEngine =
        FakeEngine(dedicated, closeGate).also { engines += it }

    /** 轮询等待条件成立（引擎线程 / 命令线程都是真实线程，异步落地）。 */
    private fun waitUntil(timeoutMs: Long = 5_000, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(10)
        }
        return predicate()
    }

    private fun newSession(
        engine: PlayerEngine,
        onEngineFallback: ((String?) -> Unit)? = null,
    ): TvPlaybackSession = TvPlaybackSession(
        context = RuntimeEnvironment.getApplication(),
        repo = DvRepository(RuntimeEnvironment.getApplication()),
        source = PlaySource(itemId = "test-item", url = "/sdcard/test.mkv"),
        engineId = EngineId.MEDIA3,
        dvProfile = null,
        startPositionMs = 0,
        proxy = "",
        mediaInfo = null,
        allowSelfSigned = false,
        onEngineFallback = onEngineFallback,
        engineOverride = engine,
    )

    // ------------------------------------------------------------ 路由与收尾

    @Test
    fun `关闭收尾在引擎线程执行且 waiters 在收尾完成后触发`() {
        val engine = newEngine(dedicated = true)
        val session = newSession(engine)
        // 起播命令投引擎线程，真实线程异步执行。
        assertTrue("起播超时", waitUntil { engine.playCalls == 1 })

        val latch = CountDownLatch(1)
        session.closeAndThen { latch.countDown() }
        assertTrue("收尾超时", latch.await(5, TimeUnit.SECONDS))

        assertEquals(1, engine.closeCalls)
        // 核心断言：release 在引擎线程（media3-app 形态）执行，不在主线程——
        // 主线程不再同步等 release（ANR 修复语义）。
        assertEquals("fake-engine", engine.closeThreadName)
    }

    @Test
    fun `release 在途时再次 close 与 closeAndThen 只收尾一次 waiter 按序触发`() {
        // 门控挂起 close：制造确定性的「release 在途」窗口。
        val gate = CountDownLatch(1)
        val engine = newEngine(dedicated = true, closeGate = gate)
        val session = newSession(engine)
        assertTrue(waitUntil { engine.playCalls == 1 })

        val order = mutableListOf<String>()
        session.closeAndThen { synchronized(order) { order += "A" } }
        // 确认收尾已进入 release（被门控挂起）：此刻 closeFinished 必为 false。
        assertTrue("收尾未进入 release", waitUntil { engine.closeCalls == 1 })

        // release 在途时再 come 一次带 waiter 的关闭（切内核 / 退出重叠场景）
        // 与一次裸 close（onDestroy 重复调）。
        session.closeAndThen { synchronized(order) { order += "B" } }
        session.close()

        gate.countDown() // 放行 release：收尾完成，waiters 按序触发。
        assertTrue("waiter B 超时", waitUntil { synchronized(order) { order.contains("B") } })

        assertEquals("收尾（release）只能执行一次", 1, engine.closeCalls)
        assertEquals("waiter 按注册顺序、且在收尾完成后各触发一次", listOf("A", "B"), order)

        // 收尾完成后的 closeAndThen：立即回调（不等引擎线程）。
        var cFired = false
        session.closeAndThen { cFired = true }
        assertTrue("收尾完成后的 closeAndThen 应立即回调", cFired)
    }

    @Test
    fun `无引擎线程的形态关闭仍走会话命令守护线程`() {
        val engine = newEngine(dedicated = false)
        val session = newSession(engine)
        val latch = CountDownLatch(1)
        session.closeAndThen { latch.countDown() }

        assertTrue("命令线程收尾超时", latch.await(5, TimeUnit.SECONDS))
        assertEquals(1, engine.closeCalls)
        assertEquals("tv-play-cmd", engine.closeThreadName)
    }

    @Test
    fun `起播命令投引擎线程执行`() {
        val engine = newEngine(dedicated = true)
        val session = newSession(engine)
        // 构造刚返回：起播已投引擎线程（真实线程异步执行，不阻塞构造）。
        assertTrue("起播超时", waitUntil { engine.playCalls == 1 })
        assertEquals(1, engine.loaded.size)
        session.close()
        assertTrue(waitUntil { engine.closeCalls == 1 })
    }

    @Test
    fun `无引擎线程的形态起播直调不进队列`() {
        val engine = newEngine(dedicated = false)
        newSession(engine)
        // mpv 形态：构造返回时起播已同步下发（保持原行为）。
        assertEquals(1, engine.playCalls)
        assertEquals(1, engine.loaded.size)
    }

    // ------------------------------------------------------------ 关闭防护

    @Test
    fun `关闭后内核回调一律忽略 不再触发回退与状态翻动`() {
        var fallbackCalls = 0
        val engine = newEngine(dedicated = true)
        val session = newSession(engine, onEngineFallback = { fallbackCalls++ })
        assertTrue(waitUntil { engine.playCalls == 1 })

        // 关闭前：错误事件正常走一次性回退（Media3 → mpv 通道）。
        engine.currentListener?.onPlayerEvent(PlayerEvent.Error("boom"))
        assertEquals(1, fallbackCalls)

        // close 同步置 closed（release 异步在途）：窗口内的内核回调一律忽略。
        session.close()
        engine.currentListener?.onPlayerEvent(
            PlayerEvent.State(PlaybackState(positionMs = 9_000, durationMs = 60_000)),
        )
        engine.currentListener?.onPlayerEvent(PlayerEvent.Error("timeout-after-release"))
        assertEquals("关闭后不得再触发回退", 1, fallbackCalls)
        assertNull("关闭后不得再翻错误层", session.error.value)
        assertEquals("关闭后状态不再被内核回调翻动", 0L, session.positionMs)

        assertTrue(waitUntil { engine.closeCalls == 1 })
        // 幂等：重复关闭不产生第二次收尾。
        session.close()
        Thread.sleep(100)
        assertEquals(1, engine.closeCalls)
    }

    @Test
    fun `关闭幂等 重复 close 不重复释放内核`() {
        val engine = newEngine(dedicated = true)
        val session = newSession(engine)
        assertTrue(waitUntil { engine.playCalls == 1 })
        session.close()
        session.close()
        assertTrue(waitUntil { engine.closeCalls == 1 })
        Thread.sleep(100)
        assertEquals(1, engine.closeCalls)
        assertEquals(EngineId.MEDIA3, session.engine.id)
    }
}