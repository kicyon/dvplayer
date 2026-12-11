package com.dvplayer.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 图片解码的纯逻辑：采样因子和缓存键。
 *
 * 真正的解码要 Android 的 `BitmapFactory`，设备上才跑得起来；这里只盯最容易
 * 写错的算术和键拼接（写错会悄悄解太小变糊，或让大图小图互相挤掉）。
 */
class ImageDecodeTest {

    @Test
    fun `采样因子取能覆盖显示宽度的最小值`() {
        // 1000 px 的图给 166 px 的卡：/4 = 250 仍够，/8 = 125 不够。
        assertEquals(4, imageSampleSize(1000, 166))
        // 刚好等于目标：不再降采样。
        assertEquals(1, imageSampleSize(166, 166))
        // 2000 px 的图给 720 px 的 hero：/2 = 1000 够，/4 = 500 不够。
        assertEquals(2, imageSampleSize(2000, 720))
    }

    @Test
    fun `宽度无效时不做采样`() {
        assertEquals(1, imageSampleSize(0, 300))
        assertEquals(1, imageSampleSize(-1, 300))
        assertEquals(1, imageSampleSize(1000, 0))
    }

    @Test
    fun `缓存键按目标宽度分开`() {
        assertEquals("poster.webp", imageCacheKey("poster.webp", 0))
        assertEquals("poster.webp@166", imageCacheKey("poster.webp", 166))
        assertEquals("hero.webp@720", imageCacheKey("hero.webp", 720))
    }
}
