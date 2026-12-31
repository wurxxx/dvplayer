package com.dvplayer.ui.tv

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.CustomConfirmResult
import com.dvplayer.core.CustomErrorKind
import com.dvplayer.core.CustomManifest
import com.dvplayer.core.CustomPreview
import com.dvplayer.core.CustomRefreshResult
import com.dvplayer.core.CustomSettingsField
import com.dvplayer.core.CustomSourceApi
import com.dvplayer.core.CustomSourceErrors
import com.dvplayer.core.CustomUpdateAssetResult
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.CustomSourceIo
import com.dvplayer.data.friendlyError
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * Android TV 自定义源：导入（URL / 系统文件选择器）+ 管理（设置 / 刷新 /
 * 替换 / 删除）。
 *
 * 全部交互沿用 TV 端既有件：[DialogShell]、[TvFormButton]、[TvSwitch]、
 * [TvInputDialog]（[TvKeyboard] 输入，不拉 IME）、[TvSecretEyeToggle] 与
 * [TvConfirmDialog]；每一行都是 DPAD 焦点的目标，焦点环 2dp 主色不隐藏。
 */

private data class TvCustomInputRequest(
    val title: String,
    val initial: String,
    val secret: Boolean = false,
    val symbols: Boolean = false,
    val chinese: Boolean = false,
    val onSave: (String) -> Unit,
)

private data class TvCustomPickerRequest(
    val title: String,
    val subtitle: String?,
    val options: List<String>,
    val selected: Int,
    val onPick: (Int) -> Unit,
)

private fun tvJsonText(value: JsonElement?): String = when (value) {
    null, JsonNull -> ""
    is JsonPrimitive -> value.content
    else -> value.toString()
}

private fun tvJsonBool(value: JsonElement?): Boolean =
    (value as? JsonPrimitive)?.booleanOrNull ?: false

private fun tvOptionLabel(field: CustomSettingsField, value: JsonElement): String =
    field.options.firstOrNull { it.value == value || tvJsonText(it.value) == tvJsonText(value) }?.label
        ?: tvJsonText(value)

private fun tvFormatLabel(format: String): String = when (format) {
    "dvplayer", "encrypted" -> "DVPlayer"
    "tvbox" -> "TVBox 配置"
    "playlist" -> "直播清单"
    else -> format.ifBlank { "未知格式" }
}

private fun tvTrustLabel(trust: String, signaturePresent: Boolean): String = when (trust) {
    "unsigned" -> "未签名"
    "encrypted-local" -> "本地文件"
    "signed-unverified" -> "含签名（未验证）"
    else -> if (signaturePresent) "含签名（未验证）" else trust.ifBlank { "未知" }
}

@Composable
private fun TvCustomRow(
    label: String,
    value: String,
    placeholder: String = "",
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    accent: Boolean = false,
    focusRequester: FocusRequester? = null,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val bringIntoView = remember { BringIntoViewRequester() }
    LaunchedEffect(focused) {
        if (focused) runCatching { bringIntoView.bringIntoView() }
    }
    val shape = RoundedCornerShape(9.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .bringIntoViewRequester(bringIntoView)
            .onFocusChanged { focused = it.isFocused && enabled }
            .then(
                if (onClick != null && enabled) {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = onClick,
                    )
                } else {
                    Modifier
                },
            )
            .background(
                when {
                    accent -> palette.accent
                    focused -> palette.glass
                    else -> Color.Transparent
                },
                shape,
            )
            .tvFocusRing(focused, shape)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            color = if (accent) palette.onAccent else palette.muted,
            fontSize = 13.sp,
            modifier = Modifier.width(120.dp),
        )
        Text(
            value.ifBlank { placeholder },
            color = when {
                accent -> palette.onAccent
                !enabled -> palette.faint
                value.isBlank() -> palette.faint
                else -> palette.text
            },
            fontSize = 14.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (onClick != null && enabled) {
            Text(
                "OK",
                color = if (accent) palette.onAccent.copy(alpha = 0.8f) else palette.faint,
                fontSize = 11.sp,
            )
        }
    }
}

@Composable
private fun TvCustomToggleRow(
    title: String,
    hint: String,
    on: Boolean,
    onChange: (Boolean) -> Unit,
    tag: String? = null,
) {
    val palette = DvTheme.palette
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = palette.text, fontSize = 13.5.sp)
            if (hint.isNotBlank()) {
                Text(hint, color = palette.faint, fontSize = 11.5.sp)
            }
        }
        Spacer(Modifier.width(8.dp))
        TvSwitch(
            on,
            modifier = if (tag != null) Modifier.testTag(tag) else Modifier,
            onChange = onChange,
        )
    }
}

@Composable
private fun TvCustomInfoLine(text: String, danger: Boolean = false, dim: Boolean = false) {
    if (text.isBlank()) return
    val palette = DvTheme.palette
    Text(
        text,
        color = when {
            danger -> palette.danger
            dim -> palette.faint
            else -> palette.text
        },
        fontSize = 12.5.sp,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
    )
}

@Composable
private fun TvCustomSection(title: String) {
    val palette = DvTheme.palette
    Text(
        title,
        color = palette.muted,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 10.dp, bottom = 4.dp),
    )
}

@Composable
private fun TvCustomError(error: String?, message: String? = null) {
    val palette = DvTheme.palette
    error?.let {
        Text(it, color = palette.danger, fontSize = 12.5.sp, modifier = Modifier.padding(top = 4.dp))
    }
    message?.let {
        Text(it, color = palette.accentInk, fontSize = 12.5.sp, modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun TvCustomPreviewInfo(preview: CustomPreview) {
    val domains = preview.permissions.domains.joinToString("、")
    val capabilities = preview.permissions.capabilities.joinToString("、")
    val unsupported = preview.permissions.unsupported.joinToString("、")
    TvCustomInfoLine("格式：${tvFormatLabel(preview.format)} · 协议 ${preview.api.ifBlank { "未知" }}")
    TvCustomInfoLine(
        listOf(preview.author, preview.version).filter { it.isNotBlank() }.joinToString(" · "),
        dim = true,
    )
    TvCustomInfoLine("信任：${tvTrustLabel(preview.trust, preview.signaturePresent)}")
    TvCustomInfoLine("指纹：${preview.fingerprint}", dim = true)
    if (preview.requires.isNotEmpty()) TvCustomInfoLine("能力声明：${preview.requires.joinToString("、")}")
    if (domains.isNotBlank()) TvCustomInfoLine("允许域名：$domains")
    if (capabilities.isNotBlank()) TvCustomInfoLine("宿主能力：$capabilities")
    if (unsupported.isNotBlank()) TvCustomInfoLine("不支持：$unsupported", danger = true)
    if (preview.permissions.http) TvCustomInfoLine("来源声明允许明文 HTTP（需你确认）", danger = true)
    if (preview.duplicateAssets.isNotEmpty()) {
        TvCustomInfoLine(
            "已有相同指纹的来源：${preview.duplicateAssets.joinToString("、") { it.displayName.ifBlank { it.assetId } }}",
            danger = true,
        )
    }
    preview.playlist?.let { playlist ->
        TvCustomSection("直播清单")
        TvCustomInfoLine("频道数：${playlist.channelCount} · 分组：${playlist.groups.size}")
        if (playlist.localFileOnly) {
            TvCustomInfoLine("本地直播清单请到手机 / IPTV 页面添加；此入口只导入在线订阅", danger = true)
        } else {
            TvCustomInfoLine("在线订阅：确认后校验并导入现有 IPTV")
        }
    }
    preview.tvbox?.let { tvbox ->
        TvCustomSection("TVBox 配置")
        TvCustomInfoLine(
            "站点 ${tvbox.counts.sites}（可用 ${tvbox.counts.supportedSites} / 不支持 ${tvbox.counts.unsupportedSites}）" +
                " · 直播 ${tvbox.counts.lives} · 解析配置 ${tvbox.counts.parses}",
        )
        if (tvbox.spiderPresent) {
            TvCustomInfoLine(
                "已声明外部 spider" + if (tvbox.spiderDeclaredMd5) "（含 md5，不作为可信签名）" else "",
                danger = true,
            )
        }
    }
}

@Composable
private fun TvCustomSettingsEditor(
    fields: List<CustomSettingsField>,
    values: Map<String, JsonElement>,
    onChange: (Map<String, JsonElement>) -> Unit,
    onInput: (TvCustomInputRequest) -> Unit,
    onPicker: (TvCustomPickerRequest) -> Unit,
) {
    if (fields.isEmpty()) return
    val palette = DvTheme.palette
    TvCustomSection("来源设置")
    fields.forEach { field ->
        val value = values[field.key] ?: field.default
        val required = if (field.required) " · 必填" else ""
        when (field.type) {
            "bool" -> TvCustomToggleRow(
                title = field.label + required,
                hint = field.help,
                on = tvJsonBool(value),
                onChange = { onChange(values + (field.key to JsonPrimitive(it))) },
            )
            "select" -> {
                val current = field.options.indexOfFirst {
                    it.value == value || tvJsonText(it.value) == tvJsonText(value)
                }.coerceAtLeast(0)
                TvCustomRow(
                    label = field.label + required,
                    value = tvOptionLabel(field, value),
                    onClick = {
                        onPicker(
                            TvCustomPickerRequest(
                                title = field.label,
                                subtitle = field.help.ifBlank { null },
                                options = field.options.map { it.label.ifBlank { tvJsonText(it.value) } },
                                selected = current,
                                onPick = { index ->
                                    val option = field.options.getOrNull(index)
                                    if (option != null) {
                                        onChange(values + (field.key to option.value))
                                    }
                                },
                            ),
                        )
                    },
                )
            }
            else -> {
                val label = field.label + required + if (field.type == "number") " · 数字" else ""
                TvCustomRow(
                    label = label,
                    value = tvJsonText(value),
                    placeholder = "未设置",
                    onClick = {
                        onInput(
                            TvCustomInputRequest(
                                title = label,
                                initial = tvJsonText(value),
                                symbols = field.type == "url" || field.type == "number",
                                onSave = { text ->
                                    onChange(values + (field.key to JsonPrimitive(text)))
                                },
                            ),
                        )
                    },
                )
                if (field.help.isNotBlank()) TvCustomInfoLine(field.help, dim = true)
            }
        }
    }
}

@Composable
private fun TvCustomLiveImportSummary(result: CustomConfirmResult) {
    TvCustomSection("直播导入结果")
    result.liveResult?.let { live ->
        TvCustomInfoLine(
            "${live.name.ifBlank { "直播清单" }}：" +
                if (live.ok) "已校验 · ${live.channelCount ?: 0} 个频道" else live.error ?: "校验失败",
            danger = !live.ok,
        )
    }
    result.liveImport?.let { import ->
        if (import.added.isNotEmpty()) {
            TvCustomInfoLine("已添加：${import.added.joinToString("、") { it.name.ifBlank { it.urlHost } }}")
        }
        if (import.skipped.isNotEmpty()) {
            TvCustomInfoLine("跳过：${import.skipped.joinToString("、") { "${it.name}：${it.reason}" }}", dim = true)
        }
        if (import.errors.isNotEmpty()) {
            TvCustomInfoLine(
                "失败：${import.errors.joinToString("、") { "${it.name}：${it.error}" }}",
                danger = true,
            )
        }
    }
}

/** 入口：初始为空走导入，非空走管理。 */
@Composable
fun TvCustomSourceDialog(
    initial: SourceConfig?,
    onDismiss: () -> Unit,
    onReconnect: (String) -> Unit,
) {
    if (initial == null) {
        TvCustomImportDialog(onDismiss)
    } else {
        TvCustomManageDialog(initial, onDismiss, onReconnect)
    }
}

private fun tvImportPreviewError(err: Throwable): String {
    val message = CustomSourceErrors.message(err)
    return when {
        message.contains("无法解封") || message.contains("读取文件") || message.contains("无法打开") -> "无法打开该文件。"
        CustomSourceErrors.classify(err) == CustomErrorKind.InteractionRequired -> "该来源需要原站验证。"
        CustomSourceErrors.classify(err) == CustomErrorKind.ConfirmRequired -> "该来源需要重新确认授权。"
        CustomSourceErrors.classify(err) == CustomErrorKind.Unsupported ||
            CustomSourceErrors.classify(err) == CustomErrorKind.NoSupportedSite ||
            CustomSourceErrors.classify(err) == CustomErrorKind.NotFound -> "不支持该文件或无法识别。"
        else -> "无法读取该来源。"
    }
}

@Composable
private fun TvCustomImportDialog(onDismiss: () -> Unit) {
    val repo = LocalDvRepo.current
    val context = LocalContext.current
    val dataDir = remember(context) { context.filesDir.absolutePath }
    val scope = rememberCoroutineScope()
    val palette = DvTheme.palette

    var mode by remember { mutableStateOf("url") }
    var url by remember { mutableStateOf("") }
    var pickedName by remember { mutableStateOf("") }
    var pickedBase64 by remember { mutableStateOf("") }
    var allowHttp by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var previewing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<CustomPreview?>(null) }
    var settings by remember { mutableStateOf<Map<String, JsonElement>>(emptyMap()) }
    var draftName by remember { mutableStateOf("") }
    var selectedSites by remember { mutableStateOf(setOf<String>()) }
    var selectedLives by remember { mutableStateOf(setOf<Int>()) }
    var liveResult by remember { mutableStateOf<CustomConfirmResult?>(null) }
    var resultConfig by remember { mutableStateOf<SourceConfig?>(null) }
    var saved by remember { mutableStateOf(false) }
    var connectNote by remember { mutableStateOf<String?>(null) }
    var previewJob by remember { mutableStateOf<Job?>(null) }
    var previewVersion by remember { mutableIntStateOf(0) }
    var privacyOn by remember { mutableStateOf(false) }
    var privacyPassword by remember { mutableStateOf("") }

    var editing by remember { mutableStateOf<TvCustomInputRequest?>(null) }
    var httpConfirm by remember { mutableStateOf<String?>(null) }
    val initialFocus = remember { FocusRequester() }

    fun clearPreviewUi() {
        preview = null
        draftName = ""
        settings = emptyMap()
        selectedSites = emptySet()
        selectedLives = emptySet()
    }

    fun confirmBlockedReason(current: CustomPreview): String? {
        if (!current.canConfirm) return "当前内容不支持直接导入。"
        if (current.permissions.http && !allowHttp) return "需先确认允许明文 HTTP。"
        if (current.format == "tvbox" && selectedSites.isEmpty() && selectedLives.isEmpty()) {
            return "没有可导入的站点或直播。"
        }
        return null
    }

    fun applyPreview(next: CustomPreview) {
        clearPreviewUi()
        val blocked = when {
            next.locked || next.needsKey -> "无法打开该文件。"
            next.format == "playlist" && !next.canConfirm -> "本地直播清单请通过 IPTV 添加。"
            else -> confirmBlockedReason(next)
        }
        if (blocked != null) {
            error = blocked
            return
        }
        preview = next
        settings = CustomSourceApi.initialSettings(next.settingsFields)
        draftName = next.displayName
        // TVBox 已隐藏站点选择 UI：内部默认选中全部可用站点（与 Windows 同口径）。
        selectedSites = next.tvbox?.sites
            ?.filter { it.supported && it.key.isNotBlank() }
            ?.map { it.key }
            ?.toSet()
            .orEmpty()
        selectedLives = emptySet()
        error = null
        if (next.permissions.http && !allowHttp) {
            httpConfirm = "该来源使用明文 HTTP，确认允许？"
        }
    }

    fun cancelPreviewWork() {
        previewJob?.cancel()
        previewJob = null
        previewVersion += 1
        previewing = false
        httpConfirm = null
    }

    fun schedulePreview(delayMs: Long = 350) {
        cancelPreviewWork()
        clearPreviewUi()
        error = null
        val version = previewVersion
        val hasInput = if (mode == "file") pickedBase64.isNotEmpty() else url.trim().isNotEmpty()
        if (!hasInput) return
        previewJob = scope.launch {
            if (delayMs > 0) delay(delayMs)
            if (version != previewVersion) return@launch
            val source = mode
            val name = pickedName
            val contentBase64 = pickedBase64
            val target = url.trim()
            if (source == "file" && contentBase64.isEmpty()) return@launch
            if (source == "url") {
                if (target.isEmpty()) return@launch
                if (!target.startsWith("http://", ignoreCase = true) &&
                    !target.startsWith("https://", ignoreCase = true)) {
                    if (version == previewVersion) error = "请输入有效的订阅地址。"
                    return@launch
                }
            }
            previewing = true
            error = null
            val result = runCatchingNoCancellation {
                withContext(Dispatchers.IO) {
                    CustomSourceApi.preview(
                        dataDir = dataDir,
                        source = source,
                        name = name,
                        contentBase64 = contentBase64,
                        url = target,
                        allowHttp = allowHttp,
                    )
                }
            }
            if (version != previewVersion) return@launch
            previewing = false
            result.onSuccess(::applyPreview)
            result.onFailure { err ->
                when (CustomSourceErrors.classify(err)) {
                    CustomErrorKind.HttpConfirmRequired -> httpConfirm = CustomSourceErrors.message(err)
                    else -> error = tvImportPreviewError(err)
                }
            }
        }
    }

    fun saveAndConnect(config: SourceConfig) {
        val failure = runCatching { repo.addSource(config, null) }.exceptionOrNull()
        if (failure != null) {
            error = "保存源失败：${failure.message ?: "请重试"}"
            return
        }
        if (privacyOn) {
            scope.launch {
                val prResult = repo.savePrivateSource(config, privacyPassword)
                if (prResult.exceptionOrNull() != null) {
                    error = "隐私服务器设置失败：${prResult.exceptionOrNull()?.message ?: "请重试"}"
                    saved = false
                    return@launch
                }
            }
        }
        saved = true
        error = null
        connectNote = null
        scope.launch {
            repo.reconnect(config.id)
            val conn = repo.connections[config.id]
            if (conn?.ok == true) {
                onDismiss()
            } else {
                connectNote = "已保存，但连接失败：" + friendlyError(conn?.error)
            }
        }
    }

    fun retryConnect(config: SourceConfig) {
        error = null
        connectNote = null
        scope.launch {
            repo.reconnect(config.id)
            val conn = repo.connections[config.id]
            if (conn?.ok == true) {
                onDismiss()
            } else {
                connectNote = "连接失败：" + friendlyError(conn?.error)
            }
        }
    }

    fun doConfirm() {
        val current = preview ?: return
        if (busy) return
        val blocked = confirmBlockedReason(current)
        if (blocked != null) {
            error = blocked
            return
        }
        busy = true
        error = null
        scope.launch {
            val result = runCatchingNoCancellation {
                withContext(Dispatchers.IO) {
                    val confirmed = CustomSourceApi.confirm(
                        dataDir = dataDir,
                        stagingId = current.stagingId,
                        name = draftName.trim().ifEmpty { current.displayName },
                        settings = settings,
                        allowHttpConfirmed = allowHttp,
                        selectedSites = selectedSites.toList(),
                        selectedLives = selectedLives.toList(),
                    )
                    val config = confirmed.sourceConfig
                    if (config != null) {
                        val assetId = confirmed.assetId.ifBlank { config.base }
                        confirmed.copy(
                            assetId = assetId,
                            sourceConfig = config.copy(
                                dataDir = dataDir,
                                proxy = "",
                            ),
                        )
                    } else {
                        confirmed
                    }
                }
            }
            busy = false
            result.onSuccess { confirmed ->
                val config = confirmed.sourceConfig
                if (config == null) {
                    liveResult = confirmed
                } else {
                    resultConfig = config
                    saveAndConnect(config)
                }
            }.onFailure { err -> error = CustomSourceErrors.message(err) }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        cancelPreviewWork()
        clearPreviewUi()
        pickedName = ""
        pickedBase64 = ""
        error = null
        val version = previewVersion
        scope.launch {
            previewing = true
            val read = runCatchingNoCancellation {
                withContext(Dispatchers.IO) { CustomSourceIo.readPicked(context, uri).getOrThrow() }
            }
            if (version != previewVersion) return@launch
            previewing = false
            read.onSuccess {
                pickedName = it.name
                pickedBase64 = it.base64
                schedulePreview()
            }.onFailure {
                error = "读取所选文件失败。"
            }
        }
    }

    fun launchFilePicker() {
        runCatching { filePicker.launch(arrayOf("*/*")) }
            .onFailure { error = "无法打开系统文件选择器。" }
    }

    LaunchedEffect(mode, pickedName, preview?.stagingId, resultConfig, liveResult, editing, httpConfirm) {
        runCatching { initialFocus.requestFocus() }
    }

    BackHandler(enabled = editing == null && httpConfirm == null) {
        onDismiss()
    }

    if (editing != null) {
        val req = editing!!
        TvInputDialog(
            title = req.title,
            initial = req.initial,
            symbols = req.symbols,
            chinese = req.chinese,
            secret = req.secret,
            onConfirm = {
                req.onSave(it)
                editing = null
            },
            onDismiss = { editing = null },
            confirmLabel = "完成",
        )
        return
    }
    if (httpConfirm != null) {
        TvConfirmDialog(
            title = "允许明文 HTTP？",
            message = httpConfirm!!,
            confirmText = "允许并继续",
            onConfirm = {
                val hasPreview = preview != null
                httpConfirm = null
                allowHttp = true
                if (hasPreview) {
                    error = null
                } else {
                    schedulePreview(0)
                }
            },
            onDismiss = {
                val hadPreview = preview != null
                httpConfirm = null
                if (hadPreview) clearPreviewUi()
                error = "未允许明文 HTTP。"
            },
        )
        return
    }

    DialogShell {
        Column(
            Modifier
                .widthIn(max = 860.dp)
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                "添加 自定义源",
                color = palette.text,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))

            if (liveResult != null) {
                TvCustomLiveImportSummary(liveResult!!)
                Spacer(Modifier.height(10.dp))
                TvFormButton(
                    text = "完成",
                    accent = true,
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                )
                return@Column
            }

            if (resultConfig != null) {
                val cfg = resultConfig!!
                TvCustomSection("导入结果")
                TvCustomInfoLine("来源：${cfg.name}")
                TvCustomInfoLine("资产：${cfg.base}", dim = true)
                if (saved) {
                    TvCustomInfoLine("已保存到本机并尝试连接", dim = true)
                }
                connectNote?.let { TvCustomInfoLine(it, danger = true) }
                TvCustomError(error)
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (!saved) {
                        TvFormButton(
                            text = if (busy) "保存中…" else "保存并连接",
                            accent = true,
                            enabled = !busy,
                            onClick = { saveAndConnect(cfg) },
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        TvFormButton(
                            text = "重试连接",
                            accent = true,
                            onClick = { retryConnect(cfg) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    TvFormButton(
                        text = "关闭",
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                }
                return@Column
            }

            val current = preview
            if (current == null) {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TvFormButton(
                        text = "订阅地址",
                        accent = mode == "url",
                        onClick = {
                            if (mode != "url") {
                                mode = "url"
                                schedulePreview()
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    TvFormButton(
                        text = "本地文件",
                        accent = mode == "file",
                        onClick = {
                            if (mode != "file") {
                                mode = "file"
                                schedulePreview()
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                if (mode == "url") {
                    TvCustomRow(
                        label = "订阅地址",
                        value = url,
                        placeholder = "粘贴订阅地址",
                        focusRequester = initialFocus,
                        onClick = {
                            editing = TvCustomInputRequest(
                                title = "订阅地址",
                                initial = url,
                                symbols = true,
                                onSave = {
                                    url = it
                                    schedulePreview()
                                },
                            )
                        },
                    )
                } else {
                    TvCustomRow(
                        label = "本地文件",
                        value = pickedName,
                        placeholder = "尚未选择",
                        focusRequester = initialFocus,
                        onClick = { launchFilePicker() },
                    )
                }
                TvCustomError(error)
                if (previewing) {
                    TvCustomInfoLine("正在识别…", dim = true)
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TvFormButton(
                        text = "取消",
                        enabled = !busy,
                        onClick = onDismiss,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                return@Column
            }

            TvCustomRow(
                label = "来源名称",
                value = draftName,
                placeholder = "默认用来源声明名",
                focusRequester = initialFocus,
                onClick = {
                    editing = TvCustomInputRequest(
                        title = "来源名称",
                        initial = draftName,
                        symbols = false,
                        chinese = true,
                        onSave = { draftName = it },
                    )
                },
            )
            TvCustomError(error)
            TvCustomSection("隐私服务器")
            TvCustomToggleRow(
                title = "隐私服务器",
                hint = "开启后从常规列表隐藏，需长按标题进入",
                on = privacyOn,
                onChange = { privacyOn = it; if (!it) privacyPassword = "" },
            )
            if (privacyOn) {
                TvCustomRow(
                    label = "隐私密码",
                    value = privacyPassword,
                    placeholder = "留空表示无需密码",
                    onClick = {
                        editing = TvCustomInputRequest(
                            title = "隐私访问密码（留空免密）",
                            initial = privacyPassword,
                            secret = true,
                            symbols = true,
                            chinese = true,
                            onSave = { if (it.length <= 256) privacyPassword = it },
                        )
                    },
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvFormButton(
                    text = "取消",
                    enabled = !busy,
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                TvFormButton(
                    text = when {
                        busy -> "处理中…"
                        current.format == "playlist" -> "导入直播订阅"
                        else -> "确认导入"
                    },
                    accent = true,
                    enabled = !busy && confirmBlockedReason(current) == null,
                    onClick = ::doConfirm,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private data class TvPendingReplace(
    val stagingId: String,
    val fileName: String,
    val displayName: String,
    val version: String,
    val format: String,
    /// 核心 diff_manifests 返回的变更；非空表示用户已看到变更，再次保存才带确认提交。
    val changes: List<String> = emptyList(),
)

@Composable
private fun TvCustomManageDialog(
    config: SourceConfig,
    onDismiss: () -> Unit,
    onReconnect: (String) -> Unit,
) {
    val repo = LocalDvRepo.current
    val context = LocalContext.current
    val dataDir = remember(context) {
        config.dataDir.ifBlank { context.filesDir.absolutePath }
    }
    val scope = rememberCoroutineScope()
    val palette = DvTheme.palette

    val cfg = config
    var manifest by remember(config.id) { mutableStateOf<CustomManifest?>(null) }
    var loadError by remember(config.id) { mutableStateOf<String?>(null) }
    var settings by remember(config.id) { mutableStateOf<Map<String, JsonElement>>(emptyMap()) }
    var savedSettings by remember(config.id) { mutableStateOf<Map<String, JsonElement>>(emptyMap()) }
    var enabledSites by remember(config.id) { mutableStateOf<List<String>>(emptyList()) }
    var savedEnabledSites by remember(config.id) { mutableStateOf<List<String>>(emptyList()) }
    var defaultSite by remember(config.id) { mutableStateOf<String?>(null) }
    var savedDefaultSite by remember(config.id) { mutableStateOf<String?>(null) }
    var hiddenSites by remember(config.id) { mutableStateOf<List<String>>(emptyList()) }
    var savedHiddenSites by remember(config.id) { mutableStateOf<List<String>>(emptyList()) }
    var instanceSummary by remember(config.id) { mutableStateOf("") }
    var allowHttp by remember(config.id) { mutableStateOf(false) }
    var savedAllowHttp by remember(config.id) { mutableStateOf(false) }
    /// 源级显示名称：存本机源配置（SourceConfig.name），和代理一起由底部保存按钮统一落盘。
    var nameDraft by remember(config.id) { mutableStateOf(config.name) }
    var savedName by remember(config.id) { mutableStateOf(config.name) }
    /// 源级 HTTP 代理：存在本机源配置里（SourceConfig.proxy），不进实例状态。
    var proxyDraft by remember(config.id) { mutableStateOf(config.proxy) }
    var savedProxy by remember(config.id) { mutableStateOf(config.proxy.trim()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<TvCustomInputRequest?>(null) }
    var picking by remember { mutableStateOf<TvCustomPickerRequest?>(null) }
    val initialFocus = remember { FocusRequester() }
    var confirmKind by remember { mutableStateOf<String?>(null) }
    var confirmMessage by remember { mutableStateOf("") }
    var confirmAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var confirmLabel by remember { mutableStateOf("确认") }
    var refreshConfirm by remember { mutableStateOf<CustomRefreshResult?>(null) }
    var pendingReplace by remember(config.id) { mutableStateOf<TvPendingReplace?>(null) }
    var initialPrivacyOn by remember(config.id) { mutableStateOf(repo.isPrivateSource(config.id)) }
    var privacyOn by remember(config.id) { mutableStateOf(repo.isPrivateSource(config.id)) }
    var privacyPassword by remember { mutableStateOf("") }
    var clearPrivacyPassword by remember { mutableStateOf(false) }
    /// 任一步已落盘但整次保存尚未成功完成：关闭或再次保存时补发重连。
    var hasPersistedChanges by remember(config.id) { mutableStateOf(false) }

    val connError = repo.connections[config.id]?.error

    LaunchedEffect(config.id, config.base) {
        val result = runCatchingNoCancellation {
            withContext(Dispatchers.IO) {
                val info = CustomSourceApi.instanceInfo(dataDir, config.id, config.base)
                val found = info.manifest ?: error("来源元数据缺失")
                found to info
            }
        }
        result.onSuccess { (found, info) ->
            manifest = found
            // 当前合并值覆盖声明默认值，保存时才不会把已有配置冲回默认。
            val loaded = CustomSourceApi.initialSettings(found.settingsFields) + info.settings
            settings = loaded
            savedSettings = loaded
            allowHttp = info.allowHttpConfirmed
            savedAllowHttp = info.allowHttpConfirmed
            enabledSites = info.enabledSites
            savedEnabledSites = info.enabledSites
            defaultSite = info.defaultSite
            savedDefaultSite = info.defaultSite
            hiddenSites = info.hiddenSites
            savedHiddenSites = info.hiddenSites
            instanceSummary = buildString {
                if (info.tvbox != null) {
                    append("已启用站点 ${info.enabledSites.size}")
                    if (info.hiddenSites.isNotEmpty()) append(" · 隐藏 ${info.hiddenSites.size}")
                    info.defaultSite?.let { append(" · 默认 $it") }
                    append(" · 直播 ${info.enabledLives.size}")
                }
            }
        }.onFailure { primaryErr ->
            val fallback = runCatchingNoCancellation {
                withContext(Dispatchers.IO) { CustomSourceApi.listAssets(dataDir) }
            }
            fallback.onSuccess { assets ->
                val found = assets.firstOrNull { it.assetId == config.base }
                manifest = found
                if (found != null) {
                    val loaded = CustomSourceApi.initialSettings(found.settingsFields)
                    settings = loaded
                    savedSettings = loaded
                    allowHttp = found.permissions.http
                    savedAllowHttp = found.permissions.http
                } else {
                    loadError = CustomSourceErrors.message(primaryErr)
                }
            }.onFailure {
                loadError = CustomSourceErrors.message(primaryErr)
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            error = null
            message = null
            val result = runCatchingNoCancellation {
                withContext(Dispatchers.IO) {
                    val picked = CustomSourceIo.readPicked(context, uri).getOrThrow()
                    val preview = CustomSourceApi.preview(
                        dataDir = dataDir,
                        source = "file",
                        name = picked.name,
                        contentBase64 = picked.base64,
                        allowHttp = false,
                    )
                    if (preview.locked) {
                        throw IllegalStateException("新文件无法解封")
                    }
                    if (preview.stagingId.isBlank()) {
                        throw IllegalStateException("该文件无法替换自定义源")
                    }
                    Triple(picked.name, preview, preview.stagingId)
                }
            }
            busy = false
            result.onSuccess { (pickedName, preview, stagingId) ->
                pendingReplace = TvPendingReplace(
                    stagingId = stagingId,
                    fileName = pickedName,
                    displayName = preview.displayName,
                    version = preview.version,
                    format = preview.format,
                )
                message = "已选择替换文件，保存后生效"
            }.onFailure { err ->
                error = CustomSourceErrors.message(err)
            }
        }
    }

    fun launchFilePicker() {
        runCatching { filePicker.launch(arrayOf("*/*")) }
            .onFailure {
                error = "无法打开系统文件选择器：${it.message ?: "此设备没有可用的文件提供程序"}；请安装文件管理应用后重试。"
            }
    }

    fun dismissDialog() {
        if (busy) return
        if (hasPersistedChanges) {
            hasPersistedChanges = false
            onReconnect(cfg.id)
        }
        onDismiss()
    }

    fun saveAll(confirmHostsNow: Boolean = false) {
        if (busy) return
        val name = nameDraft.trim()
        val proxy = proxyDraft.trim()
        if (name.isEmpty()) {
            error = "显示名称不能为空"
            message = null
            return
        }
        val settingsDirty = settings != savedSettings ||
            allowHttp != savedAllowHttp ||
            enabledSites != savedEnabledSites ||
            defaultSite != savedDefaultSite ||
            hiddenSites != savedHiddenSites
        val configDirty = name != savedName.trim() || proxy != savedProxy.trim()
        val clearingPassword = privacyOn && initialPrivacyOn && clearPrivacyPassword
        val updatingPassword = privacyOn && initialPrivacyOn && !clearPrivacyPassword && privacyPassword.isNotEmpty()
        val privacyDirty = privacyOn != initialPrivacyOn || clearingPassword || updatingPassword
        val replacing = pendingReplace != null
        if (!settingsDirty && !configDirty && !privacyDirty && !replacing) {
            error = null
            if (hasPersistedChanges) {
                hasPersistedChanges = false
                onReconnect(cfg.id)
                onDismiss()
            } else {
                message = "尚无改动，无需保存"
            }
            return
        }
        busy = true
        error = null
        message = null
        scope.launch {
            var failure: String? = null
            var confirmRequired: String? = null
            var replaceNeedsConfirm = false
            var finalManifest = manifest
            var privacyState = initialPrivacyOn
            var persisted = false
            val finalConfig = (repo.configs.firstOrNull { it.id == cfg.id } ?: cfg)
                .copy(name = name, proxy = proxy)

            if (failure == null && confirmRequired == null && replacing) {
                val pending = pendingReplace!!
                // 先不确认变更：核心能原子替换时直接完成；有域名 / 发布者 / 协议等
                // 变更时只返回 changes 且不落盘，展示给用户后再次保存才确认提交。
                val result = runCatchingNoCancellation {
                    withContext(Dispatchers.IO) {
                        CustomSourceApi.updateAsset(
                            dataDir = dataDir,
                            assetId = cfg.base,
                            stagingId = pending.stagingId,
                            confirmChanges = pending.changes.isNotEmpty(),
                        )
                    }
                }
                result.onSuccess { updated ->
                    if (updated.requiresConfirmation) {
                        if (updated.changes.isEmpty()) {
                            failure = "来源内容有变化，请重新选择文件"
                        } else {
                            pendingReplace = pending.copy(changes = updated.changes)
                            replaceNeedsConfirm = true
                        }
                    } else if (!updated.updated) {
                        failure = "核心未完成替换"
                    } else {
                        finalManifest = updated.manifest ?: finalManifest
                        manifest = finalManifest
                        pendingReplace = null
                        message = "来源内容已替换"
                        persisted = true
                    }
                }.onFailure { err ->
                    failure = CustomSourceErrors.message(err)
                }
            }

            if (failure == null && confirmRequired == null && !replaceNeedsConfirm) {
                if (settingsDirty && finalManifest == null) {
                    failure = "来源信息尚未加载，无法保存设置"
                } else if (settingsDirty && finalManifest != null) {
                    val result = runCatchingNoCancellation {
                        withContext(Dispatchers.IO) {
                            CustomSourceApi.updateSettings(
                                dataDir = dataDir,
                                assetId = cfg.base,
                                instanceId = cfg.id,
                                settings = settings,
                                confirmHosts = confirmHostsNow,
                                allowHttpConfirmed = allowHttp,
                                enabledSites = enabledSites,
                                defaultSite = defaultSite,
                                hiddenSites = hiddenSites,
                            )
                        }
                    }
                    result.onSuccess { saved ->
                        finalManifest = saved.manifest ?: finalManifest
                        savedSettings = settings
                        savedAllowHttp = allowHttp
                        savedEnabledSites = enabledSites
                        savedDefaultSite = defaultSite
                        savedHiddenSites = hiddenSites
                        persisted = true
                    }.onFailure { err ->
                        if (CustomSourceErrors.classify(err) == CustomErrorKind.ConfirmRequired) {
                            confirmRequired = CustomSourceErrors.message(err)
                        } else {
                            failure = CustomSourceErrors.message(err)
                        }
                    }
                }
            }

            if (failure == null && confirmRequired == null && !replaceNeedsConfirm) {
                if (privacyOn) {
                    if (!privacyState) {
                        val saved = repo.savePrivateSource(finalConfig, privacyPassword)
                        val err = saved.exceptionOrNull()
                        if (err != null) {
                            failure = err.message ?: "保存隐私服务器失败"
                        } else {
                            privacyState = true
                            initialPrivacyOn = true
                            savedName = name
                            savedProxy = proxy
                            privacyPassword = ""
                            clearPrivacyPassword = false
                            persisted = true
                        }
                    } else {
                        if (configDirty) {
                            val saved = runCatching { repo.addSource(finalConfig) }
                            if (saved.isFailure) {
                                failure = saved.exceptionOrNull()?.message ?: "保存源配置失败"
                            } else {
                                savedName = name
                                savedProxy = proxy
                                persisted = true
                            }
                        }
                        if (failure == null && clearingPassword) {
                            if (!repo.clearPrivatePassword(cfg.id)) {
                                failure = "清除隐私密码失败"
                            } else {
                                clearPrivacyPassword = false
                                privacyPassword = ""
                                persisted = true
                            }
                        } else if (failure == null && updatingPassword) {
                            if (!repo.updatePrivatePassword(cfg.id, privacyPassword)) {
                                failure = "设置隐私密码失败"
                            } else {
                                privacyPassword = ""
                                persisted = true
                            }
                        }
                    }
                } else {
                    if (configDirty) {
                        val saved = runCatching { repo.addSource(finalConfig) }
                        if (saved.isFailure) {
                            failure = saved.exceptionOrNull()?.message ?: "保存源配置失败"
                        } else {
                            savedName = name
                            savedProxy = proxy
                            persisted = true
                        }
                    }
                    if (failure == null && privacyState) {
                        if (!repo.unhidePrivateSource(cfg.id)) {
                            failure = "取消隐藏失败"
                        } else {
                            privacyState = false
                            initialPrivacyOn = false
                            privacyPassword = ""
                            clearPrivacyPassword = false
                            persisted = true
                        }
                    }
                }
            }

            finalManifest?.let { manifest = it }
            if (persisted) hasPersistedChanges = true
            busy = false
            if (replaceNeedsConfirm) {
                message = "来源内容有变化，确认变更后再次保存才会替换"
                return@launch
            }
            if (confirmRequired != null) {
                confirmKind = "hosts"
                confirmMessage = confirmRequired.orEmpty()
                confirmLabel = "确认授权并保存"
                confirmAction = { saveAll(confirmHostsNow = true) }
                return@launch
            }
            if (failure != null) {
                error = failure
                return@launch
            }
            hasPersistedChanges = false
            onReconnect(cfg.id)
            onDismiss()
        }
    }

    fun doRefresh(confirmChanges: Boolean = false, confirmRemoved: Boolean = false) {
        if (busy) return
        busy = true
        error = null
        message = null
        scope.launch {
            val result = runCatchingNoCancellation {
                withContext(Dispatchers.IO) {
                    CustomSourceApi.refresh(
                        dataDir = dataDir,
                        assetId = cfg.base,
                        allowHttp = allowHttp,
                        confirmChanges = confirmChanges,
                        confirmRemovedSites = confirmRemoved,
                    )
                }
            }
            busy = false
            result.onSuccess { refreshed ->
                when {
                    refreshed.upToDate -> {
                        refreshConfirm = null
                        confirmKind = null
                        confirmAction = null
                        message = "订阅已是最新"
                    }
                    refreshed.updated -> {
                        refreshConfirm = null
                        confirmKind = null
                        confirmAction = null
                        manifest = refreshed.manifest ?: manifest
                        message = "订阅已更新"
                        onReconnect(cfg.id)
                    }
                    refreshed.requiresConfirmation -> {
                        refreshConfirm = refreshed
                        confirmKind = "refresh"
                        confirmMessage = buildString {
                            append("订阅内容有变化，确认后才会原子替换：\n")
                            append(refreshed.changes.joinToString("\n"))
                            if (refreshed.removedSites.isNotEmpty()) {
                                append("\n已启用站点消失（不自动换源）：")
                                append(refreshed.removedSites.joinToString("、"))
                            }
                            refreshed.newFingerprint?.let { append("\n新指纹：$it") }
                        }
                        confirmLabel = "确认更新"
                        confirmAction = {
                            doRefresh(
                                confirmChanges = true,
                                confirmRemoved = refreshed.removedSites.isNotEmpty(),
                            )
                        }
                    }
                    else -> message = "订阅检查完成"
                }
            }.onFailure { err ->
                confirmKind = null
                confirmAction = null
                refreshConfirm = null
                error = CustomSourceErrors.message(err)
            }
        }
    }

    LaunchedEffect(Unit) {
        runCatching { initialFocus.requestFocus() }
    }

    BackHandler(enabled = editing == null && picking == null && confirmKind == null) {
        dismissDialog()
    }

    if (editing != null) {
        val req = editing!!
        TvInputDialog(
            title = req.title,
            initial = req.initial,
            symbols = req.symbols,
            chinese = req.chinese,
            secret = req.secret,
            onConfirm = {
                req.onSave(it)
                editing = null
            },
            onDismiss = { editing = null },
            confirmLabel = "完成",
        )
        return
    }
    if (picking != null) {
        val req = picking!!
        TvPickerDialog(
            title = req.title,
            subtitle = req.subtitle,
            options = req.options,
            selected = req.selected,
            onPick = { index ->
                req.onPick(index)
                picking = null
            },
            onDismiss = { picking = null },
        )
        return
    }
    if (confirmKind != null) {
        val kind = confirmKind
        TvConfirmDialog(
            title = when (kind) {
                "hosts" -> "重新确认授权域名"
                "refresh" -> "确认更新订阅"
                "replace" -> "确认替换来源文件"
                "delete" -> "删除自定义源"
                else -> "确认"
            },
            message = confirmMessage,
            confirmText = confirmLabel,
            onConfirm = {
                val action = confirmAction
                if (kind != "refresh" || action == null) {
                    confirmKind = null
                    confirmAction = null
                }
                if (kind == "delete") {
                    scope.launch {
                        repo.removeCustomSource(cfg)
                        repo.connect()
                        hasPersistedChanges = false
                        onDismiss()
                    }
                } else {
                    action?.invoke()
                }
            },
            onDismiss = {
                confirmKind = null
                confirmAction = null
                refreshConfirm = null
            },
        )
        return
    }

    DialogShell {
        Column(
            Modifier
                .widthIn(max = 860.dp)
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                "管理 · ${nameDraft.trim().ifBlank { cfg.name }.ifBlank { "自定义源" }}",
                color = palette.text,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "自定义源 ${cfg.base} · 私有资产只在本机",
                color = palette.faint,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(8.dp))

            val currentManifest = manifest
            if (currentManifest != null) {
                TvCustomPreviewInfo(
                    CustomPreview(
                        displayName = currentManifest.displayName,
                        format = currentManifest.format,
                        version = currentManifest.version,
                        author = currentManifest.author,
                        api = currentManifest.api,
                        requires = currentManifest.requires,
                        permissions = currentManifest.permissions,
                        encrypted = currentManifest.encrypted,
                        signaturePresent = currentManifest.signaturePresent,
                        trust = currentManifest.trust,
                        fingerprint = currentManifest.fingerprint,
                        duplicateAssets = emptyList(),
                    ),
                )
            } else {
                TvCustomInfoLine(loadError ?: "正在读取来源信息…", dim = loadError == null)
            }
            if (allowHttp || instanceSummary.isNotBlank()) {
                TvCustomInfoLine(
                    buildString {
                        append("已确认明文 HTTP：")
                        append(if (allowHttp) "是" else "否")
                        if (instanceSummary.isNotBlank()) append(" · $instanceSummary")
                    },
                    dim = true,
                )
            }
            connError?.let { TvCustomInfoLine(friendlyError(it), danger = true) }

            TvCustomSection("显示名称")
            TvCustomRow(
                label = "显示名称",
                value = nameDraft,
                placeholder = "输入显示名称",
                onClick = {
                    editing = TvCustomInputRequest(
                        title = "显示名称",
                        initial = nameDraft,
                        chinese = true,
                        onSave = { nameDraft = it },
                    )
                },
            )
            TvCustomInfoLine("只改本机列表里的显示名；不改来源声明名称或私有资产。", dim = true)

            if (currentManifest != null && currentManifest.settingsFields.isNotEmpty()) {
                TvCustomSettingsEditor(
                    fields = currentManifest.settingsFields,
                    values = settings,
                    onChange = { settings = it },
                    onInput = { editing = it },
                    onPicker = { picking = it },
                )
            }

            TvCustomSection("隐私服务器")
            if (privacyOn && initialPrivacyOn) {
                TvCustomRow(label = "状态", value = "已设为隐私服务器")
            }
            TvCustomToggleRow(
                title = "隐私服务器",
                hint = when {
                    privacyOn && initialPrivacyOn -> "已设为隐私服务器；关闭并保存后取消隐藏"
                    privacyOn -> "保存后从常规列表隐藏，需长按标题进入"
                    else -> "开启后从常规列表隐藏，保存后生效"
                },
                on = privacyOn,
                onChange = {
                    privacyOn = it
                    if (!it) {
                        privacyPassword = ""
                        clearPrivacyPassword = false
                    }
                },
                tag = "tv-custom-privacy-toggle",
            )
            if (privacyOn) {
                TvCustomRow(
                    label = "隐私密码",
                    value = privacyPassword,
                    placeholder = if (initialPrivacyOn) "留空保持不变" else "留空表示无需密码",
                    onClick = {
                        editing = TvCustomInputRequest(
                            title = "隐私访问密码",
                            initial = privacyPassword,
                            secret = true,
                            symbols = true,
                            chinese = true,
                            onSave = {
                                if (it.length <= 256) {
                                    privacyPassword = it
                                    if (it.isNotEmpty()) clearPrivacyPassword = false
                                }
                            },
                        )
                    },
                )
                if (initialPrivacyOn) {
                    TvCustomToggleRow(
                        title = "清除隐私密码",
                        hint = "保存后改为免密进入",
                        on = clearPrivacyPassword,
                        onChange = {
                            clearPrivacyPassword = it
                            if (it) privacyPassword = ""
                        },
                    )
                }
            }

            TvCustomSection("网络")
            TvCustomToggleRow(
                title = "允许明文 HTTP",
                hint = "保存后生效；在线刷新沿用此确认",
                on = allowHttp,
                onChange = { allowHttp = it },
            )
            TvCustomRow(
                label = "HTTP 代理",
                value = proxyDraft,
                placeholder = "留空表示直连",
                onClick = {
                    editing = TvCustomInputRequest(
                        title = "HTTP 代理（可选）",
                        initial = proxyDraft,
                        symbols = true,
                        onSave = { proxyDraft = it.trim() },
                    )
                },
            )

            pendingReplace?.let { pending ->
                TvCustomSection("替换文件")
                TvCustomInfoLine("文件：${pending.fileName}")
                TvCustomInfoLine("声明名称：${pending.displayName}", dim = true)
                if (pending.version.isNotBlank()) {
                    val ver = pending.version.trim()
                    TvCustomInfoLine("版本：${if (ver.startsWith('v')) ver else "v$ver"}", dim = true)
                }
                TvCustomInfoLine("格式：${tvFormatLabel(pending.format)}", dim = true)
                if (pending.changes.isNotEmpty()) {
                    TvCustomInfoLine("来源内容有变化，确认后再次保存才会替换：", dim = true)
                    pending.changes.forEach { TvCustomInfoLine("变化：$it", dim = true) }
                } else {
                    TvCustomInfoLine("保存后将用该文件替换来源内容。", dim = true)
                }
                TvFormButton(
                    text = "取消替换",
                    enabled = !busy,
                    onClick = { pendingReplace = null },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                )
            }

            TvCustomError(error, message)
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvFormButton(
                    text = if (busy) "保存中…" else "保存",
                    accent = true,
                    enabled = !busy,
                    onClick = { saveAll() },
                    modifier = Modifier.weight(1f),
                )
                TvFormButton(
                    text = "关闭",
                    enabled = !busy,
                    onClick = { dismissDialog() },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvFormButton(
                    text = "刷新订阅",
                    enabled = !busy,
                    onClick = { doRefresh() },
                    modifier = Modifier.weight(1f),
                )
                TvFormButton(
                    text = "替换文件…",
                    enabled = !busy,
                    onClick = { launchFilePicker() },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvFormButton(
                    text = if (busy) "处理中…" else "重新连接",
                    enabled = !busy,
                    onClick = { onReconnect(cfg.id) },
                    modifier = Modifier.weight(1f),
                )
                TvFormButton(
                    text = "删除自定义源",
                    enabled = !busy,
                    onClick = {
                        confirmKind = "delete"
                        confirmMessage = "会从这台设备移除这个自定义源及其私有资产；订阅原站和已导入的直播不受影响。"
                        confirmLabel = "删除"
                        confirmAction = null
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
