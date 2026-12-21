package com.dvplayer.player

import org.junit.Assert.assertEquals
import org.junit.Test

/** GL ES 版本串解析（[GlesProbe] 的 GL3 判定输入）。 */
class GlesProbeTest {

    @Test
    fun `主版本号解析覆盖点分串 0x 前缀 十进制与裸十六进制`() {
        // tv4k 实测：deviceConfigurationInfo.glEsVersion 是点分串。
        assertEquals(3, GlesProbe.glEsMajor("3.1"))
        assertEquals(3, GlesProbe.glEsMajor("3.0"))
        assertEquals(2, GlesProbe.glEsMajor("2.0"))
        assertEquals(3, GlesProbe.glEsMajor("0x30001"))
        assertEquals(3, GlesProbe.glEsMajor("0x30000"))
        assertEquals(3, GlesProbe.glEsMajor("196609"))
        // 裸十六进制串（无 0x 前缀）十进制解析主版本为 0 时按十六进制兜底。
        assertEquals(3, GlesProbe.glEsMajor("30001"))
        assertEquals(2, GlesProbe.glEsMajor("0x20000"))
    }

    @Test
    fun `解析失败按不支持 GL3`() {
        assertEquals(0, GlesProbe.glEsMajor(null))
        assertEquals(0, GlesProbe.glEsMajor(""))
        assertEquals(0, GlesProbe.glEsMajor("   "))
        assertEquals(0, GlesProbe.glEsMajor("garbage"))
    }
}