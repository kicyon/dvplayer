package com.dvplayer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 播放页解码指示更新（[DecodeIndicator]）的规则测试。
 *
 * 回归背景：旧实现只读一次就锁存，DV P5 补判起播后把硬解切成软解时，规格行
 * 仍显示 HW，与实际解码相反。现在指示跟随内核报出的解码方式。
 */
class DecodeIndicatorTest {

    @Test
    fun `首次报出即写入`() {
        assertEquals(true, DecodeIndicator.updated(null, true))
        assertEquals(false, DecodeIndicator.updated(null, false))
    }

    @Test
    fun `报不出时保持原值不闪没`() {
        // 解码器还没起 / 视频链重建中（hwdec-current 为空）：保持上一个值。
        assertEquals(true, DecodeIndicator.updated(true, null))
        assertEquals(false, DecodeIndicator.updated(false, null))
        assertNull(DecodeIndicator.updated(null, null))
    }

    @Test
    fun `值未变时原样返回`() {
        assertEquals(true, DecodeIndicator.updated(true, true))
        assertEquals(false, DecodeIndicator.updated(false, false))
    }

    @Test
    fun `补判把硬解切成软解时指示跟上`() {
        assertEquals(false, DecodeIndicator.updated(true, false))
    }

    @Test
    fun `软解切回硬解时指示跟上`() {
        assertEquals(true, DecodeIndicator.updated(false, true))
    }
}