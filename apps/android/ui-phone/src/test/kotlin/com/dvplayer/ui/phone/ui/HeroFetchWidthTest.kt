package com.dvplayer.ui.phone.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Hero / 详情背景取图宽度口径：2 倍显示宽、上限 1600（与桌面端 hero /
 * 详情背景一致）。上限只约束服务端缩放参数与解码采样，合成输出另有内部上限。
 */
class HeroFetchWidthTest {
    @Test
    fun heroFetchWidthIsTwiceDisplayWidthCappedAt1600() {
        assertEquals(800, heroFetchWidthPx(400))
        assertEquals(1440, heroFetchWidthPx(720))
        assertEquals("超过上限就封在 1600", 1600, heroFetchWidthPx(900))
        assertEquals(1600, heroFetchWidthPx(2000))
    }
}