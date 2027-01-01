package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import com.dvplayer.data.DvRepository
import com.dvplayer.data.LibraryCollageOptions
import com.dvplayer.data.LibraryPrefs
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * 源表单隐私开关/密码草稿语义，以及标记隐藏后常规源列表与设置列表的隔离。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class PrivateSourceFormUiTest {

    @get:Rule
    val compose = createComposeRule()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearStores() {
        for (name in listOf("dv_private_sources", "dv_sources", "dv_library", "dv_search_scope")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    private class FakeRepo(context: Context) : DvRepository(context) {
        override suspend fun records() = emptyList<com.dvplayer.core.PlayRecord>()
    }

    private fun embyInitial(id: String, name: String) = SourceConfig(
        id = id, name = name, kind = "emby", base = "http://192.168.1.20:8096",
    )

    private fun fieldValue(tag: String): String {
        val config = compose.onNodeWithTag(tag).fetchSemanticsNode().config
        return when {
            SemanticsProperties.InputText in config -> config[SemanticsProperties.InputText].text
            SemanticsProperties.EditableText in config -> config[SemanticsProperties.EditableText].text
            else -> ""
        }
    }

    private fun submitFormAndWait() {
        compose.onNodeWithText("保存").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
    }

    @Test
    @Config(sdk = [29])
    fun `privacy password field only exists when toggle on and toggle off clears draft`() {
        var confirmed: Triple<Boolean, String, SourceConfig>? = null
        compose.setContent {
            DvTheme(darkTheme = true) {
                AddSourceSheet(
                    onDismiss = {},
                    initial = embyInitial("src-form-a", "甲源"),
                    onConfirm = { cfg, _, isPrivate, pw ->
                        confirmed = Triple(isPrivate, pw, cfg)
                        null
                    },
                )
            }
        }
        compose.waitForIdle()

        // 开关默认关：密码控件整块不渲染（不是禁用态占位）。
        compose.onNodeWithTag("privacy-password-input").assertDoesNotExist()
        compose.onNodeWithTag("privacy-server-toggle").performScrollTo().performClick()
        compose.onNodeWithTag("privacy-password-input").assertIsEnabled()
        compose.onNodeWithTag("privacy-password-input").performScrollTo().performTextInput("  草稿密码  ")
        assertEquals("  草稿密码  ", fieldValue("privacy-password-input"))

        // 关掉：控件隐藏，草稿清空。
        compose.onNodeWithTag("privacy-server-toggle").performScrollTo().performClick()
        compose.onNodeWithTag("privacy-password-input").assertDoesNotExist()
        compose.onNodeWithTag("privacy-server-toggle").performScrollTo().performClick()
        assertEquals("", fieldValue("privacy-password-input"))
        compose.onNodeWithTag("privacy-password-input").performScrollTo().performTextInput("另一密码")

        compose.onNodeWithTag("privacy-server-toggle").performScrollTo().performClick()
        submitFormAndWait()

        val result = confirmed
        assertTrue("开关关闭时提交应回调", result != null)
        assertEquals(false, result!!.first)
        assertEquals("", result.second)
        assertEquals("src-form-a", result.third.id)
    }

    @Test
    @Config(sdk = [29])
    fun `privacy locked edit form hides toggle and password and submits private without touching password`() {
        var confirmed: Triple<Boolean, String, SourceConfig>? = null
        compose.setContent {
            DvTheme(darkTheme = true) {
                AddSourceSheet(
                    onDismiss = {},
                    initial = embyInitial("src-form-lock", "隐藏源"),
                    privacyLocked = true,
                    onConfirm = { cfg, _, isPrivate, pw ->
                        confirmed = Triple(isPrivate, pw, cfg)
                        null
                    },
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("privacy-server-toggle").assertDoesNotExist()
        compose.onNodeWithTag("privacy-password-input").assertDoesNotExist()
        compose.onNodeWithText("已在隐私管理中隐藏；编辑保存不会修改隐私密码").assertExists()

        submitFormAndWait()

        val result = confirmed
        assertTrue("锁定编辑提交应回调", result != null)
        assertEquals(true, result!!.first)
        assertEquals("", result.second)
        assertEquals("src-form-lock", result.third.id)
    }

    @Test
    @Config(sdk = [29])
    fun `toggle on with empty password submits passwordless flag with empty string`() {
        var confirmedPrivate: Boolean? = null
        var confirmedPassword: String? = null
        compose.setContent {
            DvTheme(darkTheme = true) {
                AddSourceSheet(
                    onDismiss = {},
                    initial = embyInitial("src-form-b", "乙源"),
                    onConfirm = { _, _, isPrivate, pw ->
                        confirmedPrivate = isPrivate
                        confirmedPassword = pw
                        null
                    },
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("privacy-server-toggle").performScrollTo().performClick()
        compose.onNodeWithTag("privacy-password-input").assertIsEnabled()
        submitFormAndWait()

        assertEquals(true, confirmedPrivate)
        assertEquals("", confirmedPassword)
    }

    @Test
    @Config(sdk = [29])
    fun `cloud form also shows privacy toggle and password is exact string not trimmed`() {
        var confirmedPrivate: Boolean? = null
        var confirmedPassword: String? = null
        val cloud = SourceConfig(
            id = "src-form-cloud", name = "云盘隐私", kind = "p115",
            base = "p115://root", credential = "cookie-value",
        )
        compose.setContent {
            DvTheme(darkTheme = true) {
                AddSourceSheet(
                    onDismiss = {},
                    initial = cloud,
                    onConfirm = { _, _, isPrivate, pw ->
                        confirmedPrivate = isPrivate
                        confirmedPassword = pw
                        null
                    },
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("隐私服务器").assertExists()
        // 开关默认关：密码控件不渲染（与服务器表单同一语义）。
        compose.onNodeWithTag("privacy-password-input").assertDoesNotExist()
        compose.onNodeWithTag("privacy-server-toggle").performScrollTo().performClick()
        compose.onNodeWithTag("privacy-password-input").assertIsEnabled()
        compose.onNodeWithTag("privacy-password-input").performScrollTo().performTextInput(" pw-带空格 ")
        submitFormAndWait()

        assertEquals(true, confirmedPrivate)
        assertEquals(" pw-带空格 ", confirmedPassword)
    }

    @Test
    @Config(sdk = [29])
    fun `failed private save keeps form open with inputs and inline error`() {
        var show by mutableStateOf(true)
        val errorText = "隐私设置写入失败"
        compose.setContent {
            DvTheme(darkTheme = true) {
                if (show) {
                    AddSourceSheet(
                        onDismiss = { show = false },
                        initial = embyInitial("src-form-fail", "保留输入源"),
                        onConfirm = { _, _, isPrivate, pw ->
                            if (isPrivate && pw == "keep-pw") errorText else null
                        },
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("privacy-server-toggle").performScrollTo().performClick()
        compose.onNodeWithTag("privacy-password-input").performScrollTo().performTextInput("keep-pw")
        submitFormAndWait()

        assertTrue(show)
        compose.onNodeWithText(errorText).assertExists()
        compose.onNodeWithTag("privacy-password-input").assertIsEnabled()
        assertEquals("keep-pw", fieldValue("privacy-password-input"))
    }

    @Test
    fun `saving source private via transaction removes it from normal list settings and counts`() {
        val repo = FakeRepo(context)
        val h = embyInitial("src-hidden-f1", "隐藏甲服务器")
        val n = embyInitial("src-normal-f1", "普通乙服务器")
        repo.addSource(h)
        repo.addSource(n)
        repo.connections[h.id] = SourceConnection(h.id, h.name, h.kind, ok = true)
        repo.connections[n.id] = SourceConnection(n.id, n.name, n.kind, ok = false)

        val prefs = LibraryPrefs(context)
        compose.setContent {
            DvTheme(darkTheme = true) {
                SourceListScreen(
                    repo = repo,
                    prefs = prefs,
                    onOpenSource = {},
                    onReconnect = {},
                    onAddSource = {},
                    onEditSource = {},
                    onDeleteSource = {},
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("隐藏甲服务器", substring = true).assertExists()
        compose.onNodeWithText("2 个源", substring = true).assertExists()

        val saved = runBlocking { repo.savePrivateSource(h, "") }
        assertTrue(saved.isSuccess)
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()

        assertTrue(repo.configs.any { it.id == h.id })
        assertEquals(listOf(n.id), repo.normalConfigs.map { it.id })
        assertEquals(listOf(h.id), repo.liveHiddenConfigs.map { it.id })
        compose.onNodeWithText("隐藏甲服务器", substring = true).assertDoesNotExist()
        compose.onNodeWithText("普通乙服务器", substring = true).assertExists()
        compose.onNodeWithText("1 个源", substring = true).assertExists()
        compose.onNodeWithText("0 个已连接", substring = true).assertExists()
        compose.onNodeWithText("1 个需要处理", substring = true).assertExists()
    }

    @Test
    fun `settings source page version prefs and cloud profiles exclude private sources`() {
        val repo = FakeRepo(context)
        val h = SourceConfig(id = "src-cloud-h", name = "隐藏云盘丙", kind = "p115", base = "p115://root")
        val n = SourceConfig(id = "src-cloud-n", name = "普通云盘丁", kind = "p115", base = "p115://root")
        val server = embyInitial("src-emby-n", "普通影视戊")
        repo.addSource(h)
        repo.addSource(n)
        repo.addSource(server)
        val privacyOk = repo.privacyStore.save(h.id, com.dvplayer.core.privacy.PrivacySourceRecord.passwordless())
        assertTrue(privacyOk)
        assertTrue(repo.reloadPrivacyRecords())

        val payloads = CopyOnWriteArrayList<String>()
        repo.catalog.gateway = { payload ->
            payloads.add(payload)
            """{"ok":true,"data":{"name":"测试账号"}}"""
        }

        var stage by androidx.compose.runtime.mutableIntStateOf(0)
        compose.setContent {
            DvTheme(darkTheme = true) {
                when (stage) {
                    0 -> SourceListScreen(
                        repo = repo,
                        prefs = LibraryPrefs(context),
                        onOpenSource = {},
                        onReconnect = {},
                        onAddSource = {},
                        onEditSource = {},
                        onDeleteSource = {},
                    )
                    1 -> SettingsSourcesPage(
                        repo = repo,
                        onBack = {},
                        onAddSource = {},
                        onReconnect = {},
                        onRemoveSource = {},
                    )
                    else -> VersionPrefsSheet(repo = repo, onDismiss = {})
                }
            }
        }
        compose.waitForIdle()
        awaitUntil { payloads.isNotEmpty() }
        compose.onNodeWithText("隐藏云盘丙", substring = true).assertDoesNotExist()
        compose.onNodeWithText("普通云盘丁", substring = true).assertExists()
        assertTrue("隐私云源不应发起 profile 请求", payloads.none { it.contains("src-cloud-h") })
        assertTrue("普通云源应发起 profile 请求", payloads.any { it.contains("src-cloud-n") })

        stage = 1
        compose.waitForIdle()
        compose.onNodeWithText("普通云盘丁").assertExists()
        compose.onNodeWithText("普通影视戊").assertExists()
        compose.onNodeWithText("隐藏云盘丙").assertDoesNotExist()

        stage = 2
        compose.waitForIdle()
        compose.onNodeWithText("普通影视戊").assertExists()
        compose.onNodeWithText("隐藏云盘丙").assertDoesNotExist()
    }

    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(15)
        while (!condition() && System.currentTimeMillis() < deadline) {
            compose.mainClock.advanceTimeBy(100)
            compose.waitForIdle()
            Thread.sleep(20)
        }
        assertTrue("条件超时未满足", condition())
    }
}
