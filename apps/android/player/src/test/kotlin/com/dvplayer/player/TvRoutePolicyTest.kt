package com.dvplayer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** TV 端 DV 路由覆盖：真 DV 设备直出、P5 降级、P7 / P8 留 mpv、代理不切 Media3。 */
class TvRoutePolicyTest {

    private val noDv = TvRoutePolicy.Device()
    private val dvDevice = TvRoutePolicy.Device(dvDisplay = true, dvDecoder = true)

    private fun decide(
        routed: EngineId = EngineId.MPV,
        disc: Boolean = false,
        dvProfile: Int? = null,
        hasProxy: Boolean = false,
        device: TvRoutePolicy.Device = noDv,
        hdrEnabled: Boolean = true,
    ) = TvRoutePolicy.decide(routed, disc, dvProfile, hasProxy, device, hdrEnabled)

    @Test
    fun `非 DV 不动路由`() {
        val d = decide(routed = EngineId.MEDIA3, device = dvDevice)
        assertEquals(EngineId.MEDIA3, d.engine)
        assertNull(d.note)
    }

    @Test
    fun `真 DV 设备 P5 P8 改交 Media3 直出`() {
        val p5 = decide(dvProfile = 5, device = dvDevice)
        assertEquals(EngineId.MEDIA3, p5.engine)
        // 直出不是降级：note 留空，实际输出由 Media3.outputInfo 回报（DV P5 直出）。
        assertNull(p5.note)

        val p8 = decide(dvProfile = 8, device = dvDevice)
        assertEquals(EngineId.MEDIA3, p8.engine)
        assertNull(p8.note)
    }

    @Test
    fun `只有显示端或只有解码器都不算真 DV 设备`() {
        val displayOnly = decide(dvProfile = 8, device = TvRoutePolicy.Device(dvDisplay = true))
        assertEquals(EngineId.MPV, displayOnly.engine)

        val decoderOnly = decide(dvProfile = 8, device = TvRoutePolicy.Device(dvDecoder = true))
        assertEquals(EngineId.MPV, decoderOnly.engine)
    }

    @Test
    fun `解码器不覆盖片源 profile 时不算该 profile 的真 DV 设备`() {
        // 只有 P5 解码器的设备收到 P8：不算 P8 直出，留 mpv。
        val p5Only = TvRoutePolicy.Device(dvDisplay = true, dvDecoder = true, dvProfiles = setOf(5))
        val p8 = decide(dvProfile = 8, device = p5Only)
        assertEquals(EngineId.MPV, p8.engine)
        assertNull(p8.note)

        // 只有 P8 解码器的设备收到 P5：不算 P5 直出；P5 在 TV 上留 mpv SDR 呈现。
        val p8Only = TvRoutePolicy.Device(dvDisplay = true, dvDecoder = true, dvProfiles = setOf(8))
        val p5 = decide(dvProfile = 5, device = p8Only)
        assertEquals(EngineId.MPV, p5.engine)
        assertNull(p5.note)

        // 覆盖 P5 / P8 的设备照常直出。
        val both = TvRoutePolicy.Device(dvDisplay = true, dvDecoder = true, dvProfiles = setOf(5, 8))
        assertEquals(EngineId.MEDIA3, decide(dvProfile = 5, device = both).engine)
        assertEquals(EngineId.MEDIA3, decide(dvProfile = 8, device = both).engine)
    }

    @Test
    fun `解码器 profile 未知时退回任意 DV 解码器口径`() {
        val unknown = TvRoutePolicy.Device(dvDisplay = true, dvDecoder = true, dvProfiles = emptySet())
        assertEquals(EngineId.MEDIA3, decide(dvProfile = 5, device = unknown).engine)
        assertEquals(EngineId.MEDIA3, decide(dvProfile = 8, device = unknown).engine)
    }

    @Test
    fun `无 DV 能力时 P5 仍降级 Media3 只播 BL`() {
        val d = decide(dvProfile = 5)
        assertEquals(EngineId.MEDIA3, d.engine)
        // 降级文案由 Media3.outputInfo 回报，路由不再重复写 note。
        assertNull(d.note)
    }

    @Test
    fun `关闭 HDR 直出时真 DV 设备也不走 Media3 直出`() {
        val p5 = decide(dvProfile = 5, device = dvDevice, hdrEnabled = false)
        assertEquals(EngineId.MPV, p5.engine)
        assertNull(p5.note)

        val p8 = decide(dvProfile = 8, device = dvDevice, hdrEnabled = false)
        assertEquals(EngineId.MPV, p8.engine)
        assertNull(p8.note)
    }

    @Test
    fun `P7 始终留 mpv`() {
        val d = decide(dvProfile = 7, device = dvDevice)
        assertEquals(EngineId.MPV, d.engine)
        assertNull(d.note)
    }

    @Test
    fun `带代理的源不切 Media3`() {
        val p5 = decide(dvProfile = 5, hasProxy = true, device = dvDevice)
        assertEquals(EngineId.MPV, p5.engine)
        assertEquals("DV P5 → SDR（需代理）", p5.degradation)
        assertNull(p5.note)

        val p8 = decide(dvProfile = 8, hasProxy = true, device = dvDevice)
        assertEquals(EngineId.MPV, p8.engine)
        assertNull(p8.note)
        assertNull(p8.degradation)
    }

    @Test
    fun `原盘 DV 留 mpv 且是说明不是降级`() {
        val d = decide(disc = true, dvProfile = 8, device = dvDevice)
        assertEquals(EngineId.MPV, d.engine)
        assertNull(d.degradation)
        assertEquals("DV 原盘 → mpv 整形", d.note)
    }
}
