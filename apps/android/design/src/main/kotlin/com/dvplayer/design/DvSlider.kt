package com.dvplayer.design

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * 细轨道滑块：3dp 轨道 + 12dp 实心圆点。
 *
 * 不用 Material 的 Slider——它自带 48dp 高、粗轨道和 Material 3 的「把手」形状，
 * 放在这套设置页里像另一个 App 的控件。这里按下即定位、横向拖动跟手，
 * 拖动时每帧回调，松手再回调一次 [onRelease]（调用方据此落盘）。
 */
@Composable
fun DvSlider(
    progress: Float,
    onProgress: (Float) -> Unit,
    modifier: Modifier = Modifier,
    onRelease: () -> Unit = {},
    tint: Color? = null,
    thumbSize: Dp = 12.dp,
) {
    val p = DvTheme.palette
    val color = tint ?: p.accent
    var trackWidth by remember { mutableIntStateOf(0) }
    val value = progress.coerceIn(0f, 1f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            // 拖拽面 28dp 太小，抬到 44dp（设置页自定义色 / 投送页共用）。
            .height(44.dp)
            .padding(horizontal = thumbSize / 2)
            .onSizeChanged { trackWidth = it.width }
            .pointerInput(trackWidth) {
                val span = trackWidth.coerceAtLeast(1)
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    onProgress((down.position.x / span).coerceIn(0f, 1f))
                    drag(down.id) { change ->
                        change.consume()
                        onProgress((change.position.x / span).coerceIn(0f, 1f))
                    }
                    onRelease()
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(RoundedCornerShape(99.dp))
                .background(p.surfaceAlt),
        )
        if (value > 0f) {
            Box(
                Modifier
                    .fillMaxWidth(value)
                    .height(3.dp)
                    .clip(RoundedCornerShape(99.dp))
                    .background(color),
            )
        }
        Box(
            Modifier
                .offset {
                    IntOffset(
                        ((trackWidth - thumbSize.roundToPx()) * value).roundToInt(),
                        0,
                    )
                }
                .size(thumbSize)
                .clip(CircleShape)
                .background(p.text),
        )
    }
}
