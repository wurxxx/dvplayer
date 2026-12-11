package com.dvplayer.ui.phone.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.delay
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.ui.phone.data.SourceKindCatalog
import com.dvplayer.ui.phone.data.SourceKindEntry
import com.dvplayer.design.SourceIcon
import com.dvplayer.ui.phone.data.SourceKindGroup

/// 直播页固定琥珀；和 IPTV 表单同一套。
private val LiveAccent = Color(0xFFFFB020)

/**
 * 统一「添加」弹框：按「网盘与 NAS / 媒体服务器 / 直播」分组的图标网格。
 *
 * 点类型即进入对应表单；这里不承载字段。注册表在
 * `data/SourceKindCatalog.kt`，三端保持同一份 id、顺序、分组与文案。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AddSourceKindDialog(
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
    /** 入口允许的分组；默认全表。服务器页传 storage + media，不显示「直播」。 */
    allowedGroups: Set<SourceKindGroup> = SourceKindGroup.entries.toSet(),
) {
    val p = DvTheme.palette
    val shape = RoundedCornerShape(20.dp)
    // 选中类型后卡片先翻走，再交给表单弹出，读起来就是同一个弹框翻到背面。
    var picked by remember { mutableStateOf<String?>(null) }
    val flip by animateFloatAsState(
        targetValue = if (picked != null) -90f else 0f,
        animationSpec = tween(durationMillis = 180),
        label = "kind-flip",
    )
    LaunchedEffect(picked) {
        picked?.let { delay(180); onPick(it) }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 520.dp)
                    .fillMaxWidth()
                    .graphicsLayer {
                        rotationY = flip
                        cameraDistance = 16 * density
                    }
                    .clip(shape)
                    .background(p.surface)
                    .border(1.dp, p.divider, shape)
                    .padding(20.dp),
            ) {
                Row(verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Text("添加", style = DvType.SectionTitle, color = p.text)
                        Text(
                            "选择要添加的类型",
                            style = DvType.Micro,
                            color = p.faint,
                            modifier = Modifier.padding(top = 3.dp),
                        )
                    }
                    Text(
                        "取消",
                        style = DvType.Micro,
                        color = p.muted,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickableNoRipple(onDismiss)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                }

                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val gap = 8.dp
                    val tileWidth = (maxWidth - gap * 2) / 3f
                    // BoxWithConstraints 是 Box 语义，多个组会叠在同一位置；
                    // 必须套一层 Column，组之间才会按顺序往下排。
                    Column {
                        SourceKindCatalog.groupsFor(allowedGroups).forEach { (group, entries) ->
                            Text(
                                group.title,
                                style = DvType.Micro,
                                color = p.faint,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(top = 18.dp, start = 2.dp, bottom = 8.dp),
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(gap),
                                verticalArrangement = Arrangement.spacedBy(gap),
                                maxItemsInEachRow = 3,
                            ) {
                                entries.forEach { entry ->
                                    KindTile(
                                        entry = entry,
                                        width = tileWidth,
                                        onClick = { if (picked == null) picked = entry.id },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun KindTile(entry: SourceKindEntry, width: Dp, onClick: () -> Unit) {
    val p = DvTheme.palette
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = Modifier
            .width(width)
            .height(88.dp)
            .clip(shape)
            .background(p.surfaceAlt.copy(alpha = if (p.isDark) 0.72f else 0.55f))
            .border(1.dp, p.divider, shape)
            .clickableNoRipple(onClick)
            .padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (entry.id == "iptv") {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(LiveAccent.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                DvGlyph(DvGlyph.Live, tint = LiveAccent, sizeDp = 22)
            }
        } else {
            SourceIcon(entry.id, 34.dp)
        }
        Spacer(Modifier.height(8.dp))
        Text(
            entry.label,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = p.text,
            maxLines = 1,
        )
    }
}
