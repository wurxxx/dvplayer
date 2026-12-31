package com.dvplayer.ui.tv

import com.dvplayer.core.readableResolution
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.ItemSource
import com.dvplayer.data.VersionMode
import com.dvplayer.data.VersionPrefsStore
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme

/**
 * TV 版本弹层共用的卡片外壳：整屏压暗 + 居中磨砂大圆角卡片。
 *
 * 旧版直接复用通用 [DialogShell]（纯色小卡、20dp 内边距），内容贴边像
 * 调试面板。这里统一成：标题图标块 + 标题 / 说明 + 可滚动内容 + 底部
 * 返回提示与关闭钮；卡片带顶部主色微光、发丝描边和投影，和详情页玻璃
 * 语言一致。初始焦点由各弹层指定，打开即落在可操作项上。
 */
@Composable
private fun VersionDialogPanel(
    title: String,
    subtitle: String,
    icon: DvGlyph,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = DvTheme.palette
    BackHandler(enabled = true) { onDismiss() }
    val shape = RoundedCornerShape(28.dp)
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.72f)),
        contentAlignment = Alignment.Center,
    ) {
        BoxWithConstraints {
            val cardWidth = minOf(maxWidth * 0.86f, 760.dp)
            val maxHeight = maxHeight * 0.88f
            Column(
                Modifier
                    .width(cardWidth)
                    .heightIn(max = maxHeight)
                    .background(palette.surface, shape)
                    .background(
                        Brush.verticalGradient(
                            0f to palette.accent.copy(alpha = 0.16f),
                            0.28f to Color.Transparent,
                            1f to Color.Transparent,
                        ),
                        shape,
                    )
                    .border(1.dp, Color.White.copy(alpha = 0.10f), shape)
                    .padding(horizontal = 28.dp, vertical = 24.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.accentSoft),
                        contentAlignment = Alignment.Center,
                    ) {
                        DvGlyph(icon, tint = palette.accentInk, sizeDp = 19)
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            title,
                            color = palette.text,
                            fontSize = 21.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            subtitle,
                            color = palette.muted,
                            fontSize = 12.5.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.height(18.dp))
                // 中间内容区吃剩余高度、内容超高时只滚这一块：标题与底部
                // 关闭钮永远完整（优先来源模式比自动模式多一行来源选项）。
                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    content = content,
                )
                Spacer(Modifier.height(18.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "按返回键关闭",
                        color = palette.faint,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    TvDialogButton(
                        text = "关闭",
                        onClick = onDismiss,
                        modifier = Modifier.width(116.dp),
                    )
                }
            }
        }
    }
}

/** TV 版本列表弹层：DPAD 可操作，离线行灰显不可播；支持仅当前版本切换。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TvVersionSheet(
    rows: List<ItemSource>,
    currentItemId: String?,
    currentOnly: Boolean,
    onToggleCurrentOnly: () -> Unit,
    onPick: (ItemSource) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = DvTheme.palette
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }
    VersionDialogPanel(
        title = "选择播放版本",
        subtitle = if (rows.isEmpty()) "暂无可用版本" else "共 ${rows.size} 个版本 · 同一集有多个来源时选一版播放",
        icon = DvGlyph.ListRows,
        onDismiss = onDismiss,
    ) {
        VersionFilterChip(
            text = if (currentOnly) "仅当前版本 · 开" else "仅当前版本",
            selected = currentOnly,
            onClick = onToggleCurrentOnly,
            modifier = Modifier.focusRequester(firstFocus),
        )
        Spacer(Modifier.height(14.dp))
        if (rows.isEmpty()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(120.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.White.copy(alpha = 0.04f)),
                contentAlignment = Alignment.Center,
            ) {
                Text("暂无可用版本", color = palette.faint, fontSize = 14.sp)
            }
        } else {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rows.forEach { row ->
                    TvVersionRow(
                        source = row,
                        current = row.itemId == currentItemId,
                        onClick = { onPick(row) },
                    )
                }
            }
        }
    }
}

/** 「仅当前版本」过滤胶囊：选中主色浅底 + 勾，焦点主色环。 */
@Composable
private fun VersionFilterChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Row(
        modifier
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .clip(shape)
            .background(if (selected) palette.accentSoft else Color.White.copy(alpha = 0.05f), shape)
            .border(
                1.dp,
                if (selected) palette.accent.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.09f),
                shape,
            )
            .tvFocusRing(focused, shape)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) {
            DvGlyph(DvGlyph.Check, tint = palette.accentInk, sizeDp = 13)
            Spacer(Modifier.width(6.dp))
        }
        Text(
            text,
            color = if (selected) palette.accentInk else palette.subtle,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun TvVersionRow(
    source: ItemSource,
    current: Boolean,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(16.dp)
    val available = source.available
    val label = source.label?.takeIf { it.isNotBlank() }
        ?: readableResolution(source.resolution)
        ?: source.sourceName
    val resolution = readableResolution(source.resolution)
    Column(
        Modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = available,
                onClick = onClick,
            )
            .clip(shape)
            .background(
                when {
                    focused -> Color.White.copy(alpha = 0.12f)
                    current -> palette.accent.copy(alpha = 0.11f)
                    else -> Color.White.copy(alpha = 0.045f)
                },
                shape,
            )
            .border(
                1.dp,
                when {
                    current -> palette.accent.copy(alpha = 0.38f)
                    else -> Color.White.copy(alpha = 0.07f)
                },
                shape,
            )
            .tvFocusRing(focused, shape)
            .padding(horizontal = 16.dp, vertical = 13.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (current) palette.accentSoft else Color.White.copy(alpha = 0.07f),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (resolution != null) {
                    Text(
                        resolution,
                        color = if (!available) palette.faint else if (current) palette.accentInk else palette.subtle,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                } else {
                    DvGlyph(
                        DvGlyph.Play,
                        tint = if (!available) palette.faint else if (current) palette.accentInk else palette.subtle,
                        sizeDp = 16,
                    )
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        label,
                        color = if (available) palette.text else palette.faint,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (current) {
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "当前",
                            color = palette.accentInk,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(palette.accentSoft)
                                .padding(horizontal = 9.dp, vertical = 3.dp),
                        )
                    }
                }
                Spacer(Modifier.height(5.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        source.sourceName,
                        color = if (available) palette.muted else palette.faint,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        if (!available) "离线 / 不可用" else sourceProgressLabel(source.progress),
                        color = if (!available) palette.danger.copy(alpha = 0.85f) else palette.faint,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                    )
                }
            }
            if (available && !current) {
                Spacer(Modifier.width(10.dp))
                DvGlyph(DvGlyph.ChevronRight, tint = palette.faint, sizeDp = 15)
            }
        }
    }
}

/** TV 版本偏好弹层：模式（自动 / 优先来源 / 每次询问）与优先来源。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TvVersionPrefsDialog(
    prefs: VersionPrefsStore,
    sourceOptions: List<Pair<String, String>>,
    onDismiss: () -> Unit,
) {
    val palette = DvTheme.palette
    var mode by remember { mutableStateOf(prefs.mode) }
    var preferred by remember { mutableStateOf(prefs.preferredSourceId) }
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }
    VersionDialogPanel(
        title = "版本偏好",
        subtitle = "同一部片 / 同一集有多个来源时默认选哪一版",
        icon = DvGlyph.Settings,
        onDismiss = onDismiss,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Text("默认策略", color = palette.muted, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                VersionModeCard(
                    title = "自动选择",
                    description = "按记录与进度自动挑",
                    icon = DvGlyph.Play,
                    selected = mode == VersionMode.Auto,
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(firstFocus),
                    onClick = {
                        mode = VersionMode.Auto
                        prefs.mode = VersionMode.Auto
                    },
                )
                VersionModeCard(
                    title = "优先指定来源",
                    description = "自动选时偏向该来源",
                    icon = DvGlyph.Star,
                    selected = mode == VersionMode.PreferSource,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        mode = VersionMode.PreferSource
                        prefs.mode = VersionMode.PreferSource
                    },
                )
                VersionModeCard(
                    title = "每次询问",
                    description = "多版本时先让你选",
                    icon = DvGlyph.ListRows,
                    selected = mode == VersionMode.Ask,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        mode = VersionMode.Ask
                        prefs.mode = VersionMode.Ask
                    },
                )
            }
            if (mode == VersionMode.PreferSource) {
                Spacer(Modifier.height(18.dp))
                Text("优先来源", color = palette.muted, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(10.dp))
                if (sourceOptions.isEmpty()) {
                    Text("还没有可选的媒体源", color = palette.faint, fontSize = 12.5.sp)
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        sourceOptions.forEach { (id, name) ->
                            VersionSourceChip(
                                text = name,
                                selected = preferred == id,
                                onClick = {
                                    preferred = id
                                    prefs.preferredSourceId = id
                                },
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.White.copy(alpha = 0.045f))
                    .border(1.dp, Color.White.copy(alpha = 0.06f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DvGlyph(DvGlyph.Star, tint = palette.accentInk, sizeDp = 15)
                Spacer(Modifier.width(10.dp))
                Text(
                    when (mode) {
                        VersionMode.Auto -> "按原记录、记住的版本和进度自动选择。"
                        VersionMode.PreferSource -> "自动选择时优先来自指定来源的版本。"
                        VersionMode.Ask -> "有多个可用版本且没有续播记录时先让你选。"
                    },
                    color = palette.muted,
                    fontSize = 12.5.sp,
                )
            }
        }
    }
}

/** 偏好模式卡：图标 + 标题 + 一句说明，选中主色浅底 + 勾，焦点主色环。 */
@Composable
private fun VersionModeCard(
    title: String,
    description: String,
    icon: DvGlyph,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .clip(shape)
            .background(
                when {
                    selected -> palette.accentSoft
                    focused -> Color.White.copy(alpha = 0.10f)
                    else -> Color.White.copy(alpha = 0.045f)
                },
                shape,
            )
            .border(
                1.dp,
                if (selected) palette.accent.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.07f),
                shape,
            )
            .tvFocusRing(focused, shape)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            DvGlyph(
                icon,
                tint = if (selected) palette.accentInk else palette.subtle,
                sizeDp = 18,
            )
            Spacer(Modifier.weight(1f))
            if (selected) {
                DvGlyph(DvGlyph.CheckCircle, tint = palette.accentInk, sizeDp = 16)
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            title,
            color = if (selected) palette.accentInk else palette.text,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            description,
            color = if (selected) palette.accentInk.copy(alpha = 0.78f) else palette.muted,
            fontSize = 11.5.sp,
            maxLines = 2,
        )
    }
}

/** 优先来源选项：选中主色浅底 + 勾，焦点主色环。 */
@Composable
private fun VersionSourceChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .clip(shape)
            .background(if (selected) palette.accentSoft else Color.White.copy(alpha = 0.05f), shape)
            .border(
                1.dp,
                if (selected) palette.accent.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.08f),
                shape,
            )
            .tvFocusRing(focused, shape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) {
            DvGlyph(DvGlyph.Check, tint = palette.accentInk, sizeDp = 13)
            Spacer(Modifier.width(6.dp))
        }
        Text(
            text,
            color = if (selected) palette.accentInk else palette.subtle,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
