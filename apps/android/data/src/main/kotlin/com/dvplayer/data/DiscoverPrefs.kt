package com.dvplayer.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.dvplayer.core.credential.CredentialStore

/**
 * 「发现」页的外部服务配置（和桌面端的每日推荐同一套）。
 *
 * - TMDB Key：留空就只显示豆瓣；代理只给 TMDB 用（api + 图片）。
 * - MoviePilot：未命中的条目在资料页里点「添加订阅」时推给它。
 *
 * 用 Compose state 包一层：设置页改完，发现页下次进入就能读到新值。
 */
class DiscoverPrefs(context: Context) {

    companion object {
        private const val FILE = "dv_discover"
        private const val KEY_TMDB_KEY = "tmdb_api_key"
        private const val KEY_TMDB_PROXY = "tmdb_proxy"
        private const val KEY_PILOT_URL = "moviepilot_url"
        private const val KEY_PILOT_TOKEN = "moviepilot_token"
        private const val SECRET_TMDB_KEY = "tmdb://api_key"
        private const val SECRET_PILOT_TOKEN = "moviepilot://token"

        /**
         * 安全存储不可用时的进程内兜底（只存内存，绝不回写明文 prefs）。
         * Robolectric / 个别没有 Keystore 的环境仍能保持同一进程内外观一致。
         */
        private val memorySecrets = mutableMapOf<String, String>()
    }

    private val appContext = context.applicationContext
    private val sp = appContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val credentials = CredentialStore(appContext)

    var tmdbApiKey by mutableStateOf(loadSecret(KEY_TMDB_KEY, SECRET_TMDB_KEY))
        private set

    var tmdbProxy by mutableStateOf(sp.getString(KEY_TMDB_PROXY, "").orEmpty())
        private set

    var moviePilotUrl by mutableStateOf(sp.getString(KEY_PILOT_URL, "").orEmpty())
        private set

    var moviePilotToken by mutableStateOf(loadSecret(KEY_PILOT_TOKEN, SECRET_PILOT_TOKEN))
        private set

    val tmdbConfigured: Boolean get() = tmdbApiKey.isNotBlank()
    val pilotConfigured: Boolean get() = moviePilotUrl.isNotBlank() && moviePilotToken.isNotBlank()

    fun saveTmdb(apiKey: String, proxy: String) {
        tmdbApiKey = apiKey.trim()
        tmdbProxy = proxy.trim()
        saveSecret(SECRET_TMDB_KEY, tmdbApiKey)
        // 旧版本可能把 Key 明文写进 SharedPreferences：保存后立即清除，不留副本。
        sp.edit()
            .remove(KEY_TMDB_KEY)
            .putString(KEY_TMDB_PROXY, tmdbProxy)
            .apply()
    }

    private fun loadSecret(legacyKey: String, secretScope: String): String {
        memorySecrets[secretScope]?.let { return it }
        val stored = runCatching { credentials.loadSecret(secretScope) }.getOrNull()
        if (!stored.isNullOrEmpty()) {
            memorySecrets[secretScope] = stored
            return stored
        }
        // 旧版本明文迁移：读到后转存安全存储，并从普通偏好移除。
        val legacy = sp.getString(legacyKey, "").orEmpty()
        if (legacy.isNotEmpty()) {
            saveSecret(secretScope, legacy)
            sp.edit().remove(legacyKey).apply()
            return legacy
        }
        return ""
    }

    private fun saveSecret(scope: String, value: String) {
        if (value.isEmpty()) {
            memorySecrets.remove(scope)
            runCatching { credentials.removeSecret(scope) }
            return
        }
        memorySecrets[scope] = value
        runCatching { credentials.saveSecret(scope, value) }
    }

    fun savePilot(url: String, token: String) {
        moviePilotUrl = url.trim().trimEnd('/')
        moviePilotToken = token.trim()
        saveSecret(SECRET_PILOT_TOKEN, moviePilotToken)
        sp.edit()
            .putString(KEY_PILOT_URL, moviePilotUrl)
            .remove(KEY_PILOT_TOKEN)
            .apply()
    }
}
