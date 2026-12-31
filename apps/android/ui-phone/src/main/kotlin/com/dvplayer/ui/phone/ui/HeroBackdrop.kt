package com.dvplayer.ui.phone.ui

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.dvplayer.design.DvTheme
import com.dvplayer.design.LocalDvWindow
import com.dvplayer.design.sampleAmbientColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 详情页背景交叉淡化时长（毫秒）：与桌面端（macOS DetailBackdrop 0.5s /
 * Windows SeriesPage HeroFadeMs 500）同口径。新图就绪后旧图保持到此刻，
 * 新图整层淡入。
 */
internal const val DetailFieldFadeMillis = 500

/** 详情页背景日志 tag（logcat -s DvDetailBg:I）：代号守卫 / 交叉淡化核对用。 */
private const val TAG_DETAIL_BG = "DvDetailBg"

/**
 * 首页 hero 处理结果的缓存（按字节计 12 MB）：progressiveFadeCover 要逐行
 * 模糊混合，一张 720×637 的图要几十到两百多毫秒。LazyColumn 把滚出屏幕的
 * hero 释放后，滚回来会重新组合，没有这层缓存就会再算一遍——上下滑动时
 * 正好卡在这里。8 张候选 × ~1.8 MB 也放得下几张。
 */
private val fadeImages = object : android.util.LruCache<String, ImageBitmap>(12 * 1024 * 1024) {
    override fun sizeOf(key: String, value: ImageBitmap): Int = value.width * value.height * 4
}

/**
 * Hero / 详情背景的取图宽度 = 2 倍显示宽，上限 1600（与桌面端 hero / 详情
 * 背景口径一致）。合成输出宽度另有内部上限（makeBackdrop / progressiveFadeCover），
 * 这个宽度只决定服务端缩放参数与解码采样。
 */
internal fun heroFetchWidthPx(widthPx: Int): Int = (widthPx * 2).coerceAtMost(1600)

/**
 * 详情 / 首页的大图背景，照 macOS 的 `DetailPage.backdrop` 做：
 *
 * **一张图**，上半清晰、往下逐渐变模糊。清晰和模糊直接在位图里按行混合，
 * 画到屏幕上就是一张普通图片 —— 不再依赖运行时的 `BlendMode.DstIn` 离屏层
 * （API 28 那台机器上那层根本不显示，糊图和清晰图会叠成一张清晰图）。
 *
 * 上面再压一层黑渐变：顶部给返回按钮垫底，中段给白字垫底；最底下淡到页面底色。
 */
@Composable
fun HeroBackdrop(
    path: String?,
    modifier: Modifier = Modifier,
    /** 底边从哪一个高度开始淡向页面底色（0..1）。图越矮，越要早一点淡，不然会切出一条亮边。 */
    bottomFadeStart: Float = 0.68f,
    /** 从哪一个高度开始发虚（0..1）。首页 hero 想多露一点清楚的图，就把它往下调。 */
    blurStart: Float = 0.26f,
    /** 到哪一个高度完全糊掉（0..1）。 */
    blurEnd: Float = 0.68f,
    /**
     * 竖屏比横图窄很多，aspect-fill 会把画面两边裁掉一大块。
     * 打开后按宽度**完整**铺出整张图，图片下方用同一张图的模糊版接住，
     * 最后一段交叉淡化（详情页用）。
     */
    fitWhole: Boolean = false,
    /**
     * 按「距容器顶部多少 dp」指定模糊起点 / 终点，优先于上面的比例参数。
     *
     * 详情页这种内容高度会变的页面用比例不可靠：`fitWhole` 的清晰层高度是
     * 由图片宽高比决定的，容器一变高，按图片高度算出来的比例就飘了
     * （平板上一整屏都不糊）。改成量容器位置，位置就跟着版式走。
     */
    blurStartDp: Dp = Dp.Unspecified,
    blurEndDp: Dp = Dp.Unspecified,
    /**
     * 「从哪儿开始淡到页面底色」：按距容器顶部多少 dp，两个主题共用。
     *
     * 详情页这种内容高度会变的页面，整页比例不可靠：图的下沿、选集的位置
     * 都由版式决定，不跟内容高度走。给了这两个值就不再看 [bottomFadeStart]。
     */
    fadeStartDp: Dp = Dp.Unspecified,
    fadeEndDp: Dp = Dp.Unspecified,
    /**
     * 用详情页同一套「上清下糊 → 渐隐到页面底色」的逻辑铺满容器（首页 hero 用）。
     *
     * 和详情页背景（PosterFieldBackdrop，整页一张预合成位图：清晰顶 + dominant
     * color wash）的区别是：这里按容器**填满**裁切（cover），因为首页 hero 是
     * 一块固定高度的大图；而不是像详情页那样按图片自身比例铺、正文排在下面。
     *
     * 上半段保持清晰，下半段（从 [progressiveFadeStart] 起）同时做「模糊渐强 +
     * 透明渐强」，到容器底边完全融进页面底色。所以标题压在柔软的画面上、和下面
     * 的列表自然连成一片，不会像「逐行压暗」那样发灰发白。
     */
    progressiveFade: Boolean = false,
    /** [progressiveFade] 模式下，从容器高度的哪个比例开始过渡（0..1，越小过渡越长）。 */
    progressiveFadeStart: Float = 0.5f,
    /**
     * 整页氛围色（详情页 / 首页 wash 用）。
     *
     * 详情图提出来的主色：详情页把整页滚动内容的纯白 / 纯黑底换成这个颜色
     * 压出来的 wash（见 [ambientWashBrush]），图下沿的过渡也收进 wash 而
     * 不是纯色页面底色。首页 hero（progressiveFade）传当前条目的氛围色后，
     * 渐隐终点 = wash(0.5) 合成色，与首页 wash 层顶同值直连（消 hero 下沿白
     * band）。null = 没有氛围色（无图条目），回页面
     * 底色旧行为。
     */
    ambient: Color? = null,
) {
    if (progressiveFade) {
        ProgressiveFadeBackdrop(path, modifier, progressiveFadeStart, ambient)
        return
    }

    val repo = LocalRepo.current
    val p = DvTheme.palette
    // 换图时不先清空：轮播切到下一张、新图还没解码好时，继续画上一张，
    // 避免中间闪一帧纯底色（那也是一处「突然变了」）。图加载失败就停在上一张。
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    // 图按宽度铺满后的下沿（相对容器高度），压暗层按它收高度。
    var imageBottomRatio by remember(path) { mutableStateOf(0f) }
    // 图的逐行平均色（16 行）。底边过渡的每一档都用「图上同一行的颜色」当
    // 目标色：不是把图淡到一个中间色（那必然经过一段灰），而是让图在自己原
    // 来的颜色上越压越暗。颜色逐行对得上，就看不出过渡从哪一行开始。
    var profile by remember { mutableStateOf<List<Color>>(emptyList()) }

    // 容器照旧铺自己的底色（旧行为）：位图解码后按容器几何铺满、
    // 整块盖住，这层底色只在解码完成前的首帧可见——没有它，首页 hero 首帧
    // 会透页面底色（一瞬透底），也是一处「突然变了」。
    BoxWithConstraints(modifier.background(p.surfaceAlt)) {
        val widthPx = constraints.maxWidth
        val heightPx = constraints.maxHeight
        val density = LocalDensity.current

        // 统一换算成「相对容器高度」的比例：清晰层和模糊层都按同一个坐标混合。
        val startRatio = if (blurStartDp != Dp.Unspecified && heightPx > 0) {
            with(density) { blurStartDp.toPx() } / heightPx
        } else {
            blurStart
        }.coerceIn(0f, 0.98f)
        val endRatio = if (blurEndDp != Dp.Unspecified && heightPx > 0) {
            with(density) { blurEndDp.toPx() } / heightPx
        } else {
            blurEnd
        }.coerceIn(startRatio + 0.01f, 1f)

        LaunchedEffect(path, widthPx, heightPx, startRatio, endRatio, fitWhole) {
            // 取图按 2 倍显示宽（上限 1600）：服务端缩放后再下载，解码按它采样。
            val raw = path?.let { repo.bitmap(it, heroFetchWidthPx(widthPx)) }
                ?: return@LaunchedEffect
            if (widthPx <= 0 || heightPx <= 0) return@LaunchedEffect
            val fitPx = widthPx.toFloat() * raw.height / raw.width
            imageBottomRatio = (fitPx / heightPx).coerceIn(0.05f, 1f)
            val built = withContext(Dispatchers.Default) {
                makeBackdrop(raw, widthPx, heightPx, startRatio, endRatio, fitWhole)
            }
            image = built.bitmap
            profile = built.profile
        }

        image?.let {
            Image(
                bitmap = it,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                // 位图已经按容器比例裁好，直接拉伸填满，不能再 Crop 一次（会把渐变位置弄错）。
                contentScale = ContentScale.FillBounds,
            )
        }

        // 压暗：顶部给返回按钮，中段给白字，底部继续加深。
        // 浅色主题也一样——剧照本身要保持原样（用户要的是「图别被遮」），
        // 变浅只发生在图的下方，靠下面那层「底边淡到页面底色」完成。
        Box(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(imageBottomRatio.coerceAtLeast(0.08f))
                .background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.30f),
                        0.22f to Color.Black.copy(alpha = 0.10f),
                        0.60f to Color.Black.copy(alpha = 0.12f),
                        1f to Color.Black.copy(alpha = 0.16f),
                    ),
                ),
        )

        // 底边：用图自己的逐行颜色把它一段段压暗，最后收进整页氛围 wash。
        //
        // 关键在「目标色 = 图上同一行的颜色」。如果目标是一个固定的中间色
        // （平均色、灰、背景色），亮图和目标色之间必然经过一段既不亮也不黑
        // 的灰色，那就是肉眼看到的「突然变了」。逐行取色时，每一行只是比它
        // 自己暗一点，色相一路不断，直到最后几行才换成 wash 色。
        //
        // 有氛围色时收进 wash：过渡段终点是 wash 在该位置的合成
        // 色，过渡带以下直接延续 wash 的渐变（不再收成纯色页面底色），氛围
        // 色一路铺到滚动内容底部。没有氛围色时回旧行为：收到页面底色。
        //
        // 按 dp 定位，两个主题用同一套位置，换主题时过渡带不会上下跳。
        val byDp = fadeStartDp != Dp.Unspecified && fadeEndDp != Dp.Unspecified
        val fadeStartRatio = if (byDp) {
            with(density) { fadeStartDp.toPx() } / heightPx
        } else {
            bottomFadeStart
        }.coerceIn(0f, 0.96f)
        val fadeEndRatio = if (byDp) {
            with(density) { fadeEndDp.toPx() } / heightPx
        } else {
            (fadeStartRatio + (1f - fadeStartRatio) * 0.94f)
        }.coerceIn(fadeStartRatio + 0.02f, 1f)
        // 前 62% 的过渡段是「图 → 压暗的图」，剩下的是「压暗的图 → wash 色」。
        val glowEnd = fadeStartRatio + (fadeEndRatio - fadeStartRatio) * 0.62f
        // 位置 r 处的过渡目标色：有氛围色取 wash 合成色，否则页面底色。
        val fadeTo: (Float) -> Color = if (ambient != null) {
            { r -> ambientWashColor(p.background, ambient, p.isDark, r) }
        } else {
            { p.background }
        }

        val prof = profile
        if (prof.isNotEmpty()) {
            // 换色目标：深色往黑压，浅色往白提。再随过渡进度加深，避免在
            // 过渡起点就整块变暗（那样也会跳一下）。
            fun darken(c: Color, t: Float): Color {
                val k = if (p.isDark) 0.24f + 0.42f * t else 0.22f + 0.46f * t
                return lerpColor(c, if (p.isDark) Color.Black else Color.White, k)
            }
            val steps = 16
            val stops = ArrayList<Pair<Float, Color>>(steps * 2 + 6)
            stops += 0f to Color.Transparent
            stops += fadeStartRatio to Color.Transparent
            for (i in 1..steps) {
                val t = i / steps.toFloat()
                val y = fadeStartRatio + (glowEnd - fadeStartRatio) * t
                val ease = t * t * (3f - 2f * t)
                stops += y to darken(profileAt(prof, y), t).copy(alpha = ease)
            }
            // 第二段：颜色本身从「最后一行压暗后的图色」插值到 wash 合成色，
            // alpha 始终是 1，所以没有第二道 alpha 台阶。
            val tail = darken(profileAt(prof, glowEnd), 1f)
            for (i in 1..steps) {
                val t = i / steps.toFloat()
                val y = glowEnd + (fadeEndRatio - glowEnd) * t
                val ease = t * t * (3f - 2f * t)
                stops += y to lerpColor(tail, fadeTo(fadeEndRatio), ease)
            }
            // 过渡带以下：不收纯色，延续整页 wash 的渐变（与外层 wash 同一条
            // alpha 曲线），氛围色铺满整个滚动区。wash 在 0.5 处有拐点，
            // 过渡带没到 0.5 就把拐点补进 stops，保证逐段线性一致。
            if (fadeEndRatio < 0.999f) {
                if (ambient != null && fadeEndRatio < 0.5f) {
                    stops += 0.5f to fadeTo(0.5f)
                }
                stops += 1f to fadeTo(1f)
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Brush.verticalGradient(*stops.toTypedArray())),
            )
        }
    }
}

/**
 * 首页 hero 用的「上清下模糊 + 渐隐到页面底色」，按容器**填满**裁切（cover）。
 *
 * 和 [progressiveFadeImage] 同一套双渐变（模糊 smoothstep + 透明 smoothstep），
 * 区别只在于取图方式：这里用 [scaleCover] 把图铺满整个容器（首页 hero 是固定
 * 高度的大图，不能像详情页那样按图片比例留白），所以宽高比不匹配时左右会裁掉
 * 一点。过渡段从容器高度的 `fadeStart` 开始，到容器底边 alpha 归零、完全变成
 * [pageColor]，和下面列表的底色正好接上。
 *
 * @param fadeStart 从容器高度的哪个比例开始过渡（0..1）
 */
private fun progressiveFadeCover(
    src: Bitmap,
    targetW: Int,
    targetH: Int,
    fadeStart: Float,
    pageColor: Color,
): Bitmap {
    if (targetW <= 0 || targetH <= 0) return src

    // 到屏幕宽度就够（再大是白占内存），和 makeBackdrop 一致。
    val w = min(targetW, 720).coerceAtLeast(1)
    val h = (w.toFloat() * targetH / targetW).roundToInt().coerceAtLeast(1)

    val cover = scaleCover(src, w, h)
    val blurred = blur(cover, w, h)
    val sharpPx = IntArray(w * h)
    val blurPx = IntArray(w * h)
    cover.getPixels(sharpPx, 0, w, 0, 0, w, h)
    blurred.getPixels(blurPx, 0, w, 0, 0, w, h)
    cover.recycle()
    blurred.recycle()

    val bgR = (pageColor.red * 255f).roundToInt().coerceIn(0, 255)
    val bgG = (pageColor.green * 255f).roundToInt().coerceIn(0, 255)
    val bgB = (pageColor.blue * 255f).roundToInt().coerceIn(0, 255)

    val startY = (h * fadeStart.coerceIn(0f, 0.95f)).toInt().coerceIn(0, h - 1)
    val fadeRows = (h - startY).coerceAtLeast(1)

    val out = IntArray(w * h)
    for (y in 0 until h) {
        val row = y * w
        if (y < startY) {
            System.arraycopy(sharpPx, row, out, row, w)
            continue
        }
        val t = (y - startY).toFloat() / fadeRows
        // 模糊与透明都用 smoothstep：前半段保持清晰，越靠下糊得越快、越透。
        val k = t * t * (3f - 2f * t)
        val alpha = 1f - k
        for (x in 0 until w) {
            val s = sharpPx[row + x]
            val b = blurPx[row + x]
            // 同一位置：清晰 → 模糊（构图不变，只是失去细节）。
            var r = ((s shr 16) and 0xFF) + ((((b shr 16) and 0xFF) - ((s shr 16) and 0xFF)) * k).toInt()
            var g = ((s shr 8) and 0xFF) + ((((b shr 8) and 0xFF) - ((s shr 8) and 0xFF)) * k).toInt()
            var bl = (s and 0xFF) + (((b and 0xFF) - (s and 0xFF)) * k).toInt()
            // 再按 alpha 混到页面底色：底边 alpha=0，等于完全变成底色。
            r = (r * alpha + bgR * (1f - alpha)).toInt().coerceIn(0, 255)
            g = (g * alpha + bgG * (1f - alpha)).toInt().coerceIn(0, 255)
            bl = (bl * alpha + bgB * (1f - alpha)).toInt().coerceIn(0, 255)
            out[row + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
        }
    }
    return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
}

/**
 * 首页 hero 的渐进式背景：一张位图（上清下模糊 + 渐隐到页面底色），满铺容器。
 *
 * 顶部只压一点点暗，给返回键 / 源名（白字）留对比，图整体不动。文字由调用方
 * 直接叠在这张图上。
 */
@Composable
private fun ProgressiveFadeBackdrop(
    path: String?,
    modifier: Modifier,
    fadeStart: Float,
    // 氛围色（首页 wash 用）：渐隐终点收进 wash 合成色
    // 而不是页面底色——image→wash 直连、无白 band。null = 回页面底色（无图兜底）。
    ambient: Color? = null,
) {
    val repo = LocalRepo.current
    val p = DvTheme.palette
    // 换图时不先清空：轮播切下一张、新图还没解码好时继续画上一张，避免闪一下底色。
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    // 渐隐终点 = wash 曲线 0.5 处合成色（与外层 wash 层顶同值，C0 连续零缝）。
    val pageColor = ambient?.let { ambientWashColor(p.background, it, p.isDark, 0.5f) }
        ?: p.background

    BoxWithConstraints(modifier.background(p.background)) {
        val widthPx = constraints.maxWidth
        val heightPx = constraints.maxHeight
        LaunchedEffect(path, widthPx, heightPx, pageColor) {
            if (widthPx <= 0 || heightPx <= 0) return@LaunchedEffect
            // 先查成品缓存：命中就不必再取原图 / 解码（卡片会把 32 MB 原图缓存
            // 冲刷掉，滚回顶部时 hero 原图往往已经不在了）。
            val key = "$path|${widthPx}x$heightPx|$fadeStart|${pageColor.value}"
            fadeImages.get(key)?.let { cached ->
                image = cached
                return@LaunchedEffect
            }
            // 取图按 2 倍显示宽（上限 1600）：服务端缩放后再下载；合成输出
            // 另有 720 上限，宽出来的部分在合成时降采样，画面更扎实。
            val raw = path?.let { repo.bitmap(it, heroFetchWidthPx(widthPx)) }
                ?: return@LaunchedEffect
            val built = withContext(Dispatchers.Default) {
                progressiveFadeCover(raw, widthPx, heightPx, fadeStart, pageColor)
                    .asImageBitmap()
            }
            fadeImages.put(key, built)
            image = built
        }

        image?.let {
            Image(
                bitmap = it,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.FillBounds,
            )
        }

        // 顶部轻压暗：白箭头 / 源名压在亮剧照上也能看清，图本身亮度不动。
        Box(
            Modifier
                .fillMaxWidth()
                .height(120.dp)
                .background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.22f),
                        1f to Color.Black.copy(alpha = 0f),
                    ),
                ),
        )
    }
}

/**
 * 详情页（手机）整页背景（CapyPlayer 方向）：一张**预合成
 * 位图**当整个滚动内容的背景——顶部清晰海报**随内容上移**（正常活动页行为，
 * 不再 viewport 固定）；视口 50%→72% 之间 smoothstep 把清晰像素溶进**均匀
 * dominant color wash**（单一 ramp、无层缝无跳变，对齐 liquid_glass_widgets
 * ProgressiveBlur 的口径：band-free）；wash 一直延续到滚动内容底部。wash =
 * 整图取色压页面底色（[AmbientColor.kt] 主色 + [ambientWashAlpha]），颜色跟
 * 影片主色走、均匀干净微暗（例 Recep Ivedik 8 → 深红 wash、
 * 超级倒霉日 → 深绿 wash；不是糊图下沿拉伸）。wash alpha 按**绝对内容位置**
 * （视口锚定，[WASH_VIEWPORT_SPAN]）走一档、以下平在底档色——不按内容高度
 * 比例，位图与下方渐变层才是同一函数、接缝无缝。
 *
 * 再叠一层**保色相低 alpha scrim**（按视口像素锚定的多 stop：顶 0.12、文字带
 * 0.34、下半回落 0.18~0.16）：亮海报白字靠文字带那一段局域补暗压得住（口径同
 * liquid_glass_widgets 0.17.0 changelog 的 shape-matched color pad behind the
 * glass），不回全页重黑蒙版、不加结构边。无图条目由调用方不画这层，回页面
 * 纯色底。
 */
@Composable
fun PosterFieldBackdrop(
    path: String?,
    modifier: Modifier = Modifier,
    /** 滚动内容高度（px）；0 = 还没量到，不画。 */
    contentHeight: Int,
    /** 视口高度（px），融合带按首屏定位。 */
    viewHeight: Int,
    /**
     * 取图回调（发现页外部资料页注入 TMDB / 豆瓣图）；null = 走 core repo
     * （媒体库条目）。取色 / wash / 预合成链路共用，只有「图从哪来」不同。
     */
    loader: BitmapLoader? = null,
) {
    val repo = LocalRepo.current
    val p = DvTheme.palette
    BoxWithConstraints(modifier) {
        val widthPx = constraints.maxWidth
        // 场分**落定层**（最后完整上屏的一张）与**淡入层**（新图，整层交叉淡化
        // 淡入，口径对齐桌面 500ms）：换图时旧图保持到新图就绪，不清屏不闪白。
        // 两层都不挂键、由下面的效果写入——挂键重建 field 即清屏
        // 再重画，真机上看就是「背景加载两次 / 闪一下」（闪烁修复不回退）。
        // 淡化途中有更新的请求接管时，旧淡入层直接丢弃、从头再淡（落定层
        // 始终保持在屏）。
        // 合成时的高**只取一次**：contentHeight 是分步量出的（文字排版
        // 0→1344→1642），挂进 effect 键每步都重合成——旧场被 FillBounds
        // 拉到新高的那几帧在真机上就是「拉伸一下又变回去」。
        // 键只 watch「高度到没到」，之后内容长高由位图下方的 wash 渐变层补
        // （渐变拉伸无感），位图一次成型、无拉伸瞬态。
        var settledField by remember { mutableStateOf<ImageBitmap?>(null) }
        var settledAmbient by remember { mutableStateOf<Color?>(null) }
        var incomingField by remember { mutableStateOf<ImageBitmap?>(null) }
        var incomingAmbient by remember { mutableStateOf<Color?>(null) }
        // 背景图代号：每次新图请求递增；晚到的旧代号图直接丢弃（快速连点季用，
        // 与 Windows _heroImageSeq / macOS backdropSeq 守卫同模式）。
        var loadSeq by remember { mutableIntStateOf(0) }
        val fade = remember { Animatable(0f) }

        LaunchedEffect(path, widthPx, contentHeight > 0) {
            if (path == null || widthPx <= 0 || contentHeight <= 0) return@LaunchedEffect
            val seq = ++loadSeq
            // 取图按 2 倍显示宽（上限 1600，与首页 hero 同口径）；合成宽必须
            // 等于容器宽，晚到的窄图先等比放大再合成（见下）。
            val raw = loader?.let { it(path, heroFetchWidthPx(widthPx)) }
                ?: repo.bitmap(path, heroFetchWidthPx(widthPx))
            // 无图：两层都清，回暗纯色底（无图兜底零变动）。
            if (raw == null) {
                settledField = null
                settledAmbient = null
                incomingField = null
                incomingAmbient = null
                return@LaunchedEffect
            }
            // 合成宽必须等于容器宽：预合成位图最后被 FillBounds 拉伸到
            // widthPx × contentHeight，y 方向比例是 1:1，x 方向若合成宽 <
            // 容器宽就会**只横拉**（注入 loader 给的图比容器窄时实测横拉
            // 1.44 倍、人物横胖）。窄于容器宽的先等比放大到
            // 容器宽再合成；库条目 repo 解到请求宽、多数恰好相等走捷径。
            val compSrc = if (raw.width == widthPx) {
                raw
            } else {
                val h = (raw.height.toLong() * widthPx / raw.width).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(raw, widthPx, h, true)
            }
            val sampled = withContext(Dispatchers.Default) { sampleAmbientColor(raw) }
            val ambient = ambientCache.get(path) ?: sampled
            if (sampled != null) ambientCache.put(path, sampled)
            // 手机场**主题无关**：浅色主题可以是淡 wash + 深字，
            // 但这里恒白字 ⇒ 场必须两主题都保持微暗托得住白字，
            // 否则浅色下 ambient 压浅底 = 淡粉 wash + 白字读不出。浅色也压暗底
            // 合成（wash alpha 走深档），只有外层 nav / 系统 chrome 跟浅色。
            val fieldBase = if (p.isDark) p.background else fieldBaseDark
            val composed = withContext(Dispatchers.Default) {
                posterField(compSrc, widthPx, contentHeight, viewHeight, ambient, true, fieldBase)
                    .asImageBitmap()
            }
            if (compSrc !== raw) compSrc.recycle()
            // 代号守卫：快速连点季时旧季的晚到图直接丢弃，画面只认最新一次请求。
            if (seq != loadSeq) {
                Log.i(TAG_DETAIL_BG, "detail bg stale seq=$seq cur=$loadSeq path=$path")
                return@LaunchedEffect
            }
            if (settledField == null) {
                // 首张图（没有旧图可保持）：直接落定层。
                settledField = composed
                settledAmbient = ambient
                Log.i(TAG_DETAIL_BG, "detail bg settled seq=$seq path=$path")
            } else {
                // 旧图保持到此刻：新图作淡入层整层淡入（wash 与图同源取样，
                // 随层一起淡）；淡入完成落回落定层（见下面的淡化效果）。
                incomingField = composed
                incomingAmbient = ambient
                Log.i(TAG_DETAIL_BG, "detail bg incoming seq=$seq path=$path")
            }
        }

        // 交叉淡化：淡入层 0→1（[DetailFieldFadeMillis]，桌面同口径）。更新的
        // 请求已把淡入层换掉时不落定——由新一轮淡化自己收尾。
        LaunchedEffect(incomingField) {
            val incoming = incomingField ?: return@LaunchedEffect
            fade.snapTo(0f)
            fade.animateTo(1f, tween(durationMillis = DetailFieldFadeMillis))
            if (incomingField === incoming) {
                settledField = incoming
                settledAmbient = incomingAmbient
                incomingField = null
                incomingAmbient = null
                Log.i(TAG_DETAIL_BG, "detail bg fade settled")
            }
        }
        Box(Modifier.fillMaxSize().clipToBounds()) {
            // 落定层（旧图）：保持到新图就绪，不清屏。
            PosterFieldUnit(settledField, settledAmbient, contentHeight, viewHeight)
            // 淡入层：整层（位图 + wash 渐变）一起淡入，旧图在下保持到此刻。
            // alpha 走 graphicsLayer：只失活绘制层，不重组子树。
            incomingField?.let { incoming ->
                Box(
                    Modifier
                        .matchParentSize()
                        .graphicsLayer { alpha = fade.value },
                ) {
                    PosterFieldUnit(incoming, incomingAmbient, contentHeight, viewHeight)
                }
            }
        }
        // 保色相低 alpha scrim，按**视口像素**锚定（背景随内容滚、scrim 也
        // 随内容滚，相对几何固定）。口径对齐 liquid_glass_widgets 的 clear
        // glass：材质本身不给照片盖全局 tint / 压暗（糊场 V≈170-225
        // 透亮、几乎无压暗），文字对比靠**独立合成的局域色 pad**（同库 0.17.0
        // changelog：shape-matched color pad behind the glass）——即只有文字带
        // （视口 52% 处 0.34）局域补暗，顶 0.12 给返回键垫底，文字带以下回落
        // 0.18 → 0.16 让糊场保持透亮带色（浅色主题文字随亮度变深字，
        // 我们恒白字，下半留这点底）。stops 全按 contentHeight 折算、
        // 平滑无结构边。
        val ch = contentHeight.toFloat().coerceAtLeast(1f)
        val vh = viewHeight.toFloat()
        fun stop(px: Float) = (px / ch).coerceIn(0f, 1f)
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.12f),
                        stop(vh * 0.30f) to Color.Black.copy(alpha = 0.16f),
                        stop(vh * 0.52f) to Color.Black.copy(alpha = 0.34f),
                        stop(vh * 0.75f) to Color.Black.copy(alpha = 0.18f),
                        1f to Color.Black.copy(alpha = 0.16f),
                    ),
                ),
        )
    }
}

/**
 * 一层背景场：预合成位图（清晰顶 1:1 顶对齐）+ 位图下沿的 wash 渐变层。
 * 交叉淡化的落定层与淡入层各是一层 [PosterFieldUnit]，整层一起参与淡入。
 */
@Composable
private fun PosterFieldUnit(
    field: ImageBitmap?,
    fieldAmbient: Color?,
    contentHeight: Int,
    viewHeight: Int,
) {
    val p = DvTheme.palette
    // 位图 **1:1 顶对齐** 画（不 FillBounds 拉伸），位图下沿之后由 wash
    // 渐变层接手（渐变拉伸无感、无拉伸瞬态）；clipToBounds 防内容比位图
    // 矮时溢出。
    Column(Modifier.fillMaxSize().clipToBounds()) {
        field?.let { ib ->
            Image(
                bitmap = ib,
                contentDescription = null,
                contentScale = ContentScale.None,
            )
        }
        // 渐变层与位图内逐行取色**同一函数、同一坐标**：wash 色只取决于
        // 绝对内容位置（视口锚定），渐变层顶（位图底沿）的颜色与位图底行
        // 逐值相等——内容再长高也没有接缝。wash alpha 是分段
        // 线性，取两端点 + 拐点（拐点落在渐变层内才需要）即精确还原。
        val hPx = field?.height ?: 0
        val chPx = contentHeight.toFloat().coerceAtLeast(1f)
        val spanPx = (viewHeight * WASH_VIEWPORT_SPAN).toFloat().coerceAtLeast(1f)
        val base = if (p.isDark) p.background else fieldBaseDark
        fun washAt(yPx: Float): Color =
            fieldAmbient?.let { ambientWashColor(base, it, true, yPx / spanPx) } ?: base
        val stops = ArrayList<Pair<Float, Color>>()
        stops.add(0f to washAt((hPx - 1f).coerceAtLeast(0f)))
        val kneePx = spanPx * 0.5f
        if (fieldAmbient != null && hPx < kneePx && kneePx < chPx) {
            val rest = (chPx - hPx).coerceAtLeast(0.001f)
            stops.add(((kneePx - hPx) / rest).coerceIn(0f, 1f) to washAt(kneePx))
        }
        stops.add(1f to washAt((chPx - 1f).coerceAtLeast(0f)))
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                // 无图（还在取图 / 取图失败）时留空：让调用方的常驻渐变底透出来。
                // 以前这里铺近黑底色，详情位图未解出前会把上方加载渐变盖成大黑块。
                .then(
                    if (field == null) {
                        Modifier
                    } else {
                        Modifier.background(Brush.verticalGradient(*stops.toTypedArray()))
                    },
                ),
        )
    }
}

/**
 * 详情页背景位图：清晰顶 + 融合带 + **dominant color wash** 延续，一张合成完。
 *
 * [fitH] 行以内是清晰图；[rampStart]→[rampEnd]（视口比例定位）smoothstep 把
 * 清晰像素溶进均匀 wash；[rampStart] 以下到 [contentH] 是纯 wash。wash =
 * [AmbientColor.kt] 的整图主色（32×32 取样、均值提亮、发灰借最饱和点、饱和
 * ×2、亮度封顶 0.60）压页面底色、alpha 随**绝对内容位置**走（视口锚定，
 * [WASH_VIEWPORT_SPAN] + [ambientWashAlpha]）——
 * 颜色跟影片主色走、均匀干净微暗。口径例（Recep Ivedik 8
 * 红衬衫海报 → 深红 wash H8-9 S0.56-0.68 V31-72；超级倒霉日 → 深绿 wash）：
 * 参考 wash 不是糊图下沿拉伸（超级倒霉日海报下沿是亮街景、wash 却深绿），是
 * 整图取色 + 压暗（Spotify 式）；定量核过现有 ambient 机制在 alpha 0.40→0.255
 * 下的合成色与参考 wash 几乎逐值对上。无图 / 取色失败 wash 退化为页面底色。
 */
private fun posterField(
    src: Bitmap,
    w: Int,
    contentH: Int,
    viewH: Int,
    ambient: Color?,
    isDark: Boolean,
    background: Color,
): Bitmap {
    val fitH = (src.height.toFloat() * w / src.width).roundToInt().coerceAtLeast(1)
    val fit = Bitmap.createScaledBitmap(src, w, fitH, true)
    val topH = min(fitH, contentH)
    val out = IntArray(w * contentH)
    // 融合带口径：清晰区保持到视口 50%，50%→72% 宽 smoothstep 溶进
    // wash（清晰区约到 55~60%、融合带占 15~20% 屏高）。
    // 图高不足时（横 fanart 兜底等）整条带子上移落进图内：否则 rampStart 超出
    // fitH 会让融合带整条跳过、图底硬切进 wash（真机实测过这条缝）。
    val wantStart = (viewH * 0.50f).roundToInt().coerceIn(0, contentH)
    val rampRows = ((viewH * 0.72f).roundToInt() - wantStart).coerceAtLeast(1)
    val rampStart =
        if (fitH < wantStart + rampRows) (fitH - rampRows).coerceAtLeast(0) else wantStart
    // 两次 coerce 拆开写：coerceIn(min, max) 在 min > max 时直接抛
    // IllegalArgumentException，旧写法隐式依赖外层 Box 的 heightIn(min = 窗口高)
    // （DetailScreen）保证 contentH ≥ viewH > rampStart+1 才不踩空范围；拆开后
    // 上界即便跌破下界也只是退化成合法退化范围，不崩。
    val rampEnd = (rampStart + rampRows).coerceAtMost(contentH)
    val fitPx = IntArray(w * topH)
    fit.getPixels(fitPx, 0, w, 0, 0, w, topH)
    // 逐行 wash 色：ambient 主色压页面底色。位置按**绝对内容位置**（视口高度
    // 锚定，见 [WASH_VIEWPORT_SPAN]）取样，不按内容高度比例——位图合成后内容
    // 还会长高（资源 / 演职人员分栏异步到达），按比例取样会让位图底行与下方
    // 渐变层起点色差出一条分割线；绝对锚定后两者是同一函数，永无缝。
    // alpha 曲线自带 [0,1] 夹取：超过锚定高度平在底档色。
    val spanPx = (viewH * WASH_VIEWPORT_SPAN).toFloat().coerceAtLeast(1f)
    val washPx = IntArray(contentH) { y ->
        val c = ambient?.let { ambientWashColor(background, it, isDark, y / spanPx) }
            ?: background
        colorToArgb(c)
    }
    for (y in 0 until topH) {
        val row = y * w
        if (y < rampStart) {
            System.arraycopy(fitPx, row, out, row, w)
        } else {
            val tt = ((y - rampStart).toFloat() / rampRows).coerceIn(0f, 1f)
            val k = tt * tt * (3f - 2f * tt)
            val wash = washPx[y]
            for (x in 0 until w) out[row + x] = blendPx(fitPx[row + x], wash, k)
        }
    }
    if (fitH < contentH) {
        // 逐行填 washPx[y]：wash alpha 随内容位置走，整段取 washPx[contentH-1]
        // 会在 fitH 交界留一条单行色阶。
        val row = IntArray(w)
        for (y in fitH until contentH) {
            row.fill(washPx[y])
            System.arraycopy(row, 0, out, y * w, w)
        }
    }
    // 合成宽等于解码宽（raw.width 口径）时 createScaledBitmap 走同尺寸捷径
    // **直接返回 src 本身**，这里不能 recycle——repo 缓存 / 其他调用方还持有
    // 同一实例，回收后下一次重合成（contentHeight 二次测量触发）会在回收位
    // 图上踩 native assert（copyColorSpace 崩溃，真机实测）。
    if (fit !== src) fit.recycle()
    return Bitmap.createBitmap(out, w, contentH, Bitmap.Config.ARGB_8888)
}

/**
 *  wash alpha 一档走完所需的视口高度倍数：内容前这么多倍视口高度内
 *  走完一档 wash alpha（深色 40% → 30% → 25.5%，见 [ambientWashAlpha]），以下
 *  平在底档色。
 *
 *  旧口径按**内容高度比例**取样 wash：预合成位图按合成那一刻的内容高铺 wash，
 *  可内容随后还在长高（选集 / 资源 / 演职人员分栏异步到达），位图底行已是
 *  wash(1.0)、下方渐变层起点却是 wash(t0<1)——两段色差就是「资源 / 演职人员
 *  之间那条横向分割线」。改按**绝对位置**（视口高度）锚定后，位图每一行的颜色
 *  只取决于它自己的位置、与内容总高无关，下方渐变层用同一函数在同一位置接手，
 *  接缝两侧颜色逐值相等，内容再怎么长高都无缝。wash 曲线尾段本来就近平
 *  （30% → 25.5%），锚定后观感与旧口径差异极小。
 */
private const val WASH_VIEWPORT_SPAN = 2.0f

/**
 * 手机场暗底色：与深色主题页面底色同值（真机采样 #05070C）。浅色主题下 wash
 * 也压在这个暗底上合成——场主题无关、两主题都微暗，恒白字才读得住。
 */
private val fieldBaseDark = Color(0xFF05070C)

/** Compose [Color] → ARGB int（alpha 恒 255），给逐像素合成用。 */
private fun colorToArgb(c: Color): Int =
    (0xFF shl 24) or
        ((c.red * 255f + 0.5f).toInt().coerceIn(0, 255) shl 16) or
        ((c.green * 255f + 0.5f).toInt().coerceIn(0, 255) shl 8) or
        (c.blue * 255f + 0.5f).toInt().coerceIn(0, 255)

/**
 * 把源图铺成容器大小，上半清晰、下半模糊。
 *
 * 裁剪以顶部对齐（不是居中）：手机上容器比图窄，居中会把顶部一起裁掉，
 * 看着像「图上少了一块」。
 */
private class BuiltBackdrop(
    val bitmap: ImageBitmap,
    /** 逐行平均色，索引 0 在顶部、最后一项在底部。 */
    val profile: List<Color>,
)

private fun makeBackdrop(
    src: Bitmap,
    targetW: Int,
    targetH: Int,
    blurStart: Float,
    blurEnd: Float,
    fitWhole: Boolean,
): BuiltBackdrop {
    if (targetW <= 0 || targetH <= 0) {
        return BuiltBackdrop(src.asImageBitmap(), rowProfile(src))
    }

    // 到屏幕宽度就够了（再大是白占内存）。
    val baseW = min(targetW, 720).coerceAtLeast(1)
    val baseH = (baseW.toFloat() * targetH / targetW).roundToInt().coerceAtLeast(1)

    val cover = scaleCover(src, baseW, baseH)
    // 剖面要按容器几何（cover 裁过的那张）取样，才能和屏幕上的行一一对应。
    val profile = rowProfile(cover)
    if (!fitWhole) {
        val bg = blur(cover, baseW, baseH)
        val mixed = mixRows(cover, bg, baseW, baseH, blurStart, blurEnd)
        // 中间图用完就放：一台 2G 内存的机器上，几张整屏位图叠在一起很容易 OOM。
        cover.recycle()
        bg.recycle()
        return BuiltBackdrop(mixed.asImageBitmap(), profile)
    }
    cover.recycle()

    // 完整图：宽度铺满，高度按原图比例。它下面接的不是「另一套裁切」，
    // 而是**同一张图**本身：整张图竖直铺满容器、再重度糊掉，当成氛围色。
    //
    // 照 macOS `DetailPage.backdrop` 的思路（清晰层和模糊层同源、同几何），
    // 这里也保证两层在同一像素位置对得上：图片下半段把清晰图渐变到模糊层，
    // 到图片底边时 100% 是模糊层那一行的颜色，下面的延伸从同一行接着往下画，
    // 所以交界处既不变色也不跳，看不到「两张图」。
    val fitH = (src.height.toFloat() * baseW / src.width).roundToInt().coerceIn(1, baseH)
    if (fitH >= baseH) {
        // 图本来就比容器还高（竖版海报）：直接走 cover 那套。
        val coverFull = scaleCover(src, baseW, baseH)
        val bg = blur(coverFull, baseW, baseH)
        val mixed = mixRows(coverFull, bg, baseW, baseH, blurStart, blurEnd)
        coverFull.recycle()
        bg.recycle()
        return BuiltBackdrop(mixed.asImageBitmap(), profile)
    }
    val fit = Bitmap.createScaledBitmap(src, baseW, fitH, true)
    val ambient = ambientBlur(fit, baseW, baseH)
    val mixed = fitThenAmbient(fit, ambient, baseW, baseH, blurStart)
    fit.recycle()
    ambient.recycle()
    return BuiltBackdrop(mixed.asImageBitmap(), profile)
}

/**
 * 整张图竖直铺满容器后重度模糊：只剩这张图的颜色分布，没有任何轮廓。
 * 缩到 20 像素宽再放大，等于一个超大的双线性采样。
 */
private fun ambientBlur(fit: Bitmap, w: Int, h: Int): Bitmap {
    // 取「图的下沿那一行」往下延伸，而不是把整张图拉长（拉长会变成第二张脸），
    // 也不是取**原图**的底边（原图底边和上面已经糊掉的下沿色调对不上，
    // 中间会浮出一条橙红色的带子）。
    //
    // 所以先按同一几何糊一遍，再取这条模糊图的底边（约 22%）纵向拉伸：
    // 颜色和模糊程度都和上面的交界行一致，接缝就看不出来了。
    val band = if (fit.height > 12) {
        val blurredFit = blur(fit, w, fit.height)
        val bandH = (fit.height * 0.22f).roundToInt().coerceIn(1, fit.height)
        val sliced = Bitmap.createBitmap(
            blurredFit, 0, fit.height - bandH, w, bandH,
        )
        blurredFit.recycle()
        sliced
    } else {
        null
    }
    val stretched = Bitmap.createScaledBitmap(band ?: fit, w, h, true)
    band?.recycle()
    val smallW = min(12, w)
    val smallH = (h.toFloat() * smallW / w).roundToInt().coerceAtLeast(1)
    val small = Bitmap.createScaledBitmap(stretched, smallW, smallH, true)
    stretched.recycle()
    val px = IntArray(smallW * smallH)
    small.getPixels(px, 0, smallW, 0, 0, smallW, smallH)
    val tmp = IntArray(smallW * smallH)
    val out = IntArray(smallW * smallH)
    blurAxis(px, tmp, smallW, smallH, radius = 2, horizontal = true)
    blurAxis(tmp, out, smallW, smallH, radius = 2, horizontal = false)
    val blurred = Bitmap.createBitmap(out, smallW, smallH, Bitmap.Config.ARGB_8888)
    val scaled = Bitmap.createScaledBitmap(blurred, w, h, true)
    small.recycle()
    blurred.recycle()
    return scaled
}

/**
 * 上部贴清晰图，下部贴 [ambient]；图片从 [blurStart] 开始渐变到 [ambient] 上同一
 * 位置的像素，所以两张图在拼接处颜色完全相同（看不到接缝）。
 */

private fun fitThenAmbient(
    fit: Bitmap,
    ambient: Bitmap,
    w: Int,
    h: Int,
    blurStart: Float,
): Bitmap {
    val fitH = min(fit.height, h)
    val out = IntArray(w * h)
    val ambPx = IntArray(w * h)
    ambient.getPixels(ambPx, 0, w, 0, 0, w, h)

    // 渐变区从 `blurStart` 开始（相对**容器**高度，和 cover 分支同一套坐标），
    // 越往下越糊；到图片底边 100% 是氛围色，下面的延伸从同一行接着画，
    // 所以交界处看不出来。
    //
    // 注意：起点可能落在图片外面。手机上清晰层只有「宽度铺满后的图高」（横图
    // 约 240dp），而模糊起点是按版式给的（演职人员那一带，560dp）。直接
    // coerceIn 到 fitH 会把渐变区间压成 0 长度，画面在图片底边一刀切开、
    // 看着像「突然就糊了」。这种情况退回到图片最后 40%，保证是渐过去的。
    val fadeStartRaw = (h * blurStart).toInt()
    val fadeStart = if (fadeStartRaw >= fitH) {
        (fitH * 0.6f).toInt()
    } else {
        fadeStartRaw.coerceIn(0, fitH)
    }
    val fadeRows = (fitH - fadeStart).coerceAtLeast(1)

    // 模糊层必须是「同一张图、同一个位置」的虚化版：渐过去只是变虚，
    // 构图一点不动。以前这里混的是 ambient（整图竖向拉伸），内容对不上，
    // 看着就像背景里还有第二张图。
    val blurred = blur(fit, w, fitH)
    val blurPx = IntArray(w * fitH)
    blurred.getPixels(blurPx, 0, w, 0, 0, w, fitH)
    blurred.recycle()

    for (y in 0 until fitH) {
        val row = y * w
        if (y < fadeStart) {
            fit.getPixels(out, row, w, 0, y, w, 1)
            continue
        }
        val t = (y - fadeStart).toFloat() / fadeRows
        val k = t * t * (3f - 2f * t)
        val sharp = IntArray(w)
        fit.getPixels(sharp, 0, w, 0, y, w, 1)
        for (x in 0 until w) out[row + x] = blendPx(sharp[x], blurPx[row + x], k)
    }
    for (y in fitH until h) {
        System.arraycopy(ambPx, y * w, out, y * w, w)
    }
    return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
}

private fun blendPx(from: Int, to: Int, k: Float): Int {
    val r = (((from shr 16) and 0xFF) * (1f - k) + ((to shr 16) and 0xFF) * k).toInt()
    val g = (((from shr 8) and 0xFF) * (1f - k) + ((to shr 8) and 0xFF) * k).toInt()
    val b = ((from and 0xFF) * (1f - k) + (to and 0xFF) * k).toInt()
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

/** center-crop（垂直方向贴顶）到目标尺寸。 */
private fun scaleCover(src: Bitmap, w: Int, h: Int): Bitmap {
    val scale = max(w.toFloat() / src.width, h.toFloat() / src.height)
    val cropW = (w / scale).roundToInt().coerceIn(1, src.width)
    val cropH = (h / scale).roundToInt().coerceIn(1, src.height)
    val cropX = ((src.width - cropW) / 2).coerceAtLeast(0)
    val cropY = 0
    val cropped = Bitmap.createBitmap(src, cropX, cropY, cropW, cropH)
    return Bitmap.createScaledBitmap(cropped, w, h, true)
}

/** 缩到 96 宽再盒式模糊，放大回来就是一团柔和的色块；要更糊就传更小的 [smallW]。 */
private fun blur(src: Bitmap, w: Int, h: Int, smallW: Int = 96): Bitmap {
    val sw = min(smallW, w)
    val smallH = (h.toFloat() * sw / w).roundToInt().coerceAtLeast(1)
    val small = Bitmap.createScaledBitmap(src, sw, smallH, true)
    val pixels = IntArray(sw * smallH)
    small.getPixels(pixels, 0, sw, 0, 0, sw, smallH)
    val temp = IntArray(sw * smallH)
    val blurredSmall = IntArray(sw * smallH)
    blurAxis(pixels, temp, sw, smallH, radius = 4, horizontal = true)
    blurAxis(temp, blurredSmall, sw, smallH, radius = 4, horizontal = false)
    return Bitmap
        .createBitmap(blurredSmall, sw, smallH, Bitmap.Config.ARGB_8888)
        .let { Bitmap.createScaledBitmap(it, w, h, true) }
}

/** 按行混合：`blurStart` 之前清晰，`blurEnd` 之后全糊，中间 smoothstep。 */
private fun mixRows(
    sharp: Bitmap,
    blurred: Bitmap,
    w: Int,
    h: Int,
    blurStart: Float,
    blurEnd: Float,
): Bitmap {
    val sharpPx = IntArray(w * h)
    sharp.getPixels(sharpPx, 0, w, 0, 0, w, h)
    val blurPx = IntArray(w * h)
    blurred.getPixels(blurPx, 0, w, 0, 0, w, h)

    val out = IntArray(w * h)
    for (y in 0 until h) {
        val t = ((y.toFloat() / h - blurStart) / (blurEnd - blurStart).coerceAtLeast(0.01f))
            .coerceIn(0f, 1f)
        if (t <= 0f) {
            System.arraycopy(sharpPx, y * w, out, y * w, w)
            continue
        }
        if (t >= 1f) {
            System.arraycopy(blurPx, y * w, out, y * w, w)
            continue
        }
        val k = t * t * (3f - 2f * t)
        val offset = y * w
        for (x in 0 until w) {
            val s = sharpPx[offset + x]
            val b = blurPx[offset + x]
            val a = (s ushr 24) + (((b ushr 24) - (s ushr 24)) * k).toInt()
            val r = ((s shr 16) and 0xFF) + ((((b shr 16) and 0xFF) - ((s shr 16) and 0xFF)) * k).toInt()
            val g = ((s shr 8) and 0xFF) + ((((b shr 8) and 0xFF) - ((s shr 8) and 0xFF)) * k).toInt()
            val bl = (s and 0xFF) + (((b and 0xFF) - (s and 0xFF)) * k).toInt()
            out[offset + x] = (a shl 24) or (r shl 16) or (g shl 8) or bl
        }
    }
    return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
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


/** 逐行平均色：缩到 8 x 16 再按行取平均，够用且很快。 */
private fun rowProfile(src: Bitmap, rows: Int = 16): List<Color> {
    val w = 8
    val small = Bitmap.createScaledBitmap(src, w, rows, true)
    val px = IntArray(w * rows)
    small.getPixels(px, 0, w, 0, 0, w, rows)
    small.recycle()
    return (0 until rows).map { y ->
        var r = 0
        var g = 0
        var b = 0
        for (x in 0 until w) {
            val c = px[y * w + x]
            r += (c shr 16) and 0xFF
            g += (c shr 8) and 0xFF
            b += c and 0xFF
        }
        Color(
            red = r.toFloat() / (w * 255f),
            green = g.toFloat() / (w * 255f),
            blue = b.toFloat() / (w * 255f),
            alpha = 1f,
        )
    }
}

/** 按容器高度比例取剖面里那一行的颜色（相邻两行线性插值）。 */
private fun profileAt(profile: List<Color>, ratio: Float): Color {
    if (profile.isEmpty()) return Color.Transparent
    val f = ratio.coerceIn(0f, 1f) * (profile.size - 1)
    val i = f.toInt().coerceIn(0, profile.size - 1)
    val j = (i + 1).coerceAtMost(profile.size - 1)
    return lerpColor(profile[i], profile[j], f - i)
}

/** 两个颜色按比例插值（Compose 的 lerp 只吃 Color，这里避免再引一个 import）。internal：AmbientColor.kt 的 wash 合成色也要用。 */
internal fun lerpColor(from: Color, to: Color, t: Float): Color = Color(
    red = from.red + (to.red - from.red) * t,
    green = from.green + (to.green - from.green) * t,
    blue = from.blue + (to.blue - from.blue) * t,
    alpha = from.alpha + (to.alpha - from.alpha) * t,
)


