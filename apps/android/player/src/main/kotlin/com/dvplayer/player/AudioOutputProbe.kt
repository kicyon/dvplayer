package com.dvplayer.player

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build

/**
 * 采集当前音频输出设备声明的直通编码（给 [AudioPassthrough.mpvSpdif] 做交集）。
 *
 * 编码名口径与 [com.dvplayer.core.Capabilities] 的设备快照一致（`ac3` / `eac3` /
 * `eac3_joc` / `dts` / `dts_hd` / `truehd` / `ac4`）。
 *
 * 看全部输出设备而不是只看「当前活动设备」：HDMI / eARC 的声明通常挂在
 * TYPE_HDMI / TYPE_HDMI_ARC / TYPE_HDMI_EARC 设备上，而路由由系统决定；只要
 * 有设备声明了编码就尝试，最终由 AudioTrack 协商，不支持时 mpv 回落解码。
 */
object AudioOutputProbe {

    fun passthroughEncodings(context: Context): Set<String> {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return emptySet()
        val devices = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }
            .getOrDefault(emptyArray())
        return devices
            .flatMap { device: AudioDeviceInfo -> device.encodings?.toList().orEmpty() }
            .mapNotNull(::encodingName)
            .toSet()
    }

    private fun encodingName(encoding: Int): String? = when (encoding) {
        AudioFormat.ENCODING_AC3 -> "ac3"
        AudioFormat.ENCODING_E_AC3 -> "eac3"
        AudioFormat.ENCODING_DTS -> "dts"
        AudioFormat.ENCODING_DTS_HD -> "dts_hd"
        else -> when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1 &&
                encoding == AudioFormat.ENCODING_DOLBY_TRUEHD -> "truehd"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                encoding == AudioFormat.ENCODING_E_AC3_JOC -> "eac3_joc"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                encoding == AudioFormat.ENCODING_AC4 -> "ac4"
            else -> null
        }
    }
}
