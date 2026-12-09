package com.dvplayer.ui.phone.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.dvplayer.ui.phone.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Renders the two library-cover layouts using a bounded set of poster thumbnails. */
object LibraryCollage {

    // 2:1、300dp @2x；与 core/media/src/layout.rs 的 Metrics 一致。
    private const val WIDTH = 600
    private const val HEIGHT = 300

    suspend fun compose(
        repo: PhoneRepository,
        arts: List<String>,
        title: String,
        style: LibraryCollageStyle,
        cacheNamespace: String,
    ): Bitmap? {
        val picked = collageArtPaths(arts)
        if (picked.isEmpty()) return null
        val bitmaps = mutableListOf<Bitmap>()
        for (path in picked) {
            currentCoroutineContext().ensureActive()
            // Each tile is about 100 px wide; do not decode full-screen posters.
            repo.bitmap(path, 240, cacheNamespace)?.let(bitmaps::add)
        }
        currentCoroutineContext().ensureActive()
        if (bitmaps.isEmpty()) return null
        return withContext(Dispatchers.Default) {
            val output = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(output)
                val typeface = coverTypeface(repo.androidContext)
                if (style == LibraryCollageStyle.Tilt) {
                    drawTilt(canvas, bitmaps, title, typeface)
                } else {
                    drawSlice(canvas, bitmaps, title, typeface)
                }
                currentCoroutineContext().ensureActive()
                output
            } catch (error: Exception) {
                output.recycle()
                throw error
            }
        }
    }

    // —— 斜切海报墙 ——

    private fun drawSlice(canvas: Canvas, images: List<Bitmap>, title: String, typeface: Typeface) {
        val hue = dominantColor(images)

        val base = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, 0f, HEIGHT.toFloat(),
                shade(hue, 1.06f), shade(hue, 0.62f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat(), base)

        // 右侧底图：把第一张压到几十像素再放大，就是一次便宜的模糊。
        drawBlurredBackdrop(canvas, images[0])
        canvas.drawColor(Color.argb(108, Color.red(hue), Color.green(hue), Color.blue(hue)))

        // 海报墙先画，色板盖在上面，那一刀才看得见；反过来海报会糊满整张卡。
        drawSliceWall(canvas, images)

        // 左侧主色板：右边缘上宽下窄，就是「斜切」的那一刀。
        val edgeTop = WIDTH * 0.475f
        val edgeBottom = WIDTH * 0.425f
        val band = Path().apply {
            moveTo(0f, 0f)
            lineTo(edgeTop, 0f)
            lineTo(edgeBottom, HEIGHT.toFloat())
            lineTo(0f, HEIGHT.toFloat())
            close()
        }
        val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, WIDTH * 0.42f, 0f,
                shade(hue, 0.98f), shade(hue, 0.55f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawPath(band, bandPaint)

        // 斜边做一条软过渡，免得像用剪刀裁出来的硬边。
        val soft = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = WIDTH * 0.10f
            shader = LinearGradient(
                0f, 0f, WIDTH * 0.42f, 0f,
                Color.argb(235, Color.red(hue), Color.green(hue), Color.blue(hue)),
                Color.argb(0, Color.red(hue), Color.green(hue), Color.blue(hue)),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawLine(
            edgeTop - WIDTH * 0.045f, -HEIGHT * 0.08f,
            edgeBottom - WIDTH * 0.045f, HEIGHT * 1.08f, soft,
        )

        // 左侧再压一点暗，让白字在任何海报上都立得住。
        val veil = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, WIDTH * 0.5f, 0f,
                Color.argb(92, 0, 0, 0), Color.TRANSPARENT,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, WIDTH * 0.5f, HEIGHT.toFloat(), veil)

        val bottom = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, HEIGHT * 0.62f, 0f, HEIGHT.toFloat(),
                Color.TRANSPARENT, Color.argb(96, 0, 0, 0),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, HEIGHT * 0.62f, WIDTH.toFloat(), HEIGHT.toFloat(), bottom)

        // 海报墙整体再压一层：参考图里海报是往后退的，标题才是主角。
        val vignette = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                WIDTH * 0.18f, 0f, WIDTH.toFloat(), 0f,
                Color.TRANSPARENT, Color.argb(76, 0, 0, 0), Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat(), vignette)

        drawSliceTitle(canvas, title, typeface)
    }

    /** 逆时针 9° 的一墙海报：每一列上下错开，卡片各自微微歪一点。 */
    private fun drawSliceWall(canvas: Canvas, images: List<Bitmap>) {
        val tilt = -9f
        val posterHeight = HEIGHT * 0.52f
        val posterWidth = posterHeight * 2f / 3f
        val gap = posterHeight * 0.10f
        val stepX = posterWidth + gap
        val stepY = posterHeight + gap
        val drift = floatArrayOf(0.18f, 0.02f, 0.11f, -0.03f, 0.09f, -0.05f)

        canvas.save()
        canvas.rotate(tilt, WIDTH / 2f, HEIGHT / 2f)

        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(90, 0, 0, 0) }
        val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f
            color = Color.argb(46, 255, 255, 255)
        }
        val clip = Path()

        val columns = kotlin.math.ceil(WIDTH * 0.92 / stepX).toInt() + 2
        val rows = kotlin.math.ceil(HEIGHT * 1.25 / stepY).toInt() + 2
        for (column in 0 until columns) {
            val x = WIDTH * 0.33f + column * stepX
            val offset = drift[column % drift.size] * HEIGHT
            for (row in 0 until rows) {
                val y = -HEIGHT * 0.30f + row * stepY + offset
                val image = images[(column * 3 + row) % images.size]
                val wobble = ((column * 5 + row * 3) % 5 - 2) * 0.9f
                val rect = RectF(x, y, x + posterWidth, y + posterHeight)
                val radius = posterHeight * 0.055f

                canvas.save()
                canvas.rotate(wobble, rect.centerX(), rect.centerY())
                canvas.drawRoundRect(
                    RectF(x, y + posterHeight * 0.035f, x + posterWidth, y + posterHeight),
                    radius, radius, shadowPaint,
                )
                clip.reset()
                clip.addRoundRect(rect, radius, radius, Path.Direction.CW)
                canvas.save()
                canvas.clipPath(clip)
                drawCover(canvas, image, rect)
                canvas.restore()
                // 发丝描边：卡片叠在一起时靠这条细亮边分层次。
                canvas.drawRoundRect(rect, radius, radius, rimPaint)
                canvas.restore()
            }
        }

        canvas.restore()
    }

    /** Fit the library title into the left panel without splitting Unicode text. */
    private fun drawSliceTitle(canvas: Canvas, title: String, typeface: Typeface) {
        val text = title.trim().ifEmpty { "媒体库" }
        val maxWidth = WIDTH * 0.44f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = HEIGHT * 0.105f
            this.typeface = typeface
        }
        // 一行、统一的字号层级：只跟卡高走，永不随字数变化（参考图 em ≈ 0.19H）。
        val size = HEIGHT * 0.19f
        paint.textSize = size
        paint.setShadowLayer(6f, 0f, size * 0.06f, Color.argb(150, 0, 0, 0))
        val shown = ellipsize(paint, text, maxWidth)
        val metrics = paint.fontMetrics
        val baseline = HEIGHT * 0.5f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(shown, WIDTH * 0.055f, baseline, paint)
    }

    /** 按字符边界折行，超过 maxLines 才在最后一行加省略号。 */
    private fun wrapTitle(text: String, perLine: Int, maxLines: Int): List<String> {
        if (perLine <= 0 || maxLines <= 0) return emptyList()
        val chars = text.toList()
        val lines = mutableListOf<String>()
        var start = 0
        while (start < chars.size && lines.size < maxLines) {
            val remaining = chars.size - start
            val take = minOf(perLine, remaining)
            if (remaining <= take) {
                lines.add(chars.subList(start, start + take).joinToString(""))
                return lines
            }
            if (lines.size == maxLines - 1) {
                lines.add(chars.subList(start, start + maxOf(1, take - 1)).joinToString("") + "…")
                return lines
            }
            lines.add(chars.subList(start, start + take).joinToString(""))
            start += take
        }
        return lines
    }

    // —— 斜铺海报墙（原来的那一种，只换字体）——

    private fun drawTilt(canvas: Canvas, images: List<Bitmap>, title: String, typeface: Typeface) {
        canvas.drawColor(Color.rgb(12, 12, 16))

        val tilt = -12f
        val radians = Math.abs(tilt) * Math.PI / 180.0
        val coverWidth = WIDTH * Math.cos(radians) + HEIGHT * Math.sin(radians)
        val coverHeight = WIDTH * Math.sin(radians) + HEIGHT * Math.cos(radians)

        val posterHeight = HEIGHT * 0.5f
        val posterWidth = posterHeight * 2f / 3f
        val gap = posterHeight * 0.09f
        val stepX = posterWidth + gap
        val stepY = posterHeight + gap
        val columns = kotlin.math.ceil((coverWidth + gap) / stepX).toInt() + 1
        val rows = kotlin.math.ceil((coverHeight + gap) / stepY).toInt()
        val totalWidth = columns * stepX - gap
        val totalHeight = rows * stepY - gap

        canvas.save()
        canvas.rotate(tilt, WIDTH / 2f, HEIGHT / 2f)
        for (row in 0 until rows) {
            val shift = if (row % 2 == 1) -stepX / 2f else 0f
            for (column in 0 until columns) {
                val image = images[(column + row * 3) % images.size]
                val x = WIDTH / 2f - totalWidth / 2f + column * stepX + shift
                val y = HEIGHT / 2f - totalHeight / 2f + row * stepY
                drawTile(canvas, image, RectF(x, y, x + posterWidth, y + posterHeight))
            }
        }
        canvas.restore()

        canvas.drawColor(Color.argb(110, 6, 6, 10))

        val left = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, WIDTH * 0.46f, 0f,
                0x7A040408.toInt(), 0x00040408, Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, WIDTH * 0.46f, HEIGHT.toFloat(), left)

        val bottom = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, HEIGHT * 0.55f, 0f, HEIGHT.toFloat(),
                Color.TRANSPARENT, 0xC6000000.toInt(), Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, HEIGHT * 0.55f, WIDTH.toFloat(), HEIGHT.toFloat(), bottom)

        val text = title.trim().ifEmpty { "媒体库" }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = HEIGHT * 0.17f
            this.typeface = typeface
            setShadowLayer(4f, 0f, 2f, 0xAA000000.toInt())
        }
        val shown = ellipsize(paint, text, WIDTH * 0.82f)
        val y = HEIGHT - HEIGHT * 0.078f - paint.fontMetrics.descent
        canvas.drawText(shown, WIDTH * 0.062f, y, paint)
    }

    // —— 共用 ——

    private fun drawBlurredBackdrop(canvas: Canvas, image: Bitmap) {
        val small = Bitmap.createScaledBitmap(
            image,
            (image.width.coerceAtMost(56)).coerceAtLeast(1),
            (image.height.coerceAtMost(56)).coerceAtLeast(1),
            true,
        )
        // Cover both dimensions, including wide backdrop images used when a poster is absent.
        val scale = maxOf(WIDTH * 1.16f / image.width, HEIGHT * 1.16f / image.height)
        val drawWidth = image.width * scale
        val drawHeight = image.height * scale

        val left = (WIDTH - drawWidth) / 2f
        val top = (HEIGHT - drawHeight) / 2f
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        canvas.drawBitmap(small, null, RectF(left, top, left + drawWidth, top + drawHeight), paint)
        canvas.drawColor(Color.argb(26, 0, 0, 0))
        if (small !== image) small.recycle()
    }

    /** 海报主色：取前几张缩到 8×8 平均，饱和度不够就提上去。 */
    private fun dominantColor(images: List<Bitmap>): Int {
        var red = 0L
        var green = 0L
        var blue = 0L
        var count = 0L
        for (image in images.take(4)) {
            val tiny = Bitmap.createScaledBitmap(image, 8, 8, true)
            val pixels = IntArray(64)
            tiny.getPixels(pixels, 0, 8, 0, 0, 8, 8)
            for (pixel in pixels) {
                red += Color.red(pixel)
                green += Color.green(pixel)
                blue += Color.blue(pixel)
                count++
            }
            if (tiny !== image) tiny.recycle()
        }

        if (count == 0L) return Color.rgb(126, 28, 32)
        val hsv = FloatArray(3)
        Color.RGBToHSV(
            (red / count).toInt(),
            (green / count).toInt(),
            (blue / count).toInt(),
            hsv,
        )
        val lightness = hsv[2].coerceIn(0.38f, 0.5f)
        return Color.HSVToColor(
            floatArrayOf(hsv[0], kotlin.math.max(hsv[1], 0.66f), lightness),
        )
    }

    private fun shade(color: Int, factor: Float): Int = Color.rgb(
        (Color.red(color) * factor).toInt().coerceIn(0, 255),
        (Color.green(color) * factor).toInt().coerceIn(0, 255),
        (Color.blue(color) * factor).toInt().coerceIn(0, 255),
    )

    private fun ellipsize(paint: Paint, text: String, maxWidth: Float): String =
        ellipsizeLibraryTitle(text, maxWidth) { paint.measureText(it) }

    /** 裁切铺满 + 小圆角，接缝看起来是刻意留的。 */
    private fun drawTile(canvas: Canvas, bitmap: Bitmap, dst: RectF) {
        canvas.save()
        canvas.clipPath(
            Path().apply { addRoundRect(dst, 6f, 6f, Path.Direction.CW) },
        )
        drawCover(canvas, bitmap, dst)
        canvas.restore()
    }

    private fun drawCover(canvas: Canvas, bitmap: Bitmap, dst: RectF) {
        val scale = maxOf(dst.width() / bitmap.width, dst.height() / bitmap.height)
        val drawWidth = bitmap.width * scale
        val drawHeight = bitmap.height * scale
        val left = dst.left + (dst.width() - drawWidth) / 2f
        val top = dst.top + (dst.height() - drawHeight) / 2f
        val src = Rect(0, 0, bitmap.width, bitmap.height)
        canvas.drawBitmap(bitmap, src, RectF(left, top, left + drawWidth, top + drawHeight), null)
    }

    /**
     * 标题字体：随包发布的抖音美好体（res/font，OFL 1.1）。
     * 读不到就退回系统粗体，封面不会因为字体缺失而生成失败。
     */
    @Volatile
    private var cachedTypeface: Typeface? = null

    private fun coverTypeface(context: Context): Typeface {
        cachedTypeface?.let { return it }
        val resolved = runCatching {
            context.resources.getFont(R.font.douyin_sans_bold)
        }.getOrNull() ?: Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        cachedTypeface = resolved
        return resolved
    }
}
