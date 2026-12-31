package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.dvplayer.data.UpdateChecker
import com.dvplayer.data.UpdatePrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneUpdateControllerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val release = UpdateChecker.Release(
        version = "0.2.0",
        notes = "修复了一些问题",
        apkUrl = "https://example.com/app.apk",
        sizeBytes = 48L * 1024 * 1024,
    )

    private fun controller(
        fetcher: () -> UpdateChecker.Result,
    ): PhoneUpdateController {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        return PhoneUpdateController(
            context = context,
            scope = scope,
            version = "0.1.0",
            prefs = UpdatePrefs(context),
            dispatcher = Dispatchers.Unconfined,
            fetcher = { _, _, _, _ -> fetcher() },
        )
    }

    private fun PhoneUpdateController.checkAndJoin(
        force: Boolean = false,
        prompt: Boolean = false,
        canPrompt: () -> Boolean = { true },
    ) {
        val job = check(force = force, prompt = prompt, canPrompt = canPrompt)
        runBlocking { job?.join() }
    }

    @Test
    fun `startup check finds update and prompts once`() {
        val controller = controller { UpdateChecker.Result.Available("0.1.0", release) }
        controller.checkAndJoin(prompt = true)

        assertEquals(UpdateUiState.Available(release), controller.state)
        assertEquals(release, controller.dialog)

        controller.dismissDialog()
        assertNull(controller.dialog)
        // 已有可更新版本时不再重复请求，也不重新弹窗。
        assertNull(controller.check(force = false, prompt = true))
        assertNull(controller.dialog)
    }

    @Test
    fun `auto check does not prompt while app is not resumed but keeps update state`() {
        val controller = controller { UpdateChecker.Result.Available("0.1.0", release) }
        controller.checkAndJoin(prompt = true, canPrompt = { false })

        assertEquals(UpdateUiState.Available(release), controller.state)
        assertNull(controller.dialog)
    }

    @Test
    fun `manual check from up-to-date prompts when update becomes available`() {
        var result: UpdateChecker.Result = UpdateChecker.Result.UpToDate("0.1.0")
        val controller = controller { result }
        controller.checkAndJoin(force = true)
        assertEquals(UpdateUiState.Current("0.1.0"), controller.state)
        assertNull(controller.dialog)

        result = UpdateChecker.Result.Available("0.1.0", release)
        controller.checkAndJoin(force = true, prompt = true)
        assertEquals(UpdateUiState.Available(release), controller.state)
        assertEquals(release, controller.dialog)
    }

    @Test
    fun `failed startup check stays silent and can retry later`() {
        var result: UpdateChecker.Result = UpdateChecker.Result.Failed("网络不可用")
        val controller = controller { result }
        controller.checkAndJoin(prompt = true)
        assertTrue(controller.state is UpdateUiState.Failed)
        assertNull(controller.dialog)

        result = UpdateChecker.Result.UpToDate("0.1.0")
        controller.checkAndJoin(force = false, prompt = true)
        assertEquals(UpdateUiState.Current("0.1.0"), controller.state)
        assertNull(controller.dialog)
    }
}
