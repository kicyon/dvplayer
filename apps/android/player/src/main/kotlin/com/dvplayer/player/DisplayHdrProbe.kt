package com.dvplayer.player

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodecList
import android.media.MediaCodecInfo
import android.os.Build
import android.view.Display

/**
 * 采集显示端的 HDR 能力（[DisplayHdr]）：支持的类型、峰值亮度、平台
 * Dolby Vision 解码器及其覆盖的 profile。
 *
 * `hdrCapabilities` / `desiredMaxLuminance` 是 API 24；低版本（TV 最低装机线是
 * API 23）返回空类型 + -1 峰值，判定退回旧的峰值口径（见 [HdrOutputPolicy]）。
 * 用显式 SDK_INT 守卫，lint NewApi 认得出。
 */
object DisplayHdrProbe {

    /**
     * Actual Android `MediaCodecInfo.CodecProfileLevel` constants. Although the
     * Java fields are `public static final int`, lint still reports NewApi on
     * them (and they were added in API 24/27/30), so pin the values here; the
     * table below is tested against these numbers.
     */
    private const val DV_PROFILE_DVHE_ST = 256 // 0x100 DolbyVisionProfileDvheSt (dvhe.08)
    private const val DV_PROFILE_DVHE_STN = 32 // 0x20  DolbyVisionProfileDvheStn (dvhe.05)
    private const val DV_PROFILE_DVHE_DTR = 16 // 0x10  DolbyVisionProfileDvheDtr (dvhe.04)
    private const val DV_PROFILE_DVHE_DTH = 64 // 0x40  DolbyVisionProfileDvheDth (dvhe.06)
    private const val DV_PROFILE_DVHE_DTB = 128 // 0x80 DolbyVisionProfileDvheDtb (dvhe.07)
    private const val DV_PROFILE_DVHE_DER = 4 // 0x04  DolbyVisionProfileDvheDer (dvhe.02, legacy)
    private const val DV_PROFILE_DVHE_DEN = 8 // 0x08  DolbyVisionProfileDvheDen (dvhe.03, legacy)
    private const val DV_PROFILE_DVAV_PER = 1 // 0x01 DolbyVisionProfileDvavPer (dvav.per, legacy)
    private const val DV_PROFILE_DVAV_PEN = 2 // 0x02 DolbyVisionProfileDvavPen (dvav.pen, legacy)
    private const val DV_PROFILE_DVAV_SE = 512 // 0x200 DolbyVisionProfileDvavSe (dvav.09)
    private const val DV_PROFILE_DVAV_110 = 1024 // 0x400 DolbyVisionProfileDvav110 (dvav1.10)

    @Suppress("DEPRECATION") // hdrCapabilities / supportedHdrTypes / getDefaultDisplay：兼容到 API 23
    fun probe(context: Context): DisplayHdr {
        val types = mutableSetOf<HdrType>()
        var peak = -1f
        var typesKnown = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val hdr = runCatching {
                val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                dm?.getDisplay(Display.DEFAULT_DISPLAY)?.hdrCapabilities
            }.getOrNull()
            if (hdr != null) {
                typesKnown = true
                peak = hdr.desiredMaxLuminance.toFloat()
                hdr.supportedHdrTypes?.forEach { type ->
                    when (type) {
                        Display.HdrCapabilities.HDR_TYPE_HDR10 -> types += HdrType.HDR10
                        Display.HdrCapabilities.HDR_TYPE_HLG -> types += HdrType.HLG
                        Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> types += HdrType.DOLBY_VISION
                        else -> if (
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                            type == Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS
                        ) {
                            types += HdrType.HDR10_PLUS
                        }
                    }
                }
            }
        }
        val dvProfiles = dolbyVisionProfiles()
        return DisplayHdr(
            types = types,
            peakNits = peak,
            hasDolbyVisionDecoder = dolbyVisionDecoders().isNotEmpty(),
            typesKnown = typesKnown,
            dvDecoderProfiles = dvProfiles,
        )
    }

    /**
     * 平台 `video/dolby-vision` 解码器列表（排除别名与编码器）。
     *
     * 有硬件解码器时只看硬件：有的设备同时挂 AAOS 软件兜底解码器，软件实现不
     * 代表 HDMI 直出能力；没有硬件声明时才退回任意解码器（符合旧的布尔口径）。
     */
    private fun dolbyVisionDecoders(): List<MediaCodecInfo> = runCatching {
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.filter { info ->
            !info.isEncoder &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !info.isAlias) &&
                info.supportedTypes.any {
                    it.equals("video/dolby-vision", ignoreCase = true)
                }
        }.let { all ->
            val hardware = all.filter { Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && it.isHardwareAccelerated }
            if (hardware.isNotEmpty()) hardware else all
        }
    }.getOrDefault(emptyList())

    /**
     * 平台解码器声明的 DV profile 集合：把 `MediaCodecInfo.CodecProfileLevel` 里的
     * `DolbyVisionProfile*` 常量按 [dvProfileOf] 的官方映射归到 profile 号。
     */
    private fun dolbyVisionProfiles(): Set<Int> = runCatching {
        val profiles = mutableSetOf<Int>()
        dolbyVisionDecoders().forEach { info ->
            val caps = runCatching { info.getCapabilitiesForType("video/dolby-vision") }.getOrNull()
            caps?.profileLevels?.forEach { pl -> dvProfileOf(pl.profile)?.let { profiles += it } }
        }
        profiles
    }.getOrDefault(emptySet())

    /**
     * `CodecProfileLevel.DolbyVisionProfile*` → Dolby Vision profile number
     * (matches `dvh1`/`dvhe`/`dvav` MIME numbering).
     *
     * Source (Android platform):
     * - frameworks/av/media/libstagefright/Utils.cpp `getDolbyVisionProfileTable()`
     * - frameworks/av/media/codec2/sfplugin/utils/Codec2Mapper.cpp
     * - Media3 `MediaCodecUtil.dolbyVisionStringToProfile`
     *
     * dvhe.04 = DvheDtr, dvhe.05 = DvheStn, dvhe.06 = DvheDth, dvhe.07 = DvheDtb,
     * dvhe.08 = DvheSt, dvav.09 = DvavSe, dvav1.10 = Dvav110.
     * Legacy profiles (dvhe.02 DvheDer, dvhe.03 DvheDen, dvav.per DvavPer,
     * dvav.pen DvavPen) are not supported by current Android devices and
     * return null.
     */
    internal fun dvProfileOf(codecProfile: Int): Int? = when (codecProfile) {
        DV_PROFILE_DVHE_DTR -> 4
        DV_PROFILE_DVHE_STN -> 5
        DV_PROFILE_DVHE_DTH -> 6
        DV_PROFILE_DVHE_DTB -> 7
        DV_PROFILE_DVHE_ST -> 8
        DV_PROFILE_DVAV_SE -> 9
        DV_PROFILE_DVAV_110 -> 10
        DV_PROFILE_DVHE_DER,
        DV_PROFILE_DVHE_DEN,
        DV_PROFILE_DVAV_PER,
        DV_PROFILE_DVAV_PEN -> null
        else -> null
    }
}
