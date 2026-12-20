package com.dvplayer.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 网盘自建媒体库的请求 / 响应模型。字段与核心 `catalog` 模块的 camelCase
 * JSON 一一对应；`query` 是动态操作参数，保留 [JsonElement] 不丢字段。
 */

/** 传给 catalog 的网盘源（含仅内存里的 credential；不落普通配置）。 */
@Serializable
data class CatalogSource(
    val id: String,
    val kind: String,
    val name: String,
    val base: String = "",
    val dataDir: String = "",
    val proxy: String = "",
    /** 安全存储读出的不透明凭据 JSON；只透传给核心，绝不入日志 / 偏好。 */
    val credential: String = "",
)

@Serializable
data class CatalogRequest(
    val dir: String,
    val sources: List<CatalogSource>,
    val query: JsonObject,
    val tmdbKey: String = "",
    val proxy: String = "",
    val prefs: JsonObject = JsonObject(emptyMap()),
)

/** 目录节点；`itemId` 已带源前缀，可直接交给详情 / 播放。 */
@Serializable
data class CatalogNode(
    val source: String,
    val raw: String,
    val name: String,
    val kind: String = "folder",
    val itemId: String = "",
    val size: Long = 0,
    val modified: Long = 0,
    val thumb: String = "",
) {
    val isFolder: Boolean get() = kind == "folder"
    val key: String get() = "$source:$raw"

    /** 根目录节点：与 Windows / macOS 的 CloudCatalog.Root 同构。 */
    companion object {
        fun root(sourceId: String, name: String, rootId: String = ""): CatalogNode =
            CatalogNode(
                source = sourceId,
                raw = rootId.trim().ifEmpty { "0" },
                name = name,
                kind = "folder",
                itemId = "$sourceId:root",
            )
    }
}

@Serializable
data class CatalogPage(
    val nodes: List<CatalogNode> = emptyList(),
    val next: Long? = null,
)

@Serializable
data class CatalogProfile(
    val name: String = "",
    val userId: String = "",
    val vip: Boolean = false,
    val membership: String = "",
    val used: Long? = null,
    val total: Long? = null,
    val warning: String = "",
    /** 头像图片的 Base64（仅展示，不落盘）。 */
    val avatar: String = "",
) {
    val displayName: String
        get() {
            val shown = name.ifBlank { userId }
            val masked = shown.contains('*')
            val primary = if (masked && userId.isNotEmpty()) userId else shown
            return if (userId.isNotEmpty() && userId != primary) "$primary · $userId" else primary
        }
}

@Serializable
data class CatalogShortcut(
    val id: Long,
    val name: String,
    val hidden: Boolean = false,
    val node: CatalogNode,
)

@Serializable
data class CatalogArtwork(
    val kind: String = "",
    val poster: String? = null,
    val backdrop: String? = null,
)

@Serializable
data class CatalogLibrary(
    val id: Long,
    val name: String,
    val count: Long = 0,
    val roots: List<CatalogNode> = emptyList(),
    val mode: String = "auto",
    val online: Boolean = false,
    val rules: JsonArray = JsonArray(emptyList()),
    val partial: Boolean = false,
    val posters: List<String> = emptyList(),
    val artworks: List<CatalogArtwork> = emptyList(),
)

@Serializable
data class CatalogHome(
    val shortcuts: List<CatalogShortcut> = emptyList(),
    val libraries: List<CatalogLibrary> = emptyList(),
)

@Serializable
data class CatalogListRow(
    val node: CatalogNode,
    val year: Int? = null,
    val matchedId: Long? = null,
    val posterLocked: Boolean = false,
    val state: String = "pending",
    val message: String = "",
    val title: String = "",
    val kind: String = "",
    val poster: String = "",
    val season: Int? = null,
    val episode: Int? = null,
    val missing: Boolean = false,
    val group: String? = null,
    val asset: Long = 0,
    val revision: Long = 0,
    val locked: Boolean = false,
    val tmdb: Long? = null,
    val count: Long = 1,
    val details: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class CatalogCounts(
    val all: Long = 0,
    val movie: Long = 0,
    val tv: Long = 0,
    val home: Long = 0,
    val unmatched: Long = 0,
    val failed: Long = 0,
    val noPoster: Long = 0,
)

@Serializable
data class CatalogListPage(
    val items: List<CatalogListRow> = emptyList(),
    val more: Boolean = false,
    val counts: CatalogCounts? = null,
)

@Serializable
data class CatalogPreferences(
    val inherit: Boolean = true,
    val prefs: JsonObject = JsonObject(emptyMap()),
    val online: Boolean = false,
    val home: Boolean = false,
)

@Serializable
data class CatalogScanStatus(
    val running: Boolean = false,
    val message: String = "",
    val files: Int = 0,
    val dirs: Int = 0,
    val scraped: Long = 0,
)

/** 创建媒体库时的目录规则（与核心 scan 的 rules 数组同构）。 */
data class CatalogRule(
    val node: CatalogNode,
    val excluded: Boolean = false,
    val mode: String = "auto",
    val online: Boolean = true,
    val private: Boolean = false,
    val recursive: Boolean = true,
)

@Serializable
data class CatalogCreateResult(val id: Long = 0)

/** TMDB 搜索结果 / 海报候选项（字段随查询类型变化，统一成同一组可空字段）。 */
@Serializable
data class CatalogCandidate(
    val id: Long = 0,
    val title: String = "",
    val originalTitle: String = "",
    val year: Int? = null,
    val rating: Double? = null,
    val overview: String = "",
    val posterPath: String = "",
    /** 海报候选项：语言与尺寸。 */
    val language: String = "",
    val path: String = "",
    val width: Int? = null,
    val height: Int? = null,
)

@Serializable
data class CatalogChangedResult(val changed: Int = 0)

/** 强类型解码 / 统一信封处理；错误文案与 [DvCore] 其它调用一致。 */
object CloudCatalogApi {
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    /** 拼完整请求 JSON；`query` 必须带 op。 */
    fun encodeRequest(request: CatalogRequest): String =
        json.encodeToString(CatalogRequest.serializer(), request)

    /** 调核心 `dv_catalog_call` 并拆 `{ok,data}` 外壳。 */
    fun call(payload: String): JsonElement =
        DvCore.catalogCall(payload)

    /** 发一条 query（构造好完整请求）并强类型解码 data。 */
    fun <T> query(request: CatalogRequest, serializer: kotlinx.serialization.KSerializer<T>): T {
        val raw = call(encodeRequest(request))
        // call 已校验 ok=true；这里只把 data 转成强类型。
        return json.decodeFromString(serializer, raw.toString())
    }

    /** 构造文件夹规则 / 节点 JSON（给动态 query 用）。 */
    fun nodeJson(node: CatalogNode): JsonObject = buildJsonObject {
        put("source", JsonPrimitive(node.source))
        put("raw", JsonPrimitive(node.raw))
        put("name", JsonPrimitive(node.name))
        put("kind", JsonPrimitive(node.kind))
        put("itemId", JsonPrimitive(node.itemId))
        put("size", JsonPrimitive(node.size))
        put("modified", JsonPrimitive(node.modified))
        put("thumb", JsonPrimitive(node.thumb))
    }

    fun ruleJson(
        node: CatalogNode,
        excluded: Boolean,
        mode: String,
        online: Boolean,
        private: Boolean,
        recursive: Boolean,
    ): JsonObject = buildJsonObject {
        put("node", nodeJson(node))
        put("excluded", JsonPrimitive(excluded))
        put("mode", JsonPrimitive(mode))
        put("online", JsonPrimitive(online))
        put("private", JsonPrimitive(private))
        put("recursive", JsonPrimitive(recursive))
    }

    fun nodesJson(nodes: List<CatalogNode>): JsonArray = buildJsonArray {
        nodes.forEach { add(nodeJson(it)) }
    }
}
