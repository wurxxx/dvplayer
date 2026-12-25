package com.dvplayer.ui.phone.cast

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvSlider
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.ui.phone.player.DvIcon
import com.dvplayer.ui.phone.player.formatTime
import kotlin.math.abs
import kotlinx.coroutines.delay

/**
 * 投屏设备选择。
 *
 * 自绘的底部卡片（和更新对话框同一套思路，不用 Material 的 AlertDialog）：
 * 搜索中显示进度，找到设备后一行一台；没有设备时给「确认同一 Wi-Fi」的提示
 * 和重新搜索。
 */
@Composable
fun CastSheet(
    state: CastUiState,
    onScan: () -> Unit,
    onPick: (DlnaRenderer) -> Unit,
    onStop: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = DvTheme.palette
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.55f))
                .clickableNoRipple(onDismiss),
        ) {
            // 最多 12 台设备加头部，横屏小窗会顶出屏幕：整张卡片限高，
            // 设备列表占剩下的空间并自己滚动，头部（含「关闭」）始终可见。
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .widthIn(max = 620.dp)
                    .fillMaxWidth()
                    .heightIn(max = maxHeight * 0.92f)
                    .clip(RoundedCornerShape(topStart = DvRadius.Panel, topEnd = DvRadius.Panel))
                    .background(p.surface)
                    .clickableNoRipple { }
                    .navigationBarsPadding()
                    .padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("投屏", style = DvType.CardTitle, color = p.text, modifier = Modifier.weight(1f))
                    Text(
                        "关闭",
                        style = DvType.Caption,
                        color = p.muted,
                        modifier = Modifier
                            .clip(RoundedCornerShape(DvRadius.Control))
                            .clickableNoRipple(onDismiss)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "手机和电视要连同一个 Wi-Fi；投屏期间手机端画面会暂停。",
                    style = DvType.Micro,
                    color = p.faint,
                )
                Spacer(Modifier.height(12.dp))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                ) {
                    when (state) {
                        is CastUiState.Scanning -> {
                            if (state.busy) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        color = p.accentInk,
                                        strokeWidth = 2.dp,
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Text("正在搜索局域网设备…", style = DvType.Caption, color = p.muted)
                                }
                                Spacer(Modifier.height(10.dp))
                            }
                            if (state.devices.isNotEmpty()) {
                                state.devices.forEach { device ->
                                    DeviceRow(device) { onPick(device) }
                                }
                            } else if (!state.busy) {
                                Text("没有找到设备", style = DvType.Caption, color = p.text)
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    "确认电视已打开、支持 DLNA / 投屏，且和手机在同一 Wi-Fi。",
                                    style = DvType.Micro,
                                    color = p.faint,
                                )
                                Spacer(Modifier.height(10.dp))
                                Pill("重新搜索", onScan)
                            }
                        }
                        is CastUiState.Connecting -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    color = p.accentInk,
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    "正在连接 ${state.device.name}…",
                                    style = DvType.Caption,
                                    color = p.muted,
                                )
                            }
                        }
                        is CastUiState.Casting -> {
                            Text("正在投屏到 ${state.device.name}", style = DvType.Caption, color = p.text)
                            Spacer(Modifier.height(10.dp))
                            Pill("停止投屏", onStop, danger = true)
                        }
                        is CastUiState.Failed -> {
                            Text(state.message, style = DvType.Caption, color = p.danger)
                            Spacer(Modifier.height(10.dp))
                            Pill("重新搜索", onScan)
                        }
                        CastUiState.Idle -> {
                            Text("还没有开始搜索", style = DvType.Caption, color = p.muted)
                            Spacer(Modifier.height(10.dp))
                            Pill("搜索设备", onScan)
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
        }
    }
}

@Composable
private fun DeviceRow(device: DlnaRenderer, onClick: () -> Unit) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(DvRadius.Poster))
            .clickableNoRipple(onClick)
            .padding(vertical = 9.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(p.accentSoft),
            contentAlignment = Alignment.Center,
        ) {
            // 投屏界面保持现状光学 ink（report.md §5 第 3 条）：视觉高度按
            // 旧字形墨迹占比 × 盒换算，不随播放页簇档位走。
            DvIcon(DvIcon.Cast, tint = p.accentInk, sizeDp = 18, visualDp = 10.7f)
        }
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text(
                device.name,
                style = DvType.Caption,
                color = p.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text("DLNA 渲染器", style = DvType.Micro, color = p.faint)
        }
        // 旧 Next 真 ink = 0.555u（竖线 0.26→0.74 加圆帽 0.2225→0.7775），
        // ×16 盒 ≈ 8.88dp；与同批其余调用点的含端帽口径一致。
        DvIcon(DvIcon.Next, tint = p.faint, sizeDp = 16, visualDp = 8.9f)
    }
}

@Composable
private fun Pill(text: String, onClick: () -> Unit, danger: Boolean = false) {
    val p = DvTheme.palette
    val bg = if (danger) p.danger.copy(alpha = 0.14f) else p.accent
    val fg = if (danger) p.danger else p.onAccent
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(DvRadius.Control))
            .background(bg)
            .clickableNoRipple(onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
    ) {
        Text(text, style = DvType.Caption, color = fg, fontWeight = FontWeight.Medium)
    }
}

/**
 * 投屏中：电视在放，手机只做遥控器。
 *
 * 整页是一张「遥控卡」：设备与在播内容在上，进度条与播放键在下，停止单独一条
 * 宽按钮。不显示本地画面——本地会话已经暂停，硬把最后一帧留在屏幕上容易让人
 * 以为还在手机里播。进度和状态来自电视的 `GetPositionInfo` / `GetTransportInfo`。
 */
@Composable
fun CastingScreen(
    title: String,
    deviceName: String,
    paused: Boolean,
    positionMs: Long,
    durationMs: Long,
    onToggle: () -> Unit,
    onSeek: (Long) -> Unit,
    onStop: () -> Unit,
) {
    val p = DvTheme.palette
    BackHandler { onStop() }

    // 拖动只改预览；松手才把目标位置发给电视。松手后目标值先留在屏上，
    // 等电视的 positionMs 追上来（或 1.2 秒超时，seek 失败时别卡住）再交还，
    // 否则 Seek 往返期间进度条会回跳到上一次轮询的位置。
    var scrubMs by remember { mutableStateOf<Long?>(null) }
    var seekPreviewMs by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(positionMs, seekPreviewMs) {
        val target = seekPreviewMs ?: return@LaunchedEffect
        if (abs(positionMs - target) < 1_500) {
            seekPreviewMs = null
        } else {
            delay(1_200)
            seekPreviewMs = null
        }
    }
    val shownMs = scrubMs ?: seekPreviewMs ?: positionMs
    val progress = if (durationMs > 0) shownMs.toFloat() / durationMs else 0f
    // 两张卡（竖排大卡 / 横排紧凑卡）共用同一套拖动回调。
    val onScrub: (Float) -> Unit = { ratio ->
        if (durationMs > 0) {
            scrubMs = (ratio * durationMs).toLong().coerceIn(0, durationMs)
        }
    }
    val onScrubEnd: () -> Unit = {
        scrubMs?.let {
            seekPreviewMs = it
            onSeek(it)
        }
        scrubMs = null
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CastBackground)
            .drawBehind {
                // 顶部一层很淡的强调色光晕：整页不至于死黑，也不抢内容。
                drawRect(
                    Brush.radialGradient(
                        colors = listOf(p.accent.copy(alpha = 0.18f), Color.Transparent),
                        center = Offset(size.width / 2f, size.height * 0.16f),
                        radius = size.width * 0.85f,
                    ),
                )
            },
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, end = 8.dp, top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickableNoRipple(onStop),
                    contentAlignment = Alignment.Center,
                ) {
                    DvIcon(DvIcon.Close, tint = p.text, sizeDp = 20, visualDp = 9.5f)
                }
                Spacer(Modifier.weight(1f))
                Text("正在投屏", style = DvType.Micro, color = p.faint)
                Spacer(Modifier.weight(1f))
                Spacer(Modifier.size(40.dp))
            }

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                // 横屏 / 小窗高度不够时换成横排的紧凑卡，竖屏用整张遥控卡；
                // 两种情况高度都不够时整块可滚动。
                val compact = maxHeight < 470.dp
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .widthIn(max = if (compact) 760.dp else 520.dp)
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                ) {
                    if (compact) {
                        CompactRemoteCard(
                            title = title,
                            deviceName = deviceName,
                            paused = paused,
                            shownMs = shownMs,
                            durationMs = durationMs,
                            progress = progress,
                            onScrub = onScrub,
                            onSeekCommit = onScrubEnd,
                            onToggle = onToggle,
                            onSeek = onSeek,
                            onStop = onStop,
                        )
                    } else {
                        RemoteCard(
                            title = title,
                            deviceName = deviceName,
                            paused = paused,
                            shownMs = shownMs,
                            durationMs = durationMs,
                            progress = progress,
                            onScrub = onScrub,
                            onSeekCommit = onScrubEnd,
                            onToggle = onToggle,
                            onSeek = onSeek,
                            onStop = onStop,
                        )
                    }
                }
            }

            Text(
                "电视负责播放，手机只做遥控",
                style = DvType.Micro,
                color = p.faint,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(bottom = 18.dp),
            )
        }
    }
}

@Composable
private fun RemoteCard(
    title: String,
    deviceName: String,
    paused: Boolean,
    shownMs: Long,
    durationMs: Long,
    progress: Float,
    onScrub: (Float) -> Unit,
    onSeekCommit: () -> Unit,
    onToggle: () -> Unit,
    onSeek: (Long) -> Unit,
    onStop: () -> Unit,
) {
    val p = DvTheme.palette
    val shape = RoundedCornerShape(DvRadius.Panel)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(p.surface)
            .border(1.dp, p.divider, shape)
            .padding(horizontal = 20.dp, vertical = 20.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(DvRadius.Control))
                    .background(p.accentSoft),
                contentAlignment = Alignment.Center,
            ) {
                DvIcon(DvIcon.Cast, tint = p.accentInk, sizeDp = 26, visualDp = 15.4f)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    deviceName,
                    fontSize = 18.sp,
                    lineHeight = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = p.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                Text("DLNA · 同一 Wi-Fi", style = DvType.Micro, color = p.faint)
            }
            Spacer(Modifier.width(12.dp))
            StatusPill(paused)
        }

        Spacer(Modifier.height(18.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(p.divider),
        )
        Spacer(Modifier.height(16.dp))

        Text("投屏内容", style = DvType.Micro, color = p.faint)
        Spacer(Modifier.height(5.dp))
        Text(
            displayTitle(title),
            style = DvType.Body,
            fontWeight = FontWeight.Medium,
            color = p.text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        Spacer(Modifier.height(14.dp))
        DvSlider(
            progress = progress,
            onProgress = onScrub,
            onRelease = onSeekCommit,
            thumbSize = 14.dp,
        )
        Row(Modifier.fillMaxWidth()) {
            Text(formatTime(shownMs), style = DvType.Micro, color = p.faint)
            Spacer(Modifier.weight(1f))
            Text(
                if (durationMs > 0) formatTime(durationMs) else "--:--",
                style = DvType.Micro,
                color = p.faint,
            )
        }

        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            StepButton(DvIcon.Rewind) {
                onSeek((shownMs - 10_000).coerceAtLeast(0))
            }
            Spacer(Modifier.width(22.dp))
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(p.accent)
                    .clickableNoRipple(onToggle),
                contentAlignment = Alignment.Center,
            ) {
                DvIcon(
                    if (paused) DvIcon.Play else DvIcon.Pause,
                    tint = p.onAccent,
                    sizeDp = 28,
                    visualDp = 15.7f,
                )
            }
            Spacer(Modifier.width(22.dp))
            StepButton(DvIcon.Forward) {
                val max = if (durationMs > 0) durationMs else Long.MAX_VALUE
                onSeek((shownMs + 10_000).coerceAtMost(max))
            }
        }

        Spacer(Modifier.height(16.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
                .clip(RoundedCornerShape(DvRadius.Card))
                .background(p.surfaceAlt)
                .border(1.dp, p.divider, RoundedCornerShape(DvRadius.Card))
                .clickableNoRipple(onStop),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            DvIcon(DvIcon.Stop, tint = p.muted, sizeDp = 15, visualDp = 6f)
            Spacer(Modifier.width(7.dp))
            Text("停止投屏", style = DvType.Caption, color = p.text, fontWeight = FontWeight.Medium)
        }
    }
}

/**
 * 横屏 / 小窗的横排版：设备、进度、按键各一行，整张卡压到 180dp 左右，
 * 竖屏那张大卡在这点高度里放不下。
 */
@Composable
private fun CompactRemoteCard(
    title: String,
    deviceName: String,
    paused: Boolean,
    shownMs: Long,
    durationMs: Long,
    progress: Float,
    onScrub: (Float) -> Unit,
    onSeekCommit: () -> Unit,
    onToggle: () -> Unit,
    onSeek: (Long) -> Unit,
    onStop: () -> Unit,
) {
    val p = DvTheme.palette
    val shape = RoundedCornerShape(DvRadius.Panel)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(p.surface)
            .border(1.dp, p.divider, shape)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(DvRadius.Control))
                    .background(p.accentSoft),
                contentAlignment = Alignment.Center,
            ) {
                DvIcon(DvIcon.Cast, tint = p.accentInk, sizeDp = 21, visualDp = 12.4f)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    deviceName,
                    fontSize = DvType.SectionTitle.fontSize,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = p.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    displayTitle(title),
                    style = DvType.Micro,
                    color = p.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(10.dp))
            StatusPill(paused)
        }

        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(formatTime(shownMs), style = DvType.Micro, color = p.faint)
            DvSlider(
                progress = progress,
                onProgress = onScrub,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 12.dp),
                onRelease = onSeekCommit,
                thumbSize = 12.dp,
            )
            Text(
                if (durationMs > 0) formatTime(durationMs) else "--:--",
                style = DvType.Micro,
                color = p.faint,
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            StepButton(DvIcon.Rewind) {
                onSeek((shownMs - 10_000).coerceAtLeast(0))
            }
            Spacer(Modifier.width(12.dp))
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(p.accent)
                    .clickableNoRipple(onToggle),
                contentAlignment = Alignment.Center,
            ) {
                DvIcon(
                    if (paused) DvIcon.Play else DvIcon.Pause,
                    tint = p.onAccent,
                    sizeDp = 24,
                    visualDp = 13.4f,
                )
            }
            Spacer(Modifier.width(12.dp))
            StepButton(DvIcon.Forward) {
                val max = if (durationMs > 0) durationMs else Long.MAX_VALUE
                onSeek((shownMs + 10_000).coerceAtMost(max))
            }
            Spacer(Modifier.weight(1f))
            Row(
                modifier = Modifier
                    .height(40.dp)
                    .clip(RoundedCornerShape(DvRadius.Capsule))
                    .background(p.surfaceAlt)
                    .border(1.dp, p.divider, RoundedCornerShape(DvRadius.Capsule))
                    .clickableNoRipple(onStop)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DvIcon(DvIcon.Stop, tint = p.muted, sizeDp = 13, visualDp = 5.2f)
                Spacer(Modifier.width(6.dp))
                Text(
                    "停止投屏",
                    style = DvType.Caption,
                    color = p.text,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

/** 播放中 / 已暂停：一个 6dp 的小圆点 + 文字；播放时圆点缓慢呼吸。 */
@Composable
private fun StatusPill(paused: Boolean) {
    val p = DvTheme.palette
    val tone = if (paused) p.muted else p.success
    val dotAlpha = if (paused) {
        1f
    } else {
        val transition = rememberInfiniteTransition(label = "cast-pulse")
        val alpha by transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1100), RepeatMode.Reverse),
            label = "cast-dot",
        )
        alpha
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(DvRadius.Capsule))
            .background(tone.copy(alpha = 0.14f))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(tone.copy(alpha = dotAlpha)),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            if (paused) "已暂停" else "正在播放",
            style = DvType.Micro,
            color = tone,
        )
    }
}

/** 进度条两侧的 ±10 秒：没有实心底，靠在卡片上的一圈淡描边。 */
@Composable
private fun StepButton(icon: DvIcon, onClick: () -> Unit) {
    val p = DvTheme.palette
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(p.surfaceAlt)
            .border(1.dp, p.divider, CircleShape)
            .clickableNoRipple(onClick),
        contentAlignment = Alignment.Center,
    ) {
        // 9.6f 按线性口径推导：visualDp 语义是视觉高度（线性含描边外沿，
        // (inkH+2)×s）。环形箭头字形 inkH=18 → s=9.6/20=0.48、线宽
        // 2s≈0.96dp、几何体 18×0.48≈8.6dp，外沿档 9.6dp 不变。
        DvIcon(icon, tint = p.subtle, sizeDp = 20, visualDp = 9.6f)
    }
}

/** 投屏页固定的深底：和播放页一致，不跟随浅色主题。 */
private val CastBackground = Color(0xFF06070C)

/**
 * 源给的标题常带文件名（`剧名 - S01E22.mp4`），卡片上只留片名。
 * 只去掉尾巴上是媒体扩展名的那一段，标题里本来就有的点不动。
 */
private fun displayTitle(raw: String): String {
    val title = raw.trim()
    val dot = title.lastIndexOf('.')
    if (dot <= 0 || dot == title.lastIndex) return title
    val ext = title.substring(dot + 1).lowercase()
    return if (ext in MediaExtensions) title.substring(0, dot).trim() else title
}

private val MediaExtensions = setOf(
    "mp4", "m4v", "mkv", "ts", "m2ts", "mov", "avi", "webm",
    "flv", "wmv", "mpg", "mpeg", "iso", "rmvb", "rm",
)
