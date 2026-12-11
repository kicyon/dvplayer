package com.dvplayer.ui.phone.screens

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * hero 视差进度：只由「第一项可见性 + 滚动偏移」决定，不依赖 Compose。
 *
 * 这些用例锁住三件事：顶部是 0、滚满一项是 1、滚过第一项后恒为 1
 * （否则视差会在列表第二屏突然回落）。
 */
class HeroScrollProgressTest {

    @Test
    fun topOfListHasNoProgress() {
        assertEquals(0f, heroScrollProgress(0, 0, 800f), 0.0001f)
    }

    @Test
    fun halfScrolledIsHalfway() {
        assertEquals(0.5f, heroScrollProgress(0, 400, 800f), 0.0001f)
    }

    @Test
    fun pastTheHeroIsClampedToOne() {
        assertEquals(1f, heroScrollProgress(0, 2000, 800f), 0.0001f)
    }

    @Test
    fun secondItemIsAlwaysFullyScrolled() {
        assertEquals(1f, heroScrollProgress(2, 0, 800f), 0.0001f)
    }

    @Test
    fun zeroHeightDoesNotDivideByZero() {
        assertEquals(1f, heroScrollProgress(0, 120, 0f), 0.0001f)
    }
}
