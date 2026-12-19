package com.dvplayer.player

/**
 * 音频直通（bitstream passthrough）的纯决策部分。
 *
 * 桌面端用 mpv `audio-spdif=ac3,eac3,dts,dts-hd,truehd` 把压缩音轨原样送功放；
 * Android 上 mpv 走 `ao=audiotrack`，同一组编码由 AudioTrack 以 IEC 61937 封帧
 * 交给 HDMI / eARC。哪些编码能直通取决于当前输出设备声明的
 * [android.media.AudioDeviceInfo.getEncodings]（见 [AudioOutputProbe]）。
 *
 * 设备没声明任何直通编码（部分盒子 / 电视不报 encodings）时不做交集、全量尝试：
 * 由 mpv / audiotrack 协商，输出端不支持时 mpv 会自动回落 FFmpeg 解码。
 */
object AudioPassthrough {

    /** mpv `audio-spdif` 支持的直通编码（顺序固定，便于日志与单测）。 */
    val Codecs: List<String> = listOf("ac3", "eac3", "dts", "dts-hd", "truehd")

    /**
     * Android `AudioFormat.ENCODING_*` 名字（[AudioOutputProbe] 的映射口径）→
     * mpv 编码名。E-AC3 JOC（Atmos over EAC3）走 EAC3 直通，功放自己解 Atmos。
     */
    private val AndroidToMpv: Map<String, String> = mapOf(
        "ac3" to "ac3",
        "eac3" to "eac3",
        "eac3_joc" to "eac3",
        "dts" to "dts",
        "dts_hd" to "dts-hd",
        "truehd" to "truehd",
    )

    /**
     * 生成 mpv `audio-spdif` 属性的值。
     *
     * @param deviceEncodings 当前输出设备声明的编码名（`ac3` / `eac3` / `eac3_joc` /
     *   `dts` / `dts_hd` / `truehd`）；空集 = 设备没报，按全量尝试
     * @param enabled 用户设置里的「音频直通」；关闭返回空串（关掉直通）
     */
    fun mpvSpdif(deviceEncodings: Set<String>, enabled: Boolean): String {
        if (!enabled) return ""
        val declared = deviceEncodings.mapNotNull { AndroidToMpv[it] }.toSet()
        val chosen = if (declared.isEmpty()) Codecs else Codecs.filter { it in declared }
        return chosen.joinToString(",")
    }

    /** 设置页说明用：设备声明可直通的编码（展示名，如 `AC3 / EAC3 / DTS-HD`）。 */
    fun declaredLabels(deviceEncodings: Set<String>): List<String> {
        val declared = deviceEncodings.mapNotNull { AndroidToMpv[it] }.toSet()
        return Codecs.filter { it in declared }.map(::prettyCodec)
    }

    /** 编码名 → 展示名（`dts-hd` → `DTS-HD`、`truehd` → `TrueHD`）。 */
    fun prettyCodec(raw: String): String = when (raw.trim().lowercase()) {
        "ac3" -> "AC3"
        "eac3", "eac3_joc" -> "EAC3"
        "dts" -> "DTS"
        "dts-hd", "dtshd", "dts_hd" -> "DTS-HD"
        "truehd" -> "TrueHD"
        "aac" -> "AAC"
        "flac" -> "FLAC"
        "opus" -> "Opus"
        "vorbis" -> "Vorbis"
        "mp3" -> "MP3"
        "" -> ""
        else -> raw.trim().uppercase()
    }
}
