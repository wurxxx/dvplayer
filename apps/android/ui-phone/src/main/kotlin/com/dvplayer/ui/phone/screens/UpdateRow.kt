package com.dvplayer.ui.phone.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToastHost
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.data.UpdateChecker
import com.dvplayer.data.notesLines
import kotlin.math.roundToInt

/** 设置页「关于」里更新检查的界面状态。 */
internal sealed interface UpdateUiState {
    /** 还没查过。 */
    data object Idle : UpdateUiState

    data object Checking : UpdateUiState

    /** 已是最新。 */
    data class Current(val version: String) : UpdateUiState

    /** 仓库里还没有手机版的 Release。 */
    data object NoRelease : UpdateUiState

    data class Failed(val message: String) : UpdateUiState

    data class Available(val release: UpdateChecker.Release) : UpdateUiState

    data class Downloading(
        val release: UpdateChecker.Release,
        val done: Long,
        val total: Long,
    ) : UpdateUiState {
        /** 0～1；总大小未知时给 0（只显示已下载的量）。 */
        val fraction: Float
            get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
    }
}

/**
 * 「检查更新」行：右侧是当前状态，点一下检查 / 下载。
 *
 * 和 [SettingRow] 同一套排版，只是整行可点、副标题写状态。
 */
@Composable
internal fun UpdateRow(
    state: UpdateUiState,
    onClick: () -> Unit,
) {
    val p = DvTheme.palette
    val clickable = state !is UpdateUiState.Checking && state !is UpdateUiState.Downloading
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (clickable) Modifier.clickableNoRipple(onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(RoundedCornerShape(DvRadius.Badge))
                .background(p.accentSoft),
            contentAlignment = Alignment.Center,
        ) {
            DvGlyph(DvGlyph.Refresh, tint = p.accentInk, sizeDp = 12)
        }
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)) {
            Text(
                "检查更新",
                style = DvType.Caption,
                fontSize = DvType.CardTitle.fontSize,
                color = p.text,
            )
            val status = statusText(state)
            Text(
                status,
                style = DvType.Micro,
                color = when (state) {
                    is UpdateUiState.Failed -> p.danger
                    is UpdateUiState.Available -> p.accentInk
                    else -> p.faint
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        when (state) {
            is UpdateUiState.Available -> Text(
                "更新",
                style = DvType.Micro,
                color = p.onAccent,
                modifier = Modifier
                    .clip(RoundedCornerShape(DvRadius.Capsule))
                    .background(p.accent)
                    .padding(horizontal = 9.dp, vertical = 4.dp),
            )

            is UpdateUiState.Downloading -> Text(
                "${(state.fraction * 100).roundToInt()}%",
                style = DvType.Caption,
                color = p.accentInk,
            )

            else -> Unit
        }
    }
}

/** 检查结果 → 设置页的界面状态。 */
internal fun UpdateChecker.Result.toUiState(): UpdateUiState = when (this) {
    is UpdateChecker.Result.UpToDate -> UpdateUiState.Current(current)
    is UpdateChecker.Result.Available -> UpdateUiState.Available(release)
    UpdateChecker.Result.NoRelease -> UpdateUiState.NoRelease
    is UpdateChecker.Result.Failed -> UpdateUiState.Failed(message)
}

private fun statusText(state: UpdateUiState): String = when (state) {
    UpdateUiState.Idle -> "点一下检查新版本"
    UpdateUiState.Checking -> "正在检查…"
    is UpdateUiState.Current -> "已是最新"
    UpdateUiState.NoRelease -> "暂无可用更新"
    is UpdateUiState.Failed -> state.message
    is UpdateUiState.Available -> "发现新版本 ${state.release.version}"
    is UpdateUiState.Downloading -> {
        // done 为 0 时 formatSize 返回空串，补一个 0 KB，别显示成「正在下载  / 48 MB」。
        val done = formatSize(state.done).ifEmpty { "0 KB" }
        val total = formatSize(state.total)
        if (total.isNotEmpty()) "正在下载 $done / $total" else "正在下载 $done"
    }
}

/**
 * 「发现新版本」对话框：版本 + 更新说明 + 下载安装。
 *
 * 和 Material 的 AlertDialog 不同，这里自己排版：顶部版本块、中间可滚动的
 * 说明卡、底部一颗实心主按钮 + 两个次要文字按钮。下载中主按钮变灰、说明
 * 下方显示进度，返回键与「稍后」在这期间都不响应（别让人以为下载停了）。
 */
@Composable
internal fun UpdateDialog(
    currentVersion: String,
    release: UpdateChecker.Release,
    downloading: UpdateUiState.Downloading?,
    onDismiss: () -> Unit,
    onOpenPage: () -> Unit,
    onDownload: () -> Unit,
) {
    val p = DvTheme.palette
    val lines = notesLines(release.notes)
    val size = formatSize(release.sizeBytes)
    val busy = downloading != null
    val shape = RoundedCornerShape(DvRadius.Card)

    Dialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 24.dp)
                    // 平板上别铺满整行；和设置页其它 sheet 的 620dp 不同，对话框窄一些更稳。
                    .widthIn(max = 420.dp)
                    .fillMaxWidth()
                    .clip(shape)
                    .background(p.surface)
                    .border(
                        1.dp,
                        if (p.isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.05f),
                        shape,
                    )
                    .padding(start = 18.dp, end = 18.dp, top = 18.dp, bottom = 8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(DvRadius.Control))
                            .background(p.accentSoft),
                        contentAlignment = Alignment.Center,
                    ) {
                        DvGlyph(DvGlyph.Refresh, tint = p.accentInk, sizeDp = 17)
                    }
                    Spacer(Modifier.width(11.dp))
                    Column(Modifier.weight(1f)) {
                        Text("发现新版本", style = DvType.Micro, color = p.faint)
                        Text(
                            "v${release.version}",
                            fontSize = 20.sp,
                            lineHeight = 24.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.3).sp,
                            color = p.text,
                        )
                    }
                }

                Spacer(Modifier.height(9.dp))
                Text(
                    buildString {
                        append("当前 $currentVersion")
                        if (size.isNotEmpty()) append(" · 安装包 $size")
                    },
                    style = DvType.Micro,
                    color = p.faint,
                )

                if (lines.isNotEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    val scroll = rememberScrollState()
                    // 说明比容器高时，底部叠一层同色渐隐，别让最后一行被硬生生切一半。
                    val canScroll by remember {
                        derivedStateOf { scroll.value < scroll.maxValue }
                    }
                    Box(
                        modifier = Modifier
                            // 竖屏最多 252dp；窗口不够高时（分屏 / 自由窗口）收缩，保证底部按钮总在屏内。
                            .weight(1f, fill = false)
                            .fillMaxWidth()
                            .heightIn(max = 252.dp)
                            .clip(RoundedCornerShape(DvRadius.Poster))
                            .background(p.surfaceAlt),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(scroll)
                                .padding(horizontal = 12.dp, vertical = 11.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            lines.forEach { line ->
                                if (line.heading) {
                                    Text(
                                        line.text,
                                        style = DvType.Micro,
                                        color = p.accentInk,
                                        modifier = Modifier.padding(top = 3.dp),
                                    )
                                } else {
                                    Row {
                                        Text(
                                            "·",
                                            style = DvType.Caption,
                                            color = p.faint,
                                            modifier = Modifier.padding(end = 7.dp),
                                        )
                                        Text(
                                            line.text,
                                            style = DvType.Caption,
                                            color = p.subtle,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        }
                        if (canScroll) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .height(22.dp)
                                    .background(
                                        Brush.verticalGradient(
                                            listOf(Color.Transparent, p.surfaceAlt),
                                        ),
                                    ),
                            )
                        }
                    }
                }

                if (downloading != null) {
                    Spacer(Modifier.height(14.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(RoundedCornerShape(DvRadius.Capsule))
                                .background(p.surfaceAlt),
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth(downloading.fraction)
                                    .fillMaxHeight()
                                    .background(p.accent),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(statusText(downloading), style = DvType.Micro, color = p.faint)
                            Text(
                                "${(downloading.fraction * 100).roundToInt()}%",
                                style = DvType.Micro,
                                color = p.accentInk,
                            )
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                        .clip(RoundedCornerShape(DvRadius.Control))
                        .background(if (busy) p.surfaceAlt else p.accent)
                        .then(if (busy) Modifier else Modifier.clickableNoRipple(onDownload)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (busy) "下载中…" else "下载并安装",
                        fontSize = DvType.CardTitle.fontSize,
                        fontWeight = FontWeight.SemiBold,
                        color = if (busy) p.faint else p.onAccent,
                    )
                }

                Row(modifier = Modifier.fillMaxWidth()) {
                    DialogTextAction(
                        label = "下载页",
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        onClick = onOpenPage,
                    )
                    DialogTextAction(
                        label = "稍后",
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        onClick = onDismiss,
                    )
                }
            }
            // 统一暗色应用内通知的宿主：UpdateDialog 是独立窗口，主窗口的根宿主
            // 会被它遮住，这里再挂一个——多宿主独立渲染、只有最上层可见。
            // 「没有可用的浏览器」「下载失败」这类提示发生在对话框打开期间，靠它才看得见。
            DvToastHost(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 24.dp),
            )
        }
    }
}

@Composable
private fun DialogTextAction(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    Box(
        modifier = modifier
            .height(44.dp)
            .then(if (enabled) Modifier.clickableNoRipple(onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = DvType.Caption,
            color = if (enabled) p.muted else p.faint.copy(alpha = 0.55f),
        )
    }
}

internal fun formatSize(bytes: Long): String = when {
    bytes <= 0 -> ""
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1048576.0)
    else -> "${bytes / 1024} KB"
}
