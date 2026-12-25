package com.dvplayer.ui.phone.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawStyle
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 播放页图标：Lucide 图标家族（ISC 许可，署名见 THIRD-PARTY-NOTICES.txt）。
 *
 * 不引 `material-icons-extended`：播放页要的图标大半不在 core 图标集里，而
 * extended 在 Compose 1.8 之后停更。字形取 Lucide 24 网格 path（已逐字审计
 * 官方源），运行时轻量解析 M/L/H/V/C/S/A/Z 绘到 Canvas，不多带几百 KB。
 *
 * 尺寸纪律（docs/UI-DESIGN.md §6.6）：视觉高度按簇统一（顶栏 / 工具行 /
 * 主控件 / 侧钮四档），线性字形线宽 = 2/24 网格比例（随图标缩放，同簇相对
 * 粗细恒定）；主传输（播放 / 暂停）实心、快退 / 快进环形箭头 + 实心
 * 「10」数字标签（2026-12-26 改裁：弃双箭头；数字为标签元素，属不混排
 * 例外，seek 步长 ±10 秒）、其余全线性，字形形状元素内部不混排。
 */
enum class DvIcon {
    Close, Play, Pause, Rewind, Forward, Next, Lock, Unlock, Pip,
    Subtitle, Audio, Gear, Check,
    RotateToLandscape, RotateToPortrait, Episodes, Cast, Stop,
    // Volume / Fullscreen / More / Speed 已随换套退役：全仓库无引用（2026-12 核）。
}

/**
 * 字形几何：24 网格 ink bbox（墨迹范围，含描边端帽外沿）+ 实心/线性。
 *
 * ink 数值用预览同款口径实测（evidence-playback-icons/computed.json 一致）：
 * 线性字形视觉高度 = inkH×s + 2×s（线宽 2 网格单位），实心 = inkH×s；
 * [visualDp] 即该视觉高度，s 反解后 ink 盒居中于绘制盒。
 */
private data class GlyphGeom(
    val inkX0: Float,
    val inkY0: Float,
    val inkW: Float,
    val inkH: Float,
    val stroked: Boolean,
)

private val GLYPH_GEOM = mapOf(
    DvIcon.Close to GlyphGeom(6.000f, 6.000f, 12.000f, 12.000f, true),
    DvIcon.Play to GlyphGeom(5.000f, 2.999f, 16.001f, 18.001f, false),
    DvIcon.Pause to GlyphGeom(5.000f, 3.000f, 14.000f, 18.000f, false),
    // 快退/快进：环形箭头 +「10」数字（2026-12-26 改裁，seek 步长 ±10 秒）。
    // 环形弧 r=9 过四极值点 → 几何墨迹 x[3,21] y[3,21]；数字在环内不影响
    // bbox。线性支视觉高度 (inkH+2)×s。
    DvIcon.Rewind to GlyphGeom(3.000f, 3.000f, 18.000f, 18.000f, true),
    DvIcon.Forward to GlyphGeom(3.000f, 3.000f, 18.000f, 18.000f, true),
    DvIcon.Next to GlyphGeom(3.000f, 4.000f, 19.000f, 16.000f, false),
    DvIcon.Lock to GlyphGeom(3.000f, 2.000f, 18.000f, 20.000f, true),
    DvIcon.Unlock to GlyphGeom(3.000f, 1.995f, 18.000f, 20.005f, true),
    DvIcon.Pip to GlyphGeom(2.000f, 4.000f, 20.000f, 16.000f, true),
    DvIcon.Subtitle to GlyphGeom(3.000f, 5.000f, 18.000f, 14.000f, true),
    DvIcon.Audio to GlyphGeom(2.000f, 3.000f, 20.000f, 18.000f, true),
    DvIcon.Episodes to GlyphGeom(3.000f, 5.000f, 19.002f, 14.000f, true),
    DvIcon.Gear to GlyphGeom(3.045f, 2.017f, 17.911f, 19.964f, true),
    DvIcon.Cast to GlyphGeom(2.000f, 4.000f, 20.000f, 16.000f, true),
    DvIcon.Check to GlyphGeom(4.000f, 6.000f, 16.000f, 11.000f, true),
    DvIcon.Stop to GlyphGeom(3.000f, 3.000f, 18.000f, 18.000f, false),
    DvIcon.RotateToLandscape to GlyphGeom(2.390f, 0.680f, 19.220f, 22.640f, true),
    DvIcon.RotateToPortrait to GlyphGeom(2.390f, 0.680f, 19.220f, 22.640f, true),
)

// ---------------------------------------------------------------- Lucide 字形数据（ISC）

private const val L_X_1 = "M18 6 6 18"
private const val L_X_2 = "m6 6 12 12"
private const val L_PLAY =
    "M5 5a2 2 0 0 1 3.008-1.728l11.997 6.998a2 2 0 0 1 .003 3.458l-12 7A2 2 0 0 1 5 19z"
// 快退/快进（2026-12-26 改裁）：环形箭头（rotate-ccw / rotate-cw 原形镜像对，
// Lucide ISC）+「10」数字居中（seek 步长 ±10 秒）。数字为实心 path（标签
// 元素）：2/24 描边线宽画小尺寸数字会糊（「0」孔近闭合、「1」旗标成短刺），
// 实心数字呈字面观感，同主流播放器惯例；「0」外椭圆顺时针 + 内孔逆时针，
// non-zero  winding 成孔。
private const val L_TEN_1 = "M8.85 9.2H10.35V15.6H8.85ZM7.35 10.9L8.85 9.4V11.2Z"
private const val L_TEN_0 =
    "M11.25 12.4a2.7 3.2 0 1 1 5.4 0a2.7 3.2 0 1 1-5.4 0" +
    "M12.55 12.4a1.4 1.9 0 1 0 2.8 0a1.4 1.9 0 1 0-2.8 0"
private const val L_ROT_CCW_ARC = "M3 12a9 9 0 1 0 9-9c-2.52 0-4.93 1-6.74 2.74L3 8"
private const val L_ROT_CCW_HEAD = "M3 3v5h5"
private const val L_ROT_CW_ARC = "M21 12a9 9 0 1 1-9-9c2.52 0 4.93 1 6.74 2.74L21 8"
private const val L_ROT_CW_HEAD = "M21 3v5h-5"
private const val L_SKIP_FWD_TRI =
    "M6.029 4.285A2 2 0 0 0 3 6v12a2 2 0 0 0 3.029 1.715l9.997-5.998a2 2 0 0 0 .003-3.432z"
private const val L_LOCK_SHACKLE = "M7 11V7a5 5 0 0 1 10 0v4"
private const val L_LOCK_OPEN_SHACKLE = "M7 11V7a5 5 0 0 1 9.9-1"
private const val L_PIP_FRAME = "M21 9V6a2 2 0 0 0-2-2H4a2 2 0 0 0-2 2v10c0 1.1.9 2 2 2h4"
private const val L_CAPTIONS_LINES = "M7 15h4m4 0h2M7 11h2m4 0h4"
private val L_AUDIO_BARS = listOf(
    "M2 10v3", "M6 6v11", "M10 3v18", "M14 8v7", "M18 5v13", "M22 10v3",
)
private const val L_LIST_VIDEO_TRI =
    "M15 12.003a1 1 0 0 1 1.517-.859l4.997 2.997a1 1 0 0 1 0 1.718l-4.997 2.997a1 1 0 0 1-1.517-.86z"
private const val L_SETTINGS =
    "M9.671 4.136a2.34 2.34 0 0 1 4.659 0 2.34 2.34 0 0 0 3.319 1.915 2.34 2.34 0 0 1 2.33 4.033 " +
    "2.34 2.34 0 0 0 0 3.831 2.34 2.34 0 0 1-2.33 4.033 2.34 2.34 0 0 0-3.319 1.915 2.34 2.34 0 0 1-4.659 0 " +
    "2.34 2.34 0 0 0-3.32-1.915 2.34 2.34 0 0 1-2.33-4.033 2.34 2.34 0 0 0 0-3.831A2.34 2.34 0 0 1 6.35 6.051 " +
    "a2.34 2.34 0 0 0 3.319-1.915"
private const val L_CAST_SCREEN = "M2 8V6a2 2 0 0 1 2-2h16a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2h-6"
private const val L_CAST_ARC_1 = "M2 12a9 9 0 0 1 8 8"
private const val L_CAST_ARC_2 = "M2 16a5 5 0 0 1 4 4"
private const val L_CHECK = "M20 6 9 17l-5-5"
// 旋转钮 Lucide 无字形：自绘组合（手机矩形 + 双弧 + V 形描边箭头），24 网格同口径。
private const val L_ROT_ARC_1 = "M2.387 9.244A10.0 10.0 0 0 1 8.910 2.489"
private const val L_ROT_ARC_2 = "M21.613 14.756A10.0 10.0 0 0 1 15.090 21.511"
private const val L_ROT_HEAD_1 = "M9.497 4.296L11.383 1.686L8.323 0.682"
private const val L_ROT_HEAD_2 = "M14.503 19.704L12.617 22.314L15.677 23.318"

/** 字形元素：path / 圆角矩形 / 圆 / 线（24 网格坐标）。 */
private sealed class GEl
private data class GPath(val d: String) : GEl()
/** 实心子路径：字形整体线性时仍以 fill 绘制（快退/快进「10」数字标签）。 */
private data class GFillPath(val d: String) : GEl()
private data class GRound(val x: Float, val y: Float, val w: Float, val h: Float, val r: Float) : GEl()
private data class GCircle(val cx: Float, val cy: Float, val r: Float) : GEl()
private data class GLine(val x1: Float, val y1: Float, val x2: Float, val y2: Float) : GEl()

private fun glyphElements(icon: DvIcon): List<GEl> = when (icon) {
    DvIcon.Close -> listOf(GPath(L_X_1), GPath(L_X_2))
    DvIcon.Play -> listOf(GPath(L_PLAY))
    DvIcon.Pause -> listOf(
        GRound(14f, 3f, 5f, 18f, 1f), GRound(5f, 3f, 5f, 18f, 1f),
    )
    // 环形箭头 +「10」：左右镜像（左逆时针回退、右顺时针前进），数字
    // 两枚同向不镜像（读数一致，同主流播放器惯例）；数字为实心标签。
    DvIcon.Rewind -> listOf(
        GPath(L_ROT_CCW_ARC), GPath(L_ROT_CCW_HEAD),
        GFillPath(L_TEN_1), GFillPath(L_TEN_0),
    )
    DvIcon.Forward -> listOf(
        GPath(L_ROT_CW_ARC), GPath(L_ROT_CW_HEAD),
        GFillPath(L_TEN_1), GFillPath(L_TEN_0),
    )
    // 下一集：实心竖线在 fill 渲染下不可见，改实心圆角条（预览同特例）。
    DvIcon.Next -> listOf(GRound(20f, 4f, 2f, 16f, 1f), GPath(L_SKIP_FWD_TRI))
    DvIcon.Lock -> listOf(
        GRound(3f, 11f, 18f, 11f, 2f), GPath(L_LOCK_SHACKLE),
    )
    // 未锁定：锁梁右腿脱开（210° 弧），一眼区分锁住 / 没锁住。
    DvIcon.Unlock -> listOf(
        GRound(3f, 11f, 18f, 11f, 2f), GPath(L_LOCK_OPEN_SHACKLE),
    )
    DvIcon.Pip -> listOf(GPath(L_PIP_FRAME), GRound(12f, 13f, 10f, 7f, 2f))
    DvIcon.Subtitle -> listOf(
        GRound(3f, 5f, 18f, 14f, 2f), GPath(L_CAPTIONS_LINES),
    )
    DvIcon.Audio -> L_AUDIO_BARS.map { GPath(it) }
    DvIcon.Episodes -> listOf(
        GPath("M21 5H3"), GPath("M10 12H3"), GPath("M10 19H3"), GPath(L_LIST_VIDEO_TRI),
    )
    DvIcon.Gear -> listOf(GPath(L_SETTINGS), GCircle(12f, 12f, 3f))
    DvIcon.Cast -> listOf(
        GPath(L_CAST_SCREEN), GPath(L_CAST_ARC_1), GPath(L_CAST_ARC_2),
        // 圆点：Lucide 原形是 0.01 长线段 + 圆端帽；微增到 0.05 防 Canvas
        // 剔除近退化段，观感不变（帽径仍为线宽 2 网格单位）。
        GLine(2f, 20f, 2.05f, 20f),
    )
    DvIcon.Check -> listOf(GPath(L_CHECK))
    DvIcon.Stop -> listOf(GRound(3f, 3f, 18f, 18f, 2f))
    DvIcon.RotateToLandscape -> listOf(
        GRound(6f, 9f, 12f, 6f, 1.5f),
        GPath(L_ROT_ARC_1), GPath(L_ROT_ARC_2),
        GPath(L_ROT_HEAD_1), GPath(L_ROT_HEAD_2),
    )
    DvIcon.RotateToPortrait -> listOf(
        GRound(9f, 6f, 6f, 12f, 1.5f),
        GPath(L_ROT_ARC_1), GPath(L_ROT_ARC_2),
        GPath(L_ROT_HEAD_1), GPath(L_ROT_HEAD_2),
    )
}

// ---------------------------------------------------------------- SVG path 轻量解析

private val PATH_TOKEN =
    Regex("""([MmLlHhVvCcSsAaZz])|([-+]?(?:\d*\.\d+|\d+)(?:[eE][-+]?\d+)?)""")

private val CMD_ARITY = mapOf(
    'M' to 2, 'L' to 2, 'H' to 1, 'V' to 1, 'C' to 6, 'S' to 4, 'A' to 7, 'Z' to 0,
)

/**
 * 解析 Lucide path 子集（M/L/H/V/C/S/A/Z，含小写相对与隐式重复）→ [Path]。
 * A 命令端点参数化转圆心参数化后交 [Path.arcTo]（Android 正角 = 屏幕顺时针，
 * 与 SVG sweep=1 同向）。
 */
private fun parseSvgPath(d: String): Path {
    val path = Path()
    var cmd = 'M'
    var x = 0f
    var y = 0f
    var lastCtrl: Pair<Float, Float>? = null
    val buf = ArrayList<Float>()

    fun emit(nums: List<Float>) {
        var i = 0
        when (cmd) {
            'M', 'm' -> {
                val nx = if (cmd == 'M') nums[i] else x + nums[i]
                val ny = if (cmd == 'M') nums[i + 1] else y + nums[i + 1]
                x = nx; y = ny
                path.moveTo(x, y)
                cmd = if (cmd == 'M') 'L' else 'l' // 后续坐标对按隐式直线
            }
            'L', 'l' -> {
                x = if (cmd == 'L') nums[i] else x + nums[i]
                y = if (cmd == 'L') nums[i + 1] else y + nums[i + 1]
                path.lineTo(x, y)
                lastCtrl = null
            }
            'H', 'h' -> {
                x = if (cmd == 'H') nums[i] else x + nums[i]
                path.lineTo(x, y)
                lastCtrl = null
            }
            'V', 'v' -> {
                y = if (cmd == 'V') nums[i] else y + nums[i]
                path.lineTo(x, y)
                lastCtrl = null
            }
            'C', 'c' -> {
                val x1 = if (cmd == 'C') nums[i] else x + nums[i]
                val y1 = if (cmd == 'C') nums[i + 1] else y + nums[i + 1]
                val x2 = if (cmd == 'C') nums[i + 2] else x + nums[i + 2]
                val y2 = if (cmd == 'C') nums[i + 3] else y + nums[i + 3]
                i += 4
                x = if (cmd == 'C') nums[i] else x + nums[i]
                y = if (cmd == 'C') nums[i + 1] else y + nums[i + 1]
                path.cubicTo(x1, y1, x2, y2, x, y)
                lastCtrl = x2 to y2
            }
            'S', 's' -> {
                val lc = lastCtrl
                val x1 = if (lc == null) x else 2 * x - lc.first
                val y1 = if (lc == null) y else 2 * y - lc.second
                val x2 = if (cmd == 'S') nums[i] else x + nums[i]
                val y2 = if (cmd == 'S') nums[i + 1] else y + nums[i + 1]
                i += 2
                x = if (cmd == 'S') nums[i] else x + nums[i]
                y = if (cmd == 'S') nums[i + 1] else y + nums[i + 1]
                path.cubicTo(x1, y1, x2, y2, x, y)
                lastCtrl = x2 to y2
            }
            'A', 'a' -> {
                val rx = nums[i]; val ry = nums[i + 1]
                // i+2 = x-axis-rotation（本集恒 0）
                val fA = nums[i + 3].toInt()
                val fS = nums[i + 4].toInt()
                i += 5
                val ex = if (cmd == 'A') nums[i] else x + nums[i]
                val ey = if (cmd == 'A') nums[i + 1] else y + nums[i + 1]
                svgArcTo(path, x, y, ex, ey, rx, ry, fA, fS)
                x = ex; y = ey
                lastCtrl = null
            }
            'Z', 'z' -> {
                path.close()
                lastCtrl = null
            }
            else -> error("unsupported path command $cmd")
        }
    }

    for (m in PATH_TOKEN.findAll(d)) {
        val tok = m.groupValues[1]
        if (tok.isNotEmpty()) {
            // 命令字符：缓冲里的残留数按当前命令补齐（隐式重复语义）
            cmd = tok[0]
            buf.clear()
            // 零参命令（Z/z）立即消费：隐式重复循环的条件是 arity > 0，
            // 零参命令不进循环则 emit 永不触发、path.close() 丢失——
            // fill 渲染隐式闭合掩盖此问题，stroke 渲染缺闭合段成开放
            // chevron（2026-12-25 闭合边缺失的根因）。
            if (CMD_ARITY.getValue(cmd.uppercaseChar()) == 0) {
                emit(emptyList())
            }
        } else {
            buf.add(m.groupValues[2].toFloat())
            val arity = CMD_ARITY.getValue(cmd.uppercaseChar())
            // 隐式重复：同一命令后跟多组参数（settings 连续弧、M 后隐式 L 等）。
            while (arity > 0 && buf.size >= arity) {
                emit(buf.subList(0, arity).toList())
                buf.subList(0, arity).clear()
            }
        }
    }
    return path
}

/** SVG 弧（端点参数化）→ 圆心参数化 → [Path.arcTo]。圆角弧 rx=ry、rotation=0。 */
private fun svgArcTo(
    path: Path,
    x1: Float, y1: Float, x2: Float, y2: Float,
    rxIn: Float, ryIn: Float, fA: Int, fS: Int,
) {
    if (x1 == x2 && y1 == y2) return
    var rx = rxIn
    var ry = ryIn
    val dx2 = (x1 - x2) / 2f
    val dy2 = (y1 - y2) / 2f
    val lam = dx2 * dx2 / (rx * rx) + dy2 * dy2 / (ry * ry)
    if (lam > 1f) {
        val sc = sqrt(lam)
        rx *= sc
        ry *= sc
    }
    val sign = if (fA != fS) 1f else -1f
    val num = rx * rx * ry * ry - rx * rx * dy2 * dy2 - ry * ry * dx2 * dx2
    val den = rx * rx * dy2 * dy2 + ry * ry * dx2 * dx2
    val coef = sign * sqrt(max(num, 0f) / den)
    val cx = coef * rx * dy2 / ry + (x1 + x2) / 2f
    val cy = -coef * ry * dx2 / rx + (y1 + y2) / 2f
    val th1 = atan2((y1 - cy) / ry, (x1 - cx) / rx)
    var dth = atan2((y2 - cy) / ry, (x2 - cx) / rx) - th1
    if (fS == 1 && dth < 0) dth += (2 * PI).toFloat()
    if (fS == 0 && dth > 0) dth -= (2 * PI).toFloat()
    path.arcTo(
        Rect(cx - rx, cy - ry, cx + rx, cy + ry),
        Math.toDegrees(th1.toDouble()).toFloat(),
        Math.toDegrees(dth.toDouble()).toFloat(),
        false,
    )
}

// ---------------------------------------------------------------- 组合入口

@Composable
fun DvIcon(
    icon: DvIcon,
    modifier: Modifier = Modifier,
    tint: Color = Color.White,
    sizeDp: Int = 24,
    /**
     * 目标视觉高度（dp）：线性字形 = ink 高 + 线宽贡献（2 网格单位×缩放），
     * 实心字形 = ink 高。同簇统一后图标「看着一样大」；非归一化调用（投屏
     * 界面、面板勾等）传保持现状光学高度的值。
     */
    visualDp: Float,
) {
    Canvas(modifier.size(sizeDp.dp)) {
        val box = size.minDimension
        val g = GLYPH_GEOM[icon] ?: return@Canvas
        val target = visualDp.dp.toPx()
        // 线性字形视觉高度 = (inkH + 2)×s（线宽 2 网格单位计入），实心 = inkH×s。
        val s = if (g.stroked) target / (g.inkH + 2f) else target / g.inkH
        val offX = (box - g.inkW * s) / 2f - g.inkX0 * s
        val offY = (box - g.inkH * s) / 2f - g.inkY0 * s
        val style: DrawStyle = if (g.stroked) {
            // 线宽 2/24 网格比例：随图标缩放，同簇相对粗细恒定（根治绝对线宽漂移）。
            Stroke(width = 2f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        } else {
            Fill
        }
        translate(left = offX, top = offY) {
            // pivot 必须显式 Zero：DrawScope.scale 默认 pivot=center，
            // 而 offX/offY 的居中公式假设绕 (0,0) 缩放；默认值会给每个字形
            // 叠加 center×(1-s) 偏移，s 随字形 inkH 而异 → 同簇图标垂直/
            // 水平错排（2026-12-25 同簇错排的根因）。
            scale(s, pivot = Offset.Zero) {
                for (el in glyphElements(icon)) {
                    val path = Path()
                    when (el) {
                        is GPath -> {
                            val parsed = parseSvgPath(el.d)
                            drawPath(parsed, tint, style = style)
                            continue
                        }
                        is GFillPath -> {
                            drawPath(parseSvgPath(el.d), tint, style = Fill)
                            continue
                        }
                        is GRound -> path.addRoundRect(
                            RoundRect(el.x, el.y, el.x + el.w, el.y + el.h, el.r, el.r),
                        )
                        is GCircle -> path.addOval(
                            Rect(el.cx - el.r, el.cy - el.r, el.cx + el.r, el.cy + el.r),
                        )
                        is GLine -> {
                            path.moveTo(el.x1, el.y1)
                            path.lineTo(el.x2, el.y2)
                        }
                    }
                    drawPath(path, tint, style = style)
                }
            }
        }
    }
}