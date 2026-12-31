package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.ui.LocalRepo
import kotlinx.coroutines.runBlocking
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

/** 自定义源管理：底部单一保存按钮统一保存显示名称、代理等全部改动。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CustomSourceManageSaveTest {

    @get:Rule
    val compose = createComposeRule()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearStores() {
        for (name in listOf("dv_private_sources", "dv_sources")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    private fun seedInto(repo: DvRepository) {
        repo.addSource(
            SourceConfig(
                id = "cs-save-test",
                name = "旧名字",
                kind = "custom",
                base = "cs-1234",
                dataDir = context.filesDir.absolutePath,
            ),
        )
    }

    private fun seed(context: Context): DvRepository {
        val repo = DvRepository(context)
        seedInto(repo)
        return repo
    }

    private fun renderSheet(
        repo: DvRepository,
        onDismiss: () -> Unit = {},
        onReconnect: (String) -> Unit = {},
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalRepo provides repo) {
                DvTheme(darkTheme = true) {
                    CustomSourceManageSheet(
                        config = repo.configs.single(),
                        dataDir = context.filesDir.absolutePath,
                        onDismiss = onDismiss,
                        onReconnect = onReconnect,
                        onRequestDelete = {},
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    private class FailingPasswordRepo(context: Context) : DvRepository(context) {
        override suspend fun updatePrivatePassword(sourceId: String, newPassword: String): Boolean = false
    }

    private class FakePrivacyRepo(context: Context) : DvRepository(context) {
        val unhideCalls = mutableListOf<String>()

        override suspend fun unhidePrivateSource(sourceId: String): Boolean {
            unhideCalls += sourceId
            if (!privacyStore.remove(sourceId)) return false
            reloadPrivacyRecords()
            return true
        }
    }

    @Test
    fun `manage sheet exposes only one unified save button`() {
        val repo = seed(context)
        compose.setContent {
            CompositionLocalProvider(LocalRepo provides repo) {
                DvTheme(darkTheme = true) {
                    CustomSourceManageSheet(
                        config = repo.configs.single(),
                        dataDir = context.filesDir.absolutePath,
                        onDismiss = {},
                        onReconnect = {},
                        onRequestDelete = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        assertEquals(
            "管理弹层只应有一个保存按钮",
            1,
            compose.onAllNodes(androidx.compose.ui.test.hasText("保存")).fetchSemanticsNodes().size,
        )
        compose.onNodeWithText("保存设置").assertDoesNotExist()
        compose.onNodeWithText("保存代理").assertDoesNotExist()
        compose.onNodeWithText("设置隐私密码").assertDoesNotExist()
        compose.onNodeWithText("清除隐私密码").assertDoesNotExist()
    }

    @Test
    fun `single save persists name and proxy together and closes sheet`() {
        val repo = seed(context)
        var dismissed = false
        compose.setContent {
            CompositionLocalProvider(LocalRepo provides repo) {
                DvTheme(darkTheme = true) {
                    CustomSourceManageSheet(
                        config = repo.configs.single(),
                        dataDir = context.filesDir.absolutePath,
                        onDismiss = { dismissed = true },
                        onReconnect = {},
                        onRequestDelete = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("新名字")
        compose.onAllNodes(hasSetTextAction())[1].performTextReplacement("http://127.0.0.1:7890")
        compose.onNodeWithText("保存").performScrollTo().performClick()
        compose.waitUntil(5_000) { dismissed }
        val saved = repo.configs.single()
        assertEquals("新名字", saved.name)
        assertEquals("http://127.0.0.1:7890", saved.proxy)
        assertTrue(dismissed)
    }

    @Test
    fun `save without changes shows hint and keeps sheet open`() {
        val repo = seed(context)
        var dismissed = false
        compose.setContent {
            CompositionLocalProvider(LocalRepo provides repo) {
                DvTheme(darkTheme = true) {
                    CustomSourceManageSheet(
                        config = repo.configs.single(),
                        dataDir = context.filesDir.absolutePath,
                        onDismiss = { dismissed = true },
                        onReconnect = {},
                        onRequestDelete = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("保存").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("尚无改动，无需保存").assertExists()
        assertFalse(dismissed)
    }

    @Test
    fun `single save updates private source without changing untouched password`() = runBlocking {
        val repo = seed(context)
        val original = repo.configs.single()
        assertTrue(repo.savePrivateSource(original, "orig-pw").isSuccess)
        var dismissed = false
        compose.setContent {
            CompositionLocalProvider(LocalRepo provides repo) {
                DvTheme(darkTheme = true) {
                    CustomSourceManageSheet(
                        config = repo.configs.single(),
                        dataDir = context.filesDir.absolutePath,
                        onDismiss = { dismissed = true },
                        onReconnect = {},
                        onRequestDelete = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        // 字段顺序：显示名称、隐私访问密码、HTTP 代理
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("隐私源新名")
        compose.onAllNodes(hasSetTextAction())[2].performTextReplacement("http://127.0.0.1:8888")
        compose.onNodeWithText("保存").performScrollTo().performClick()
        compose.waitUntil(5_000) { dismissed }
        val saved = repo.configs.single()
        assertEquals("隐私源新名", saved.name)
        assertEquals("http://127.0.0.1:8888", saved.proxy)
        assertTrue(repo.isPrivateSource(saved.id))
        assertTrue(repo.verifyPrivatePassword(saved.id, "orig-pw"))
    }

    @Test
    fun `single save enables privacy server with new password`() = runBlocking {
        val repo = seed(context)
        var dismissed = false
        renderSheet(repo, onDismiss = { dismissed = true })
        compose.onNodeWithTag("custom-manage-privacy-toggle").performScrollTo().performClick()
        compose.onAllNodes(hasSetTextAction())[1].performTextReplacement("new-secret")
        compose.onNodeWithText("保存").performScrollTo().performClick()
        compose.waitUntil(5_000) { dismissed }
        val saved = repo.configs.single()
        assertTrue(repo.isPrivateSource(saved.id))
        assertTrue(repo.verifyPrivatePassword(saved.id, "new-secret"))
    }

    @Test
    fun `single save disables privacy server and unhides source`() = runBlocking {
        val repo = FakePrivacyRepo(context)
        seedInto(repo)
        val original = repo.configs.single()
        assertTrue(repo.savePrivateSource(original, "orig-pw").isSuccess)
        var dismissed = false
        renderSheet(repo, onDismiss = { dismissed = true })
        compose.onNodeWithTag("custom-manage-privacy-toggle").performScrollTo().performClick()
        compose.onNodeWithText("保存").performScrollTo().performClick()
        compose.waitUntil(5_000) { dismissed }
        assertFalse(repo.isPrivateSource(original.id))
        assertEquals(listOf(original.id), repo.unhideCalls)
    }

    @Test
    fun `single save clears private password and keeps source hidden`() = runBlocking {
        val repo = seed(context)
        assertTrue(repo.savePrivateSource(repo.configs.single(), "orig-pw").isSuccess)
        var dismissed = false
        renderSheet(repo, onDismiss = { dismissed = true })
        compose.onNodeWithTag("custom-manage-clear-privacy-toggle").performScrollTo().performClick()
        compose.onNodeWithText("保存").performScrollTo().performClick()
        compose.waitUntil(5_000) { dismissed }
        val saved = repo.configs.single()
        assertTrue(repo.isPrivateSource(saved.id))
        assertTrue(repo.verifyPrivatePassword(saved.id, ""))
    }

    @Test
    fun `partial failure keeps sheet open and close reconnects persisted changes`() = runBlocking {
        val repo = FailingPasswordRepo(context)
        seedInto(repo)
        val original = repo.configs.single()
        assertTrue(repo.savePrivateSource(original, "orig-pw").isSuccess)
        var dismissed = false
        var reconnected: String? = null
        renderSheet(
            repo,
            onDismiss = { dismissed = true },
            onReconnect = { reconnected = it },
        )
        // 字段顺序：显示名称、隐私访问密码、HTTP 代理
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("部分保存")
        compose.onAllNodes(hasSetTextAction())[1].performTextReplacement("new-pw")
        compose.onNodeWithText("保存").performScrollTo().performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("设置隐私密码失败")).fetchSemanticsNodes().isNotEmpty()
        }
        assertFalse(dismissed)
        assertNull(reconnected)
        assertEquals("部分保存", repo.configs.single().name)
        compose.onNodeWithText("关闭").performScrollTo().performClick()
        compose.waitUntil(5_000) { dismissed }
        assertEquals(original.id, reconnected)
    }
}
