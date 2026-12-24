package com.dvplayer.design

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 手机端色板：冰川蓝（#2563EB / #60A5FA）。
 *
 * 深浅是两套独立推出来的值，不是把浅色反色——深色下卡片用不透明蓝黑而非半透明白，
 * 分层靠 1px 描边（深色背景上阴影看不见）。
 *
 * 播放页固定用深色一套（[DvColors]），视频本身就是暗场，浅色主题不该让它变白。
 */
data class DvPalette(
    val isDark: Boolean,
    val background: Color,
    /** 卡片 / 输入框 / 设置行容器。 */
    val surface: Color,
    /** 卡片内的次级层：分类块、图标底、开关轨道。 */
    val surfaceAlt: Color,
    val text: Color,
    /** 正文里略淡的一档，用于副标题。 */
    val subtle: Color,
    /** 次要信息、未选中的图标。 */
    val muted: Color,
    /** 说明文字、计数。 */
    val faint: Color,
    val divider: Color,
    /** 强调色填充：按钮、进度条、选中块。 */
    val accent: Color,
    /** 强调色当文字 / 图标用：已按 [background] 保证 ≥ 4.5:1（见 [DvAccent]）。 */
    val accentInk: Color,
    /** 填充上的文字：深字或白字，由对比度决定。 */
    val onAccent: Color,
    /** 强调色的 10%（浅）/ 14%（深）填充，用于胶囊、选中块、图标底。 */
    val accentSoft: Color,
    val success: Color,
    val warning: Color,
    val danger: Color,
) {
    /** 浮空 tab 的玻璃底。 */
    val glass: Color get() = if (isDark) Color.White.copy(alpha = 0.07f) else Color.White.copy(alpha = 0.55f)

    /** 玻璃里选中项的填充块。 */
    val glassPill: Color get() = if (isDark) Color.White.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.62f)

    /** 玻璃顶部那道高光。 */
    val glassHighlight: Color
        get() = if (isDark) Color.White.copy(alpha = 0.10f) else Color.White.copy(alpha = 0.60f)
}

/**
 * 中性层：深浅两套固定，不随主题色变。
 *
 * 深色把背景压到接近黑（`#05070C`），卡片靠明度差分层而不是阴影；浅色是
 * 冷纸白，阴影只在浅色下用。强调色由 [DvAccent] 派生后覆盖，见 [forAccent]。
 */
object DvPalettes {

    private val LightNeutral = DvPalette(
        isDark = false,
        background = Color(0xFFF3F5F9),
        surface = Color(0xFFFFFFFF),
        surfaceAlt = Color(0xFFE9EEF6),
        text = Color(0xFF0E1520),
        subtle = Color(0xFF3C4553),
        muted = Color(0xFF5F6878),
        faint = Color(0xFF6B7482),
        divider = Color(0x0F000000),
        accent = Color(0xFF2563EB),
        accentInk = Color(0xFF2563EB),
        onAccent = Color(0xFFFFFFFF),
        accentSoft = Color(0x1A2563EB),
        success = Color(0xFF22A55B),
        warning = Color(0xFFD98E04),
        danger = Color(0xFFE5484D),
    )

    private val DarkNeutral = DvPalette(
        isDark = true,
        background = Color(0xFF05070C),
        surface = Color(0xFF0C1018),
        surfaceAlt = Color(0xFF12161F),
        text = Color(0xFFF4F7FC),
        subtle = Color(0xFFC8D2E2),
        muted = Color(0xFF93A0B5),
        faint = Color(0xFF6F7C92),
        divider = Color(0x12FFFFFF),
        accent = Color(0xFF2563EB),
        accentInk = Color(0xFF8BB8FF),
        onAccent = Color(0xFFFFFFFF),
        accentSoft = Color(0x242563EB),
        success = Color(0xFF4ADE80),
        warning = Color(0xFFFBBF24),
        danger = Color(0xFFF87171),
    )

    /** 默认主题色（[DvAccent.Default]）下的浅色调色板。 */
    val Light: DvPalette = LightNeutral.withAccent(DvAccent.defaultBase())

    /** 默认主题色下的深色调色板。 */
    val Dark: DvPalette = DarkNeutral.withAccent(DvAccent.defaultBase())

    /** 指定主色时的调色板：中性层不动，只换强调色那四档。 */
    fun forAccent(base: Color, isDark: Boolean): DvPalette {
        val neutral = if (isDark) DarkNeutral else LightNeutral
        return if (base == DvAccent.defaultBase()) {
            if (isDark) Dark else Light
        } else {
            neutral.withAccent(base)
        }
    }
}

/** 换掉强调色四档，其余（中性层、语义色）保持。 */
internal fun DvPalette.withAccent(base: Color): DvPalette {
    val c = DvAccent.derive(base, isDark, background)
    return copy(
        accent = c.fill,
        accentInk = c.ink,
        onAccent = c.onFill,
        accentSoft = c.soft,
    )
}

val LocalDvPalette = staticCompositionLocalOf { DvPalettes.Dark }

/**
 * 压在图片 / 视频上的内容色。
 *
 * 这类地方不能用调色板（浅色主题下 text 是黑的、subtle 是深灰），只能走白色 alpha；
 * 但 alpha 也不能随手写 —— 之前散成 18 档，同样的「次要文字」在 0.72 / 0.74 / 0.85
 * 之间乱跳。这里只保留四档，按层级用。
 */
object DvOnImage {
    /** 片名、卡片标题。 */
    val Primary = Color.White.copy(alpha = 0.98f)
    /** meta、简介、chips 文字。 */
    val Secondary = Color.White.copy(alpha = 0.72f)
    /** 角标、极次要说明。 */
    val Tertiary = Color.White.copy(alpha = 0.50f)
    /** 压在图片上的图标（返回、工具）。 */
    val Icon = Color.White.copy(alpha = 0.92f)
    /**
     * 播放面板底：`OnImagePanelBg` 令牌值（UI-DESIGN §2 令牌表，
     * `#141419` @96%）。播放页的深雾、错误层底色都引这一档，
     * 不再各自硬编码 hex。（加载指示 2026-12 起改轻量转圈，不再用玻璃胶囊底。）
     */
    val Panel = Color(0xF5141419)
    /** 图上半透明胶囊底（规格 chip / 源名）：`OnImagePillBg` 令牌值（黑 40%）。 */
    val Pill = Color(0x66000000)
}

/** 页面调色板的快捷入口：`val p = DvTheme.palette`。 */
object DvTheme {
    val palette: DvPalette
        @Composable @ReadOnlyComposable get() = LocalDvPalette.current
}

/**
 * 旧的四端共用深色取值，保留给播放页（控制层永远是暗的）。
 *
 * 注意这里只放播放页真正用到的几个名字；新页面请用 [DvTheme.palette]。
 */
object DvColors {
    val Background = Color(0xFF0A0E16)
    val Sidebar = Color(0xFF141926)
    val Card = Color(0xFF141926)
    val CardHover = Color(0xFF1C2433)
    val Divider = Color(0x12FFFFFF)
    /**
     * 播放页弹出面板里的分隔线：面板底是 [DvOnImage.Panel] 深雾，页面级
     * [Divider]（白 7%）压在上面太淡，面板分隔线单独亮一档。
     */
    val PanelDivider = Color(0xFF3B3B49)
    val Text = Color(0xFFEEF2F9)
    val Subtle = Color(0xFFC3CBD9)
    val Muted = Color(0xFF8A93A6)
    val Accent = Color(0xFF60A5FA)
    val Danger = Color(0xFFE5484D)
    val Success = Color(0xFF4ADE80)
}

/**
 * 圆角令牌（UI-DESIGN v4 §11.6：四档 + Capsule）。
 *
 * 数值单一来源是 `core/media/src/layout.rs` 的 `Tokens`，这里是 Android 端
 * 换算（dp 1:1 采用）；`DesignTokensTests` 逐项对账。代码里禁止越档裸值，
 * 一律引用这里的档位。
 */
object DvRadius {
    /** 设置卡 / 对话框：radius_card 14（跟桌面）。 */
    val Card = 14.dp
    /**
     * 大面板档：播放顶部大面板 / 底部抽屉（v4 §11.5 的 Android 裁决值 16）。
     * 不属于四档，是文档写死的端侧专用档，单独对账。
     */
    val Panel = 16.dp
    /** 海报 / 面板内容卡 / 封面裁剪：radius_poster 12。 */
    val Poster = 12.dp
    /** 输入 / chip / 分段 / 图标瓦片 / 小按钮：radius_control 9。 */
    val Control = 9.dp
    /** 角标 / 小标签：radius_badge 6。 */
    val Badge = 6.dp
    /** 胶囊：高度一半以上即归这档，不是新档位。 */
    val Capsule = 99.dp
}

/**
 * 页面级尺寸与间距令牌（UI-DESIGN v4 §11.2 / §11.5）。
 *
 * 数值单一来源是 `core/media/src/layout.rs` 的 `Tokens`（带 `_android` 后缀
 * 的字段是 Android 换算值）；`DesignTokensTests` 逐项对账。
 */
object DvSpace {
    /** 页面左右边距（对称）：space.gutter_android 18。 */
    val Gutter = 18.dp
    /** 卡内 padding：space.card_pad_android 12。 */
    val CardPad = 12.dp
    /** 卡内行间距：space.row_gap_android 12。 */
    val RowGap = 12.dp
    /** 分隔线上下 margin（单值，全端统一）：space.divider-margin 8。 */
    val DividerMargin = 8.dp
    /** 播放顶栏高：chrome.top-h 48（v4 §11.5 裁决写死，三端统一）。 */
    val ChromeTopHeight = 48.dp
    val TabHeight = 60.dp
    val TabInset = 11.dp
    /** 宽屏底部胶囊的最大宽度：不跟着屏幕拉满，也不会挤成一团。 */
    val TabBarMaxWidth = 500.dp
}

object DvType {
    // 字号阶梯与 core `Tokens`（layout.rs）逐项对账（UI-DESIGN v4 §11.1）：
    // 禁 12 / 13 / 15；Body 15sp 是手机正文惯例（v4 §11.1 Android 例外），
    // 只用于「桌面同语义」之外的手机端正文，不得挪给徽章等桌面语义文本。

    /** 详情页片名：整页唯一的最大号（type.display_android 30）。 */
    val Display = TextStyle(
        fontSize = 30.sp,
        lineHeight = 36.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.8).sp,
    )
    val PageTitle = TextStyle(
        // 与 core 的 TypeScale.page (27) 同一档；-1sp 是 Android 字重更粗的补偿。
        fontSize = 27.sp,
        lineHeight = 32.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.7).sp,
    )
    val SectionTitle = TextStyle(
        // core TypeScale.section = 16
        fontSize = 16.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.2).sp,
    )
    val CardTitle = TextStyle(
        // core TypeScale.card = 14
        fontSize = 14.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Medium,
    )
    /** 按钮 / 输入 / 分段 / chip（type.control 13.5）。 */
    val Control = TextStyle(
        fontSize = 13.5.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.Normal,
    )
    val Body = TextStyle(
        // 手机正文惯例 15sp（v4 §11.1 Android 例外；桌面正文 13.5–14）。
        fontSize = 15.sp,
        lineHeight = 21.sp,
        fontWeight = FontWeight.Normal,
    )
    val Caption = TextStyle(
        // core TypeScale.subtitle / meta = 12.5
        fontSize = 12.5.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Normal,
    )
    val Micro = TextStyle(
        // core TypeScale.badge = 11.5
        fontSize = 11.5.sp,
        lineHeight = 15.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.2.sp,
    )
    /** 缩略图角标（1080p / 播放中 / 时长）：唯一允许小于 10.5sp 的地方（type.badge 9）。 */
    val Badge = TextStyle(
        fontSize = 9.sp,
        lineHeight = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.3.sp,
    )
    /** 大号数字（集数、时长、码率）：表格数字，滚动时不跳（type.numeral 17）。 */
    val Numeral = TextStyle(
        fontSize = 17.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.5).sp,
        fontFeatureSettings = "tnum",
    )
}

private fun DvPalette.toColorScheme() = if (isDark) {
    darkColorScheme(
        primary = accent,
        onPrimary = onAccent,
        primaryContainer = accentSoft,
        onPrimaryContainer = accentInk,
        secondary = muted,
        background = background,
        onBackground = text,
        surface = surface,
        onSurface = text,
        surfaceVariant = surfaceAlt,
        onSurfaceVariant = subtle,
        outline = divider,
        error = danger,
    )
} else {
    lightColorScheme(
        primary = accent,
        onPrimary = onAccent,
        primaryContainer = accentSoft,
        onPrimaryContainer = accentInk,
        secondary = muted,
        background = background,
        onBackground = text,
        surface = surface,
        onSurface = text,
        surfaceVariant = surfaceAlt,
        onSurfaceVariant = subtle,
        outline = divider,
        error = danger,
    )
}

/**
 * @param accent 主题色的主色（[DvAccent.baseOf] 的结果）；文字色等由它派生。
 */
@Composable
fun DvTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    accent: Color = DvAccent.defaultBase(),
    content: @Composable () -> Unit,
) {
    val palette = remember(darkTheme, accent) { DvPalettes.forAccent(accent, darkTheme) }
    CompositionLocalProvider(LocalDvPalette provides palette) {
        MaterialTheme(colorScheme = palette.toColorScheme(), content = content)
    }
}

/** 播放页用：无论系统深浅，一律深色；强调色跟着设置走。 */
@Composable
fun DvPlayerTheme(
    accent: Color = DvAccent.defaultBase(),
    content: @Composable () -> Unit,
) {
    DvTheme(darkTheme = true, accent = accent, content = content)
}
