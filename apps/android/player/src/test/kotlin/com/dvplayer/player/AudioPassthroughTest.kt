package com.dvplayer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 音频直通：mpv `audio-spdif` 取值与设备能力交集 / 回落口径。 */
class AudioPassthroughTest {

    @Test
    fun `关闭直通返回空串`() {
        assertEquals("", AudioPassthrough.mpvSpdif(setOf("ac3", "eac3", "truehd"), enabled = false))
    }

    @Test
    fun `设备声明了编码时只直通它支持的那些`() {
        assertEquals(
            "ac3,eac3",
            AudioPassthrough.mpvSpdif(setOf("ac3", "eac3", "pcm_16"), enabled = true),
        )
        assertEquals(
            "dts,dts-hd,truehd",
            AudioPassthrough.mpvSpdif(setOf("dts", "dts_hd", "truehd"), enabled = true),
        )
    }

    @Test
    fun `EAC3 JOC 走 EAC3 直通且不重复`() {
        assertEquals(
            "eac3",
            AudioPassthrough.mpvSpdif(setOf("eac3", "eac3_joc"), enabled = true),
        )
    }

    @Test
    fun `设备没声明任何直通编码时全量尝试`() {
        // 部分盒子 / 电视不报 encodings：交给 mpv / audiotrack 协商，不支持自动回落解码。
        assertEquals(
            "ac3,eac3,dts,dts-hd,truehd",
            AudioPassthrough.mpvSpdif(emptySet(), enabled = true),
        )
        assertEquals(
            "ac3,eac3,dts,dts-hd,truehd",
            AudioPassthrough.mpvSpdif(setOf("pcm_16", "pcm_float"), enabled = true),
        )
    }

    @Test
    fun `展示名只列设备声明的直通编码`() {
        assertEquals(
            listOf("AC3", "EAC3", "DTS-HD"),
            AudioPassthrough.declaredLabels(setOf("ac3", "eac3_joc", "dts_hd", "pcm_16")),
        )
        assertTrue(AudioPassthrough.declaredLabels(emptySet()).isEmpty())
    }

    @Test
    fun `展示名映射`() {
        assertEquals("AC3", AudioPassthrough.prettyCodec("ac3"))
        assertEquals("EAC3", AudioPassthrough.prettyCodec("eac3"))
        assertEquals("DTS-HD", AudioPassthrough.prettyCodec("dtshd"))
        assertEquals("TrueHD", AudioPassthrough.prettyCodec("truehd"))
    }
}
