package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import com.dvplayer.data.DvRepository
import com.dvplayer.data.LibraryPrefs
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToastDuration
import com.dvplayer.design.DvToastHost
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 源列表页「重新连接」的反馈状态机（Robolectric + Compose UI）：
 * 1. **手动刷新有反馈**：点击后头部立即出「正在连接」、`reconnecting` 占位、
 *    卡片点进「连接中」（busyOf 同源）；整轮结束发汇总 Toast、文案落回、
 *    源转绿，Toast 到期自动消失。此前刷新全程零反馈（按钮转圈只接启动
 *    建连的 `connecting`），用户感知「点了没反应」。
 * 2. **进页面静默补检查**：本页组合即触发 [DvRepository.silentRefresh]，
 *    只回填连接结果——不占手动刷新的转圈 / 灰点语义，网络「变好」后
 *    圆点与计数自动更新。
 *
 * 核心 JNI 在 JVM 上不可用：覆写 [DvRepository.reconnectOnce] 用闸门控制
 * 整轮完成时机，busy 集合、超时预算、汇总口径都走真实代码路径。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class SourceListRefreshFeedbackUiTest {

    @get:Rule
    val compose = createComposeRule()

    private fun server(id: String) = SourceConfig(
        id = id,
        name = id.uppercase(),
        kind = "emby",
        base = "http://10.0.0.14:8096",
    )

    private fun failedConn(id: String) = SourceConnection(
        id = id,
        name = id.uppercase(),
        kind = "emby",
        ok = false,
        error = "api error 401: Invalid username or password",
    )

    /**
     * 重连替身：每轮到达记一次 [attempts]，挂在 [gate] 上由测试控制完成
     * 时机；闸门打开后把源刷成已连接（模拟「网络恢复后重连成功」）。
     * [isolateSilent] = true 时隔离本页进入时的静默触发（手动刷新用例
     * 只要手动轮的声音）。
     */
    private class GatedRepo(
        context: Context,
        private val isolateSilent: Boolean,
    ) : DvRepository(context) {
        val gate = CompletableDeferred<Unit>()
        val attempts = RequestGate()

        override suspend fun records(): List<PlayRecord> = emptyList()

        override suspend fun reconnectOnce(
            cfg: SourceConfig,
            attemptedBase: Map<String, String>,
        ): Boolean {
            attempts.record()
            gate.await()
            connections[cfg.id] = SourceConnection(
                id = cfg.id,
                name = cfg.name,
                kind = cfg.kind,
                ok = true,
                latencyMs = 7,
            )
            return true
        }

        override suspend fun silentRefresh() {
            if (isolateSilent) return
            super.silentRefresh()
        }
    }

    private fun render(repo: DvRepository) {
        val prefs = LibraryPrefs(RuntimeEnvironment.getApplication())
        compose.setContent {
            DvTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize()) {
                    SourceListScreen(
                        repo = repo,
                        prefs = prefs,
                        onOpenSource = {},
                        onReconnect = {},
                        onAddSource = {},
                        onEditSource = {},
                        onDeleteSource = {},
                    )
                    // 生产里宿主在 PhoneApp 根部；这里随组合补上。
                    DvToastHost(Modifier.align(Alignment.BottomCenter))
                }
            }
        }
    }

    /** 转圈 / 圆点呼吸是循环动画：推进几帧让组合收敛再断言（同 PlayerPreparingStateUiTest）。 */
    private fun settleAnimations() {
        repeat(5) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    @Test
    fun `manual refresh shows connecting feedback then summary toast`() {
        val repo = GatedRepo(RuntimeEnvironment.getApplication(), isolateSilent = true)
        repo.addSource(server("s-refresh-1"))
        repo.addSource(server("s-refresh-2"))
        repo.connections["s-refresh-1"] = failedConn("s-refresh-1")
        repo.connections["s-refresh-2"] = failedConn("s-refresh-2")
        render(repo)
        compose.waitForIdle()
        awaitText(compose, "2 个源 · 0 个已连接 · 2 个需要处理")

        // 点刷新：工具栏按钮此前没有任何语义标识，现在挂 label 作
        // contentDescription（读屏可懂、自动化可点）。
        compose.onNodeWithContentDescription("重新连接").performClick()
        settleAnimations()

        // 忙相：两个源都进入重连、占着 reconnecting；头部立即出「正在连接」；
        // 卡片点进「连接中」（busyOf 与转圈 / 文案读同一份状态）。
        assertTrue("点击刷新后每个源都应进入一轮重连", repo.attempts.awaitAtLeast(compose, 2))
        assertEquals(setOf("s-refresh-1", "s-refresh-2"), repo.reconnecting)
        awaitText(compose, "正在连接", substring = true)
        assertTrue(
            "重连中的卡片点必须是「连接中」相",
            busyOf(repo, "s-refresh-1", repo.connections["s-refresh-1"]),
        )

        // 整轮结束：汇总 Toast、文案落回、源转绿。
        repo.gate.complete(Unit)
        settleAnimations()
        awaitText(compose, "已重连 2 源 · 2 成功", substring = true)
        awaitText(compose, "2 个源 · 2 个已连接")
        assertTrue("轮末 busy 必须清空", repo.reconnecting.isEmpty())

        // Toast 到期自动消失（SHORT 档）。
        compose.mainClock.advanceTimeBy(DvToastDuration.SHORT_MS)
        compose.waitForIdle()
        compose.onNodeWithText("已重连 2 源 · 2 成功", substring = true).assertDoesNotExist()
    }

    @Test
    fun `entering the page silently refreshes indicators without busy semantics`() {
        val repo = GatedRepo(RuntimeEnvironment.getApplication(), isolateSilent = false)
        repo.addSource(server("s-silent-1"))
        repo.addSource(server("s-silent-2"))
        repo.connections["s-silent-1"] = failedConn("s-silent-1")
        repo.connections["s-silent-2"] = failedConn("s-silent-2")
        render(repo)
        compose.waitForIdle()

        // 进页面触发静默健康检查：两个源都进入重连……
        assertTrue("进本页应触发一轮静默健康检查", repo.attempts.awaitAtLeast(compose, 2))
        // ……但不占手动刷新语义：reconnecting 空、无「正在连接」、无 Toast。
        assertTrue("静默轮不得占 reconnecting", repo.reconnecting.isEmpty())
        compose.onNodeWithText("正在连接", substring = true).assertDoesNotExist()
        compose.onNodeWithText("已重连", substring = true).assertDoesNotExist()

        // 网络「变好」后指示自动更新：源转绿、计数落定，不用点刷新。
        repo.gate.complete(Unit)
        settleAnimations()
        awaitText(compose, "2 个源 · 2 个已连接")
        assertTrue(repo.reconnecting.isEmpty())
    }
}
