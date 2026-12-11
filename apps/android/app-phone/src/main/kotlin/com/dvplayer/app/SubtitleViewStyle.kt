package com.dvplayer.app

import android.graphics.Color
import android.graphics.Typeface
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import com.dvplayer.core.SubtitleColor
import com.dvplayer.core.SubtitleStyle

/**
 * Media3 的字幕样式映射。
 *
 * CaptionStyleCompat 没有独立的描边宽度 / 阴影偏移 / 阴影大小：
 * - 描边用 edgeType + edgeColor，宽度固定；
 * - 阴影用 EDGE_TYPE_DROP_SHADOW，位置和柔和度由系统绘制，不能单独调；
 * - 字号用相对高度比例，位置用底部 padding 近似（0 = 最下，0.5 = 半屏）。
 * mpv 内核没有这些限制，所以两端观感会略有差异，设置值本身是同一份。
 */
@UnstableApi
fun SubtitleView.applySubtitleStyle(style: SubtitleStyle) {
    val normalized = style.normalized()
    val textColor = SubtitleColor.parse(normalized.textColorHex)?.argb ?: Color.WHITE
    val outline = SubtitleColor.parse(normalized.outlineColor)?.argb ?: Color.BLACK
    val shadow = SubtitleColor.parse(normalized.shadowColor)?.argb ?: 0x80000000.toInt()

    val edgeType = when {
        normalized.outlineSize > 0.01 -> CaptionStyleCompat.EDGE_TYPE_OUTLINE
        normalized.shadowOffset > 0.01 -> CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW
        else -> CaptionStyleCompat.EDGE_TYPE_NONE
    }
    val edgeColor = if (edgeType == CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW) shadow else outline
    val family = normalized.resolvedFontFamily
    val typeface = when {
        family.isNotEmpty() -> Typeface.create(
            family,
            if (normalized.bold) Typeface.BOLD else Typeface.NORMAL,
        )
        normalized.bold -> Typeface.DEFAULT_BOLD
        else -> Typeface.DEFAULT
    }

    setStyle(
        CaptionStyleCompat(
            textColor,
            Color.TRANSPARENT,
            Color.TRANSPARENT,
            edgeType,
            edgeColor,
            typeface,
        ),
    )
    // 打开「覆盖 ASS 样式」时不再套用脚本自带的样式 / 字号。
    setApplyEmbeddedStyles(!normalized.assOverride)
    setApplyEmbeddedFontSizes(!normalized.assOverride)
    setFractionalTextSize(DEFAULT_TEXT_SIZE_FRACTION * normalized.size.toFloat())
    setBottomPaddingFraction(
        (((100 - normalized.position) / 100.0) * 0.5).toFloat().coerceIn(0f, 0.5f),
    )
}

private const val DEFAULT_TEXT_SIZE_FRACTION = 0.0533f
