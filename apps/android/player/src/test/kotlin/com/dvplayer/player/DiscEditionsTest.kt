package com.dvplayer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [DiscEditions] 的解析口径：mpv `edition-list` 的 JSON（GET_STRING 读回）
 * 解析成标题表，TITLE 元数据（`title: N (H:MM:SS.mmm) (XXXXX.mpls) (名)`）
 * 翻成展示文案；菜单合成项「Disc Menu」识别；[DiscMenuGate] 的防抖规则。
 *
 * 解析器不依赖 org.json（JVM 单测里它是 stub），手写字段扫描器在这里钉住：
 * 标准 JSON 转义、mpv 写出端的逐字节 `\u00XX`（非 ASCII 按 UTF-8 还原）、
 * 缺字段 / 空数组 / 坏输入的兜底。
 */
class DiscEditionsTest {

    // ------------------------------------------------------------ edition-list 解析

    @Test
    fun `解析典型蓝光标题表`() {
        // 内核实际形态：每项有 id / title / default / metadata；标题元数据带
        // 时长与 mpls 编号。
        val json = """
            [
              {"id":0,"title":"title: 1 (01:42:00.000) (00000.mpls)","default":true,"metadata":{"TITLE":"title: 1 (01:42:00.000) (00000.mpls)"}},
              {"id":1,"title":"title: 2 (00:05:00.000) (00001.mpls)","default":false,"metadata":{"TITLE":"title: 2 (00:05:00.000) (00001.mpls)"}},
              {"id":2,"title":"Disc Menu","default":false}
            ]
        """.trimIndent()
        val titles = DiscEditions.parseEditionList(json)
        assertEquals(3, titles.size)

        assertEquals(0, titles[0].index)
        assertEquals("标题 1 · 1:42:00", titles[0].label)
        assertEquals(6_120_000L, titles[0].durationMs)
        assertFalse(titles[0].isMenu)
        // default 字段：正片续播入口（main）认默认标题。
        assertTrue(titles[0].isDefault)

        assertEquals(1, titles[1].index)
        assertEquals("标题 2 · 05:00", titles[1].label)
        assertEquals(300_000L, titles[1].durationMs)

        assertEquals(2, titles[2].index)
        assertEquals("盘内菜单", titles[2].label)
        assertTrue(titles[2].isMenu)
        assertNull(titles[2].durationMs)
    }

    @Test
    fun `解析带标题名的元数据`() {
        // libbluray ≥ 1.5 在尾部追加标题名。
        val json = """
            [{"id":0,"title":"title: 1 (00:01:30.500) (00007.mpls) (Chapter 2)","default":true}]
        """.trimIndent()
        val titles = DiscEditions.parseEditionList(json)
        assertEquals(1, titles.size)
        assertEquals("标题 1 · 01:30 · Chapter 2", titles[0].label)
        assertEquals(90_500L, titles[0].durationMs)
    }

    @Test
    fun `无时长段的标题只显编号`() {
        val json = """[{"id":0,"title":"title: 3","default":true}]"""
        val titles = DiscEditions.parseEditionList(json)
        assertEquals(1, titles.size)
        assertEquals("标题 3", titles[0].label)
        assertNull(titles[0].durationMs)
    }

    @Test
    fun `title 字段缺失时按索引兜底`() {
        // SUB_PROP 的 unavailable 会让 title 键整个缺席。
        val json = """[{"id":0,"default":true},{"id":1,"default":false}]"""
        val titles = DiscEditions.parseEditionList(json)
        assertEquals(2, titles.size)
        assertEquals("标题 1", titles[0].label)
        assertEquals("标题 2", titles[1].label)
        assertFalse(titles[0].isMenu)
    }

    @Test
    fun `id 缺失时按出现顺序编号`() {
        val json = """[{"title":"title: 1 (00:01:00.000)"},{"title":"Disc Menu"}]"""
        val titles = DiscEditions.parseEditionList(json)
        assertEquals(2, titles.size)
        assertEquals(0, titles[0].index)
        assertEquals(1, titles[1].index)
        assertTrue(titles[1].isMenu)
    }

    @Test
    fun `空数组与坏输入返回空列表`() {
        assertTrue(DiscEditions.parseEditionList(null).isEmpty())
        assertTrue(DiscEditions.parseEditionList("").isEmpty())
        assertTrue(DiscEditions.parseEditionList("[]").isEmpty())
        assertTrue(DiscEditions.parseEditionList("   ").isEmpty())
        // 不是数组 / 截断 / 半截对象：坏输入宁可少一行，不抛。
        assertTrue(DiscEditions.parseEditionList("not json").isEmpty())
        assertTrue(DiscEditions.parseEditionList("""[{"id":0""").isEmpty())
        assertEquals(
            1,
            DiscEditions.parseEditionList("""[{"id":0,"title":"title: 1 (00:01:00.000)"},"""")
                .size,
        )
    }

    @Test
    fun `解析标准 JSON 转义`() {
        // 标题名里出现引号 / 反斜杠 / 控制字符转义。
        val json = """[{"id":0,"title":"title: 1 (00:01:00.000) (00000.mpls) (It's \"Best\" \\ Movie)","default":true}]"""
        val titles = DiscEditions.parseEditionList(json)
        assertEquals(1, titles.size)
        assertEquals("标题 1 · 01:00 · It's \"Best\" \\ Movie", titles[0].label)
    }

    @Test
    fun `解析 unicode 转义与字面非 ASCII`() {
        // mpv 写出端把非 ASCII 字节逐个转成 \u00XX（UTF-8 字节），解析端要
        // 按字节收集再 UTF-8 还原（中文 = E4 B8 AD E6 96 87）。
        val byteEscaped =
            """[{"id":0,"title":"title: 1 (00:01:00.000) (00000.mpls) (\u00e4\u00b8\u00ad\u00e6\u0096\u0087)","default":true}]"""
        val fromByteEscapes = DiscEditions.parseEditionList(byteEscaped)
        assertEquals(1, fromByteEscapes.size)
        assertEquals("标题 1 · 01:00 · 中文", fromByteEscapes[0].label)

        // 源串里的字面非 ASCII（含代理对）原样保留。
        val literal =
            "[{\"id\":0,\"title\":\"title: 1 (00:01:00.000) (00000.mpls) (中文\uD83C\uDFF5)\",\"default\":true}]"
        val fromLiteral = DiscEditions.parseEditionList(literal)
        assertEquals(1, fromLiteral.size)
        assertEquals("标题 1 · 01:00 · 中文\uD83C\uDFF5", fromLiteral[0].label)

        // 标准 JSON 写出端的代理对转义（常见 JSON 库形态；mpv 写出端不产）：
        // 合成码点还原。
        val pairEscaped =
            """[{"id":0,"title":"title: 1 (00:01:00.000) (00000.mpls) (\uD83C\uDFF5)","default":true}]"""
        val fromPair = DiscEditions.parseEditionList(pairEscaped)
        assertEquals(1, fromPair.size)
        assertEquals("标题 1 · 01:00 · \uD83C\uDFF5", fromPair[0].label)
    }

    @Test
    fun `metadata 嵌套对象被跳过不影响字段`() {
        val json = """
            [{"id":0,"metadata":{"TITLE":"x","LONGTITLE":"y"},"title":"title: 1 (00:02:00.000)","default":true}]
        """.trimIndent()
        val titles = DiscEditions.parseEditionList(json)
        assertEquals(1, titles.size)
        assertEquals("标题 1 · 02:00", titles[0].label)
    }

    // ------------------------------------------------------------ 时长解析 / 格式化

    @Test
    fun `时长解析覆盖各形态`() {
        assertEquals(6_120_000L, DiscEditions.parseDurationMs("title: 1 (01:42:00.000)"))
        assertEquals(90_500L, DiscEditions.parseDurationMs("title: 1 (00:01:30.500)"))
        assertEquals(3_600_000L, DiscEditions.parseDurationMs("title: 1 (01:00:00.000)"))
        assertNull(DiscEditions.parseDurationMs("title: 1"))
        assertNull(DiscEditions.parseDurationMs(null))
        assertNull(DiscEditions.parseDurationMs("Disc Menu"))
    }

    @Test
    fun `时长格式化与播放页时钟同口径`() {
        assertEquals("1:42:00", DiscEditions.formatDuration(6_120_000))
        assertEquals("05:00", DiscEditions.formatDuration(300_000))
        assertEquals("00:00", DiscEditions.formatDuration(0))
        assertEquals("2:00:00", DiscEditions.formatDuration(7_200_000))
    }

    // ------------------------------------------------------------ 菜单状态防抖

    @Test
    fun `菜单 true 立即生效`() {
        val gate = DiscMenuGate()
        assertTrue(gate.observe(true))
        assertTrue(gate.value)
    }

    @Test
    fun `菜单 false 需连续两次才收起`() {
        val gate = DiscMenuGate()
        gate.observe(true)
        // 换页瞬间的假 false：一次不翻。
        assertTrue(gate.observe(false))
        // 连续第二次：认定收起。
        assertFalse(gate.observe(false))
        assertFalse(gate.value)
    }

    @Test
    fun `false 中断后重新计数`() {
        val gate = DiscMenuGate()
        gate.observe(true)
        assertTrue(gate.observe(false))
        // 中间又见 true：重新生效，false 计数清零。
        assertTrue(gate.observe(true))
        assertTrue(gate.observe(false))
        assertTrue(gate.value)
        assertFalse(gate.observe(false))
    }

    @Test
    fun `复位后从头观察`() {
        val gate = DiscMenuGate()
        gate.observe(true)
        gate.reset()
        assertFalse(gate.value)
        // 复位后第一波 false 不翻状态（本来就没开）。
        assertFalse(gate.observe(false))
    }
}