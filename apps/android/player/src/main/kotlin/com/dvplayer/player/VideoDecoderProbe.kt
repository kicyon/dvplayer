package com.dvplayer.player

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build

/**
 * 平台视频解码器探测：设备有没有指定 MIME 的**硬件**解码器。
 *
 * TV 路由用（[TvRoutePolicy]）：mpv 在 TV 盒子（libmpv render API）上拿不到
 * surface，硬解初始化失败会落软解；平台 MediaCodec 能硬解时把片源交给 Media3
 * 才是真正走硬解。软解器（`OMX.google.*` / `c2.android.*` / `c2.google.*`）
 * 不算硬解。
 *
 * `isHardwareAccelerated` 是 API 29+，低版本按解码器命名判断（同
 * [DisplayHdrProbe] 的保守口径，显式 SDK_INT 守卫让 lint NewApi 认得出）。
 */
object VideoDecoderProbe {

    fun hasHardwareDecoder(mime: String): Boolean = runCatching {
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.any { info ->
            !info.isEncoder &&
                info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                isHardware(info)
        }
    }.getOrDefault(false)

    /**
     * 设备上有平台硬件解码器的全部视频编码（[AVCodec] 枚举名集合）。
     * 路由按片源编码查：命中就交 Media3 走 MediaCodec 直出，不再让 mpv 的
     * ffmpeg mediacodec-copy 撞厂商 OMX 缺陷。
     */
    fun hardwareCodecs(): Set<String> = AVCodec.ALL
        .filter { hasHardwareDecoder(it.mime) }
        .mapTo(LinkedHashSet()) { it.name }

    private fun isHardware(info: MediaCodecInfo): Boolean {
        if (isSoftwareName(info.name)) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return info.isHardwareAccelerated
        }
        return true
    }

    private fun isSoftwareName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("omx.google.") ||
            lower.startsWith("c2.android.") ||
            lower.startsWith("c2.google.") ||
            lower.contains("software")
    }
}
