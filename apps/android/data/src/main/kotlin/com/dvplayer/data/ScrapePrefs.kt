package com.dvplayer.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject

/**
 * 网盘刮削的全局偏好（与桌面端 `AppSettings.ScrapePreferences` 同键同默认值）。
 *
 * 全局值作为 catalog 请求的 `prefs` 传给核心；库里单独保存的覆盖值由核心
 * `scrape_policy` 管理。这些偏好不含凭据，可以放普通 SharedPreferences。
 */
class ScrapePrefs(context: Context) {

    private val sp = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var prefs by mutableStateOf(load())
        private set

    private fun load(): JsonObject {
        val raw = sp.getString(KEY_PREFS, null) ?: return defaults
        return runCatching { Json.parseToJsonElement(raw) as? JsonObject }
            .getOrNull()
            ?.let(::normalize)
            ?: defaults
    }

    fun update(next: JsonObject) {
        val normalized = normalize(next)
        prefs = normalized
        sp.edit().putString(KEY_PREFS, normalized.toString()).apply()
    }

    fun updateField(key: String, value: JsonElement) {
        update(JsonObject(prefs + (key to value)))
    }

    companion object {
        private const val FILE = "dv_scrape_prefs"
        private const val KEY_PREFS = "prefs_json"

        val defaultFlags: List<String> = listOf("autoNew", "autoAdded", "read", "skipLocked", "nfo", "localPoster")
        val defaultSelects: Map<String, String> = mapOf(
            "read" to "low",
            "language" to "zh-CN",
            "posterLanguage" to "zh",
            "fallback" to "en",
            "last" to "original",
            "movieSize" to "w780",
            "tvSize" to "w780",
            "backdropSize" to "w1280",
            "stillSize" to "w300",
        )
        private val boolKeys = setOf("autoNew", "autoAdded", "skipLocked", "nfo", "localPoster")

        val defaults: JsonObject = buildJsonObject {
            put("autoNew", JsonPrimitive(true))
            put("autoAdded", JsonPrimitive(true))
            put("read", JsonPrimitive("low"))
            put("skipLocked", JsonPrimitive(true))
            put("nfo", JsonPrimitive(true))
            put("localPoster", JsonPrimitive(true))
            for ((key, value) in defaultSelects) {
                if (key == "read") continue
                put(key, JsonPrimitive(value))
            }
        }

        /** 旧的 / 缺字段的偏好按默认补齐，并把值收拾成核心接受的类型。 */
        fun normalize(raw: JsonObject): JsonObject = buildJsonObject {
            for ((key, value) in defaults) {
                val next = raw[key] ?: value
                val primitive = next as? JsonPrimitive
                when {
                    key == "read" -> {
                        val mode = primitive?.content?.takeIf { it in setOf("low", "full") } ?: "low"
                        put(key, JsonPrimitive(mode))
                    }
                    key in boolKeys -> {
                        val fallback = (value as? JsonPrimitive)?.booleanOrNull ?: true
                        put(key, JsonPrimitive(primitive?.booleanOrNull ?: fallback))
                    }
                    key in defaultSelects -> {
                        val fallback = (value as? JsonPrimitive)?.content.orEmpty()
                        val text = primitive?.content?.takeIf { it.isNotBlank() } ?: fallback
                        put(key, JsonPrimitive(text.take(32)))
                    }
                    else -> put(key, next)
                }
            }
        }

        fun flag(prefs: JsonObject, key: String): Boolean =
            (prefs[key] as? JsonPrimitive)?.booleanOrNull ?: true

        fun text(prefs: JsonObject, key: String): String {
            val fallback = defaultSelects[key] ?: ""
            return (prefs[key] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
        }

        /** 把 UI 表单值按白名单写回 JsonObject（与核心 savePreferences 的字段一致）。 */
        fun build(
            autoNew: Boolean,
            autoAdded: Boolean,
            read: String,
            skipLocked: Boolean,
            nfo: Boolean,
            localPoster: Boolean,
            language: String,
            posterLanguage: String,
            fallback: String,
            last: String,
            movieSize: String,
            tvSize: String,
            backdropSize: String,
            stillSize: String,
        ): JsonObject = buildJsonObject {
            put("autoNew", JsonPrimitive(autoNew))
            put("autoAdded", JsonPrimitive(autoAdded))
            put("read", JsonPrimitive(read))
            put("skipLocked", JsonPrimitive(skipLocked))
            put("nfo", JsonPrimitive(nfo))
            put("localPoster", JsonPrimitive(localPoster))
            put("language", JsonPrimitive(language))
            put("posterLanguage", JsonPrimitive(posterLanguage))
            put("fallback", JsonPrimitive(fallback))
            put("last", JsonPrimitive(last))
            put("movieSize", JsonPrimitive(movieSize))
            put("tvSize", JsonPrimitive(tvSize))
            put("backdropSize", JsonPrimitive(backdropSize))
            put("stillSize", JsonPrimitive(stillSize))
        }
    }
}
