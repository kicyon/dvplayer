package com.dvplayer.ui.phone.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.dp

/**
 * 播放页的线性图标。
 *
 * 不引 `material-icons-extended`：播放页要的图标（快退 / 快进 / 锁 / 音轨 / 字幕）
 * 大半不在 core 图标集里，而 extended 在 Compose 1.8 之后停更。这里用 Canvas 画，
 * 尺寸、线宽和参考图一致，也不多带几百 KB。
 */
enum class DvIcon {
    Close, Play, Pause, Rewind, Forward, Next, Lock, Unlock, Volume, Pip,
    Fullscreen, Subtitle, Audio, Speed, Gear, More, Check,
    RotateToLandscape, RotateToPortrait, Episodes, Cast, Stop,
}

/**
 * 字形几何（光学归一化常数，来源=绘制坐标推演 + 真机截图回修）：
 * - pathRatio：字形主体纵向占 u 的比例，按墨迹范围计（含端点/圆点半径，
 *   不是线心距——Episodes 0.55、Cast 0.555 同此口径）；
 * - stroked：是否线性描边（实心字形视觉高度不含线宽贡献）；
 * - strokeFactor：线宽对视觉高度的贡献系数。圆形端帽/描边两端各扩
 *   w/2 → 1.0；只有单侧描边 → 0.5。
 * 视觉高度 = pathRatio×u + strokeFactor×线宽；表外字形不做归一。
 */
private data class GlyphGeom(
    val pathRatio: Float,
    val stroked: Boolean,
    val strokeFactor: Float = 1f,
)

private val GLYPH_GEOM = mapOf(
    DvIcon.Close to GlyphGeom(0.40f, true),
    DvIcon.Play to GlyphGeom(0.56f, false),
    DvIcon.Pause to GlyphGeom(0.60f, false),
    DvIcon.Rewind to GlyphGeom(0.48f, false),
    DvIcon.Forward to GlyphGeom(0.48f, false),
    DvIcon.Lock to GlyphGeom(0.67f, true),
    DvIcon.Unlock to GlyphGeom(0.71f, true),
    DvIcon.Cast to GlyphGeom(0.555f, true, 0.5f),
    DvIcon.Pip to GlyphGeom(0.50f, true),
    // 齿轮 strokeFactor 取 1.0（齿描边真几何是 1.5w）：密集字形同 bbox
    // 下显小，归一化有意多给半.lineWidth 光学补偿，对齐参照齿轮 4.58%。
    DvIcon.Gear to GlyphGeom(0.72f, true, 1.0f),
    DvIcon.RotateToLandscape to GlyphGeom(0.864f, true),
    DvIcon.RotateToPortrait to GlyphGeom(0.864f, true),
    // 0.55 = 三条线 + 圆点的墨迹范围（旧 0.44 只算了线心距，低估会让
    // u 顶满盒上限——异常信号；修正后 u=(20−2.4)/0.55=32dp < 40 盒）。
    DvIcon.Episodes to GlyphGeom(0.55f, true),
    DvIcon.Audio to GlyphGeom(0.64f, false),
    DvIcon.Subtitle to GlyphGeom(0.48f, true),
)

@Composable
fun DvIcon(
    icon: DvIcon,
    modifier: Modifier = Modifier,
    tint: Color = Color.White,
    sizeDp: Int = 24,
    /**
     * 目标视觉高度（dp，含线宽）：非空时做光学归一化——字形路径按
     * [GLYPH_GEOM] 的几何比例缩放并居中，使同簇图标的视觉高度一致。
     * 各字形路径占盒比例差近一倍（Close 0.40 vs Gear 0.72），只统一盒
     * 尺寸会让相邻图标视觉大小参差；按视觉高度归一才是「一样大」。
     */
    visualDp: Float? = null,
    /** 线宽（dp）绝对值：非空时不随盒缩放（同簇粗细一致）；空 = 旧口径 0.075u。 */
    strokeDp: Float? = null,
) {
    Canvas(modifier = modifier.size(sizeDp.dp)) {
        val box = this.size.minDimension
        val strokePx = strokeDp?.let { it.dp.toPx() }
        var u = box
        var offsetX = 0f
        var offsetY = 0f
        if (visualDp != null) {
            val geom = GLYPH_GEOM[icon]
            if (geom != null) {
                val target = visualDp.dp.toPx()
                // 线性字形视觉高度 = 路径段 + 线宽贡献（逐字形系数见
                // [GlyphGeom]）；实心字形无描边贡献，整盒给路径。
                val pathPx = if (geom.stroked && strokePx != null) {
                    (target - geom.strokeFactor * strokePx).coerceAtLeast(target * 0.4f)
                } else {
                    target
                }
                u = pathPx / geom.pathRatio
                offsetX = (box - u) / 2f
                offsetY = (box - u) / 2f
            }
        }
        val resolvedStroke = strokePx ?: (u * 0.075f)
        // 线宽 0.075u（默认）与内容页 DvGlyph 同一档；归一化调用给绝对
        // dp，同簇粗细不随盒变。
        val stroke = Stroke(
            width = resolvedStroke,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        // 归一化后 u < 盒，画布 center（盒/2）不再是字形中心；凡以中心为
        // 基准的绘制（齿轮圆、旋转 pivot）必须用 u 基中心，否则错位。
        val glyphCenter = Offset(u * 0.5f, u * 0.5f)
        translate(left = offsetX, top = offsetY) {
            when (icon) {
            DvIcon.Close -> {
                line(tint, u, 0.3f, 0.3f, 0.7f, 0.7f, stroke)
                line(tint, u, 0.7f, 0.3f, 0.3f, 0.7f, stroke)
            }
            DvIcon.Play -> fill(tint, u) {
                moveTo(u * 0.32f, u * 0.22f)
                lineTo(u * 0.78f, u * 0.5f)
                lineTo(u * 0.32f, u * 0.78f)
                close()
            }
            DvIcon.Pause -> {
                roundBar(tint, u, 0.30f, 0.20f, 0.115f, 0.60f)
                roundBar(tint, u, 0.585f, 0.20f, 0.115f, 0.60f)
            }
            // 双三角指向左：顶点在左，底边在右。
            DvIcon.Rewind -> {
                fill(tint, u) {
                    moveTo(u * 0.50f, u * 0.26f)
                    lineTo(u * 0.19f, u * 0.5f)
                    lineTo(u * 0.50f, u * 0.74f)
                    close()
                }
                fill(tint, u) {
                    moveTo(u * 0.81f, u * 0.26f)
                    lineTo(u * 0.50f, u * 0.5f)
                    lineTo(u * 0.81f, u * 0.74f)
                    close()
                }
            }
            // 双三角指向右：顶点在右，底边在左。
            DvIcon.Forward -> {
                fill(tint, u) {
                    moveTo(u * 0.19f, u * 0.26f)
                    lineTo(u * 0.50f, u * 0.5f)
                    lineTo(u * 0.19f, u * 0.74f)
                    close()
                }
                fill(tint, u) {
                    moveTo(u * 0.50f, u * 0.26f)
                    lineTo(u * 0.81f, u * 0.5f)
                    lineTo(u * 0.50f, u * 0.74f)
                    close()
                }
            }
            DvIcon.Next -> {
                fill(tint, u) {
                    moveTo(u * 0.24f, u * 0.26f)
                    lineTo(u * 0.62f, u * 0.5f)
                    lineTo(u * 0.24f, u * 0.74f)
                    close()
                }
                line(tint, u, 0.70f, 0.26f, 0.70f, 0.74f, stroke)
            }
            DvIcon.Lock -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(u * 0.28f, u * 0.45f),
                    size = Size(u * 0.44f, u * 0.41f),
                    cornerRadius = CornerRadius(u * 0.07f),
                    style = stroke,
                )
                drawArc(
                    color = tint,
                    startAngle = 180f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(u * 0.35f, u * 0.19f),
                    size = Size(u * 0.30f, u * 0.30f),
                    style = stroke,
                )
            }
            // 未锁定：锁体同 [DvIcon.Lock]，锁梁右上移且右腿脱开锁体
            // （Material lock_open 的读法——一眼区分锁住 / 没锁住）。
            DvIcon.Unlock -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(u * 0.28f, u * 0.45f),
                    size = Size(u * 0.44f, u * 0.41f),
                    cornerRadius = CornerRadius(u * 0.07f),
                    style = stroke,
                )
                drawArc(
                    color = tint,
                    startAngle = 180f,
                    sweepAngle = 210f,
                    useCenter = false,
                    topLeft = Offset(u * 0.39f, u * 0.15f),
                    size = Size(u * 0.30f, u * 0.30f),
                    style = stroke,
                )
            }
            DvIcon.Volume -> {
                fill(tint, u) {
                    moveTo(u * 0.16f, u * 0.42f)
                    lineTo(u * 0.34f, u * 0.42f)
                    lineTo(u * 0.50f, u * 0.28f)
                    lineTo(u * 0.50f, u * 0.72f)
                    lineTo(u * 0.34f, u * 0.58f)
                    lineTo(u * 0.16f, u * 0.58f)
                    close()
                }
                drawArc(
                    color = tint,
                    startAngle = -55f,
                    sweepAngle = 110f,
                    useCenter = false,
                    topLeft = Offset(u * 0.50f, u * 0.37f),
                    size = Size(u * 0.20f, u * 0.26f),
                    style = stroke,
                )
                drawArc(
                    color = tint,
                    startAngle = -55f,
                    sweepAngle = 110f,
                    useCenter = false,
                    topLeft = Offset(u * 0.50f, u * 0.28f),
                    size = Size(u * 0.32f, u * 0.44f),
                    style = stroke,
                )
            }
            DvIcon.Cast -> {
                // 屏幕左下角留口 + 两道弧形信号；和 Material 的 cast 图标同构。
                val screen = Path().apply {
                    moveTo(u * 0.15f, u * 0.68f)
                    lineTo(u * 0.15f, u * 0.26f)
                    lineTo(u * 0.85f, u * 0.26f)
                    lineTo(u * 0.85f, u * 0.74f)
                    lineTo(u * 0.46f, u * 0.74f)
                }
                drawPath(screen, color = tint, style = stroke)
                drawCircle(
                    color = tint,
                    radius = u * 0.055f,
                    center = Offset(u * 0.17f, u * 0.76f),
                )
                listOf(0.15f, 0.27f).forEach { radius ->
                    drawArc(
                        color = tint,
                        startAngle = -90f,
                        sweepAngle = 90f,
                        useCenter = false,
                        topLeft = Offset(u * 0.17f - u * radius, u * 0.76f - u * radius),
                        size = Size(u * radius * 2f, u * radius * 2f),
                        style = stroke,
                    )
                }
            }
            DvIcon.Pip -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(u * 0.14f, u * 0.24f),
                    size = Size(u * 0.72f, u * 0.50f),
                    cornerRadius = CornerRadius(u * 0.07f),
                    style = stroke,
                )
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(u * 0.54f, u * 0.50f),
                    size = Size(u * 0.25f, u * 0.16f),
                    cornerRadius = CornerRadius(u * 0.03f),
                )
            }
            DvIcon.Fullscreen -> {
                corner(tint, stroke, u, 0.22f, 0.22f, 1f, 1f)
                corner(tint, stroke, u, 0.78f, 0.22f, -1f, 1f)
                corner(tint, stroke, u, 0.78f, 0.78f, -1f, -1f)
                corner(tint, stroke, u, 0.22f, 0.78f, 1f, -1f)
            }
            DvIcon.Subtitle -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(u * 0.14f, u * 0.24f),
                    size = Size(u * 0.72f, u * 0.48f),
                    cornerRadius = CornerRadius(u * 0.08f),
                    style = stroke,
                )
                line(tint, u, 0.28f, 0.46f, 0.72f, 0.46f, stroke)
                line(tint, u, 0.28f, 0.58f, 0.58f, 0.58f, stroke)
            }
            // 均衡器竖条：和其余线性图标同一套笔触，比音符更贴合「音轨」。
            DvIcon.Audio -> {
                val barWidth = u * 0.09f
                val heights = listOf(0.30f, 0.58f, 0.40f, 0.64f)
                heights.forEachIndexed { index, h ->
                    val x = u * (0.20f + index * 0.20f)
                    drawRoundRect(
                        color = tint,
                        topLeft = Offset(x - barWidth / 2f, u * (0.5f - h / 2f)),
                        size = Size(barWidth, u * h),
                        cornerRadius = CornerRadius(barWidth / 2f),
                    )
                }
            }
            DvIcon.Speed -> {
                drawCircle(color = tint, radius = u * 0.30f, center = glyphCenter, style = stroke)
                line(tint, u, 0.5f, 0.5f, 0.5f, 0.30f, stroke)
                line(tint, u, 0.5f, 0.5f, 0.66f, 0.56f, stroke)
            }
            DvIcon.Gear -> {
                // 外圈 + 内孔 + 8 个短齿；只画辐条会变成「太阳」。
                drawCircle(color = tint, radius = u * 0.26f, center = glyphCenter, style = stroke)
                drawCircle(color = tint, radius = u * 0.085f, center = glyphCenter)
                for (i in 0 until 8) {
                    val a = Math.toRadians(i * 45.0)
                    val c = Math.cos(a).toFloat()
                    val s = Math.sin(a).toFloat()
                    drawLine(
                        color = tint,
                        start = Offset(u * (0.5f + c * 0.25f), u * (0.5f + s * 0.25f)),
                        end = Offset(u * (0.5f + c * 0.36f), u * (0.5f + s * 0.36f)),
                        strokeWidth = stroke.width * 1.5f,
                        cap = StrokeCap.Round,
                    )
                }
            }
            DvIcon.More -> {
                for (x in listOf(0.30f, 0.50f, 0.70f)) {
                    drawCircle(color = tint, radius = u * 0.055f, center = Offset(u * x, u * 0.5f))
                }
            }
            // 横竖屏切换两态：手机矩形表「点一下转到哪个方向」，
            // 斜双箭头弧共用 [rotateArcs]。当前竖屏 → 横手机（转到横屏）；
            // 当前横屏 → 竖手机（转回竖屏）。
            DvIcon.RotateToLandscape -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(u * 0.28f, u * 0.39f),
                    size = Size(u * 0.44f, u * 0.22f),
                    cornerRadius = CornerRadius(u * 0.055f),
                    style = stroke,
                )
                rotateArcs(tint, u, stroke)
            }
            DvIcon.RotateToPortrait -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(u * 0.39f, u * 0.28f),
                    size = Size(u * 0.22f, u * 0.44f),
                    cornerRadius = CornerRadius(u * 0.055f),
                    style = stroke,
                )
                rotateArcs(tint, u, stroke)
            }
            // 列表：每行一个点 + 一条线。
            DvIcon.Episodes -> {
                for (i in 0 until 3) {
                    val y = u * (0.28f + i * 0.22f)
                    drawCircle(color = tint, radius = u * 0.055f, center = Offset(u * 0.22f, y))
                    drawLine(
                        color = tint,
                        start = Offset(u * 0.40f, y),
                        end = Offset(u * 0.80f, y),
                        strokeWidth = stroke.width * 0.9f,
                        cap = StrokeCap.Round,
                    )
                }
            }
            DvIcon.Check -> {
                val path = Path().apply {
                    moveTo(u * 0.26f, u * 0.52f)
                    lineTo(u * 0.43f, u * 0.68f)
                    lineTo(u * 0.74f, u * 0.34f)
                }
                drawPath(path, tint, style = stroke)
            }
            DvIcon.Stop -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(u * 0.30f, u * 0.30f),
                    size = Size(u * 0.40f, u * 0.40f),
                    cornerRadius = CornerRadius(u * 0.08f),
                )
            }
            }
        }
    }
}

private fun DrawScope.line(
    color: Color,
    u: Float,
    x1: Float,
    y1: Float,
    x2: Float,
    y2: Float,
    style: Stroke,
) = drawLine(
    color = color,
    start = Offset(u * x1, u * y1),
    end = Offset(u * x2, u * y2),
    strokeWidth = style.width,
    cap = StrokeCap.Round,
)

private fun DrawScope.fill(color: Color, u: Float, build: Path.() -> Unit) {
    val path = Path().apply(build)
    drawPath(path, color)
}

/**
 * 横竖屏切换图标的对角双箭头弧 + 弧末实心箭头（两态共用）。
 * 小尺寸下「弧线 + 箭头」容易糊成锁或刷新，配合各态的手机矩形兜住语义。
 */
private fun DrawScope.rotateArcs(color: Color, u: Float, style: Stroke) {
    val r = 0.42f
    drawArc(
        color = color,
        startAngle = 196f,
        sweepAngle = 56f,
        useCenter = false,
        topLeft = Offset(u * (0.5f - r), u * (0.5f - r)),
        size = Size(u * 2 * r, u * 2 * r),
        style = style,
    )
    drawArc(
        color = color,
        startAngle = 16f,
        sweepAngle = 56f,
        useCenter = false,
        topLeft = Offset(u * (0.5f - r), u * (0.5f - r)),
        size = Size(u * 2 * r, u * 2 * r),
        style = style,
    )
    // 弧末端的实心箭头，沿切线方向。
    fun head(deg: Float) {
        val a = Math.toRadians(deg.toDouble())
        val cx = u * (0.5f + r * Math.cos(a).toFloat())
        val cy = u * (0.5f + r * Math.sin(a).toFloat())
        val t = Math.toRadians((deg + 90f).toDouble())
        val dx = Math.cos(t).toFloat()
        val dy = Math.sin(t).toFloat()
        val half = u * 0.095f
        val len = u * 0.20f
        drawPath(
            Path().apply {
                moveTo(cx + dx * len, cy + dy * len)
                lineTo(cx - dy * half, cy + dx * half)
                lineTo(cx + dy * half, cy - dx * half)
                close()
            },
            color,
        )
    }
    head(252f)
    head(72f)
}

private fun DrawScope.roundBar(
    color: Color,
    u: Float,
    x: Float,
    y: Float,
    w: Float,
    h: Float,
) = drawRoundRect(
    color = color,
    topLeft = Offset(u * x, u * y),
    size = Size(u * w, u * h),
    cornerRadius = CornerRadius(u * 0.035f),
)

/** 全屏图标的四角：从角点向两个方向各画一段。 */
private fun DrawScope.corner(
    color: Color,
    stroke: Stroke,
    u: Float,
    x: Float,
    y: Float,
    dx: Float,
    dy: Float,
) {
    val arm = u * 0.17f
    drawLine(
        color = color,
        start = Offset(u * x, u * y),
        end = Offset(u * x + arm * dx, u * y),
        strokeWidth = stroke.width,
        cap = StrokeCap.Round,
    )
    drawLine(
        color = color,
        start = Offset(u * x, u * y),
        end = Offset(u * x, u * y + arm * dy),
        strokeWidth = stroke.width,
        cap = StrokeCap.Round,
    )
}
