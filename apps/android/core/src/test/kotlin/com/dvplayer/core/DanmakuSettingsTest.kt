package com.dvplayer.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuSettingsTest {
    @Test
    fun `defaults match the other platforms`() {
        val s = DanmakuSettings()
        assertFalse(s.enabled)
        assertEquals(50, s.areaPercent)
        assertEquals(100, s.fontPercent)
        assertEquals(100, s.speedPercent)
        assertEquals(100, s.opacityPercent)
        assertEquals(2, s.strokeWidth)
        assertEquals(100, s.lineSpacingPercent)
        assertEquals(0, s.delaySeconds)
        assertEquals(0, s.lanes)
        assertEquals(DanmakuFont.SYSTEM, s.font)
        assertTrue(s.showFloating)
        assertTrue(s.showTop)
        assertTrue(s.showBottom)
        assertEquals(DanmakuConvert.SIMPLIFIED, s.convert)
        assertFalse(s.fixedToScroll)
        assertTrue(s.skipShortVideos)
        assertTrue(s.matchYear)
        assertTrue(s.saveHistory)
        assertTrue(s.searchHistory.isEmpty())
        assertTrue(s.customSources.isEmpty())
        assertEquals(DanmakuSettings.BUILT_IN_URL, s.sourceUrl)
        assertTrue(s.pipDanmaku)
        assertTrue(s.blockKeywords.isEmpty())
    }

    @Test
    fun `normalize clamps every numeric field`() {
        val s = DanmakuSettings(
            areaPercent = 0,
            fontPercent = 999,
            speedPercent = 1,
            opacityPercent = 0,
            strokeWidth = -3,
            lineSpacingPercent = 500,
            delaySeconds = -99,
            lanes = 40,
            blockKeywords = listOf("  剧透  ", "", "剧透", "a".repeat(80)),
            searchHistory = (1..15).map { DanmakuHistoryEntry("片 $it") },
            customSources = (1..9).map { DanmakuSource("源 $it", "https://h$it.example.com/") },
        ).normalized()
        assertEquals(DanmakuSettings.MIN_AREA, s.areaPercent)
        assertEquals(DanmakuSettings.MAX_FONT, s.fontPercent)
        assertEquals(DanmakuSettings.MIN_SPEED, s.speedPercent)
        assertEquals(DanmakuSettings.MIN_OPACITY, s.opacityPercent)
        assertEquals(DanmakuSettings.MIN_STROKE, s.strokeWidth)
        assertEquals(DanmakuSettings.MAX_LINE_SPACING, s.lineSpacingPercent)
        assertEquals(DanmakuSettings.MIN_DELAY, s.delaySeconds)
        assertEquals(DanmakuSettings.MAX_LANES, s.lanes)
        assertEquals(listOf("剧透", "a".repeat(DanmakuSettings.MAX_KEYWORD_LENGTH)), s.blockKeywords)
        assertEquals(DanmakuSettings.MAX_HISTORY, s.searchHistory.size)
        assertEquals(DanmakuSettings.MAX_SOURCES, s.customSources.size)
        assertEquals("https://h1.example.com", s.customSources.first().url)
    }

    @Test
    fun `type filter applies before fixed to scroll`() {
        val s = DanmakuSettings(showTop = false, fixedToScroll = true)
        assertFalse(s.showsMode(5))
        assertTrue(s.showsMode(4))
        assertTrue(s.showsMode(1))
        assertEquals(1, s.effectiveMode(5))
        assertEquals(1, s.effectiveMode(4))
        assertEquals(1, s.effectiveMode(1))
        assertEquals(4, DanmakuSettings().effectiveMode(4))
    }

    @Test
    fun `keywords match case-insensitively and by substring`() {
        val s = DanmakuSettings(blockKeywords = listOf("剧透", "SPOILER")).normalized()
        assertTrue(s.blocks("这里有剧透，快跑"))
        assertTrue(s.blocks("big spoiler ahead"))
        assertFalse(s.blocks("正常弹幕"))
        assertFalse(DanmakuSettings().blocks("剧透"))
    }

    @Test
    fun `short video skip needs known duration`() {
        val s = DanmakuSettings()
        assertTrue(s.skipsShortVideo(300.0))
        assertTrue(s.skipsShortVideo(599.9))
        assertFalse(s.skipsShortVideo(600.0))
        assertFalse(s.skipsShortVideo(0.0))
        assertFalse(DanmakuSettings(skipShortVideos = false).skipsShortVideo(60.0))
    }

    @Test
    fun `history dedupes and keeps newest first`() {
        val s = DanmakuSettings()
            .addingHistory(DanmakuHistoryEntry("某剧", episode = 1))
            .addingHistory(DanmakuHistoryEntry("某剧", episode = 2))
            .addingHistory(DanmakuHistoryEntry(" 某剧 ", episode = 1, year = 2024))
        assertEquals(3, s.searchHistory.size)
        assertEquals(1, s.searchHistory.first().episode)
        assertEquals(2024, s.searchHistory.first().year)
        assertEquals(2, s.searchHistory[1].episode)
        val full = (1..12).fold(DanmakuSettings()) { acc, i ->
            acc.addingHistory(DanmakuHistoryEntry("片 $i"))
        }
        assertEquals(DanmakuSettings.MAX_HISTORY, full.searchHistory.size)
        assertEquals("片 12", full.searchHistory.first().title)
    }

    @Test
    fun `keywords add ignores blanks and duplicates`() {
        val s = DanmakuSettings()
            .addingKeyword("  ")
            .addingKeyword("前方高能")
            .addingKeyword("前方高能")
            .addingKeyword("QAQ")
        assertEquals(listOf("前方高能", "QAQ"), s.blockKeywords)
    }

    @Test
    fun `active source falls back to builtin`() {
        assertEquals(DanmakuSettings.BUILT_IN_URL, DanmakuSettings().activeSourceUrl)
        val custom = DanmakuSource("镜像", "https://dm.example.com")
        val enabled = DanmakuSettings(
            customSources = listOf(custom), sourceUrl = custom.url,
        )
        assertEquals(custom.url, enabled.activeSourceUrl)
        assertEquals(
            DanmakuSettings.BUILT_IN_URL,
            enabled.copy(sourceUrl = "https://gone.example.com").activeSourceUrl,
        )
        assertEquals(
            DanmakuSettings.BUILT_IN_URL,
            enabled.copy(customSources = listOf(custom.copy(enabled = false))).activeSourceUrl,
        )
        assertEquals(
            listOf(DanmakuSource.builtIn, custom),
            enabled.sources,
        )
    }

    @Test
    fun `custom source must be http and is not the builtin`() {
        assertNull(DanmakuSource("x", "ftp://bad").normalized())
        assertNull(DanmakuSource("  ", "https://a.example.com").normalized())
        assertNull(DanmakuSource("自带", DanmakuSettings.BUILT_IN_URL).normalized())
        assertEquals(
            "https://a.example.com",
            DanmakuSource(" 源 ", " https://a.example.com/ ").normalized()?.url,
        )
    }

    @Test
    fun `reset display keeps user data and resets only display items`() {
        // 「恢复显示默认」只动显示项：总开关 / 源 / 搜索记录 / 屏蔽词 / 行为选项
        // 都必须原样保留（设置页与播放页面板都接 resetDisplay，不是全量重置）。
        val custom = DanmakuSource("自建", "http://10.0.0.2:9321/TOKEN")
        val settings = DanmakuSettings(
            enabled = true,
            areaPercent = 30,
            fontPercent = 150,
            speedPercent = 60,
            opacityPercent = 40,
            strokeWidth = 5,
            lineSpacingPercent = 140,
            delaySeconds = 7,
            lanes = 8,
            font = DanmakuFont.SERIF,
            showFloating = false,
            showTop = false,
            showBottom = false,
            fixedToScroll = true,
            convert = DanmakuConvert.TRADITIONAL,
            skipShortVideos = false,
            matchYear = false,
            saveHistory = false,
            pipDanmaku = false,
            searchHistory = listOf(DanmakuHistoryEntry("某剧", 2, 2024, 99)),
            customSources = listOf(custom),
            sourceUrl = custom.url,
            blockKeywords = listOf("剧透"),
        )
        val reset = settings.resetDisplay()

        // 用户数据原样保留。
        assertTrue(reset.enabled)
        assertEquals(listOf(custom), reset.customSources)
        assertEquals(custom.url, reset.sourceUrl)
        assertEquals(listOf("剧透"), reset.blockKeywords)
        assertEquals(listOf(DanmakuHistoryEntry("某剧", 2, 2024, 99)), reset.searchHistory)

        // 行为 / 匹配选项保留。
        assertEquals(DanmakuConvert.TRADITIONAL, reset.convert)
        assertFalse(reset.skipShortVideos)
        assertFalse(reset.matchYear)
        assertFalse(reset.saveHistory)
        assertFalse(reset.pipDanmaku)

        // 显示项全部回默认。
        assertEquals(50, reset.areaPercent)
        assertEquals(100, reset.fontPercent)
        assertEquals(100, reset.speedPercent)
        assertEquals(100, reset.opacityPercent)
        assertEquals(2, reset.strokeWidth)
        assertEquals(100, reset.lineSpacingPercent)
        assertEquals(0, reset.delaySeconds)
        assertEquals(0, reset.lanes)
        assertEquals(DanmakuFont.SYSTEM, reset.font)
        assertTrue(reset.showFloating)
        assertTrue(reset.showTop)
        assertTrue(reset.showBottom)
        assertFalse(reset.fixedToScroll)
    }

    @Test
    fun `codec round trips and keeps legacy font size`() {
        val settings = DanmakuSettings(
            enabled = true,
            areaPercent = 75,
            fontPercent = 125,
            delaySeconds = -3,
            lanes = 4,
            font = DanmakuFont.SERIF,
            convert = DanmakuConvert.TRADITIONAL,
            fixedToScroll = true,
            skipShortVideos = false,
            matchYear = false,
            saveHistory = false,
            searchHistory = listOf(DanmakuHistoryEntry("某剧", 2, 2024, 99)),
            customSources = listOf(DanmakuSource("镜像", "https://dm.example.com")),
            sourceUrl = "https://dm.example.com",
            blockKeywords = listOf("剧透"),
        )
        val values = DanmakuSettingsCodec.encode(settings)
        assertEquals(settings.normalized(), DanmakuSettingsCodec.decode(values))
    }

    @Test
    fun `codec falls back per field and migrates legacy font size`() {
        val values = mapOf(
            "enabled" to "true",
            "area_percent" to "nope",
            "font_size" to 30,
            "speed_percent" to 999,
            "search_history" to "{broken",
            "custom_sources" to "[]",
            "font" to "comic-sans",
            "block_keywords" to "[\"剧透\",\"\"]",
        )
        val s = DanmakuSettingsCodec.decode(values)
        assertTrue(s.enabled)
        assertEquals(50, s.areaPercent)
        assertEquals(125, s.fontPercent)
        assertEquals(DanmakuSettings.MAX_SPEED, s.speedPercent)
        assertTrue(s.searchHistory.isEmpty())
        assertEquals(DanmakuFont.SYSTEM, s.font)
        assertEquals(listOf("剧透"), s.blockKeywords)
    }

    @Test
    fun `legacy font size migrates against the historical base and percent wins`() {
        // 旧数据只有 font_size（绝对脚本字号）时，按历史基准 24 换算百分比：
        // 默认 24 → 100%，在新基准下自动放大；自定义字号保持相对比例。
        assertEquals(100, DanmakuSettingsCodec.decode(mapOf("font_size" to 24)).fontPercent)
        assertEquals(150, DanmakuSettingsCodec.decode(mapOf("font_size" to 36)).fontPercent)
        // 基准抬到 38 后迁移除数仍是 24：29 基准时代落盘的默认档迁成 120%，
        // 在 38 基准下比 100% 更大，符合「老用户自动放大」的既有语义。
        assertEquals(120, DanmakuSettingsCodec.decode(mapOf("font_size" to 29)).fontPercent)
        // 已落盘 font_percent 的用户原样保留（不被旧 font_size 键覆盖）。
        assertEquals(
            130,
            DanmakuSettingsCodec.decode(
                mapOf("font_percent" to 130, "font_size" to 24),
            ).fontPercent,
        )
    }

    @Test
    fun `codec drops malformed history and sources`() {
        val rawHistory = """[{"title":"  "},{"title":"某剧","episode":0,"year":3000}]"""
        val rawSources = """[{"name":"坏","url":"ftp://x"},{"name":"好","url":"https://ok.example.com/"}]"""
        val s = DanmakuSettingsCodec.decode(
            mapOf(
                DanmakuSettingsCodec.KEY_HISTORY to rawHistory,
                DanmakuSettingsCodec.KEY_SOURCES to rawSources,
            ),
        )
        assertEquals(1, s.searchHistory.size)
        assertNull(s.searchHistory.first().episode)
        assertNull(s.searchHistory.first().year)
        assertEquals(listOf("https://ok.example.com"), s.customSources.map { it.url })
    }

    @Test
    fun `sync codec uses desktop camelCase object and json arrays`() {
        val settings = DanmakuSettings(
            enabled = true,
            areaPercent = 75,
            fontPercent = 125,
            speedPercent = 90,
            opacityPercent = 80,
            strokeWidth = 3,
            lineSpacingPercent = 110,
            delaySeconds = -3,
            lanes = 4,
            font = DanmakuFont.SERIF,
            showFloating = false,
            showBottom = false,
            convert = DanmakuConvert.TRADITIONAL,
            fixedToScroll = true,
            skipShortVideos = false,
            matchYear = false,
            saveHistory = false,
            searchHistory = listOf(DanmakuHistoryEntry("某剧", 2, 2024, 99)),
            customSources = listOf(DanmakuSource("镜像", "https://dm.example.com")),
            sourceUrl = "https://dm.example.com",
            pipDanmaku = false,
            blockKeywords = listOf("剧透"),
        )
        val json = DanmakuSettingsCodec.encodeSync(settings)
        assertEquals("75", (json["areaPercent"] as JsonPrimitive).content)
        assertTrue(json["searchHistory"] is JsonArray)
        assertTrue(json["customSources"] is JsonArray)
        assertTrue(json["blockKeywords"] is JsonArray)
        assertFalse(json.containsKey("settings"))
        assertEquals(settings.normalized(), DanmakuSettingsCodec.decodeSync(json))
    }

    @Test
    fun `sync codec reads desktop payload and preserves missing android-only field`() {
        val desktop = Json.parseToJsonElement(
            """{
                "enabled":true,"areaPercent":75,"fontPercent":125,"speedPercent":90,
                "opacityPercent":80,"strokeWidth":3,"lineSpacingPercent":110,
                "delaySeconds":-3,"lanes":4,"font":"serif","showFloating":false,
                "showTop":true,"showBottom":false,"convert":"traditional",
                "fixedToScroll":true,"skipShortVideos":false,"matchYear":false,
                "saveHistory":false,
                "searchHistory":[{"title":"某剧","episode":2,"year":2024,"episodeId":99}],
                "customSources":[{"name":"镜像","url":"https://dm.example.com","enabled":true}],
                "sourceUrl":"https://dm.example.com","blockKeywords":["剧透"]
            }""",
        )
        val current = DanmakuSettings(pipDanmaku = false)
        val s = DanmakuSettingsCodec.decodeSync(desktop, current)
        assertTrue(s.enabled)
        assertEquals(75, s.areaPercent)
        assertEquals(DanmakuFont.SERIF, s.font)
        assertEquals(DanmakuConvert.TRADITIONAL, s.convert)
        assertEquals(listOf(DanmakuHistoryEntry("某剧", 2, 2024, 99)), s.searchHistory)
        assertEquals(listOf("剧透"), s.blockKeywords)
        assertFalse(s.pipDanmaku)
    }

    @Test
    fun `sync codec still reads legacy nested android payload`() {
        val legacy = Json.parseToJsonElement(
            """{"settings":{
                "enabled":true,"area_percent":60,"font_percent":115,"font":"serif",
                "show_floating":false,"search_history":"[{\"title\":\"旧剧\"}]",
                "custom_sources":"[{\"name\":\"旧源\",\"url\":\"https://old.example.com\"}]",
                "block_keywords":"[\"剧透\"]","pip_danmaku":false
            }}""",
        )
        val s = DanmakuSettingsCodec.decodeSync(legacy)
        assertTrue(s.enabled)
        assertEquals(60, s.areaPercent)
        assertEquals(115, s.fontPercent)
        assertEquals(DanmakuFont.SERIF, s.font)
        assertFalse(s.showFloating)
        assertEquals(listOf("旧剧"), s.searchHistory.map { it.title })
        assertEquals(listOf("https://old.example.com"), s.customSources.map { it.url })
        assertEquals(listOf("剧透"), s.blockKeywords)
        assertFalse(s.pipDanmaku)
    }
}
