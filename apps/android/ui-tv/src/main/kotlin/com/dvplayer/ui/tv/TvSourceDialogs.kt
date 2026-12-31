package com.dvplayer.ui.tv

import androidx.activity.compose.BackHandler
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.CircleShape
import com.dvplayer.core.CatalogProfile
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.SourceState
import com.dvplayer.data.friendlyError
import com.dvplayer.data.sourceKindLabel
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.data.sourceState
import com.dvplayer.data.sourceSubtitle
import com.dvplayer.design.DvTheme
import com.dvplayer.design.SourceIcon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 源管理弹层组：类型弹层 → 表单 → 动作菜单 → 删除确认，BACK 按组合层级
 * 从里往外收（表单 / 弹层自己的 BackHandler 先命中）。
 *
 * [scope] 用来发起重连与删除后的整表重连；成功与否都落到 repo 的快照
 * 状态上，源列表 / 设置页 / 首页聚合（sourcesRevision）自动跟着刷。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TvSourceManagerDialogs(
    manager: TvSourceManager,
    scope: CoroutineScope,
    onPlayItem: (String) -> Unit = {},
    onPlayLive: (url: String, title: String, headersJson: String, proxy: String) -> Unit =
        { _, _, _, _ -> },
    onSavePrivate: (suspend (SourceConfig, String, (Boolean, String?) -> Unit) -> Unit)? = null,
) {
    val repo = LocalDvRepo.current

    if (manager.kindPicker) {
        TvPickerDialog(
            title = "添加源",
            subtitle = "选择源类型",
            options = TvSourceKinds.ids.map { sourceKindLabel(it) },
            optionIcons = TvSourceKinds.ids,
            selected = 0,
            onPick = { index ->
                val kind = TvSourceKinds.ids[index]
                manager.kindPicker = false
                if (TvSourceKinds.isCustom(kind)) {
                    // 自定义源使用独立导入弹层，不进普通服务器 / 网盘表单。
                    manager.form = null
                    manager.custom = TvCustomTarget(null)
                } else {
                    manager.custom = null
                    manager.form = TvSourceFormTarget(null, kind)
                }
            },
            onDismiss = { manager.kindPicker = false },
        )
    }

    manager.form?.let { target ->
        val initialCfg = target.initial
        if (initialCfg == null || !repo.isPrivateSource(initialCfg.id)) {
            TvSourceFormDialog(
                initial = initialCfg,
                presetKind = target.presetKind,
                // 网盘源编辑态的「删除」入口：先收编辑弹层，再开删除确认。
                onDelete = if (initialCfg != null && TvSourceKinds.isCloud(initialCfg.kind)) {
                    {
                        manager.form = null
                        manager.openDelete(initialCfg)
                    }
                } else {
                    null
                },
                onDismiss = { manager.form = null },
                onSavePrivate = onSavePrivate,
            )
        }
    }

    manager.custom?.let { target ->
        TvCustomSourceDialog(
            initial = target.initial,
            onDismiss = { manager.custom = null },
            onReconnect = { id -> scope.launch { repo.reconnect(id) } },
        )
    }

    manager.actionsFor?.let { cfg ->
      if (!repo.isPrivateSource(cfg.id)) {
        val liveLibrary = repo.libraryOf(cfg.id).firstOrNull { it.category == "live" }
        TvSourceActionSheet(
            cfg = cfg,
            onEdit = { manager.openEdit(cfg) },
            onReconnect = {
                manager.actionsFor = null
                scope.launch { repo.reconnect(cfg.id) }
            },
            onDelete = { manager.openDelete(cfg) },
            onOpenCloud = {
                manager.actionsFor = null
                manager.cloudSource = cfg
            },
            onOpenLive = liveLibrary?.let { lib ->
                {
                    manager.openLive(TvLiveTarget(cfg.id, lib.id, lib.title))
                }
            },
            onDismiss = { manager.actionsFor = null },
        )
      }
    }

    manager.live?.let { target ->
        TvSourceLiveScreen(
            sourceId = target.sourceId,
            libraryId = target.libraryId,
            title = target.title,
            onClose = { manager.live = null },
            onPlayLive = onPlayLive,
            onPlayItem = onPlayItem,
        )
    }

    manager.deleteTarget?.let { cfg ->
        TvConfirmDialog(
            title = "删除源「${cfg.name}」？",
            message = if (TvSourceKinds.isCustom(cfg.kind)) {
                "会从这台设备移除这个自定义源及其私有资产；订阅原站和已导入的直播不受影响。"
            } else {
                "删除后需要重新添加这个源。"
            },
            confirmText = "删除",
            onConfirm = {
                manager.deleteTarget = null
                if (TvSourceKinds.isCustom(cfg.kind)) {
                    scope.launch {
                        repo.removeCustomSource(cfg)
                        repo.connect()
                    }
                } else {
                    repo.removeSource(cfg.id)
                    // MediaHub 没有移除接口：整表重连，旧句柄重建（同设置页旧口径）。
                    scope.launch { repo.connect() }
                }
            },
            onDismiss = { manager.deleteTarget = null },
        )
    }
}

// ------------------------------------------------------------------ 动作菜单

/**
 * 源卡片 / 源行的 OK 落点：编辑 / 重连 / 删除 / 取消。
 * 初始焦点落「编辑」（第一个非破坏性动作），删除另有二次确认。
 */
@Composable
private fun TvSourceActionSheet(
    cfg: SourceConfig,
    onEdit: () -> Unit,
    onReconnect: () -> Unit,
    onDelete: () -> Unit,
    onOpenCloud: () -> Unit,
    onOpenLive: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val repo = LocalDvRepo.current
    val palette = DvTheme.palette
    BackHandler(enabled = true) { onDismiss() }
    val editFocus = remember { FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        runCatching { editFocus.requestFocus() }
    }
    val conn = repo.connections[cfg.id]
    val state = sourceState(conn, repo.reconnecting.contains(cfg.id))
    val isCloud = TvSourceKinds.isCloud(cfg.kind)
    var profile by remember(cfg.id) { mutableStateOf<CatalogProfile?>(null) }
    var profileError by remember(cfg.id) { mutableStateOf<String?>(null) }
    var profileLoading by remember(cfg.id) { mutableStateOf(false) }
    var profileTick by remember(cfg.id) { mutableStateOf(0) }
    androidx.compose.runtime.LaunchedEffect(cfg.id, isCloud, profileTick) {
        if (!isCloud) return@LaunchedEffect
        profileLoading = true
        profileError = null
        runCatchingNoCancellation { repo.catalog.profile(cfg.id, refresh = profileTick > 0) }
            .onSuccess { profile = it }
            .onFailure { profileError = it.message ?: "账号资料暂时不可用" }
        profileLoading = false
    }
    val dot = when (state) {
        SourceState.Connected -> palette.success
        SourceState.Connecting -> palette.warning
        SourceState.Failed -> palette.danger
        SourceState.Idle -> palette.faint
    }
    val statusLabel = when (state) {
        SourceState.Connected -> "已连接"
        SourceState.Connecting -> "连接中"
        SourceState.Failed -> "失败"
        SourceState.Idle -> "未连接"
    }
    DialogShell {
        Column(
            Modifier
                .widthIn(max = 400.dp)
                .heightIn(max = 600.dp)
                .verticalScroll(androidx.compose.foundation.rememberScrollState()),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TvSourceIcon(cfg, 22.dp)
                Spacer(Modifier.width(9.dp))
                Text(
                    cfg.name,
                    color = palette.text,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                sourceSubtitle(cfg.kind, cfg.base, cfg.paths),
                color = palette.faint,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(6.dp).background(dot, RoundedCornerShape(99.dp)))
                Spacer(Modifier.width(5.dp))
                Text(statusLabel, color = palette.subtle, fontSize = 12.sp)
                if (state == SourceState.Failed && !conn?.error.isNullOrBlank()) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        // 网盘源没有 Cookie 输入框：核心 AUTH_EXPIRED 文案里的
                        // 「粘贴 Cookie」半句在 TV 上是误导，换成指向扫码的口径。
                        if (TvSourceKinds.isCloud(cfg.kind) && cloudAuthExpired(conn?.error)) {
                            "网盘未登录或凭据已失效，请扫码重新登录"
                        } else {
                            friendlyError(conn?.error)
                        },
                        color = palette.danger,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            if (onOpenLive != null) {
                Spacer(Modifier.height(8.dp))
                TvSheetOption(text = "直播频道", onClick = onOpenLive)
            }
            if (isCloud) {
                Spacer(Modifier.height(10.dp))
                val p = profile
                if (p != null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(palette.surfaceAlt, RoundedCornerShape(10.dp))
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val avatar = remember(p.avatar) {
                            if (p.avatar.isBlank()) null else runCatching {
                                val bytes = Base64.decode(p.avatar.substringAfterLast(',', p.avatar), Base64.DEFAULT)
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            }.getOrNull()
                        }
                        Box(
                            Modifier.size(40.dp).clip(CircleShape).background(palette.glassPill),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (avatar != null) {
                                Image(
                                    bitmap = avatar.asImageBitmap(),
                                    contentDescription = null,
                                    modifier = Modifier.fillMaxWidth().height(40.dp),
                                )
                            } else {
                                Text(
                                    p.displayName.take(1).ifBlank { "网" },
                                    color = palette.text,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                p.displayName.ifBlank { cfg.name },
                                color = palette.text,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val membership = p.membership.takeIf { it.isNotBlank() } ?: if (p.vip) "会员" else "普通用户"
                            Text(
                                listOf(
                                    p.userId.takeIf { it.isNotBlank() && it != p.name }?.let { "ID：$it" } ?: "",
                                    membership,
                                ).filter { it.isNotBlank() }.joinToString(" · "),
                                color = palette.muted,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val capacity = tvCloudCapacity(p.used, p.total)
                            if (capacity.isNotBlank()) {
                                Text(capacity, color = palette.subtle, fontSize = 11.sp)
                            }
                            if (p.warning.isNotBlank()) {
                                Text(p.warning, color = palette.warning, fontSize = 11.sp)
                            }
                        }
                    }
                } else {
                    Text(
                        when {
                            profileLoading -> "正在读取账号资料…"
                            profileError != null -> "账号资料暂时不可用：$profileError"
                            else -> "暂无账号资料"
                        },
                        color = if (profileError != null) palette.warning else palette.faint,
                        fontSize = 11.5.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(6.dp))
                TvSheetOption(
                    text = if (profileLoading) "刷新资料中…" else "刷新账号资料",
                    enabled = !profileLoading,
                    onClick = { profileTick++ },
                )
                Spacer(Modifier.height(10.dp))
                TvSheetOption(text = "网盘文件与媒体库", onClick = onOpenCloud)
            }
            Spacer(Modifier.height(14.dp))
            TvSheetOption(text = "编辑", focusRequester = editFocus, onClick = onEdit)
            TvSheetOption(
                text = if (state == SourceState.Failed) "重试连接" else "重新连接",
                enabled = state != SourceState.Connecting,
                onClick = onReconnect,
            )
            TvSheetOption(text = "删除", color = palette.danger, onClick = onDelete)
            Spacer(Modifier.height(6.dp))
            TvSheetOption(text = "取消", onClick = onDismiss)
        }
    }
}

/** 动作菜单里的一行：玻璃底焦点态，焦点环 2dp 主色（同 TvPickerOption 语言）。 */
@Composable
private fun TvSheetOption(
    text: String,
    onClick: () -> Unit,
    color: Color? = null,
    enabled: Boolean = true,
    focusRequester: FocusRequester? = null,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(9.dp)
    Row(
        Modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .background(if (focused) palette.glass else Color.Transparent, shape)
            .tvFocusRing(focused, shape)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            color = when {
                color != null -> color
                enabled -> palette.text
                else -> palette.faint
            },
            fontSize = 14.sp,
            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

private fun tvCloudCapacity(used: Long?, total: Long?): String {
    if (total == null || total <= 0) return ""
    fun gb(value: Long): String = "%.2f GB".format(value / (1024.0 * 1024 * 1024))
    return if (used != null) "${gb(used)} / ${gb(total)}" else "共 ${gb(total)}"
}
