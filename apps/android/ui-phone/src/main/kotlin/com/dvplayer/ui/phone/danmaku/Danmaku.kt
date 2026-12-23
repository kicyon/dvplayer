package com.dvplayer.ui.phone.danmaku

import com.dvplayer.core.DanmakuSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 一条弹幕（弹弹play v2 的 `{"p":"时间,模式,颜色,用户","m":"文本"}`）。
 * 字段含义与桌面端 `DanmakuComment` 一致：
 * - [mode]：1–3 滚动，4 底部，5 顶部。
 * - [size]：字号（v2 JSON 没有，只有老 XML 才有；0 表示按基准 48 处理）。
 * - [color]：0xRRGGBB。
 */
data class DanmakuComment(
    val time: Double,
    val mode: Int,
    val size: Int,
    val color: Int,
    val text: String,
)

/** 取弹幕失败时抛出的可读异常（信息直接展示给用户）。 */
class DanmakuException(message: String) : Exception(message)

/** 一次取弹幕的结果：匹配到的 episodeId + 解析好的弹幕（改设置复用它，不重新联网）。 */
data class DanmakuResult(
    val episodeId: Int,
    val comments: List<DanmakuComment>,
    /** 实际匹配到的作品标题（状态条透明展示，错配可被用户一眼看见）。 */
    val animeTitle: String? = null,
    /** 实际匹配到的分集标题（弹弹play 的 episodeTitle，综艺常为日期/期号）。 */
    val episodeTitle: String? = null,
)

/** 自动匹配命中的那一集：episodeId + 它所属的作品 / 分集标题。 */
data class DanmakuEpisodeMatch(
    val episodeId: Int,
    val animeTitle: String?,
    val episodeTitle: String?,
)

/**
 * 弹幕状态条文案：把实际匹配到的作品 / 分集标题透明展示出来，错配（同名作品、
 * 综艺错期）用户能一眼看见并自纠；标题缺失时退回只报条数。
 */
object DanmakuMatchStatus {
    fun text(
        sourceName: String?,
        animeTitle: String?,
        episodeTitle: String?,
        count: Int,
    ): String {
        val source = sourceName?.takeIf { it.isNotBlank() } ?: "弹弹play"
        val titles = listOfNotNull(
            animeTitle?.takeIf { it.isNotBlank() },
            episodeTitle?.takeIf { it.isNotBlank() },
        ).joinToString(" ")
        val countText = "弹幕 $count"
        return if (titles.isEmpty()) countText
        else "$source：$titles · $countText"
    }
}

/** 手动搜索的一条候选：片名 + 年份 + 这一集的标题。 */
data class DanmakuSearchResult(
    val animeTitle: String,
    val year: Int?,
    val episodeTitle: String,
    val episodeId: Int,
)

/**
 * 弹幕体解析：v2 现在是 JSON（`{"comments":[{"p":"...","m":"..."}]}`），
 * 老接口 / 缓存是 XML（`<d p="时间,模式,字号,颜色,…">文本</d>`）。两种都认。
 */
object DanmakuParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val xmlDialog = Regex(
        """<d\s+p="([^"]*)"[^>]*>(.*?)</d>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )

    fun parse(body: String): List<DanmakuComment> {
        val text = body.trim()
        if (text.isEmpty()) return emptyList()

        // 先按 JSON 试。
        if (text.startsWith("{")) {
            val comments = runCatching { parseJson(text) }.getOrDefault(emptyList())
            if (comments.isNotEmpty()) return comments
        }
        // 退回 XML。
        return parseXml(text)
    }

    private fun parseJson(body: String): List<DanmakuComment> {
        val root = json.parseToJsonElement(body).jsonObject
        val list = root["comments"]?.jsonArray ?: return emptyList()
        return list.mapNotNull { element ->
            val item = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
            val raw = item["p"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val text = item["m"]?.jsonPrimitive?.contentOrNull
                ?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            commentFromP(raw, text)
        }
    }

    private fun parseXml(body: String): List<DanmakuComment> {
        return xmlDialog.findAll(body).mapNotNull { match ->
            val raw = match.groupValues[1]
            val text = unescapeXml(match.groupValues[2]).trim()
            if (text.isEmpty()) null else commentFromP(raw, text)
        }.toList()
    }

    /**
     * `p` 字段：JSON 是 4 段（时间,模式,颜色,用户），XML 是 8 段（时间,模式,字号,颜色,…）。
     * 少于 4 段直接丢弃。
     */
    private fun commentFromP(raw: String, text: String): DanmakuComment? {
        val fields = raw.split(',')
        if (fields.size < 4) return null
        val time = fields[0].trim().toDoubleOrNull() ?: return null
        val mode = fields[1].trim().toIntOrNull() ?: return null
        var size = 0
        val color: Int
        if (fields.size >= 8) {
            size = fields[2].trim().toIntOrNull() ?: 0
            color = fields[3].trim().toIntOrNull() ?: return null
        } else {
            color = fields[2].trim().toIntOrNull() ?: return null
        }
        return DanmakuComment(time = time, mode = mode, size = size, color = color, text = text)
    }

    /** 数字实体：`&#38656;`（十进制）/ `&#x9700;`（十六进制）。 */
    private val numericEntity = Regex("&#(x?)([0-9a-fA-F]+);")

    /**
     * XML 实体解码。数字实体要排在 `&amp;` 之前处理：先换 `&amp;` 的话
     * `&amp;#38656;` 会变成 `&#38656;` 再被解一次，造成二次解码。
     * 非法 / 越界码点（含代理区）原样保留，不吞用户文本。
     */
    private fun unescapeXml(text: String): String = text
        .replace(numericEntity) { match ->
            val (hexMark, digits) = match.destructured
            val code = digits.toLongOrNull(if (hexMark.isEmpty()) 10 else 16)
            when {
                // 空 / 越界 / 代理区码点（XML 本就不允许）原样保留，不吞用户文本。
                code == null || code <= 0 || code > 0x10FFFF || code in 0xD800..0xDFFF ->
                    match.value
                else -> String(Character.toChars(code.toInt()))
            }
        }
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")
}

/**
 * 按「剧名 + 集号」从搜索结果里挑 episodeId。
 * 移植自桌面端 `DanmakuService.episodeId` / `movieEpisodeId`，综艺场景另行增强：
 * - 标题命中：「第 N 话 / 集 / 期」（[matchesEpisode]）；
 * - 综艺日期型期号：播放源集标题带日期（「20261220期」等）时按日期对齐候选集；
 * - 上 / 下 / 加更 / 超前营业 / 预告标记：同一集号命中多条时按播放源集标题的
 *   标记二次筛选，避免播下集拿上集弹幕、正片拿加更 / 预告弹幕；
 * - 索引兜底护栏：标题都不命中时，只有弹弹play 该作分集数与播放源集数一致才
 *   按 `episodes[N-1]` 兜底（综艺在弹弹play 常含加更 / 预告 / 上中下分条，
 *   与媒体库集数不一致，按索引兜底会静默错集）；
 * - 电影只认 `type == "movie"` 且片名归一化后完全相等的条目。
 *
 * [preferYear] 非空时（「匹配时带年份」打开且条目有年份），带 `year` 的候选里
 * 同年（±1）的排在前面；没有一条带年份就维持原顺序，不会因为年份更匹配不上。
 *
 * [episodeTitle] 是播放源当前集的标题（媒体库原文）；[sourceEpisodeCount] 是
 * 播放源的集数。两者都缺省时只按集号标题匹配，匹配不到返回 null——不再做
 * 「退回第一条」的静默兜底，由调用方引导用户手动搜索。
 */
object DanmakuMatch {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 片名比对：去掉空白和标点，全半角 / 空格差异不影响。 */
    fun normalized(title: String): String =
        title.lowercase().filter { it.isLetterOrDigit() }

    /**
     * 标题里是不是这一集：「第1」不能命中「第10」，数字后面还有数字就不算。
     * 不限后缀字：「第N话」「第N集」「第N期」（含综艺的日期型编号写法）都认。
     */
    fun matchesEpisode(title: String, episode: Int): Boolean {
        val number = episode.toString()
        for (prefix in listOf("第", "第 ")) {
            val needle = prefix + number
            var from = 0
            while (true) {
                val at = title.indexOf(needle, from)
                if (at < 0) break
                val afterIndex = at + needle.length
                val after = title.getOrNull(afterIndex)
                if (after == null || !after.isDigit()) return true
                from = afterIndex
            }
        }
        return false
    }

    /**
     * 标题里的日期型期号，归一成 `YYYYMMDD`：连续 8 位（「20261220期」）或
     * 带分隔符（「2026-12-20」「2026.12.20」「2026年12月20日」）。年月日
     * 越界（13 月、32 日）和位数的长数字串不算，避免把期号 / id 当日期。
     */
    internal fun extractDateToken(title: String): String? {
        compactDate.find(title)?.let { return it.groupValues[1] }
        separatedDate.find(title)?.let { match ->
            val (year, month, day) = match.destructured
            val m = month.toIntOrNull() ?: return@let null
            val d = day.toIntOrNull() ?: return@let null
            if (m !in 1..12 || d !in 1..31) return@let null
            return String.format(Locale.US, "%04d%02d%02d", year.toInt(), m, d)
        }
        return null
    }

    /** 连续 8 位日期：月 01–12、日 01–31 直接写进模式，前后不能还有数字。 */
    private val compactDate = Regex(
        """(?<!\d)((?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01]))(?!\d)""",
    )

    /** 带分隔符的日期：分隔符可以是 - . / 年 月，日可带「日」尾。 */
    private val separatedDate = Regex(
        """(?<!\d)((?:19|20)\d{2})[-./年](\d{1,2})[-./月](\d{1,2})日?(?!\d)""",
    )

    /**
     * 综艺集标题里的分集标记：「(上)」「期上 / 期下」这类上下集、加更版、
     * 超前营业、预告。没有标记返回 null。
     */
    internal fun extractPartMarker(title: String): String? {
        parenthesizedPart.find(title)?.let { return it.groupValues[1] }
        if (title.contains("预告")) return "预告"
        if (title.contains("加更")) return "加更"
        if (title.contains("超前营业")) return "超前营业"
        partAfterQi.find(title)?.let { return it.groupValues[1] }
        val last = title.lastOrNull()
        if (last == '上' || last == '下') return last.toString()
        return null
    }

    private val parenthesizedPart = Regex("""[（(]\s*([上下])\s*[)）]""")
    private val partAfterQi = Regex("""期([上下])""")

    /**
     * 同一集号 / 同一日期下的候选按标记二次筛选：
     * - 预告候选不参与非预告的请求（预告永远不是正在播的这一集）；
     * - 播放源标题带标记：优先同标记候选；候选全都没有标记（该作没分上下）
     *   才取第一条；全都有标记但没有同标记 → null，不静默换上 / 下集；
     * - 播放源标题不带标记：优先无标记的正片候选，避免误拿加更 / 预告 /
     *   分集版本。
     */
    internal fun pickByPartMarker(
        candidates: List<EpisodeCandidate>,
        hintPart: String?,
    ): EpisodeCandidate? {
        val pool = if (hintPart == "预告") {
            candidates
        } else {
            candidates.filter { extractPartMarker(it.title) != "预告" }
        }
        if (pool.isEmpty()) return null
        if (hintPart == null) {
            val plain = pool.filter { extractPartMarker(it.title) == null }
            return (plain.ifEmpty { pool }).first()
        }
        val same = pool.filter { extractPartMarker(it.title) == hintPart }
        if (same.isNotEmpty()) return same.first()
        if (pool.all { extractPartMarker(it.title) == null }) return pool.first()
        return null
    }

    /** 搜索响应里的一条分集：标题 + 原始 JSON（取 episodeId 用）。 */
    internal data class EpisodeCandidate(
        val title: String,
        val element: kotlinx.serialization.json.JsonObject,
    ) {
        val episodeId: Int?
            get() = element["episodeId"]?.jsonPrimitive?.intOrNull
    }

    /**
     * 自动匹配入口：返回命中的 episodeId 与该集的作品 / 分集标题（透明展示用）。
     * 匹配不到（含护栏拦下的静默错配）返回 null。
     */
    fun matchEpisode(
        body: String,
        episode: Int,
        preferYear: Int? = null,
        episodeTitle: String? = null,
        sourceEpisodeCount: Int? = null,
    ): DanmakuEpisodeMatch? {
        val hintDate = episodeTitle?.let { extractDateToken(it) }
        val hintPart = episodeTitle?.let { extractPartMarker(it) }
        for (anime in orderedAnimes(body, preferYear)) {
            val episodes = anime["episodes"]?.jsonArray ?: continue
            if (episodes.isEmpty()) continue
            val candidates = episodes.mapNotNull { element ->
                val item = runCatching { element.jsonObject }.getOrNull()
                    ?: return@mapNotNull null
                EpisodeCandidate(
                    title = item["episodeTitle"]?.jsonPrimitive?.contentOrNull ?: "",
                    element = item,
                )
            }
            val animeTitle = anime["animeTitle"]?.jsonPrimitive?.contentOrNull
            fun hit(candidate: EpisodeCandidate): DanmakuEpisodeMatch? =
                candidate.episodeId?.let {
                    DanmakuEpisodeMatch(
                        episodeId = it,
                        animeTitle = animeTitle,
                        episodeTitle = candidate.title.ifBlank { null },
                    )
                }

            // 1) 日期型期号（综艺）：播放源集标题带日期时按日期对齐候选集。
            if (hintDate != null) {
                val dateHits = candidates.filter { extractDateToken(it.title) == hintDate }
                if (dateHits.isNotEmpty()) {
                    pickByPartMarker(dateHits, hintPart)?.let { return hit(it) }
                    // 同日期但标记对不上（播下集只有上集）：不静默换集，
                    // 继续走集号 / 护栏兜底。
                }
            }

            // 2) 集号标题命中（第N话 / 集 / 期），多条时按标记二次筛选。
            val numberHits = candidates.filter { matchesEpisode(it.title, episode) }
            if (numberHits.isNotEmpty()) {
                pickByPartMarker(numberHits, hintPart)?.let { return hit(it) }
            }

            // 3) 只有加更 / 超前营业 / 预告这类强标记、且全库唯一命中时才按
            //    标记对齐（播放源集标题就是「加更版」这类没有集号的写法）；
            //    多条命中说明有歧义，不猜。上 / 下必须和集号 / 日期一起出现
            //    才参与匹配，避免把歌词里的「上」「下」当分集标记。
            if (hintPart == "加更" || hintPart == "超前营业" || hintPart == "预告") {
                val keywordHits = candidates.filter { extractPartMarker(it.title) == hintPart }
                if (keywordHits.size == 1) return hit(keywordHits.first())
            }

            // 4) 索引兜底护栏：仅当弹弹play 该作分集数与播放源集数一致时启用。
            //    不一致（综艺常含加更 / 预告 / 上中下分条）时按索引就是静默错集，
            //    不再退回第一条，返回 null 引导手动搜索。
            if (sourceEpisodeCount != null &&
                candidates.size == sourceEpisodeCount &&
                episode in 1..candidates.size
            ) {
                candidates.getOrNull(episode - 1)?.let { return hit(it) }
            }
        }
        return null
    }

    fun movieEpisodeIdFromSearch(body: String, title: String, preferYear: Int? = null): Int? {
        val wanted = normalized(title)
        for (anime in orderedAnimes(body, preferYear)) {
            if (anime["type"]?.jsonPrimitive?.contentOrNull != "movie") continue
            val name = normalized(anime["animeTitle"]?.jsonPrimitive?.contentOrNull ?: "")
            if (name != wanted) continue
            val first = anime["episodes"]?.jsonArray?.firstOrNull() ?: continue
            runCatching { first.jsonObject }.getOrNull()
                ?.get("episodeId")?.jsonPrimitive?.intOrNull?.let { return it }
        }
        return null
    }

    /** 手动搜索：把结果拍平成「一部片 × 一集」的候选列表。 */
    fun searchResults(body: String, preferYear: Int? = null): List<DanmakuSearchResult> {
        val out = ArrayList<DanmakuSearchResult>()
        for (anime in orderedAnimes(body, preferYear)) {
            val title = anime["animeTitle"]?.jsonPrimitive?.contentOrNull ?: continue
            val year = yearOf(anime)
            val episodes = anime["episodes"]?.jsonArray ?: continue
            for (element in episodes) {
                val item = runCatching { element.jsonObject }.getOrNull() ?: continue
                val id = item["episodeId"]?.jsonPrimitive?.intOrNull ?: continue
                out += DanmakuSearchResult(
                    animeTitle = title,
                    year = year,
                    episodeTitle = item["episodeTitle"]?.jsonPrimitive?.contentOrNull ?: "",
                    episodeId = id,
                )
                if (out.size >= MAX_SEARCH_RESULTS) return out
            }
        }
        return out
    }

    private const val MAX_SEARCH_RESULTS = 60

    private fun yearOf(anime: kotlinx.serialization.json.JsonObject): Int? {
        val raw = anime["year"]?.jsonPrimitive?.contentOrNull ?: return null
        return raw.trim().take(4).toIntOrNull()?.takeIf { it in 1900..2100 }
    }

    /** 年份偏好只调顺序：有年份信息时才生效，结果仍保留全部候选。 */
    private fun orderedAnimes(
        body: String,
        preferYear: Int?,
    ): List<kotlinx.serialization.json.JsonObject> {
        val animes = animesOf(body)
        if (preferYear == null) return animes
        val (matched, rest) = animes.partition { anime ->
            val year = yearOf(anime) ?: return@partition false
            kotlin.math.abs(year - preferYear) <= 1
        }
        return matched + rest
    }

    private fun animesOf(body: String): List<kotlinx.serialization.json.JsonObject> {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return emptyList()
        val animes = root["animes"]?.jsonArray ?: return emptyList()
        return animes.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
    }
}

/**
 * 弹弹play v2 客户端（AppId + 签名鉴权）。
 *
 * 只做三件事：按「剧名 + 集号」找 episodeId、取这一集的弹幕、手动搜索。
 * 鉴权三件套：`X-AppId` / `X-Timestamp` / `X-Signature`，
 * 签名 = Base64(SHA256(AppId + Timestamp + Path + AppSecret))。
 *
 * 所有请求都有超时和响应大小上限（准则 5）；自定义源只能用用户填的地址，
 * 日志里不打印地址和请求头，避免把 URL 里的 token 写进日志。
 */
class DanmakuService(
    private val base: String = DanmakuSettings.BUILT_IN_URL,
    private val client: OkHttpClient = defaultClient,
) {
    companion object {
        const val DEFAULT_BASE = DanmakuSettings.BUILT_IN_URL

        /** 搜索响应上限；弹幕体上限放宽到 8 MB（1000 条长弹幕也够）。 */
        const val MAX_SEARCH_BYTES = 512L * 1024
        const val MAX_COMMENT_BYTES = 8L * 1024 * 1024

        /** 甩给用户看的错误详情上限；超出的截断加省略号。 */
        private const val MAX_ERROR_DETAIL = 200

        private val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .callTimeout(25, TimeUnit.SECONDS)
                .build()
        }
    }

    suspend fun fetch(
        title: String,
        episode: Int?,
        year: Int?,
        settings: DanmakuSettings,
        appId: String,
        appSecret: String,
        /** 播放源当前集的标题（综艺的日期 / 期号 / 上/下标记）：按集对齐用。 */
        episodeTitle: String? = null,
        /** 播放源的集数：索引兜底仅在与弹弹play 分集数一致时启用。 */
        sourceEpisodeCount: Int? = null,
    ): DanmakuResult = withContext(Dispatchers.IO) {
        val s = settings.normalized()
        val preferYear = if (s.matchYear) year else null
        val matched = if (episode != null) {
            val body = get(
                path = "/api/v2/search/episodes",
                query = mapOf("anime" to title, "episode" to episode.toString()),
                appId = appId,
                appSecret = appSecret,
                limit = MAX_SEARCH_BYTES,
            )
            DanmakuMatch.matchEpisode(body, episode, preferYear, episodeTitle, sourceEpisodeCount)
                ?: throw DanmakuException("弹弹play 没匹配到这一集，可在弹幕面板手动搜索")
        } else {
            val body = get(
                path = "/api/v2/search/episodes",
                query = mapOf("anime" to title, "episode" to "1"),
                appId = appId,
                appSecret = appSecret,
                limit = MAX_SEARCH_BYTES,
            )
            val episodeId = DanmakuMatch.movieEpisodeIdFromSearch(body, title, preferYear)
                ?: throw DanmakuException("弹弹play 库里没有这部片")
            DanmakuEpisodeMatch(episodeId, title, null)
        }

        val commentBody = get(
            path = "/api/v2/comment/${matched.episodeId}",
            query = mapOf(
                "withRelated" to "true",
                "chConvert" to s.convert.chConvert.toString(),
            ),
            appId = appId,
            appSecret = appSecret,
            limit = MAX_COMMENT_BYTES,
        )
        val comments = DanmakuParser.parse(commentBody)
        if (comments.isEmpty()) throw DanmakuException("这一集没有弹幕")
        DanmakuResult(
            episodeId = matched.episodeId,
            comments = comments,
            animeTitle = matched.animeTitle,
            episodeTitle = matched.episodeTitle,
        )
    }

    /** 手动搜索：返回候选集列表（最多 60 条）。 */
    suspend fun search(
        title: String,
        episode: Int?,
        year: Int?,
        settings: DanmakuSettings,
        appId: String,
        appSecret: String,
    ): List<DanmakuSearchResult> = withContext(Dispatchers.IO) {
        val body = get(
            path = "/api/v2/search/episodes",
            query = mapOf(
                "anime" to title,
                "episode" to (episode ?: 1).toString(),
            ),
            appId = appId,
            appSecret = appSecret,
            limit = MAX_SEARCH_BYTES,
        )
        val preferYear = if (settings.matchYear) year else null
        DanmakuMatch.searchResults(body, preferYear)
    }

    /** 取指定 episodeId 的弹幕（手动搜索选中结果后）。 */
    suspend fun comments(
        episodeId: Int,
        settings: DanmakuSettings,
        appId: String,
        appSecret: String,
    ): List<DanmakuComment> = withContext(Dispatchers.IO) {
        val body = get(
            path = "/api/v2/comment/$episodeId",
            query = mapOf(
                "withRelated" to "true",
                "chConvert" to settings.normalized().convert.chConvert.toString(),
            ),
            appId = appId,
            appSecret = appSecret,
            limit = MAX_COMMENT_BYTES,
        )
        DanmakuParser.parse(body).ifEmpty { throw DanmakuException("这一集没有弹幕") }
    }

    /**
     * 检测自定义源是否连通：任意 HTTP 响应都算「连通」（401/400 说明服务在），
     * 超时 / DNS 失败才算不通。只取响应码、不读响应体——大响应也照常算连通，
     * 连接由 OkHttp 在 use 关闭时处置。不落日志。
     */
    suspend fun ping(url: String): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val target = (url.trim().trimEnd('/') + "/api/v2/search/episodes").toHttpUrl()
                .newBuilder()
                .addQueryParameter("anime", "test")
                .addQueryParameter("episode", "1")
                .build()
            val request = Request.Builder().url(target).get().build()
            client.newCall(request).execute().use { response ->
                if (response.code >= 500) throw DanmakuException("HTTP ${response.code}")
                response.code
            }.let { Result.success(it) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun get(
        path: String,
        query: Map<String, String>,
        appId: String,
        appSecret: String,
        limit: Long,
    ): String {
        val url = (base.trimEnd('/') + path).toHttpUrl().newBuilder().apply {
            query.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()

        val request = Request.Builder()
            .url(url)
            .apply {
                headers(path, appId, appSecret).forEach { (k, v) -> header(k, v) }
            }
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val detail = sanitizeErrorDetail(response.header("X-Error-Message"))
                throw DanmakuException(
                    if (detail.isEmpty()) "弹弹play 返回 HTTP ${response.code}"
                    else "弹弹play 返回 HTTP ${response.code}（$detail）",
                )
            }
            return response.body?.byteStream()?.readLimited(limit).orEmpty()
        }
    }

    /**
     * X-Error-Message 是服务器给的任意文本：去控制字符（防终端 / toast 注入）、
     * 收首尾空白、限长，别把乱码或超长串直接甩给用户。
     */
    private fun sanitizeErrorDetail(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val cleaned = raw.filterNot { it.isISOControl() }.trim()
        return if (cleaned.length > MAX_ERROR_DETAIL) {
            cleaned.take(MAX_ERROR_DETAIL) + "…"
        } else {
            cleaned
        }
    }

    private fun headers(path: String, appId: String, appSecret: String): Map<String, String> {
        val out = linkedMapOf(
            "Accept" to "application/json",
            "User-Agent" to "DVPlayer/1.0",
        )
        // 自定义源没有内置凭据：只发通用头，不要把内置凭据签进请求。
        if (appId.isBlank() || appSecret.isBlank()) return out
        val timestamp = (System.currentTimeMillis() / 1000).toString()
        val raw = appId + timestamp + path + appSecret
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        out["X-AppId"] = appId
        out["X-Timestamp"] = timestamp
        out["X-Signature"] = Base64.getEncoder().encodeToString(digest)
        return out
    }

    private fun java.io.InputStream.readLimited(limit: Long): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = read(buffer)
            if (read < 0) break
            if (out.size() + read > limit) throw DanmakuException("弹幕接口返回过大")
            out.write(buffer, 0, read)
        }
        return out.toString("UTF-8")
    }
}

/** 一次弹幕请求的鉴权方式。 */
sealed interface DanmakuAccess {
    /** 照常发请求；appId / appSecret 为空表示不带签名头。 */
    data class Send(val appId: String, val appSecret: String) : DanmakuAccess

    /** 当前生效的是内置源，但构建里没注入内置凭据：跳过并提示。 */
    data object SkipMissingBuiltInCredential : DanmakuAccess
}

/**
 * 按「当前生效的源」决定是否需要内置凭据。
 *
 * 自定义源（如自建 LogVar danmu_api）自带地址 token，不依赖内置 AppId / Secret；
 * 即使构建里有内置凭据也不混用，避免把凭据签给第三方地址。选中的自定义源被
 * 停用 / 删除时 [DanmakuSettings.activeSourceUrl] 会回落到内置源，按回落值判断。
 */
object DanmakuAccessPolicy {
    fun resolve(settings: DanmakuSettings, appId: String, appSecret: String): DanmakuAccess {
        if (settings.activeSourceUrl != DanmakuSettings.BUILT_IN_URL) {
            return DanmakuAccess.Send("", "")
        }
        return if (appId.isBlank() || appSecret.isBlank()) {
            DanmakuAccess.SkipMissingBuiltInCredential
        } else {
            DanmakuAccess.Send(appId, appSecret)
        }
    }
}
