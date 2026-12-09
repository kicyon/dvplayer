package com.dvplayer.ui.phone.data

import com.dvplayer.core.LineInfo
import com.dvplayer.core.SourceConfig
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 线路别名的跨端契约：旧配置没有 lineNames 也能读；新别名随配置往返；
 * 核心给的默认名从 LineInfo.name 透传。
 */
class LineAliasTest {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    @Test
    fun oldConfigWithoutLineNamesStillDecodes() {
        val config = json.decodeFromString<SourceConfig>(
            """{"id":"s1","name":"旧源","kind":"emby","base":"http://10.0.0.2:8096"}""",
        )
        assertTrue(config.lineNames.isEmpty())
        assertNull(config.lineNames["http://10.0.0.2:8096"])
    }

    @Test
    fun aliasesRoundTripByUrl() {
        val config = SourceConfig(
            id = "s1",
            name = "源",
            kind = "emby",
            base = "http://10.0.0.2:8096",
            lines = listOf("https://media.example.com"),
            lineNames = mapOf(
                "http://10.0.0.2:8096" to "家里",
                "https://media.example.com" to "公网",
            ),
        )
        val decoded = json.decodeFromString<SourceConfig>(json.encodeToString(SourceConfig.serializer(), config))
        assertEquals("家里", decoded.lineNames["http://10.0.0.2:8096"])
        assertEquals("公网", decoded.lineNames["https://media.example.com"])
    }

    @Test
    fun coreDefaultNameIsDecodedFromLineInfo() {
        val line = json.decodeFromString<LineInfo>(
            """{"url":"http://a:8096","name":"主线路","kind":"local","kindLabel":"本地","scheme":"http","host":"a","port":8096,"address":"a:8096","current":true}""",
        )
        assertEquals("主线路", line.name)
    }
}
