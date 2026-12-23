package com.dvplayer.ui.phone.danmaku

import com.dvplayer.core.DanmakuFont
import com.dvplayer.core.DanmakuSettings
import com.dvplayer.ui.phone.player.danmakuContentRect
import com.dvplayer.ui.phone.player.danmakuElapsedMs
import com.dvplayer.ui.phone.player.danmakuEventTop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuAssTest {

    private fun comment(
        time: Double,
        mode: Int = 1,
        size: Int = 0,
        color: Int = 0xFFFFFF,
        text: String = "弹幕",
    ) = DanmakuComment(time = time, mode = mode, size = size, color = color, text = text)

    @Test
    fun `build 输出 ASS 头与事件`() {
        val ass = DanmakuAss.build(
            listOf(comment(1.0), comment(2.0, mode = 5, text = "顶部"), comment(3.0, mode = 4, text = "底部")),
            DanmakuSettings(areaPercent = 50),
        )
        assertTrue(ass.contains("[Script Info]"))
        assertTrue(ass.contains("[V4+ Styles]"))
        assertTrue(ass.contains("[Events]"))
        assertTrue(ass.contains("Style: DM,"))
        // 三个模式各一条 Dialogue。
        assertEquals(3, ass.lines().count { it.startsWith("Dialogue:") })
        assertTrue(ass.contains("\\move("))
        assertTrue(ass.contains("\\an8"))
        assertTrue(ass.contains("\\an2"))
    }

    @Test
    fun `颜色按 ASS BGR 顺序输出`() {
        // 0xRRGGBB = 红 → &H000000FF&（ASS 是 BGR）
        val ass = DanmakuAss.build(
            listOf(comment(1.0, color = 0xFF0000)),
            DanmakuSettings(areaPercent = 100),
        )
        assertTrue(ass.contains("\\c&H000000FF&"))
    }

    @Test
    fun `默认排版字号对应面板25px`() {
        val plan = DanmakuAss.plan(listOf(comment(1.0)), DanmakuSettings())
        assertEquals(DanmakuAss.DEFAULT_FONT_SIZE, plan.events.single().size)
        assertEquals(25, DanmakuAss.fontPx(plan.events.single().size))
    }

    @Test
    fun `区域缩小不缩字号`() {
        val comments = listOf(comment(1.0), comment(2.0, size = 12))
        fun sizes(area: Int): Set<String> = Regex("""\\fs(\d+)""")
            .findAll(DanmakuAss.build(comments, DanmakuSettings(areaPercent = area, fontPercent = 150)))
            .map { it.groupValues[1] }
            .toSet()
        assertEquals(sizes(100), sizes(25))
        assertTrue(sizes(25).contains("57"))
    }

    @Test
    fun `字号百分比映射到脚本字号`() {
        assertEquals(38, DanmakuAss.scriptSize(100))
        // 70% = 26.6 → 27、150% = 57：都在脚本字号 18–58 内，不触上下限。
        assertEquals(27, DanmakuAss.scriptSize(70))
        assertEquals(57, DanmakuAss.scriptSize(150))
        assertEquals(27, DanmakuAss.scriptSize(1))
        // 百分比上限 150，对应脚本 57（脚本上限 58 只对自带大字号生效）。
        assertEquals(57, DanmakuAss.scriptSize(500))

        val ass = DanmakuAss.build(
            listOf(comment(1.0)),
            DanmakuSettings(areaPercent = 100, fontPercent = 150),
        )
        assertEquals(57, Regex("""\\fs(\d+)""").find(ass)!!.groupValues[1].toInt())
        // 弹幕自带字号按同一比例缩放：XML 25 → 名义 50，57*50/48 = 59.4 → 59，
        // 触脚本上限 58 被截（自带大字号的老行为，滑块本身不触限）。
        val sized = DanmakuAss.build(
            listOf(comment(1.0, size = 25)),
            DanmakuSettings(areaPercent = 100, fontPercent = 150),
        )
        assertEquals(58, Regex("""\\fs(\d+)""").find(sized)!!.groupValues[1].toInt())
    }

    @Test
    fun `面板像素与脚本字号互转`() {
        // 按 720p 基准：默认脚本 38 → 25px，范围 18–58 → 12–39px。
        assertEquals(38, DanmakuAss.DEFAULT_FONT_SIZE)
        assertEquals(25, DanmakuAss.fontPx(DanmakuAss.DEFAULT_FONT_SIZE))
        assertEquals(38, DanmakuAss.fontScript(25))
        assertEquals(32, DanmakuAss.fontPx(48))
        assertEquals(12, DanmakuAss.fontPx(18))
        assertEquals(39, DanmakuAss.fontPx(58))
        assertEquals(48, DanmakuAss.fontScript(32))
        assertEquals(18, DanmakuAss.fontScript(12))
        assertEquals(58, DanmakuAss.fontScript(39))
    }

    @Test
    fun `默认基准38与70-150百分比边界都不触字号上下限`() {
        // 基准 29 → 38：默认面板 25px；70%/150% 映射到 27/57，
        // 都在脚本字号 18–58 与面板 12–39px 内部，滑块两端不会被裁剪。
        assertEquals(38, DanmakuAss.DEFAULT_FONT_SIZE)
        assertEquals(25, DanmakuAss.fontPx(DanmakuAss.DEFAULT_FONT_SIZE))
        assertEquals(38, DanmakuAss.fontScript(25))
        assertEquals(27, DanmakuAss.scriptSize(DanmakuSettings.MIN_FONT))
        assertEquals(57, DanmakuAss.scriptSize(DanmakuSettings.MAX_FONT))
        var last = -1
        for (percent in DanmakuSettings.MIN_FONT..DanmakuSettings.MAX_FONT) {
            val script = DanmakuAss.scriptSize(percent)
            assertTrue("脚本字号 $script 越界", script > DanmakuAss.MIN_FONT_SIZE && script < DanmakuAss.MAX_FONT_SIZE)
            val px = DanmakuAss.fontPx(script)
            assertTrue("面板像素 $px 越界", px > DanmakuAss.MIN_FONT_PX && px < DanmakuAss.MAX_FONT_PX)
            assertTrue("字号不随百分比递增", script >= last)
            last = script
        }
    }

    @Test
    fun `小区域靠多排几行而不是压小字`() {
        val ass = DanmakuAss.build(
            // 同一秒的 40 条：轨道满了就丢弃，不会硬叠。
            (0 until 40).map { comment(1.0) },
            DanmakuSettings(areaPercent = 25),
        )
        val ys = Regex("""\\move\(\d+,(\d+),""").findAll(ass)
            .map { it.groupValues[1].toInt() }
            .toSet().sorted()
        // 默认脚本 38 行距 49.4 已超 46 下限，1/4 档（270 脚本像素）排 4 行。
        assertEquals(4, ys.size)
        assertTrue(ys.last() <= 250)
    }

    @Test
    fun `底部弹幕锚点按区域底边且不打穿区域`() {
        val ass = DanmakuAss.build(
            listOf(comment(1.0, mode = 4)),
            DanmakuSettings(areaPercent = 25),
        )
        val y = Regex("""\\an2\\pos\(\d+,(\d+)\)""").find(ass)!!.groupValues[1].toInt()
        assertTrue(y > 0)
        assertTrue(y < (DanmakuAss.HEIGHT * 0.25).toInt())
    }

    @Test
    fun `内容矩形按宽高比居中并裁掉黑边`() {
        val r = danmakuContentRect(1200f, 720f, 2.39f, fill = false, stretch = false)
        assertEquals(1200f, r.width, 0.01f)
        assertEquals(1200f / 2.39f, r.height, 0.01f)
        assertEquals(0f, r.offsetX, 0.01f)
        assertTrue(r.offsetY > 0f)

        // Fill 是放大裁切：内容比屏幕高，上下偏移为负。
        val fill = danmakuContentRect(1200f, 720f, 2.39f, fill = true, stretch = false)
        assertEquals(720f * 2.39f, fill.width, 0.01f)
        assertEquals(720f, fill.height, 0.01f)
        assertTrue(fill.offsetX < 0f)
    }

    @Test
    fun `覆盖层顶部和底部锚点换算`() {
        assertEquals(5f, danmakuEventTop(5, 10.0, 1000.0, 60.0, 0.5f), 0.01f)
        // 底部：距底边 20、行距 60，缩放 0.5 后 top = (1000-20-60)*0.5。
        assertEquals(460f, danmakuEventTop(4, 20.0, 1000.0, 60.0, 0.5f), 0.01f)
    }

    @Test
    fun `行距跟随字号与行距设置`() {
        val normal = DanmakuAss.plan(listOf(comment(1.0)), DanmakuSettings()).lineHeight
        val large = DanmakuAss.plan(
            listOf(comment(1.0)),
            DanmakuSettings(fontPercent = 150),
        ).lineHeight
        assertTrue(large > normal)
        val spaced = DanmakuAss.plan(
            listOf(comment(1.0)),
            DanmakuSettings(lineSpacingPercent = 150),
        ).lineHeight
        assertEquals(normal * 1.5, spaced, 0.001)
    }

    @Test
    fun `区域越小滚动行越靠上`() {
        fun maxScrollY(area: Int): Int {
            val ass = DanmakuAss.build(
                (0 until 40).map { comment(it.toDouble()) },
                DanmakuSettings(areaPercent = area),
            )
            return Regex("""\\move\(\d+,(\d+),""").findAll(ass)
                .map { it.groupValues[1].toInt() }
                .maxOrNull() ?: 0
        }
        assertTrue(maxScrollY(25) < maxScrollY(100))
    }

    @Test
    fun `延迟会整体平移弹幕时间`() {
        val plan = DanmakuAss.plan(
            listOf(comment(10.0)),
            DanmakuSettings(delaySeconds = 3),
        )
        assertEquals(13.0, plan.events.single().start, 0.0001)
        val early = DanmakuAss.plan(
            listOf(comment(1.0)),
            DanmakuSettings(delaySeconds = -5),
        )
        assertEquals(0.0, early.events.single().start, 0.0001)
    }

    @Test
    fun `类型筛选与固定转浮动`() {
        val comments = listOf(
            comment(1.0, mode = 1, text = "滚动"),
            comment(1.1, mode = 5, text = "顶部"),
            comment(1.2, mode = 4, text = "底部"),
        )
        val noTop = DanmakuAss.plan(comments, DanmakuSettings(showTop = false))
        assertFalse(noTop.events.any { it.text == "顶部" })
        assertTrue(noTop.events.any { it.text == "底部" })

        val converted = DanmakuAss.plan(comments, DanmakuSettings(fixedToScroll = true))
        assertEquals(3, converted.events.size)
        assertTrue(converted.events.all { it.mode == 1 })
        // 转成浮动的弹幕走滚动轨道，并输出 \move。
        val ass = DanmakuAss.build(comments, DanmakuSettings(fixedToScroll = true))
        assertEquals(3, ass.lines().count { it.startsWith("Dialogue:") })
        assertEquals(3, Regex("""\\move\(""").findAll(ass).count())
        assertFalse(ass.contains("\\an8"))
        assertFalse(ass.contains("\\an2"))
    }

    @Test
    fun `屏蔽词在排版前过滤`() {
        val comments = listOf(comment(1.0, text = "前方剧透"), comment(1.1, text = "正常"))
        val plan = DanmakuAss.plan(comments, DanmakuSettings(blockKeywords = listOf("剧透")))
        assertEquals(listOf("正常"), plan.events.map { it.text })
    }

    @Test
    fun `行数上限与不透明度描边字体写进排版`() {
        val plan = DanmakuAss.plan(
            (0 until 40).map { comment(it.toDouble()) },
            DanmakuSettings(areaPercent = 100, lanes = 2, opacityPercent = 50, strokeWidth = 4,
                font = DanmakuFont.SERIF),
        )
        assertEquals(2, plan.laneCount)
        assertEquals(0.5f, plan.opacity, 0.0001f)
        assertEquals(4, plan.strokeWidth)
        assertEquals(DanmakuFont.SERIF, plan.font)

        val ass = DanmakuAss.build(
            listOf(comment(1.0)),
            DanmakuSettings(opacityPercent = 50, strokeWidth = 4, font = DanmakuFont.SERIF),
        )
        assertTrue(ass.contains("&H7FFFFFFF"))
        assertTrue(ass.contains("Noto Serif CJK SC"))
        // Style 行的 Outline 字段 = 描边宽度。
        assertTrue(Regex("""Style: DM,[^\n]*,100,100,0,0,1,4,0,7,""").containsMatchIn(ass))
    }

    @Test
    fun `均匀取样保留头尾且不超过上限`() {
        val all = (0 until 2500).map { comment(it.toDouble(), text = "c$it") }
        val sampled = DanmakuAss.uniformSample(all, 1000)
        assertEquals(1000, sampled.size)
        assertEquals(all.first(), sampled.first())
        // 最后一条是抽样出的靠近尾部的一条，时间应接近尾部。
        assertTrue(sampled.last().time > all.last().time - 30)
    }

    @Test
    fun `少于上限时原样返回`() {
        val all = (0 until 10).map { comment(it.toDouble()) }
        assertEquals(all, DanmakuAss.uniformSample(all, 1000))
    }

    @Test
    fun `文本里的花括号和反斜杠被替换`() {
        val ass = DanmakuAss.build(
            listOf(comment(1.0, text = "a{b}c\\d")),
            DanmakuSettings(areaPercent = 100),
        )
        assertFalse(ass.contains("a{b}c\\d"))
        assertTrue(ass.contains("a｛b｝c／d"))
    }

    @Test
    fun `空文本被跳过`() {
        val ass = DanmakuAss.build(
            listOf(comment(1.0, text = "   ")),
            DanmakuSettings(areaPercent = 100),
        )
        assertEquals(0, ass.lines().count { it.startsWith("Dialogue:") })
    }

    @Test
    fun `插值偏移夹零防前跳`() {
        val anchor = 1_000_000_000L
        // frame 比锚点旧（位置刚更新、帧时钟还没跟上）：夹 0，不许往前跳。
        assertEquals(0L, danmakuElapsedMs(anchor, anchor - 500_000L, 1f))
        // 正常插值：200ms。
        assertEquals(200L, danmakuElapsedMs(anchor, anchor + 200_000_000L, 1f))
        // 锚点过期后外推封顶，不飞走。
        assertEquals(400L, danmakuElapsedMs(anchor, anchor + 5_000_000_000L, 1f))
        // 倍速播放：外推按倍速放大，跟住真实时钟。
        assertEquals(400L, danmakuElapsedMs(anchor, anchor + 200_000_000L, 2f))
        assertEquals(100L, danmakuElapsedMs(anchor, anchor + 200_000_000L, 0.5f))
    }
}
