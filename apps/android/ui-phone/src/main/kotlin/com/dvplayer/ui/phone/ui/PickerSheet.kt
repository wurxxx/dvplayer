package com.dvplayer.ui.phone.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple

/**
 * 通用单选底部弹层：标题（可选副标题）+ 可滚动单选列表，当前项打勾。
 *
 * 给「选择类」弹层用：详情页选音轨 / 选字幕、设置页缓存时长 / 播放缓冲等。
 * 形态照 [com.dvplayer.ui.phone.screens.LineSheet]（项目里既有的底部选择层）：
 * 把手、点蒙层收起、下拉收起、圆角与遮罩都由 Material3 提供；颜色全部取自
 * [DvTheme.palette]，深浅主题与主题色跟随，不硬编码。
 *
 * 列表可能很长（字幕 / 音轨），列表区在 [maxListHeight] 内自行滚动，sheet
 * 本体跟着内容收，不铺满屏幕。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PickerSheet(
    title: String,
    options: List<String>,
    selected: Int,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    /** 标题下的小字说明（例如当前值的含义）。 */
    subtitle: String? = null,
    /** 列表区高度上限，超出内部滚动。 */
    maxListHeight: Dp = 420.dp,
) {
    val p = DvTheme.palette
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = p.surface,
        contentColor = p.text,
        modifier = modifier,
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
            Text(title, style = DvType.SectionTitle, color = p.text)
            if (subtitle != null) {
                Spacer(Modifier.size(4.dp))
                Text(subtitle, style = DvType.Micro, color = p.faint)
            }
            Spacer(Modifier.size(12.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(
                        if (p.isDark) Color.White.copy(alpha = 0.08f)
                        else Color.Black.copy(alpha = 0.09f),
                    ),
            )
            Spacer(Modifier.size(12.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxListHeight)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                options.forEachIndexed { index, label ->
                    val isCurrent = index == selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(9.dp))
                            .clickableNoRipple { onPick(index) }
                            .padding(horizontal = 10.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            label,
                            style = DvType.Body,
                            color = if (isCurrent) p.accentInk else p.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (isCurrent) {
                            Spacer(Modifier.size(8.dp))
                            DvGlyph(DvGlyph.CheckCircle, tint = p.accentInk, sizeDp = 16)
                        }
                    }
                }
            }
        }
    }
}
