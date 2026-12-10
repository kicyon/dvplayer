package com.dvplayer.ui.phone.danmaku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuParserTest {

    @Test
    fun `解析 v2 JSON`() {
        val body = """
            {"count":2,"comments":[
              {"p":"1.5,1,16777215,abc","m":"你好"},
              {"p":"2.0,5,255,xyz","m":" 顶部 "}
            ]}
        """.trimIndent()
        val comments = DanmakuParser.parse(body)
        assertEquals(2, comments.size)
        assertEquals(1.5, comments[0].time, 0.0001)
        assertEquals(1, comments[0].mode)
        assertEquals(16777215, comments[0].color)
        assertEquals(0, comments[0].size)
        assertEquals("你好", comments[0].text)
        assertEquals(5, comments[1].mode)
        assertEquals(255, comments[1].color)
        assertEquals("顶部", comments[1].text)
    }

    @Test
    fun `解析老 XML（8 段 p 带字号）`() {
        val body = """
            <i><d p="3.0,4,25,16711680,0,0,0,0">底部弹幕</d></i>
        """.trimIndent()
        val comments = DanmakuParser.parse(body)
        assertEquals(1, comments.size)
        assertEquals(3.0, comments[0].time, 0.0001)
        assertEquals(4, comments[0].mode)
        assertEquals(25, comments[0].size)
        assertEquals(16711680, comments[0].color)
        assertEquals("底部弹幕", comments[0].text)
    }

    @Test
    fun `空或非法返回空列表`() {
        assertTrue(DanmakuParser.parse("").isEmpty())
        assertTrue(DanmakuParser.parse("not json or xml").isEmpty())
        assertTrue(DanmakuParser.parse("""{"comments":[]}""").isEmpty())
    }

    @Test
    fun `xml 实体解码`() {
        val body = """<i><d p="1.0,1,0,0,0,0,0,0">a&amp;b&lt;c</d></i>"""
        val comments = DanmakuParser.parse(body)
        assertEquals("a&b<c", comments.single().text)
    }

    @Test
    fun `数字实体解码（十进制与十六进制，含代理对）`() {
        val body = """<i><d p="1.0,1,0,0,0,0,0,0">需&#38656;&amp;&#x4F60;好&#x1F600;</d></i>"""
        val comments = DanmakuParser.parse(body)
        assertEquals(1, comments.size)
        assertEquals("需需&你好😀", comments[0].text)
    }

    @Test
    fun `数字实体不二次解码`() {
        // &amp;#38656; 只能解一层：先出 &amp; → &，数字实体已处理过，
        // 剩下的 &#38656; 是字面文本（XML 解析语义）。
        val body = """<i><d p="1.0,1,0,0,0,0,0,0">&amp;#38656;</d></i>"""
        val comments = DanmakuParser.parse(body)
        assertEquals("&#38656;", comments.single().text)
    }

    @Test
    fun `非法数字实体原样保留`() {
        // 非法十六进制 / 0 码点 / 代理区码点都不动，避免吞文本或解出 NUL。
        val body = """<i><d p="1.0,1,0,0,0,0,0,0">a&#xZZ;b&#0;c&#xD800;d</d></i>"""
        val comments = DanmakuParser.parse(body)
        assertEquals("a&#xZZ;b&#0;c&#xD800;d", comments.single().text)
    }
}
