package com.dvplayer.core

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * 弹幕的全局设置。三端（macOS / Windows / Android）同一套字段、默认值与范围。
 *
 * 显示类设置的默认值是「不改变现有观感」：100% 字号 / 速度 / 行距 / 不透明度、
 * 描边 2、区域半屏；类型筛选全开。设置页与播放页「弹幕 → 显示设置」共用，
 * 播放中改任何一项都只重排、不联网。
 *
 * [blockKeywords] 是屏蔽词，命中任一词（忽略大小写、包含即算）的弹幕不显示。
 * [searchHistory] 与 [customSources] 都是有上限的小列表，落在本地。
 */
data class DanmakuSettings(
    /** 打开播放页时默认开弹幕。 */
    val enabled: Boolean = false,
    /** 显示区域：占画面高度的百分比（10–100）。 */
    val areaPercent: Int = 50,
    /** 字号倍数（70–150，100 = 默认 38 号 ASS 字 / 面板 25px）。 */
    val fontPercent: Int = 100,
    /** 滚动速度（50–200，100 = 260px/s，平均 9 秒划过一屏）。 */
    val speedPercent: Int = 100,
    /** 不透明度（20–100）。 */
    val opacityPercent: Int = 100,
    /** 描边宽度（0–6，0 = 不描边）。 */
    val strokeWidth: Int = 2,
    /** 行距倍数（80–160，100 = 字号 1.3 倍）。 */
    val lineSpacingPercent: Int = 100,
    /** 延迟：正数让弹幕晚出现，负数提前（-30–30 秒）。 */
    val delaySeconds: Int = 0,
    /** 最多几行（0 = 按区域自动）。 */
    val lanes: Int = 0,
    /** 字体：系统默认 / 衬线。 */
    val font: DanmakuFont = DanmakuFont.SYSTEM,
    /** 显示滚动（浮动）弹幕。 */
    val showFloating: Boolean = true,
    /** 显示顶部固定弹幕。 */
    val showTop: Boolean = true,
    /** 显示底部固定弹幕。 */
    val showBottom: Boolean = true,
    /** 简繁转换：请求弹弹play 时带上 chConvert。 */
    val convert: DanmakuConvert = DanmakuConvert.SIMPLIFIED,
    /** 固定弹幕（顶 / 底）转成滚动弹幕。 */
    val fixedToScroll: Boolean = false,
    /** 视频短于 10 分钟时不自动加载（手动打开 / 搜索 / 导入不受影响）。 */
    val skipShortVideos: Boolean = true,
    /** 匹配时带年份：候选条目有年份时，优先同年（±1）的结果。 */
    val matchYear: Boolean = true,
    /** 保存手动搜索记录。 */
    val saveHistory: Boolean = true,
    /** 手动搜索记录，最新在前。 */
    val searchHistory: List<DanmakuHistoryEntry> = emptyList(),
    /** 自定义弹幕 API（弹弹play 兼容地址）；内置源不在这个列表里。 */
    val customSources: List<DanmakuSource> = emptyList(),
    /** 当前使用的源地址；找不到 / 被关掉时退回内置源。 */
    val sourceUrl: String = BUILT_IN_URL,
    /** 画中画里也显示弹幕（Android 支持，桌面端没有这一项）。 */
    val pipDanmaku: Boolean = true,
    /** 屏蔽词列表。 */
    val blockKeywords: List<String> = emptyList(),
) {
    /** 内置源 + 已启用的自定义源。 */
    val sources: List<DanmakuSource>
        get() = listOf(DanmakuSource.builtIn) + customSources.filter { it.enabled }

    /** 真正的请求地址：选中的源被删 / 被关时退回内置源。 */
    val activeSourceUrl: String
        get() = sources.firstOrNull { it.url == sourceUrl }?.url ?: BUILT_IN_URL

    /** 某一类弹幕是否显示（类型筛选在「固定转浮动」之前判定）。 */
    fun showsMode(mode: Int): Boolean = when (mode) {
        4 -> showBottom
        5 -> showTop
        else -> showFloating
    }

    /** 命中屏蔽词（包含即算，忽略大小写）。 */
    fun blocks(text: String): Boolean {
        if (blockKeywords.isEmpty()) return false
        val lower = text.lowercase()
        return blockKeywords.any { lower.contains(it.lowercase()) }
    }

    /** 当前设置下这条弹幕实际用的模式（固定转浮动之后）。 */
    fun effectiveMode(mode: Int): Int =
        if (fixedToScroll && (mode == 4 || mode == 5)) 1 else mode

    /** 短视频是否短到不自动加载。 */
    fun skipsShortVideo(durationSeconds: Double): Boolean =
        skipShortVideos && durationSeconds > 0 && durationSeconds < SKIP_SHORT_SECONDS

    /** 实际是否显示：设置页总开关 && 播放页本集开关。 */
    fun isVisible(itemEnabled: Boolean): Boolean = enabled && itemEnabled

    /** 只把显示类设置恢复默认，不动总开关 / 源 / 搜索记录 / 关键词。 */
    fun resetDisplay(): DanmakuSettings = copy(
        areaPercent = 50,
        fontPercent = 100,
        speedPercent = 100,
        opacityPercent = 100,
        strokeWidth = 2,
        lineSpacingPercent = 100,
        delaySeconds = 0,
        lanes = 0,
        font = DanmakuFont.SYSTEM,
        showFloating = true,
        showTop = true,
        showBottom = true,
        fixedToScroll = false,
    )

    /** 记一条搜索记录：去重、最新在前、最多 [MAX_HISTORY] 条。 */
    fun addingHistory(entry: DanmakuHistoryEntry): DanmakuSettings {
        val clean = entry.normalized() ?: return this
        val rest = searchHistory.filterNot { it.sameQuery(clean) }
        return copy(searchHistory = (listOf(clean) + rest).take(MAX_HISTORY))
    }

    /** 加一个屏蔽词；空串 / 重复（忽略大小写）不加。 */
    fun addingKeyword(raw: String): DanmakuSettings {
        val word = raw.trim().take(MAX_KEYWORD_LENGTH)
        if (word.isEmpty()) return this
        if (blockKeywords.any { it.equals(word, ignoreCase = true) }) return this
        return copy(blockKeywords = (blockKeywords + word).take(MAX_KEYWORDS))
    }

    fun normalized(): DanmakuSettings = copy(
        areaPercent = areaPercent.coerceIn(MIN_AREA, MAX_AREA),
        fontPercent = fontPercent.coerceIn(MIN_FONT, MAX_FONT),
        speedPercent = speedPercent.coerceIn(MIN_SPEED, MAX_SPEED),
        opacityPercent = opacityPercent.coerceIn(MIN_OPACITY, MAX_OPACITY),
        strokeWidth = strokeWidth.coerceIn(MIN_STROKE, MAX_STROKE),
        lineSpacingPercent = lineSpacingPercent.coerceIn(MIN_LINE_SPACING, MAX_LINE_SPACING),
        delaySeconds = delaySeconds.coerceIn(MIN_DELAY, MAX_DELAY),
        lanes = lanes.coerceIn(0, MAX_LANES),
        searchHistory = searchHistory.mapNotNull { it.normalized() }
            .distinctBy { it.queryKey }
            .take(MAX_HISTORY),
        customSources = customSources.mapNotNull { it.normalized() }
            .distinctBy { it.url }
            .take(MAX_SOURCES),
        blockKeywords = blockKeywords.map { it.trim().take(MAX_KEYWORD_LENGTH) }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .take(MAX_KEYWORDS),
        sourceUrl = sourceUrl.trim().trimEnd('/').ifEmpty { BUILT_IN_URL },
    )

    companion object {
        const val BUILT_IN_URL = "https://api.dandanplay.net"

        const val MIN_AREA = 10
        const val MAX_AREA = 100
        const val MIN_FONT = 70
        const val MAX_FONT = 150
        const val MIN_SPEED = 50
        const val MAX_SPEED = 200
        const val MIN_OPACITY = 20
        const val MAX_OPACITY = 100
        const val MIN_STROKE = 0
        const val MAX_STROKE = 6
        const val MIN_LINE_SPACING = 80
        const val MAX_LINE_SPACING = 160
        const val MIN_DELAY = -30
        const val MAX_DELAY = 30
        const val MAX_LANES = 12

        /** 短视频（< 10 分钟）不自动加载。 */
        const val SKIP_SHORT_SECONDS = 600.0

        const val MAX_HISTORY = 10
        const val MAX_SOURCES = 6
        const val MAX_KEYWORDS = 30
        const val MAX_KEYWORD_LENGTH = 30

        /** 显示设置的步进（设置页与播放页的加减按钮共用）。 */
        const val STEP_AREA = 5
        const val STEP_FONT = 5
        const val STEP_SPEED = 10
        const val STEP_OPACITY = 5
        const val STEP_STROKE = 1
        const val STEP_LINE_SPACING = 5
        const val STEP_DELAY = 1
        const val STEP_LANES = 1
    }
}

/** 弹幕字体：只做「系统」和「衬线」两档，三端都能落地。 */
enum class DanmakuFont(val id: String, val label: String) {
    SYSTEM("system", "系统默认"),
    SERIF("serif", "衬线");

    companion object {
        fun fromId(id: String?): DanmakuFont =
            entries.firstOrNull { it.id == id } ?: SYSTEM
    }
}

/** 简繁转换：对应弹弹play 的 `chConvert`（0 不转换 / 1 简体 / 2 繁体）。 */
enum class DanmakuConvert(val id: String, val label: String, val chConvert: Int) {
    NONE("none", "不转换", 0),
    SIMPLIFIED("simplified", "简体", 1),
    TRADITIONAL("traditional", "繁体", 2);

    companion object {
        /** 默认转简体：和桌面端之前的固定行为一致。 */
        fun fromId(id: String?): DanmakuConvert =
            entries.firstOrNull { it.id == id } ?: SIMPLIFIED
    }
}

/**
 * 一个弹幕 API。内置源 id 固定为 [DanmakuSource.builtIn]；自定义源用地址当 id
 * （地址唯一，改地址就是另一条源，不做原地编辑）。
 */
data class DanmakuSource(
    val name: String,
    val url: String,
    val enabled: Boolean = true,
) {
    val id: String get() = url

    fun normalized(): DanmakuSource? {
        val cleanName = name.trim().take(40)
        val cleanUrl = url.trim().trimEnd('/')
        if (cleanName.isEmpty()) return null
        if (!cleanUrl.startsWith("https://") && !cleanUrl.startsWith("http://")) return null
        if (cleanUrl == DanmakuSettings.BUILT_IN_URL) return null
        return copy(name = cleanName, url = cleanUrl)
    }

    companion object {
        val builtIn = DanmakuSource("弹弹play", DanmakuSettings.BUILT_IN_URL)
    }
}

/** 一条手动搜索记录：重搜时原样带回片名 / 集号 / 年份。 */
data class DanmakuHistoryEntry(
    val title: String,
    val episode: Int? = null,
    val year: Int? = null,
    val episodeId: Int? = null,
) {
    val queryKey: String
        get() = "${title.lowercase()}|${episode ?: ""}|${year ?: ""}"

    fun sameQuery(other: DanmakuHistoryEntry): Boolean = queryKey == other.queryKey

    fun normalized(): DanmakuHistoryEntry? {
        val cleanTitle = title.trim().take(80)
        if (cleanTitle.isEmpty()) return null
        return copy(
            title = cleanTitle,
            episode = episode?.takeIf { it in 1..10_000 },
            year = year?.takeIf { it in 1900..2100 },
            episodeId = episodeId?.takeIf { it > 0 },
        )
    }
}

/**
 * SharedPreferences 编解码。键名和字段一一对应（保持旧的 enabled / area_percent /
 * font_size 键，老配置能直接读）；坏值只回退自己。列表存 JSON 字符串。
 */
object DanmakuSettingsCodec {
    const val KEY_ENABLED = "enabled"
    const val KEY_AREA = "area_percent"
    const val KEY_FONT_PERCENT = "font_percent"
    const val KEY_SPEED = "speed_percent"
    const val KEY_OPACITY = "opacity_percent"
    const val KEY_STROKE = "stroke_width"
    const val KEY_LINE_SPACING = "line_spacing_percent"
    const val KEY_DELAY = "delay_seconds"
    const val KEY_LANES = "lanes"
    const val KEY_FONT = "font"
    const val KEY_SHOW_FLOATING = "show_floating"
    const val KEY_SHOW_TOP = "show_top"
    const val KEY_SHOW_BOTTOM = "show_bottom"
    const val KEY_CONVERT = "convert"
    const val KEY_FIXED_TO_SCROLL = "fixed_to_scroll"
    const val KEY_SKIP_SHORT = "skip_short_videos"
    const val KEY_MATCH_YEAR = "match_year"
    const val KEY_SAVE_HISTORY = "save_history"
    const val KEY_HISTORY = "search_history"
    const val KEY_SOURCES = "custom_sources"
    const val KEY_SOURCE_URL = "source_url"
    const val KEY_PIP = "pip_danmaku"
    const val KEY_KEYWORDS = "block_keywords"

    /** 旧版字号是 ASS 脚本字号（18–54，默认 24），迁到百分比。 */
    const val LEGACY_KEY_FONT_SIZE = "font_size"

    /** 历史基准：旧版落盘的绝对字号相对它换算百分比。固定 24，不随当前默认字号调整。 */
    private const val LEGACY_FONT_BASE = 24.0

    fun decode(values: Map<String, Any?>): DanmakuSettings {
        val fallback = DanmakuSettings()
        val fontPercent = values.int(KEY_FONT_PERCENT)
            ?: values.int(LEGACY_KEY_FONT_SIZE)?.let {
                (it * 100 / LEGACY_FONT_BASE).toInt()
                    .coerceIn(DanmakuSettings.MIN_FONT, DanmakuSettings.MAX_FONT)
            }
            ?: fallback.fontPercent
        return DanmakuSettings(
            enabled = values.boolean(KEY_ENABLED) ?: fallback.enabled,
            areaPercent = values.int(KEY_AREA) ?: fallback.areaPercent,
            fontPercent = fontPercent,
            speedPercent = values.int(KEY_SPEED) ?: fallback.speedPercent,
            opacityPercent = values.int(KEY_OPACITY) ?: fallback.opacityPercent,
            strokeWidth = values.int(KEY_STROKE) ?: fallback.strokeWidth,
            lineSpacingPercent = values.int(KEY_LINE_SPACING) ?: fallback.lineSpacingPercent,
            delaySeconds = values.int(KEY_DELAY) ?: fallback.delaySeconds,
            lanes = values.int(KEY_LANES) ?: fallback.lanes,
            font = DanmakuFont.fromId(values.string(KEY_FONT)),
            showFloating = values.boolean(KEY_SHOW_FLOATING) ?: fallback.showFloating,
            showTop = values.boolean(KEY_SHOW_TOP) ?: fallback.showTop,
            showBottom = values.boolean(KEY_SHOW_BOTTOM) ?: fallback.showBottom,
            convert = DanmakuConvert.fromId(values.string(KEY_CONVERT)),
            fixedToScroll = values.boolean(KEY_FIXED_TO_SCROLL) ?: fallback.fixedToScroll,
            skipShortVideos = values.boolean(KEY_SKIP_SHORT) ?: fallback.skipShortVideos,
            matchYear = values.boolean(KEY_MATCH_YEAR) ?: fallback.matchYear,
            saveHistory = values.boolean(KEY_SAVE_HISTORY) ?: fallback.saveHistory,
            searchHistory = decodeHistory(values.string(KEY_HISTORY)),
            customSources = decodeSources(values.string(KEY_SOURCES)),
            sourceUrl = values.string(KEY_SOURCE_URL) ?: fallback.sourceUrl,
            pipDanmaku = values.boolean(KEY_PIP) ?: fallback.pipDanmaku,
            blockKeywords = decodeKeywords(values.string(KEY_KEYWORDS)),
        ).normalized()
    }

    fun encode(settings: DanmakuSettings): Map<String, Any> {
        val s = settings.normalized()
        return mapOf(
            KEY_ENABLED to s.enabled,
            KEY_AREA to s.areaPercent,
            KEY_FONT_PERCENT to s.fontPercent,
            KEY_SPEED to s.speedPercent,
            KEY_OPACITY to s.opacityPercent,
            KEY_STROKE to s.strokeWidth,
            KEY_LINE_SPACING to s.lineSpacingPercent,
            KEY_DELAY to s.delaySeconds,
            KEY_LANES to s.lanes,
            KEY_FONT to s.font.id,
            KEY_SHOW_FLOATING to s.showFloating,
            KEY_SHOW_TOP to s.showTop,
            KEY_SHOW_BOTTOM to s.showBottom,
            KEY_CONVERT to s.convert.id,
            KEY_FIXED_TO_SCROLL to s.fixedToScroll,
            KEY_SKIP_SHORT to s.skipShortVideos,
            KEY_MATCH_YEAR to s.matchYear,
            KEY_SAVE_HISTORY to s.saveHistory,
            KEY_HISTORY to encodeHistory(s.searchHistory),
            KEY_SOURCES to encodeSources(s.customSources),
            KEY_SOURCE_URL to s.sourceUrl,
            KEY_PIP to s.pipDanmaku,
            KEY_KEYWORDS to encodeKeywords(s.blockKeywords),
        )
    }

    /** 跨端同步格式：与桌面端 DanmakuSettings 的 JSON 同名、同结构（直出字段，列表为 JSON 数组）。 */
    fun encodeSync(settings: DanmakuSettings): JsonObject {
        val s = settings.normalized()
        return buildJsonObject {
            put("enabled", s.enabled)
            put("areaPercent", s.areaPercent)
            put("fontPercent", s.fontPercent)
            put("speedPercent", s.speedPercent)
            put("opacityPercent", s.opacityPercent)
            put("strokeWidth", s.strokeWidth)
            put("lineSpacingPercent", s.lineSpacingPercent)
            put("delaySeconds", s.delaySeconds)
            put("lanes", s.lanes)
            put("font", s.font.id)
            put("showFloating", s.showFloating)
            put("showTop", s.showTop)
            put("showBottom", s.showBottom)
            put("convert", s.convert.id)
            put("fixedToScroll", s.fixedToScroll)
            put("skipShortVideos", s.skipShortVideos)
            put("matchYear", s.matchYear)
            put("saveHistory", s.saveHistory)
            put(
                "searchHistory",
                buildJsonArray {
                    s.searchHistory.forEach { entry ->
                        add(
                            buildJsonObject {
                                put("title", entry.title)
                                entry.episode?.let { put("episode", it) }
                                entry.year?.let { put("year", it) }
                                entry.episodeId?.let { put("episodeId", it) }
                            },
                        )
                    }
                },
            )
            put(
                "customSources",
                buildJsonArray {
                    s.customSources.forEach { source ->
                        add(
                            buildJsonObject {
                                put("name", source.name)
                                put("url", source.url)
                                put("enabled", source.enabled)
                            },
                        )
                    }
                },
            )
            put("sourceUrl", s.sourceUrl)
            put("pipDanmaku", s.pipDanmaku)
            put("blockKeywords", buildJsonArray { s.blockKeywords.forEach { add(JsonPrimitive(it)) } })
        }
    }

    /** 解析跨端同步格式；缺字段沿用本机值。兼容 0.1.20 曾写出的 { settings: { snake_case } } 旧格式。 */
    fun decodeSync(element: JsonElement?, current: DanmakuSettings = DanmakuSettings()): DanmakuSettings {
        val root = element as? JsonObject ?: return current
        val obj = (root["settings"] as? JsonObject) ?: root
        fun str(key: String): String? =
            (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        fun bool(key: String): Boolean? =
            (obj[key] as? JsonPrimitive)?.booleanOrNull
        fun int(key: String): Int? =
            (obj[key] as? JsonPrimitive)?.intOrNull
        fun keywords(): List<String>? {
            val value = obj["blockKeywords"] ?: obj["block_keywords"] ?: return null
            return when (value) {
                is JsonArray -> value.mapNotNull {
                    (it as? JsonPrimitive)?.takeIf { primitive -> primitive.isString }?.content
                }
                is JsonPrimitive -> decodeKeywords(value.contentOrNull)
                else -> null
            }
        }
        fun history(): List<DanmakuHistoryEntry>? {
            val value = obj["searchHistory"] ?: obj["search_history"] ?: return null
            if (value is JsonPrimitive) return decodeHistory(value.contentOrNull)
            val array = value as? JsonArray ?: return null
            return array.mapNotNull { item ->
                val entry = item as? JsonObject ?: return@mapNotNull null
                val title = (entry["title"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                DanmakuHistoryEntry(
                    title = title,
                    episode = (entry["episode"] as? JsonPrimitive)?.intOrNull,
                    year = (entry["year"] as? JsonPrimitive)?.intOrNull,
                    episodeId = (entry["episodeId"] as? JsonPrimitive)?.intOrNull,
                )
            }
        }
        fun sources(): List<DanmakuSource>? {
            val value = obj["customSources"] ?: obj["custom_sources"] ?: return null
            if (value is JsonPrimitive) return decodeSources(value.contentOrNull)
            val array = value as? JsonArray ?: return null
            return array.mapNotNull { item ->
                val source = item as? JsonObject ?: return@mapNotNull null
                val name = (source["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val url = (source["url"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                DanmakuSource(
                    name = name,
                    url = url,
                    enabled = (source["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true,
                )
            }
        }
        return DanmakuSettings(
            enabled = bool("enabled") ?: current.enabled,
            areaPercent = (int("areaPercent") ?: int("area_percent")) ?: current.areaPercent,
            fontPercent = (int("fontPercent") ?: int("font_percent")) ?: current.fontPercent,
            speedPercent = (int("speedPercent") ?: int("speed_percent")) ?: current.speedPercent,
            opacityPercent = (int("opacityPercent") ?: int("opacity_percent")) ?: current.opacityPercent,
            strokeWidth = (int("strokeWidth") ?: int("stroke_width")) ?: current.strokeWidth,
            lineSpacingPercent = (int("lineSpacingPercent") ?: int("line_spacing_percent"))
                ?: current.lineSpacingPercent,
            delaySeconds = (int("delaySeconds") ?: int("delay_seconds")) ?: current.delaySeconds,
            lanes = int("lanes") ?: current.lanes,
            font = DanmakuFont.fromId(str("font") ?: current.font.id),
            showFloating = (bool("showFloating") ?: bool("show_floating")) ?: current.showFloating,
            showTop = (bool("showTop") ?: bool("show_top")) ?: current.showTop,
            showBottom = (bool("showBottom") ?: bool("show_bottom")) ?: current.showBottom,
            convert = DanmakuConvert.fromId(str("convert") ?: current.convert.id),
            fixedToScroll = (bool("fixedToScroll") ?: bool("fixed_to_scroll")) ?: current.fixedToScroll,
            skipShortVideos = (bool("skipShortVideos") ?: bool("skip_short_videos"))
                ?: current.skipShortVideos,
            matchYear = (bool("matchYear") ?: bool("match_year")) ?: current.matchYear,
            saveHistory = (bool("saveHistory") ?: bool("save_history")) ?: current.saveHistory,
            searchHistory = history() ?: current.searchHistory,
            customSources = sources() ?: current.customSources,
            sourceUrl = str("sourceUrl") ?: str("source_url") ?: current.sourceUrl,
            pipDanmaku = (bool("pipDanmaku") ?: bool("pip_danmaku")) ?: current.pipDanmaku,
            blockKeywords = keywords() ?: current.blockKeywords,
        ).normalized()
    }

    /** 列表用最简 JSON，避免为了三条记录引入额外格式。 */
    private val json = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @kotlinx.serialization.Serializable
    private data class HistoryDto(
        val title: String,
        val episode: Int? = null,
        val year: Int? = null,
        val episodeId: Int? = null,
    )

    @kotlinx.serialization.Serializable
    private data class SourceDto(
        val name: String,
        val url: String,
        val enabled: Boolean = true,
    )

    private fun encodeHistory(list: List<DanmakuHistoryEntry>): String =
        json.encodeToString(list.map { HistoryDto(it.title, it.episode, it.year, it.episodeId) })

    private fun decodeHistory(raw: String?): List<DanmakuHistoryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<HistoryDto>>(raw) }
            .getOrDefault(emptyList())
            .mapNotNull {
                DanmakuHistoryEntry(it.title, it.episode, it.year, it.episodeId).normalized()
            }
    }

    private fun encodeSources(list: List<DanmakuSource>): String =
        json.encodeToString(list.map { SourceDto(it.name, it.url, it.enabled) })

    private fun decodeSources(raw: String?): List<DanmakuSource> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<SourceDto>>(raw) }
            .getOrDefault(emptyList())
            .mapNotNull { DanmakuSource(it.name, it.url, it.enabled).normalized() }
    }

    private fun encodeKeywords(list: List<String>): String = json.encodeToString(list)

    private fun decodeKeywords(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<String>>(raw) }
            .getOrDefault(emptyList())
    }

    private fun Map<String, Any?>.string(key: String): String? = this[key] as? String

    private fun Map<String, Any?>.int(key: String): Int? = when (val value = this[key]) {
        is Int -> value
        is Long -> value.toInt()
        is Float -> value.toInt()
        is Double -> value.toInt()
        is String -> value.toIntOrNull()
        else -> null
    }

    private fun Map<String, Any?>.boolean(key: String): Boolean? = when (val value = this[key]) {
        is Boolean -> value
        is String -> when (value.lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
        else -> null
    }
}
