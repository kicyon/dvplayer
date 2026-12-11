package com.dvplayer.data.discover

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.imageCacheKey
import com.dvplayer.data.imageSampleSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder

/**
 * 豆瓣 / TMDB 的原始接口。全部用 JDK 自带的 HttpURLConnection：
 * 手机端没有引入 OkHttp，新增网络库不值得；这些接口都是一次性 JSON。
 */
object DiscoverApi {

    private const val UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0 Safari/537.36"
    private const val TMDB = "https://api.themoviedb.org/3"
    private const val TMDB_IMG = "https://image.tmdb.org/t/p"
    private const val DOUBAN = "https://movie.douban.com"

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    /** 和桌面同一套归一化：去括号 / 季数 / 标点，再转小写。用来跨源去重、匹配媒体源。 */
    fun normalizeTitle(raw: String): String {
        var s = raw.lowercase()
        s = Regex("\\([^)]*\\)|（[^）]*）|\\[[^]]*\\]|【[^】]*】").replace(s, "")
        s = Regex("第\\s*\\d+\\s*[季部]").replace(s, "")
        s = Regex("[\\s\\p{P}\\p{Z}]").replace(s, "")
        return s
    }

    fun matchKey(title: String, kind: DiscoverKind): String =
        "${normalizeTitle(title)}#${if (kind == DiscoverKind.Tv) "tv" else "movie"}"

    fun parseProxy(raw: String): Proxy? {
        var s = raw.trim()
        if (s.isEmpty()) return null
        val type: Proxy.Type
        if (s.startsWith("socks5://", ignoreCase = true)) {
            s = s.removePrefix("socks5://")
            type = Proxy.Type.SOCKS
        } else {
            s = s.removePrefix("http://").removePrefix("https://")
            type = Proxy.Type.HTTP
        }
        val host = s.substringBefore(':')
        val port = s.substringAfter(':', "").toIntOrNull() ?: 7897
        if (host.isEmpty()) return null
        return Proxy(type, InetSocketAddress(host, port))
    }

    private fun connect(
        url: String,
        method: String = "GET",
        body: String? = null,
        browser: Boolean = false,
        referer: String? = null,
        proxy: Proxy? = null,
        timeoutMs: Int = 15_000,
    ): HttpURLConnection {
        val conn = URL(url).openConnection(proxy ?: Proxy.NO_PROXY) as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.useCaches = false
        if (browser) conn.setRequestProperty("User-Agent", UA)
        referer?.let { conn.setRequestProperty("Referer", it) }
        if (body != null) {
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.doOutput = true
        }
        return conn
    }

    /** 二进制要单独读：先 toString 再拿 bytes 会把图片字节改坏。 */
    private fun requestBytes(
        url: String,
        browser: Boolean = false,
        referer: String? = null,
        proxy: Proxy? = null,
        timeoutMs: Int = 15_000,
    ): ByteArray? {
        val conn = connect(url, browser = browser, referer = referer, proxy = proxy, timeoutMs = timeoutMs)
        return try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { stream ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > 8 * 1024 * 1024) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun request(
        url: String,
        method: String = "GET",
        body: String? = null,
        browser: Boolean = false,
        referer: String? = null,
        proxy: Proxy? = null,
        timeoutMs: Int = 15_000,
    ): String {
        val conn = connect(url, method, body, browser, referer, proxy, timeoutMs)
        try {
            body?.let { text ->
                conn.outputStream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { it.readBytes() }?.toString(Charsets.UTF_8).orEmpty()
            if (code !in 200..299) throw IOException("HTTP $code ${text.take(160)}")
            return text
        } finally {
            conn.disconnect()
        }
    }

    private inline fun <reified T> getJson(
        url: String,
        browser: Boolean = false,
        referer: String? = null,
        proxy: Proxy? = null,
        timeoutMs: Int = 15_000,
    ): T = json.decodeFromString(request(url, browser = browser, referer = referer, proxy = proxy, timeoutMs = timeoutMs))

    // ------------------------------------------------------------ 榜单

    /** 并发抓五个栏目。每路自己吞异常，绝不让 async 把异常抛回主线程。 */
    suspend fun loadFeed(prefs: DiscoverPrefs): FeedResult = withContext(Dispatchers.IO) {
        val key = prefs.tmdbApiKey.trim()
        val proxy = parseProxy(prefs.tmdbProxy)
        val empty: Pair<List<DiscoverItem>?, String?> = emptyList<DiscoverItem>() to null

        suspend fun <T> safe(name: String, block: suspend () -> T): Pair<T?, String?> =
            try {
                block() to null
            } catch (err: Exception) {
                null to "$name：${err.message ?: err.javaClass.simpleName}"
            }

        val jobs = listOf(
            // TMDB 每路单独 try：TMDB 不通时豆瓣照样出，且错误只写文案不抛异常。
            async<Pair<List<DiscoverItem>?, String?>> {
                if (key.isEmpty()) empty else safe("TMDB 热门") { tmdbTrending(key, proxy) }
            },
            async<Pair<List<DiscoverItem>?, String?>> {
                if (key.isEmpty()) empty else safe("TMDB 即将上映") { tmdbUpcoming(key, proxy) }
            },
            async<Pair<List<DiscoverItem>?, String?>> {
                if (key.isEmpty()) empty else safe("TMDB 动漫") { tmdbByGenre("movie", key, proxy) }
            },
            async<Pair<List<DiscoverItem>?, String?>> {
                if (key.isEmpty()) empty else safe("TMDB 番剧") { tmdbByGenre("tv", key, proxy) }
            },
            async<Pair<List<DiscoverItem>?, String?>> { safe("豆瓣电影") { douban("movie", "热门") } },
            async<Pair<List<DiscoverItem>?, String?>> { safe("豆瓣剧集") { douban("tv", "热门") } },
            async<Pair<List<DiscoverItem>?, String?>> { safe("豆瓣动漫") { douban("movie", "动画") } },
            async<Pair<List<DiscoverItem>?, String?>> { safe("豆瓣番剧") { douban("tv", "动画") } },
        )
        val results = jobs.map { it.await() }
        val trend = results[0].first.orEmpty()
        val up = results[1].first.orEmpty()
        val anime = results[2].first.orEmpty()
        val bgm = results[3].first.orEmpty()
        val dbMovie = results[4].first.orEmpty()
        val dbTv = results[5].first.orEmpty()
        val dbAnime = results[6].first.orEmpty()
        val dbBangumi = results[7].first.orEmpty()

        val sections = mapOf(
            DiscoverSection.HotMovie to merge(
                trend.filter { it.kind == DiscoverKind.Movie } + dbMovie,
                DiscoverKind.Movie,
            ),
            DiscoverSection.HotTv to merge(
                trend.filter { it.kind == DiscoverKind.Tv } + dbTv,
                DiscoverKind.Tv,
            ),
            DiscoverSection.Anime to merge(anime + dbAnime, DiscoverKind.Movie),
            DiscoverSection.Bangumi to merge(bgm + dbBangumi, DiscoverKind.Tv),
            DiscoverSection.Upcoming to up,
        )
        // 四路 TMDB 失败通常是同一件事（连不上），别在页头铺四行 IP / 端口。
        val tmdbErrors = listOfNotNull(results[0].second, results[1].second, results[2].second, results[3].second)
        val compact = if (tmdbErrors.size == 4) {
            listOf("TMDB：连不上（4 路），检查网络 / 代理 / Key")
        } else {
            tmdbErrors
        }
        val errors = compact + (4 until results.size).mapNotNull { results[it].second }
        FeedResult(sections, errors.joinToString("；").ifBlank { null })
    }

    /** TMDB 在前，按归一化标题 + 类型跨源去重。 */
    private fun merge(items: List<DiscoverItem>, kind: DiscoverKind): List<DiscoverItem> {
        val seen = HashSet<String>()
        return items.filter { item ->
            val k = matchKey(item.title, if (item.kind == kind) item.kind else kind)
            seen.add(k)
        }
    }

    private fun tmdbTrending(key: String, proxy: Proxy?): List<DiscoverItem> {
        val dto = getJson<TmdbListDto>(
            "$TMDB/trending/all/day?api_key=$key&language=zh-CN",
            proxy = proxy,
            timeoutMs = 10_000,
        )
        return dto.results.mapNotNull { entry ->
            val kind = when (entry.media_type) {
                "movie" -> DiscoverKind.Movie
                "tv" -> DiscoverKind.Tv
                else -> return@mapNotNull null
            }
            tmdbItem(entry, kind)
        }
    }

    private fun tmdbUpcoming(key: String, proxy: Proxy?): List<DiscoverItem> {
        val dto = getJson<TmdbListDto>(
            "$TMDB/movie/upcoming?api_key=$key&language=zh-CN",
            proxy = proxy,
            timeoutMs = 10_000,
        )
        return dto.results.mapNotNull { tmdbItem(it, DiscoverKind.Movie) }
    }

    private fun tmdbByGenre(type: String, key: String, proxy: Proxy?): List<DiscoverItem> {
        val dto = getJson<TmdbListDto>(
            "$TMDB/discover/$type?api_key=$key&language=zh-CN&with_genres=16&sort_by=popularity.desc",
            proxy = proxy,
            timeoutMs = 10_000,
        )
        return dto.results.mapNotNull { tmdbItem(it, if (type == "tv") DiscoverKind.Tv else DiscoverKind.Movie) }
    }

    private fun tmdbItem(e: TmdbEntryDto, kind: DiscoverKind): DiscoverItem? {
        if (e.id <= 0) return null
        val title = (e.title ?: e.name ?: e.original_title ?: e.original_name ?: "").trim()
        if (title.isEmpty()) return null
        return DiscoverItem(
            id = "tmdb:${if (kind == DiscoverKind.Tv) "tv" else "movie"}:${e.id}",
            title = title,
            originalTitle = e.original_title ?: e.original_name,
            kind = kind,
            source = "TMDB",
            year = (e.release_date ?: e.first_air_date ?: "").take(4).ifBlank { null },
            rating = e.vote_average?.takeIf { it > 0 }?.let { "%.1f".format(it) },
            voteCount = e.vote_count,
            poster = e.poster_path?.let { "$TMDB_IMG/w500$it" },
            backdrop = e.backdrop_path?.let { "$TMDB_IMG/w1280$it" },
            overview = e.overview,
            tmdbId = e.id.toString(),
            link = "https://www.themoviedb.org/${if (kind == DiscoverKind.Tv) "tv" else "movie"}/${e.id}",
        )
    }

    private fun douban(type: String, tag: String): List<DiscoverItem> {
        val url = "$DOUBAN/j/search_subjects?type=$type&tag=${URLEncoder.encode(tag, "UTF-8")}&page_limit=30&page_start=0"
        val dto = getJson<DoubanListDto>(url, browser = true, referer = "$DOUBAN/")
        return dto.subjects.mapNotNull { s ->
            val id = s.id?.trim().orEmpty()
            val title = s.title?.trim().orEmpty()
            if (id.isEmpty() || title.isEmpty()) return@mapNotNull null
            val kind = if (type == "tv" || s.episodes_info?.isNotBlank() == true) DiscoverKind.Tv else DiscoverKind.Movie
            DiscoverItem(
                id = "douban:${if (kind == DiscoverKind.Tv) "tv" else "movie"}:$id",
                title = title,
                kind = kind,
                source = "豆瓣",
                rating = s.rate?.takeIf { it.matches(Regex("\\d+(\\.\\d+)?")) },
                poster = s.cover?.let { upgradeDoubanImage(it) },
                doubanId = id,
                link = s.url,
            )
        }
    }

    /** 豆瓣列表给的是 s_ratio_poster（小图），换 l 才是能看清的海报。 */
    fun upgradeDoubanImage(url: String): String = url
        .replace("s_ratio_poster", "l")
        .replace("m_ratio_poster", "l")

    // ------------------------------------------------------------ 详情

    /** 失败时返回列表已有的字段 + 错误文案，资料页照常能显示订阅按钮。 */
    suspend fun detail(item: DiscoverItem, prefs: DiscoverPrefs): Pair<DiscoverItem, String?> =
        withContext(Dispatchers.IO) {
            try {
                if (item.source == "豆瓣") {
                    val id = item.doubanId.orEmpty()
                    val kind = if (item.kind == DiscoverKind.Tv) "tv" else "movie"
                    val dto = getJson<DoubanDetailDto>(
                        "https://m.douban.com/rexxar/api/v2/$kind/$id?ck=&for_mobile=1",
                        browser = true,
                        referer = "https://m.douban.com/",
                        timeoutMs = 12_000,
                    )
                    item.copy(
                        title = dto.title?.takeIf { it.isNotBlank() } ?: item.title,
                        originalTitle = dto.original_title?.ifBlank { null } ?: item.originalTitle,
                        year = dto.year?.ifBlank { null } ?: item.year,
                        rating = dto.rating?.value?.takeIf { it > 0 }?.let { "%.1f".format(it) }
                            ?: item.rating,
                        voteCount = dto.rating?.count?.toLong() ?: item.voteCount,
                        overview = dto.intro?.ifBlank { null } ?: item.overview,
                        poster = (dto.pic?.large ?: dto.coverUrl)?.let { upgradeDoubanImage(it) }
                            ?: item.poster,
                        genres = dto.genres.filter { it.isNotBlank() },
                        countries = dto.countries.filter { it.isNotBlank() },
                        runtime = dto.durations.firstOrNull { it.isNotBlank() },
                        episodes = dto.episodes_count?.takeIf { it > 0 }?.let { "共 $it 集" },
                        director = dto.directors.mapNotNull { it.name?.ifBlank { null } },
                        actors = dto.actors.mapNotNull { it.name?.ifBlank { null } },
                        link = dto.linkUrl?.ifBlank { null } ?: item.link,
                    ) to null
                } else {
                    val key = prefs.tmdbApiKey.trim()
                    if (key.isEmpty()) return@withContext item to "没填 TMDB API Key，资料没取全"
                    val kind = if (item.kind == DiscoverKind.Tv) "tv" else "movie"
                    val dto = getJson<TmdbDetailDto>(
                        "$TMDB/$kind/${item.tmdbId}?api_key=$key&language=zh-CN&append_to_response=credits,external_ids",
                        proxy = parseProxy(prefs.tmdbProxy),
                        timeoutMs = 12_000,
                    )
                    val runtime = if (item.kind == DiscoverKind.Movie) {
                        dto.runtime?.let { "$it 分钟" }
                    } else {
                        dto.episode_run_time.firstOrNull()?.let { "$it 分钟" }
                    }
                    item.copy(
                        title = (dto.title ?: dto.name ?: "").ifBlank { item.title },
                        originalTitle = dto.original_title ?: dto.original_name ?: item.originalTitle,
                        year = (dto.release_date ?: dto.first_air_date ?: "").take(4).ifBlank { item.year },
                        rating = dto.vote_average?.takeIf { it > 0 }?.let { "%.1f".format(it) }
                            ?: item.rating,
                        voteCount = dto.vote_count ?: item.voteCount,
                        overview = dto.overview?.ifBlank { null } ?: item.overview,
                        poster = dto.poster_path?.let { "$TMDB_IMG/w500$it" } ?: item.poster,
                        backdrop = dto.backdrop_path?.let { "$TMDB_IMG/w1280$it" } ?: item.backdrop,
                        genres = dto.genres.mapNotNull { it.name?.ifBlank { null } },
                        countries = dto.production_countries.mapNotNull { it.name?.ifBlank { null } }.take(2),
                        runtime = runtime,
                        episodes = dto.number_of_episodes?.let { "共 $it 集" },
                        director = dto.credits?.crew?.filter { it.job == "Director" }
                            ?.mapNotNull { it.name?.ifBlank { null } }.orEmpty(),
                        actors = dto.credits?.cast?.mapNotNull { it.name?.ifBlank { null } }?.take(10)
                            .orEmpty(),
                        imdbId = dto.external_ids?.imdbId?.ifBlank { null },
                        link = dto.homepage?.ifBlank { null } ?: item.link,
                    ) to null
                }
            } catch (err: Exception) {
                item to (err.message ?: err.javaClass.simpleName)
            }
        }

    // ------------------------------------------------------------ 订阅

    suspend fun subscribe(item: DiscoverItem, prefs: DiscoverPrefs): String? =
        withContext(Dispatchers.IO) {
            if (!prefs.pilotConfigured) return@withContext "还没填 MoviePilot 地址和 Token（设置 → 发现）"
            val url = "${prefs.moviePilotUrl}/api/v1/subscribe/?apikey=${prefs.moviePilotToken}"
            val body = buildString {
                append("{")
                append("\"name\":\"${escape(item.title)}\"")
                item.year?.takeIf { it.isNotBlank() }?.let { append(",\"year\":\"$it\"") }
                append(",\"type\":\"${if (item.kind == DiscoverKind.Tv) "电视剧" else "电影"}\"")
                append(",\"season\":0")
                item.tmdbId?.let { append(",\"tmdbid\":$it") }
                item.doubanId?.let { append(",\"doubanid\":\"${escape(it)}\"") }
                append("}")
            }
            try {
                // MoviePilot 只认 apikey 查询参数；带 Bearer 会被当登录 token 校验成 403。
                val text = request(url, method = "POST", body = body, timeoutMs = 25_000)
                val result = json.decodeFromString<MoviePilotResultDto>(text)
                if (result.success == false) {
                    result.message ?: result.detail ?: "MoviePilot 没识别到这部片"
                } else {
                    null
                }
            } catch (err: Exception) {
                err.message ?: "订阅失败"
            }
        }

    suspend fun checkPilot(prefs: DiscoverPrefs): String? = withContext(Dispatchers.IO) {
        if (!prefs.pilotConfigured) return@withContext "请先填 MoviePilot 地址和 Token"
        try {
            // 只读探活，404 也算能连上（说明接口在）。
            request(
                "${prefs.moviePilotUrl}/api/v1/subscribe/?apikey=${prefs.moviePilotToken}",
                timeoutMs = 20_000,
            )
            null
        } catch (err: Exception) {
            val msg = err.message.orEmpty()
            if (msg.contains("404")) null else (msg.ifBlank { "连不上 MoviePilot" })
        }
    }

    private fun escape(raw: String): String = raw.replace("\\", "\\\\").replace("\"", "\\\"")

    // ------------------------------------------------------------ 图片

    /**
     * 图片缓存直接存**解码后的位图**（按字节计 32 MB），尺寸和
     * `DvRepository` 的图片缓存一致。
     *
     * 原来只存压缩字节且只有 6 MB：豆瓣 `l` 海报平均 400 KB 上下，一屏就很
     * 容易挤掉，`LazyVerticalGrid` 把滚出屏幕的卡片释放、滚回来重新组合时
     * 只能重新下载。现在按显示宽度解码并缩到目标宽度，一张卡约 1 MB，
     * 32 MB 能盛下一整个栏目（30 条），上下滚动不再重新走网络。
     */
    private val imageCache = object : android.util.LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private fun imageUrl(item: DiscoverItem, width: Int): String? =
        item.backdrop.takeIf { width > 600 } ?: item.poster

    /** 同步查缓存：滚回来的卡片可以先画出已有位图，不闪一帧占位。 */
    fun cachedImage(item: DiscoverItem, width: Int): Bitmap? =
        imageUrl(item, width)?.let { imageCache.get(imageCacheKey(it, width)) }

    /** 图片也走这里的缓存：豆瓣要 Referer、TMDB 要走专用代理，RemoteImage 那套不够用。 */
    suspend fun image(item: DiscoverItem, width: Int, prefs: DiscoverPrefs): Bitmap? =
        withContext(Dispatchers.IO) {
            val url = imageUrl(item, width) ?: return@withContext null
            val key = imageCacheKey(url, width)
            imageCache.get(key)?.let { return@withContext it }
            val bytes = requestBytes(
                url,
                browser = true,
                referer = if (item.source == "豆瓣") "$DOUBAN/" else null,
                proxy = if (item.source == "TMDB") parseProxy(prefs.tmdbProxy) else null,
                timeoutMs = 25_000,
            ) ?: return@withContext null
            decodeScaled(bytes, width)?.also { imageCache.put(key, it) }
        }

    /**
     * 按 2 的幂采样解码，再缩到目标宽度：卡片只有 ~400 px 宽，没必要留着一张
     * 1080×1600 的原图；缩过的位图更小，缓存能多放几张。
     */
    private fun decodeScaled(bytes: ByteArray, targetWidth: Int): Bitmap? {
        if (targetWidth <= 0) {
            return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = imageSampleSize(bounds.outWidth, targetWidth)
        }
        val sampled = runCatching {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }.getOrNull() ?: return null
        if (sampled.width <= targetWidth) return sampled
        val height = (sampled.height.toLong() * targetWidth / sampled.width)
            .toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(sampled, targetWidth, height, true)
        if (scaled !== sampled) sampled.recycle()
        return scaled
    }
}

data class FeedResult(
    val sections: Map<DiscoverSection, List<DiscoverItem>>,
    val error: String?,
)
