package com.dvplayer.player.media3

import android.os.HandlerThread
import android.os.Looper
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Media3Player 专用应用线程开关（dedicatedAppThread）的接线单测。
 *
 * 验证 ANR 修复（TV 专用开关）的三层语义：
 * 1. 默认关：应用线程仍是主线程——commandHandler 指主 looper，主线程直调
 *    与 close 都合法（手机 / 调试页行为与接入前一致，零变化）；
 * 2. 开关开：应用线程迁到专用 HandlerThread——commandHandler 指专用线程，
 *    主线程直调被 ExoPlayer 线程校验抛 IllegalStateException（壳层必须经
 *    commandHandler 路由的原因），close 经 commandHandler 调用合法；
 * 3. 专用模式 close 后专用线程退出（不随会话重建泄漏线程）。
 *
 * 线程校验语义来自 Media3 自身机制（ExoPlayerImpl.verifyApplicationThread，
 * release 还同步阻塞最长 500ms）；本测试用 Robolectric 构造真实
 * [Media3Player]，验证接线正确挂到该机制上。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Media3PlayerAppThreadTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `默认关时 commandHandler 是主线程 主线程直调与 close 合法`() {
        val player = Media3Player(context)
        var closed = false
        try {
            // 应用线程仍是主线程：commandHandler 指主 looper（手机零变化）。
            assertSame(Looper.getMainLooper(), player.commandHandler!!.looper)
            // 主线程直调合法：ExoPlayer 应用线程 = 主线程，状态读取过线程校验。
            player.state()
            // 主线程 close 合法（与接入前一致）。
            player.close()
            closed = true
        } finally {
            if (!closed) runCatching { player.close() }
        }
    }

    @Test
    fun `开关开时 commandHandler 是专用线程 主线程直调被线程校验拦截`() {
        val player = Media3Player(context, dedicatedAppThread = true)
        var closed = false
        try {
            // 应用线程已迁走：commandHandler 不指主 looper，是专用线程。
            assertFalse(player.commandHandler!!.looper === Looper.getMainLooper())
            assertNotNull(player.commandHandler!!.looper.thread)
            // 主线程直调被 ExoPlayer 线程校验抛 IllegalStateException——壳层
            // 必须经 commandHandler 路由（postCommand / close 的改造原因）。
            try {
                player.state()
                fail("主线程直调应被线程校验拦截")
            } catch (e: IllegalStateException) {
                // 预期：application thread 校验。
            }
            // close 经 commandHandler（专用线程）调用合法：release 的同步等待
            // 发生在专用线程，不占主线程。
            val done = CountDownLatch(1)
            player.commandHandler.post {
                runCatching { player.close() }
                closed = true
                done.countDown()
            }
            assertTrue("close 经 commandHandler 超时", done.await(5, TimeUnit.SECONDS))
        } finally {
            if (!closed) {
                // 兜底：也经 commandHandler 关（主线程直关会抛 ISE）。
                val done = CountDownLatch(1)
                player.commandHandler.post {
                    runCatching { player.close() }
                    done.countDown()
                }
                done.await(5, TimeUnit.SECONDS)
            }
        }
    }

    @Test
    fun `专用模式 close 后专用线程退出 不泄漏`() {
        val player = Media3Player(context, dedicatedAppThread = true)
        val appThread = player.javaClass.getDeclaredField("appThread")
            .apply { isAccessible = true }
            .get(player) as HandlerThread
        try {
            assertTrue("构造后专用线程应已启动", appThread.isAlive)
            // close 投专用线程执行（内部 release 后 quitSafely）。
            val done = CountDownLatch(1)
            player.commandHandler.post {
                player.close()
                done.countDown()
            }
            assertTrue("close 超时", done.await(5, TimeUnit.SECONDS))
            // quitSafely 异步：等专用线程退出。
            val deadline = System.currentTimeMillis() + 5_000
            while (appThread.isAlive && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertFalse("close 后专用线程应退出", appThread.isAlive)
        } finally {
            if (appThread.isAlive) appThread.quitSafely()
        }
    }

    @Test
    fun `release 抛错时专用线程仍退出 finally 兜底不泄漏`() {
        val player = Media3Player(context, dedicatedAppThread = true)
        val appThread = player.javaClass.getDeclaredField("appThread")
            .apply { isAccessible = true }
            .get(player) as HandlerThread
        try {
            assertTrue("构造后专用线程应已启动", appThread.isAlive)
            // 注入「release 抛错」：专用模式下在主线程直调 close()——
            // ExoPlayerImpl.release() 首步 verifyApplicationThread() 对错误线程
            // 抛 IllegalStateException（真实的 release 抛错路径，先校验后释放，
            // 无释放副作用）。close() 的 try/finally 应保证即使 release 抛错，
            // finally 仍执行 quitSafely。
            try {
                player.close()
                fail("专用模式主线程直调 close 应被线程校验拦截")
            } catch (e: IllegalStateException) {
                // 预期：Player is accessed on the wrong thread。
            }
            // 核心断言：release 抛了错，专用线程仍退出（finally 兜底，不泄漏）。
            val deadline = System.currentTimeMillis() + 5_000
            while (appThread.isAlive && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertFalse("release 抛错后专用线程仍应退出", appThread.isAlive)
        } finally {
            if (appThread.isAlive) appThread.quitSafely()
        }
    }
}