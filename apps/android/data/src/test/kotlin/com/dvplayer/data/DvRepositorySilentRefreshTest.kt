package com.dvplayer.data

import android.content.Context
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * 静默健康检查（[DvRepository.silentRefresh]）的语义：
 * 1. **不占手动刷新语义**：只回填连接结果，`reconnecting` 始终为空——
 *    刷新按钮不转圈、卡片不置「连接中」，回前台不闪灰；
 * 2. **手动轮在跑时让路**：启动建连（`connecting`）或单源重试（`reconnecting`）
 *    期间整轮跳过；
 * 3. **单飞去重**：一轮在途时并发触发直接跳过，不叠第二份建连；
 * 4. **在跑状态与落定修订号可观察**：轮在途时 [DvRepository.silentlyRefreshing]
 *    置位（records 重拉轮中让路）、落定清掉并令 [DvRepository.silentRevision]
 *    +1（records 重拉的触发键）；被门跳过的触发两者都不动。
 *
 * 核心 JNI 在 JVM 上不可用：覆写 [DvRepository.reconnectOnce] 注入
 * 慢 / 快一轮，与 [DvRepositoryReconnectTest] 同一注入口径。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DvRepositorySilentRefreshTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private companion object {
        fun server(id: String) = SourceConfig(
            id = id,
            name = id.uppercase(),
            kind = "emby",
            base = "http://10.0.0.12:8096",
        )

        fun failedConn(id: String) = SourceConnection(
            id = id,
            name = id.uppercase(),
            kind = "emby",
            ok = false,
            error = "api error 401: Invalid username or password",
        )

        fun okConn(cfg: SourceConfig) = SourceConnection(
            id = cfg.id,
            name = cfg.name,
            kind = cfg.kind,
            ok = true,
            latencyMs = 5,
        )
    }

    @Before
    fun clearStore() {
        context.getSharedPreferences("dv_sources", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    /** 快源：网络「变好」后静默轮把失败源刷成已连接。 */
    private class RecoveredRepo(context: Context) : DvRepository(context) {
        override suspend fun reconnectOnce(
            cfg: SourceConfig,
            attemptedBase: Map<String, String>,
        ): Boolean {
            connections[cfg.id] = okConn(cfg)
            return true
        }
    }

    @Test
    fun silentRefreshUpdatesConnectionsAndLeavesNoManualBusyState() {
        runBlocking {
            val repo = RecoveredRepo(context)
            repo.addSource(server("s1"))
            repo.connections["s1"] = failedConn("s1")

            repo.silentRefresh()

            assertEquals(
                "静默轮应把最新连接结果写回",
                true,
                repo.connections["s1"]?.ok,
            )
            assertTrue(
                "静默轮不得占 reconnecting——那是手动刷新的转圈 / 灰点语义",
                repo.reconnecting.isEmpty(),
            )
        }
    }

    /** 慢源：[reconnectOnce] 挂起到闸门打开；[attempts] 记录到达轮次。 */
    private class GatedRepo(context: Context) : DvRepository(context) {
        val gate = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()

        override suspend fun reconnectOnce(
            cfg: SourceConfig,
            attemptedBase: Map<String, String>,
        ): Boolean {
            attempts.incrementAndGet()
            gate.await()
            connections[cfg.id] = okConn(cfg)
            return true
        }

        /** 测试侧入口：[DvRepository.connecting] / [reconnecting] 的 setter 是 protected。 */
        fun markConnecting() {
            connecting = true
        }

        fun clearConnecting() {
            connecting = false
        }

        fun markReconnecting(id: String) {
            reconnecting = reconnecting + id
        }
    }

    @Test
    fun silentRefreshYieldsToManualRounds() {
        runBlocking {
            val repo = GatedRepo(context)
            repo.addSource(server("s1"))

            // 启动建连在跑：整轮跳过。
            repo.markConnecting()
            repo.silentRefresh()
            assertEquals(0, repo.attempts.get())
            repo.clearConnecting()

            // 单源重试在跑：同样跳过。
            repo.markReconnecting("other")
            repo.silentRefresh()
            assertEquals(0, repo.attempts.get())
        }
    }

    @Test
    fun concurrentSilentRefreshSingleFlights() {
        runBlocking {
            val repo = GatedRepo(context)
            repo.addSource(server("s1"))
            repo.addSource(server("s2"))

            val first = launch { repo.silentRefresh() }
            // 等两个源都进入 reconnectOnce、挂在闸门上。
            val deadline = System.currentTimeMillis() + 10_000
            while (repo.attempts.get() < 2 && System.currentTimeMillis() < deadline) {
                delay(10)
            }
            assertEquals(2, repo.attempts.get())

            // 第一轮在途时再触发：单飞标志去重，不叠第二份建连。
            repo.silentRefresh()
            assertEquals(2, repo.attempts.get())

            repo.gate.complete(Unit)
            first.join()
            assertEquals(2, repo.attempts.get())
            assertEquals(true, repo.connections["s1"]?.ok)
            assertEquals(true, repo.connections["s2"]?.ok)
            assertTrue(repo.reconnecting.isEmpty())
        }
    }

    @Test
    fun silentRefreshMarksRunningStateOnlyWhileRoundInFlight() {
        runBlocking {
            val repo = GatedRepo(context)
            repo.addSource(server("s1"))
            val revBefore = repo.silentRevision

            // 被门跳过（启动建连在跑）：没有轮在跑，状态不置位、修订号不前进。
            repo.markConnecting()
            repo.silentRefresh()
            assertEquals(false, repo.silentlyRefreshing)
            assertEquals(revBefore, repo.silentRevision)
            repo.clearConnecting()

            val round = launch { repo.silentRefresh() }
            val deadline = System.currentTimeMillis() + 10_000
            while (repo.attempts.get() < 1 && System.currentTimeMillis() < deadline) {
                delay(10)
            }
            assertEquals(1, repo.attempts.get())
            assertEquals(
                "静默轮在跑时应置位——源列表的 records 重拉在轮中让路",
                true,
                repo.silentlyRefreshing,
            )

            repo.gate.complete(Unit)
            round.join()
            assertEquals("轮落定后状态必须清掉", false, repo.silentlyRefreshing)
            assertEquals(
                "轮落定后修订号前进 1（records 重拉的触发键）",
                revBefore + 1,
                repo.silentRevision,
            )
        }
    }
}
