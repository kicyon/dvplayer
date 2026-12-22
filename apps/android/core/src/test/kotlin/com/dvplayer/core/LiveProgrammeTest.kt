package com.dvplayer.core

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `hubLiveProgrammes` 返回的 camelCase 节目单模型契约。 */
class LiveProgrammeTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    @Test
    fun `decodes camelCase live programme fields from hub`() {
        val raw = """
            {
              "id": "s1:p1",
              "title": "晚间新闻",
              "description": "今日要闻",
              "posterPath": "s1:poster",
              "startMs": 1700000000000,
              "endMs": 1700003600000,
              "canCatchup": true,
              "isLive": false,
              "playItemId": "s1:i-news"
            }
        """.trimIndent()
        val programme = json.decodeFromString<LiveProgramme>(raw)
        assertEquals("s1:p1", programme.id)
        assertEquals("晚间新闻", programme.title)
        assertEquals("今日要闻", programme.description)
        assertEquals("s1:poster", programme.posterPath)
        assertEquals(1_700_000_000_000L, programme.startMs)
        assertEquals(1_700_003_600_000L, programme.endMs)
        assertTrue(programme.canCatchup)
        assertFalse(programme.isLive)
        assertEquals("s1:i-news", programme.playItemId)
    }

    @Test
    fun `optional fields default safely`() {
        val programme = json.decodeFromString<LiveProgramme>("""{"id":"p","title":"现在"}""")
        assertNull(programme.description)
        assertNull(programme.posterPath)
        assertNull(programme.endMs)
        assertNull(programme.playItemId)
        assertEquals(0L, programme.startMs)
        assertFalse(programme.canCatchup)
        assertFalse(programme.isLive)
    }
}
