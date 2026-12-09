package com.dvplayer.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * 直播（IPTV）的共享核心绑定。
 *
 * 订阅解析、请求头、EPG、刷新、收藏、测速与播放计划都在 Rust core；这里只做
 * JSON 搬运。字段名和 `core/media/src/iptv/mod.rs` 的 serde camelCase 一致。
 * 必须在工作线程调用（网络请求会阻塞）。
 */
@Serializable
data class IptvSubscription(
    val id: String = "",
    val name: String = "",
    val url: String = "",
    /** 列表卡片只用它（已隐藏路径和 userid/sign）。 */
    val urlMasked: String = "",
    val epgUrl: String = "",
    val tvgUrl: String = "",
    val userAgent: String = "",
    val referer: String = "",
    /** 多行 `Name=Value`。 */
    val headers: String = "",
    val proxy: String = "",
    val headersForSource: Boolean = false,
    val autoRefresh: Boolean = true,
    val refreshMinutes: Int = 24 * 60,
    val hidePreview: Boolean = false,
    val hideLatency: Boolean = false,
    val hideLogo: Boolean = false,
    val hideGroups: Boolean = false,
    val channelCount: Int = 0,
    val groupCount: Int = 0,
    val favoriteCount: Int = 0,
    val lastRefreshMs: Long = 0,
    /** never / ready / error。 */
    val lastStatus: String = "never",
    val lastError: String = "",
    val active: Boolean = false,
)

@Serializable
data class IptvList(
    val activeId: String = "",
    val globalEpgUrl: String = "",
    val subscriptions: List<IptvSubscription> = emptyList(),
)

@Serializable
data class IptvGroup(val name: String, val count: Int)

@Serializable
data class IptvChannel(
    val id: String,
    val name: String,
    val tvgId: String? = null,
    val tvgName: String? = null,
    val logo: String? = null,
    val groups: List<String> = emptyList(),
    val number: String? = null,
    val urlMasked: String = "",
    val favorite: Boolean = false,
)

@Serializable
data class IptvChannels(
    val groups: List<IptvGroup> = emptyList(),
    val channels: List<IptvChannel> = emptyList(),
    val total: Int = 0,
)

@Serializable
data class IptvProgramme(
    val title: String,
    val description: String? = null,
    val startMs: Long,
    val endMs: Long? = null,
)

@Serializable
data class IptvEpg(
    val source: String = "",
    val channels: Map<String, List<IptvProgramme>> = emptyMap(),
    val error: String? = null,
)

@Serializable
data class IptvPlayPlan(
    val url: String,
    val headers: List<HttpHeader> = emptyList(),
    val proxy: String = "",
    val title: String = "",
    val live: Boolean = true,
)

class IptvCore(private val dataDir: String) {

    @Volatile
    private var initialized = false

    /** 首次调用前设置数据目录；同一进程只做一次。 */
    private fun ensureInit() {
        if (initialized) return
        val text = Native.iptvCall("setDir", buildJsonObject { put("dir", dataDir) }.toString())
        val root = CoreJson.format.parseToJsonElement(text).jsonObject
        if ((root["ok"] as? JsonPrimitive)?.content != "true") {
            throw CoreException((root["error"] as? JsonPrimitive)?.content ?: "直播数据目录初始化失败")
        }
        initialized = true
    }

    fun list(): IptvList = decode(ensure("list", buildJsonObject {}))

    fun save(subscription: IptvSubscription): IptvSubscription =
        decode(ensure("save", buildJsonObject {
            put("subscription", CoreJson.format.encodeToJsonElement(subscription))
        }))

    fun remove(id: String) {
        expectOk(ensure("remove", buildJsonObject { put("id", id) }))
    }

    fun activate(id: String): IptvSubscription =
        decode(ensure("activate", buildJsonObject { put("id", id) }))

    fun refresh(id: String): IptvSubscription =
        decode(ensure("refresh", buildJsonObject { put("id", id) }))

    fun refreshDue(): List<IptvSubscription> =
        CoreJson.format.decodeFromJsonElement(
            ListSerializer(IptvSubscription.serializer()),
            dataOf(ensure("refreshDue", buildJsonObject {})),
        )

    fun channels(
        id: String,
        group: String = "",
        query: String = "",
        favoritesOnly: Boolean = false,
    ): IptvChannels = decode(ensure("channels", buildJsonObject {
        put("id", id)
        put("group", group)
        put("query", query)
        put("favoritesOnly", favoritesOnly)
    }))

    fun favorite(id: String, channelId: String, favorite: Boolean): IptvSubscription =
        decode(ensure("favorite", buildJsonObject {
            put("id", id)
            put("channelId", channelId)
            put("favorite", favorite)
        }))

    fun epg(id: String, channelIds: List<String>, utcOffsetMinutes: Int): IptvEpg =
        decode(ensure("epg", buildJsonObject {
            put("id", id)
            put("channelIds", buildJsonArray { channelIds.forEach { add(JsonPrimitive(it)) } })
            put("utcOffsetMinutes", utcOffsetMinutes)
        }))

    fun probe(id: String, channelIds: List<String>): Map<String, Long> =
        CoreJson.format.decodeFromJsonElement(
            MapSerializer(String.serializer(), Long.serializer()),
            dataOf(ensure("probe", buildJsonObject {
                put("id", id)
                put("channelIds", buildJsonArray { channelIds.forEach { add(JsonPrimitive(it)) } })
            })),
        )

    fun play(id: String, channelId: String): IptvPlayPlan =
        decode(ensure("play", buildJsonObject {
            put("id", id)
            put("channelId", channelId)
        }))

    fun setGlobalEpg(url: String) {
        expectOk(ensure("setGlobalEpg", buildJsonObject { put("url", url) }))
    }

    // —— 内部 ——

    private fun ensure(op: String, payload: JsonObject): JsonObject {
        ensureInit()
        val text = try {
            Native.iptvCall(op, payload.toString())
        } catch (err: Exception) {
            throw CoreException("直播核心不可用：${err.message}")
        }
        val root = CoreJson.format.parseToJsonElement(text).jsonObject
        val ok = (root["ok"] as? JsonPrimitive)?.content == "true"
        if (!ok) {
            throw CoreException((root["error"] as? JsonPrimitive)?.content ?: "直播操作失败")
        }
        return root
    }

    private inline fun <reified T> decode(root: JsonObject): T {
        val data = root["data"] ?: throw CoreException("核心没有返回数据")
        return CoreJson.format.decodeFromJsonElement(data)
    }

    private fun dataOf(root: JsonObject): JsonElement = root["data"] ?: JsonArray(emptyList())

    private fun expectOk(root: JsonObject) {
        // `ensure` 已经检查过 ok 并抛错；这里保留命名入口，调用处语义更清楚。
        check((root["ok"] as? JsonPrimitive)?.content == "true")
    }
}
