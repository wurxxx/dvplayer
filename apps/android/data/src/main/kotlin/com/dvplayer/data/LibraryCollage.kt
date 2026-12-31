package com.dvplayer.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** 17 款媒体库封面的原生 Canvas 实现。参数来自 1600x800 预览等比换算。 */
object LibraryCollage {

    // 2:1、300dp @2x；与 core/media/src/layout.rs 的 Metrics 一致。
    private const val WIDTH = 300f
    private const val HEIGHT = 150f
    private const val SCALE = 2f
    /** 预览 1600x800 -> 逻辑 300x150。 */
    private const val K = 0.1875f

    private const val TITLE_SIZE = HEIGHT * 0.12f
    private const val TITLE_LEFT = WIDTH * 0.05f
    private const val TITLE_BOTTOM = HEIGHT * 0.93f
    private const val TITLE_TOP = HEIGHT * 0.055f

    private class Material(val posters: List<Bitmap>, val backdrops: List<Bitmap>) {
        val isEmpty: Boolean get() = posters.isEmpty() && backdrops.isEmpty()
        fun poster(index: Int): Bitmap {
            val list = posters.ifEmpty { backdrops }
            return list[((index % list.size) + list.size) % list.size]
        }
        fun backdrop(index: Int): Bitmap {
            val list = backdrops.ifEmpty { posters }
            return list[((index % list.size) + list.size) % list.size]
        }
    }

    suspend fun compose(
        repo: DvRepository,
        posters: List<String>,
        backdrops: List<String>,
        title: String,
        style: LibraryCollageStyle,
    ): Bitmap? {
        val posterPaths = posters.asSequence().filter(String::isNotBlank).distinct()
            .take(max(1, style.posterCount)).toList()
        val backdropPaths = backdrops.asSequence().filter(String::isNotBlank).distinct()
            .take(max(1, style.backdropCount)).toList()
        // 素材取图宽度与首页海报行一致（2 倍显示宽口径）：同 URL 同宽度与行海报
        // 共用同一缓存键，首拉不再各下一份；拼贴成品另按封面键独立缓存。
        val materialWidth = homePosterFetchWidthPx(
            repo.androidContext.resources.displayMetrics.density,
        )
        val (posterBitmaps, backdropBitmaps) = coroutineScope {
            val posterTasks = posterPaths.map { path ->
                async {
                    currentCoroutineContext().ensureActive()
                    repo.bitmap(path, materialWidth)
                }
            }
            val backdropTasks = backdropPaths.map { path ->
                async {
                    currentCoroutineContext().ensureActive()
                    repo.bitmap(path, materialWidth)
                }
            }
            posterTasks.awaitAll().filterNotNull() to
                backdropTasks.awaitAll().filterNotNull()
        }
        currentCoroutineContext().ensureActive()
        if (posterBitmaps.isEmpty() && backdropBitmaps.isEmpty()) return null
        return withContext(Dispatchers.Default) {
            composeBitmaps(repo.androidContext, posterBitmaps, backdropBitmaps, title, style)
        }
    }

    /** 笔直给位图，供离线渲染和测试使用；不涉及网络与缓存。 */
    internal fun composeBitmaps(
        context: Context,
        posters: List<Bitmap>,
        backdrops: List<Bitmap>,
        title: String,
        style: LibraryCollageStyle,
    ): Bitmap? {
        val material = Material(posters, backdrops)
        if (material.isEmpty) return null
        val output = Bitmap.createBitmap((WIDTH * SCALE).toInt(), (HEIGHT * SCALE).toInt(),
            Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(output)
            canvas.scale(SCALE, SCALE)
            canvas.clipRect(0f, 0f, WIDTH, HEIGHT)
            val shown = title.trim().ifEmpty { "媒体库" }
            val typeface = coverTypeface(context)
            when (style) {
                LibraryCollageStyle.Slice -> drawSlice(canvas, material, shown, typeface)
                LibraryCollageStyle.Tilt -> drawTilt(canvas, material, shown, typeface, true)
                LibraryCollageStyle.CinemaGallery -> drawCinemaGallery(canvas, material, shown, typeface)
                LibraryCollageStyle.DiagonalHero -> drawDiagonalHero(canvas, material, shown, typeface)
                LibraryCollageStyle.AuroraFan -> drawAuroraFan(canvas, material, shown, typeface)
                LibraryCollageStyle.CinemaSlash -> drawCinemaSlash(canvas, material, shown, typeface)
                LibraryCollageStyle.EditorialCinema -> drawEditorial(canvas, material, shown, typeface)
                LibraryCollageStyle.InfinityWall -> drawInfinityWall(canvas, material, shown, typeface)
                LibraryCollageStyle.VintageFilm -> drawVintageFilm(canvas, material, shown, typeface)
                LibraryCollageStyle.MirrorCinema -> drawMirrorCinema(canvas, material, shown, typeface)
                LibraryCollageStyle.TripleScreen -> drawTripleScreen(canvas, material, shown, typeface)
                LibraryCollageStyle.MemoryAlbum -> drawMemoryAlbum(canvas, material, shown, typeface)
                LibraryCollageStyle.ComicPanels -> drawComicPanels(canvas, material, shown, typeface)
                LibraryCollageStyle.CollectorStack -> drawCollectorStack(canvas, material, shown, typeface)
                LibraryCollageStyle.HexaMosaic -> drawHexaMosaic(canvas, material, shown, typeface)
                LibraryCollageStyle.OrbitCinema -> drawOrbitCinema(canvas, material, shown, typeface)
                LibraryCollageStyle.IsometricGrid -> drawIsometricGrid(canvas, material, shown, typeface)
            }
            return output
        } catch (error: Exception) {
            output.recycle()
            throw error
        }
    }

    // ---------------------------------------------------------------- 基础绘制

    private val coverPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val maskPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private fun fill(canvas: Canvas, rect: RectF, color: Int) {
        fillPaint.style = Paint.Style.FILL
        fillPaint.shader = null
        fillPaint.color = color
        canvas.drawRect(rect, fillPaint)
    }

    private fun fillPath(canvas: Canvas, path: Path, color: Int) {
        fillPaint.style = Paint.Style.FILL
        fillPaint.shader = null
        fillPaint.color = color
        canvas.drawPath(path, fillPaint)
    }

    private fun roundedPath(rect: RectF, radius: Float) =
        Path().apply { addRoundRect(rect, radius, radius, Path.Direction.CW) }

    private fun coverRect(bitmap: Bitmap, rect: RectF): RectF {
        val factor = max(rect.width() / bitmap.width, rect.height() / bitmap.height)
        val drawnWidth = bitmap.width * factor
        val drawnHeight = bitmap.height * factor
        val left = rect.centerX() - drawnWidth / 2
        val top = rect.centerY() - drawnHeight / 2
        return RectF(left, top, left + drawnWidth, top + drawnHeight)
    }

    private fun drawCover(canvas: Canvas, bitmap: Bitmap, rect: RectF, radius: Float = 0f) {
        if (rect.width() <= 0f || rect.height() <= 0f) return
        canvas.save()
        if (radius > 0f) canvas.clipPath(roundedPath(rect, radius)) else canvas.clipRect(rect)
        canvas.drawBitmap(bitmap, Rect(0, 0, bitmap.width, bitmap.height), coverRect(bitmap, rect), coverPaint)
        canvas.restore()
    }

    private fun drawCoverPath(canvas: Canvas, bitmap: Bitmap, rect: RectF, path: Path) {
        canvas.save()
        canvas.clipPath(path)
        canvas.drawBitmap(bitmap, Rect(0, 0, bitmap.width, bitmap.height), coverRect(bitmap, rect), coverPaint)
        canvas.restore()
    }

    private fun shadowRoundRect(canvas: Canvas, rect: RectF, radius: Float, dx: Float, dy: Float,
                                blur: Float, alpha: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.argb((alpha * 255).toInt().coerceIn(0, 255), 0, 0, 0)
        paint.maskFilter = BlurMaskFilter(max(0.5f, blur * SCALE), BlurMaskFilter.Blur.NORMAL)
        canvas.drawRoundRect(RectF(rect.left + dx, rect.top + dy, rect.right + dx, rect.bottom + dy),
            radius, radius, paint)
        paint.maskFilter = null
    }

    private fun verticalGradient(canvas: Canvas, rect: RectF, top: Color3, bottom: Color3) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, rect.top, 0f, rect.bottom,
                top.argb(), bottom.argb(), Shader.TileMode.CLAMP)
        }
        canvas.drawRect(rect, paint)
    }

    private fun horizontalGradient(canvas: Canvas, rect: RectF, left: Color3, right: Color3) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(rect.left, 0f, rect.right, 0f,
                left.argb(), right.argb(), Shader.TileMode.CLAMP)
        }
        canvas.drawRect(rect, paint)
    }

    private fun mask(canvas: Canvas, rect: RectF, columns: Int = 48, rows: Int = 24,
                     alpha: (Float, Float) -> Float) {
        val w = max(2, columns)
        val h = max(2, rows)
        val pixels = IntArray(w * h)
        for (row in 0 until h) {
            for (column in 0 until w) {
                val value = (alpha(column.toFloat() / (w - 1), row.toFloat() / (h - 1))
                    .coerceIn(0f, 1f) * 255).toInt()
                pixels[row * w + column] = Color.argb(value, 0, 0, 0)
            }
        }
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        canvas.drawBitmap(bitmap, null, rect, maskPaint)
        bitmap.recycle()
    }

    private fun titleScrim(canvas: Canvas, widthRatio: Float = 0.62f, heightRatio: Float = 0.36f,
                           alpha: Float = 228f / 255f) {
        val w = WIDTH * widthRatio
        val h = HEIGHT * heightRatio
        mask(canvas, RectF(0f, HEIGHT - h, w, HEIGHT)) { x, y ->
            val fx = (1f - x / 0.94f).coerceIn(0f, 1f).pow(0.55f)
            val fy = ((y + 0.12f)).coerceIn(0f, 1f).pow(0.85f)
            fx * fy * alpha
        }
    }

    private fun topScrim(canvas: Canvas) {
        val w = WIDTH * 0.58f
        val h = HEIGHT * 0.28f
        mask(canvas, RectF(0f, 0f, w, h)) { x, y ->
            val fx = (1f - x / 0.92f).coerceIn(0f, 1f).pow(0.55f)
            val fy = (1f - y / 0.92f).coerceIn(0f, 1f).pow(0.75f)
            fx * fy * (190f / 255f)
        }
    }

    private fun halo(canvas: Canvas, cx: Float = WIDTH * 0.13f, cy: Float = HEIGHT * 0.90f,
                     rx: Float = 330f * K, ry: Float = 190f * K, alpha: Float = 190f / 255f) {
        mask(canvas, RectF(0f, 0f, WIDTH, HEIGHT), 64, 32) { x, y ->
            val px = x * WIDTH
            val py = y * HEIGHT
            val distance = sqrt(((px - cx) / rx).pow(2) + ((py - cy) / ry).pow(2))
            (1f - distance).coerceIn(0f, 1f).pow(1.5f) * alpha
        }
    }

    private fun vignette(canvas: Canvas, strength: Float) {
        mask(canvas, RectF(0f, 0f, WIDTH, HEIGHT), 64, 32) { x, y ->
            val px = x * WIDTH
            val py = y * HEIGHT
            val distance = sqrt(((px - WIDTH / 2) / (WIDTH * 0.62f)).pow(2) +
                ((py - HEIGHT / 2) / (HEIGHT * 0.62f)).pow(2))
            ((distance - 0.55f) / 0.55f).coerceIn(0f, 1f) * strength
        }
    }

    private fun bottomScrim(canvas: Canvas, heightRatio: Float = 0.36f, alpha: Float = 205f / 255f) {
        val h = HEIGHT * heightRatio
        verticalGradient(canvas, RectF(0f, HEIGHT - h, WIDTH, HEIGHT),
            Color3(0f, 0f, 0f, 0f), Color3(0f, 0f, 0f, alpha))
    }

    private fun leftScrim(canvas: Canvas, widthRatio: Float, alpha: Float) {
        horizontalGradient(canvas, RectF(0f, 0f, WIDTH * widthRatio, HEIGHT),
            Color3(0f, 0f, 0f, alpha), Color3(0f, 0f, 0f, 0f))
    }

    private fun blurred(bitmap: Bitmap, radius: Float): Bitmap {
        if (radius <= 0.01f) return bitmap
        val width = max(32, bitmap.width / 4)
        val height = max(16, (bitmap.height.toFloat() * width / bitmap.width).toInt())
        val small = Bitmap.createScaledBitmap(bitmap, width, height, true)
        val pass = max(1, width / 80)
        var output = boxBlur(small, pass)
        // createScaledBitmap 在尺寸相同时会返回原图，不能回收调用方的素材。
        if (small !== bitmap) small.recycle()
        val second = boxBlur(output, pass)
        if (second !== output) output.recycle()
        return second
    }

    /** 小图上的两遍盒式模糊：降采样后不再出现方块。 */
    private fun boxBlur(source: Bitmap, radius: Int): Bitmap {
        if (radius <= 0) return source
        val w = source.width
        val h = source.height
        val input = IntArray(w * h)
        source.getPixels(input, 0, w, 0, 0, w, h)
        val output = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var a = 0
                var r = 0
                var g = 0
                var b = 0
                var count = 0
                for (yy in max(0, y - radius)..min(h - 1, y + radius)) {
                    for (xx in max(0, x - radius)..min(w - 1, x + radius)) {
                        val pixel = input[yy * w + xx]
                        a += Color.alpha(pixel)
                        r += Color.red(pixel)
                        g += Color.green(pixel)
                        b += Color.blue(pixel)
                        count++
                    }
                }
                output[y * w + x] = Color.argb(a / count, r / count, g / count, b / count)
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(output, 0, w, 0, 0, w, h)
        }
    }

    private fun croppedSquare(bitmap: Bitmap, size: Int = 320): Bitmap? {
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val rect = RectF(0f, 0f, size.toFloat(), size.toFloat())
        canvas.drawBitmap(bitmap, Rect(0, 0, bitmap.width, bitmap.height), coverRect(bitmap, rect), coverPaint)
        return output
    }

    private fun flipped(bitmap: Bitmap): Bitmap {
        val output = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.translate(0f, bitmap.height.toFloat())
        canvas.scale(1f, -1f)
        canvas.drawBitmap(bitmap, 0f, 0f, coverPaint)
        return output
    }

    private fun adjusted(bitmap: Bitmap, brightness: Float, saturation: Float): Bitmap {
        if (abs(brightness - 1f) < 0.001f && abs(saturation - 1f) < 0.001f) return bitmap
        val output = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val matrix = ColorMatrix().apply { setSaturation(saturation) }
        matrix.postConcat(ColorMatrix().apply { setScale(brightness, brightness, brightness, 1f) })
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(matrix)
        }
        Canvas(output).drawBitmap(bitmap, 0f, 0f, paint)
        return output
    }

    // ---------------------------------------------------------------- 颜色

    private data class Color3(val r: Float, val g: Float, val b: Float, val a: Float = 1f) {
        fun argb(alpha: Float = a): Int = Color.argb(
            (alpha * 255).toInt().coerceIn(0, 255),
            (r * 255).toInt().coerceIn(0, 255),
            (g * 255).toInt().coerceIn(0, 255),
            (b * 255).toInt().coerceIn(0, 255),
        )
        fun shade(factor: Float) = Color3(
            (r * factor).coerceIn(0f, 1f),
            (g * factor).coerceIn(0f, 1f),
            (b * factor).coerceIn(0f, 1f), a)
    }

    private val defaultHue = Color3(126f / 255f, 28f / 255f, 32f / 255f)

    private fun hsvOf(color: Color3): FloatArray {
        val hsv = FloatArray(3)
        Color.RGBToHSV((color.r * 255).toInt(), (color.g * 255).toInt(),
            (color.b * 255).toInt(), hsv)
        return hsv
    }

    private fun colorOfHsv(h: Float, s: Float, v: Float, a: Float = 1f): Color3 {
        // Color.RGBToHSV 返回的角度就是 0..360，不要再乘一次。
        val rgb = Color.HSVToColor(floatArrayOf(((h % 360f) + 360f) % 360f, s, v))
        return Color3(Color.red(rgb) / 255f, Color.green(rgb) / 255f,
            Color.blue(rgb) / 255f, a)
    }

    private fun colorful(color: Color3): Boolean {
        val r = color.r; val g = color.g; val b = color.b
        val threshold = 20f / 255f
        if ((r < threshold && g < threshold && b < threshold) ||
            (r > 1 - threshold && g > 1 - threshold && b > 1 - threshold)) return false
        if (abs(r - g) < 10f / 255f && abs(g - b) < 10f / 255f &&
            abs(r - b) < 10f / 255f) return false
        return true
    }

    private fun stretchedPixels(bitmap: Bitmap, sample: Int = 8): List<Color3> {
        val small = Bitmap.createScaledBitmap(bitmap, sample, sample, true)
        val pixels = IntArray(sample * sample)
        small.getPixels(pixels, 0, sample, 0, 0, sample, sample)
        if (small !== bitmap) small.recycle()
        return pixels.map {
            Color3(Color.red(it) / 255f, Color.green(it) / 255f, Color.blue(it) / 255f)
        }
    }

    private fun squarePixels(bitmap: Bitmap, sample: Int = 100): List<Color3> {
        // 与预览一致：先按 min 边长裁成正方形，再高质量缩到 100。直接缩到
        // 100 会改变色块面积占比，主色可能落到相反色相上。
        val side = min(1000, min(bitmap.width, bitmap.height)).coerceAtLeast(1)
        val square = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val squareCanvas = Canvas(square)
        val squareRect = RectF(0f, 0f, side.toFloat(), side.toFloat())
        squareCanvas.drawBitmap(bitmap, Rect(0, 0, bitmap.width, bitmap.height),
            coverRect(bitmap, squareRect), coverPaint)
        val output = scaleBox(square, sample)
        square.recycle()
        val pixels = IntArray(sample * sample)
        output.getPixels(pixels, 0, sample, 0, 0, sample, sample)
        output.recycle()
        return pixels.map {
            Color3(Color.red(it) / 255f, Color.green(it) / 255f, Color.blue(it) / 255f)
        }
    }

    /** 面积平均降采样：比 createScaledBitmap 的双线性更接近预览的 LANCZOS。 */
    private fun scaleBox(source: Bitmap, sample: Int): Bitmap {
        val src = IntArray(source.width * source.height)
        source.getPixels(src, 0, source.width, 0, 0, source.width, source.height)
        val output = IntArray(sample * sample)
        for (y in 0 until sample) {
            val y0 = y * source.height / sample
            val y1 = max(y0 + 1, (y + 1) * source.height / sample)
            for (x in 0 until sample) {
                val x0 = x * source.width / sample
                val x1 = max(x0 + 1, (x + 1) * source.width / sample)
                var a = 0L
                var r = 0L
                var g = 0L
                var b = 0L
                var count = 0
                for (yy in y0 until y1) {
                    for (xx in x0 until x1) {
                        val pixel = src[yy * source.width + xx]
                        a += Color.alpha(pixel)
                        r += Color.red(pixel)
                        g += Color.green(pixel)
                        b += Color.blue(pixel)
                        count++
                    }
                }
                output[y * sample + x] = Color.argb(
                    (a / count).toInt(), (r / count).toInt(),
                    (g / count).toInt(), (b / count).toInt(),
                )
            }
        }
        return Bitmap.createBitmap(sample, sample, Bitmap.Config.ARGB_8888).apply {
            setPixels(output, 0, sample, 0, 0, sample, sample)
        }
    }

    private fun averageColor(bitmaps: List<Bitmap>, sample: Int = 8): Color3 {
        var red = 0f; var green = 0f; var blue = 0f; var count = 0
        for (bitmap in bitmaps.take(4)) {
            for (color in stretchedPixels(bitmap, sample)) {
                red += color.r; green += color.g; blue += color.b; count++
            }
        }
        if (count == 0) return defaultHue
        return Color3(red / count, green / count, blue / count)
    }

    private fun dominantHue(bitmaps: List<Bitmap>): Color3 {
        val average = averageColor(bitmaps)
        val hsv = hsvOf(average)
        return colorOfHsv(hsv[0], max(hsv[1], 0.66f), hsv[2].coerceIn(0.38f, 0.5f))
    }

    private fun vibrantColors(bitmap: Bitmap, limit: Int = 6): List<Color3> {
        val sampled = squarePixels(bitmap)
        val counts = HashMap<Int, Int>()
        val order = ArrayList<Int>()
        for (color in sampled) {
            if (!colorful(color)) continue
            val key = (color.r * 255).toInt().coerceIn(0, 255) shl 16 or
                ((color.g * 255).toInt().coerceIn(0, 255) shl 8) or
                (color.b * 255).toInt().coerceIn(0, 255)
            if (!counts.containsKey(key)) order.add(key)
            counts[key] = (counts[key] ?: 0) + 1
        }
        if (order.isEmpty()) return emptyList()
        val output = ArrayList<Color3>()
        val hues = ArrayList<Float>()
        for (key in order.sortedByDescending { counts[it] ?: 0 }.take(limit * 4)) {
            val base = Color3(((key shr 16) and 0xff) / 255f,
                ((key shr 8) and 0xff) / 255f, (key and 0xff) / 255f)
            val hsv = hsvOf(base)
            val color = colorOfHsv(hsv[0], hsv[1].coerceIn(0.2f, 0.7f),
                hsv[2].coerceIn(0.55f, 0.85f))
            val degrees = hsv[0]
            if (hues.all { abs(it - degrees) >= 15f }) {
                hues.add(degrees)
                output.add(color)
                if (output.size >= limit) break
            }
        }
        return output
    }

    private fun background(canvas: Canvas, material: Material, index: Int, blur: Float, dark: Float) {
        drawCover(canvas, blurred(material.backdrop(index), blur), RectF(0f, 0f, WIDTH, HEIGHT))
        if (dark > 0f) fill(canvas, RectF(0f, 0f, WIDTH, HEIGHT), Color.argb((dark * 255).toInt(), 0, 0, 0))
    }

    // ---------------------------------------------------------------- 标题

    private class TitleLayout(val lines: List<String>, val size: Float,
                              val tracking: Float, val paint: Paint)

    private fun charWidth(text: String, paint: Paint): Float = paint.measureText(text)

    private fun textWidth(text: String, paint: Paint, tracking: Float): Float {
        var total = 0f
        var first = true
        for (ch in text) {
            if (!first) total += tracking
            total += charWidth(ch.toString(), paint)
            first = false
        }
        return total
    }

    private fun ellipsize(text: String, paint: Paint, tracking: Float, maxWidth: Float): String =
        ellipsizeLibraryTitle(text, maxWidth) { textWidth(it, paint, tracking) }

    private fun layoutTitle(raw: String, size: Float, maxWidth: Float, typeface: Typeface,
                            maxLines: Int = 2, trackingRatio: Float = 0.045f): TitleLayout {
        val text = raw.trim()
        var current = kotlin.math.floor(size)
        val minimum = kotlin.math.floor(size * 0.72f)
        while (current > minimum - 1f) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.typeface = typeface
                textSize = current
            }
            val tracking = current * trackingRatio
            if (textWidth(text, paint, tracking) <= maxWidth) {
                return TitleLayout(listOf(text), current, tracking, paint)
            }
            if (maxLines >= 2) {
                val candidates = ArrayList<Pair<String, String>>()
                for (separator in listOf("·", " · ", "／", "/", " ")) {
                    val index = text.indexOf(separator)
                    if (index > 0) {
                        if (separator == "·") {
                            candidates.add(text.substring(0, index + 1).trim() to
                                text.substring(index + 1).trim())
                        } else {
                            candidates.add(text.substring(0, index).trim() to
                                text.substring(index + separator.length).trim())
                        }
                    }
                }
                var middle = text.length / 2
                if (middle < text.length && Character.isLowSurrogate(text[middle])) middle--
                if (middle > 0 && middle < text.length) {
                    candidates.add(text.substring(0, middle) to text.substring(middle))
                }
                for ((first, second) in candidates) {
                    if (first.isNotEmpty() && second.isNotEmpty() &&
                        textWidth(first, paint, tracking) <= maxWidth &&
                        textWidth(second, paint, tracking) <= maxWidth) {
                        return TitleLayout(listOf(first, second), current, tracking, paint)
                    }
                }
            }
            current -= 2f
        }
        val fallbackSize = kotlin.math.floor(size * 0.72f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            textSize = fallbackSize
        }
        val tracking = fallbackSize * trackingRatio
        var middle = text.length / 2
        if (middle < text.length && Character.isLowSurrogate(text[middle])) middle--
        if (maxLines >= 2 && middle > 0 && middle < text.length) {
            return TitleLayout(listOf(
                ellipsize(text.substring(0, middle), paint, tracking, maxWidth),
                ellipsize(text.substring(middle), paint, tracking, maxWidth),
            ), fallbackSize, tracking, paint)
        }
        return TitleLayout(listOf(ellipsize(text, paint, tracking, maxWidth)),
            fallbackSize, tracking, paint)
    }

    private fun drawTitle(canvas: Canvas, text: String, x: Float, yTop: Float, size: Float,
                          maxWidth: Float, typeface: Typeface, anchor: String = "bottom",
                          align: String = "left", color: Int = Color.WHITE,
                          shadow: Boolean = true, maxLines: Int = 2) {
        val layout = layoutTitle(text, size, maxWidth, typeface, maxLines)
        val lineHeight = layout.size * 1.18f
        val count = layout.lines.size
        val centers = ArrayList<Float>()
        when (anchor) {
            "top" -> for (index in 0 until count) centers.add(yTop + lineHeight * 0.5f + index * lineHeight)
            "center" -> for (index in 0 until count)
                centers.add(yTop + (index - (count - 1) / 2f) * lineHeight)
            else -> for (index in 0 until count)
                centers.add(yTop - lineHeight * (count - 0.5f) + index * lineHeight)
        }
        val paint = layout.paint
        paint.color = color
        paint.typeface = typeface
        paint.textSize = layout.size
        paint.letterSpacing = 0f
        if (shadow) {
            paint.setShadowLayer(max(0.5f, 6f * K * SCALE), 0f, 5f * K * SCALE,
                Color.argb(195, 0, 0, 0))
        } else {
            paint.clearShadowLayer()
        }
        val metrics = paint.fontMetrics
        for ((index, line) in layout.lines.withIndex()) {
            val width = textWidth(line, paint, layout.tracking)
            var cursor = when (align) {
                "center" -> x - width / 2f
                "right" -> x - width
                else -> x
            }
            val baseline = centers[index] - (metrics.ascent + metrics.descent) / 2f
            for (ch in line) {
                canvas.drawText(ch.toString(), cursor, baseline, paint)
                cursor += paint.measureText(ch.toString()) + layout.tracking
            }
        }
    }

    private fun drawDefaultTitle(canvas: Canvas, text: String, typeface: Typeface,
                                 scrim: Boolean = true, maxWidth: Float = WIDTH * 0.46f,
                                 scrimAlpha: Float = 228f / 255f) {
        if (scrim) titleScrim(canvas, alpha = scrimAlpha)
        drawTitle(canvas, text, TITLE_LEFT, TITLE_BOTTOM, TITLE_SIZE, maxWidth,
            typeface, "bottom", shadow = true)
    }

    private fun drawTopTitle(canvas: Canvas, text: String, typeface: Typeface) {
        topScrim(canvas)
        drawTitle(canvas, text, TITLE_LEFT, TITLE_TOP, TITLE_SIZE, WIDTH * 0.46f,
            typeface, "top")
    }

    private fun drawPanelTitle(canvas: Canvas, text: String, typeface: Typeface) {
        drawTitle(canvas, text, TITLE_LEFT, HEIGHT * 0.5f, TITLE_SIZE, WIDTH * 0.38f,
            typeface, "center", shadow = true)
    }

    // ---------------------------------------------------------------- slice / tilt

    private fun drawSlice(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        val images = (0 until 9).map(material::poster)
        val hue = dominantHue(images)
        verticalGradient(canvas, RectF(0f, 0f, WIDTH, HEIGHT), hue.shade(1.06f), hue.shade(0.62f))
        drawCover(canvas, blurred(images[0], 10f * K),
            RectF(-WIDTH * 0.08f, -HEIGHT * 0.08f, WIDTH * 1.08f, HEIGHT * 1.08f))
        fill(canvas, RectF(0f, 0f, WIDTH, HEIGHT), hue.copy(a = 0.42f).argb())

        drawSliceWall(canvas, images)

        val edgeTop = WIDTH * 0.475f
        val edgeBottom = WIDTH * 0.425f
        val band = Path().apply {
            moveTo(0f, 0f); lineTo(edgeTop, 0f); lineTo(edgeBottom, HEIGHT)
            lineTo(0f, HEIGHT); close()
        }
        canvas.save()
        canvas.clipPath(band)
        horizontalGradient(canvas, RectF(0f, 0f, WIDTH, HEIGHT), hue.shade(0.98f), hue.shade(0.55f))
        canvas.restore()

        val soft = Path().apply {
            moveTo(edgeTop - WIDTH * 0.05f, 0f)
            lineTo(edgeTop + WIDTH * 0.05f, 0f)
            lineTo(edgeBottom + WIDTH * 0.05f, HEIGHT)
            lineTo(edgeBottom - WIDTH * 0.05f, HEIGHT)
            close()
        }
        canvas.save()
        canvas.clipPath(soft)
        horizontalGradient(canvas, RectF(0f, 0f, WIDTH, HEIGHT), hue.copy(a = 0.92f), hue.copy(a = 0f))
        canvas.restore()

        leftScrim(canvas, 0.5f, 0.36f)
        verticalGradient(canvas, RectF(0f, 0f, WIDTH, HEIGHT),
            Color3(0f, 0f, 0f, 0f), Color3(0f, 0f, 0f, 0.42f))
        horizontalGradient(canvas, RectF(WIDTH * 0.18f, 0f, WIDTH, HEIGHT),
            Color3(0f, 0f, 0f, 0f), Color3(0f, 0f, 0f, 0.30f))
        drawPanelTitle(canvas, title, typeface)
    }

    private fun drawSliceWall(canvas: Canvas, images: List<Bitmap>) {
        val tilt = -9f
        val posterHeight = HEIGHT * 0.52f
        val posterWidth = posterHeight * 2f / 3f
        val gap = posterHeight * 0.10f
        val stepX = posterWidth + gap
        val stepY = posterHeight + gap
        val drift = floatArrayOf(0.18f, 0.02f, 0.11f, -0.03f, 0.09f, -0.05f)
        canvas.save()
        canvas.rotate(-tilt, WIDTH / 2f, HEIGHT / 2f)
        val columns = ceil(WIDTH * 0.92f / stepX).toInt() + 2
        val rows = ceil(HEIGHT * 1.25f / stepY).toInt() + 2
        val radius = posterHeight * 0.055f
        for (column in 0 until columns) {
            val x = WIDTH * 0.33f + column * stepX
            val offset = drift[column % drift.size] * HEIGHT
            for (row in 0 until rows) {
                val y = -HEIGHT * 0.30f + row * stepY + offset
                val image = images[(column * 3 + row) % images.size]
                val wobble = ((column * 5 + row * 3) % 5 - 2) * 0.9f
                val rect = RectF(x, y, x + posterWidth, y + posterHeight)
                canvas.save()
                canvas.rotate(-wobble, rect.centerX(), rect.centerY())
                shadowRoundRect(canvas, rect, radius, 0f, posterHeight * 0.035f, radius * 0.9f, 0.35f)
                drawCover(canvas, image, rect, radius)
                linePaint.style = Paint.Style.STROKE
                linePaint.strokeWidth = 0.7f
                linePaint.color = Color.argb(46, 255, 255, 255)
                canvas.drawPath(roundedPath(rect, radius), linePaint)
                canvas.restore()
            }
        }
        canvas.restore()
    }

    private fun drawTilt(canvas: Canvas, material: Material, title: String,
                         typeface: Typeface, lighten: Boolean) {
        var images = (0 until 9).map(material::poster)
        if (lighten) images = images.map { adjusted(it, 1.12f, 1.15f) }
        fill(canvas, RectF(0f, 0f, WIDTH, HEIGHT), Color.rgb(12, 12, 16))
        val tilt = -12f
        val radians = abs(tilt) * Math.PI.toFloat() / 180f
        val coverWidth = WIDTH * cos(radians) + HEIGHT * sin(radians)
        val coverHeight = WIDTH * sin(radians) + HEIGHT * cos(radians)
        val posterHeight = HEIGHT * 0.5f
        val posterWidth = posterHeight * 2f / 3f
        val gap = posterHeight * 0.09f
        val stepX = posterWidth + gap
        val stepY = posterHeight + gap
        val columns = ceil((coverWidth + gap) / stepX).toInt() + 1
        val rows = ceil((coverHeight + gap) / stepY).toInt()
        val totalWidth = columns * stepX - gap
        val totalHeight = rows * stepY - gap
        canvas.save()
        canvas.rotate(-tilt, WIDTH / 2f, HEIGHT / 2f)
        for (row in 0 until rows) {
            val shift = if (row % 2 == 1) -stepX / 2f else 0f
            for (column in 0 until columns) {
                val image = images[(column + row * 3) % images.size]
                val x = WIDTH / 2f - totalWidth / 2f + column * stepX + shift
                val y = HEIGHT / 2f - totalHeight / 2f + row * stepY
                drawCover(canvas, image, RectF(x, y, x + posterWidth, y + posterHeight), 2f)
            }
        }
        canvas.restore()
        if (lighten) {
            titleScrim(canvas, 0.62f, 0.40f, 246f / 255f)
            halo(canvas, alpha = 90f / 255f)
            drawTitle(canvas, title, TITLE_LEFT, TITLE_BOTTOM, TITLE_SIZE, WIDTH * 0.46f,
                typeface, "bottom")
        } else {
            fill(canvas, RectF(0f, 0f, WIDTH, HEIGHT), Color.argb(110, 6, 6, 10))
            leftScrim(canvas, 0.46f, 122f / 255f)
            verticalGradient(canvas, RectF(0f, 0f, WIDTH, HEIGHT),
                Color3(0f, 0f, 0f, 0f), Color3(0f, 0f, 0f, 198f / 255f))
            drawTitle(canvas, title, WIDTH * 0.062f, HEIGHT * 0.922f, HEIGHT * 0.17f,
                WIDTH * 0.82f, typeface, "bottom")
        }
    }

    // ---------------------------------------------------------------- 02 光影长廊

    private fun drawCinemaGallery(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        background(canvas, material, 1, 5f * K, 0.04f)
        bottomScrim(canvas, 0.46f, 160f / 255f)
        val posterWidth = WIDTH * 0.1456f
        val posterHeight = posterWidth * 1.5f
        val gap = 16.7f * K
        val top = HEIGHT * 0.54f
        val total = 6 * posterWidth + 5 * gap
        val startX = (WIDTH - total) / 2f
        for (index in 0 until 6) {
            val x = startX + index * (posterWidth + gap)
            val rect = RectF(x, top, x + posterWidth, top + posterHeight)
            val radius = 15f * K
            shadowRoundRect(canvas, rect, radius, 0f, 7f * K, 10f * K, 0.5f)
            drawCover(canvas, material.poster(index), rect, radius)
        }
        drawTopTitle(canvas, title, typeface)
    }

    // ---------------------------------------------------------------- 03 锋芒

    private fun drawDiagonalHero(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        val source = material.backdrop(0)
        val colors = vibrantColors(source)
        val background = (colors.firstOrNull() ?: Color3(126f / 255f, 80f / 255f, 60f / 255f)).shade(0.85f)
        drawCover(canvas, blurred(source, HEIGHT * 0.046f), RectF(0f, 0f, WIDTH, HEIGHT))
        fill(canvas, RectF(0f, 0f, WIDTH, HEIGHT), background.copy(a = 0.8f).argb())
        val topX = WIDTH * 0.55f
        val bottomX = WIDTH * 0.40f
        val maskPath = Path().apply {
            moveTo(topX, 0f); lineTo(WIDTH, 0f); lineTo(WIDTH, HEIGHT); lineTo(bottomX, HEIGHT); close()
        }
        drawCoverPath(canvas, source, RectF(WIDTH * 0.40f, 0f, WIDTH * 1.075f, HEIGHT), maskPath)
        linePaint.style = Paint.Style.STROKE
        linePaint.strokeWidth = 4f * K
        linePaint.color = background.shade(0.5f).copy(a = 0.5f).argb()
        // 同类共享 Paint 残留：maskFilter 不复位，后续所有 linePaint 描边都会带上模糊。
        linePaint.maskFilter = BlurMaskFilter(30f * K * SCALE, BlurMaskFilter.Blur.NORMAL)
        try {
            canvas.drawLine(topX, 0f, bottomX, HEIGHT, linePaint)
        } finally {
            linePaint.maskFilter = null
        }
        leftScrim(canvas, 0.34f, 70f / 255f)
        drawPanelTitle(canvas, title, typeface)
    }

    // ---------------------------------------------------------------- 04 流光叠影

    private fun drawAuroraFan(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        val source = material.backdrop(3)
        val colors = vibrantColors(source)
        val background = colors.firstOrNull()?.shade(0.85f)
            ?: Color3(120f / 255f, 90f / 255f, 70f / 255f).shade(0.85f)
        val cardColors = listOf(
            if (colors.size > 1) colors[1] else Color3(186f / 255f, 225f / 255f, 255f / 255f),
            if (colors.size > 2) colors[2] else Color3(255f / 255f, 223f / 255f, 186f / 255f),
        )
        drawCover(canvas, blurred(source, HEIGHT * 0.05f), RectF(0f, 0f, WIDTH, HEIGHT))
        fill(canvas, RectF(0f, 0f, WIDTH, HEIGHT), background.copy(a = 0.8f).argb())
        val cardSize = HEIGHT * 0.7f
        val radius = cardSize / 8f
        val square = croppedSquare(source) ?: return
        val centerX = WIDTH - HEIGHT * 0.5f
        val centerY = HEIGHT * 0.5f
        data class Card(val image: Bitmap, val angle: Float, val dx: Float,
                        val dy: Float, val blur: Float, val alpha: Float, val tint: Color3?)
        val cards = listOf(
            Card(blurred(square, 16f * K), 36f, 7f * K, 12f * K, 9f * K, 0.4f, cardColors[1]),
            Card(blurred(square, 8f * K), 18f, 11f * K, 16f * K, 11f * K, 0.5f, cardColors[0]),
            Card(square, 0f, 15f * K, 19f * K, 13f * K, 0.6f, null),
        )
        for (card in cards) {
            val rect = RectF(-cardSize / 2f, -cardSize / 2f, cardSize / 2f, cardSize / 2f)
            canvas.save()
            canvas.translate(centerX, centerY)
            canvas.rotate(-card.angle)
            shadowRoundRect(canvas, rect, radius, card.dx, card.dy, card.blur, card.alpha)
            canvas.save()
            canvas.clipPath(roundedPath(rect, radius))
            drawCover(canvas, card.image, rect)
            card.tint?.let { fill(canvas, rect, it.copy(a = if (card.tint === cardColors[1]) 0.6f else 0.5f).argb()) }
            canvas.restore()
            canvas.restore()
        }
        halo(canvas, alpha = 190f / 255f)
        drawTitle(canvas, title, TITLE_LEFT, TITLE_BOTTOM, TITLE_SIZE, WIDTH * 0.46f,
            typeface, "bottom")
    }

    // ---------------------------------------------------------------- 05 银幕裂变

    private fun drawCinemaSlash(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        background(canvas, material, 0, 2f * K, 0.58f)
        val count = 6
        val angle = -15.0
        val spacing = 10f * K
        val radians = angle * Math.PI / 180.0
        val offset = abs(HEIGHT * tan(radians).toFloat())
        val totalWidth = WIDTH + offset
        val sliceWidth = (totalWidth - spacing * (count - 1)) / count
        val startX = if (angle < 0) 0f else -offset
        val shift = HEIGHT * tan(radians).toFloat()
        for (index in 0 until count) {
            val x1 = startX + index * (sliceWidth + spacing)
            val x2 = x1 + sliceWidth
            val path = Path().apply {
                moveTo(x1, 0f); lineTo(x2, 0f); lineTo(x2 - shift, HEIGHT)
                lineTo(x1 - shift, HEIGHT); close()
            }
            val minX = min(x1, x1 - shift)
            val maxX = max(x2, x2 - shift)
            drawCoverPath(canvas, material.poster(index),
                RectF(minX, 0f, maxX, HEIGHT), path)
            linePaint.style = Paint.Style.STROKE
            linePaint.strokeWidth = 2f * K
            linePaint.color = Color.argb(150, 255, 255, 255)
            canvas.drawLine(x1, 0f, x1 - shift, HEIGHT, linePaint)
            if (index == count - 1) canvas.drawLine(x2, 0f, x2 - shift, HEIGHT, linePaint)
        }

        // 斜切条铺满画布，只在左下角压暗，渐变在右边和上边淡出。
        titleScrim(canvas, 0.46f, 0.34f, 238f / 255f)
        drawTitle(canvas, title, TITLE_LEFT, TITLE_BOTTOM, TITLE_SIZE, WIDTH * 0.46f,
            typeface, "bottom")
    }

    // ---------------------------------------------------------------- 06 电影杂志

    private fun drawEditorial(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        background(canvas, material, 0, 2f * K, 0.7f)
        val split = 0.60f
        val gap = 5f * K
        val splitX = WIDTH * split - gap / 2f
        drawCover(canvas, material.backdrop(1), RectF(0f, 0f, splitX, HEIGHT))
        val gridX = splitX + gap
        val gridWidth = WIDTH - splitX - gap
        val columns = 2
        val rows = 2
        val cellWidth = (gridWidth - gap * (columns - 1)) / columns
        val cellHeight = (HEIGHT - gap * (rows - 1)) / rows
        for (index in 0 until 4) {
            val column = index % columns
            val row = index / columns
            val rect = RectF(gridX + column * (cellWidth + gap), row * (cellHeight + gap),
                gridX + column * (cellWidth + gap) + cellWidth,
                row * (cellHeight + gap) + cellHeight)
            drawCover(canvas, material.poster(index + 2), rect)
            linePaint.style = Paint.Style.STROKE
            linePaint.strokeWidth = 2f * K
            linePaint.color = Color.argb(46, 255, 255, 255)
            canvas.drawRect(rect, linePaint)
        }
        linePaint.color = Color.argb(40, 255, 255, 255)
        canvas.drawLine(splitX, 0f, splitX, HEIGHT, linePaint)
        drawDefaultTitle(canvas, title, typeface)
    }

    // ---------------------------------------------------------------- 07 无限长廊

    private fun drawInfinityWall(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        background(canvas, material, 0, 4f * K, 0.55f)
        val count = 8
        val depth = 0.6f
        val margin = 10f * K
        val factors = (0 until count).map { 1f - it.toFloat() / count * depth }
        val unit = (WIDTH - margin * (count + 1)) / factors.sum()
        var x = margin
        for (index in 0 until count) {
            val factor = factors[index]
            val slotWidth = factor * unit
            val slotHeight = HEIGHT * 0.8f * factor
            val y = (HEIGHT - slotHeight) / 2f
            val rect = RectF(x, y, x + slotWidth, y + slotHeight)
            val image = material.poster(index)
            drawCover(canvas, image, rect)
            // 共享 coverPaint 是 object 级单例：临时改 alpha 必须 try/finally 复位，
            // 异常残留会顺着缓存活到下一次合成，封面整体半透明。
            coverPaint.alpha = (0.3f * factor * 255).toInt()
            try {
                drawCover(canvas, flipped(image),
                    RectF(x, y + slotHeight + 10f * K, x + slotWidth,
                        y + slotHeight + 10f * K + slotHeight))
            } finally {
                coverPaint.alpha = 255
            }
            shadowRoundRect(canvas, rect, 0f, -8f * K, 6f * K, 14f * K, 0.55f)
            drawCover(canvas, image, rect)
            val shade = index.toFloat() / max(1, count) * 0.5f
            if (shade > 0f) fill(canvas, rect, Color3(0f, 0f, 0f, shade).argb())
            x += slotWidth + margin
        }
        titleScrim(canvas, 0.46f, 0.34f, 238f / 255f)
        drawTitle(canvas, title, TITLE_LEFT, TITLE_BOTTOM, TITLE_SIZE, WIDTH * 0.46f,
            typeface, "bottom")
    }

    // ---------------------------------------------------------------- 08 胶片时代

    private fun drawVintageFilm(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        background(canvas, material, 2, 4f * K, 0.62f)
        val count = 5
        val hole = HEIGHT * 0.05f
        val holeMargin = hole * 0.8f
        val stripPadding = hole + holeMargin * 2
        val stripTop = HEIGHT * 0.19f
        val stripBottom = HEIGHT - 20f * K
        val stripHeight = stripBottom - stripTop
        val spacing = 10f * K
        val frameHeight = stripHeight - stripPadding * 2
        val frameWidth = (WIDTH - spacing * (count + 1)) / count
        fill(canvas, RectF(0f, stripTop, WIDTH, stripBottom), Color.rgb(17, 17, 17))
        val holeWidth = hole * 0.7f
        var x = holeMargin
        val holePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(58, 232, 232, 236) }
        while (x < WIDTH) {
            canvas.drawRoundRect(RectF(x, stripTop + holeMargin, x + holeWidth, stripTop + holeMargin + hole), 3f * K, 3f * K, holePaint)
            canvas.drawRoundRect(RectF(x, stripBottom - holeMargin - hole, x + holeWidth, stripBottom - holeMargin), 3f * K, 3f * K, holePaint)
            x += hole * 2
        }
        for (index in 0 until count) {
            val frameX = spacing + index * (frameWidth + spacing)
            val top = stripTop + stripPadding
            val rect = RectF(frameX, top, frameX + frameWidth, top + frameHeight)
            drawCover(canvas, material.poster(index), rect)
            linePaint.style = Paint.Style.STROKE
            linePaint.strokeWidth = 3f * K
            linePaint.color = Color.BLACK
            canvas.drawRect(rect, linePaint)
        }
        drawTopTitle(canvas, title, typeface)
    }

    // ---------------------------------------------------------------- 09 镜面影院

    private fun drawMirrorCinema(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        fill(canvas, RectF(0f, 0f, WIDTH, HEIGHT), Color.rgb(8, 8, 12))
        val count = 6
        val slotTotal = HEIGHT / 2f
        val realHeight = slotTotal * 1.35f
        val reflectionHeight = slotTotal * 0.68f
        val slotWidth = WIDTH / count
        val targetRatio = slotWidth / realHeight
        for (index in 0 until count) {
            val image = material.poster(index)
            val sourceWidth = image.width.toFloat()
            val sourceHeight = image.height.toFloat()
            val cropWidth: Float
            val cropHeight: Float
            if (sourceWidth / sourceHeight > targetRatio) {
                cropHeight = sourceHeight; cropWidth = sourceHeight * targetRatio
            } else {
                cropWidth = sourceWidth; cropHeight = sourceWidth / targetRatio
            }
            // Bitmap.createBitmap 的源矩形必须落在图内；先按比例算中心裁切。
            val srcX = ((sourceWidth - cropWidth) / 2f).toInt().coerceAtLeast(0)
            val srcY = ((sourceHeight - cropHeight) / 2f).toInt().coerceAtLeast(0)
            val srcW = cropWidth.toInt().coerceAtMost(image.width - srcX).coerceAtLeast(1)
            val srcH = cropHeight.toInt().coerceAtMost(image.height - srcY).coerceAtLeast(1)
            val cropped = Bitmap.createBitmap(image, srcX, srcY, srcW, srcH)
            val x = index * slotWidth
            val rect = RectF(x + 0.6f, 0f, x + slotWidth - 0.6f, realHeight)
            drawCover(canvas, cropped, rect)
            val reflection = blurred(flipped(cropped), 3.5f * K)
            val reflectionRect = RectF(x, realHeight, x + slotWidth, realHeight + reflectionHeight)
            drawCover(canvas, reflection, reflectionRect)
            verticalGradient(canvas, reflectionRect, Color3(0f, 0f, 0f, 0.1f), Color3(0f, 0f, 0f, 1f))
        }
        titleScrim(canvas, alpha = 244f / 255f)
        drawTitle(canvas, title, TITLE_LEFT, TITLE_BOTTOM, TITLE_SIZE, WIDTH * 0.46f,
            typeface, "bottom")
    }

    // ---------------------------------------------------------------- 10 三联巨幕

    private fun drawTripleScreen(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        background(canvas, material, 0, 7f * K, 0f)
        fill(canvas, RectF(0f, 0f, WIDTH, HEIGHT), Color.argb(153, 0, 0, 0))
        val count = 3
        val margin = 40f * K
        val bottom = HEIGHT * 0.24f
        val gap = 20f * K
        val panelWidth = (WIDTH - margin * 2 - gap * (count - 1)) / count
        val panelHeight = HEIGHT - margin - bottom
        for (index in 0 until count) {
            val x = margin + index * (panelWidth + gap)
            val rect = RectF(x, margin, x + panelWidth, margin + panelHeight)
            shadowRoundRect(canvas, rect, 0f, 0f, 10f * K, 18f * K, 0.55f)
            drawCover(canvas, material.poster(index), rect)
        }
        titleScrim(canvas, 0.64f, 0.26f, 235f / 255f)
        drawTitle(canvas, title, TITLE_LEFT, TITLE_BOTTOM, TITLE_SIZE, WIDTH * 0.46f,
            typeface, "bottom")
    }

    // ---------------------------------------------------------------- 11 时光相册

    private fun drawMemoryAlbum(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        val backdrops = material.backdrops.ifEmpty { material.posters }
        var backgroundIndex = 0
        var bestLuma = -1f
        val range = if (backdrops.size > 7) 6 until min(15, backdrops.size)
        else backdrops.indices
        for (index in range) {
            val color = averageColor(listOf(backdrops[index]), 6)
            val luma = 0.299f * color.r + 0.587f * color.g + 0.114f * color.b
            if (luma > bestLuma) { bestLuma = luma; backgroundIndex = index }
        }
        background(canvas, material, backgroundIndex, 24f * K, 0.55f)
        val posterWidth = 340f * K
        val posterHeight = 401f * K
        val photoHeight = posterWidth * 0.95f
        val layout = listOf(
            Triple(330f * K, 230f * K, -3f), Triple(800f * K, 210f * K, 2f),
            Triple(1270f * K, 235f * K, -2f), Triple(780f * K, 560f * K, 3f),
            Triple(1180f * K, 555f * K, -3f),
        )
        val preferences = listOf(0, 3, 4, 5, 6)
        for (index in 0 until 5) {
            val source = material.backdrop(preferences[index])
            val (cx, cy, angle) = layout[index]
            val jitter = sin((index + 1) * 1.7f) * 4f
            val card = RectF(-posterWidth / 2f, -posterHeight / 2f,
                posterWidth / 2f, posterHeight / 2f)
            canvas.save()
            canvas.translate(cx + jitter, cy)
            canvas.rotate(-(angle + jitter))
            shadowRoundRect(canvas, card, 2f * K, 4f * K, 8f * K, 18f * K, 0.5f)
            fill(canvas, card, Color.rgb(248, 248, 248))
            val photo = RectF(card.left + posterWidth * 0.06f, card.top + posterWidth * 0.06f,
                card.left + posterWidth * 0.94f, card.top + posterWidth * 0.06f + photoHeight)
            drawCover(canvas, source, photo)
            linePaint.style = Paint.Style.STROKE
            linePaint.strokeWidth = 1f
            linePaint.color = Color.argb(28, 0, 0, 0)
            canvas.drawRect(photo, linePaint)
            val tapeWidth = posterWidth * 0.34f
            val tapeHeight = posterWidth * 0.06f
            fill(canvas, RectF(-tapeWidth / 2f, card.top - tapeHeight * 0.25f,
                tapeWidth / 2f, card.top + tapeHeight * 0.75f), Color.argb(110, 255, 250, 220))
            canvas.restore()
        }
        drawDefaultTitle(canvas, title, typeface)
    }

    // ---------------------------------------------------------------- 12 漫画分镜

    private class SeededRandom(seed: Int) {
        private var state = seed * 1234
        fun next(): Float {
            state = (state * 9301 + 49297) % 233280
            return state.toFloat() / 233280f
        }
    }

    private fun drawComicPanels(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        fill(canvas, RectF(0f, 0f, WIDTH, HEIGHT), Color.WHITE)
        if (material.backdrops.isNotEmpty()) {
            canvas.save()
            coverPaint.alpha = 51
            try {
                drawCover(canvas, material.backdrops[0], RectF(0f, 0f, WIDTH, HEIGHT))
            } finally {
                coverPaint.alpha = 255
            }
            canvas.restore()
        }
        val images = if (material.backdrops.size > 1) material.backdrops.drop(1) else material.posters
        val count = min(5, images.size)
        if (count == 0) return
        val margin = 20f * K
        val gutter = 8f * K
        val border = 3f * K
        val random = SeededRandom(7)
        val rows = ArrayList<Int>()
        var used = 0
        while (used < count) {
            val remaining = count - used
            var columns = 1 + (random.next() * 3).toInt()
            columns = min(columns, remaining)
            if (remaining - columns == 1 && columns < 3) columns++
            else if (remaining - columns == 1) columns--
            rows.add(max(1, columns))
            used += columns
        }
        val availableHeight = HEIGHT - margin * 2 - (rows.size - 1) * gutter
        val rowHeight = availableHeight / rows.size
        var index = 0
        var y = margin
        for (columns in rows) {
            val availableWidth = WIDTH - margin * 2 - (columns - 1) * gutter
            val ratios = (0 until columns).map { 1f + random.next() * 0.5f }
            val total = ratios.sum()
            var x = margin
            for (column in 0 until columns) {
                val cellWidth = ratios[column] / total * availableWidth
                if (index >= count) break
                val rect = RectF(x, y, x + cellWidth, y + rowHeight)
                drawCover(canvas, images[index], rect)
                linePaint.style = Paint.Style.STROKE
                linePaint.strokeWidth = border
                linePaint.color = Color.BLACK
                canvas.drawRect(rect, linePaint)
                index++
                x += cellWidth + gutter
            }
            y += rowHeight + gutter
        }
        drawDefaultTitle(canvas, title, typeface)
    }

    // ---------------------------------------------------------------- 13 典藏书架

    private fun drawCollectorStack(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        background(canvas, material, 1, 24f * K, 0.58f)
        val heroWidth = 420f * K
        val heroHeight = 600f * K
        val backWidth = 400f * K
        val backHeight = 572f * K
        val centerX = WIDTH * 0.55f
        val centerY = HEIGHT * 0.5f
        val offsets = listOf(
            Triple(-78f * K, -40f * K, -7f), Triple(68f * K, -32f * K, 6f),
            Triple(-62f * K, 46f * K, 4f), Triple(66f * K, 50f * K, -5f),
            Triple(0f, 70f * K, 2f),
        )
        mask(canvas, RectF(0f, 0f, WIDTH, HEIGHT), 64, 32) { x, y ->
            val px = x * WIDTH; val py = y * HEIGHT
            val distance = sqrt(((px - centerX) / (620f * K)).pow(2) +
                ((py - centerY) / (460f * K)).pow(2))
            (1f - distance).coerceIn(0f, 1f).pow(2f) * (64f / 255f)
        }
        val backIndices = listOf(2, 4, 5, 6, 7)
        for (index in 0 until 5) {
            val (dx, dy, angle) = offsets[index]
            drawStackCard(canvas, material.poster(backIndices[index]), backWidth, backHeight,
                centerX + dx, centerY + dy, angle, 18f * K, 10f * K)
        }
        drawStackCard(canvas, material.poster(3), heroWidth, heroHeight,
            centerX, centerY, 0f, 22f * K, 14f * K)
        drawDefaultTitle(canvas, title, typeface)
    }

    private fun drawStackCard(canvas: Canvas, source: Bitmap, cardWidth: Float, cardHeight: Float,
                              centerX: Float, centerY: Float, angle: Float,
                              shadowBlur: Float, shadowOffset: Float) {
        val padding = 4f * K
        val rect = RectF(-cardWidth / 2f, -cardHeight / 2f, cardWidth / 2f, cardHeight / 2f)
        canvas.save()
        canvas.translate(centerX, centerY)
        canvas.rotate(-angle)
        shadowRoundRect(canvas, rect, 4f * K, 6f * K, shadowOffset, shadowBlur, 0.55f)
        fill(canvas, rect, Color.rgb(246, 246, 246))
        val photo = RectF(rect.left + padding, rect.top + padding,
            rect.right - padding, rect.bottom - padding)
        drawCover(canvas, source, photo)
        linePaint.style = Paint.Style.STROKE
        linePaint.strokeWidth = 1f
        linePaint.color = Color.argb(36, 0, 0, 0)
        canvas.drawRect(photo, linePaint)
        canvas.restore()
    }

    // ---------------------------------------------------------------- 14 蜂巢万象

    private fun hexPath(cx: Float, cy: Float, radius: Float): Path {
        val path = Path()
        for (index in 0 until 6) {
            val angle = (30f + 60f * index) * Math.PI.toFloat() / 180f
            val x = cx + radius * cos(angle)
            val y = cy + radius * sin(angle)
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        return path
    }

    private fun drawHexaMosaic(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        background(canvas, material, 2, 6f * K, 0.68f)
        val count = 21
        val gap = 5f * K
        val columns = 7
        val rows = 3
        val radius = min(WIDTH * 0.94f / (columns * sqrt(3f)),
            HEIGHT * 0.75f / (2 + 1.5f * (rows - 1)))
        val hexWidth = sqrt(3f) * radius
        val hexHeight = radius * 2
        val totalHeight = radius * 2 + (rows - 1) * 1.5f * radius
        val top = (HEIGHT - totalHeight) / 2f - 56f * K
        for (row in 0 until rows) {
            val offset = (row % 2) * hexWidth / 2f
            val centers = (0 until columns).map { it * hexWidth + offset }
            val left = centers.min() - hexWidth / 2f
            val right = centers.max() + hexWidth / 2f
            val shift = (WIDTH - (right - left)) / 2f - left
            val cy = top + radius + row * 1.5f * radius
            for ((column, baseCenter) in centers.withIndex()) {
                val index = (row * columns + column) % count
                val cx = shift + baseCenter
                val path = hexPath(cx, cy, radius - gap / 2f)
                drawCoverPath(canvas, material.poster(index),
                    RectF(cx - hexWidth / 2f, cy - hexHeight / 2f,
                        cx + hexWidth / 2f, cy + hexHeight / 2f), path)
                linePaint.style = Paint.Style.STROKE
                linePaint.strokeWidth = 2f * K
                linePaint.color = Color.argb(70, 0, 0, 0)
                canvas.drawPath(path, linePaint)
            }
        }
        drawDefaultTitle(canvas, title, typeface)
    }

    // ---------------------------------------------------------------- 15 星环影院

    private fun drawOrbitCinema(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        background(canvas, material, 5, 24f * K, 0.84f)
        val heroSource = material.poster(0)
        val sides = listOf(
            -72f to material.poster(1), -45f to material.poster(2),
            -22f to material.poster(3), 22f to material.poster(4),
            45f to material.poster(5), 72f to material.poster(6),
        )
        val cx = WIDTH / 2f
        val cy = HEIGHT * 0.35f
        val rx = WIDTH * 0.39f
        val ry = HEIGHT * 0.225f
        val heroWidth = WIDTH * 0.2625f
        val heroHeight = HEIGHT * 0.75f
        mask(canvas, RectF(0f, 0f, WIDTH, HEIGHT), 64, 32) { x, y ->
            val px = x * WIDTH; val py = y * HEIGHT
            val distance = sqrt(((px - cx) / (560f * K)).pow(2) +
                ((py - (cy + 325f * K)) / (75f * K)).pow(2))
            (1f - distance).coerceIn(0f, 1f).pow(1.5f) * (120f / 255f)
        }
        for ((angle, source) in sides.sortedByDescending { abs(it.first) }) {
            val radians = angle * Math.PI.toFloat() / 180f
            val factor = 0.35f + 0.55f * cos(radians)
            val itemWidth = heroWidth * factor
            val itemHeight = heroHeight * factor
            val x = cx + sin(radians) * rx
            val y = cy + cos(radians) * ry
            val opacity = 0.55f + 0.45f * cos(radians)
            val border = max(2f * K, itemWidth * 0.008f)
            drawOrbitCard(canvas, source, x, y, itemWidth, itemHeight, angle * 0.14f, border, opacity)
        }
        drawOrbitCard(canvas, heroSource, cx, cy + ry, heroWidth, heroHeight, 0f, 3f * K, 1f)
        vignette(canvas, 0.26f)
        drawDefaultTitle(canvas, title, typeface)
    }

    private fun drawOrbitCard(canvas: Canvas, source: Bitmap, centerX: Float, centerY: Float,
                              cardWidth: Float, cardHeight: Float, angle: Float,
                              border: Float, opacity: Float) {
        val rect = RectF(-cardWidth / 2f, -cardHeight / 2f, cardWidth / 2f, cardHeight / 2f)
        canvas.save()
        canvas.translate(centerX, centerY)
        canvas.rotate(-angle)
        val outer = RectF(rect.left - border, rect.top - border,
            rect.right + border, rect.bottom + border)
        shadowRoundRect(canvas, outer, 2f * K, 0f, 7f * K, 16f * K, 0.5f * opacity)
        fill(canvas, outer, Color.argb((opacity * 255).toInt().coerceIn(0, 255), 255, 255, 255))
        coverPaint.alpha = (opacity * 255).toInt().coerceIn(0, 255)
        try {
            drawCover(canvas, source, rect)
        } finally {
            coverPaint.alpha = 255
        }
        linePaint.style = Paint.Style.STROKE
        linePaint.strokeWidth = 1f
        linePaint.color = Color.argb((46 * opacity).toInt().coerceIn(0, 255), 0, 0, 0)
        canvas.drawRect(rect, linePaint)
        canvas.restore()
    }

    // ---------------------------------------------------------------- 16 等距画廊

    private fun diamondPath(cx: Float, cy: Float, width: Float, height: Float): Path = Path().apply {
        moveTo(cx, cy - height / 2f)
        lineTo(cx + width / 2f, cy)
        lineTo(cx, cy + height / 2f)
        lineTo(cx - width / 2f, cy)
        close()
    }

    private fun drawIsometricGrid(canvas: Canvas, material: Material, title: String, typeface: Typeface) {
        background(canvas, material, 1, 24f * K, 0.48f)
        val images = (0 until 20).map(material::backdrop)
        val count = images.size
        val tile = HEIGHT * 0.18f
        val gap = 5f * K
        val isoWidth = tile * sqrt(3f)
        val isoHeight = tile
        val columns = 4
        val rows = ceil(count.toFloat() / columns).toInt()
        val gridCenterX = (columns - 1) / 2f
        val gridCenterY = (rows - 1) / 2f
        val originX = WIDTH / 2f + 100f * K
        val originY = HEIGHT * 0.5f
        val positions = ArrayList<Pair<RectF, Bitmap>>()
        for (row in 0 until rows) {
            for (column in 0 until columns) {
                val index = row * columns + column
                if (index >= count) break
                val ii = column - gridCenterX
                val jj = row - gridCenterY
                val x = originX + (ii - jj) * (isoWidth + gap) / 2f
                val y = originY + (ii + jj) * (isoHeight + gap) / 2f
                positions.add(RectF(x, y, x, y) to images[index])
            }
        }
        for ((point, _) in positions) {
            val path = diamondPath(point.left, point.top + 9f * K, isoWidth, isoHeight)
            fillPath(canvas, path, Color.argb(95, 0, 0, 0))
        }
        for ((point, source) in positions) {
            val path = diamondPath(point.left, point.top, isoWidth, isoHeight)
            val rect = RectF(point.left - isoWidth / 2f, point.top - isoHeight / 2f,
                point.left + isoWidth / 2f, point.top + isoHeight / 2f)
            drawCoverPath(canvas, adjusted(source, 1.06f, 1.04f), rect, path)
            linePaint.style = Paint.Style.STROKE
            linePaint.strokeWidth = 2f * K
            linePaint.color = Color.argb(34, 255, 255, 255)
            canvas.drawPath(path, linePaint)
        }
        drawDefaultTitle(canvas, title, typeface)
    }

    // ---------------------------------------------------------------- 字体

    @Volatile
    private var cachedTypeface: Typeface? = null

    private fun coverTypeface(context: Context): Typeface {
        cachedTypeface?.let { return it }
        val resolved = runCatching {
            // Resources.getFont 需要 API 26，老版本直接给 null 走下面的默认粗体兜底。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.resources.getFont(R.font.smiley_sans)
            } else {
                null
            }
        }.getOrNull() ?: Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        cachedTypeface = resolved
        return resolved
    }
}
