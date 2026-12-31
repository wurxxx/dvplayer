package com.dvplayer.design

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.graphicsLayer
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

data class DvTab(val label: String, val glyph: DvGlyph, val badge: Boolean = false)

/** 背景抓图降采样倍数：4 倍后 720×1280 变成 180×320，保留色块、丢掉细节。 */
private const val BackdropDivisor = 4

/** 抓图间隔。慢一点没关系——玻璃后面是静态内容时看不出来，滚动时本来就是糊的。 */
private const val BackdropIntervalMs = 800L

/**
 * 抓内容层 → 降采样 → 模糊，给 tab 当玻璃背景。
 *
 * 关键是不能连 tab 自己一起抓：否则 backgrounds 里会混进 tab 的白雾，再叠一次白，
 * 几百毫秒后整条 tab 就糊成一片死白，背后什么颜色都没有。所以内容单独放在一个
 * `GraphicsLayer` 里，抓的是这一层。
 *
 * Android 12 以下没有 `RenderEffect`，模糊自己做：先 4 倍降采样（盒式平均），再两趟
 * 盒式模糊。降采样本身已经丢掉细节，糊一次就是参考图那种磨砂感。
 */
@Composable
private fun rememberGlassBackdrop(
    layer: GraphicsLayer?,
    enabled: Boolean,
    resetKey: Any?,
): ImageBitmap? {
    var backdrop by remember { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(layer, enabled, resetKey) {
        // 换页面时先清掉：否则要等下一张抓图，中间那 800ms 玻璃里还是上一页的颜色。
        backdrop = null
        if (layer == null || !enabled) {
            return@LaunchedEffect
        }
        while (true) {
            delay(BackdropIntervalMs)
            val image = runCatching { layer.toImageBitmap() }.getOrNull() ?: continue
            val blurred = withContext(Dispatchers.Default) { blurDownscaled(image) }
            if (blurred != null) backdrop = blurred.asImageBitmap()
        }
    }
    return backdrop
}

private fun blurDownscaled(image: ImageBitmap): Bitmap? = runCatching {
    val w = image.width
    val h = image.height
    if (w <= 0 || h <= 0) return@runCatching null
    val pixels = IntArray(w * h)
    image.readPixels(pixels)
    val (small, sw, sh) = downscale(pixels, w, h, BackdropDivisor)
    val blurred = IntArray(small.size)
    blurAxis(small, blurred, sw, sh, radius = 6, horizontal = true)
    val out = IntArray(small.size)
    blurAxis(blurred, out, sw, sh, radius = 6, horizontal = false)
    Bitmap.createBitmap(out, sw, sh, Bitmap.Config.ARGB_8888)
}.getOrNull()

/** 4×4 盒式平均降采样。 */
private fun downscale(src: IntArray, sw: Int, sh: Int, factor: Int): Triple<IntArray, Int, Int> {
    val dw = (sw / factor).coerceAtLeast(1)
    val dh = (sh / factor).coerceAtLeast(1)
    val out = IntArray(dw * dh)
    for (y in 0 until dh) {
        for (x in 0 until dw) {
            var a = 0
            var r = 0
            var g = 0
            var b = 0
            var n = 0
            for (dy in 0 until factor) {
                val sy = y * factor + dy
                if (sy >= sh) break
                val row = sy * sw
                for (dx in 0 until factor) {
                    val sx = x * factor + dx
                    if (sx >= sw) break
                    val px = src[row + sx]
                    a += px ushr 24
                    r += (px shr 16) and 0xFF
                    g += (px shr 8) and 0xFF
                    b += px and 0xFF
                    n++
                }
            }
            if (n == 0) continue
            out[y * dw + x] =
                ((a / n) shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
        }
    }
    return Triple(out, dw, dh)
}

private fun blurAxis(
    src: IntArray,
    dst: IntArray,
    w: Int,
    h: Int,
    radius: Int,
    horizontal: Boolean,
) {
    val outer = if (horizontal) h else w
    val inner = if (horizontal) w else h
    val stride = if (horizontal) 1 else w
    val window = 2 * radius + 1

    for (o in 0 until outer) {
        val base = if (horizontal) o * w else o
        var a = 0
        var r = 0
        var g = 0
        var b = 0
        for (i in -radius..radius) {
            val px = src[base + i.coerceIn(0, inner - 1) * stride]
            a += px ushr 24
            r += (px shr 16) and 0xFF
            g += (px shr 8) and 0xFF
            b += px and 0xFF
        }
        for (i in 0 until inner) {
            dst[base + i * stride] =
                ((a / window) shl 24) or
                    ((r / window) shl 16) or
                    ((g / window) shl 8) or
                    (b / window)
            val outPx = src[base + (i - radius).coerceIn(0, inner - 1) * stride]
            val inPx = src[base + (i + radius + 1).coerceIn(0, inner - 1) * stride]
            a += (inPx ushr 24) - (outPx ushr 24)
            r += ((inPx shr 16) and 0xFF) - ((outPx shr 16) and 0xFF)
            g += ((inPx shr 8) and 0xFF) - ((outPx shr 8) and 0xFF)
            b += (inPx and 0xFF) - (outPx and 0xFF)
        }
    }
}

/**
 * 浮空玻璃 tab 条。
 *
 * 造型照参考图：一条悬浮胶囊 + 右侧一个独立的圆形按钮（分离出来的 tab）。
 *
 * 玻璃背景走 AndroidLiquidGlass（`io.github.kyant0:backdrop`）：内容层用
 * `Modifier.layerBackdrop` 录进图层，胶囊用 `drawBackdrop` 实时取景，叠
 * vibrancy + blur + lens。
 *
 * 点击动态照 demo 的做法：选中项上面压一块跟随它的透镜指示器。tab 内容另有
 * 一份隐藏副本录进 [rememberLayerBackdrop]，指示器用 `rememberCombinedBackdrop`
 * 同时取「页面」和「图标」两层——所以按下时图标会被放大、边缘折射出色散，
 * 指示器本身再鼓一下并浮出内阴影/高光，松手回落。整条胶囊本身不缩放。
 *
 * Android 12 以下没有 `RenderEffect`，库的 blur / lens 会静默跳过，这时退回
 * 原来的降采样位图模糊（[backdropBitmap]），保证老设备不会变成一块实色。
 */
@Composable
fun DvGlassTabBar(
    tabs: List<DvTab>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    /** Android 12+ 的实时玻璃；null 时用 [backdropBitmap]。 */
    backdrop: Backdrop? = null,
    /** 低版本的位图玻璃底（4 倍降采样 + 两趟盒式模糊）。 */
    backdropBitmap: ImageBitmap? = null,
    /** 这个下标的 tab 不放在胶囊里，单独做成右侧的圆形按钮（参考图的搜索）。 */
    detached: Int? = null,
) {
    val p = DvTheme.palette
    val shape = RoundedCornerShape(percent = 50)
    val liquid = backdrop != null
    // 雾化层：浅色压白、深色压暗。实时玻璃（Android 12+）用更淡的一层，
    // 否则 blur / vibrancy 被盖住，静止态和旧位图方案几乎一样。
    val fog = when {
        p.isDark -> p.surfaceAlt.copy(alpha = if (liquid) 0.45f else 0.80f)
        else -> Color.White.copy(alpha = if (liquid) 0.42f else 0.74f)
    }
    val edge = if (p.isDark) Color.White.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.85f)

    // 点击动画：照搬 Kyant0/AndroidLiquidGlass 的 DampedDragAnimation。
    //
    // 之前是自己写的「press 脉冲 + 指示器弹簧」两条独立动画，问题在于：
    // 1. 指示器位置用 spring(1f, 1000f) 在 60Hz 上不到 100ms 就走完，肉眼
    //    只看到它「已经在终点」，没有「从原位置滑过去」的过程；
    // 2. 浅色主题下胶囊是 White 0.72 叠在 White 0.42 的条上，对比度 1.4%，
    //    就算真的在滑，也看不见。
    //
    // DampedDragAnimation 的时序是「鼓起 → 滑到位 → 快到位才缩回」，滑动全程
    // 胶囊是放大状态，所以位移一定看得见。
    val scope = rememberCoroutineScope()
    val visibleIndices = remember(tabs, detached) { tabs.indices.filter { it != detached } }
    val count = visibleIndices.size.coerceAtLeast(1)
    val indicatorTarget = visibleIndices.indexOf(selected).coerceAtLeast(0).toFloat()
    val drag = remember(count) {
        DampedDragAnimation(
            animationScope = scope,
            initialValue = visibleIndices.indexOf(selected).coerceAtLeast(0).toFloat(),
            valueRange = 0f..(count - 1).toFloat(),
            visibilityThreshold = 0.001f,
            initialScale = 1f,
            // 参考实现是 78/56。这里条高 60dp、胶囊上下留 4dp 即 52dp，
            // 78/52 才是「鼓起来正好顶到条边」的比例，所以按实际高度折算。
            pressedScale = DvSpace.TabHeight.value / (DvSpace.TabHeight.value - 8f),
        )
    }
    LaunchedEffect(indicatorTarget) {
        drag.animateToValue(indicatorTarget)
    }

    // 页签内容另录一层，供指示器取景：这样按下时图标会被放大、折射。
    val tabsBackdrop = if (liquid) rememberLayerBackdrop() else null

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlassPill(
            backdrop = backdrop,
            backdropBitmap = backdropBitmap,
            fog = fog,
            edge = edge,
            shape = shape,
            press = { drag.pressProgress },
            modifier = Modifier.weight(1f).height(DvSpace.TabHeight),
        ) {
            TabStrip(
                tabs = tabs,
                visible = visibleIndices,
                selected = selected,
                onSelect = onSelect,
                detached = detached,
                drag = drag,
                pageBackdrop = backdrop,
                tabsBackdrop = tabsBackdrop,
            )
        }

        if (detached != null) {
            Spacer(Modifier.width(9.dp))
            GlassPill(
                backdrop = backdrop,
                backdropBitmap = backdropBitmap,
                fog = fog,
                edge = edge,
                shape = CircleShape,
                // 只让页签胶囊有脉冲：搜索按钮是独立入口，跟着鼓不对应。
                press = { 0f },
                modifier = Modifier.size(DvSpace.TabHeight),
            ) {
                TabItem(
                    tab = tabs[detached],
                    selected = detached == selected,
                    onClick = { onSelect(detached) },
                    iconOnly = true,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

/**
 * 页签内容 + 跟随选中项的透镜指示器。
 *
 * 结构照 demo 的 `LiquidBottomTabs`：
 * 1. 先放一份 `alpha(0)` 的副本，用 `layerBackdrop` 把图标录进 [tabsBackdrop]；
 * 2. 正常画一遍页签（可见、可点）；
 * 3. 最上面压指示器，用 `rememberCombinedBackdrop(页面, 图标层)` 取景，
 *    所以镜片里是放大、带色散的图标，而不是一块纯色。
 *
 * 指示器位置、放大比例、按压进度全部来自 [DampedDragAnimation]，和参考实现
 * 同一个状态机——所以「点下去 → 鼓起来 → 滑到目标 → 缩回」的时序也一致。
 */
@Composable
private fun TabStrip(
    tabs: List<DvTab>,
    visible: List<Int>,
    selected: Int,
    onSelect: (Int) -> Unit,
    detached: Int?,
    drag: DampedDragAnimation,
    pageBackdrop: Backdrop?,
    tabsBackdrop: LayerBackdrop?,
) {
    val p = DvTheme.palette
    val gap = 2.dp
    val padH = 5.dp

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val count = visible.size.coerceAtLeast(1)
        val itemWidth = ((maxWidth - padH * 2 - gap * (count - 1)) / count).coerceAtLeast(1.dp)
        // 图标按下时放大：参考实现是 lerp(1, 1.2, pressProgress)。
        val iconScale: () -> Float =
            if (tabsBackdrop != null) {
                ({ 1f + 0.20f * drag.pressProgress })
            } else {
                ({ 1f })
            }

        // 水波纹：整条淡淡提亮 + 选中项中心一团径向光晕，随按压进度涨落。
        //
        // 照搬 Kyant0/AndroidLiquidGlass 的 InteractiveHighlight：
        //   1. 整条铺一层 White 8%，按下去整条一起「亮一下」；
        //   2. 选中项中心再叠一团 White 16% 的光斑，半径 = 条高 × 1.5，
        //      半径一半以内满强度、到半径处淡出。
        //
        // **必须在选中胶囊之前画**（也就是在它下层）。参考实现里高光挂在容器
        // Row 上、指示器是最后叠上去的那一个，所以高光在指示器下面。
        //
        // 之前顺序反了：高光用 `BlendMode.Plus` 叠在胶囊上层，按压峰值把
        // `Black 14%` 的灰胶囊提亮到接近纯白，而滑动恰好发生在按压最亮的
        // 时刻——于是肉眼看到的是「胶囊在起点消失、然后在终点出现」，中间
        // 那 300ms 的位移被白光吃掉了。
        if (tabsBackdrop != null) {
            val density = LocalDensity.current
            val padPx = with(density) { padH.toPx() }
            val itemPx = with(density) { itemWidth.toPx() }
            val stepPx = with(density) { (itemWidth + gap).toPx() }
            Box(
                Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        val prog = drag.pressProgress
                        if (prog > 0.001f && selected != detached) {
                            // 整条一起提亮。
                            drawRect(
                                Color.White.copy(alpha = 0.08f * prog),
                                blendMode = BlendMode.Plus,
                            )
                            // 选中项中心的光斑。
                            val cx = padPx + drag.value * stepPx + itemPx / 2f
                            val center = Offset(cx, size.height / 2f)
                            val radius = size.height * 1.5f
                            drawCircle(
                                brush = Brush.radialGradient(
                                    0f to Color.White.copy(alpha = 0.16f * prog),
                                    0.5f to Color.White.copy(alpha = 0.16f * prog),
                                    1f to Color.Transparent,
                                    center = center,
                                    radius = radius,
                                ),
                                radius = radius,
                                center = center,
                                blendMode = BlendMode.Plus,
                            )
                        }
                        drawContent()
                    },
            )
        }

        // 选中高亮：一枚胶囊，画在图标下面、水波纹上面。
        //
        // 颜色照参考实现：浅色主题 Black 10%、深色主题 White 10%。之前用的是
        // White 72% 叠在 White 42% 的条上，对比度只有 1.4%——胶囊滑过去时根本
        // 看不出在动，只看到它「突然出现在终点」。
        //
        // 参考实现里这 10% 是叠在 `drawBackdrop` 的实时模糊上的（模糊过的背景
        // 本身有明暗），所以 10% 就够。我们的雾是 `White 42%` 近乎纯白，同样的
        // 10% 会淡得看不清，所以这里按实际底色调到 14%（深色 16%），既保持
        // 「半透明玻璃上的浅色片」的观感，又能看清它在滑。
        //
        // 高度留出上下各 4dp 的余量（和 demo 的「64dp 条 / 56dp 胶囊」同比例），
        // 不能 fillMaxHeight 直接顶满——那样胶囊会顶到 tabbar 的上下边缘。
        if (pageBackdrop != null && selected != detached) {
            val density = LocalDensity.current
            val stepPx = with(density) { (itemWidth + gap).toPx() }
            Box(
                modifier = Modifier
                    .padding(horizontal = padH, vertical = 4.dp)
                    .offset {
                        IntOffset(x = (drag.value * stepPx).roundToInt(), y = 0)
                    }
                    .width(itemWidth)
                    .fillMaxHeight()
                    .graphicsLayer {
                        // 滑动全程保持放大（这是参考实现的关键）：胶囊鼓着滑过去，
                        // 到了才缩回，所以位移看得见，还带一点「被按下去」的手感。
                        scaleX = drag.scaleX
                        scaleY = drag.scaleY
                    }
                    .clip(RoundedCornerShape(percent = 50))
                    .background(
                        if (p.isDark) Color.White.copy(alpha = 0.16f)
                        else Color.Black.copy(alpha = 0.14f),
                    ),
            )
        }

        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = padH),
            horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            visible.forEach { index ->
                TabItem(
                    tab = tabs[index],
                    selected = index == selected,
                    onClick = { onSelect(index) },
                    scale = iconScale,
                    modifier = Modifier.weight(1f).fillMaxSize(),
                )
            }
        }
    }
}

/**
 * 一块「玻璃」，胶囊和圆钮共用。
 *
 * [backdrop] 非空走库的 `drawBackdrop`（实时 blur / lens）；否则退回位图路径：
 * 按自己在窗口里的位置从 [backdropBitmap] 采样，再压一层雾。
 */
@Composable
private fun GlassPill(
    backdrop: Backdrop?,
    backdropBitmap: ImageBitmap?,
    fog: Color,
    edge: Color,
    shape: Shape,
    press: () -> Float,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val p = DvTheme.palette
    val view = LocalView.current
    var windowOffset by remember { mutableStateOf(Offset.Zero) }

    val glassModifier = if (backdrop != null) {
        modifier.drawBackdrop(
            backdrop = backdrop,
            shape = { shape },
            effects = {
                val progress = press()
                vibrancy()
                blur(8.dp.toPx())
                // 按压时折射更强：边缘轻微弯曲，像一块被按下去的玻璃。
                lens(
                    refractionHeight = 6.dp.toPx() + 10.dp.toPx() * progress,
                    refractionAmount = 6.dp.toPx() + 18.dp.toPx() * progress,
                    chromaticAberration = progress > 0.01f,
                )
            },
            layerBlock = {
                // 固定增量而不是百分比：平板 / 横屏的宽胶囊不会放大过头；
                // 12dp（单边 6dp）给右侧圆钮留出余量，峰值不会贴上去。
                val scale = 1f + 12.dp.toPx() / size.width.coerceAtLeast(1f) * press()
                scaleX = scale
                scaleY = scale
            },
            // 对齐旧实现的浮起感：18dp、偏深一点的投影。
            shadow = { Shadow(radius = 18.dp, color = Color.Black.copy(alpha = 0.22f)) },
            // 细边：深色下很淡，浅色下明显，和低版本的 border 同一个观感。
            highlight = { Highlight(width = 1.dp, alpha = if (p.isDark) 0.30f else 0.85f) },
            onDrawSurface = { drawRect(fog) },
        )
    } else {
        modifier
            .shadow(
                elevation = 18.dp,
                shape = shape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = 0.18f),
                spotColor = Color.Black.copy(alpha = 0.30f),
            )
            .onGloballyPositioned { coords ->
                windowOffset = coords.positionInWindow()
            }
            .clip(shape)
            .drawBehind {
                val bitmap = backdropBitmap
                val windowWidth = view.width
                if (bitmap != null && windowWidth > 0) {
                    val ratio = bitmap.width.toFloat() / windowWidth
                    val srcX = (windowOffset.x * ratio).roundToInt().coerceAtLeast(0)
                    val srcY = (windowOffset.y * ratio).roundToInt().coerceAtLeast(0)
                    val srcW = (size.width * ratio).roundToInt().coerceAtLeast(1)
                    val srcH = (size.height * ratio).roundToInt().coerceAtLeast(1)
                    if (srcX + srcW <= bitmap.width && srcY + srcH <= bitmap.height) {
                        drawImage(
                            image = bitmap,
                            srcOffset = IntOffset(srcX, srcY),
                            srcSize = IntSize(srcW, srcH),
                            dstOffset = IntOffset.Zero,
                            dstSize = IntSize(size.width.toInt(), size.height.toInt()),
                            filterQuality = FilterQuality.High,
                        )
                    }
                }
                drawRect(fog)
            }
            .border(1.dp, edge, shape)
    }

    Box(modifier = glassModifier, content = content)
}

@Composable
private fun TabItem(
    tab: DvTab,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconOnly: Boolean = false,
    scale: () -> Float = { 1f },
) {
    val p = DvTheme.palette
    // 雾是浅色时用正文色：未选中的图标 / 文字要压得住，不能灰成一团。
    val tint = if (selected) p.accentInk else if (p.isDark) p.subtle else p.text.copy(alpha = 0.80f)
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .clickableNoRipple(onClick),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.graphicsLayer {
                val s = scale()
                scaleX = s
                scaleY = s
            },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Box {
                DvGlyph(
                    glyph = tab.glyph,
                    tint = tint,
                    sizeDp = if (iconOnly) 24 else 23,
                    strokeWidth = if (selected) 0.080f else 0.060f,
                )
                if (tab.badge) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(x = 3.dp, y = (-2).dp)
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(p.danger)
                            .semantics { contentDescription = "有更新" },
                    )
                }
            }
            if (!iconOnly) {
                Text(
                    text = tab.label,
                    color = tint,
                    fontSize = DvType.Micro.fontSize,
                    lineHeight = 13.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
}

/** 没有涟漪：这个 App 的按钮用透明度变化回应，涟漪会破坏干净的观感。 */
fun Modifier.clickableNoRipple(onClick: () -> Unit): Modifier = this.composed {
    val source = remember { MutableInteractionSource() }
    this.clickable(interactionSource = source, indication = null, onClick = onClick)
}

/**
 * 一块独立的浮空玻璃面板：给播放页的弹出层（音轨 / 字幕 / 选集 / 齿轮菜单 /
 * 媒体信息）用，压在视频上时透出底下模糊的画面，而不是一块实心色把画面盖死。
 *
 * 取景走 AndroidLiquidGlass：[backdrop] 由调用方的 `Modifier.layerBackdrop` 录制
 * （播放页录的是视频层 + 控制层），这里 `drawBackdrop` 实时取景，叠 vibrancy + blur。
 * 和 tab 胶囊的 [GlassPill] 是同一套画法，只是没有按压折射。
 *
 * [fallback] 给 Android 12 以下：没有 RenderEffect 时库会静默跳过 blur，只剩
 * [onDrawSurface] 的那层雾——所以低版本直接退回半透明底色，不做取景。
 */
@Composable
fun DvGlassSurface(
    backdrop: Backdrop?,
    shape: Shape,
    modifier: Modifier = Modifier,
    /** 压在玻璃上的雾：深色面板用深雾、浅色用白雾，alpha 越大越不透。 */
    fog: Color,
    /** 边缘高光，和 tab 胶囊同一个语言。 */
    edge: Color = Color.White.copy(alpha = 0.30f),
    /** 没有实时玻璃时的底色（低版本回退）。 */
    fallback: Color,
    blurRadius: Dp = 12.dp,
    content: @Composable BoxScope.() -> Unit,
) {
    if (backdrop != null) {
        Box(
            modifier = modifier.drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    vibrancy()
                    blur(blurRadius.toPx())
                },
                shadow = { Shadow(radius = 18.dp, color = Color.Black.copy(alpha = 0.22f)) },
                highlight = { Highlight(width = 1.dp, alpha = edge.alpha) },
                onDrawSurface = { drawRect(fog) },
            ),
            content = content,
        )
    } else {
        Box(
            modifier = modifier
                .shadow(elevation = 12.dp, shape = shape, clip = false)
                .clip(shape)
                .background(fallback)
                .border(1.dp, edge, shape),
            content = content,
        )
    }
}

/** 同上，但由调用方持有 [interaction]，好让 [pressScale] 观察按压态。 */
fun Modifier.clickableNoRipple(
    interaction: MutableInteractionSource,
    onClick: () -> Unit,
): Modifier = this.clickable(
    interactionSource = interaction,
    indication = null,
    onClick = onClick,
)

/**
 * 内容页骨架：背景 + 内容 + 浮空 tab。
 *
 * tab 悬浮在内容之上（不占布局高度），所以内容要自己留出底部空间。
 * Android 12+ 的玻璃由 AndroidLiquidGlass 实时取景；更老的系统退回
 * 「每 800ms 抓一张小图 + 降采样模糊」的位图方案，tab 收起时停止抓，省电。
 */
@Composable
fun DvScaffold(
    tabs: List<DvTab>,
    selectedTab: Int,
    onTab: (Int) -> Unit,
    modifier: Modifier = Modifier,
    showTab: Boolean = true,
    /** 页面标识：变了就清一次位图玻璃底。只对 Android 12 以下的回退路径有效。 */
    backdropKey: Any? = null,
    /** 顶部呼吸空间。有大图 hero 的页面要传 false，让图从屏幕最顶上开始铺。 */
    topInset: Boolean = true,
    /** 这个下标的 tab 从胶囊里拿出来，做成右侧的圆形按钮。 */
    detachedTab: Int? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val p = DvTheme.palette
    // 全屏时状态栏 inset 是 0，标题会直接贴到屏幕最上沿；这时用刘海 / 挖孔的
    // 安全边，否则标题正好落在镜头下面。没有刘海才退回 12dp 的固定呼吸。
    val safeTop = DvSafeTop
    val topPad = when {
        !topInset -> 0.dp
        safeTop > 0.dp -> safeTop
        else -> 12.dp
    }
    // Android 12+ 用 AndroidLiquidGlass 的实时取景；更老的系统没有 RenderEffect，
    // 库的 blur / lens 会静默跳过，这时退回原来的位图模糊。
    val liquidBackdrop = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        rememberLayerBackdrop()
    } else {
        null
    }
    // 高版本不需要位图层；只有低版本回退路径才建这个 GraphicsLayer。
    val contentLayer = if (liquidBackdrop == null) rememberGraphicsLayer() else null
    val bitmapBackdrop = if (liquidBackdrop == null) {
        rememberGlassBackdrop(
            layer = contentLayer,
            enabled = showTab,
            resetKey = backdropKey,
        )
    } else {
        null
    }

    val config = LocalConfiguration.current
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        // 断点只认窗口宽度：分屏、折叠屏展开、桌面窗口拖动都会重新量。
        // 以 LocalConfiguration 的屏幕宽高为准：旋转 / 切窗口时它可靠地重组，
        // 避免断点停在旧宽度、大屏不加列不铺满。
        val window = DvWindow(config.screenWidthDp.dp, config.screenHeightDp.dp)
        CompositionLocalProvider(LocalDvWindow provides window) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(p.background)
                    .padding(top = topPad),
            ) {
                Box(
                    modifier = when {
                        liquidBackdrop != null && showTab -> Modifier
                            .fillMaxSize()
                            // layerBackdrop 要在 background 外层：它录的是自己的
                            // drawContent()，背景色只有在这之前才会被一起录进去，
                            // 否则玻璃取景是透明的。
                            .layerBackdrop(liquidBackdrop)
                            .background(p.background)
                        // tab 收起时没人取景，摘掉录制，别每帧做一次全屏离屏层。
                        liquidBackdrop != null -> Modifier
                            .fillMaxSize()
                            .background(p.background)
                        else -> {
                            val layer = requireNotNull(contentLayer)
                            Modifier
                                .fillMaxSize()
                                .drawWithContent {
                                    layer.record {
                                        this@drawWithContent.drawContent()
                                    }
                                    drawLayer(layer)
                                }
                        }
                    },
                ) {
                    content()
                }
                if (showTab) {
                    DvGlassTabBar(
                        tabs = tabs,
                        selected = selectedTab,
                        onSelect = onTab,
                        backdrop = liquidBackdrop,
                        backdropBitmap = bitmapBackdrop,
                        detached = detachedTab,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            // 平板上不跟着屏幕拉满：一根 500dp 的胶囊居中就够了，
                            // 手机（<500dp 可用宽度）还是原来的通栏。
                            .widthIn(max = DvSpace.TabBarMaxWidth)
                            .navigationBarsPadding()
                            .padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                    )
                }
            }
        }
    }
}

/**
 * 内容底部要给浮空 tab 留出的空间。
 *
 * edge-to-edge 之后 tab 还会被导航栏顶起来，所以这里要把导航栏高度算进去，
 * 否则列表最后一条会压在 tab 后面。
 */
val TabReserve: Dp
    @Composable get() = (DvSpace.TabHeight + DvSpace.TabInset * 2 + 12.dp) +
        with(LocalDensity.current) {
            WindowInsets.navigationBars.getBottom(this).toDp()
        }
