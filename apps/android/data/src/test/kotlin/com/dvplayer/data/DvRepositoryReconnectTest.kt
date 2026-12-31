package com.dvplayer.data

import android.content.Context
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 重连的超时预算语义（[DvRepository.reconnect]）。
 *
 * 钉住两件事：
 * 1. **超时也解除 busy**：单轮重连卡住（慢源 / 核心读写锁 convoy）时
 *    `reconnecting` 必须清空、保留上一次连接状态——旧 bug 里顶栏刷新后
 *    `reconnecting` 一直占着，整页状态点全灰、失败原因也被挡掉；
 * 2. **正常路径回填**：重连结果照旧写进 [DvRepository.connections]。
 *
 * 核心 JNI 在 JVM 上不可用：覆写 [DvRepository.reconnectOnce] 注入慢 / 快
 * 一轮，与 `reconnect` 开 `open` 同一注入口径。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DvRepositoryReconnectTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun server(id: String) = SourceConfig(
        id = id,
        name = id.uppercase(),
        kind = "emby",
        base = "http://10.0.0.11:8096",
    )

    private fun failedConn(id: String) = SourceConnection(
        id = id,
        name = id.uppercase(),
        kind = "emby",
        ok = false,
        error = "api error 401: Invalid username or password",
    )

    @Before
    fun clearStore() {
        context.getSharedPreferences("dv_sources", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    /** 慢源：[reconnectOnce] 挂起到闸门打开；超时预算缩到 200ms。 */
    private class HangingRepo(context: Context) : DvRepository(context) {
        val gate = CompletableDeferred<Unit>()
        override val reconnectTimeoutMs: Long = 200

        override suspend fun reconnectOnce(
            cfg: SourceConfig,
            attemptedBase: Map<String, String>,
        ): Boolean {
            gate.await()
            return true
        }
    }

    @Test
    fun timedOutReconnectClearsBusyAndKeepsPreviousConnection() {
        runBlocking {
            val repo = HangingRepo(context)
            repo.addSource(server("s1"))
            repo.connections["s1"] = failedConn("s1")

            repo.reconnect("s1")

            assertTrue("超时后 reconnecting 必须清空，否则整页点一直灰", repo.reconnecting.isEmpty())
            assertEquals(
                "超时保留上一次连接状态，不伪造成功也不清空",
                failedConn("s1"),
                repo.connections["s1"],
            )
            repo.gate.complete(Unit)
        }
    }

    /** 快源：[reconnectOnce] 直接回填连接结果。 */
    private class FastRepo(context: Context) : DvRepository(context) {
        override suspend fun reconnectOnce(
            cfg: SourceConfig,
            attemptedBase: Map<String, String>,
        ): Boolean {
            connections[cfg.id] = SourceConnection(
                id = cfg.id,
                name = cfg.name,
                kind = cfg.kind,
                ok = true,
                latencyMs = 42,
            )
            return true
        }
    }

    @Test
    fun fastReconnectWritesConnectionAndClearsBusy() {
        runBlocking {
            val repo = FastRepo(context)
            repo.addSource(server("s1"))
            repo.connections["s1"] = failedConn("s1")

            repo.reconnect("s1")

            assertTrue(repo.reconnecting.isEmpty())
            assertEquals(true, repo.connections["s1"]?.ok)
            assertEquals(42L, repo.connections["s1"]?.latencyMs)
        }
    }

    /** 混合源：一个连得上、一个连不上，钉 [DvRepository.refreshAll] 的汇总口径。 */
    private class MixedRepo(context: Context) : DvRepository(context) {
        val attempted = mutableListOf<String>()

        override suspend fun reconnectOnce(
            cfg: SourceConfig,
            attemptedBase: Map<String, String>,
        ): Boolean {
            attempted += cfg.id
            connections[cfg.id] = if (cfg.name.endsWith("2")) {
                SourceConnection(
                    id = cfg.id,
                    name = cfg.name,
                    kind = cfg.kind,
                    ok = false,
                    error = "api error 401: Invalid username or password",
                )
            } else {
                SourceConnection(
                    id = cfg.id,
                    name = cfg.name,
                    kind = cfg.kind,
                    ok = true,
                    latencyMs = 9,
                )
            }
            return true
        }
    }

    @Test
    fun refreshAllReconnectsEveryNormalSourceAndSummarizes() {
        runBlocking {
            val repo = MixedRepo(context)
            repo.addSource(server("s1"))
            repo.addSource(server("s2"))
            repo.connections["s1"] = failedConn("s1")
            repo.connections["s2"] = failedConn("s2")

            val result = repo.refreshAll()

            assertEquals("全部常规源都应各重连一轮", setOf("s1", "s2"), repo.attempted.toSet())
            assertEquals(2, result.total)
            assertEquals("成功口径 = 轮末源可用", 1, result.succeeded)
            assertTrue("整轮结束后 busy 必须清空", repo.reconnecting.isEmpty())
            assertEquals(true, repo.connections["s1"]?.ok)
            assertEquals(false, repo.connections["s2"]?.ok)
        }
    }

    @Test
    fun refreshAllWithoutSourcesIsNoop() {
        runBlocking {
            val repo = FastRepo(context)
            val result = repo.refreshAll()
            assertEquals(0, result.total)
            assertEquals(0, result.succeeded)
        }
    }
}