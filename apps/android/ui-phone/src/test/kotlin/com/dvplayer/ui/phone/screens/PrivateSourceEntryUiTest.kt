package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import com.dvplayer.core.DiscoveryResult
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import com.dvplayer.core.privacy.PrivacySourceRecord
import com.dvplayer.data.DvRepository
import com.dvplayer.data.LibraryPrefs
import com.dvplayer.data.SearchPrefs
import com.dvplayer.data.SearchScopeKinds
import com.dvplayer.data.SearchScopeSelection
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.MediaStack
import com.dvplayer.ui.phone.PhoneApp
import com.dvplayer.ui.phone.PhonePrivateSession
import com.dvplayer.ui.phone.PhoneRoute
import com.dvplayer.ui.phone.canRenderRouteForSession
import com.dvplayer.ui.phone.screens.cloud.CloudAccountHomeScreen
import com.dvplayer.ui.phone.screens.cloud.CloudFolderScreen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 长按标题入口、隐藏列表/密码/管理弹窗、解锁防并发、常规面过滤与隐私会话路由闭环。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class PrivateSourceEntryUiTest {

    @get:Rule
    val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearStores() {
        for (name in listOf("dv_private_sources", "dv_sources", "dv_library", "dv_search_scope")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    private open class FakeRepo(context: Context) : DvRepository(context) {
        val unlockCalls = CopyOnWriteArrayList<String>()
        var unlockGateSourceId: String? = null
        var unlockGate: CompletableDeferred<Unit>? = null
        val unlockStarted = CopyOnWriteArrayList<String>()
        var unlockResult: (SourceConfig) -> SourceConnection? = { cfg ->
            SourceConnection(cfg.id, cfg.name, cfg.kind, ok = true)
        }
        var recordsData: List<PlayRecord> = emptyList()
        var favoritesData: List<MediaItem> = emptyList()
        val discoverCalls = CopyOnWriteArrayList<Pair<List<String>, List<String>>>()

        override suspend fun unlockPrivateSource(config: SourceConfig): SourceConnection? {
            unlockCalls.add(config.id)
            unlockStarted.add(config.id)
            if (unlockGateSourceId == config.id) unlockGate?.await()
            return unlockResult(config)
        }

        override suspend fun unhidePrivateSource(sourceId: String): Boolean {
            val removed = privacyStore.remove(sourceId)
            if (removed) reloadPrivacyRecords()
            return removed
        }

        override suspend fun records(): List<PlayRecord> = recordsData

        override suspend fun favorites(page: Int, pageSize: Int): Page<MediaItem> =
            Page(items = favoritesData)

        override suspend fun discover(
            query: String,
            sources: List<String>,
            libraries: List<String>,
            offset: Int,
            limit: Int,
            filters: Map<String, JsonElement>,
            sort: String?,
            descending: Boolean,
            cursor: String?,
        ): DiscoveryResult {
            discoverCalls.add(sources to libraries)
            return DiscoveryResult()
        }
    }

    private fun config(id: String, name: String, kind: String = "emby") = SourceConfig(
        id = id, name = name, kind = kind, base = "http://127.0.0.1:8096",
    )

    private fun seedHidden(repo: FakeRepo, cfg: SourceConfig, record: PrivacySourceRecord) {
        repo.addSource(cfg)
        assertTrue(repo.privacyStore.save(cfg.id, record))
        assertTrue(repo.reloadPrivacyRecords())
    }

    private fun longPressTitle(ms: Long = 600) {
        compose.onNodeWithText("媒体库").performTouchInput {
            down(center)
            advanceEventTime(ms)
            up()
        }
        compose.waitForIdle()
    }

    private fun pressSystemBack() {
        compose.activity.onBackPressedDispatcher.onBackPressed()
        compose.waitForIdle()
    }

    /**
     * 复用生产栈、守卫、弹窗与源列表的最小宿主：把隐私会话状态与底部 tab、
     * 源切换面板的交互收口到同一套栈裁剪函数，验证真实组合节点与栈内容。
     */
    private class HostHarness(
        val repo: FakeRepo,
        val prefs: LibraryPrefs,
        val session: PhonePrivateSession = PhonePrivateSession(),
        val controller: PrivateFlowController = PrivateFlowController(),
        initialSession: String? = null,
    ) {
        val stack: MediaStack get() = session.stack
        var sessionId: String?
            get() = session.sessionSourceId
            set(value) { session.sessionSourceId = value }
        var tab by mutableIntStateOf(0)
        var switcherOpen by mutableStateOf(false)
        var editedSourceId by mutableStateOf<String?>(null)

        init {
            session.sessionSourceId = initialSession
        }

        fun exitSessionToRoot() = session.exit()

        fun switchTab(next: Int) {
            session.onTabSelected(next)
            tab = next
        }

        fun pickNormalSource(id: String) {
            if (repo.isPrivateSource(id)) return
            switcherOpen = false
            session.onNormalSourcePicked(id, session.sessionSourceId.orEmpty()) {
                prefs.markOpened(id)
            }
        }
    }

    @Composable
    private fun Host(h: HostHarness) {
        val repo = h.repo
        val stack = h.stack
        LaunchedEffect(h.sessionId, stack.routes.toList()) {
            h.session.syncWithStack(repo::isPrivateSource)
        }
        BackHandler(enabled = h.tab == 0 && stack.size > 1) {
            h.session.handleBackOnMediaTab()
        }
        Box(Modifier.fillMaxSize()) {
            if (h.tab != 0) {
                Column {
                    Text("普通标签:${h.tab}")
                    TextButton(onClick = { h.switchTab(0) }) { Text("切回媒体标签") }
                }
            } else {
                val route = stack.routes.last()
                when {
                    route is PhoneRoute.Sources -> SourceListScreen(
                        repo = repo,
                        prefs = h.prefs,
                        onOpenSource = { if (!repo.isPrivateSource(it)) stack.push(PhoneRoute.SourceHome(it)) },
                        onReconnect = {},
                        onAddSource = {},
                        onEditSource = {},
                        onDeleteSource = {},
                        onPrivateEntry = { h.controller.openList() },
                    )
                    canRenderRouteForSession(route, h.sessionId, repo::isPrivateSource) -> {
                        Column {
                            Text("当前隐私路由:${routeLabel(route)}")
                            Button(onClick = {
                                val sid = (route as? PhoneRoute.SourceHome)?.sourceId ?: h.sessionId.orEmpty()
                                stack.push(PhoneRoute.Detail("$sid:detail-1"))
                            }) { Text("打开库内详情") }
                            Button(onClick = { h.switcherOpen = true }) { Text("打开源切换器") }
                            Button(onClick = { h.switchTab(5) }) { Text("底部切设置") }
                        }
                    }
                    else -> {
                        LaunchedEffect(route, h.sessionId) { h.session.exit() }
                    }
                }
            }

            if (h.switcherOpen) {
                SourceSwitchSheet(
                    configs = repo.normalConfigs,
                    connections = repo.connections,
                    currentId = h.sessionId.orEmpty(),
                    busy = { false },
                    onPick = { cfg, _ -> h.pickNormalSource(cfg.id) },
                    onBackToLibrary = { h.switcherOpen = false },
                    onAddSource = {},
                    onDismiss = { h.switcherOpen = false },
                )
            }

            PrivateSourceDialogs(
                repo = repo,
                controller = h.controller,
                onUnlocked = { id ->
                    h.tab = 0
                    h.session.enter(id)
                },
                onEdit = { cfg ->
                    h.controller.close()
                    h.editedSourceId = cfg.id
                },
            )
        }
    }

    private fun routeLabel(route: PhoneRoute): String = when (route) {
        is PhoneRoute.SourceHome -> "home:${route.sourceId}"
        is PhoneRoute.Category -> "category:${route.sourceId}"
        is PhoneRoute.Detail -> "detail:${route.itemId}"
        else -> route.toString()
    }

    private fun renderHost(h: HostHarness) {
        compose.setContent {
            DvTheme(darkTheme = true) { Host(h) }
        }
        compose.waitForIdle()
    }

    private fun renderPhoneApp(repo: FakeRepo) {
        compose.setContent {
            PhoneApp(injectedRepo = repo, autoCheckUpdate = false)
        }
        compose.waitForIdle()
        compose.waitUntil(5_000) { repo.ready }
        compose.waitForIdle()
    }

    @Test
    fun `title long press opens hidden list only after hold and only when hidden sources exist`() {
        val repo = FakeRepo(context)
        val h = config("src-h-entry1", "私藏服务器")
        val n = config("src-n-entry1", "日常服务器")
        repo.addSource(n)
        repo.addSource(h)
        repo.connections[n.id] = SourceConnection(n.id, n.name, n.kind, ok = true)

        val harness = HostHarness(repo, LibraryPrefs(context))
        renderHost(harness)
        longPressTitle(600)
        compose.onNodeWithTag("private-list-sheet").assertDoesNotExist()
        assertFalse(harness.controller.flowOpen)

        seedHidden(repo, h, PrivacySourceRecord.passwordless())
        compose.waitForIdle()
        longPressTitle(200)
        compose.onNodeWithTag("private-list-sheet").assertDoesNotExist()

        longPressTitle(600)
        compose.onNodeWithTag("private-list-sheet").assertExists()
        compose.onNodeWithText("私藏服务器").assertExists()
        compose.onNodeWithTag("private-row-${n.id}").assertDoesNotExist()

        pressSystemBack()
        compose.onNodeWithTag("private-list-sheet").assertDoesNotExist()
        assertFalse(harness.controller.flowOpen)
    }

    @Test
    fun `passwordless enters directly and password row shows inline error retry and cancel`() {
        val repo = FakeRepo(context)
        val openCfg = config("src-open", "免密私库")
        val pwCfg = config("src-pw", "有密码私库")
        seedHidden(repo, openCfg, PrivacySourceRecord.passwordless())
        seedHidden(repo, pwCfg, PrivacySourceRecord.passwordProtected("s3cret"))

        val h = HostHarness(repo, LibraryPrefs(context))
        renderHost(h)

        longPressTitle()
        compose.onNodeWithTag("private-row-${openCfg.id}").performClick()
        compose.onNodeWithTag("private-password-input").assertDoesNotExist()
        compose.waitUntil(15_000) { h.sessionId == openCfg.id }
        compose.waitForIdle()
        assertEquals(PhoneRoute.SourceHome(openCfg.id), h.stack.routes.last())
        assertEquals(listOf(openCfg.id), repo.unlockCalls)

        pressSystemBack()
        assertNull(h.sessionId)
        assertEquals(listOf(PhoneRoute.Sources), h.stack.routes.toList())
        compose.onNodeWithText("媒体库").assertExists()

        longPressTitle()
        compose.onNodeWithTag("private-row-${pwCfg.id}").performClick()
        compose.onNodeWithTag("private-password-input").assertExists()
        compose.onNodeWithTag("private-password-input").performTextInput("wrong-pw")
        compose.onNodeWithText("进入").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("密码错误").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("private-password-input").assertExists()
        assertNull(h.sessionId)
        assertTrue(repo.unlockCalls.none { it == pwCfg.id })

        compose.onNodeWithText("取消").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("private-password-input").assertDoesNotExist()
        compose.onNodeWithTag("private-list-sheet").assertExists()

        compose.onNodeWithTag("private-row-${pwCfg.id}").performClick()
        compose.onNodeWithTag("private-password-input").performTextInput("s3cret")
        compose.onNodeWithText("进入").performClick()
        compose.waitUntil(15_000) { h.sessionId == pwCfg.id }
        compose.waitForIdle()
        assertEquals(listOf(PhoneRoute.Sources, PhoneRoute.SourceHome(pwCfg.id)), h.stack.routes.toList())
        compose.onNodeWithTag("private-list-sheet").assertDoesNotExist()

        compose.onNodeWithText("打开库内详情").performClick()
        compose.waitForIdle()
        assertEquals(PhoneRoute.Detail("${pwCfg.id}:detail-1"), h.stack.routes.last())
        pressSystemBack()
        assertEquals(PhoneRoute.SourceHome(pwCfg.id), h.stack.routes.last())
        assertEquals(pwCfg.id, h.sessionId)
    }

    @Test
    fun `password prompt appears even when source already connected in hub`() {
        val repo = FakeRepo(context)
        val cfg = config("src-mounted-pw", "已挂载私库")
        seedHidden(repo, cfg, PrivacySourceRecord.passwordProtected("pw"))
        repo.connections[cfg.id] = SourceConnection(cfg.id, cfg.name, cfg.kind, ok = true)

        val h = HostHarness(repo, LibraryPrefs(context))
        renderHost(h)
        longPressTitle()
        compose.onNodeWithTag("private-row-${cfg.id}").performClick()
        compose.onNodeWithTag("private-password-input").assertExists()
        assertTrue(repo.unlockCalls.isEmpty())

        compose.onNodeWithText("取消").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("private-password-input").assertDoesNotExist()
        compose.onNodeWithTag("private-list-sheet").assertExists()
    }

    @Test
    fun `mount failure stays in hidden list with non-sensitive error`() {
        val repo = FakeRepo(context)
        val cfg = config("src-fail-mount", "挂载失败私库")
        seedHidden(repo, cfg, PrivacySourceRecord.passwordless())
        repo.unlockResult = { c ->
            SourceConnection(c.id, c.name, c.kind, ok = false, error = "10.77.88.99 内部地址登录失败")
        }

        val h = HostHarness(repo, LibraryPrefs(context))
        renderHost(h)
        longPressTitle()
        compose.onNodeWithTag("private-row-${cfg.id}").performClick()
        compose.waitUntil(15_000) { repo.unlockCalls.contains(cfg.id) && h.controller.unlockingSourceId == null }
        compose.waitForIdle()

        assertNull(h.sessionId)
        compose.onNodeWithTag("private-list-sheet").assertExists()
        compose.onNodeWithText("连接失败", substring = true).assertExists()
        compose.onNodeWithText("10.77.88.99", substring = true).assertDoesNotExist()
    }

    @Test
    fun `manage verifies current password then change clear with confirm and unhide last closes list`() {
        val repo = FakeRepo(context)
        val pw = config("src-m-pw", "管理带密源")
        val open = config("src-m-open", "管理免密源")
        seedHidden(repo, pw, PrivacySourceRecord.passwordProtected("orig-pw"))
        seedHidden(repo, open, PrivacySourceRecord.passwordless())

        val h = HostHarness(repo, LibraryPrefs(context))
        renderHost(h)
        longPressTitle()

        compose.onNodeWithTag("private-manage-${pw.id}").performClick()
        compose.onNodeWithTag("private-password-input").assertExists()
        assertTrue(repo.unlockCalls.isEmpty())
        compose.onNodeWithTag("private-password-input").performTextInput("orig-pw")
        compose.onNodeWithText("验证").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("当前状态：已设置隐私密码").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("隐私管理").assertExists()
        assertTrue(repo.unlockCalls.isEmpty())

        compose.onNodeWithText("保存新密码").assertIsNotEnabled()
        compose.onNodeWithTag("new-privacy-password-input").performTextInput("brand-new-pw")
        compose.onNodeWithText("保存新密码").assertIsEnabled()
        compose.onNodeWithText("保存新密码").performClick()
        compose.waitUntil(15_000) { repo.latestPrivacyRecord(pw.id)?.verify("brand-new-pw") == true }
        assertFalse(repo.latestPrivacyRecord(pw.id)!!.verify("orig-pw"))
        compose.onNodeWithText("当前状态：已设置隐私密码").assertExists()

        compose.onNodeWithText("清除隐私密码").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("清除隐私密码？").assertExists()
        compose.onNodeWithText("取消").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("清除隐私密码？").assertDoesNotExist()
        assertEquals(true, repo.latestPrivacyRecord(pw.id)?.hasPassword)

        compose.onNodeWithText("清除隐私密码").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("清除").performClick()
        compose.waitUntil(15_000) { repo.latestPrivacyRecord(pw.id)?.hasPassword == false }
        // 清除在 IO 线程 save → reload，UI 快照层晚于存储层落定：等状态
        // 文本翻转再断言，避免负载下快照未重组即查节点。
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("当前状态：无隐私密码").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("当前状态：无隐私密码").assertExists()
        assertEquals(listOf(pw.id, open.id), repo.liveHiddenConfigs.map { it.id })

        compose.onNodeWithText("返回").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("private-manage-${open.id}").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("private-password-input").assertDoesNotExist()
        compose.onNodeWithText("隐私管理").assertExists()
        compose.onNodeWithText("取消隐藏").performScrollTo().performClick()
        compose.waitUntil(15_000) { repo.liveHiddenConfigs.none { it.id == open.id } }
        compose.waitForIdle()
        assertTrue(repo.normalConfigs.any { it.id == open.id })
        compose.onNodeWithTag("private-row-${open.id}").assertDoesNotExist()
        compose.onNodeWithTag("private-list-sheet").assertExists()

        compose.onNodeWithTag("private-manage-${pw.id}").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("取消隐藏").performScrollTo().performClick()
        compose.waitUntil(15_000) { repo.liveHiddenConfigs.isEmpty() }
        compose.waitForIdle()
        compose.onNodeWithTag("private-list-sheet").assertDoesNotExist()
        compose.onNodeWithText("管理免密源", substring = true).assertExists()
        compose.onNodeWithText("管理带密源", substring = true).assertExists()
    }

    @Test
    fun `manage edit button hands source config to editor and keeps hidden record intact`() {
        val repo = FakeRepo(context)
        val cfg = config("src-edit", "待编辑私库")
        val record = PrivacySourceRecord.passwordless()
        seedHidden(repo, cfg, record)

        val h = HostHarness(repo, LibraryPrefs(context))
        renderHost(h)
        longPressTitle()
        compose.onNodeWithTag("private-manage-${cfg.id}").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("隐私管理").assertExists()
        compose.onNodeWithTag("private-edit-${cfg.id}").assertIsEnabled().performClick()
        compose.waitForIdle()

        assertEquals(cfg.id, h.editedSourceId)
        assertFalse(h.controller.flowOpen)
        compose.onNodeWithText("隐私管理").assertDoesNotExist()
        assertTrue(repo.isPrivateSource(cfg.id))
        assertEquals(record, repo.privacyStore.get(cfg.id))
        assertTrue(repo.normalConfigs.none { it.id == cfg.id })
    }

    @Test
    fun `suspended unlock disables other rows and ignores repeated triggers`() {
        val repo = FakeRepo(context)
        val slow = config("src-slow", "慢挂载源")
        val other = config("src-other", "另一隐藏源")
        seedHidden(repo, slow, PrivacySourceRecord.passwordless())
        seedHidden(repo, other, PrivacySourceRecord.passwordless())
        val gate = CompletableDeferred<Unit>()
        repo.unlockGateSourceId = slow.id
        repo.unlockGate = gate

        val h = HostHarness(repo, LibraryPrefs(context))
        renderHost(h)
        longPressTitle()
        compose.onNodeWithTag("private-row-${slow.id}").performClick()
        compose.waitUntil(15_000) { repo.unlockStarted.contains(slow.id) }

        assertEquals(slow.id, h.controller.unlockingSourceId)
        compose.onNodeWithTag("private-manage-${other.id}").assertIsNotEnabled()
        compose.onNodeWithTag("private-row-${other.id}").performTouchInput { click(center) }
        compose.onNodeWithTag("private-manage-${other.id}").performTouchInput { click(center) }
        assertFalse(h.controller.openList())
        pressSystemBack()

        compose.waitForIdle()
        assertEquals(slow.id, h.controller.unlockingSourceId)
        assertNull(h.sessionId)
        assertTrue(repo.unlockCalls.none { it == other.id })
        assertTrue(h.controller.flowOpen)

        gate.complete(Unit)
        compose.waitUntil(15_000) { h.sessionId == slow.id }
        compose.waitForIdle()
        assertNull(h.controller.unlockingSourceId)
        assertEquals(listOf(slow.id), repo.unlockCalls)
        assertEquals(PhoneRoute.SourceHome(slow.id), h.stack.routes.last())
    }

    @Test
    fun `normal tab switch and switcher normal pick end private session and clean back stack`() {
        val repo = FakeRepo(context)
        val hCfg = config("src-sess-h", "会话私库")
        val nCfg = config("src-sess-n", "普通切换目标")
        seedHidden(repo, hCfg, PrivacySourceRecord.passwordless())
        repo.addSource(nCfg)
        repo.connections[nCfg.id] = SourceConnection(nCfg.id, nCfg.name, nCfg.kind, ok = true)

        val h = HostHarness(repo, LibraryPrefs(context))
        renderHost(h)
        longPressTitle()
        compose.onNodeWithTag("private-row-${hCfg.id}").performClick()
        compose.waitUntil(15_000) { h.sessionId == hCfg.id }

        compose.onNodeWithText("底部切设置").performClick()
        compose.waitForIdle()
        assertNull(h.sessionId)
        assertEquals(listOf(PhoneRoute.Sources), h.stack.routes.toList())
        compose.onNodeWithText("普通标签:5").assertExists()
        compose.onNodeWithText("切回媒体标签").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("媒体库").assertExists()
        assertFalse(h.stack.routes.any { it is PhoneRoute.SourceHome && it.sourceId == hCfg.id })

        longPressTitle()
        compose.onNodeWithTag("private-row-${hCfg.id}").performClick()
        compose.waitUntil(15_000) { h.sessionId == hCfg.id }
        compose.onNodeWithText("打开源切换器").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("普通切换目标").assertExists()
        compose.onNodeWithText("会话私库").assertDoesNotExist()
        compose.onNodeWithText("普通切换目标").performClick()
        compose.waitForIdle()

        assertNull(h.sessionId)
        assertEquals(listOf(PhoneRoute.Sources, PhoneRoute.SourceHome(nCfg.id)), h.stack.routes.toList())
        pressSystemBack()
        assertEquals(listOf(PhoneRoute.Sources), h.stack.routes.toList())
    }

    @Test
    fun `clearing session id while on private routes redirects to Sources`() {
        val repo = FakeRepo(context)
        val hCfg = config("src-guard-h", "守卫私库")
        seedHidden(repo, hCfg, PrivacySourceRecord.passwordless())
        val h = HostHarness(repo, LibraryPrefs(context))

        val targets = listOf(
            PhoneRoute.SourceHome(hCfg.id),
            PhoneRoute.Category(hCfg.id, "l1", "库"),
            PhoneRoute.Detail("${hCfg.id}:123"),
        )
        renderHost(h)
        for (route in targets) {
            compose.runOnIdle {
                h.stack.resetToSources()
                h.stack.push(PhoneRoute.SourceHome(hCfg.id))
                if (route != PhoneRoute.SourceHome(hCfg.id)) h.stack.push(route)
                h.sessionId = hCfg.id
                h.tab = 0
            }
            compose.waitForIdle()

            compose.runOnIdle { h.sessionId = null }
            compose.waitForIdle()
            compose.waitUntil(5_000) { h.stack.routes.last() is PhoneRoute.Sources }
            assertFalse(h.stack.routes.any { it is PhoneRoute.SourceHome && it.sourceId == hCfg.id })
        }
    }

    @Test
    fun `watch screen filters private records and favorites even when mounted`() {
        val repo = FakeRepo(context)
        val hCfg = config("src-w-h", "观看隐藏源")
        val nCfg = config("src-w-n", "观看普通源")
        seedHidden(repo, hCfg, PrivacySourceRecord.passwordless())
        repo.addSource(nCfg)
        repo.connections[hCfg.id] = SourceConnection(hCfg.id, hCfg.name, hCfg.kind, ok = true)
        repo.recordsData = listOf(
            PlayRecord(itemId = "${hCfg.id}:i1", title = "隐私播放记录", sourceId = hCfg.id),
            PlayRecord(itemId = "${nCfg.id}:i2", title = "正常播放记录", sourceId = nCfg.id),
        )
        repo.favoritesData = listOf(
            MediaItem(id = "${hCfg.id}:i3", title = "隐私收藏条目", kind = "movie", sourceId = hCfg.id),
            MediaItem(id = "${nCfg.id}:i4", title = "正常收藏条目", kind = "movie", sourceId = nCfg.id),
        )

        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                com.dvplayer.ui.phone.ui.LocalRepo provides repo,
            ) {
                DvTheme(darkTheme = true) {
                    WatchScreen(repo = repo, onPlay = { _, _, _ -> }, onOpenDetail = {})
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("正常播放记录").assertExists()
        compose.onNodeWithText("隐私播放记录").assertDoesNotExist()

        compose.onNode(androidx.compose.ui.test.hasClickAction().and(androidx.compose.ui.test.hasText("收藏", substring = true))).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("正常收藏条目").assertExists()
        compose.onNodeWithText("隐私收藏条目").assertDoesNotExist()
    }

    @Test
    fun `search never queries private sources nor calls discover with both lists empty`() {
        val repo = FakeRepo(context)
        val hCfg = config("src-srch-h", "搜索隐藏源")
        val nCfg = config("src-srch-n", "搜索普通源")
        seedHidden(repo, hCfg, PrivacySourceRecord.passwordless())
        repo.addSource(nCfg)
        repo.connections[hCfg.id] = SourceConnection(hCfg.id, hCfg.name, hCfg.kind, ok = true)
        repo.connections[nCfg.id] = SourceConnection(nCfg.id, nCfg.name, nCfg.kind, ok = true)
        repo.searchScopePrefs.select(
            SearchScopeSelection(kind = SearchScopeKinds.Source, sourceId = hCfg.id, title = hCfg.name),
        )

        val onlyPrivate = FakeRepo(context)
        val h2 = config("src-only-h", "唯一隐藏源")
        seedHidden(onlyPrivate, h2, PrivacySourceRecord.passwordless())
        onlyPrivate.connections[h2.id] = SourceConnection(h2.id, h2.name, h2.kind, ok = true)
        val emptyPrefs = SearchPrefs(context)
        var stage by mutableIntStateOf(0)
        compose.setContent {
            DvTheme(darkTheme = true) {
                if (stage == 0) {
                    SearchScreen(repo = repo, search = SearchPrefs(context), onOpenDetail = {})
                } else {
                    SearchScreen(repo = onlyPrivate, search = emptyPrefs, onOpenDetail = {})
                }
            }
        }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performTextInput("沙丘")
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        compose.waitUntil(15_000) { repo.discoverCalls.isNotEmpty() }

        assertTrue(repo.discoverCalls.isNotEmpty())
        for ((sources, libs) in repo.discoverCalls) {
            assertFalse("常规搜索不应传隐私源", hCfg.id in sources)
            assertFalse("常规搜索不应同时传空 sources 与 libraries", sources.isEmpty() && libs.isEmpty())
        }

        compose.onNodeWithText("范围：", substring = true).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("整个源 · 搜索普通源").assertExists()
        compose.onNodeWithText("整个源 · 搜索隐藏源").assertDoesNotExist()

        stage = 1
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performTextInput("任何词")
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        assertTrue("全部非隐私候选为空时不得调用 discover", onlyPrivate.discoverCalls.isEmpty())
        compose.onNodeWithText("没有找到", substring = true).assertExists()
    }

    @Test
    fun `private cloud screens use scoped catalog while normal cloud screens exclude private sources`() {
        val repo = FakeRepo(context)
        val hiddenCloud = config("src-cloud-hidden", "隐藏云源", kind = "p115")
        val normalCloud = config("src-cloud-normal", "普通云源", kind = "p115")
        seedHidden(repo, hiddenCloud, PrivacySourceRecord.passwordless())
        repo.addSource(normalCloud)
        repo.connections[hiddenCloud.id] = SourceConnection(hiddenCloud.id, hiddenCloud.name, hiddenCloud.kind, ok = true)
        repo.connections[normalCloud.id] = SourceConnection(normalCloud.id, normalCloud.name, normalCloud.kind, ok = true)
        val payloads = CopyOnWriteArrayList<String>()
        var stage by mutableIntStateOf(0)
        repo.catalog.gateway = { payload ->
            payloads.add("$stage|$payload")
            """{"ok":true,"data":{}}"""
        }

        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                com.dvplayer.ui.phone.ui.LocalRepo provides repo,
            ) {
                DvTheme(darkTheme = true) {
                    when (stage) {
                        0 -> CloudAccountHomeScreen(
                            repo = repo,
                            sourceId = hiddenCloud.id,
                            catalog = repo.catalog.scopedForSource(hiddenCloud.id),
                            onOpenSwitcher = {},
                            onOpenFiles = {},
                            onOpenLibrary = { _, _ -> },
                            onOpenDetail = {},
                            onOpenWatch = {},
                        )
                        1 -> CloudFolderScreen(
                            repo = repo,
                            parentId = "${hiddenCloud.id}:root",
                            title = "隐藏云目录",
                            onBack = {},
                            onOpenDetail = {},
                            sourceId = hiddenCloud.id,
                            catalog = repo.catalog.scopedForSource(hiddenCloud.id),
                        )
                        else -> CloudAccountHomeScreen(
                            repo = repo,
                            sourceId = normalCloud.id,
                            onOpenSwitcher = {},
                            onOpenFiles = {},
                            onOpenLibrary = { _, _ -> },
                            onOpenDetail = {},
                            onOpenWatch = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.waitUntil(15_000) { payloads.any { it.startsWith("0|") } }
        val privateHomePayload = payloads.filter { it.startsWith("0|") }.joinToString("\n")
        assertTrue("隐私云首页请求应放行自身源", privateHomePayload.contains(hiddenCloud.id))
        assertFalse("隐私云首页请求不得放行其它云源", privateHomePayload.contains(normalCloud.id))

        stage = 1
        compose.waitForIdle()
        compose.waitUntil(15_000) { payloads.any { it.startsWith("1|") } }
        val privateFolderPayload = payloads.filter { it.startsWith("1|") }.joinToString("\n")
        assertTrue("隐私云目录请求应放行自身源", privateFolderPayload.contains(hiddenCloud.id))
        assertFalse("隐私云目录请求不得放行其它云源", privateFolderPayload.contains(normalCloud.id))

        stage = 2
        compose.waitForIdle()
        compose.waitUntil(15_000) { payloads.any { it.startsWith("2|") } }
        val normalPayload = payloads.filter { it.startsWith("2|") }.joinToString("\n")
        assertTrue("普通云首页请求应包含非隐私云源", normalPayload.contains(normalCloud.id))
        assertFalse("普通云首页请求不得包含隐私云源", normalPayload.contains(hiddenCloud.id))
    }

    @Test
    fun `production PhoneApp wires title long press to private flow entry`() {
        val repo = FakeRepo(context)
        val hidden = config("src-app-hidden", "应用隐藏源")
        renderPhoneApp(repo)
        seedHidden(repo, hidden, PrivacySourceRecord.passwordless())
        compose.waitForIdle()

        longPressTitle(600)
        compose.onNodeWithTag("private-list-sheet").assertExists()
        compose.onNodeWithText("应用隐藏源").assertExists()
    }

    @Test
    fun `unsupported version record without password still requires password for enter and manage`() {
        val repo = FakeRepo(context)
        val bad = config("src-bad-ver", "坏版本私库")
        seedHidden(
            repo,
            bad,
            PrivacySourceRecord(v = 2, hasPassword = false, salt = "", iterations = 1, hash = ""),
        )
        val h = HostHarness(repo, LibraryPrefs(context))
        renderHost(h)
        longPressTitle()
        compose.onNodeWithText("需密码").assertExists()

        compose.onNodeWithTag("private-row-${bad.id}").performClick()
        compose.onNodeWithTag("private-password-input").assertExists()
        assertTrue(repo.unlockCalls.isEmpty())
        compose.onNodeWithText("取消").performClick()
        compose.waitForIdle()

        compose.onNodeWithTag("private-manage-${bad.id}").performClick()
        compose.onNodeWithTag("private-password-input").assertExists()
        compose.onNodeWithText("验证").assertExists()
    }
}
