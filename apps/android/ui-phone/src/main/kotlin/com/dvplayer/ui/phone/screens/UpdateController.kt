package com.dvplayer.ui.phone.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.dvplayer.data.ApkUpdater
import com.dvplayer.data.UpdateChecker
import com.dvplayer.data.UpdatePrefs
import com.dvplayer.design.DvToastDuration
import com.dvplayer.design.DvToasts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 当前安装包的 `versionName`；读不到时退回开发版本号。 */
internal fun appVersionName(context: Context): String = runCatching {
    context.packageManager.getPackageInfo(context.packageName, 0).versionName
}.getOrNull() ?: "0.1.0"

/**
 * 手机端更新状态：检查 / 弹窗 / 下载安装都收在这里，由 [com.dvplayer.ui.phone.PhoneApp]
 * 顶层持有，启动时后台查一次，设置页「关于」与 tab 红点共用同一份结果。
 *
 * 检查本身走 [UpdateChecker] 的 10 分钟进程内缓存；这里只负责 UI 状态与
 * 「有新版时提示一次」，避免切页 / 重进关于时反复弹同一个版本。
 */
internal class PhoneUpdateController(
    private val context: Context,
    private val scope: CoroutineScope,
    val version: String,
    val prefs: UpdatePrefs,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val fetcher: (
        currentVersion: String,
        abis: List<String>,
        force: Boolean,
        proxy: String,
    ) -> UpdateChecker.Result = { currentVersion, abis, force, proxy ->
        UpdateChecker.check(
            currentVersion = currentVersion,
            abis = abis,
            target = UpdateChecker.Target.Phone,
            force = force,
            proxy = proxy,
        )
    },
) {
    var state by mutableStateOf<UpdateUiState>(UpdateUiState.Idle)
        private set

    /** 当前展示的「发现新版本」弹层；null = 不显示。 */
    var dialog by mutableStateOf<UpdateChecker.Release?>(null)
        private set

    /** 自动检查已经主动提示过的版本，同一进程内同版本不重复弹。 */
    private var promptedVersion: String? = null

    /**
     * 查一次更新。[force] 绕过缓存（设置页手动点「检查更新」）；
     * [prompt] 为真且查到新版时弹一次更新框，[canPrompt] 用来避开
     * 播放页 / 后台等不在前台的时机。
     *
     * 返回本次检查协程（已经在查 / 已有可更新版本时返回 null），测试可直接 join。
     */
    fun check(
        force: Boolean = false,
        prompt: Boolean = false,
        canPrompt: () -> Boolean = { true },
    ): Job? {
        if (state is UpdateUiState.Checking || state is UpdateUiState.Downloading) return null
        // 已经有可更新版本时不用重复请求；用户点行会直接打开弹层。
        if (!force && state is UpdateUiState.Available) return null
        state = UpdateUiState.Checking
        val proxy = prefs.githubProxy
        val abis = Build.SUPPORTED_ABIS.toList()
        return scope.launch {
            val result = withContext(dispatcher) {
                fetcher(version, abis, force, proxy)
            }
            val next = result.toUiState()
            state = next
            if (next is UpdateUiState.Available) {
                val release = next.release
                val wantPrompt = force || (prompt && promptedVersion != release.version)
                if (wantPrompt && canPrompt()) {
                    promptedVersion = release.version
                    dialog = release
                }
            }
        }
    }

    fun openDialog(release: UpdateChecker.Release) {
        dialog = release
    }

    fun dismissDialog() {
        if (state !is UpdateUiState.Downloading) dialog = null
    }

    fun openDownloadPage(release: UpdateChecker.Release) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.pageUrl)))
        }.onFailure {
            DvToasts.show("没有可用的浏览器")
        }
    }

    fun downloadAndInstall(release: UpdateChecker.Release) {
        if (state is UpdateUiState.Downloading) return
        // Android 8+ 装 APK 要用户单独授权；没授权先跳授权页，回来再点一次。
        if (!ApkUpdater.canInstall(context)) {
            DvToasts.show("请先允许 DVPlayer 安装未知应用", DvToastDuration.LONG_MS)
            ApkUpdater.openInstallPermission(context)
            return
        }
        val proxy = prefs.githubProxy
        state = UpdateUiState.Downloading(release, 0, release.sizeBytes)
        scope.launch {
            try {
                val apk = withContext(dispatcher) {
                    ApkUpdater.prune(context, release)
                    ApkUpdater.download(context, release, proxy = proxy) { done, total ->
                        state = UpdateUiState.Downloading(release, done, total)
                    }
                }
                state = UpdateUiState.Available(release)
                dialog = null
                ApkUpdater.install(context, apk)
            } catch (err: CancellationException) {
                // 页面销毁 / 重建时协程被取消：下载已停，别弹一个假的「下载失败」。
                throw err
            } catch (err: Exception) {
                state = UpdateUiState.Available(release)
                DvToasts.show(err.message ?: "下载失败", DvToastDuration.LONG_MS)
            }
        }
    }
}
