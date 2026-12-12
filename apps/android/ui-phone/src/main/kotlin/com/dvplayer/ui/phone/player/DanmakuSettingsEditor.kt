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
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.DanmakuFont
import com.dvplayer.core.DanmakuSettings
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.ui.phone.screens.SettingsChip
import com.dvplayer.ui.phone.screens.settingsClickable

/**
 * 弹幕「显示设置」：设置页与播放页面板共用同一份控件。
 *
 * 每一项都能加减、能单独重置（值回到默认时重置按钮隐藏）；改完立即写设置，
 * 播放中由会话重新排版，不联网。
 */
@Composable
fun DanmakuSettingsEditor(
    settings: DanmakuSettings,
    onChange: (DanmakuSettings) -> Unit,
    modifier: Modifier = Modifier,
    onResetAll: (() -> Unit)? = null,
) {
    val p = DvTheme.palette
    Column(modifier = modifier.fillMaxWidth()) {
        StepperRow(
            "延迟",
            settings.delaySeconds,
            DanmakuSettings.MIN_DELAY,
            DanmakuSettings.MAX_DELAY,
            DanmakuSettings.STEP_DELAY,
            "${settings.delaySeconds} 秒",
            default = 0,
        ) { onChange(settings.copy(delaySeconds = it)) }
        StepperRow(
            "字号",
            settings.fontPercent,
            DanmakuSettings.MIN_FONT,
            DanmakuSettings.MAX_FONT,
            DanmakuSettings.STEP_FONT,
            "${settings.fontPercent}%",
            default = 100,
        ) { onChange(settings.copy(fontPercent = it)) }
        StepperRow(
            "描边",
            settings.strokeWidth,
            DanmakuSettings.MIN_STROKE,
            DanmakuSettings.MAX_STROKE,
            DanmakuSettings.STEP_STROKE,
            if (settings.strokeWidth == 0) "无" else "${settings.strokeWidth}",
            default = 2,
        ) { onChange(settings.copy(strokeWidth = it)) }
        StepperRow(
            "行距",
            settings.lineSpacingPercent,
            DanmakuSettings.MIN_LINE_SPACING,
            DanmakuSettings.MAX_LINE_SPACING,
            DanmakuSettings.STEP_LINE_SPACING,
            "${settings.lineSpacingPercent}%",
            default = 100,
        ) { onChange(settings.copy(lineSpacingPercent = it)) }
        StepperRow(
            "速度",
            settings.speedPercent,
            DanmakuSettings.MIN_SPEED,
            DanmakuSettings.MAX_SPEED,
            DanmakuSettings.STEP_SPEED,
            "${settings.speedPercent}%",
            default = 100,
        ) { onChange(settings.copy(speedPercent = it)) }
        StepperRow(
            "不透明度",
            settings.opacityPercent,
            DanmakuSettings.MIN_OPACITY,
            DanmakuSettings.MAX_OPACITY,
            DanmakuSettings.STEP_OPACITY,
            "${settings.opacityPercent}%",
            default = 100,
        ) { onChange(settings.copy(opacityPercent = it)) }
        StepperRow(
            "显示区域",
            settings.areaPercent,
            DanmakuSettings.MIN_AREA,
            DanmakuSettings.MAX_AREA,
            DanmakuSettings.STEP_AREA,
            if (settings.areaPercent == 100) "全屏" else "${settings.areaPercent}%",
            default = 50,
        ) { onChange(settings.copy(areaPercent = it)) }
        StepperRow(
            "行数",
            settings.lanes,
            0,
            DanmakuSettings.MAX_LANES,
            DanmakuSettings.STEP_LANES,
            if (settings.lanes == 0) "自动" else "${settings.lanes} 行",
            default = 0,
        ) { onChange(settings.copy(lanes = it)) }

        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "字体",
                color = p.text,
                fontSize = DvType.Caption.fontSize,
                modifier = Modifier.width(56.dp),
            )
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                DanmakuFont.entries.forEach { font ->
                    SettingsChip(
                        label = font.label,
                        selected = settings.font == font,
                        onClick = { onChange(settings.copy(font = font)) },
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "类型",
                color = p.text,
                fontSize = DvType.Caption.fontSize,
                modifier = Modifier.width(56.dp),
            )
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TypeChip("浮动", settings.showFloating) {
                    onChange(settings.copy(showFloating = it))
                }
                TypeChip("顶部", settings.showTop) {
                    onChange(settings.copy(showTop = it))
                }
                TypeChip("底部", settings.showBottom) {
                    onChange(settings.copy(showBottom = it))
                }
            }
        }

        if (onResetAll != null) {
            Spacer(Modifier.height(6.dp))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                Text(
                    text = "恢复显示默认",
                    color = p.accentInk,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .settingsClickable(onResetAll)
                        // 视觉链接小，可点区扩到 ≥48dp、不改布局。
                        .minimumInteractiveComponentSize()
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                )
            }
        }
    }
}

@Composable
private fun TypeChip(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    SettingsChip(label = label, selected = on, onClick = { onChange(!on) })
}

/** 一行「名称 − 值 +」；值不为默认时右侧出现重置按钮。 */
@Composable
private fun StepperRow(
    label: String,
    value: Int,
    min: Int,
    max: Int,
    step: Int,
    valueText: String,
    default: Int,
    onChange: (Int) -> Unit,
) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            color = p.text,
            style = DvType.Body,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.width(72.dp),
        )
        Spacer(Modifier.weight(1f))
        StepButton("−", enabled = value > min) { onChange((value - step).coerceAtLeast(min)) }
        Text(
            text = valueText,
            color = p.muted,
            fontSize = 14.sp,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            modifier = Modifier.width(64.dp),
        )
        StepButton("+", enabled = value < max) { onChange((value + step).coerceAtMost(max)) }
        // 重置 ↺ 只在出现时占宽：避免 −/值/+ 组被预留槽顶得离卡内容右缘一截、
        // 和贴右缘的 chips/其他 trailing 控件观感分叉（只动对齐，不动尺寸/触控/语义）。
        if (value != default) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = "↺",
                    color = p.muted,
                    fontSize = 14.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .settingsClickable { onChange(default) }
                        .minimumInteractiveComponentSize()
                        .padding(6.dp),
                )
            }
        }
    }
}

@Composable
private fun StepButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    val p = DvTheme.palette
    // 外层 44dp 为触控目标（≥44dp 规格），内层 28dp 为视觉圆底。
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(10.dp))
            .then(if (enabled) Modifier.settingsClickable(onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(if (enabled) p.surfaceAlt else Color.Transparent)
                .border(1.dp, if (enabled) p.divider else Color.Transparent, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = if (enabled) p.text else p.faint,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}
