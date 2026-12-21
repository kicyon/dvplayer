package com.dvplayer.data

import android.content.Context
import com.dvplayer.core.CatalogCandidate
import com.dvplayer.core.CatalogChangedResult
import com.dvplayer.core.CatalogCreateResult
import com.dvplayer.core.CatalogHome
import com.dvplayer.core.CatalogLibrary
import com.dvplayer.core.CatalogListPage
import com.dvplayer.core.CatalogNode
import com.dvplayer.core.CatalogPage
import com.dvplayer.core.CatalogPreferences
import com.dvplayer.core.CatalogProfile
import com.dvplayer.core.CatalogRule
import com.dvplayer.core.CatalogScanStatus
import com.dvplayer.core.CatalogSource
import com.dvplayer.core.CatalogRequest
import com.dvplayer.core.CloudCatalogApi
import com.dvplayer.core.SourceConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * 网盘自建媒体库 / 目录浏览的数据层。
 *
 * 所有操作都走共享核心 catalog 入口（[CloudCatalogApi] / `dv_catalog_call`），
 * 请求里带应用数据目录、已连接网盘源（凭据只从安全存储读进内存透传）、
 * TMDB Key / 代理与全局刮削偏好。这里不自己拼 SQLite、不取播放直链。
 *
 * 写操作完成后触发现有 WebDAV 本地变更同步（与设置 / 源编辑同一套
 * `dv_sync` 自动同步机制），不另建同步系统。
 */
class CloudCatalogRepository(
    context: Context,
    private val configs: () -> List<SourceConfig>,
    private val scrapePrefs: ScrapePrefs,
    private val onLocalChange: () -> Unit,
) {
    private val appContext = context.applicationContext
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }
    private val directory: String get() = appContext.filesDir.absolutePath

    /** 仅用于把 op 写进 query 构造；测试可替换成假核心转发。 */
    @Volatile
    var gateway: ((String) -> String)? = null

    private fun request(query: JsonObject): CatalogRequest {
        val discover = DiscoverPrefs(appContext)
        val sources = configs()
            .filter { it.kind == "p115" || it.kind == "quark" }
            .map {
                CatalogSource(
                    id = it.id,
                    kind = it.kind,
                    name = it.name,
                    base = it.base,
                    dataDir = it.dataDir,
                    proxy = it.proxy,
                    credential = it.credential,
                )
            }
        return CatalogRequest(
            dir = directory,
            sources = sources,
            query = query,
            tmdbKey = discover.tmdbApiKey,
            proxy = discover.tmdbProxy,
            prefs = scrapePrefs.prefs,
        )
    }

    /** 真正的核心调用；持有 envelope 外壳解析。 */
    private suspend fun data(query: JsonObject): JsonElement = withContext(Dispatchers.IO) {
        val payload = CloudCatalogApi.encodeRequest(request(query))
        val raw = gateway?.invoke(payload) ?: run {
            // CloudCatalogApi.call 走 DvCore.catalogCall，保持与其它 JNI 调用一致。
            com.dvplayer.core.Native.catalogCall(payload)
        }
        val envelope = json.decodeFromString(Envelope.serializer(), raw)
        if (!envelope.ok) throw com.dvplayer.core.CoreException(envelope.error ?: "媒体库操作失败", envelope.code)
        envelope.data ?: JsonObject(emptyMap())
    }

    private suspend fun mutate(query: JsonObject): JsonElement {
        val value = data(query)
        onLocalChange()
        return value
    }

    private suspend fun <T> typed(
        query: JsonObject,
        serializer: kotlinx.serialization.KSerializer<T>,
    ): T = withContext(Dispatchers.IO) {
        json.decodeFromJsonElement(serializer, data(query))
    }

    // —— 账号资料 / 首页 ——

    suspend fun profile(sourceId: String, refresh: Boolean = false): CatalogProfile =
        typed(
            buildJsonObject {
                put("op", JsonPrimitive("profile"))
                put("source", JsonPrimitive(sourceId))
                if (refresh) put("refresh", JsonPrimitive(true))
            },
            CatalogProfile.serializer(),
        )

    suspend fun home(): CatalogHome =
        typed(buildJsonObject { put("op", JsonPrimitive("home")) }, CatalogHome.serializer())

    // —— 目录浏览 ——

    suspend fun page(
        node: CatalogNode,
        cursor: Long = 0,
        limit: Int = 100,
        sort: String = "name",
        descending: Boolean = false,
        refresh: Boolean = false,
    ): CatalogPage = typed(
        buildJsonObject {
            put("op", JsonPrimitive("page"))
            put("node", CloudCatalogApi.nodeJson(node))
            put("cursor", JsonPrimitive(cursor))
            put("limit", JsonPrimitive(limit.coerceIn(1, 100)))
            put("sort", JsonPrimitive(sort))
            put("descending", JsonPrimitive(descending))
            if (refresh) put("refresh", JsonPrimitive(true))
        },
        CatalogPage.serializer(),
    )

    // —— 媒体库管理 ——

    suspend fun list(
        id: Long,
        kind: String = "all",
        status: String = "all",
        search: String = "",
        group: String? = null,
        offset: Int = 0,
        limit: Int = 60,
    ): CatalogListPage = typed(
        buildJsonObject {
            put("op", JsonPrimitive("list"))
            put("id", JsonPrimitive(id))
            put("kind", JsonPrimitive(kind))
            put("status", JsonPrimitive(status))
            put("search", JsonPrimitive(search))
            if (!group.isNullOrEmpty()) put("group", JsonPrimitive(group))
            put("offset", JsonPrimitive(offset.coerceAtLeast(0)))
            put("limit", JsonPrimitive(limit.coerceIn(1, 200)))
        },
        CatalogListPage.serializer(),
    )

    suspend fun create(
        name: String,
        mode: String,
        roots: List<CatalogNode>,
        online: Boolean,
        rules: List<CatalogRule>,
    ): Long {
        val value = mutate(
            buildJsonObject {
                put("op", JsonPrimitive("create"))
                put("name", JsonPrimitive(name.trim()))
                put("mode", JsonPrimitive(mode))
                put("roots", CloudCatalogApi.nodesJson(roots))
                put("online", JsonPrimitive(online))
                put(
                    "rules",
                    buildJsonArray {
                        rules.forEach { rule ->
                            add(
                                CloudCatalogApi.ruleJson(
                                    rule.node,
                                    rule.excluded,
                                    rule.mode,
                                    rule.online,
                                    rule.private,
                                    rule.recursive,
                                ),
                            )
                        }
                    },
                )
            },
        )
        return json.decodeFromJsonElement(CatalogCreateResult.serializer(), value).id
    }

    suspend fun remove(id: Long) {
        mutate(buildJsonObject { put("op", JsonPrimitive("remove")); put("id", JsonPrimitive(id)) })
    }

    suspend fun bind(id: Long, node: CatalogNode) {
        mutate(
            buildJsonObject {
                put("op", JsonPrimitive("bind"))
                put("id", JsonPrimitive(id))
                put("node", CloudCatalogApi.nodeJson(node))
            },
        )
    }

    suspend fun unbind(id: Long, node: CatalogNode) {
        mutate(
            buildJsonObject {
                put("op", JsonPrimitive("unbind"))
                put("id", JsonPrimitive(id))
                put("node", CloudCatalogApi.nodeJson(node))
            },
        )
    }

    suspend fun pin(node: CatalogNode) {
        mutate(buildJsonObject { put("op", JsonPrimitive("pin")); put("node", CloudCatalogApi.nodeJson(node)) })
    }

    suspend fun shortcut(
        id: Long,
        action: String,
        name: String? = null,
        node: CatalogNode? = null,
    ) {
        mutate(
            buildJsonObject {
                put("op", JsonPrimitive("shortcut"))
                put("id", JsonPrimitive(id))
                put("action", JsonPrimitive(action))
                if (!name.isNullOrBlank()) put("name", JsonPrimitive(name.trim()))
                if (node != null) put("node", CloudCatalogApi.nodeJson(node))
            },
        )
    }

    suspend fun scan(id: Long, node: CatalogNode? = null, initial: Boolean = false) {
        mutate(
            buildJsonObject {
                put("op", JsonPrimitive("scan"))
                put("id", JsonPrimitive(id))
                if (node != null) put("node", CloudCatalogApi.nodeJson(node))
                if (initial) put("initial", JsonPrimitive(true))
            },
        )
    }

    suspend fun scrape(id: Long, mode: String, node: CatalogNode? = null) {
        mutate(
            buildJsonObject {
                put("op", JsonPrimitive("scrape"))
                put("id", JsonPrimitive(id))
                put("mode", JsonPrimitive(mode))
                if (node != null) put("node", CloudCatalogApi.nodeJson(node))
            },
        )
    }

    suspend fun status(id: Long): CatalogScanStatus = typed(
        buildJsonObject { put("op", JsonPrimitive("status")); put("id", JsonPrimitive(id)) },
        CatalogScanStatus.serializer(),
    )

    suspend fun cancel(id: Long): CatalogScanStatus = typed(
        buildJsonObject { put("op", JsonPrimitive("cancel")); put("id", JsonPrimitive(id)) },
        CatalogScanStatus.serializer(),
    )

    // —— 刮削偏好 / TMDB ——

    suspend fun preferences(id: Long): CatalogPreferences = typed(
        buildJsonObject { put("op", JsonPrimitive("preferences")); put("id", JsonPrimitive(id)) },
        CatalogPreferences.serializer(),
    )

    suspend fun savePreferences(id: Long, online: Boolean, inherit: Boolean, prefs: JsonObject) {
        mutate(
            buildJsonObject {
                put("op", JsonPrimitive("savePreferences"))
                put("id", JsonPrimitive(id))
                put("online", JsonPrimitive(online))
                put("inherit", JsonPrimitive(inherit))
                put("prefs", prefs)
            },
        )
    }

    suspend fun testTmdb(key: String, proxy: String) {
        mutate(
            buildJsonObject {
                put("op", JsonPrimitive("testTmdb"))
                put("key", JsonPrimitive(key.trim()))
                put("proxy", JsonPrimitive(proxy.trim()))
            },
        )
    }

    // —— 手动匹配 / 海报 ——

    suspend fun searchTmdb(
        id: Long,
        asset: Long,
        kind: String,
        tmdb: Long? = null,
        title: String = "",
        year: String? = null,
    ): List<CatalogCandidate> {
        val value = data(
            buildJsonObject {
                put("op", JsonPrimitive("searchTmdb"))
                put("id", JsonPrimitive(id))
                put("asset", JsonPrimitive(asset))
                put("kind", JsonPrimitive(kind))
                if (tmdb != null) put("tmdb", JsonPrimitive(tmdb))
                put("title", JsonPrimitive(title.trim()))
                if (!year.isNullOrBlank()) put("year", JsonPrimitive(year.trim()))
            },
        )
        return parseCandidates(value)
    }

    suspend fun posters(
        id: Long,
        asset: Long,
        kind: String,
        tmdb: Long,
        refresh: Boolean = false,
    ): List<CatalogCandidate> {
        val value = data(
            buildJsonObject {
                put("op", JsonPrimitive("posters"))
                put("id", JsonPrimitive(id))
                put("asset", JsonPrimitive(asset))
                put("kind", JsonPrimitive(kind))
                put("tmdb", JsonPrimitive(tmdb))
                if (refresh) put("refresh", JsonPrimitive(true))
            },
        )
        return parseCandidates(value)
    }

    suspend fun applyMatch(
        id: Long,
        asset: Long,
        revision: Long,
        kind: String,
        tmdb: Long,
        artwork: Boolean,
        lockMatch: Boolean,
        wholeGroup: Boolean,
    ) {
        mutate(
            buildJsonObject {
                put("op", JsonPrimitive("applyMatch"))
                put("id", JsonPrimitive(id))
                put("asset", JsonPrimitive(asset))
                put("revision", JsonPrimitive(revision))
                put("kind", JsonPrimitive(kind))
                put("tmdb", JsonPrimitive(tmdb))
                put("artwork", JsonPrimitive(artwork))
                put("lockMatch", JsonPrimitive(lockMatch))
                put("wholeGroup", JsonPrimitive(wholeGroup))
            },
        )
    }

    suspend fun applyPoster(
        id: Long,
        asset: Long,
        revision: Long,
        kind: String,
        tmdb: Long?,
        path: String?,
        wholeGroup: Boolean,
    ) {
        mutate(
            buildJsonObject {
                put("op", JsonPrimitive("applyPoster"))
                put("id", JsonPrimitive(id))
                put("asset", JsonPrimitive(asset))
                put("revision", JsonPrimitive(revision))
                put("kind", JsonPrimitive(kind))
                if (tmdb != null) put("tmdb", JsonPrimitive(tmdb))
                if (!path.isNullOrEmpty()) put("path", JsonPrimitive(path))
                put("wholeGroup", JsonPrimitive(wholeGroup))
            },
        )
    }

    suspend fun preview(id: Long, asset: Long, path: String): String {
        val value = data(
            buildJsonObject {
                put("op", JsonPrimitive("preview"))
                put("id", JsonPrimitive(id))
                put("asset", JsonPrimitive(asset))
                put("path", JsonPrimitive(path))
            },
        )
        return (value.jsonObject["path"] as? JsonPrimitive)?.content.orEmpty()
    }

    /** 低读模式下按需补一条作品的详情 / 图片（写缓存但不动匹配与修订）。 */
    suspend fun readWork(id: Long, asset: Long): JsonElement = data(
        buildJsonObject {
            put("op", JsonPrimitive("readWork"))
            put("id", JsonPrimitive(id))
            put("asset", JsonPrimitive(asset))
        },
    )

    /** 本地修正匹配（不联网）：覆盖本库片名 / 类型 / TMDB ID 并锁定。 */
    suspend fun match(
        id: Long,
        asset: Long,
        revision: Long,
        name: String,
        kind: String,
        tmdb: Long? = null,
    ) {
        mutate(
            buildJsonObject {
                put("op", JsonPrimitive("match"))
                put("id", JsonPrimitive(id))
                put("asset", JsonPrimitive(asset))
                put("revision", JsonPrimitive(revision))
                put("name", JsonPrimitive(name.trim()))
                put("kind", JsonPrimitive(kind))
                if (tmdb != null) put("tmdb", JsonPrimitive(tmdb))
            },
        )
    }

    /** 恢复自动识别：撤销本库手工覆盖（保留修订号）。 */
    suspend fun unlock(id: Long, asset: Long, revision: Long) {
        mutate(
            buildJsonObject {
                put("op", JsonPrimitive("unlock"))
                put("id", JsonPrimitive(id))
                put("asset", JsonPrimitive(asset))
                put("revision", JsonPrimitive(revision))
            },
        )
    }

    private fun parseCandidates(value: JsonElement): List<CatalogCandidate> {
        val items = value.jsonObject["items"]?.jsonArray ?: JsonArray(emptyList())
        fun JsonObject.text(key: String): String =
            (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
        fun JsonObject.number(key: String): Double? =
            (this[key] as? JsonPrimitive)?.doubleOrNull
        fun JsonObject.integer(key: String): Int? =
            (this[key] as? JsonPrimitive)?.intOrNull
        return items.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = (obj["id"] as? JsonPrimitive)?.longOrNull ?: 0L
            CatalogCandidate(
                id = id,
                title = obj.text("title"),
                originalTitle = obj.text("originalTitle"),
                year = obj.integer("year"),
                rating = obj.number("rating"),
                overview = obj.text("overview"),
                posterPath = obj.text("posterPath"),
                language = obj.text("language"),
                path = obj.text("path"),
                width = obj.integer("width"),
                height = obj.integer("height"),
            )
        }
    }

    @kotlinx.serialization.Serializable
    private data class Envelope(
        val ok: Boolean,
        val data: JsonElement? = null,
        val error: String? = null,
        val code: Long? = null,
    )
}
