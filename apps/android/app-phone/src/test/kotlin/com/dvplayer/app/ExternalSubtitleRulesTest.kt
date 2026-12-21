package com.dvplayer.app

import com.dvplayer.core.SubtitleTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ExternalSubtitleRules] 的面板行合成规则。 */
class ExternalSubtitleRulesTest {

    private fun stream(
        index: Int,
        language: String? = null,
        format: String? = null,
        url: String? = null,
        external: Boolean = true,
    ) = SubtitleTrack(
        guid = "g$index",
        language = language,
        format = format,
        isExternal = external,
        url = url,
    )

    @Test
    fun `only external tracks with a url are eligible`() {
        val withUrl = stream(0, "zh", "SRT", "https://e/0.srt")
        val withoutUrl = stream(1, "en", "SRT", null)
        val embedded = stream(2, "ja", "SRT", "https://e/2.srt", external = false)
        val eligible = ExternalSubtitleRules.eligible(
            listOf(withUrl, withoutUrl, embedded),
            emptySet(),
        )
        // 只有带直链的外挂轨合成；下标原样带出（行 id 凭它生成）。
        assertEquals(listOf(0 to withUrl), eligible)
    }

    @Test
    fun `blank url is not eligible`() {
        val eligible = ExternalSubtitleRules.eligible(
            listOf(stream(0, "zh", "SRT", "   ")),
            emptySet(),
        )
        assertTrue(eligible.isEmpty())
    }

    @Test
    fun `tracks the kernel already reports are not synthesized again`() {
        val first = stream(0, "zh", "SRT", "https://e/0.srt")
        val second = stream(1, "en", "SRT", "https://e/1.srt")
        val eligible = ExternalSubtitleRules.eligible(
            listOf(first, second),
            setOf("https://e/0.srt"),
        )
        // 内核已报出（sub-add 进去的）直链由内核行承担，不再合成。
        assertEquals(listOf(1 to second), eligible)
    }

    @Test
    fun `row id carries the stream index`() {
        val track = stream(3, "zh", "SRT", "https://e/3.srt")
        val rows = ExternalSubtitleRules.rows(
            listOf(3 to track),
            listOf("中文"),
            pendingUrl = null,
        )
        assertEquals(1, rows.size)
        assertEquals(ExternalSubtitleRules.trackId(3), rows[0].id)
        assertEquals("中文", rows[0].title)
    }

    @Test
    fun `selected follows the pending url only`() {
        val first = stream(0, "zh", "SRT", "https://e/0.srt")
        val second = stream(1, "en", "SRT", "https://e/1.srt")
        val eligible = ExternalSubtitleRules.eligible(
            listOf(first, second),
            emptySet(),
        )
        val rows = ExternalSubtitleRules.rows(
            eligible,
            listOf("中文", "英语"),
            pendingUrl = "https://e/1.srt",
        )
        assertEquals(listOf(false, true), rows.map { it.selected })
        // 没有挂起直链时全部不选中。
        val none = ExternalSubtitleRules.rows(eligible, listOf("中文", "英语"), null)
        assertTrue(none.none { it.selected })
    }

    @Test
    fun `detail carries format and external marker`() {
        val track = stream(0, "zh", "SRT", "https://e/0.srt")
        val rows = ExternalSubtitleRules.rows(
            listOf(0 to track),
            listOf("中文"),
            pendingUrl = null,
        )
        assertEquals("SRT · 外挂", rows[0].detail)
    }

    @Test
    fun `missing label falls back to language name`() {
        val track = stream(0, "zh", null, "https://e/0.srt")
        val rows = ExternalSubtitleRules.rows(
            listOf(0 to track),
            labels = emptyList(),
            pendingUrl = null,
        )
        // 标签没切过来时退语言名，不留空行。
        assertEquals("中文", rows[0].title)
        assertFalse(rows[0].title.isBlank())
    }
}