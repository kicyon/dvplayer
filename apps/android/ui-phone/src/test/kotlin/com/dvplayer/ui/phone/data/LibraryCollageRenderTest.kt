package com.dvplayer.ui.phone.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 17 款媒体库封面的像素级渲染回归。
 *
 * 原 instrumentation 版本在 src/androidTest（需要设备，进不了 CI），5de5070 修复
 * 「取色通道」bug 时补的纯色通道断言是它的唯一防线。这里原样搬进 JVM 单测：
 * 断言逐行一致，android.graphics 由 Robolectric 的 native runtime 提供真实实现，
 * 随 :ui-phone:testDebugUnitTest 在每个 PR 的 CI 上执行。
 *
 * 两点必须显式声明：
 * - GraphicsMode.NATIVE：Robolectric 默认还是 LEGACY 阴影模式，Canvas 绘制是
 *   空操作、getPixel 拿不到真像素，通道断言会失真；
 * - sdk = [35]：模拟 SDK 36+ 需要 Java 21，本项目是 JDK 17。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class LibraryCollageRenderTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private fun art(width: Int, height: Int, color: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            Canvas(it).drawColor(color)
        }

    private fun render(posters: Int, backdrops: Int, style: LibraryCollageStyle): Bitmap? {
        val posterList = (0 until posters).map {
            art(120, 180, Color.rgb(40 + it * 8, 70, 120 - it * 3))
        }
        val backdropList = (0 until backdrops).map {
            art(240, 135, Color.rgb(120, 40 + it * 6, 40))
        }
        return LibraryCollage.composeBitmaps(
            context, posterList, backdropList, "动漫·哆啦A梦", style,
        )
    }

    @Test
    fun dominantColorsKeepRedGreenBlueChannelOrder() {
        for ((color, name) in listOf(
            Color.RED to "red", Color.GREEN to "green", Color.BLUE to "blue",
        )) {
            val posters = (0 until 9).map { art(120, 180, color) }
            val bitmap = LibraryCollage.composeBitmaps(
                context, posters, emptyList(), "电影", LibraryCollageStyle.Slice,
            )
            assertNotNull("$name poster", bitmap)
            // 左上色板区域，避开标题和海报墙。
            val pixel = bitmap!!.getPixel(40, 30)
            val r = Color.red(pixel)
            val g = Color.green(pixel)
            val b = Color.blue(pixel)
            when (name) {
                "red" -> assertTrue("red: $r/$g/$b", r > g && r > b)
                "green" -> assertTrue("green: $r/$g/$b", g > r && g > b)
                else -> assertTrue("blue: $r/$g/$b", b > r && b > g)
            }
            bitmap.recycle()
        }
    }

    @Test
    fun everyStyleSurvivesEmptySingleFewAndEnoughArtwork() {
        for (style in LibraryCollageStyle.entries) {
            assertNull("empty ${style.storedValue}",
                LibraryCollage.composeBitmaps(context, emptyList(), emptyList(), "空", style))
            for ((posters, backdrops) in listOf(1 to 0, 3 to 3, 24 to 24)) {
                val bitmap = render(posters, backdrops, style)
                assertNotNull("${style.storedValue} $posters/$backdrops", bitmap)
                assertEquals(600, bitmap!!.width)
                assertEquals(300, bitmap.height)
                bitmap.recycle()
            }
        }
    }
}