package com.dvplayer.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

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
    }

    private val sp = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var tmdbApiKey by mutableStateOf(sp.getString(KEY_TMDB_KEY, "").orEmpty())
        private set

    var tmdbProxy by mutableStateOf(sp.getString(KEY_TMDB_PROXY, "").orEmpty())
        private set

    var moviePilotUrl by mutableStateOf(sp.getString(KEY_PILOT_URL, "").orEmpty())
        private set

    var moviePilotToken by mutableStateOf(sp.getString(KEY_PILOT_TOKEN, "").orEmpty())
        private set

    val tmdbConfigured: Boolean get() = tmdbApiKey.isNotBlank()
    val pilotConfigured: Boolean get() = moviePilotUrl.isNotBlank() && moviePilotToken.isNotBlank()

    fun saveTmdb(apiKey: String, proxy: String) {
        tmdbApiKey = apiKey.trim()
        tmdbProxy = proxy.trim()
        sp.edit()
            .putString(KEY_TMDB_KEY, tmdbApiKey)
            .putString(KEY_TMDB_PROXY, tmdbProxy)
            .apply()
    }

    fun savePilot(url: String, token: String) {
        moviePilotUrl = url.trim().trimEnd('/')
        moviePilotToken = token.trim()
        sp.edit()
            .putString(KEY_PILOT_URL, moviePilotUrl)
            .putString(KEY_PILOT_TOKEN, moviePilotToken)
            .apply()
    }
}
