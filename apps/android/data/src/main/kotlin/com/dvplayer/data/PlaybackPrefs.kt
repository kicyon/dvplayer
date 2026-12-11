package com.dvplayer.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 播放相关的本地设置。
 *
 * - 「播放缓冲」：mpv 的 `demuxer-max-bytes`、Media3 的 `targetBufferBytes` 都用它。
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
        private const val KEY_AUTO_NEXT = "auto_next"
        private const val KEY_HDR10_PLUS_TO_MEDIA3 = "hdr10plus_to_media3"
        const val DEFAULT_BUFFER_MB = 512

        /** 默认不自动跳集：一集播完停在最后一帧，由用户决定。 */
        const val DEFAULT_AUTO_NEXT = false

        /** 默认把 HDR10+ 交给 Media3（平台解码器才能送动态元数据）。 */
        const val DEFAULT_HDR10_PLUS_TO_MEDIA3 = true

        val BufferOptions = listOf(256, 512, 1024, 2048, 4096)

        /** 「512 MB」/「2 GB」：设置页右侧的当前值。 */
        fun label(mb: Int): String =
            if (mb >= 1024) "${mb / 1024} GB" else "$mb MB"
    }

    private val sp = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** MB；Compose 读得到，改完立即刷新设置页。 */
    var bufferSizeMb by mutableIntStateOf(
        sp.getInt(KEY_BUFFER_MB, DEFAULT_BUFFER_MB).coerceIn(128, 8192),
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

    fun chooseAutoNext(enabled: Boolean) {
        autoNext = enabled
        sp.edit().putBoolean(KEY_AUTO_NEXT, enabled).apply()
    }

    fun chooseHdr10PlusToMedia3(enabled: Boolean) {
        hdr10PlusToMedia3 = enabled
        sp.edit().putBoolean(KEY_HDR10_PLUS_TO_MEDIA3, enabled).apply()
    }
}
