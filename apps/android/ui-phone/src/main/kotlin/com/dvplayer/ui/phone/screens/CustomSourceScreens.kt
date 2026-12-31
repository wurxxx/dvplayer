package com.dvplayer.ui.phone.screens

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.ui.phone.ui.DvPill
import com.dvplayer.ui.phone.ui.LocalRepo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

internal const val ENABLE_URL_IMPORT = false

/** 手机端自定义源：导入（文件 / 订阅地址）与管理（设置 / 刷新 / 替换 / 删除）。 */

internal fun customFormatLabel(format: String): String = when (format) {
    "dvplayer", "encrypted" -> "DVPlayer"
    "tvbox" -> "TVBox 配置"
    "playlist" -> "直播清单"
    else -> format.ifBlank { "未知格式" }
}

internal fun customTrustLabel(trust: String, signaturePresent: Boolean): String = when (trust) {
    "unsigned" -> "未签名"
    "encrypted-local" -> "本地文件"
    "signed-unverified" -> "含签名（未验证）"
    else -> if (signaturePresent) "含签名（未验证）" else trust.ifBlank { "未知" }
}

private fun jsonText(value: JsonElement?): String = when (value) {
    null, JsonNull -> ""
    is JsonPrimitive -> value.content
    else -> value.toString()
}

private fun jsonBool(value: JsonElement?): Boolean =
    (value as? JsonPrimitive)?.booleanOrNull ?: false

private fun JsonElement.sameOption(other: JsonElement): Boolean =
    this == other || jsonText(this) == jsonText(other)

private fun findOptionLabel(field: CustomSettingsField, value: JsonElement): String =
    field.options.firstOrNull { it.value.sameOption(value) }?.label ?: jsonText(value)

@Composable
private fun CustomSheetDragHandle() {
    val p = DvTheme.palette
    Box(
        Modifier
            .padding(top = 10.dp, bottom = 4.dp)
            .size(width = 36.dp, height = 4.dp)
            .clip(RoundedCornerShape(DvRadius.Capsule))
            .background(p.divider),
    )
}

@Composable
private fun CustomButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    enabled: Boolean = true,
) {
    val p = DvTheme.palette
    Row(
        modifier = modifier
            .height(36.dp)
            .clip(RoundedCornerShape(DvRadius.Control))
            .background(
                when {
                    !enabled -> p.surfaceAlt
                    accent -> p.accent
                    else -> p.accentSoft
                },
            )
            .then(if (enabled) Modifier.clickableNoRipple(onClick) else Modifier)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            text,
            style = DvType.Caption,
            fontWeight = FontWeight.SemiBold,
            color = when {
                !enabled -> p.faint
                accent -> p.onAccent
                else -> p.accentInk
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CustomSheetTitle(title: String, subtitle: String, onClose: (() -> Unit)? = null) {
    val p = DvTheme.palette
    Row(verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f)) {
            Text(title, style = DvType.SectionTitle, color = p.text)
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    style = DvType.Micro,
                    color = p.faint,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
        }
        if (onClose != null) {
            Text(
                "关闭",
                style = DvType.Micro,
                color = p.muted,
                modifier = Modifier
                    .clip(RoundedCornerShape(DvRadius.Control))
                    .clickableNoRipple(onClose)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun CustomInfoRow(label: String, value: String, danger: Boolean = false) {
    if (value.isBlank()) return
    val p = DvTheme.palette
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            label,
            style = DvType.Micro,
            color = p.faint,
            modifier = Modifier.width(82.dp),
        )
        Text(
            value,
            style = DvType.Micro,
            color = if (danger) p.danger else p.text,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun CustomSection(title: String) {
    val p = DvTheme.palette
    Text(
        title,
        style = DvType.Caption,
        fontWeight = FontWeight.SemiBold,
        color = p.muted,
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
    )
}

@Composable
private fun CustomCard(content: @Composable () -> Unit) {
    val p = DvTheme.palette
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(DvRadius.Poster))
            .background(p.surfaceAlt.copy(alpha = if (p.isDark) 0.72f else 0.55f))
            .border(1.dp, p.divider, RoundedCornerShape(DvRadius.Poster))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        content()
    }
}

@Composable
private fun CustomErrorText(error: String?) {
    if (error == null) return
    val p = DvTheme.palette
    Text(
        error,
        style = DvType.Micro,
        color = p.danger,
        modifier = Modifier.padding(top = 6.dp),
    )
}

@Composable
private fun CustomHintText(text: String) {
    val p = DvTheme.palette
    Text(text, style = DvType.Micro, color = p.faint, modifier = Modifier.padding(top = 4.dp))
}

@Composable
private fun CustomToggleRow(
    title: String,
    hint: String,
    on: Boolean,
    onChange: (Boolean) -> Unit,
    tag: String? = null,
) {
    val p = DvTheme.palette
    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = DvType.Caption, color = p.text)
            if (hint.isNotBlank()) {
                Text(hint, style = DvType.Micro, color = p.faint, modifier = Modifier.padding(top = 1.dp))
            }
        }
        Box(if (tag != null) Modifier.testTag(tag) else Modifier) {
            DvToggle(on, onChange)
        }
    }
}

@Composable
private fun CustomSettingsEditor(
    fields: List<CustomSettingsField>,
    values: Map<String, JsonElement>,
    onChange: (Map<String, JsonElement>) -> Unit,
) {
    if (fields.isEmpty()) return
    val p = DvTheme.palette
    CustomSection("来源设置")
    fields.forEach { field ->
        val value = values[field.key] ?: field.default
        val required = if (field.required) " · 必填" else ""
        when (field.type) {
            "bool" -> CustomToggleRow(
                title = field.label + required,
                hint = field.help,
                on = jsonBool(value),
                onChange = { onChange(values + (field.key to JsonPrimitive(it))) },
            )
            "select" -> {
                var expanded by remember(field.key) { mutableStateOf(false) }
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(field.label + required, style = DvType.Micro, color = p.faint)
                        Text(
                            findOptionLabel(field, value),
                            style = DvType.Caption,
                            color = p.text,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Box {
                        CustomButton(
                            text = "选择",
                            onClick = { expanded = true },
                        )
                        DropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false },
                            containerColor = p.surface,
                        ) {
                            field.options.forEach { option ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            option.label,
                                            style = DvType.Caption,
                                            color = if (option.value.sameOption(value)) p.accentInk else p.text,
                                        )
                                    },
                                    onClick = {
                                        expanded = false
                                        onChange(values + (field.key to option.value))
                                    },
                                )
                            }
                        }
                    }
                }
                CustomHintText(field.help)
            }
            else -> {
                val label = field.label + required + if (field.type == "number") " · 数字" else ""
                SettingsField(
                    label = label,
                    value = jsonText(value),
                    onChange = { onChange(values + (field.key to JsonPrimitive(it))) },
                )
                CustomHintText(field.help)
            }
        }
    }
}

@Composable
private fun CustomManifestInfo(manifest: CustomPreview) {
    CustomSection("来源信息")
    CustomCard {
        CustomInfoRow("名称", manifest.displayName)
        CustomInfoRow(
            "作者 / 版本",
            listOf(manifest.author, manifest.version).filter { it.isNotBlank() }.joinToString(" · "),
        )
        CustomInfoRow("格式", customFormatLabel(manifest.format))
        CustomInfoRow("协议", manifest.api)
        CustomInfoRow("所需能力", manifest.requires.joinToString("、"))
        CustomInfoRow("信任状态", customTrustLabel(manifest.trust, manifest.signaturePresent))
        CustomInfoRow("指纹", manifest.fingerprint)
        CustomInfoRow(
            "允许域名",
            manifest.permissions.domains.joinToString("、"),
        )
        CustomInfoRow(
            "能力声明",
            manifest.permissions.capabilities.joinToString("、"),
        )
        CustomInfoRow(
            "不支持项",
            manifest.permissions.unsupported.joinToString("、"),
            danger = manifest.permissions.unsupported.isNotEmpty(),
        )
        CustomInfoRow(
            "明文 HTTP",
            if (manifest.permissions.http) "来源声明允许；已由你确认后才启用" else "",
        )
        if (manifest.duplicateAssets.isNotEmpty()) {
            CustomInfoRow(
                "已有相同来源",
                manifest.duplicateAssets.joinToString("、") { it.displayName.ifBlank { it.assetId } },
                danger = true,
            )
        }
        if (manifest.responseType.isNotBlank()) {
            CustomInfoRow("响应类型", manifest.responseType)
        }
    }
}

@Composable
private fun CustomLiveImportSummary(result: CustomConfirmResult) {
    val import = result.liveImport
    CustomSection("直播导入结果")
    CustomCard {
        result.liveResult?.let { live ->
            CustomInfoRow(
                live.name.ifBlank { "直播清单" },
                if (live.ok) "已校验 · ${live.channelCount ?: 0} 个频道" else (live.error ?: "校验失败"),
                danger = !live.ok,
            )
        }
        if (import != null) {
            CustomInfoRow("已添加", import.added.joinToString("、") { it.name.ifBlank { it.urlHost } })
            CustomInfoRow(
                "跳过",
                import.skipped.joinToString("、") { "${it.name}：${it.reason}" },
            )
            CustomInfoRow(
                "失败",
                import.errors.joinToString("、") { "${it.name}：${it.error}" },
                danger = import.errors.isNotEmpty(),
            )
        }
    }
}

private fun importPreviewError(err: Throwable): String {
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomSourceImportSheet(
    dataDir: String,
    onDismiss: () -> Unit,
    /** 返回 null = 已保存并关闭；返回字符串 = 落盘失败原因，留在面板里显示。 */
    onImported: suspend (SourceConfig, privacyOn: Boolean, privacyPassword: String) -> String?,
) {
    val p = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var mode by remember { mutableStateOf("file") }
    var pickedName by remember { mutableStateOf("") }
    var pickedBase64 by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var allowHttp by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var previewing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var httpPrompt by remember { mutableStateOf(false) }
    var httpPromptMessage by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<CustomPreview?>(null) }
    var settings by remember { mutableStateOf<Map<String, JsonElement>>(emptyMap()) }
    var draftName by remember { mutableStateOf("") }
    var selectedSites by remember { mutableStateOf(setOf<String>()) }
    var selectedLives by remember { mutableStateOf(setOf<Int>()) }
    var liveResult by remember { mutableStateOf<CustomConfirmResult?>(null) }
    var pendingSaveConfig by remember { mutableStateOf<SourceConfig?>(null) }
    var previewJob by remember { mutableStateOf<Job?>(null) }
    var previewVersion by remember { mutableIntStateOf(0) }
    var privacyOn by remember { mutableStateOf(false) }
    var privacyPassword by remember { mutableStateOf("") }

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
            httpPrompt = true
            httpPromptMessage = "该来源使用明文 HTTP，确认允许？"
        }
    }

    fun cancelPreviewWork() {
        previewJob?.cancel()
        previewJob = null
        previewVersion += 1
        previewing = false
        httpPrompt = false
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
                    CustomErrorKind.HttpConfirmRequired -> {
                        httpPrompt = true
                        httpPromptMessage = CustomSourceErrors.message(err)
                    }
                    else -> error = importPreviewError(err)
                }
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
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
                    val failure = onImported(config, privacyOn, privacyPassword)
                    if (failure != null) {
                        // 核心已完成确认（暂存被消费），保留已确认的配置让用户重试保存，
                        // 不能再次点确认去撞已删除的暂存。
                        pendingSaveConfig = config
                        error = "保存源失败：$failure"
                    } else {
                        onDismiss()
                    }
                }
            }.onFailure { err ->
                error = CustomSourceErrors.message(err)
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = p.surface,
        contentColor = p.text,
        dragHandle = { CustomSheetDragHandle() },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 640.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .imePadding()
                .padding(bottom = 24.dp),
        ) {
            CustomSheetTitle(
                title = "自定义源",
                subtitle = "",
            )
            Spacer(Modifier.height(10.dp))

            if (liveResult != null) {
                val result = liveResult!!
                Text(
                    "直播订阅已处理",
                    style = DvType.CardTitle,
                    color = p.text,
                )
                CustomLiveImportSummary(result)
                Spacer(Modifier.height(12.dp))
                CustomButton("完成", onDismiss, Modifier.fillMaxWidth(), accent = true)
                return@Column
            }

            if (pendingSaveConfig != null) {
                val config = pendingSaveConfig!!
                Text("来源已确认，等待保存", style = DvType.CardTitle, color = p.text)
                CustomInfoRow("来源", config.name.ifBlank { "自定义源" })
                CustomInfoRow("资产", config.base)
                CustomHintText("核心已完成确认并清理暂存；保存失败时只需重试保存，不用重新导入。")
                CustomErrorText(error)
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CustomButton(
                        "重试保存",
                        {
                            scope.launch {
                                val failure = onImported(config, privacyOn, privacyPassword)
                                if (failure != null) {
                                    error = "保存源失败：$failure"
                                } else {
                                    pendingSaveConfig = null
                                    onDismiss()
                                }
                            }
                        },
                        Modifier.weight(1f),
                        accent = true,
                        enabled = !busy,
                    )
                    CustomButton("取消", onDismiss, Modifier.weight(1f), enabled = !busy)
                }
                return@Column
            }

            val current = preview
            if (current == null) {
                if (ENABLE_URL_IMPORT) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        DvPill("本地文件", selected = mode == "file", onClick = {
                            if (mode != "file") {
                                mode = "file"
                                schedulePreview()
                            }
                        })
                        DvPill("在线地址", selected = mode == "url", onClick = {
                            if (mode != "url") {
                                mode = "url"
                                schedulePreview()
                            }
                        })
                    }
                    Spacer(Modifier.height(6.dp))
                }
                if (mode == "file") {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("本地文件", style = DvType.Micro, color = p.faint)
                            Text(
                                pickedName.ifBlank { "尚未选择文件" },
                                style = DvType.Caption,
                                color = if (pickedName.isBlank()) p.faint else p.text,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        CustomButton(
                            text = if (pickedName.isBlank()) "选择文件…" else "更换文件",
                            onClick = {
                                if (busy) return@CustomButton
                                runCatching { filePicker.launch(arrayOf("*/*")) }
                                    .onFailure { error = "无法打开系统文件选择器：${it.message ?: "未知原因"}" }
                            },
                            enabled = !busy,
                        )
                    }
                } else {
                    SettingsField(
                        "订阅地址",
                        url,
                        onChange = {
                            url = it
                            schedulePreview()
                        },
                    )
                }

                if (httpPrompt) {
                    CustomHttpConfirmCard(
                        message = httpPromptMessage,
                        busy = busy,
                        onCancel = {
                            httpPrompt = false
                            error = "未允许明文 HTTP。"
                        },
                        onConfirm = {
                            allowHttp = true
                            schedulePreview(0)
                        },
                    )
                }

                CustomErrorText(error)
                if (previewing) {
                    Text(
                        "正在识别…", style = DvType.Caption, color = p.muted,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CustomButton("取消", onDismiss, Modifier.fillMaxWidth(), enabled = !busy)
                }
            } else {
                SettingsField(
                    label = "来源名称",
                    value = draftName,
                    onChange = { draftName = it },
                )
                if (httpPrompt) {
                    CustomHttpConfirmCard(
                        message = httpPromptMessage,
                        busy = busy,
                        onCancel = {
                            httpPrompt = false
                            clearPreviewUi()
                            error = "未允许明文 HTTP。"
                        },
                        onConfirm = {
                            httpPrompt = false
                            allowHttp = true
                            error = null
                        },
                    )
                }
                CustomErrorText(error)
                CustomSection("隐私服务器")
                CustomToggleRow(
                    title = "隐私服务器",
                    hint = "开启后从常规列表隐藏，需长按标题进入",
                    on = privacyOn,
                    onChange = { privacyOn = it; if (!it) privacyPassword = "" },
                )
                if (privacyOn) {
                    SettingsField(
                        label = "隐私访问密码（留空免密）",
                        value = privacyPassword,
                        isSecret = true,
                        onChange = { if (it.length <= 256) privacyPassword = it },
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CustomButton("取消", onDismiss, Modifier.weight(1f), enabled = !busy)
                    CustomButton(
                        text = when {
                            busy -> "处理中…"
                            current.format == "playlist" -> "导入直播订阅"
                            else -> "确认导入"
                        },
                        onClick = ::doConfirm,
                        modifier = Modifier.weight(1f),
                        accent = true,
                        enabled = !busy && confirmBlockedReason(current) == null,
                    )
                }
            }
        }
    }
}

@Composable
private fun CustomHttpConfirmCard(
    message: String,
    busy: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val p = DvTheme.palette
    CustomCard {
        Text(
            message.ifBlank { "该地址使用明文 HTTP，需确认允许后重试" },
            style = DvType.Caption,
            color = p.danger,
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CustomButton("取消", onCancel, enabled = !busy)
            CustomButton(
                "允许明文 HTTP 并继续",
                onConfirm,
                accent = true,
                enabled = !busy,
            )
        }
    }
}

private data class PendingReplace(
    val stagingId: String,
    val fileName: String,
    val displayName: String,
    val version: String,
    val format: String,
    /// 核心 diff_manifests 返回的变更；非空表示用户已看到变更，再次保存才带确认提交。
    val changes: List<String> = emptyList(),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomSourceManageSheet(
    config: SourceConfig,
    dataDir: String,
    onDismiss: () -> Unit,
    onReconnect: (String) -> Unit,
    onRequestDelete: () -> Unit,
) {
    val p = DvTheme.palette
    val context = LocalContext.current
    val repo = LocalRepo.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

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
    var confirmHosts by remember { mutableStateOf<String?>(null) }
    var refreshConfirm by remember { mutableStateOf<CustomRefreshResult?>(null) }
    var pendingReplace by remember(config.id) { mutableStateOf<PendingReplace?>(null) }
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
            // 兼容旧核心 / 实例缺失：至少读出元数据与声明默认值。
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

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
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
                        allowHttp = allowHttp,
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
                pendingReplace = PendingReplace(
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

    fun dismissSheet() {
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
        confirmHosts = null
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
                confirmHosts = confirmRequired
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

    fun doRefresh(confirm: Boolean = false, confirmRemoved: Boolean = false) {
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
                        confirmChanges = confirm,
                        confirmRemovedSites = confirmRemoved,
                    )
                }
            }
            busy = false
            result.onSuccess { refreshed ->
                when {
                    refreshed.upToDate -> {
                        refreshConfirm = null
                        message = "订阅已是最新"
                    }
                    refreshed.updated -> {
                        refreshConfirm = null
                        manifest = refreshed.manifest ?: manifest
                        message = "订阅已更新"
                        onReconnect(cfg.id)
                    }
                    refreshed.requiresConfirmation -> {
                        refreshConfirm = refreshed
                    }
                    else -> {
                        message = "订阅检查完成"
                    }
                }
            }.onFailure { err ->
                error = CustomSourceErrors.message(err)
            }
        }
    }

    fun doReplacePicked() {
        if (busy) return
        runCatching { filePicker.launch(arrayOf("*/*")) }
            .onFailure { error = "无法打开系统文件选择器：${it.message ?: "未知原因"}" }
    }

    ModalBottomSheet(
        onDismissRequest = { dismissSheet() },
        sheetState = sheetState,
        containerColor = p.surface,
        contentColor = p.text,
        dragHandle = { CustomSheetDragHandle() },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 640.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .imePadding()
                .padding(bottom = 24.dp),
        ) {
            CustomSheetTitle(
                title = "管理 · ${nameDraft.trim().ifBlank { cfg.name }.ifBlank { "自定义源" }}",
                subtitle = "自定义源 ${cfg.base}",
            )
            val currentManifest = manifest
            if (currentManifest != null) {
                CustomSection("来源信息")
                CustomCard {
                    CustomInfoRow("名称", currentManifest.displayName)
                    CustomInfoRow("格式", customFormatLabel(currentManifest.format))
                    if (currentManifest.version.isNotBlank()) {
                        val ver = currentManifest.version.trim()
                        CustomInfoRow("版本", if (ver.startsWith('v')) ver else "v$ver")
                    }
                }
            } else {
                CustomHintText(loadError ?: "正在读取来源信息…")
            }
            CustomErrorText(connError?.let(::friendlyError))

            CustomSection("显示名称")
            SettingsField(
                label = "显示名称",
                value = nameDraft,
                onChange = { nameDraft = it },
            )
            CustomHintText("只改本机列表里的显示名；不改来源声明名称或私有资产。")

            if (currentManifest != null && currentManifest.settingsFields.isNotEmpty()) {
                CustomSettingsEditor(
                    fields = currentManifest.settingsFields,
                    values = settings,
                    onChange = { settings = it },
                )
            }

            confirmHosts?.let { prompt ->
                CustomCard {
                    Text("需要重新确认授权域名", style = DvType.Caption, fontWeight = FontWeight.SemiBold, color = p.text)
                    CustomHintText(prompt)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CustomButton("取消", { confirmHosts = null }, enabled = !busy)
                        CustomButton(
                            "确认授权并保存",
                            { saveAll(confirmHostsNow = true) },
                            accent = true,
                            enabled = !busy,
                        )
                    }
                }
            }

            CustomSection("隐私服务器")
            if (privacyOn && initialPrivacyOn) {
                CustomInfoRow("状态", "已设为隐私服务器")
            }
            CustomToggleRow(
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
                tag = "custom-manage-privacy-toggle",
            )
            if (privacyOn) {
                SettingsField(
                    label = if (initialPrivacyOn) "隐私访问密码（留空保持不变）" else "隐私访问密码（留空免密）",
                    value = privacyPassword,
                    isSecret = true,
                    onChange = {
                        if (it.length <= 256) {
                            privacyPassword = it
                            if (it.isNotEmpty()) clearPrivacyPassword = false
                        }
                    },
                )
                if (initialPrivacyOn) {
                    CustomToggleRow(
                        title = "清除隐私密码",
                        hint = "保存后改为免密进入",
                        on = clearPrivacyPassword,
                        onChange = {
                            clearPrivacyPassword = it
                            if (it) privacyPassword = ""
                        },
                        tag = "custom-manage-clear-privacy-toggle",
                    )
                }
            }

            CustomSection("网络")
            CustomToggleRow(
                title = "允许明文 HTTP",
                hint = "保存后生效；在线刷新沿用此确认",
                on = allowHttp,
                onChange = { allowHttp = it },
            )
            SettingsField(
                label = "HTTP 代理（可选）",
                value = proxyDraft,
                onChange = { proxyDraft = it },
            )
            CustomHintText("这个源的接口、海报和播放请求都会走这个代理；留空表示直连。")

            pendingReplace?.let { pending ->
                CustomSection("替换文件")
                CustomCard {
                    CustomInfoRow("文件", pending.fileName)
                    CustomInfoRow("声明名称", pending.displayName)
                    if (pending.version.isNotBlank()) {
                        val ver = pending.version.trim()
                        CustomInfoRow("版本", if (ver.startsWith('v')) ver else "v$ver")
                    }
                    CustomInfoRow("格式", customFormatLabel(pending.format))
                    if (pending.changes.isNotEmpty()) {
                        CustomHintText("来源内容有变化，确认后再次保存才会替换：")
                        pending.changes.forEach { CustomInfoRow("变化", it) }
                    } else {
                        CustomHintText("保存后将用该文件替换来源内容。")
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CustomButton("取消替换", { pendingReplace = null }, enabled = !busy)
                    }
                }
            }

            refreshConfirm?.let { pending ->
                CustomSection("刷新需要确认")
                CustomCard {
                    Text("订阅内容有变化，确认后才会原子替换：", style = DvType.Caption, color = p.text)
                    pending.changes.forEach { CustomInfoRow("变化", it) }
                    if (pending.removedSites.isNotEmpty()) {
                        CustomInfoRow(
                            "已启用站点消失",
                            pending.removedSites.joinToString("、") + "（不会自动换源）",
                            danger = true,
                        )
                    }
                    pending.newFingerprint?.let { CustomInfoRow("新指纹", it) }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CustomButton("暂不更新", { refreshConfirm = null }, enabled = !busy)
                        CustomButton(
                            "确认更新",
                            { doRefresh(confirm = true, confirmRemoved = pending.removedSites.isNotEmpty()) },
                            accent = true,
                            enabled = !busy,
                        )
                    }
                }
            }

            CustomErrorText(error)
            message?.let {
                Text(it, style = DvType.Micro, color = p.accentInk, modifier = Modifier.padding(top = 6.dp))
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CustomButton(
                    text = if (busy) "保存中…" else "保存",
                    onClick = { saveAll() },
                    modifier = Modifier.weight(1f),
                    accent = true,
                    enabled = !busy,
                )
                CustomButton("关闭", { dismissSheet() }, Modifier.weight(1f), enabled = !busy)
            }
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CustomButton(
                    text = "替换文件…",
                    onClick = ::doReplacePicked,
                    modifier = Modifier.weight(1f),
                    enabled = !busy,
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CustomButton(
                    text = if (busy) "处理中…" else "重新连接",
                    onClick = { onReconnect(cfg.id) },
                    modifier = Modifier.weight(1f),
                    enabled = !busy,
                )
                CustomButton(
                    text = "删除自定义源",
                    onClick = {
                        if (busy) return@CustomButton
                        if (hasPersistedChanges) {
                            hasPersistedChanges = false
                            onReconnect(cfg.id)
                        }
                        onRequestDelete()
                    },
                    modifier = Modifier.weight(1f),
                    enabled = !busy,
                )
            }
        }
    }
}
