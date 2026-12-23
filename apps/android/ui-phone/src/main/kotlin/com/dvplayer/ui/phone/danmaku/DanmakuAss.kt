package com.dvplayer.ui.phone.danmaku

import com.dvplayer.core.DanmakuFont
import com.dvplayer.core.DanmakuSettings
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 弹幕排版：滚动 / 顶部 / 底部三种，按行错开，避免同一秒叠在一起。
 *
 * 移植自桌面端 `DanmakuAss`（macOS Swift / Windows C# 同一套算法）：
 * - 显示区域是画面高度的百分比（10–100），只限制弹幕占用的高度；
 * - 全片均匀取样至多 [MAX_COMMENTS] 条，避免弹幕全堆在片头；
 * - 固定弹幕（顶 / 底）先占 4 秒轨道窗口，滚动弹幕整段避开；
 * - 滚动按恒定像素速度移动（100% 时平均约 9 秒一屏），同轨前后两条不会追尾；
 * - 轨道占满时丢弃这一条，不回落到第 0 轨硬叠。
 *
 * [plan] 是唯一排版来源：播放器 UI 用它在 Compose 里画弹幕；[build] 把同一份
 * 排版写成 ASS，给仍走 ASS 的调试 / 外部工具用。两个内核不再各自渲染 ASS，
 * 因此字号、位置、滚动完全一致。
 */
object DanmakuAss {
    const val WIDTH = 1920.0
    const val HEIGHT = 1080.0

    /** 全片均匀取样上限（旧实现只取最早的 3000 条，尾部整段空）。 */
    const val MAX_COMMENTS = 1000

    /** 内部是 ASS 脚本字号；面板显示按 720p 基准换算的物理像素，12–39。 */
    const val MIN_FONT_SIZE = 18
    const val MAX_FONT_SIZE = 58
    const val MIN_FONT_PX = 12
    const val MAX_FONT_PX = 39

    /**
     * 100% 字号对应的脚本字号，和 DanmakuSettings 的 fontPercent 一致。
     *
     * 38 ≈ 屏高 3.5%（PlayResY=1080 口径），对齐主流弹幕应用的默认观感；
     * 上一档 29 偏小约四分之一。上限随基准同步抬到 58（面板 39px），
     * 70–150% 滑块映射 27–57，两端仍不触脚本 18–58 上下限。
     * 已落盘默认档（fontPercent=100）的老用户升级后自动生效。
     */
    const val DEFAULT_FONT_SIZE = 38

    /** 100% 速度下滚动弹幕的横向像素速度，平均一条约 9 秒划过一屏。 */
    const val BASE_SCROLL_VELOCITY = 260.0

    /** 同一条轨道上前后两条滚动弹幕之间至少留的像素空隙。 */
    const val GAP_WIDTH = 72.0

    /** 固定弹幕占用轨道的时长（秒）。 */
    const val FIXED_SECONDS = 4.0

    /** 脚本字号 → 面板像素（按 720p 基准，和参考播放器口径一致）。 */
    fun fontPx(script: Int): Int =
        (script * 720.0 / HEIGHT).roundToInt().coerceIn(MIN_FONT_PX, MAX_FONT_PX)

    /** 面板像素 → 脚本字号。 */
    fun fontScript(px: Int): Int =
        (px * HEIGHT / 720.0).roundToInt().coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE)

    /** 字号百分比 → 脚本字号（100% = 38）。 */
    fun scriptSize(fontPercent: Int): Int =
        (DEFAULT_FONT_SIZE * fontPercent.coerceIn(
            DanmakuSettings.MIN_FONT, DanmakuSettings.MAX_FONT,
        ) / 100.0).roundToInt().coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE)

    /** 一条弹幕在画面坐标系（[WIDTH] × [HEIGHT]）里的排版结果。 */
    data class Event(
        val start: Double,
        val end: Double,
        val mode: Int,
        val text: String,
        val color: Int,
        val size: Int,
        val y: Double,
        val textWidth: Double,
    )

    data class Plan(
        val usableHeight: Double,
        val laneCount: Int,
        /** 行距跟随字号与「行距」设置。 */
        val lineHeight: Double,
        val events: List<Event>,
        /** 不透明度（0.2–1.0），覆盖层直接用。 */
        val opacity: Float,
        /** 描边宽度（0–6），覆盖层换算成像素。 */
        val strokeWidth: Int,
        val font: DanmakuFont,
    )

    /** 排版：两个内核共用，UI 按播放时间直接画。 */
    fun plan(comments: List<DanmakuComment>, settings: DanmakuSettings): Plan {
        val s = settings.normalized()
        val area = s.areaPercent
        val scale = (area / 100.0).coerceIn(0.1, 1.0)
        val usableHeight = HEIGHT * scale
        val script = scriptSize(s.fontPercent)
        val fontScale = script / DEFAULT_FONT_SIZE.toDouble()
        val lineHeight = (script * 1.3).coerceAtLeast(46.0) * s.lineSpacingPercent / 100.0
        val scrollInset = maxOf(6.0, 30 * scale)

        val autoLanes = maxOf(
            1,
            ((usableHeight - scrollInset - lineHeight * 0.5) / lineHeight).toInt(),
        )
        val laneCount = if (s.lanes > 0) minOf(autoLanes, s.lanes) else autoLanes
        val edgeInset = maxOf(8.0, 40 * scale)

        val sampled = uniformSample(
            comments
                .filter { s.showsMode(it.mode) && !s.blocks(it.text) }
                .sortedBy { it.time },
            MAX_COMMENTS,
        )

        data class Item(
            val start: Double,
            val mode: Int,
            val size: Int,
            val text: String,
            val color: Int,
            val textWidth: Double,
        )

        val items = ArrayList<Item>(sampled.size)
        for (comment in sampled) {
            val text = sanitize(comment.text)
            if (text.isEmpty()) continue
            // 用户设的就是字号：默认弹幕直接用它，自带字号的弹幕按同一比例
            // 跟着变（相对关系与桌面端一致）。显示区域不影响字号。
            val nominal = if (comment.size > 0) minOf(64, maxOf(28, comment.size * 2)) else 48
            val size = Math.round(script * nominal / 48.0).toInt()
                .coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE)
            val start = maxOf(0.0, comment.time + s.delaySeconds)
            items += Item(
                start = start,
                mode = s.effectiveMode(comment.mode),
                size = size,
                text = text,
                color = comment.color,
                textWidth = text.length * size * 0.95,
            )
        }

        val velocity = BASE_SCROLL_VELOCITY * s.speedPercent / 100.0
        val gap = GAP_WIDTH * fontScale

        // 固定弹幕优先：先给顶部 / 底部排 4 秒的轨道窗口，滚动弹幕再绕开。
        // 否则密集滚动会一直占满每条轨道，顶部 / 底部弹幕几乎永远轮不到显示。
        val fixedWindows = Array(laneCount) { ArrayList<Pair<Double, Double>>() }
        val events = ArrayList<Event>(items.size)
        for (item in items) {
            if (item.mode != 4 && item.mode != 5) continue
            val isTop = item.mode == 5
            var lane = -1
            for (i in 0 until laneCount) {
                val index = if (isTop) i else laneCount - 1 - i
                val windows = fixedWindows[index]
                if ((windows.lastOrNull()?.second ?: 0.0) <= item.start) {
                    lane = index
                    break
                }
            }
            if (lane < 0) continue

            val end = item.start + FIXED_SECONDS
            val y = edgeInset + lane * lineHeight
            events += Event(item.start, end, item.mode, item.text, item.color, item.size, y, item.textWidth)
            fixedWindows[lane] += item.start to end
        }

        // 滚动弹幕：恒定像素速度，前一条尾巴进屏并留出空隙后，同一条轨道才放下一条。
        val scrollFreeAt = DoubleArray(laneCount)
        for (item in items) {
            if (item.mode == 4 || item.mode == 5) continue
            val releaseAfter = (item.textWidth + gap) / velocity
            val clearAfter = (WIDTH + item.textWidth) / velocity
            val end = item.start + clearAfter
            var lane = -1
            for (i in 0 until laneCount) {
                if (scrollFreeAt[i] > item.start) continue
                val overlaps = fixedWindows[i].any { it.first < end && it.second > item.start }
                if (overlaps) continue
                lane = i
                break
            }
            if (lane < 0) continue

            scrollFreeAt[lane] = item.start + releaseAfter
            val y = scrollInset + lane * lineHeight
            events += Event(item.start, end, 1, item.text, item.color, item.size, y, item.textWidth)
        }

        return Plan(
            usableHeight = usableHeight,
            laneCount = laneCount,
            lineHeight = lineHeight,
            events = events,
            opacity = s.opacityPercent / 100f,
            strokeWidth = s.strokeWidth,
            font = s.font,
        )
    }

    /** 把同一份排版写成 ASS（供调试 / 外部工具；App 本身不再用 ASS 渲染）。 */
    fun build(comments: List<DanmakuComment>, settings: DanmakuSettings): String {
        val s = settings.normalized()
        val plan = plan(comments, s)
        val lines = ArrayList<String>(plan.events.size + 16)
        val fontName = when (s.font) {
            DanmakuFont.SERIF -> "Noto Serif CJK SC"
            DanmakuFont.SYSTEM -> "Noto Sans CJK SC"
        }
        val alpha = ((100 - s.opacityPercent) * 255 / 100).coerceIn(0, 255)
        lines += "[Script Info]"
        lines += "ScriptType: v4.00+"
        lines += "PlayResX: ${WIDTH.toInt()}"
        lines += "PlayResY: ${HEIGHT.toInt()}"
        lines += "WrapStyle: 2"
        lines += "ScaledBorderAndShadow: yes"
        lines += ""
        lines += "[V4+ Styles]"
        lines += "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding"
        lines += "Style: DM,$fontName,$DEFAULT_FONT_SIZE,&H${
            String.format(Locale.US, "%02X", alpha)
        }FFFFFF,&H00FFFFFF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,${s.strokeWidth},0,7,0,0,0,1"
        lines += ""
        lines += "[Events]"
        lines += "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text"

        val styleCache = HashMap<Int, String>()
        for (event in plan.events) {
            val key = (event.size shl 24) or (event.color and 0x00FF_FFFF)
            val style = styleCache.getOrPut(key) {
                "{\\fs${event.size}\\c${assColor(event.color)}}"
            }
            val position = when (event.mode) {
                5 -> "{\\an8\\pos(${WIDTH.toInt() / 2},${event.y.toInt()})}"
                4 -> "{\\an2\\pos(${WIDTH.toInt() / 2},${(plan.usableHeight - event.y).toInt()})}"
                else -> "{\\move(${WIDTH.toInt()},${event.y.toInt()},-${event.textWidth.toInt()},${event.y.toInt()})}"
            }
            lines += dialogue(event.start, event.end, position + event.text, style)
        }
        return lines.joinToString("\n") + "\n"
    }

    /** 全片均匀取样：排序后按时间等距挑最多 [limit] 条，保持顺序、不重复。 */
    internal fun uniformSample(
        sorted: List<DanmakuComment>,
        limit: Int,
    ): List<DanmakuComment> {
        if (sorted.size <= limit || limit <= 0) return sorted
        val picked = ArrayList<DanmakuComment>(limit)
        for (i in 0 until limit) {
            val index = (i.toDouble() * sorted.size / limit).toInt()
            if (index < sorted.size) picked += sorted[index]
        }
        return picked
    }

    private fun dialogue(start: Double, end: Double, text: String, style: String): String =
        "Dialogue: 0,${timestamp(start)},${timestamp(end)},DM,,0,0,0,,$style$text"

    private fun timestamp(seconds: Double): String {
        val total = maxOf(0.0, seconds)
        val hours = total.toInt() / 3600
        val minutes = total.toInt() % 3600 / 60
        val secs = total - total.toInt()
        return String.format(
            Locale.US,
            "%d:%02d:%05.2f",
            hours,
            minutes,
            (total.toInt() % 60) + secs,
        )
    }

    /** ASS 颜色是 `&HAABBGGRR`。 */
    private fun assColor(rgb: Int): String {
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        return String.format(Locale.US, "&H00%02X%02X%02X&", b, g, r)
    }

    /** ASS 的 `{}` 是样式指令、`\` 是转义符；弹幕文本里全换成全角 / 空格。 */
    internal fun sanitize(text: String): String = text
        .replace("\r", " ")
        .replace("\n", " ")
        .replace("{", "｛")
        .replace("}", "｝")
        .replace("\\", "／")
        .trim()
}
