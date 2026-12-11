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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
 * 统一「添加」底部弹层：按「网盘与 NAS / 媒体服务器 / 直播」分组的图标网格。
 *
 * 点类型即进入对应表单；这里不承载字段。注册表在
 * `data/SourceKindCatalog.kt`，桌面端保持同一份 id、顺序、分组与文案
 * （Android 暂缺 SMB / NFS / WebDAV）。
 *
 * item 225：原来是居中 Dialog（选中后卡片翻面再开表单）。这是选择类弹层，
 * 网格又高（三组九类，小屏上接近满屏且原来没有滚动），后续表单 [AddSourceSheet]
 * 本身就是底部抽屉，故统一底部化：点蒙层 / 下拉收起，网格超高时内部滚动
 * （和 [PickerSheet]、[LineSheet] 同一套约定：把手、palette 取色、本体随内容收）。
 * 翻面动画是居中卡片的过渡装饰，底部化后由「类型层收起 → 表单层升起」接续。
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun AddSourceKindDialog(
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
    /** 入口允许的分组；默认全表。服务器页传 storage + media，不显示「直播」。 */
    allowedGroups: Set<SourceKindGroup> = SourceKindGroup.entries.toSet(),
) {
    val p = DvTheme.palette
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = p.surface,
        contentColor = p.text,
        dragHandle = {
            Box(
                Modifier
                    .padding(top = 10.dp, bottom = 4.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(p.divider),
            )
        },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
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

            Spacer(Modifier.height(12.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(
                        if (p.isDark) Color.White.copy(alpha = 0.08f)
                        else Color.Black.copy(alpha = 0.09f),
                    ),
            )
            Spacer(Modifier.height(12.dp))

            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val gap = 8.dp
                val tileWidth = (maxWidth - gap * 2) / 3f
                // BoxWithConstraints 是 Box 语义，多个组会叠在同一位置；
                // 必须套一层 Column，组之间才会按顺序往下排。
                // 九类全高约 600dp，短屏放不下：网格区限高内部滚动，别被裁掉。
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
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
                                    onClick = { onPick(entry.id) },
                                )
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
