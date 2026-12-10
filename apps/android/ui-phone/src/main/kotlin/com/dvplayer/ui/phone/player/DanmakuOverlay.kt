package com.dvplayer.ui.phone.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.ui.phone.danmaku.DanmakuAss

/** 视频内容矩形（不含内核留的黑边），纯数值便于测试。 */
internal data class DanmakuContentRect(
    val width: Float,
    val height: Float,
    val offsetX: Float,
    val offsetY: Float,
)

/**
 * 内核在整屏 Surface 里按 [aspect] 居中画内容；普通模式留黑边，Fill 放大裁切，
 * Stretch 拉伸铺满。返回弹幕应该使用的矩形和相对视频区的偏移。
 */
internal fun danmakuContentRect(
    boxWidth: Float,
    boxHeight: Float,
    aspect: Float,
    fill: Boolean,
    stretch: Boolean,
): DanmakuContentRect {
    val a = if (aspect > 0.1f) aspect else 16f / 9f
    val boxAspect = boxWidth / boxHeight
    val (w, h) = when {
        stretch -> boxWidth to boxHeight
        fill -> if (a > boxAspect) boxHeight * a to boxHeight else boxWidth to boxWidth / a
        else -> if (a > boxAspect) boxWidth to boxWidth / a else boxHeight * a to boxHeight
    }
    return DanmakuContentRect(w, h, (boxWidth - w) / 2, (boxHeight - h) / 2)
}

/** 事件在内容矩形里的 top 坐标；底部弹幕按区域底边锚定。 */
internal fun danmakuEventTop(
    mode: Int,
    eventY: Double,
    usableHeight: Double,
    lineHeight: Double,
    scale: Float,
): Float = (if (mode == 4) {
    ((usableHeight - eventY - lineHeight) * scale).coerceAtLeast(0.0)
} else {
    eventY * scale
}).toFloat()

/**
 * 弹幕覆盖层：直接按 [DanmakuAss.Plan] 在 Compose 里画，两个内核共用。
 *
 * 不再交给 libass / Media3 的 SubtitleView，因此字号、行距、滚动速度
 * 在所有内核、所有屏幕上完全一致。[contentWidth]/[contentHeight] 是视频
 * 的实际内容矩形（内核可能在整屏 Surface 里留黑边），弹幕只画在这块区域，
 * 超出部分被裁掉。
 */
@Composable
fun DanmakuOverlay(
    plan: DanmakuAss.Plan?,
    positionMs: Long,
    paused: Boolean,
    contentWidth: Dp,
    contentHeight: Dp,
    offsetX: Dp = 0.dp,
    offsetY: Dp = 0.dp,
) {
    if (plan == null) return
    val density = LocalDensity.current

    // 两次位置上报之间按帧插值，避免 200–250ms 一跳的阶梯感；暂停 / seek 时不外推。
    var frameOffsetMs by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(positionMs, paused) {
        frameOffsetMs = 0f
        if (paused) return@LaunchedEffect
        val start = System.nanoTime()
        while (true) {
            withFrameNanos { now ->
                frameOffsetMs = ((now - start) / 1_000_000L).coerceAtMost(400L).toFloat()
            }
        }
    }
    val seconds = (positionMs + frameOffsetMs.toLong()) / 1000.0

    // 脚本坐标（1920×1080）→ 视频内容矩形；字号和位置用同一比例。
    val scale = contentHeight.value / DanmakuAss.HEIGHT
    val lineHeight = with(density) { (plan.lineHeight * scale).dp.toSp() }
    val fontFamily = if (plan.font == com.dvplayer.core.DanmakuFont.SERIF) {
        androidx.compose.ui.text.font.FontFamily.Serif
    } else {
        androidx.compose.ui.text.font.FontFamily.Default
    }
    // 两层 Text 必须共用同一基准样式，否则 LocalTextStyle 的字距会让描边 /
    // 填充逐字错位。显式 0 字距，和 ASS 的普通弹幕一致。
    val baseStyle = TextStyle(letterSpacing = 0.sp, fontFamily = fontFamily)
    // Stroke 以字形轮廓为中心，可见外描边是 width/2；宽度 0 时不画描边。
    val outline = if (plan.strokeWidth > 0) {
        Stroke(width = with(density) { (2 * plan.strokeWidth * scale).dp.toPx() })
    } else {
        null
    }

    Box(
        modifier = Modifier
            .offset(x = offsetX, y = offsetY)
            .size(contentWidth, contentHeight)
            // 滚动弹幕起止在内容矩形外，必须裁掉，否则会从黑边里进出。
            .clipToBounds()
            // 弹幕是视觉层，不能让 TalkBack 把每帧变化的文字读出来。
            .clearAndSetSemantics {},
    ) {
        plan.events.forEach { event ->
            if (seconds < event.start || seconds > event.end) return@forEach
            val fontSize = with(density) { (event.size * scale).dp.toSp() }
            // 沿用 ASS 的估算宽度做滚动终点；不裁切，避免纯中文尾部被切。
            val textWidth = (event.textWidth * scale).dp
            val progress = ((seconds - event.start) / (event.end - event.start))
                .coerceIn(0.0, 1.0).toFloat()
            val y = danmakuEventTop(
                event.mode, event.y, plan.usableHeight, plan.lineHeight, scale.toFloat(),
            ).dp
            val x = when (event.mode) {
                5, 4 -> (contentWidth - textWidth) / 2
                else -> contentWidth - (contentWidth + textWidth) * progress
            }
            val align = if (event.mode == 1) TextAlign.Start else TextAlign.Center
            val modifier = Modifier
                .offset(x = x, y = y)
                .width(textWidth)

            // 两层：底层黑色描边，上层原色填充。Compose 的 drawStyle 是填充 /
            // 描边二选一，单层 Stroke 会丢掉填充和黑色描边。
            if (outline != null) {
                Text(
                    text = event.text,
                    color = Color.Black.copy(alpha = plan.opacity),
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Visible,
                    textAlign = align,
                    style = baseStyle.copy(drawStyle = outline),
                    modifier = modifier,
                )
            }
            Text(
                text = event.text,
                // 弹幕颜色是 0xRRGGBB，Compose 要 ARGB：补上不透明 alpha，
                // 再按「不透明度」设置压暗。
                color = Color(0xFF000000.toInt() or event.color).copy(alpha = plan.opacity),
                fontSize = fontSize,
                lineHeight = lineHeight,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Visible,
                textAlign = align,
                style = baseStyle,
                modifier = modifier,
            )
        }
    }
}
