package com.dvplayer.ui.phone.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToastDuration
import com.dvplayer.design.DvToasts
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.design.pressScale
import com.dvplayer.ui.phone.ui.DialogFullscreen
import com.dvplayer.ui.phone.ui.SecretRevealToggle
import com.dvplayer.ui.phone.ui.SourceConfigIcon
import com.dvplayer.ui.phone.ui.rememberSecretReveal
import kotlinx.coroutines.launch

/** 隐私入口流程状态：关闭、隐藏列表、密码弹窗（进入或管理前验证）与管理弹窗。 */
internal sealed interface PrivateFlowState {
    data object Closed : PrivateFlowState
    data class List(val error: String? = null) : PrivateFlowState
    data class Password(val sourceId: String, val forManage: Boolean, val error: String? = null) : PrivateFlowState
    data class Manage(val sourceId: String) : PrivateFlowState
}

/**
 * 流程级互斥状态：解锁挂载与密码校验都在进行期间禁止开启第二条挂载、
 * 禁止其它行进入/管理以及重复打开列表；关闭挂载中的弹层也被忽略。
 */
internal class PrivateFlowController {
    var state by mutableStateOf<PrivateFlowState>(PrivateFlowState.Closed)
        private set
    var unlockingSourceId by mutableStateOf<String?>(null)
        private set
    var verifyingPassword by mutableStateOf(false)
        private set

    val flowOpen: Boolean get() = state !is PrivateFlowState.Closed
    val canInteractWithRows: Boolean get() = unlockingSourceId == null && !verifyingPassword
    val canCloseFlow: Boolean get() = unlockingSourceId == null && !verifyingPassword

    fun openList(): Boolean {
        if (flowOpen || !canInteractWithRows) return false
        state = PrivateFlowState.List()
        return true
    }

    fun close(): Boolean {
        if (!canCloseFlow) return false
        state = PrivateFlowState.Closed
        return true
    }

    fun tryBeginVerify(): Boolean {
        if (!canInteractWithRows) return false
        verifyingPassword = true
        return true
    }

    fun finishVerify() {
        verifyingPassword = false
    }

    fun tryBeginUnlock(sourceId: String): Boolean {
        if (!canInteractWithRows) return false
        unlockingSourceId = sourceId
        return true
    }

    fun finishUnlock() {
        unlockingSourceId = null
    }

    fun showPassword(sourceId: String, forManage: Boolean, error: String? = null) {
        state = PrivateFlowState.Password(sourceId, forManage, error)
    }

    fun showManage(sourceId: String) {
        state = PrivateFlowState.Manage(sourceId)
    }

    fun showList(error: String? = null) {
        state = PrivateFlowState.List(error)
    }
}

@Composable
internal fun PrivateSourceDialogs(
    repo: DvRepository,
    controller: PrivateFlowController,
    onUnlocked: (String) -> Unit,
    onEdit: (SourceConfig) -> Unit = {},
) {
    val flowState = controller.state
    if (flowState is PrivateFlowState.Closed) return

    val scope = rememberCoroutineScope()
    val liveHidden = repo.liveHiddenConfigs
    val liveIds = liveHidden.map { it.id }.toSet()

    // 后台同步或管理动作删掉隐藏源时动态收敛：全部消失则关闭整个空列表；
    // 密码/管理目标已不存在时退回仍存活的列表，绝不进入不存在的源。
    LaunchedEffect(liveIds, flowState, controller.unlockingSourceId) {
        if (controller.canCloseFlow) {
            when (flowState) {
                is PrivateFlowState.Closed -> Unit
                is PrivateFlowState.List -> if (liveIds.isEmpty()) controller.close()
                is PrivateFlowState.Password -> if (flowState.sourceId !in liveIds) {
                    if (liveIds.isEmpty()) controller.close() else controller.showList()
                }
                is PrivateFlowState.Manage -> if (flowState.sourceId !in liveIds) {
                    if (liveIds.isEmpty()) controller.close() else controller.showList()
                }
            }
        }
    }

    fun startUnlock(sourceId: String) {
        val cfg = repo.liveHiddenConfigs.firstOrNull { it.id == sourceId } ?: return
        if (!controller.tryBeginUnlock(sourceId)) return
        controller.showList()
        scope.launch {
            val conn = runCatching { repo.unlockPrivateSource(cfg) }.getOrNull()
            val cloudKind = cfg.kind == "p115" || cfg.kind == "quark"
            val canEnter = conn != null && (
                conn.ok || (conn.offlineIndex && (cloudKind || repo.libraryOf(sourceId).isNotEmpty()))
            )
            controller.finishUnlock()
            if (canEnter) {
                controller.close()
                onUnlocked(sourceId)
            } else {
                controller.showList(error = "连接失败，请稍后重试")
            }
        }
    }

    fun selectRow(cfg: SourceConfig) {
        if (!controller.canInteractWithRows) return
        if (repo.liveHiddenConfigs.none { it.id == cfg.id }) return
        val record = runCatching { repo.latestPrivacyRecord(cfg.id) }.getOrNull()
        if (record == null || !record.canEnterWithoutPassword) {
            controller.showPassword(cfg.id, forManage = false)
        } else {
            startUnlock(cfg.id)
        }
    }

    fun openManage(cfg: SourceConfig) {
        if (!controller.canInteractWithRows) return
        if (repo.liveHiddenConfigs.none { it.id == cfg.id }) return
        val record = runCatching { repo.latestPrivacyRecord(cfg.id) }.getOrNull()
        when {
            record == null -> controller.showList()
            record.canEnterWithoutPassword -> controller.showManage(cfg.id)
            else -> controller.showPassword(cfg.id, forManage = true)
        }
    }

    fun submitPassword(sourceId: String, password: String, forManage: Boolean) {
        if (!controller.tryBeginVerify()) return
        scope.launch {
            val ok = runCatching { repo.verifyPrivatePassword(sourceId, password) }.getOrDefault(false)
            controller.finishVerify()
            if (!ok) {
                controller.showPassword(sourceId, forManage = forManage, error = "密码错误")
            } else if (forManage) {
                controller.showManage(sourceId)
            } else {
                startUnlock(sourceId)
            }
        }
    }

    when (val current = flowState) {
        is PrivateFlowState.Closed -> Unit
        is PrivateFlowState.List -> HiddenSourceListSheet(
            repo = repo,
            rows = liveHidden,
            error = current.error,
            unlockingSourceId = controller.unlockingSourceId,
            canInteract = controller.canInteractWithRows,
            canClose = controller.canCloseFlow,
            onSelect = ::selectRow,
            onManage = ::openManage,
            onClose = { controller.close() },
        )
        is PrivateFlowState.Password -> PrivatePasswordDialog(
            error = current.error,
            enabled = controller.canInteractWithRows,
            confirmLabel = if (current.forManage) "验证" else "进入",
            forManage = current.forManage,
            sourceId = current.sourceId,
            onSubmit = { pw -> submitPassword(current.sourceId, pw, current.forManage) },
            onCancel = { if (controller.canCloseFlow) controller.showList() },
        )
        is PrivateFlowState.Manage -> PrivateManageDialog(
            repo = repo,
            sourceId = current.sourceId,
            onBackToList = { if (controller.canCloseFlow) controller.showList() },
            onUnhidden = {
                if (repo.liveHiddenConfigs.isEmpty()) controller.close() else controller.showList()
            },
            onEdit = onEdit,
        )
    }
}

@Composable
private fun HiddenSourceListSheet(
    repo: DvRepository,
    rows: List<SourceConfig>,
    error: String?,
    unlockingSourceId: String?,
    canInteract: Boolean,
    canClose: Boolean,
    onSelect: (SourceConfig) -> Unit,
    onManage: (SourceConfig) -> Unit,
    onClose: () -> Unit,
) {
    val p = DvTheme.palette
    BackHandler(enabled = canClose, onBack = onClose)
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.55f))
                .clickableNoRipple { if (canClose) onClose() },
        )
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().imePadding(),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val maxSheetHeight = maxHeight * 0.8f
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxSheetHeight)
                    .testTag("private-list-sheet")
                    .background(p.surface, RoundedCornerShape(topStart = DvRadius.Panel, topEnd = DvRadius.Panel))
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 标题前一块锁形图标瓦片，和列表行的图标同尺寸，标题区立即有身份。
                    Box(
                        Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(DvRadius.Poster))
                            .background(p.surfaceAlt),
                        contentAlignment = Alignment.Center,
                    ) {
                        SmallLockGlyph(locked = true, tint = p.accentInk, glyphSize = 18.dp)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("隐私服务器", style = DvType.SectionTitle, color = p.text)
                        Text(
                            "${rows.size} 个隐藏服务器",
                            style = DvType.Micro,
                            color = p.faint,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    DialogButton(
                        text = "关闭",
                        onClick = onClose,
                        enabled = canClose,
                        height = 32.dp,
                    )
                }
                if (error != null) {
                    Text(
                        error,
                        style = DvType.Micro,
                        color = p.danger,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(rows, key = { it.id }) { cfg ->
                        val hasPassword = repo.privacyRecords[cfg.id]?.canEnterWithoutPassword != true
                        val rowBusy = unlockingSourceId == cfg.id
                        val rowInteraction = remember(cfg.id) { MutableInteractionSource() }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("private-row-${cfg.id}")
                                .clip(RoundedCornerShape(DvRadius.Poster))
                                .background(p.surface)
                                // 深色下分层靠 1px 描边而不是阴影（设计系统惯例）；
                                // 行底用 surface，行内的 Ghost 按钮（surfaceAlt）才分得出来。
                                .border(1.dp, p.divider, RoundedCornerShape(DvRadius.Poster))
                                .pressScale(rowInteraction, pressed = 0.985f)
                                .clickable(
                                    enabled = canInteract,
                                    interactionSource = rowInteraction,
                                    indication = null,
                                ) { onSelect(cfg) }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SourceConfigIcon(cfg, 34.dp)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    cfg.name,
                                    style = DvType.CardTitle,
                                    color = p.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(top = 2.dp),
                                ) {
                                    SmallLockGlyph(
                                        locked = hasPassword,
                                        tint = if (hasPassword) p.accentInk else p.muted,
                                        glyphSize = 13.dp,
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        if (hasPassword) "需密码" else "直接进入",
                                        style = DvType.Micro,
                                        color = p.faint,
                                    )
                                }
                            }
                            if (rowBusy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = p.accent,
                                )
                                Spacer(Modifier.width(6.dp))
                            } else {
                                DialogButton(
                                    text = "进入",
                                    onClick = { onSelect(cfg) },
                                    enabled = canInteract,
                                    tone = DialogButtonTone.Tint,
                                    height = 32.dp,
                                )
                                Spacer(Modifier.width(8.dp))
                                DialogButton(
                                    text = "管理",
                                    onClick = { onManage(cfg) },
                                    enabled = canInteract,
                                    height = 32.dp,
                                    modifier = Modifier.testTag("private-manage-${cfg.id}"),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 小锁图形：只在「需密码」状态画合上的锁。免密状态刻意不画——只画锁体会
 * 剩下一个空矩形，看起来像缺字形的坏图标；「直接进入」文案已自说明。
 */
@Composable
private fun SmallLockGlyph(locked: Boolean, tint: Color, glyphSize: Dp = 16.dp) {
    if (!locked) return
    Canvas(Modifier.size(glyphSize)) {
        val stroke = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round)
        drawArc(
            color = tint,
            startAngle = 180f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(size.width * 0.25f, size.height * 0.12f),
            size = Size(size.width * 0.5f, size.height * 0.5f),
            style = stroke,
        )
        drawRoundRect(
            color = tint,
            topLeft = Offset(size.width * 0.18f, size.height * 0.42f),
            size = Size(size.width * 0.64f, size.height * 0.46f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()),
            style = stroke,
        )
    }
}

@Composable
private fun PrivatePasswordDialog(
    sourceId: String,
    forManage: Boolean,
    error: String?,
    enabled: Boolean,
    confirmLabel: String,
    onSubmit: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val p = DvTheme.palette
    var password by remember(sourceId, forManage) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (enabled) onCancel() },
        containerColor = p.surface,
        shape = RoundedCornerShape(DvRadius.Card),
        title = {
            Text(
                if (forManage) "验证隐私密码" else "隐私密码",
                style = DvType.SectionTitle,
                color = p.text,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                DialogFullscreen()
                Text(
                    if (forManage) "输入隐私密码后可管理该服务器的密码与隐藏状态。"
                    else "输入隐私密码后进入该服务器的内容。",
                    style = DvType.Caption,
                    color = p.muted,
                )
                PrivatePasswordField(
                    label = "隐私密码",
                    value = password,
                    onChange = { if (it.length <= 256) password = it },
                    placeholder = "输入隐私密码",
                    enabled = enabled,
                    testTag = "private-password-input",
                )
                if (error != null) {
                    Text(
                        error,
                        style = DvType.Micro,
                        color = p.danger,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    DialogButton(
                        text = "取消",
                        onClick = onCancel,
                        enabled = enabled,
                        modifier = Modifier.weight(1f),
                    )
                    DialogButton(
                        text = confirmLabel,
                        onClick = { onSubmit(password) },
                        enabled = enabled,
                        tone = DialogButtonTone.Primary,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {},
    )
}

@Composable
private fun PrivateManageDialog(
    repo: DvRepository,
    sourceId: String,
    onBackToList: () -> Unit,
    onUnhidden: () -> Unit,
    onEdit: (SourceConfig) -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    val hasPassword = repo.privacyRecords[sourceId]?.hasPassword == true
    var newPassword by remember(sourceId) { mutableStateOf("") }
    var confirmClear by remember(sourceId) { mutableStateOf(false) }
    var busy by remember(sourceId) { mutableStateOf(false) }
    var error by remember(sourceId) { mutableStateOf<String?>(null) }

    val sourceCfg = repo.liveHiddenConfigs.firstOrNull { it.id == sourceId }
    val sourceName = sourceCfg?.name
    AlertDialog(
        onDismissRequest = { if (!busy) onBackToList() },
        containerColor = p.surface,
        shape = RoundedCornerShape(DvRadius.Card),
        title = {
            Column {
                Text(
                    "隐私管理",
                    style = DvType.SectionTitle,
                    color = p.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (sourceName != null) {
                    Text(
                        sourceName,
                        style = DvType.Micro,
                        color = p.faint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DialogFullscreen()
                // 当前状态块：锁形图标 + 状态文案；深色下靠 1px 描边分层。
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(DvRadius.Poster))
                        .background(p.surfaceAlt)
                        .border(1.dp, p.divider, RoundedCornerShape(DvRadius.Poster))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SmallLockGlyph(
                        locked = hasPassword,
                        tint = if (hasPassword) p.accentInk else p.muted,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (hasPassword) "当前状态：已设置隐私密码" else "当前状态：无隐私密码",
                        style = DvType.Caption,
                        color = p.text,
                    )
                }
                DialogButton(
                    text = "编辑服务器",
                    enabled = !busy && sourceCfg != null,
                    onClick = { sourceCfg?.let(onEdit) },
                    modifier = Modifier.fillMaxWidth().testTag("private-edit-$sourceId"),
                )
                PrivatePasswordField(
                    label = "新隐私密码",
                    value = newPassword,
                    onChange = { if (it.length <= 256) newPassword = it },
                    placeholder = "输入新隐私密码",
                    enabled = !busy,
                    testTag = "new-privacy-password-input",
                )
                Text(
                    "留空不会修改原密码；要免密进入请使用「清除隐私密码」。",
                    style = DvType.Micro,
                    color = p.faint,
                )
                error?.let { msg ->
                    Text(msg, style = DvType.Micro, color = p.danger)
                }
                DialogButton(
                    text = "保存新密码",
                    enabled = newPassword.isNotEmpty() && !busy,
                    onClick = {
                        val pw = newPassword
                        scope.launch {
                            busy = true
                            error = null
                            val ok = runCatching { repo.updatePrivatePassword(sourceId, pw) }
                                .getOrDefault(false)
                            busy = false
                            if (ok) {
                                newPassword = ""
                                DvToasts.show("隐私密码已更新", DvToastDuration.SHORT_MS)
                            } else {
                                error = "保存失败，请稍后重试"
                            }
                        }
                    },
                    tone = DialogButtonTone.Primary,
                    modifier = Modifier.fillMaxWidth(),
                )
                DialogButton(
                    text = "清除隐私密码",
                    enabled = !busy,
                    onClick = { confirmClear = true },
                    tone = DialogButtonTone.Danger,
                    modifier = Modifier.fillMaxWidth(),
                )
                DialogButton(
                    text = "取消隐藏",
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            busy = true
                            error = null
                            val ok = runCatching { repo.unhidePrivateSource(sourceId) }.getOrDefault(false)
                            busy = false
                            if (ok) {
                                onUnhidden()
                            } else {
                                error = "取消隐藏失败，请稍后重试"
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            DialogButton(
                text = "返回",
                enabled = !busy,
                onClick = onBackToList,
            )
        },
        dismissButton = {},
    )

    if (confirmClear) {
        ClearPasswordConfirmDialog(
            busy = busy,
            onCancel = { if (!busy) confirmClear = false },
            onConfirm = {
                scope.launch {
                    busy = true
                    error = null
                    val ok = runCatching { repo.clearPrivatePassword(sourceId) }.getOrDefault(false)
                    busy = false
                    confirmClear = false
                    if (!ok) error = "清除失败，请稍后重试"
                }
            },
        )
    }
}

@Composable
private fun ClearPasswordConfirmDialog(
    busy: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val p = DvTheme.palette
    val cancelFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { cancelFocus.requestFocus() }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onCancel() },
        containerColor = p.surface,
        shape = RoundedCornerShape(DvRadius.Card),
        title = { Text("清除隐私密码？", style = DvType.SectionTitle, color = p.text) },
        text = {
            Column {
                DialogFullscreen()
                Text(
                    "清除后该服务器仍保持隐藏，下次从隐私入口选中可直接进入。",
                    style = DvType.Caption,
                    color = p.muted,
                )
            }
        },
        confirmButton = {
            DialogButton(
                text = "清除",
                enabled = !busy,
                onClick = onConfirm,
                tone = DialogButtonTone.Danger,
            )
        },
        dismissButton = {
            DialogButton(
                text = "取消",
                enabled = !busy,
                onClick = onCancel,
                modifier = Modifier.focusRequester(cancelFocus),
            )
        },
    )
}

/** 隐私弹层按钮色调：跟随设计系统的强调色语义，不用裸 Material 文字按钮。 */
private enum class DialogButtonTone {
    /** 强调填充 + 反色字：弹窗里唯一的确认动作。 */
    Primary,

    /** 强调色淡底 + 强调字：列表行内的高频动作，不抢整行视觉。 */
    Tint,

    /** 次级层底 + 正文字：导航与次级动作。 */
    Ghost,

    /** 次级层底 + 危险色字：清除这类破坏性动作。 */
    Danger,
}

/**
 * 隐私弹层统一按钮：Control 圆角、按压回弹、无涟漪（与全 App 交互一致）。
 * [enabled] 为 false 时走 [clickable] 的禁用语义（置灰且不响应）。
 */
@Composable
private fun DialogButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: DialogButtonTone = DialogButtonTone.Ghost,
    height: Dp = 40.dp,
) {
    val p = DvTheme.palette
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(DvRadius.Control)
    val bg = when {
        !enabled -> p.surfaceAlt
        tone == DialogButtonTone.Primary -> p.accent
        tone == DialogButtonTone.Tint -> p.accentSoft
        else -> p.surfaceAlt
    }
    val fg = when {
        !enabled -> p.faint
        tone == DialogButtonTone.Primary -> p.onAccent
        tone == DialogButtonTone.Tint -> p.accentInk
        tone == DialogButtonTone.Danger -> p.danger
        else -> p.text
    }
    Row(
        modifier = modifier
            .height(height)
            .clip(shape)
            .background(bg)
            // 深色下 surfaceAlt 底和 dialog/surface 底几乎同亮，分层靠 1px 描边；
            // Primary/Tint 自带强底，不需要。
            .then(
                if (tone == DialogButtonTone.Ghost || tone == DialogButtonTone.Danger) {
                    Modifier.border(1.dp, p.divider, shape)
                } else {
                    Modifier
                },
            )
            .pressScale(interaction, pressed = 0.97f)
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            text,
            style = DvType.Control.copy(fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PrivatePasswordField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    enabled: Boolean,
    testTag: String,
) {
    val p = DvTheme.palette
    val (revealed, toggleReveal) = rememberSecretReveal()
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        enabled = enabled,
        singleLine = true,
        label = { Text(label, style = DvType.Micro, color = p.faint) },
        placeholder = { Text(placeholder, style = DvType.Caption, color = p.faint) },
        textStyle = DvType.Caption.copy(color = p.text),
        visualTransformation = if (revealed) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            SecretRevealToggle(
                revealed = revealed,
                onToggle = toggleReveal,
                tint = p.faint,
            )
        },
        shape = RoundedCornerShape(DvRadius.Control),
        modifier = Modifier.fillMaxWidth().testTag(testTag),
    )
}
