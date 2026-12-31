package com.dvplayer.design

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 骨架屏方块：呼吸明暗，不用横扫的高光（低端机上一整排渐变位移会掉帧）。
 *
 * 只画底色，尺寸和圆角由调用方给，这样海报、hero、文字条都是同一个呼吸节奏。
 */
@Composable
fun DvSkeleton(
    modifier: Modifier = Modifier,
    corner: Dp = 12.dp,
    /**
     * 所在底色恒暗（如详情页海报场，浅色主题下页面也保持暗底白字）：
     * 强制用白骨架，不跟主题翻成黑块。默认跟随主题。
     */
    forceDark: Boolean = false,
    /**
     * 明暗强度倍数：整页底色很暗时（详情页加载态）用 > 1 提亮骨架，
     * 避免 7% 白在近黑底上几乎看不见。默认 1 保持全 app 口径。
     */
    emphasis: Float = 1f,
) {
    val p = DvTheme.palette
    val transition = rememberInfiniteTransition(label = "skeleton")
    val pulse by transition.animateFloat(
        initialValue = 0.55f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse",
    )
    val onDark = forceDark || p.isDark
    val base = if (onDark) Color.White else Color.Black
    val alpha = (if (onDark) 0.07f else 0.055f) * pulse * emphasis
    Box(
        modifier
            .clip(RoundedCornerShape(corner))
            .background(base.copy(alpha = alpha)),
    )
}
