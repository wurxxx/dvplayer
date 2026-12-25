package com.dvplayer.ui.phone.screens

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.ui.LocalRepo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 自定义源导入表单：无密钥输入，保留本地 / 在线与防抖自动识别（无手动预览按钮）。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CustomSourceImportTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `format labels use DVPlayer and drop legacy label`() {
        assertEquals("DVPlayer", customFormatLabel("dvplayer"))
        assertEquals("DVPlayer", customFormatLabel("encrypted"))
        assertEquals("TVBox 配置", customFormatLabel("tvbox"))
        assertEquals("直播清单", customFormatLabel("playlist"))
    }

    @Test
    fun `import sheet has no key fields and follows url import flag`() {
        val repo = DvRepository(RuntimeEnvironment.getApplication())
        compose.setContent {
            CompositionLocalProvider(LocalRepo provides repo) {
                DvTheme(darkTheme = true) {
                    CustomSourceImportSheet(
                        dataDir = RuntimeEnvironment.getApplication().filesDir.absolutePath,
                        onDismiss = {},
                        onImported = { null },
                    )
                }
            }
        }
        // 在线地址入口受 ENABLE_URL_IMPORT 控制：隐藏态下入口与地址输入都不应出现，
        // 开启后再校验可切到在线模式。
        if (ENABLE_URL_IMPORT) {
            compose.onNodeWithText("在线地址").assertExists()
        } else {
            compose.onNodeWithText("在线地址").assertDoesNotExist()
        }
        compose.onNodeWithText("解析预览").assertDoesNotExist()
        compose.onNodeWithText("识别来源").assertDoesNotExist()
        compose.onNodeWithText("探测所选").assertDoesNotExist()
        compose.onNodeWithText("导入密钥").assertDoesNotExist()
        compose.onNodeWithText("记住导入密钥").assertDoesNotExist()
        if (ENABLE_URL_IMPORT) {
            compose.onNodeWithText("在线地址").performClick()
            compose.onNodeWithText("订阅地址").assertExists()
        } else {
            compose.onNodeWithText("订阅地址").assertDoesNotExist()
        }
    }
}
