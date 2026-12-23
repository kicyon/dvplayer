package com.dvplayer.ui.phone.data

import android.content.Context
import com.dvplayer.core.Native
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.DvRepository
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.ui.phone.danmaku.DanmakuPrefs
import com.dvplayer.ui.phone.data.SyncCatalog
import com.dvplayer.ui.phone.screens.applySections
import com.dvplayer.ui.phone.screens.buildSections
import kotlinx.serialization.json.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

private val autoSyncJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

/**
 * Android 应用前台自动同步入口。只在应用处于 resumed 状态时由 UI 调度调用；
 * 是否真正发网络请求由核心 `v2.schedule` 按退避和 `refreshMinutes` 决定。
 */
internal suspend fun runAndroidAutoSync(
    context: Context,
    repo: DvRepository,
    playback: PlaybackPrefs,
    subtitleStyle: SubtitleStylePrefs,
    danmaku: DanmakuPrefs,
    homePrefs: HomeLibraryPrefs,
    discover: DiscoverPrefs,
    triggerOnOpen: Boolean,
): Boolean {
    val prefs = SyncPrefs(context)
    val url = prefs.remoteUrl.trim()
    if (url.isEmpty() || prefs.passphrase.length < 8 || prefs.categories.isEmpty()) return false
    val refresh = prefs.refreshMinutes.coerceAtLeast(0)
    val sp = context.getSharedPreferences("dv_sync", Context.MODE_PRIVATE)
    val followUpAt = sp.getLong("follow_up_at_ms", 0L)
    val followUp = followUpAt > 0L && followUpAt <= System.currentTimeMillis()
    if (!triggerOnOpen && refresh == 0 && !followUp) return false

    val schedulePayload = buildJsonObject {
        put("dataDir", context.filesDir.absolutePath)
        put(
            "minIntervalMs",
            when {
                triggerOnOpen -> 0
                followUp -> 30_000
                else -> refresh * 60_000
            },
        )
    }
    val scheduleRaw = withContext(Dispatchers.IO) {
        Native.syncCall("v2.schedule", schedulePayload.toString())
    }
    val scheduleAllowed = runCatching {
        autoSyncJson.parseToJsonElement(scheduleRaw).jsonObject["data"]?.jsonObject
            ?.get("allowed")?.jsonPrimitive?.booleanOrNull == true
    }.getOrDefault(false)
    if (!scheduleAllowed) return false
    if (followUp) sp.edit().remove("follow_up_at_ms").apply()

    val sections = runCatching {
        buildSections(
            context = context,
            repo = repo,
            playback = playback,
            subtitleStyle = subtitleStyle,
            danmaku = danmaku,
            homePrefs = homePrefs,
            discover = discover,
            selected = prefs.categories,
        )
    }.getOrNull() ?: return false
    val device = buildJsonObject {
        put("name", android.os.Build.MODEL)
        put("platform", "Android")
        put("appVersion", context.packageManager
            .getPackageInfo(context.packageName, 0).versionName ?: "")
    }
    val cloudAuthEnabled = SyncCatalog.enabledSections(prefs.categories).contains("cloudAuth")
    val payload = buildJsonObject {
        put("dataDir", context.filesDir.absolutePath)
        putJsonObject("remote") {
            put("baseUrl", url)
            put("username", prefs.username)
            put("password", prefs.password)
            put("allowHttp", prefs.allowHttp)
            put("allowSelfSigned", false)
        }
        put("passphrase", prefs.passphrase)
        put("firstSync", "merge")
        put("mode", "auto")
        put("manual", false)
        putJsonObject("sections") {
            sections.forEach { (key, value) -> put(key, value) }
        }
        putJsonObject("supportedKeys") {
            putJsonArray("sources") {
                listOf("name", "kind", "base", "username", "password", "lines", "lineNames")
                    .forEach { add(JsonPrimitive(it)) }
            }
            putJsonArray("customSources") {
                listOf("name", "assetId", "manifest", "packageBase64", "state")
                    .forEach { add(JsonPrimitive(it)) }
            }
            putJsonArray("strmLibraries") {
                listOf("name", "kind", "base", "paths", "onlineScrape").forEach { add(JsonPrimitive(it)) }
            }
            putJsonArray("libraries") {
                add(JsonPrimitive("home")); add(JsonPrimitive("collage"))
            }
            putJsonArray("cloudAuth") {}
            putJsonArray("preferences") { add(JsonPrimitive("scrapePreferences")) }
            putJsonArray("services") {
                listOf("tmdbApiKey", "tmdbProxy", "moviePilotUrl", "moviePilotToken")
                    .forEach { add(JsonPrimitive(it)) }
            }
            putJsonArray("playback") {
                listOf("bufferSizeMb", "autoNext", "hdr10PlusToMedia3")
                    .forEach { add(JsonPrimitive(it)) }
            }
        }
        putJsonObject("clocks") {}
        putJsonArray("degraded") {}
        put("allowRollback", false)
        if (!prefs.cloudAuthBaselineReset && cloudAuthEnabled) {
            putJsonArray("resetSections") { add(JsonPrimitive("cloudAuth")) }
        }
        putJsonArray("enabledSections") {
            SyncCatalog.enabledSections(prefs.categories).forEach { add(JsonPrimitive(it)) }
        }
        put("device", device)
    }
    val raw = withContext(Dispatchers.IO) {
        Native.syncCall("v2.sync", payload.toString())
    }
    val parsed = runCatching { autoSyncJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return false
    if (parsed["ok"]?.jsonPrimitive?.booleanOrNull != true) return false
    val data = parsed["data"] as? JsonObject ?: return false
    val applied = runCatching {
        applySections(
            context = context,
            repo = repo,
            playback = playback,
            subtitleStyle = subtitleStyle,
            danmaku = danmaku,
            homePrefs = homePrefs,
            discover = discover,
            packageData = data,
            selected = prefs.categories,
        )
    }
    // 应用远端分区失败时不能推进基线提交，否则本机旧数据会被当成已合并。
    if (applied.isFailure) return false
    val changed = applied.getOrDefault(false)
    val packageId = data["packageId"]?.jsonPrimitive?.content
    if (data["pending"]?.jsonPrimitive?.booleanOrNull == true && !packageId.isNullOrEmpty()) {
        val commit = buildJsonObject {
            put("dataDir", context.filesDir.absolutePath)
            put("packageId", packageId)
        }
        val commitRaw = withContext(Dispatchers.IO) {
            Native.syncCall("v2.commit", commit.toString())
        }
        val commitOk = runCatching {
            autoSyncJson.parseToJsonElement(commitRaw).jsonObject["ok"]?.jsonPrimitive?.booleanOrNull == true
        }.getOrDefault(false)
        if (!commitOk) return false
    }
    if (!prefs.cloudAuthBaselineReset && cloudAuthEnabled) prefs.markCloudAuthBaselineReset()
    if (data["catalogChanged"]?.jsonPrimitive?.booleanOrNull == true) {
        repo.notifyCatalogChanged()
    }
    if (prefs.categories.contains("scrapes")) {
        val uploaded = withContext(Dispatchers.IO) { runAndroidObjectFlush(context, prefs) }
        if (uploaded > 0) markAndroidFollowUp(context)
    }
    withContext(Dispatchers.IO) { runAndroidMaintainIfDue(context, prefs) }
    if (changed) repo.connect()
    return true
}

/** P3 图片对象按需上传；低优先级，失败不影响主同步结果。 */
internal suspend fun runAndroidObjectFlush(context: Context, prefs: SyncPrefs): Int {
    val url = prefs.remoteUrl.trim()
    if (url.isEmpty() || prefs.passphrase.length < 8) return 0
    val payload = buildJsonObject {
        put("dataDir", context.filesDir.absolutePath)
        putJsonObject("remote") {
            put("baseUrl", url)
            put("username", prefs.username)
            put("password", prefs.password)
            put("allowHttp", prefs.allowHttp)
            put("allowSelfSigned", false)
        }
        put("passphrase", prefs.passphrase)
        put("maxItems", 16)
    }
    val raw = withContext(Dispatchers.IO) {
        Native.syncCall("v2.object.flush", payload.toString())
    }
    return runCatching {
        val data = autoSyncJson.parseToJsonElement(raw).jsonObject["data"]?.jsonObject
        val uploaded = data?.get("uploaded")?.jsonPrimitive?.intOrNull ?: 0
        val dropped = data?.get("dropped")?.jsonPrimitive?.intOrNull ?: 0
        uploaded + dropped
    }.getOrDefault(0)
}

/** 上传对象后安排一次接近但不低于 30 秒间隔的后续同步，让 catalog 带上对象引用。 */
internal fun markAndroidFollowUp(context: Context) {
    context.getSharedPreferences("dv_sync", Context.MODE_PRIVATE)
        .edit()
        .putLong("follow_up_at_ms", System.currentTimeMillis() + 35_000)
        .apply()
}

/** 每 7 天最多一次的域/对象垃圾回收；未勾选刮削时跳过对象 GC。 */
internal suspend fun runAndroidMaintainIfDue(context: Context, prefs: SyncPrefs) {
    val url = prefs.remoteUrl.trim()
    if (url.isEmpty() || prefs.passphrase.length < 8) return
    val payload = buildJsonObject {
        put("dataDir", context.filesDir.absolutePath)
        putJsonObject("remote") {
            put("baseUrl", url)
            put("username", prefs.username)
            put("password", prefs.password)
            put("allowHttp", prefs.allowHttp)
            put("allowSelfSigned", false)
        }
        put("passphrase", prefs.passphrase)
        put("ifDue", true)
        put("skipObjects", !prefs.categories.contains("scrapes"))
    }
    runCatching {
        withContext(Dispatchers.IO) {
            Native.syncCall("v2.maintain", payload.toString())
        }
    }
}
