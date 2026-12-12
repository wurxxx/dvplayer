package com.dvplayer.ui.phone.player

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.SubtitleColor
import com.dvplayer.core.SubtitlePreset
import com.dvplayer.core.SubtitleStyle
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.ui.phone.screens.CardBox
import com.dvplayer.ui.phone.screens.GroupTitle
import com.dvplayer.ui.phone.screens.SettingsChip
import com.dvplayer.ui.phone.screens.settingsClickable

/**
 * 三端同一套字幕外观控件：设置页和播放页「字幕样式」共用。
 * 直播 / 预览没有字幕时也会显示，但只在真正有字幕时看得出效果。
 *
 * [cards] = true 时（设置字幕子页面）按分组拆成多张卡、卡间 12dp、分组标题
 * 15sp medium；播放页保持单列（[cards] 默认 false）。全行挂设置页新基线。
 */
@Composable
fun SubtitleStyleEditor(
    style: SubtitleStyle,
    onStyleChange: (SubtitleStyle) -> Unit,
    modifier: Modifier = Modifier,
    onReset: (() -> Unit)? = null,
    cards: Boolean = false,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        SubtitleSection(cards, first = true, title = null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("预设", color = DvTheme.palette.text, style = DvType.Body, fontWeight = FontWeight.Medium)
                Spacer(Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SubtitlePreset.entries.forEach { preset ->
                        SettingsChip(
                            label = preset.label,
                            selected = style.preset == preset,
                            onClick = { onStyleChange(style.applying(preset)) },
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            FontRow(style, onStyleChange)
            SwitchRow("粗体", style.bold) { onStyleChange(style.copy(bold = it)) }
        }

        SubtitleSection(cards, title = "基础") {
            StyleSlider(
                "字号", style.size, SubtitleStyle.MIN_SIZE, SubtitleStyle.MAX_SIZE,
                "${(style.size * 100).toInt()}%",
            ) { onStyleChange(style.copy(size = it)) }
            StyleSlider(
                "不透明度", style.opacity, SubtitleStyle.MIN_OPACITY, SubtitleStyle.MAX_OPACITY,
                "${(style.opacity * 100).toInt()}%",
            ) { onStyleChange(style.copy(opacity = it)) }
            StyleSlider(
                "位置", style.position, 0.0, 100.0, "${style.position.toInt()}",
            ) { onStyleChange(style.copy(position = it)) }
        }

        SubtitleSection(cards, title = "描边") {
            StyleSlider(
                "描边大小", style.outlineSize, 0.0, SubtitleStyle.MAX_OUTLINE_SIZE,
                "%.1f".format(style.outlineSize),
            ) { onStyleChange(style.copy(outlineSize = it)) }
            ColorRow(
                title = "描边颜色",
                colors = SubtitleStyle.outlinePalette,
                selected = style.outlineColor,
            ) { onStyleChange(style.copy(outlineColor = it)) }
        }

        SubtitleSection(cards, title = "阴影") {
            StyleSlider(
                "阴影位置", style.shadowOffset, 0.0, SubtitleStyle.MAX_SHADOW_OFFSET,
                "%.1f".format(style.shadowOffset),
            ) { onStyleChange(style.copy(shadowOffset = it)) }
            StyleSlider(
                "阴影柔和度", style.shadowSize, 0.0, SubtitleStyle.MAX_SHADOW_SIZE,
                "%.1f".format(style.shadowSize),
            ) { onStyleChange(style.copy(shadowSize = it)) }
            ColorRow(
                title = "阴影颜色",
                colors = SubtitleStyle.shadowPalette,
                selected = style.shadowColor,
            ) { onStyleChange(style.copy(shadowColor = it)) }
        }

        SubtitleSection(cards, title = "辅字幕与兼容") {
            SwitchRow("覆盖 ASS 样式", style.assOverride) { onStyleChange(style.copy(assOverride = it)) }
            Text(
                text = "字号缩放对 mpv 内核生效；Media3 内核下内嵌 ASS 的字号以脚本自带为准。" +
                    "打开「覆盖 ASS 样式」后字体、粗体、颜色、描边和阴影也会强制套用。",
                color = DvTheme.palette.muted,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            )
            Spacer(Modifier.height(8.dp))
            StyleSlider(
                "辅字幕字号",
                style.secondaryRatio,
                SubtitleStyle.MIN_SECONDARY_RATIO,
                SubtitleStyle.MAX_SECONDARY_RATIO,
                "${(style.secondaryRatio * 100).toInt()}%",
            ) { onStyleChange(style.copy(secondaryRatio = it)) }
            StyleSlider(
                "辅字幕位置", style.secondaryPosition, 0.0, 100.0,
                "${style.secondaryPosition.toInt()}",
            ) { onStyleChange(style.copy(secondaryPosition = it)) }

            if (onReset != null) {
                Spacer(Modifier.height(8.dp))
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    Text(
                        text = "恢复默认",
                        color = DvTheme.palette.accentInk,
                        fontSize = DvType.Caption.fontSize,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .settingsClickable(onReset)
                            // 视觉链接小，可点区扩到 ≥48dp、不改布局。
                            .minimumInteractiveComponentSize()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }
}

/**
 * 分组容器：[cards] 模式包一张卡（分组标题 15sp medium + 12dp 内衬 + 卡间 12dp）；
 * 单列模式用细线分隔（播放页观感不变）。[first] 跳过开头那条线。
 */
@Composable
private fun SubtitleSection(
    cards: Boolean,
    title: String?,
    first: Boolean = false,
    content: @Composable () -> Unit,
) {
    val p = DvTheme.palette
    if (cards) {
        CardBox {
            Column(Modifier.padding(vertical = 12.dp)) {
                if (title != null) {
                    GroupTitle(title)
                    Spacer(Modifier.height(8.dp))
                }
                Column(Modifier.padding(horizontal = 12.dp)) { content() }
            }
        }
        Spacer(Modifier.height(12.dp))
    } else {
        if (!first) {
            Box(Modifier.fillMaxWidth().padding(vertical = 10.dp).height(1.dp).background(p.divider))
        }
        content()
    }
}

// 分组标题用共享的 [GroupTitle]（SettingsScreen.kt），三页统一。

@Composable
private fun FontRow(style: SubtitleStyle, onStyleChange: (SubtitleStyle) -> Unit) {
    val p = DvTheme.palette
    var open by remember { mutableStateOf(false) }
    val label = SubtitleStyle.fontOptions.firstOrNull { it.id == style.font }?.label ?: "系统默认"
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .settingsClickable { open = true },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("字体", color = p.text, style = DvType.Body, fontWeight = FontWeight.Medium)
            Spacer(Modifier.weight(1f))
            Text(label, color = p.muted, fontSize = 13.sp)
            Spacer(Modifier.width(6.dp))
            Text("›", color = p.muted, fontSize = 14.sp)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            SubtitleStyle.fontOptions.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label, fontSize = DvType.Caption.fontSize) },
                    onClick = {
                        open = false
                        onStyleChange(style.copy(font = option.id))
                    },
                )
            }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = p.text, style = DvType.Body, fontWeight = FontWeight.Medium)
        Spacer(Modifier.weight(1f))
        androidx.compose.material3.Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun StyleSlider(
    label: String,
    value: Double,
    min: Double,
    max: Double,
    valueText: String,
    onChange: (Double) -> Unit,
) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = p.text,
            style = DvType.Body,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.width(72.dp),
        )
        Slider(
            value = value.toFloat(),
            onValueChange = { onChange(it.toDouble()) },
            valueRange = min.toFloat()..max.toFloat(),
            colors = SliderDefaults.colors(
                thumbColor = p.accentInk,
                activeTrackColor = p.accent,
            ),
            modifier = Modifier.weight(1f),
        )
        Text(
            text = valueText,
            color = p.muted,
            fontSize = 13.sp,
            modifier = Modifier.width(48.dp),
        )
    }
}

@Composable
private fun ColorRow(
    title: String,
    colors: List<String>,
    selected: String,
    onPick: (String) -> Unit,
) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, color = p.text, style = DvType.Body, fontWeight = FontWeight.Medium)
        Spacer(Modifier.weight(1f))
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            colors.forEach { hex ->
                val color = SubtitleColor.parse(hex)
                val fill = color?.let { Color(it.argb) } ?: p.faint
                // 可点 Box 直接 48dp（≥48dp 触控规格），内层 20dp 为视觉色点。
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .settingsClickable { onPick(hex) },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(20.dp)
                            .clip(CircleShape)
                            .background(fill)
                            .border(
                                width = if (hex == selected) 1.5.dp else 1.dp,
                                color = if (hex == selected) p.text else Color.White.copy(alpha = 0.16f),
                                shape = CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (hex == selected) {
                            Text(
                                text = "✓",
                                color = if ((color?.luminance ?: 255.0) > 150) Color.Black else Color.White,
                                fontSize = 9.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}