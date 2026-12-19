package com.dvplayer.player

/**
 * Android TV 端的路由覆盖（纯决策，JVM 单测钉住）。
 *
 * 桌面端和手机端保持 [RoutingPolicy] 的规则（DV → mpv 整形）。TV 多两条现实约束：
 * 1. **设备真能输出 DV**（显示端声明 DOLBY_VISION + 平台有能解该片源 profile 的
 *    `video/dolby-vision` 解码器；解码器 profile 未知时退回有任意 DV 解码器）：mpv
 *    的 EGL 路径写不了 DV 元数据，只有 Media3 走 MediaCodec 才能把 DV 交给显示端。
 *    此时 P5 / P8（单层 DV，平台解码器覆盖最广）改交 Media3 直出 DV；P7（双轨）
 *    保持 mpv，BL 按 HDR10 兼容层处理。
 * 2. **老设备 P5 链路 mpv 黑屏**：没有 DV 能力时，P5 交 Media3 只播 BL（丢元数据
 *    可接受——设备本来就没有 DV 显示）。
 * 3. **带代理的源不切 Media3**：Media3 的默认 HttpDataSource 不走代理。
 *
 * P7 / P8 留 mpv：硬解只给 BL（HDR10 兼容层），显示端支持 HDR10 就按 HDR10 直出
 * （见 [HdrOutputPolicy]），否则 SDR 呈现。
 */
object TvRoutePolicy {

    data class Device(
        val dvDisplay: Boolean = false,
        val dvDecoder: Boolean = false,
        /**
         * 平台 DV 解码器覆盖的 profile 集合（[DisplayHdr.dvDecoderProfiles]）；
         * 空集 = 未知，退回「有任意 DV 解码器」的旧口径。
         */
        val dvProfiles: Set<Int> = emptySet(),
    )

    data class Decision(
        val engine: EngineId,
        /**
         * 非降级说明（如 `DV 原盘 → mpv 整形`），播放页「说明」行 / chips 显示；
         * 无特殊说明为 null。
         */
        val note: String?,
        /**
         * 降级说明（如 `DV P5 → SDR（需代理）`），播放页「降级」行 / chips 显示；
         * 没降级为 null。
         */
        val degradation: String? = null,
    )

    fun decide(
        routed: EngineId,
        disc: Boolean,
        dvProfile: Int?,
        hasProxy: Boolean,
        device: Device,
        hdrEnabled: Boolean = true,
    ): Decision {
        if (dvProfile == null) return Decision(routed, null)
        if (disc) return Decision(routed, "DV 原盘 → mpv 整形")
        if (routed != EngineId.MPV) return Decision(routed, null)
        val dvCapable = device.dvDisplay && device.dvDecoder
        // 解码器 profile 未知（空集）按旧口径；已知时该 profile 必须被某个解码器覆盖。
        val dvProfileCovered = device.dvProfiles.isEmpty() || dvProfile in device.dvProfiles
        val dvDirect = dvCapable && dvProfileCovered

        // 1. 设备真能输出 DV 且「HDR 直出」开启：P5 / P8 交 Media3，让平台解码器把
        //    DV 元数据交给显示端。直出不是降级，实际输出（DV P5/P8 直出）由
        //    Media3.outputInfo 回报到规格行，这里不写 note。
        if (!hasProxy && hdrEnabled && dvDirect && (dvProfile == 5 || dvProfile == 8)) {
            return Decision(EngineId.MEDIA3, null)
        }
        // 2. 无 DV 能力时 P5 的 mpv 链路在 TV 上黑屏：改 Media3 只播 BL。
        //    降级文案由 Media3.outputInfo 作为实际输出回报，这里不重复写 note。
        if (!hasProxy && !dvCapable && dvProfile == 5) {
            return Decision(EngineId.MEDIA3, null)
        }
        // 3. P7 / P8 留 mpv：BL 当 HDR10 兼容层（显示端支持 HDR10 且 HDR 直出开启
        //    则直出，否则 SDR）。实际输出由 MpvPlayer.outputInfo 动态回报。
        if (dvProfile == 7 || dvProfile == 8) {
            return Decision(EngineId.MPV, null)
        }
        // 4. P5 带代理（Media3 不走代理）、关闭 HDR 直出或其它 profile：mpv SDR 呈现。
        return Decision(
            EngineId.MPV,
            note = null,
            degradation = if (hasProxy) "DV P$dvProfile → SDR（需代理）" else null,
        )
    }
}
