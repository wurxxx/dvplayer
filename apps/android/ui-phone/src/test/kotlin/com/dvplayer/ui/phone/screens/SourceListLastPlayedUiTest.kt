package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import com.dvplayer.data.DvRepository
import com.dvplayer.data.LastPlayedStore
import com.dvplayer.data.LibraryPrefs
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * 源卡片「最后播放」的合并语义与 records 重拉协同（Robolectric + Compose UI）。
 *
 * 1. **合并口径**：这轮「有回话」的源（连接成功且 [DvRepository.records] 返回了
 *    它的条目）以新值覆盖磁盘快照；有回话但确实没有 last_played → 清掉旧值
 *    （服务器那边的记录没了就该跟着没，否则卡片永远停在旧值）；这轮没回话的源
 *    （未连接 / 失败）旧值照留——不在网络抖动时把已有数据刷没。
 * 2. **重拉协同**：进页面（含从播放器返回、回前台）触发的静默健康检查轮中
 *    置起 [DvRepository.silentlyRefreshing]（records 让路）、落定令
 *    [DvRepository.silentRevision] 前进（records 重跑的触发键）——每落定
 *    一轮恰好重拉一遍，不会在一轮之内拉两遍。
 *
 * 核心 JNI 在 JVM 上不可用：覆写 [DvRepository.records] 注入夹具、覆写
 * [DvRepository.reconnectOnce] 控制静默轮时机；合并与 effect 编排走真实代码路径。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class SourceListLastPlayedUiTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var store: LastPlayedStore

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("dv_sources", Context.MODE_PRIVATE)
            .edit().clear().commit()
        File(context.filesDir, "dv_last_played.json").delete()
        store = LastPlayedStore.forContext(context)
    }

    private fun server(id: String) = SourceConfig(
        id = id,
        name = id.uppercase(),
        kind = "emby",
        base = "http://10.0.0.15:8096",
    )

    private fun okConn(id: String) = SourceConnection(
        id = id,
        name = id.uppercase(),
        kind = "emby",
        ok = true,
        latencyMs = 5,
    )

    /** 夹具记录：[lastPlayed] 单位秒（与核心口径一致）；null = 服务器没回该字段。 */
    private fun record(sourceId: String, lastPlayed: Long?) = PlayRecord(
        itemId = "item-$sourceId",
        title = "作品-$sourceId",
        sourceId = sourceId,
        positionSeconds = 100,
        durationSeconds = 1000,
        lastPlayed = lastPlayed,
    )

    /**
     * 测试替身：[recordsFixture] 注入 records() 的返回；静默轮挂在 [gate] 上
     * 由测试控制完成时机（[isolateSilent] = true 时隔离进页面的静默触发）。
     */
    private class MergeRepo(
        context: Context,
        private val isolateSilent: Boolean,
        private val recordsFixture: List<PlayRecord>,
    ) : DvRepository(context) {
        val recordsGate = RequestGate()
        val attemptsGate = RequestGate()
        var gate = CompletableDeferred<Unit>()

        override suspend fun records(): List<PlayRecord> {
            recordsGate.record()
            return recordsFixture
        }

        override suspend fun reconnectOnce(
            cfg: SourceConfig,
            attemptedBase: Map<String, String>,
        ): Boolean {
            attemptsGate.record()
            gate.await()
            return false
        }

        override suspend fun silentRefresh() {
            if (isolateSilent) return
            super.silentRefresh()
        }
    }

    private fun render(repo: DvRepository) {
        compose.setContent {
            DvTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize()) {
                    SourceListScreen(
                        repo = repo,
                        prefs = LibraryPrefs(RuntimeEnvironment.getApplication()),
                        onOpenSource = {},
                        onReconnect = {},
                        onAddSource = {},
                        onEditSource = {},
                        onDeleteSource = {},
                    )
                }
            }
        }
    }

    /** 等磁盘快照落到 [expected]（合并结果即回写它）；超时用实际值断言。 */
    private fun awaitStore(expected: Map<String, Long>) {
        val deadline = System.nanoTime() + RETENTION_TIMEOUT_MS * 1_000_000
        while (store.load() != expected) {
            compose.waitForIdle()
            if (System.nanoTime() >= deadline) break
            Thread.sleep(10)
        }
        assertEquals(expected, store.load())
    }

    @Test
    fun mergeOverwritesAnsweredSourcesAndClearsThoseTrulyWithoutLastPlayed() {
        val repo = MergeRepo(
            RuntimeEnvironment.getApplication(),
            isolateSilent = true,
            // s-a：有回话且有新值；s-b：有回话但没回 last_played；
            // s-c：连得上但这轮 records 没带它；s-d 不在夹具里且连接失败。
            recordsFixture = listOf(record("s-a", 999), record("s-b", null)),
        )
        listOf("s-a", "s-b", "s-c", "s-d").forEach { repo.addSource(server(it)) }
        repo.connections["s-a"] = okConn("s-a")
        repo.connections["s-b"] = okConn("s-b")
        repo.connections["s-c"] = okConn("s-c")
        repo.connections["s-d"] = SourceConnection(
            id = "s-d",
            name = "S-D",
            kind = "emby",
            ok = false,
            error = "timeout",
        )
        store.save(
            mapOf("s-a" to 111L, "s-b" to 222L, "s-c" to 333L, "s-d" to 444L),
        )

        render(repo)
        compose.waitForIdle()
        assertTrue("records 应被重拉", repo.recordsGate.awaitAtLeast(compose, 1))
        // s-a 覆盖新值（秒 → 毫秒）；s-b 有回话但没值 → 清；
        // s-c 有回话缺位（records 没带它）→ 留；s-d 没回话 → 留。
        awaitStore(mapOf("s-a" to 999_000L, "s-c" to 333L, "s-d" to 444L))
        compose.waitForIdle()
        assertEquals("一轮合并只该拉一遍 records", 1, repo.recordsGate.count())
    }

    @Test
    fun recordsRefetchWaitsForSilentRoundAndRunsExactlyOncePerRound() {
        val repo = MergeRepo(
            RuntimeEnvironment.getApplication(),
            isolateSilent = false,
            recordsFixture = listOf(record("s-a", 999)),
        )
        repo.addSource(server("s-a"))
        repo.connections["s-a"] = okConn("s-a")
        store.save(mapOf("s-a" to 111L))

        render(repo)
        compose.waitForIdle()

        // 进页面触发静默轮：records 等它落定，轮中不拉。
        assertTrue(
            "进本页应触发一轮静默健康检查",
            repo.attemptsGate.awaitAtLeast(compose, 1),
        )
        assertEquals("静默轮在跑时不应拉 records", 0, repo.recordsGate.count())

        // 轮落定：恰好重拉一遍（不是零遍，也不是轮中轮末各一遍）。
        repo.gate.complete(Unit)
        compose.waitForIdle()
        assertTrue("静默轮落定后应重拉 records", repo.recordsGate.awaitAtLeast(compose, 1))
        compose.waitForIdle()
        assertEquals("一轮落定恰好对应一遍重拉", 1, repo.recordsGate.count())
        awaitStore(mapOf("s-a" to 999_000L))

        // 第二轮静默轮（宿主「回前台」补检查走同一条路）：轮挂在后台线程，
        // 主线程持续 pump 组合——与真实应用一致，状态旗标的升起 / 回落都被
        // 组合观察到；落定后再恰好一遍重拉。
        val bgScope = CoroutineScope(Dispatchers.Default)
        try {
            repo.gate = CompletableDeferred()
            bgScope.launch { repo.silentRefresh() }
            assertTrue("第二轮静默轮应启动", repo.attemptsGate.awaitAtLeast(compose, 2))
            assertEquals("第二轮在跑时不应拉 records", 1, repo.recordsGate.count())
            repo.gate.complete(Unit)
            compose.waitForIdle()
            assertTrue("第二轮落定后应重拉 records", repo.recordsGate.awaitAtLeast(compose, 2))
            compose.waitForIdle()
            assertEquals("第二轮落定后总共恰好两遍重拉", 2, repo.recordsGate.count())
        } finally {
            bgScope.cancel()
        }
    }
}