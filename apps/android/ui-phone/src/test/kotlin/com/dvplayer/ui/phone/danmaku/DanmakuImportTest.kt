package com.dvplayer.ui.phone.danmaku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuImportTest {

    @Test
    fun `ass 导入按 move 与 an 判定模式并去掉样式标签`() {
        val ass = """
            [Script Info]
            ScriptType: v4.00+
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:03.50,0:00:12.00,DM,,0,0,0,,{\move(1920,100,-400,100)\c&H0000FF&\fs30}红色滚动\N第二行
            Dialogue: 0,0:01:02.25,0:01:06.25,DM,,0,0,0,,{\an8}顶部
            Dialogue: 0,0:02:00.00,0:02:04.00,DM,,0,0,0,,{\an2}底部
        """.trimIndent()
        val comments = DanmakuImport.parse("弹幕.ass", ass.toByteArray())
        assertEquals(3, comments.size)
        assertEquals(3.5, comments[0].time, 0.001)
        assertEquals(1, comments[0].mode)
        // ASS 颜色是 BGR：&H0000FF& = 红。
        assertEquals(0xFF0000, comments[0].color)
        assertEquals(30, comments[0].size)
        assertEquals("红色滚动 第二行", comments[0].text)
        assertEquals(5, comments[1].mode)
        assertEquals(62.25, comments[1].time, 0.001)
        assertEquals(4, comments[2].mode)
    }

    @Test
    fun `xml 与 json 走现有解析器`() {
        val xml = """<i><d p="1.5,1,25,16777215,0,0,0,0">第一条</d></i>"""
        assertEquals("第一条", DanmakuImport.parse("a.xml", xml.toByteArray()).single().text)

        val json = """{"comments":[{"p":"2.0,5,16711680,0","m":"顶部"}]}"""
        val parsed = DanmakuImport.parse("a.json", json.toByteArray()).single()
        assertEquals(5, parsed.mode)
        assertEquals(0xFF0000, parsed.color)
    }

    @Test(expected = DanmakuException::class)
    fun `损坏文件报可读错误`() {
        DanmakuImport.parse("a.xml", "not a danmaku file".toByteArray())
    }

    @Test(expected = DanmakuException::class)
    fun `空文件报错`() {
        DanmakuImport.parse("a.ass", ByteArray(0))
    }

    @Test
    fun `超过大小上限直接拒绝`() {
        val big = ByteArray((DanmakuImport.MAX_BYTES + 1).toInt())
        val error = runCatching { DanmakuImport.parse("big.xml", big) }.exceptionOrNull()
        assertTrue(error is DanmakuException)
    }
}
