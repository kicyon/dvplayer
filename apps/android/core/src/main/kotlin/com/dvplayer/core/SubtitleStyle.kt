package com.dvplayer.core

import kotlin.math.roundToInt

/**
 * 字幕预设：只改描边 / 阴影，字号、字体、透明度保持用户当前值。
 */
enum class SubtitlePreset(val id: String, val label: String) {
    DEFAULT("default", "默认"),
    OUTLINE("outline", "描边"),
    SHADOW("shadow", "阴影");

    val outlineSize: Double
        get() = when (this) {
            DEFAULT -> 1.65
            OUTLINE -> 2.5
            SHADOW -> 0.0
        }

    val outlineColor: String get() = "#FF000000"

    val shadowOffset: Double
        get() = when (this) {
            DEFAULT, OUTLINE -> 0.0
            SHADOW -> 2.5
        }

    val shadowSize: Double
        get() = when (this) {
            DEFAULT, OUTLINE -> 0.0
            SHADOW -> 2.0
        }

    val shadowColor: String
        get() = when (this) {
            DEFAULT, OUTLINE -> "#80000000"
            SHADOW -> "#B3000000"
        }

    companion object {
        fun fromId(id: String?): SubtitlePreset =
            entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

data class SubtitleFontOption(val id: String, val label: String, val family: String)

/**
 * #RRGGBB / #AARRGGBB（mpv 的颜色语法，alpha 在前）。
 */
data class SubtitleColor(
    val alpha: Int,
    val red: Int,
    val green: Int,
    val blue: Int,
) {
    val argb: Int
        get() = ((alpha and 0xFF) shl 24) or
            ((red and 0xFF) shl 16) or
            ((green and 0xFF) shl 8) or
            (blue and 0xFF)

    val hex: String
        get() = "#%02X%02X%02X%02X".format(alpha, red, green, blue)

    val luminance: Double
        get() = 0.299 * red + 0.587 * green + 0.114 * blue

    fun withAlpha(alpha: Double): SubtitleColor =
        copy(alpha = (alpha.coerceIn(0.0, 1.0) * 255).roundToInt())

    companion object {
        fun parse(hex: String?): SubtitleColor? {
            if (hex == null) return null
            val raw = hex.removePrefix("#")
            if (raw.length != 6 && raw.length != 8) return null
            val value = raw.toLongOrNull(16) ?: return null
            return if (raw.length == 6) {
                SubtitleColor(
                    alpha = 255,
                    red = ((value shr 16) and 0xFF).toInt(),
                    green = ((value shr 8) and 0xFF).toInt(),
                    blue = (value and 0xFF).toInt(),
                )
            } else {
                SubtitleColor(
                    alpha = ((value shr 24) and 0xFF).toInt(),
                    red = ((value shr 16) and 0xFF).toInt(),
                    green = ((value shr 8) and 0xFF).toInt(),
                    blue = (value and 0xFF).toInt(),
                )
            }
        }

        fun isValid(hex: String?): Boolean = parse(hex) != null

        fun white(alpha: Double): String =
            SubtitleColor(255, 255, 255, 255).withAlpha(alpha).hex
    }
}

/**
 * 字幕外观。三端同名同默认值；Android 存在 SharedPreferences（键名同字段名）。
 *
 * - [size]：相对原字幕字号（0.6–1.6）；
 * - [opacity]：0.2–1.0，下限留 0.2，避免调成全透明后以为字幕坏了；
 * - [shadowSize] 是「阴影柔和度」：mpv 没有独立的阴影大小，映射到 `sub-blur`；
 * - [assOverride]：内嵌 ASS 默认尊重脚本样式，打开后才强制套用用户样式。
 */
data class SubtitleStyle(
    val font: String = "",
    val size: Double = 1.0,
    val bold: Boolean = false,
    val opacity: Double = 1.0,
    val preset: SubtitlePreset = SubtitlePreset.DEFAULT,
    val outlineSize: Double = 1.65,
    val outlineColor: String = "#FF000000",
    val shadowOffset: Double = 0.0,
    val shadowSize: Double = 0.0,
    val shadowColor: String = "#80000000",
    val assOverride: Boolean = false,
    val position: Double = 100.0,
    val secondaryRatio: Double = 0.8,
    val secondaryPosition: Double = 90.0,
) {
    fun normalized(): SubtitleStyle {
        val fallback = SubtitleStyle()
        return copy(
            font = if (fontOptions.any { it.id == font }) font else fallback.font,
            size = clamp(size, MIN_SIZE, MAX_SIZE, fallback.size),
            opacity = clamp(opacity, MIN_OPACITY, MAX_OPACITY, fallback.opacity),
            outlineSize = clamp(outlineSize, 0.0, MAX_OUTLINE_SIZE, fallback.outlineSize),
            outlineColor = if (SubtitleColor.isValid(outlineColor)) {
                outlineColor
            } else {
                fallback.outlineColor
            },
            shadowOffset = clamp(shadowOffset, 0.0, MAX_SHADOW_OFFSET, fallback.shadowOffset),
            shadowSize = clamp(shadowSize, 0.0, MAX_SHADOW_SIZE, fallback.shadowSize),
            shadowColor = if (SubtitleColor.isValid(shadowColor)) {
                shadowColor
            } else {
                fallback.shadowColor
            },
            position = clamp(position, 0.0, 100.0, fallback.position),
            secondaryRatio = clamp(
                secondaryRatio, MIN_SECONDARY_RATIO, MAX_SECONDARY_RATIO, fallback.secondaryRatio,
            ),
            secondaryPosition = clamp(secondaryPosition, 0.0, 100.0, fallback.secondaryPosition),
        )
    }

    /** 选预设：只改描边 / 阴影，用户调好的字号、字体、透明度保留。 */
    fun applying(preset: SubtitlePreset): SubtitleStyle = copy(
        preset = preset,
        outlineSize = preset.outlineSize,
        outlineColor = preset.outlineColor,
        shadowOffset = preset.shadowOffset,
        shadowSize = preset.shadowSize,
        shadowColor = preset.shadowColor,
    ).normalized()

    val resolvedFontFamily: String
        get() = fontOptions.firstOrNull { it.id == font }?.family ?: ""

    /** 白色文字 + 不透明度。 */
    val textColorHex: String get() = SubtitleColor.white(opacity)

    companion object {
        const val MIN_SIZE = 0.6
        const val MAX_SIZE = 1.6
        const val MIN_OPACITY = 0.2
        const val MAX_OPACITY = 1.0
        const val MAX_OUTLINE_SIZE = 8.0
        const val MAX_SHADOW_OFFSET = 10.0
        const val MAX_SHADOW_SIZE = 10.0
        const val MIN_SECONDARY_RATIO = 0.4
        const val MAX_SECONDARY_RATIO = 1.2

        val fontOptions = listOf(
            SubtitleFontOption("", "系统默认", ""),
            SubtitleFontOption("rounded", "圆体", "sans-serif-medium"),
            SubtitleFontOption("serif", "衬线", "serif"),
            SubtitleFontOption("mono", "等宽", "monospace"),
        )

        val outlinePalette = listOf(
            "#FF000000", "#FFFFFFFF", "#FF8E8E93",
            "#FFFFD60A", "#FF0A84FF", "#FFFF453A",
        )

        val shadowPalette = listOf(
            "#80000000", "#B3000000", "#FF000000",
            "#998E8E93", "#99FFFFFF",
        )

        private fun clamp(value: Double, min: Double, max: Double, fallback: Double): Double {
            if (value.isNaN() || value.isInfinite()) return fallback
            return value.coerceIn(min, max)
        }
    }
}

/**
 * SharedPreferences 键名和字幕样式字段一一对应；解码时坏字段只回退自己。
 */
object SubtitleStyleCodec {
    const val KEY_FONT = "font"
    const val KEY_SIZE = "size"
    const val KEY_BOLD = "bold"
    const val KEY_OPACITY = "opacity"
    const val KEY_PRESET = "preset"
    const val KEY_OUTLINE_SIZE = "outlineSize"
    const val KEY_OUTLINE_COLOR = "outlineColor"
    const val KEY_SHADOW_OFFSET = "shadowOffset"
    const val KEY_SHADOW_SIZE = "shadowSize"
    const val KEY_SHADOW_COLOR = "shadowColor"
    const val KEY_ASS_OVERRIDE = "assOverride"
    const val KEY_POSITION = "position"
    const val KEY_SECONDARY_RATIO = "secondaryRatio"
    const val KEY_SECONDARY_POSITION = "secondaryPosition"

    fun decode(values: Map<String, Any?>): SubtitleStyle {
        val fallback = SubtitleStyle()
        return SubtitleStyle(
            font = values.string(KEY_FONT) ?: fallback.font,
            size = values.double(KEY_SIZE) ?: fallback.size,
            bold = values.boolean(KEY_BOLD) ?: fallback.bold,
            opacity = values.double(KEY_OPACITY) ?: fallback.opacity,
            preset = SubtitlePreset.fromId(values.string(KEY_PRESET)),
            outlineSize = values.double(KEY_OUTLINE_SIZE) ?: fallback.outlineSize,
            outlineColor = values.string(KEY_OUTLINE_COLOR) ?: fallback.outlineColor,
            shadowOffset = values.double(KEY_SHADOW_OFFSET) ?: fallback.shadowOffset,
            shadowSize = values.double(KEY_SHADOW_SIZE) ?: fallback.shadowSize,
            shadowColor = values.string(KEY_SHADOW_COLOR) ?: fallback.shadowColor,
            assOverride = values.boolean(KEY_ASS_OVERRIDE) ?: fallback.assOverride,
            position = values.double(KEY_POSITION) ?: fallback.position,
            secondaryRatio = values.double(KEY_SECONDARY_RATIO) ?: fallback.secondaryRatio,
            secondaryPosition = values.double(KEY_SECONDARY_POSITION) ?: fallback.secondaryPosition,
        ).normalized()
    }

    fun encode(style: SubtitleStyle): Map<String, Any> {
        val normalized = style.normalized()
        return mapOf(
            KEY_FONT to normalized.font,
            KEY_SIZE to normalized.size,
            KEY_BOLD to normalized.bold,
            KEY_OPACITY to normalized.opacity,
            KEY_PRESET to normalized.preset.id,
            KEY_OUTLINE_SIZE to normalized.outlineSize,
            KEY_OUTLINE_COLOR to normalized.outlineColor,
            KEY_SHADOW_OFFSET to normalized.shadowOffset,
            KEY_SHADOW_SIZE to normalized.shadowSize,
            KEY_SHADOW_COLOR to normalized.shadowColor,
            KEY_ASS_OVERRIDE to normalized.assOverride,
            KEY_POSITION to normalized.position,
            KEY_SECONDARY_RATIO to normalized.secondaryRatio,
            KEY_SECONDARY_POSITION to normalized.secondaryPosition,
        )
    }

    private fun Map<String, Any?>.string(key: String): String? = this[key] as? String

    private fun Map<String, Any?>.double(key: String): Double? = when (val value = this[key]) {
        is Double -> value
        is Float -> value.toDouble()
        is Int -> value.toDouble()
        is Long -> value.toDouble()
        is String -> value.toDoubleOrNull()
        else -> null
    }

    private fun Map<String, Any?>.boolean(key: String): Boolean? = when (val value = this[key]) {
        is Boolean -> value
        is String -> when (value.lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
        else -> null
    }
}
