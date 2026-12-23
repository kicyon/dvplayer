package com.dvplayer.ui.phone.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.dvplayer.core.credential.CredentialStore

/**
 * WebDAV 选择性同步的本机设置。
 *
 * 口令只在本机使用，不上传；清单本身也不同步。字段与桌面端
 * `AppSettings.sync*` 同名同语义。
 */
class SyncPrefs(context: Context) {

    private val app = context.applicationContext
    private val sp = app.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val secrets = CredentialStore(app)

    var remoteUrl by mutableStateOf(sp.getString(KEY_URL, "").orEmpty())
        private set
    var username by mutableStateOf(sp.getString(KEY_USER, "").orEmpty())
        private set
    var password by mutableStateOf(readSecret(KEY_PASSWORD, SCOPE_PASSWORD))
        private set
    var passphrase by mutableStateOf(readSecret(KEY_PASSPHRASE, SCOPE_PASSPHRASE))
        private set
    var categories by mutableStateOf(normalizeSyncCategories(sp.getStringSet(KEY_CATEGORIES, null)?.toSet()))
        private set
    var cloudAuthBaselineReset by mutableStateOf(sp.getBoolean(KEY_CLOUD_AUTH_RESET, false))
        private set
    var allowHttp by mutableStateOf(
        if (sp.contains(KEY_ALLOW_HTTP)) sp.getBoolean(KEY_ALLOW_HTTP, false)
        else sp.getString(KEY_URL, "").orEmpty().trim().startsWith("http://", ignoreCase = true)
    )
        private set
    var refreshMinutes by mutableStateOf(sp.getInt(KEY_REFRESH, 5))
        private set

    private fun readSecret(legacyKey: String, scope: String): String {
        val stored = secrets.loadSecret(scope)
        val legacy = sp.getString(legacyKey, "").orEmpty()
        if (stored == null && legacy.isNotEmpty()) {
            if (secrets.saveSecret(scope, legacy)) {
                sp.edit().remove(legacyKey).apply()
            }
            return legacy
        }
        if (stored != null && legacy.isNotEmpty()) {
            sp.edit().remove(legacyKey).apply()
        }
        return stored.orEmpty()
    }

    private fun storeSecret(scope: String, value: String): Boolean {
        if (value.isEmpty()) {
            secrets.removeSecret(scope)
            return true
        }
        return secrets.saveSecret(scope, value)
    }

    fun update(
        remoteUrl: String = this.remoteUrl,
        username: String = this.username,
        password: String = this.password,
        passphrase: String = this.passphrase,
        categories: Set<String> = this.categories,
        allowHttp: Boolean = this.allowHttp,
        refreshMinutes: Int = this.refreshMinutes,
    ): Boolean {
        if (!storeSecret(SCOPE_PASSWORD, password)) return false
        if (!storeSecret(SCOPE_PASSPHRASE, passphrase)) {
            // 密码已写入而口令失败时把旧密码放回，避免内存与安全存储不一致。
            storeSecret(SCOPE_PASSWORD, this.password)
            return false
        }
        this.remoteUrl = remoteUrl.trim()
        this.username = username
        this.password = password
        this.passphrase = passphrase
        this.categories = categories
        this.allowHttp = allowHttp
        this.refreshMinutes = refreshMinutes
        sp.edit()
            .putString(KEY_URL, remoteUrl.trim())
            .putString(KEY_USER, username)
            .remove(KEY_PASSWORD)
            .remove(KEY_PASSPHRASE)
            .putStringSet(KEY_CATEGORIES, categories)
            .putBoolean(KEY_ALLOW_HTTP, allowHttp)
            .putInt(KEY_REFRESH, refreshMinutes)
            .apply()
        return true
    }

    fun markCloudAuthBaselineReset() {
        cloudAuthBaselineReset = true
        sp.edit().putBoolean(KEY_CLOUD_AUTH_RESET, true).apply()
    }

    private companion object {
        const val FILE = "dv_sync"
        const val KEY_URL = "remote_url"
        const val KEY_USER = "username"
        const val KEY_PASSWORD = "password"
        const val KEY_REFRESH = "refresh_minutes"
        const val KEY_PASSPHRASE = "passphrase"
        const val KEY_CATEGORIES = "categories"
        const val KEY_CLOUD_AUTH_RESET = "cloud_auth_baseline_reset"
        const val KEY_ALLOW_HTTP = "allow_http"
        const val SCOPE_PASSWORD = "webdav-sync-password"
        const val SCOPE_PASSPHRASE = "webdav-sync-passphrase"
    }
}

/** 同步清单。三端 id、顺序、默认值一致；`sections` 是核心分区名。 */
object SyncCatalog {
    data class Category(
        val id: String,
        val title: String,
        val detail: String,
        val risky: Boolean,
        val sections: List<String>,
        val enabledByDefault: Boolean,
    )

    val categories: List<Category> = listOf(
        Category("servers", "账号与媒体源", "媒体服务器、自定义源、网盘登录态、外部服务凭据、STRM 定义",
            false, listOf("sources", "customSources", "strmLibraries", "cloudAuth", "services"), true),
        Category("scrapes", "网盘媒体库与刮削", "媒体库、刮削元数据、手工匹配与 NFO",
            false, listOf("scrapes"), true),
        Category("player", "播放体验", "播放、续播、字幕、弹幕、首页库与显示偏好",
            false, listOf("libraries", "preferences", "playback", "subtitles", "danmaku"), true),
        Category("history", "观看记录与进度", "本地、STRM、网盘源的观看进度与继续观看",
            false, listOf("history"), true),
    )

    val defaults: List<String> = categories.filter { it.enabledByDefault }.map { it.id }

    fun sections(id: String): List<String> =
        categories.firstOrNull { it.id == id }?.sections.orEmpty()

    fun enabledSections(selected: Set<String>): List<String> =
        selected.flatMap { sections(it) }.distinct().sorted()
}

private fun normalizeSyncCategories(stored: Set<String>?): Set<String> {
    val known = SyncCatalog.categories.map { it.id }.toSet()
    if (stored == null) return SyncCatalog.defaults.toSet()
    if (stored.all { it in known }) return stored
    val mapped = mutableSetOf<String>()
    if ("servers" in stored || "strm" in stored || "cloudAuth" in stored) mapped.add("servers")
    if ("scrapes" in stored) mapped.add("scrapes")
    if ("player" in stored || "libraries" in stored) mapped.add("player")
    if ("history" in stored) mapped.add("history")
    return mapped.ifEmpty { SyncCatalog.defaults.toSet() }
}
