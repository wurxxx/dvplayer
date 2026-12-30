package com.dvplayer.ui.tv

import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.dvplayer.core.ItemSource
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.Page
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.HomeFeed
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.SearchAggregate
import com.dvplayer.data.SearchPrefs
import com.dvplayer.data.SearchScopeKinds
import com.dvplayer.data.SearchScopeMember
import com.dvplayer.data.SearchScopeSelection
import com.dvplayer.data.TvKeyboardPrefs
import com.dvplayer.data.TvSourcePrefs
import com.dvplayer.data.discover.DiscoverStore
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * TV 隐私服务器端到端与弹窗链路 Robolectric 覆盖：长按锚点焦点与透传、隐藏列表过滤、
 * 密码内联报错与符号键盘、BACK 行焦点归还、管理三动作、表单事务保存回滚、隐私库 overlay
 * 返回层级与网盘子目录返回、常规首页/观看/搜索隔离。
 *
 * 点击统一走 `SemanticsActions.OnClick`（不注入触屏事件，避免把环境切进触摸模式导致
 * clickable 行无法聚焦、焦点归还失真）；长按用协程计时配合时钟与 looper 推进跨过 500ms。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvPrivateSourceFlowUiTest : TvScreenTestBase() {

    @Before
    fun setUp() {
        clearTvTestState(context)
        blockNetworkFast()
        TvInitialIndexCache.clear()
    }

    @After
    fun tearDown() {
        TvInitialIndexCache.clear()
    }

    private fun SemanticsNodeInteraction.clickSemantic() {
        performSemanticsAction(SemanticsActions.OnClick) { it() }
    }

    private fun hasClick(semantics: SemanticsNodeInteraction): Boolean =
        semantics.fetchSemanticsNode().config.contains(SemanticsActions.OnClick)

    private fun awaitText(text: String) {
        try {
            awaitUi {
                compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: Exception) {
            throw AssertionError("等待文本超时: $text", e)
        }
    }

    private fun typeKeys(vararg keys: String) {
        keys.forEach { key ->
            compose.onNode(hasText(key) and hasClickAction()).clickSemantic()
            settle()
        }
    }

    private fun advanceHoldPast500Ms(ms: Long = 600) {
        compose.mainClock.advanceTimeBy(ms)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        settle()
    }

    private fun holdAnchorUntilTrigger(anchorText: String = "媒体源") {
        val anchor = compose.onNodeWithText(anchorText)
        anchor.performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        anchor.assertIsFocused()
        anchor.performKeyInput { keyDown(Key.DirectionCenter) }
        advanceHoldPast500Ms(600)
        anchor.performKeyInput { keyUp(Key.DirectionCenter) }
        settle()
    }

    private fun renderRoot(repo: FakeDvRepo, sourcePrefs: TvSourcePrefs = TvSourcePrefs(context)) {
        val feed = HomeFeed(repo) { sourcePrefs.activeSourceId.ifBlank { null } }
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvRoot(
                        feed = feed,
                        sourcePrefs = sourcePrefs,
                        discoverPrefs = DiscoverPrefs(context),
                        discoverStore = DiscoverStore(context, repo),
                        appearance = AppearancePrefs(context),
                        playback = PlaybackPrefs(context),
                        searchPrefs = SearchPrefs(context),
                        keyboard = TvKeyboardPrefs(context),
                        onOpenDetail = {},
                        onPlayItem = {},
                    )
                }
            }
        }
        settle()
    }

    private fun openSettingsTab() {
        TvKeyHook.onSettingsKey!!.invoke()
        awaitText("当前源")
        advanceFrames(15)
        settle()
    }

    // ------------------------------------------------------------ 长按锚点与列表过滤

    @Test
    fun `long press modifier is focusable, short ok silent and arrows pass through to next focusable`() {
        var triggered = 0
        compose.setContent {
            DvTheme(darkTheme = true) {
                androidx.compose.foundation.layout.Column {
                    Text(
                        "媒体源",
                        Modifier.tvPrivateLongPress(onTrigger = { triggered++ }),
                    )
                    Text(
                        "下一个可聚焦项",
                        Modifier
                            .focusable()
                            .padding(8.dp),
                    )
                }
            }
        }
        val anchor = compose.onNodeWithText("媒体源")
        anchor.performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        anchor.assertIsFocused()

        // 短按 OK：不触发长按回调，焦点留在锚点上。
        anchor.performKeyInput { pressKey(Key.DirectionCenter) }
        settle()
        assertEquals(0, triggered)
        anchor.assertIsFocused()

        // 方向键透传：按下方向键焦点移到下一个可聚焦控件。
        anchor.performKeyInput { pressKey(Key.DirectionDown) }
        settle()
        anchor.assertIsNotFocused()
        compose.onNodeWithText("下一个可聚焦项").assertIsFocused()

        // 500ms 长按触发恰好一次。
        anchor.performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        anchor.performKeyInput { keyDown(Key.DirectionCenter) }
        advanceHoldPast500Ms(600)
        anchor.performKeyInput { keyUp(Key.DirectionCenter) }
        assertEquals(1, triggered)
    }

    @Test
    fun `long press 500ms opens hidden list and settings list only shows normal source`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("n", "普通客厅源")
            seedSource("h", "私密隐藏源")
            seedPrivateRecord("h", null)
        }
        renderRoot(repo)
        openSettingsTab()

        compose.onNodeWithText("普通客厅源").assertExists()
        compose.onNodeWithText("私密隐藏源").assertDoesNotExist()

        holdAnchorUntilTrigger()

        compose.onNodeWithText("私密隐藏源").assertExists()
        compose.onNodeWithText("输入隐私密码").assertDoesNotExist()
        assertEquals(1, compose.onAllNodesWithText("普通客厅源").fetchSemanticsNodes().size)
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        compose.onNodeWithText(TvPrivateListTitle).assertDoesNotExist()
        compose.onNodeWithText("私密隐藏源").assertDoesNotExist()
    }

    @Test
    fun `long press with only normal sources or orphan privacy records is silent`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("n", "普通客厅")
            seedPrivateRecord("deleted-source", null)
        }
        assertTrue(repo.liveHiddenConfigs.isEmpty())
        renderRoot(repo)
        openSettingsTab()

        val anchor = compose.onNodeWithText("媒体源")
        anchor.performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        anchor.performKeyInput { keyDown(Key.DirectionCenter) }
        advanceHoldPast500Ms(650)
        anchor.performKeyInput { keyUp(Key.DirectionCenter) }
        compose.onNodeWithText(TvPrivateListTitle).assertDoesNotExist()
    }

    @Test
    fun `source switch picker only offers all and normal sources`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("n", "普通源")
            seedSource("h", "隐藏源名")
            seedPrivateRecord("h", null)
        }
        val prefs = TvSourcePrefs(context).apply { setActive("h") }
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvSettingsScreen(
                        repo = repo,
                        playback = PlaybackPrefs(context),
                        appearance = AppearancePrefs(context),
                        discoverPrefs = DiscoverPrefs(context),
                        sourcePrefs = prefs,
                        keyboard = TvKeyboardPrefs(context),
                    )
                }
            }
        }
        compose.onNodeWithText("隐藏源名").assertDoesNotExist()
        compose.onNodeWithText("当前源").clickSemantic()
        awaitText("切换源")
        assertTrue(compose.onAllNodesWithText("全部源").fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithText("普通源").fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithText("隐藏源名").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 密码框与管理面板

    @Test
    fun `password wrong shows inline error and keeps dialog and symbols keyboard types symbols`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("d1", "隐藏甲")
            seedPrivateRecord("d1", "d1pass")
        }
        compose.setContent {
            DvTheme(darkTheme = true) {
                var flow by remember { mutableStateOf<TvPrivateFlow>(TvPrivateFlow.SourceList()) }
                TvPrivateSourceDialogs(
                    repo = repo,
                    flow = flow,
                    onFlowChange = { flow = it },
                    onOpenSource = { },
                    onClose = { flow = TvPrivateFlow.None },
                )
            }
        }
        compose.onNodeWithText("隐藏甲").clickSemantic()
        awaitText("输入隐私密码")
        compose.onNodeWithText(TvPrivateListTitle).assertDoesNotExist()

        compose.onNodeWithText("符号").clickSemantic()
        compose.onNodeWithText("!").assertExists()
        compose.onNodeWithText("!").clickSemantic()
        compose.onNodeWithText("字母").clickSemantic()
        typeKeys("x")
        compose.onNodeWithText("••").assertExists()
        compose.onNodeWithText("完成").clickSemantic()
        awaitText(TvPrivateWrongPasswordText)
        compose.onNodeWithText("输入隐私密码").assertExists()
        compose.onNodeWithText("••").assertExists()
    }

    @Test
    fun `correct privacy password unlocks and enters source once`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("d", "密码源")
            seedPrivateRecord("d", "ab")
        }
        var openedId: String? = null
        compose.setContent {
            DvTheme(darkTheme = true) {
                var flow by remember { mutableStateOf<TvPrivateFlow>(TvPrivateFlow.Password("d")) }
                TvPrivateSourceDialogs(
                    repo = repo,
                    flow = flow,
                    onFlowChange = { flow = it },
                    onOpenSource = { openedId = it.id },
                    onClose = {},
                )
            }
        }
        typeKeys("a", "b")
        compose.onNodeWithText("完成").clickSemantic()
        awaitUi { openedId == "d" }
        assertEquals(listOf("d"), repo.unlockCalls.toList())
    }

    @Test
    fun `password back returns to list and restores focus to originating row`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("d1", "隐藏甲")
            seedPrivateRecord("d1", "p1")
            seedSource("d2", "隐藏乙")
            seedPrivateRecord("d2", "p2")
        }
        compose.setContent {
            DvTheme(darkTheme = true) {
                var flow by remember { mutableStateOf<TvPrivateFlow>(TvPrivateFlow.SourceList()) }
                TvPrivateSourceDialogs(
                    repo = repo,
                    flow = flow,
                    onFlowChange = { flow = it },
                    onOpenSource = { },
                    onClose = { flow = TvPrivateFlow.None },
                )
            }
        }
        val secondRow = compose.onNodeWithText("隐藏乙")
        secondRow.performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        secondRow.assertIsFocused()
        secondRow.performKeyInput { pressKey(Key.DirectionCenter) }
        awaitText("输入隐私密码")

        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        compose.onNodeWithText("输入隐私密码").assertDoesNotExist()
        compose.onNodeWithText(TvPrivateListTitle).assertExists()
        // 列表重新组合后的焦点归还协程带短延迟重试，推进时钟/looper 让重试落地。
        repeat(10) { advanceHoldPast500Ms(50) }
        compose.onNodeWithText("隐藏乙").assertIsFocused()
    }

    @Test
    fun `already mounted private source still asks password on every selection`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("b", "已挂载隐私源")
            seedPrivateRecord("b", "abcd")
            markConnected("b", "已挂载隐私源")
        }
        compose.setContent {
            DvTheme(darkTheme = true) {
                var flow by remember { mutableStateOf<TvPrivateFlow>(TvPrivateFlow.SourceList()) }
                TvPrivateSourceDialogs(
                    repo = repo,
                    flow = flow,
                    onFlowChange = { flow = it },
                    onOpenSource = { },
                    onClose = { flow = TvPrivateFlow.None },
                )
            }
        }
        compose.onNodeWithText("已挂载隐私源").clickSemantic()
        awaitText("输入隐私密码")
        assertTrue(repo.unlockCalls.isEmpty())
    }

    @Test
    fun `unlock failure stays in list with error and retry can enter without persisting active source`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("h", "离线测试源")
            seedPrivateRecord("h", null)
            unlockBehavior = { cfg ->
                SourceConnection(id = cfg.id, name = cfg.name, kind = cfg.kind, ok = false, error = "connection refused")
            }
        }
        var opened: SourceConfig? = null
        compose.setContent {
            DvTheme(darkTheme = true) {
                var flow by remember { mutableStateOf<TvPrivateFlow>(TvPrivateFlow.SourceList()) }
                TvPrivateSourceDialogs(
                    repo = repo,
                    flow = flow,
                    onFlowChange = { flow = it },
                    onOpenSource = { opened = it },
                    onClose = { flow = TvPrivateFlow.None },
                )
            }
        }
        compose.onNodeWithText("离线测试源").clickSemantic()
        awaitUi { compose.onAllNodesWithText("连接失败：", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertNull(opened)
        assertTrue(repo.isPrivateSource("h"))

        val prefs = TvSourcePrefs(context)
        repo.unlockBehavior = { cfg ->
            SourceConnection(id = cfg.id, name = cfg.name, kind = cfg.kind, ok = true)
        }
        compose.onNodeWithText("离线测试源").clickSemantic()
        awaitUi { opened?.id == "h" }
        assertEquals("", prefs.activeSourceId)
    }

    @Test
    fun `manage verifies current password first before opening panel`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("c", "管理目标源")
            seedPrivateRecord("c", "abc")
        }
        compose.setContent {
            DvTheme(darkTheme = true) {
                var flow by remember { mutableStateOf<TvPrivateFlow>(TvPrivateFlow.SourceList()) }
                TvPrivateSourceDialogs(
                    repo = repo,
                    flow = flow,
                    onFlowChange = { flow = it },
                    onOpenSource = { },
                    onClose = { flow = TvPrivateFlow.None },
                )
            }
        }
        compose.onNodeWithText("管理").clickSemantic()
        awaitText("验证当前隐私密码")
        typeKeys("x")
        compose.onNodeWithText("完成").clickSemantic()
        awaitText(TvPrivateWrongPasswordText)
        compose.onNodeWithText("验证当前隐私密码").assertExists()

        typeKeys("⌫", "a", "b", "c")
        compose.onNodeWithText("完成").clickSemantic()
        awaitText("已设置隐私密码")
        compose.onNodeWithText("隐私管理 · 管理目标源").assertExists()
    }

    @Test
    fun `manage change save requires non empty draft`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("c", "管理目标源")
            seedPrivateRecord("c", "curpass")
        }
        compose.setContent {
            DvTheme(darkTheme = true) {
                var flow by remember { mutableStateOf<TvPrivateFlow>(TvPrivateFlow.Manage("c")) }
                TvPrivateSourceDialogs(
                    repo = repo,
                    flow = flow,
                    onFlowChange = { flow = it },
                    onOpenSource = { },
                    onClose = {},
                )
            }
        }
        awaitText("已设置隐私密码")
        assertFalse(hasClick(compose.onNodeWithText("保存新密码")))
        assertTrue(runBlocking { repo.verifyPrivatePassword("c", "curpass") })

        compose.onNodeWithText("输入新隐私密码").clickSemantic()
        typeKeys("n", "e", "w")
        compose.onAllNodesWithText("完成")[0].clickSemantic()
        compose.onNodeWithText("保存新密码").clickSemantic()
        awaitText("隐私密码已更新")
        assertTrue(runBlocking { repo.verifyPrivatePassword("c", "new") })
        assertFalse(runBlocking { repo.verifyPrivatePassword("c", "curpass") })
        assertTrue(repo.isPrivateSource("c"))
    }

    @Test
    fun `clear password confirm focuses cancel by default and unhide reveals source in normal list`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("c", "待清除源")
            seedPrivateRecord("c", "oldpw")
        }
        var closedList by mutableStateOf(false)
        compose.setContent {
            DvTheme(darkTheme = true) {
                var flow by remember { mutableStateOf<TvPrivateFlow>(TvPrivateFlow.Manage("c")) }
                if (flow != TvPrivateFlow.None) {
                    TvPrivateSourceDialogs(
                        repo = repo,
                        flow = flow,
                        onFlowChange = { flow = it },
                        onOpenSource = { },
                        onClose = {
                            flow = TvPrivateFlow.None
                            closedList = true
                        },
                    )
                } else {
                    Text(
                        repo.normalConfigs.firstOrNull()?.name ?: "无普通源",
                        color = DvTheme.palette.text,
                    )
                }
            }
        }
        awaitText("已设置隐私密码")

        compose.onNodeWithText("清除隐私密码").clickSemantic()
        awaitText("清除隐私密码？")
        repeat(10) { advanceHoldPast500Ms(50) }
        compose.onNodeWithText("取消").assertIsFocused()
        compose.onNodeWithText("取消").performKeyInput { pressKey(Key.DirectionCenter) }
        settle()
        compose.onNodeWithText("清除隐私密码？").assertDoesNotExist()
        assertTrue(runBlocking { repo.privacyStore.get("c")!!.hasPassword })

        compose.onNodeWithText("清除隐私密码").clickSemantic()
        awaitText("清除隐私密码？")
        compose.onAllNodesWithText("清除隐私密码")[1].clickSemantic()
        awaitUi { repo.privacyState["c"]?.hasPassword == false }
        assertTrue(repo.isPrivateSource("c"))

        compose.onNodeWithText("取消隐藏").clickSemantic()
        awaitUi { !repo.isPrivateSource("c") }
        assertNull(repo.privacyStore.get("c"))
        awaitUi { closedList }
        compose.onNodeWithText("待清除源").assertExists()
    }

    @Test
    fun `passwordless hidden source manages directly without verification`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("free", "免密源")
            seedPrivateRecord("free", null)
        }
        compose.setContent {
            DvTheme(darkTheme = true) {
                var flow by remember { mutableStateOf<TvPrivateFlow>(TvPrivateFlow.SourceList()) }
                TvPrivateSourceDialogs(
                    repo = repo,
                    flow = flow,
                    onFlowChange = { flow = it },
                    onOpenSource = { },
                    onClose = {},
                )
            }
        }
        compose.onNodeWithText("管理").clickSemantic()
        awaitText("无隐私密码")
        compose.onNodeWithText("验证当前隐私密码").assertDoesNotExist()
    }

    @Test
    fun `unsupported version passwordless record still requires password and manage verification`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("legacy", "旧版本隐私源")
            privacyStore.save(
                "legacy",
                com.dvplayer.core.privacy.PrivacySourceRecord(
                    v = 99,
                    hasPassword = false,
                    salt = "",
                    iterations = 0,
                    hash = "",
                ),
            )
            reloadPrivacyRecords()
        }
        var opened: String? = null
        compose.setContent {
            DvTheme(darkTheme = true) {
                var flow by remember { mutableStateOf<TvPrivateFlow>(TvPrivateFlow.SourceList()) }
                TvPrivateSourceDialogs(
                    repo = repo,
                    flow = flow,
                    onFlowChange = { flow = it },
                    onOpenSource = { opened = it.id },
                    onClose = { flow = TvPrivateFlow.None },
                )
            }
        }
        compose.onNodeWithText("旧版本隐私源").clickSemantic()
        awaitText("输入隐私密码")
        assertNull(opened)
        assertTrue(repo.unlockCalls.isEmpty())
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        compose.onNodeWithText(TvPrivateListTitle).assertExists()
        compose.onNodeWithText("有密码").assertExists()

        compose.onNodeWithText("管理").clickSemantic()
        awaitText("验证当前隐私密码")
        compose.onNodeWithText("隐私管理 · 旧版本隐私源").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 表单事务保存

    @Test
    fun `form privacy save rolls back privacy when addSource throws and never reconnects`() {
        val repo = FakeDvRepo(context).apply {
            addSourceError = IllegalStateException("模拟凭据存储失败")
        }
        var dismissed = false
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvSourceFormDialog(
                        initial = null,
                        presetKind = "emby",
                        onDismiss = { dismissed = true },
                    )
                }
            }
        }
        compose.onNodeWithContentDescription("隐私服务器").clickSemantic()
        settle()
        compose.onNodeWithText("留空免密").performScrollTo()
        compose.onNodeWithText("留空免密").clickSemantic()
        awaitText("设置隐私密码（留空免密）")
        typeKeys("a", "b")
        compose.onNodeWithText("完成").clickSemantic()
        settle()

        compose.onNodeWithText("192.168.1.10").performScrollTo()
        compose.onNodeWithText("192.168.1.10").clickSemantic()
        typeKeys("c")
        compose.onNodeWithText("完成").clickSemantic()
        settle()

        compose.onNodeWithText("添加并连接").clickSemantic()
        awaitText("模拟凭据存储失败")
        assertFalse(dismissed)
        compose.onNodeWithText("添加 Emby").assertExists()
        assertTrue(repo.reconnectCalls.isEmpty())
        assertTrue(repo.configs.isEmpty())
        assertTrue(repo.privacyRecords.isEmpty())
        val spValues = context.getSharedPreferences("dv_sources", android.content.Context.MODE_PRIVATE)
            .all.values.joinToString("|")
        assertFalse(spValues.contains("hasPassword"))
    }

    @Test
    fun `form privacy success saves record without reconnect`() {
        val repo = FakeDvRepo(context)
        var dismissed = false
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvSourceFormDialog(
                        initial = null,
                        presetKind = "emby",
                        onDismiss = { dismissed = true },
                    )
                }
            }
        }
        compose.onNodeWithText("192.168.1.10").performScrollTo()
        compose.onNodeWithText("192.168.1.10").clickSemantic()
        typeKeys("d")
        compose.onNodeWithText("完成").clickSemantic()
        settle()

        compose.onNodeWithContentDescription("隐私服务器").clickSemantic()
        settle()
        compose.onNodeWithText("添加并连接").clickSemantic()
        awaitUi { dismissed }
        assertTrue(repo.reconnectCalls.isEmpty())
        val saved = repo.configs.single()
        assertNotNull(repo.privacyStore.get(saved.id))
        assertFalse(repo.privacyStore.get(saved.id)!!.hasPassword)
    }

    @Test
    fun `cloud edit dialog includes privacy toggle and saves via transaction callback`() {
        val repo = FakeDvRepo(context)
        val cfg = SourceConfig(
            id = "cloud1",
            name = "网盘甲",
            kind = "p115",
            base = "",
            credential = "existing-cred",
            account = "acc",
        )
        var dismissed = false
        var savedConfig: SourceConfig? = null
        var savedPassword: String? = null
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvSourceFormDialog(
                        initial = cfg,
                        presetKind = null,
                        onDismiss = { dismissed = true },
                        onSavePrivate = { c, pw, done ->
                            savedConfig = c
                            savedPassword = pw
                            done(true, null)
                        },
                    )
                }
            }
        }
        awaitText("编辑 115 网盘")
        compose.onNodeWithContentDescription("隐私服务器").clickSemantic()
        awaitText("保存隐私设置")
        compose.onNodeWithText("保存隐私设置").clickSemantic()
        awaitUi { dismissed }
        assertEquals("cloud1", savedConfig?.id)
        assertEquals("existing-cred", savedConfig?.credential)
        assertEquals("acc", savedConfig?.account)
        assertEquals("", savedPassword)
        assertTrue(repo.reconnectCalls.isEmpty())
    }

    // ------------------------------------------------------------ 隐私库 overlay 返回层级

    @Test
    fun `private session overlay back closes grid then overlay and coexists with global hubLibraryOpen`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("h", "私密库源")
            seedPrivateRecord("h", null)
            libraryResult = listOf(
                MediaLibrary(id = "lib-h1", title = "私密电影库", sourceId = "h"),
                MediaLibrary(id = "lib-h2", title = "私密隐藏分类", sourceId = "h", category = "hidden"),
            )
            itemsResult = Page()
        }
        var privateSourceId by mutableStateOf<String?>("h")
        var globalHubOpen by mutableStateOf(false)
        compose.setContent {
            DvTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize()) {
                    Text("底层设置页")
                    if (privateSourceId != null) {
                        TvPrivateSessionOverlay(
                            repo = repo,
                            sourceId = privateSourceId!!,
                            onClose = { privateSourceId = null },
                            onOpenDetail = {},
                        )
                    }
                    if (globalHubOpen) {
                        Box(Modifier.fillMaxSize().background(DvTheme.palette.background)) {
                            BackHandler(enabled = true) { globalHubOpen = false }
                            Text("全局网格覆盖层")
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("私密电影库").assertExists()
        compose.onNodeWithText("私密隐藏分类").assertDoesNotExist()
        compose.onNodeWithText("私密电影库").clickSemantic()
        compose.onNodeWithText("返回").assertExists()

        globalHubOpen = true
        compose.onNodeWithText("全局网格覆盖层").assertExists()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertFalse(globalHubOpen)
        assertEquals("h", privateSourceId)

        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals("h", privateSourceId)
        compose.onNodeWithText("返回").assertDoesNotExist()
        compose.onNodeWithText("私密电影库").assertExists()

        compose.onNodeWithText("私密电影库").clickSemantic()
        compose.onNodeWithText("返回").assertExists()
        privateSourceId = null
        settle()
        compose.onNodeWithText("私密电影库").assertDoesNotExist()
        compose.onNodeWithText("返回").assertDoesNotExist()

        privateSourceId = "h"
        settle()
        compose.onNodeWithText("返回").assertDoesNotExist()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertNull(privateSourceId)
        compose.onNodeWithText("底层设置页").assertExists()
    }

    @Test
    fun `private cloud session pops folder before closing and uses scoped catalog sources`() {
        val payloads = CopyOnWriteArrayList<String>()
        val repo = FakeDvRepo(context)
        repo.addSource(
            SourceConfig(
                id = "q",
                name = "私密云盘",
                kind = "p115",
                base = "",
                credential = "",
            ),
        )
        repo.seedPrivateRecord("q", null)
        repo.catalog.gateway = { payload ->
            payloads += payload
            when {
                payload.contains("\"op\":\"home\"") ->
                    """{"ok":true,"data":{"shortcuts":[],"libraries":[]}}"""
                payload.contains("\"op\":\"page\"") -> {
                    val isSub = payload.contains("\"raw\":\"sub1\"") || payload.contains("\"id\":\"sub1\"")
                    if (isSub) {
                        """{"ok":true,"data":{"nodes":[{"source":"q","raw":"sub2","name":"第二层子目录","kind":"folder"}],"next":null}}"""
                    } else {
                        """{"ok":true,"data":{"nodes":[{"source":"q","raw":"sub1","name":"第一层子目录","kind":"folder"}],"next":null}}"""
                    }
                }
                else -> """{"ok":true,"data":{}}"""
            }
        }
        var closed by mutableStateOf(0)
        compose.setContent {
            DvTheme(darkTheme = true) {
                TvPrivateSessionOverlay(
                    repo = repo,
                    sourceId = "q",
                    onClose = { closed++ },
                    onOpenDetail = {},
                )
            }
        }
        awaitText("浏览网盘文件")
        compose.onNodeWithText("浏览网盘文件").clickSemantic()
        awaitText("第一层子目录")

        compose.onNode(hasText("第一层子目录") and hasClickAction()).clickSemantic()
        awaitText("第二层子目录")

        val pagePayloads = payloads.filter { it.contains("\"op\":\"page\"") }
        assertTrue(pagePayloads.isNotEmpty())
        pagePayloads.forEach { p ->
            assertTrue(p.contains("\"id\":\"q\""))
            assertFalse(p.contains("\"id\":\"other\""))
        }

        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(0, closed)
        awaitText("第一层子目录")
        compose.onNodeWithText("浏览网盘文件").assertDoesNotExist()

        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(0, closed)
        awaitText("浏览网盘文件")
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(1, closed)
    }

    // ------------------------------------------------------------ TvRoot 集成与常规面过滤

    @Test
    fun `TvRoot long press passwordless source enters private overlay and back returns to settings without back stack`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("n", "普通源")
            seedSource("h", "隐藏无密码源")
            seedPrivateRecord("h", null)
            libraryResult = listOf(MediaLibrary(id = "lib-h", title = "隐藏源电影库", sourceId = "h"))
        }
        val sourcePrefs = TvSourcePrefs(context).apply { setActive("n") }
        renderRoot(repo, sourcePrefs)
        openSettingsTab()

        holdAnchorUntilTrigger()

        compose.onNodeWithText("隐藏无密码源").clickSemantic()
        awaitText("隐藏源电影库")
        assertTrue(repo.unlockCalls.contains("h"))
        assertEquals("n", sourcePrefs.activeSourceId)

        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        compose.onNodeWithText("隐藏源电影库").assertDoesNotExist()
        compose.onNodeWithText("当前源").assertExists()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        compose.onNodeWithText("隐藏源电影库").assertDoesNotExist()
        assertEquals("n", sourcePrefs.activeSourceId)
    }

    private fun seedHiddenAndNormalMounted() = FakeDvRepo(context).apply {
        seedSource("n", "普通源")
        seedSource("h", "隐藏已挂载源")
        seedPrivateRecord("h", null)
        markConnected("n", "普通源")
        markConnected("h", "隐藏已挂载源")
        libraryResult = listOf(
            MediaLibrary(id = "lib-n", title = "普通电影库", sourceId = "n"),
            MediaLibrary(id = "lib-h", title = "隐藏专属库", sourceId = "h"),
        )
        recordsResult = listOf(
            PlayRecord(itemId = "n:m1", title = "普通片", sourceId = "n", positionSeconds = 10, durationSeconds = 100),
            PlayRecord(itemId = "h:m2", title = "隐藏片", sourceId = "h", positionSeconds = 10, durationSeconds = 100),
        )
        favoritesResult = Page(
            items = listOf(
                MediaItem(id = "n:f1", title = "普通收藏", kind = "movie", sourceId = "n"),
                MediaItem(id = "h:f2", title = "隐藏收藏", kind = "movie", sourceId = "h"),
            ),
        )
        catalog.gateway = { """{"ok":true,"data":{"shortcuts":[],"libraries":[]}}""" }
    }

    @Test
    fun `home hubLibraries exclude private source even when unlocked in hub`() {
        val repo = seedHiddenAndNormalMounted()
        repo.makeReady()
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    HomeScreen(
                        feed = HomeFeed(repo) { null },
                        onOpenDetail = {},
                        onPlayItem = {},
                        onAddSource = {},
                        heroPlayFocus = FocusRequester(),
                    )
                }
            }
        }
        awaitText("普通电影库")
        compose.onNodeWithText("隐藏专属库").assertDoesNotExist()
        compose.onNodeWithText("隐藏已挂载源").assertDoesNotExist()
    }

    @Test
    fun `watch records and favorites exclude private source even when unlocked`() {
        val repo = seedHiddenAndNormalMounted()
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvWatchScreen(TvSourcePrefs(context), {}, {})
                }
            }
        }
        awaitText("普通片")
        compose.onNodeWithText("隐藏片").assertDoesNotExist()
        compose.onNodeWithText("收藏").clickSemantic()
        awaitText("普通收藏")
        compose.onNodeWithText("隐藏收藏").assertDoesNotExist()
    }

    @Test
    fun `search global discover and scope options exclude private sources`() {
        val repo = seedHiddenAndNormalMounted()
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvSearchScreen(SearchPrefs(context), {})
                }
            }
        }
        typeKeys("s", "a")
        compose.mainClock.advanceTimeBy(350)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        settle()
        awaitUi { repo.discoverCalls.any { !it.startsWith("q=|") } }
        val nonEmptyQueryCall = repo.discoverCalls.last { !it.startsWith("q=|") }
        assertTrue("unexpected discover call: $nonEmptyQueryCall", nonEmptyQueryCall.contains("sources=[n]"))
        assertFalse(nonEmptyQueryCall.contains("h"))

        compose.onNodeWithText("范围：", substring = true).clickSemantic()
        awaitText("搜索范围")
        compose.onNodeWithText("整个源 · 普通源").assertExists()
        compose.onNodeWithText("整个源 · 隐藏已挂载源").assertDoesNotExist()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()

        repo.discoverCalls.clear()
        repo.searchScopePrefs.upsertAggregate(
            SearchAggregate(id = "aggH", name = "只有隐藏源", members = listOf(SearchScopeMember("h", null, "隐藏已挂载源"))),
        )
        repo.searchScopePrefs.select(
            SearchScopeSelection(kind = SearchScopeKinds.Aggregate, aggregateId = "aggH", title = "只有隐藏源"),
        )
        settle()
        compose.onNodeWithText("范围：只有隐藏源").assertExists()
        advanceHoldPast500Ms(400)
        assertTrue(repo.discoverCalls.none { it.contains("sources=[]|libs=[]") })
        assertTrue(repo.discoverCalls.none { it.contains("h") })
        compose.onNodeWithText("隐藏已挂载源").assertDoesNotExist()
    }

    @Test
    fun `detail screen version prefs only offers normal configs`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("n", "普通版本源")
            seedSource("h", "隐藏版本源")
            seedPrivateRecord("h", null)
            markConnected("n", "普通版本源")
            sourcesResult = listOf(
                ItemSource(itemId = "item1", sourceId = "h", sourceName = "隐藏版本源"),
                ItemSource(itemId = "item1", sourceId = "n", sourceName = "普通版本源"),
            )
            detailResult = MediaDetail(id = "item1", title = "普通影片", kind = "movie")
        }
        repo.makeReady()
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvDetailScreen(itemId = "item1", onPlay = { _, _ -> }, onOpenDetail = {})
                }
            }
        }
        compose.onNodeWithText("版本偏好").performScrollTo()
        settle()
        compose.onNodeWithText("版本偏好").clickSemantic()
        awaitText("同一部片 / 同一集有多个来源时默认选哪一版")
        compose.onNodeWithText("隐藏版本源").assertDoesNotExist()
    }
}
