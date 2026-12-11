package com.dvplayer.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 播放相关的本地设置。
 *
 * - 「播放缓冲」：单文件缓存的 MB 硬上限。mpv 的 `demuxer-max-bytes`、
 *   Media3 的 `targetBufferBytes` 都以它为顶。
 * - 「缓存时长」：预读按分钟约束的档位（2 / 5 / 10 / 30 分钟、无限制）。
 *   实际预算 = min(MB 硬上限, 估算码率 × 分钟数)，见 [com.dvplayer.player.CacheBudget]。
 * - 「播完自动下一集」：播放页在内核报 `ended` 后自动切到选集里的下一集。
 * - 「HDR10+ 切 Media3」：关掉后路由即使探测到 ST2094-40 也留在 mpv。
 *
 * 改动在下一次新建播放会话时生效（播放中进不了设置页，所以不用热切换），
 * 只有自动下一集是播放页进入时读一次。
 */
class PlaybackPrefs(context: Context) {

    companion object {
        private const val FILE = "dv_playback"
        private const val KEY_BUFFER_MB = "buffer_size_mb"
        private const val KEY_CACHE_MINUTES = "cache_minutes"
        private const val KEY_AUTO_NEXT = "auto_next"
        private const val KEY_HDR10_PLUS_TO_MEDIA3 = "hdr10plus_to_media3"
        const val DEFAULT_BUFFER_MB = 512

        /**
         * 默认缓存 10 分钟：小体积片不再秒拉满缓存；高档码率片仍被
         * 「播放缓冲」MB 上限兜住，行为不回退。
         */
        const val DEFAULT_CACHE_MINUTES = 10

        /** 默认不自动跳集：一集播完停在最后一帧，由用户决定。 */
        const val DEFAULT_AUTO_NEXT = false

        /** 默认把 HDR10+ 交给 Media3（平台解码器才能送动态元数据）。 */
        const val DEFAULT_HDR10_PLUS_TO_MEDIA3 = true

        val BufferOptions = listOf(256, 512, 1024, 2048, 4096)

        /** 「缓存时长」档位（分钟）；「无限制」= 0，只受 MB 硬上限约束。 */
        val CacheMinuteOptions = listOf(2, 5, 10, 30)

        /** 「512 MB」/「2 GB」：设置页右侧的当前值。 */
        fun label(mb: Int): String =
            if (mb >= 1024) "${mb / 1024} GB" else "$mb MB"

        /** 「10 分钟」/「无限制」：缓存时长行右侧的当前值。 */
        fun cacheLabel(minutes: Int): String =
            if (minutes <= 0) "无限制" else "$minutes 分钟"

        /** 落盘前的档位校验：非法值回默认档（无限制档 = 0 也合法）。 */
        fun normalizeCacheMinutes(minutes: Int): Int =
            if (minutes == 0 || minutes in CacheMinuteOptions) minutes else DEFAULT_CACHE_MINUTES
    }

    private val sp = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** MB；Compose 读得到，改完立即刷新设置页。 */
    var bufferSizeMb by mutableIntStateOf(
        sp.getInt(KEY_BUFFER_MB, DEFAULT_BUFFER_MB).coerceIn(128, 8192),
    )
        private set

    /** 缓存时长档位（分钟）；0 = 无限制。改动下一次播放会话生效。 */
    var cacheMinutes by mutableIntStateOf(
        normalizeCacheMinutes(sp.getInt(KEY_CACHE_MINUTES, DEFAULT_CACHE_MINUTES)),
    )
        private set

    var autoNext by mutableStateOf(sp.getBoolean(KEY_AUTO_NEXT, DEFAULT_AUTO_NEXT))
        private set

    var hdr10PlusToMedia3 by mutableStateOf(
        sp.getBoolean(KEY_HDR10_PLUS_TO_MEDIA3, DEFAULT_HDR10_PLUS_TO_MEDIA3),
    )
        private set

    fun chooseBuffer(mb: Int) {
        val value = mb.coerceIn(128, 8192)
        bufferSizeMb = value
        sp.edit().putInt(KEY_BUFFER_MB, value).apply()
    }

    fun chooseCacheMinutes(minutes: Int) {
        val value = normalizeCacheMinutes(minutes)
        cacheMinutes = value
        sp.edit().putInt(KEY_CACHE_MINUTES, value).apply()
    }

    fun chooseAutoNext(enabled: Boolean) {
        autoNext = enabled
        sp.edit().putBoolean(KEY_AUTO_NEXT, enabled).apply()
    }

    fun chooseHdr10PlusToMedia3(enabled: Boolean) {
        hdr10PlusToMedia3 = enabled
        sp.edit().putBoolean(KEY_HDR10_PLUS_TO_MEDIA3, enabled).apply()
    }
}
