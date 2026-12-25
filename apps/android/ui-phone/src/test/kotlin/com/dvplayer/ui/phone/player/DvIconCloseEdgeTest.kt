package com.dvplayer.ui.phone.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 闭合边回归钉：含 z 闭合子路径的字形，线性（stroke）渲染下闭合段必须
 * 画出（2026-12-25 快进快退开放 chevron 缺三角闭合竖边的回归钉）。
 * fill 渲染隐式闭合会掩盖解析器缺 close() 的问题，stroke 渲染暴露之。
 *
 * 断言口径：闭合边列（网格 x 定列 ±1px）在边 y 窗内的墨行数应接近边长
 * （闭合画出 = 连续竖线 ≈ 12-13 行@mdpi/20dp 档）；缺闭合时该列只有
 * 两端点圆帽（≤4 行）。取样点单点法易撞邻接字形顶点弧，列连续性稳健。
 *
 * 2026-12-26 快退/快进改环形箭头 +「10」数字后，环形为开放弧、数字
 * 为实心标签（不参与描边闭合边纪律），闭合边例仅余 Episodes。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp-mdpi")
class DvIconCloseEdgeTest {

    @get:Rule
    val compose = createComposeRule()

    private var rootView: android.view.View? = null

    private fun render(icon: DvIcon) {
        compose.setContent {
            rootView = androidx.compose.ui.platform.LocalView.current
            Box(Modifier.size(64.dp)) {
                DvIcon(icon, tint = Color.White, sizeDp = 40, visualDp = 20f)
            }
        }
        compose.waitForIdle()
    }

    private fun capturePixels(): Pair<IntArray, Int> {
        val view = checkNotNull(rootView)
        val w = view.width.takeIf { it > 0 } ?: 80
        val h = view.height.takeIf { it > 0 } ?: 80
        view.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, w, h)
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bmp))
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        return pixels to w
    }

    /** 列 [cx-1,cx+1] 在行窗 [y0,y1] 内的墨行数。 */
    private fun inkRows(pixels: IntArray, stride: Int, cx: Int, y0: Int, y1: Int): Int {
        var n = 0
        for (y in y0..y1) {
            for (x in cx - 1..cx + 1) {
                if (pixels[y * stride + x] ushr 24 > 128) {
                    n++
                    break
                }
            }
        }
        return n
    }

    /**
     * @param cx 闭合边列（屏幕 px）
     * @param y0/y1 闭合边 y 窗（屏幕 px，含端帽外延）
     * @param minRows 闭合画出时的最少墨行数
     */
    private fun assertCloseEdge(icon: DvIcon, cx: Int, y0: Int, y1: Int, minRows: Int) {
        render(icon)
        val (pixels, stride) = capturePixels()
        val rows = inkRows(pixels, stride, cx, y0, y1)
        assertTrue(
            "${icon.name} 线性渲染缺闭合边（开放 chevron）: 列$cx 行窗$y0-$y1 墨行=$rows < $minRows",
            rows >= minRows,
        )
    }

    @Test
    fun `选集三角线性闭合边存在`() {
        // 左闭合竖边 网格 x=15 → 屏 23；边 y 网格 [12,18] → 屏 [20,28]
        assertCloseEdge(DvIcon.Episodes, 23, 20, 28, 6)
    }
}