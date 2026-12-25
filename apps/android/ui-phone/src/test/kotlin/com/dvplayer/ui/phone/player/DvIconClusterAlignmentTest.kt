package com.dvplayer.ui.phone.player

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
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
 * 同簇图标垂直对齐回归：DvIcon 把 ink bbox 居中于绘制盒时，簇内各字形的
 * ink 垂直中心必须共线（2026-12-25 同簇错排的回归钉）。
 *
 * 量测口径：与真机同参数（sizeDp / visualDp）渲染，扫描各字形绘制盒内
 * alpha 墨迹 bbox，取垂直中心；同簇中心差 ≤ 1px。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp-mdpi")
class DvIconClusterAlignmentTest {

    @get:Rule
    val compose = createComposeRule()

    private data class IconSpec(val icon: DvIcon, val box: Int, val visual: Float)

    private var rootView: android.view.View? = null

    private fun renderClusters(
        main: List<IconSpec>,
        top: List<IconSpec>,
        side: List<IconSpec>,
    ) {
        compose.setContent {
            rootView = androidx.compose.ui.platform.LocalView.current
            Column {
                listOf(main, top, side).forEach { row ->
                    Row {
                        row.forEachIndexed { i, spec ->
                            if (i > 0) Spacer(Modifier.width(8.dp))
                            DvIcon(
                                spec.icon,
                                tint = Color.White,
                                sizeDp = spec.box,
                                visualDp = spec.visual,
                            )
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    /**
     * Robolectric 下 captureToImage 的 WindowCapture.forceRedraw 等不到窗口
     * 重绘回调（超时），改走 View.draw 软件渲染路径量像素。
     */
    private fun capturePixels(): Pair<IntArray, Int> {
        val view = checkNotNull(rootView)
        val w = view.width.takeIf { it > 0 } ?: 200
        val h = view.height.takeIf { it > 0 } ?: 200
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

    /** 绘制盒 [x0,x0+w)×[y0,y0+h) 内墨迹（alpha>128）bbox 与垂直中心。 */
    private fun inkBox(
        pixels: IntArray,
        stride: Int,
        x0: Int,
        y0: Int,
        w: Int,
        h: Int,
    ): FloatArray? {
        var minX = Int.MAX_VALUE; var minY = Int.MAX_VALUE
        var maxX = -1; var maxY = -1
        for (y in y0 until y0 + h) {
            for (x in x0 until x0 + w) {
                if (pixels[y * stride + x] ushr 24 > 128) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < 0) return null
        return floatArrayOf(minX.toFloat(), minY.toFloat(), maxX.toFloat(), maxY.toFloat())
    }

    /** 渲染三簇并返回每簇各图形的垂直中心（px）。 */
    private fun measureClusters(): List<List<Float>> {
        val main = listOf(
            IconSpec(DvIcon.Rewind, 40, 20f),
            IconSpec(DvIcon.Play, 40, 20f),
            IconSpec(DvIcon.Pause, 40, 20f),
            IconSpec(DvIcon.Forward, 40, 20f),
        )
        val top = listOf(
            IconSpec(DvIcon.Close, 36, 16.5f),
            IconSpec(DvIcon.Pip, 36, 16.5f),
            IconSpec(DvIcon.Gear, 36, 16.5f),
        )
        val side = listOf(
            IconSpec(DvIcon.Lock, 32, 19f),
            IconSpec(DvIcon.Unlock, 32, 19f),
            IconSpec(DvIcon.RotateToLandscape, 32, 19f),
        )
        renderClusters(main, top, side)
        val (pixels, stride) = capturePixels()

        fun centers(row: List<IconSpec>, y0: Int): List<Float> {
            var x = 0
            return row.map { spec ->
                val box = inkBox(pixels, stride, x, y0, spec.box, spec.box)
                x += spec.box + 8
                checkNotNull(box) { "no ink for ${spec.icon}" }
                (box[1] + box[3]) / 2f
            }
        }
        // Row 高度 = 该行最大盒：40 / 36 / 32，Column 紧排。
        return listOf(
            centers(main, 0),
            centers(top, 40),
            centers(side, 76),
        )
    }

    private fun assertAligned(name: String, centers: List<Float>) {
        val spread = centers.max() - centers.min()
        assertTrue(
            "$name 同簇垂直中心不齐: $centers (spread=${spread}px)",
            spread <= 1f,
        )
    }

    @Test
    fun `底栏主控件同排对齐`() {
        assertAligned("主控件", measureClusters()[0])
    }

    @Test
    fun `顶栏同排对齐`() {
        assertAligned("顶栏", measureClusters()[1])
    }

    @Test
    fun `侧钮同排对齐`() {
        assertAligned("侧钮", measureClusters()[2])
    }
}