package com.dvplayer.player

import android.app.ActivityManager
import android.content.Context
import android.util.Log

/**
 * OpenGL ES 能力探测（[VideoDecoderProbe] / [DisplayHdrProbe] 同族，TV 路由用）。
 *
 * mpv 有两条渲染链路：
 * - GL（libmpv render API + EGL）：libplacebo 做色彩管理 / HDR→SDR tone mapping，
 *   DV / HDR 片源的颜色在这里整形；
 * - `vo=mediacodec_embed`（MediaCodec 直出 Surface，不经 GPU）：没有色彩管理，
 *   DV / HDR 片源直出会偏色（紫 / 绿）。
 *
 * 老盒子（Mali-450 这类 GL ES 2.0）GL 链路会被厂商 GPU 驱动打崩（黑屏 / 活锁，
 * 见 docs §10.1），只能 embed 直出；支持 GL ES 3.0 的设备走 GL，让 mpv 做色彩
 * 管理。[TvRoutePolicy] 的自动路由按这个能力决定 embed 还是 GL。
 *
 * 读 [ActivityManager.getDeviceConfigurationInfo] 的 glEsVersion（系统上报的
 * GL ES 版本，0xVVMM 编码，同 [com.dvplayer.core.Capabilities] 的 gles 字段），
 * 不建 EGL 上下文、不依赖 API 29+。读不到保守按不支持 GL3（embed 口径不变）。
 */
object GlesProbe {

    private const val TAG = "DvPlayer"

    fun supportsGlEs3(context: Context): Boolean {
        val raw = runCatching {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .deviceConfigurationInfo.glEsVersion
        }.getOrNull()
        val major = glEsMajor(raw)
        Log.i(TAG, "GLES 能力：deviceConfigurationInfo.glEsVersion=«$raw» → major=$major GL3=${major >= 3}")
        return major >= 3
    }

    /**
     * GL ES 主版本号。平台回报形态不一（tv4k 实测 `deviceConfigurationInfo.glEsVersion`
     * 是点分串 "3.1"；系统属性 ro.opengles.version 是 0xVVMM 编码整数）：
     * - 点分串（"3.1" / "3.0"）取主版本整数；
     * - "0x30001" 按十六进制；
     * - 十进制裸串（"196609"）按十进制，主版本为 0 时按十六进制兜底。
     * 解析失败返回 0。
     */
    internal fun glEsMajor(raw: String?): Int {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return 0
        if (trimmed.contains('.')) {
            return trimmed.substringBefore('.').trim().toIntOrNull() ?: 0
        }
        val hasPrefix = trimmed.startsWith("0x") || trimmed.startsWith("0X")
        val digits = if (hasPrefix) trimmed.substring(2) else trimmed
        val radix = if (hasPrefix) 16 else 10
        val value = digits.toLongOrNull(radix) ?: return 0
        // 裸十六进制串（无 0x 前缀）按十进制解析主版本为 0 时，按十六进制兜底。
        val major = if (radix == 10 && (value shr 16) == 0L) {
            digits.toLongOrNull(16) ?: value
        } else {
            value
        }
        return (major shr 16).toInt()
    }
}