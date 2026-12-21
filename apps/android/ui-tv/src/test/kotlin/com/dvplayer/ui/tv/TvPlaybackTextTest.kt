package com.dvplayer.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 黑屏解释层文案单测：按真实片源信息组织，不硬编码片种、不断言没证实的原因。
 *
 * 回归钉：旧文案写死「Dolby Vision P5 4K 碟：这台设备的解码器显示不了画面」——
 * 真盒验证时片源是 HDR10 非 DV（文案与片源不符），且设备软解 4K 实际出画
 * （「解码器显示不了画面」与事实不符）。
 */
class TvPlaybackTextTest {

    private val dvSpec = TvSpec(
        kernel = "MPV",
        resolution = "3840×2160",
        frameRate = "23.976fps",
        dynamicRange = "Dolby Vision",
        note = null,
    )
    private val hdr10Spec = TvSpec(
        kernel = "MPV",
        resolution = "3840×2160",
        frameRate = "23.976fps",
        dynamicRange = null,
        note = null,
    )

    @Test
    fun `非 DV 片源不写 Dolby Vision`() {
        val text = noVideoExplanation(hdr10Spec, "hevc")
        assertFalse("非 DV 片源不得写成 Dolby Vision", text.contains("Dolby Vision"))
        assertTrue("要带真实编码", text.contains("hevc"))
        assertTrue("要带真实分辨率", text.contains("3840×2160"))
    }

    @Test
    fun `DV 片源点明 Dolby Vision`() {
        val text = noVideoExplanation(dvSpec, "hevc")
        assertTrue("DV 片源要说明是 Dolby Vision", text.contains("Dolby Vision"))
        assertTrue(text.contains("hevc"))
    }

    @Test
    fun `实际输出标签带 DV 也点明 Dolby Vision`() {
        // 播放页现在展示内核实际输出标签（如 DV P5 → SDR / DV P8 → HDR10）。
        for (label in listOf("DV P5 → SDR", "DV P8 → HDR10", "DV P8 → SDR")) {
            val spec = TvSpec(kernel = "MPV", resolution = null, dynamicRange = label, note = null)
            val text = noVideoExplanation(spec, "hevc")
            assertTrue("$label 要按 DV 片源解释", text.contains("Dolby Vision"))
        }
        val hdr = TvSpec(kernel = "MPV", resolution = null, dynamicRange = "HDR10 → SDR", note = null)
        assertFalse(noVideoExplanation(hdr, "hevc").contains("Dolby Vision"))
    }

    @Test
    fun `不断言解码器显示不了画面`() {
        // 旧文案的归因断言：没证实就不说。noVideo 只表示「视频没出」。
        assertFalse(noVideoExplanation(dvSpec, "hevc").contains("解码器显示不了画面"))
        assertFalse(noVideoExplanation(hdr10Spec, "hevc").contains("解码器显示不了画面"))
        assertFalse(noVideoExplanation(null, null).contains("解码器显示不了画面"))
    }

    @Test
    fun `不硬编码 Dolby Vision P5 碟`() {
        // 旧文案写死「Dolby Vision P5 4K 碟」：任何片源下都不得再出现该硬编码。
        assertFalse(noVideoExplanation(dvSpec, "hevc").contains("Dolby Vision P5"))
        assertFalse(noVideoExplanation(hdr10Spec, "hevc").contains("Dolby Vision P5"))
        assertFalse(noVideoExplanation(null, null).contains("Dolby Vision P5"))
    }

    @Test
    fun `片源信息拿不到时退通用文案`() {
        val text = noVideoExplanation(null, null)
        assertTrue("至少要说明没出画面", text.contains("没有出画面"))
        assertFalse("没有信息时不挂空括号", text.contains("（）"))
    }

    @Test
    fun `空白编码与分辨率不占位`() {
        val text = noVideoExplanation(TvSpec(kernel = "MPV", resolution = "  ", dynamicRange = null, note = null), "  ")
        assertFalse(text.contains("（"))
        assertTrue(text.contains("没有出画面"))
    }

    // ------------------------------------------------------------ 底部规格 chips

    @Test
    fun `chips 一项一签且路由长文案不占位`() {
        // 规格行口径：分辨率与帧率分开、内核直接显 MPV + 软解/硬解；
        // 路由长文案（note）不进 chips，内核只出现一次。
        val spec = TvSpec(
            kernel = "MPV",
            decode = "硬解",
            container = "MKV",
            resolution = "1920×1080",
            frameRate = "23.98fps",
            dynamicRange = "SDR",
            note = "MKV → mpv 硬解（seek 可靠）· 正在以软件解码重试…",
        )
        val pills = specPillTexts(spec, "h264")
        assertEquals(
            listOf("MPV", "硬解", "MKV", "h264", "1920×1080", "23.98fps", "SDR"),
            pills,
        )
        // 去重：路由文案里的内核名 / seek 细节不再上 chips。
        assertEquals(1, pills.count { it.contains("MPV", ignoreCase = true) })
        assertTrue(pills.none { it.contains("seek") || it.contains("重试") })
    }

    @Test
    fun `chips 拿不到的字段不占位`() {
        assertEquals(emptyList<String>(), specPillTexts(null, null))
        // 只有内核与编码：其余全缺。
        assertEquals(
            listOf("Media3", "hev1"),
            specPillTexts(TvSpec(kernel = "Media3", resolution = null, dynamicRange = null), "hev1"),
        )
        // 空白字段不占位。
        assertEquals(
            listOf("MPV"),
            specPillTexts(TvSpec(kernel = "MPV", resolution = "  ", dynamicRange = null), "  "),
        )
    }

    @Test
    fun `chips 降级原因保留在末位`() {
        val spec = TvSpec(
            kernel = "MPV",
            decode = "软解",
            resolution = "1280×720",
            dynamicRange = null,
            degradation = "h264 无平台硬解 → mpv 软解",
        )
        assertEquals(
            listOf("MPV", "软解", "h264", "1280×720", "h264 无平台硬解 → mpv 软解"),
            specPillTexts(spec, "h264"),
        )
    }

    // ------------------------------------------------------------ 进度条时钟

    @Test
    fun `clockLabel 不到一小时按两位分秒报`() {
        assertEquals("00:00", clockLabel(0))
        assertEquals("00:59", clockLabel(59_000))
        assertEquals("01:05", clockLabel(65_000))
        assertEquals("59:59", clockLabel(3_599_000))
    }

    @Test
    fun `clockLabel 过一小时按小时加两位分秒报`() {
        assertEquals("1:00:00", clockLabel(3_600_000))
        assertEquals("1:01:01", clockLabel(3_661_000))
        assertEquals("9:59:59", clockLabel(35_999_000))
        assertEquals("100:00:00", clockLabel(360_000_000))
    }

    @Test
    fun `clockLabel 不足一秒与负值按现口径钉住`() {
        // 不足一秒截断为 00:00；负值（理论上不出现）按整数除法的原样格式化。
        assertEquals("00:00", clockLabel(999))
        assertEquals("00:-1", clockLabel(-1_000))
    }
}