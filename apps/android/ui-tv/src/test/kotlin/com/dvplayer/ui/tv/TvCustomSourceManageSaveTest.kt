package com.dvplayer.ui.tv

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.DvRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** TV 自定义源管理：单一保存按钮统一保存，并经由外部 onReconnect 回调重连。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class TvCustomSourceManageSaveTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearStores() {
        for (name in listOf("dv_private_sources", "dv_sources")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun `manage dialog exposes one save button and external reconnect runs after unified save`() = runBlocking {
        val repo = DvRepository(context)
        repo.addSource(
            SourceConfig(
                id = "cs-tv-save",
                name = "TV 源",
                kind = "custom",
                base = "cs-tv",
                dataDir = context.filesDir.absolutePath,
            ),
        )
        var dismissed = false
        var reconnected: String? = null
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                TvCustomSourceDialog(
                    initial = repo.configs.single(),
                    onDismiss = { dismissed = true },
                    onReconnect = { reconnected = it },
                )
            }
        }
        compose.waitForIdle()
        assertEquals(
            1,
            compose.onAllNodes(hasText("保存")).fetchSemanticsNodes().size,
        )
        compose.onNodeWithText("保存设置").assertDoesNotExist()
        compose.onNodeWithText("保存代理").assertDoesNotExist()
        compose.onNodeWithText("设置隐私密码").assertDoesNotExist()
        compose.onNodeWithText("清除隐私密码").assertDoesNotExist()

        compose.onNodeWithTag("tv-custom-privacy-toggle").performScrollTo().performClick()
        compose.onNodeWithText("保存").performScrollTo().performClick()
        compose.waitUntil(5_000) { dismissed }
        assertTrue(repo.isPrivateSource("cs-tv-save"))
        assertEquals("cs-tv-save", reconnected)
    }

    @Test
    fun `save without changes shows hint and keeps TV dialog open`() {
        val repo = DvRepository(context)
        repo.addSource(
            SourceConfig(
                id = "cs-tv-noop",
                name = "TV 源",
                kind = "custom",
                base = "cs-tv-noop",
                dataDir = context.filesDir.absolutePath,
            ),
        )
        var dismissed = false
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                TvCustomSourceDialog(
                    initial = repo.configs.single(),
                    onDismiss = { dismissed = true },
                    onReconnect = {},
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("保存").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("尚无改动，无需保存").assertExists()
        assertFalse(dismissed)
    }
}
