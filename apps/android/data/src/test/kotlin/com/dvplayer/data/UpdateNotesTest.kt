package com.dvplayer.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 更新对话框里的说明排版：Release 正文是 markdown，对话框只做轻量解析
 * （分组标题 / 列表项 / 去掉重复的「更新内容」标题）。
 */
class UpdateNotesTest {

    @Test
    fun `去掉 markdown 符号并保留分组`() {
        val raw = """
            ## 更新内容

            ### 播放

            - 播放页弹出层玻璃化
            - 音轨 / 字幕按轨道表补语言

            ### 界面

            - 修 SDR 整体偏亮

            ---

            感谢使用
        """.trimIndent()

        val lines = notesLines(raw)
        assertEquals(
            listOf(
                "播放" to true,
                "播放页弹出层玻璃化" to false,
                "音轨 / 字幕按轨道表补语言" to false,
                "界面" to true,
                "修 SDR 整体偏亮" to false,
                "感谢使用" to false,
            ),
            lines.map { it.text to it.heading },
        )
    }

    @Test
    fun `缩进的软换行并回上一条`() {
        // 真实正文 release-notes-android-phone.md 第 11–12 行就是这样断开的：
        // 「…手势调进度与音量，」换行「  双击暂停，…」。不能拆成两个圆点。
        val raw = """
            - 播放：mpv 内核硬解，HDR / Dolby Vision 按设备能力路由；手势调进度与音量，
              双击暂停，长按 2 倍速；音轨 / 字幕 / 选集 / 定时关闭面板
            - 观看记录与续播：进度回写服务器
        """.trimIndent()

        val lines = notesLines(raw)
        assertEquals(2, lines.size)
        assertEquals(
            "播放：mpv 内核硬解，HDR / Dolby Vision 按设备能力路由；手势调进度与音量，双击暂停，长按 2 倍速；音轨 / 字幕 / 选集 / 定时关闭面板",
            lines[0].text,
        )
        assertEquals("观看记录与续播：进度回写服务器", lines[1].text)
    }

    @Test
    fun `拼接软换行只在英文之间补空格`() {
        // 中文标点、甚至中文词被断行时都不该多一个空格。
        assertEquals("音量，双击暂停", joinSoftLine("音量，", "双击暂停"))
        assertEquals("显示给用户", joinSoftLine("显示给用", "户"))
        // 英文单词跨行才需要空格。
        assertEquals("uses the player", joinSoftLine("uses the", "player"))
    }

    @Test
    fun `没有总标题时不吞第一行`() {
        val lines = notesLines("- 只修了一个问题")
        assertEquals(1, lines.size)
        assertEquals("只修了一个问题", lines[0].text)
        assertEquals(false, lines[0].heading)
    }

    @Test
    fun `限制展示行数`() {
        val raw = (1..60).joinToString("\n") { "- 第 $it 行" }
        assertEquals(40, notesLines(raw).size)
        assertEquals(8, notesLines(raw, maxLines = 8).size)
    }

    @Test
    fun `空正文不出行`() {
        assertEquals(emptyList<NoteLine>(), notesLines(""))
        assertEquals(emptyList<NoteLine>(), notesLines("\n\n---\n\n"))
    }
}
