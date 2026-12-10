package com.dvplayer.ui.phone.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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

    @Test
    fun failedComposeMustNotLeakSharedPaintStateIntoNextCompose() {
        // 共享 coverPaint / linePaint 是 object 级单例：某次合成在「临时改 Paint →
        // 复位」窗口里抛异常，残留会顺着单例活到下一次合成（封面整体半透明）。
        // 注入点：已回收的 backdrop 在 drawComicPanels 的 alpha=51 窗口里让
        // drawBitmap 抛 RuntimeException（NATIVE 模式下真实行为）。
        assertEquals(255, sharedCoverPaint().alpha)
        val posters = listOf(art(120, 180, Color.rgb(40, 70, 120)))
        val baseline = LibraryCollage.composeBitmaps(
            context, posters, emptyList(), "电影", LibraryCollageStyle.Slice)
        assertNotNull(baseline)

        val broken = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        broken.recycle()
        assertThrows(Exception::class.java) {
            LibraryCollage.composeBitmaps(
                context, posters, listOf(broken), "漫画", LibraryCollageStyle.ComicPanels)
        }

        // 直接钉不变量：异常后共享 Paint 必须复位。
        assertEquals(255, sharedCoverPaint().alpha)
        assertNull(sharedLinePaint().maskFilter)
        // 端到端：下一次 Slice 与污染前基线逐像素一致（有残留则封面半透明、必然不同）。
        val afterFailure = LibraryCollage.composeBitmaps(
            context, posters, emptyList(), "电影", LibraryCollageStyle.Slice)
        assertNotNull(afterFailure)
        assertArrayEquals(baseline!!.allPixels(), afterFailure!!.allPixels())
        baseline.recycle()
        afterFailure.recycle()
    }

    @Test
    fun titlesWithGlyphsMissingFromBundledFontStillCompose() {
        // 得意黑（9440 字形）不含 CJK 扩展 A 等生僻字；Android 端没有显式缺字
        // 回退实现，依赖平台隐式字体替换。钉住现状：缺字标题照常出图、不崩。
        // 选 BMP 内字符（U+3400），避免与逐字绘制拆代理对的问题（另行记录）纠缠。
        val rare = "㐀影院"
        for (style in listOf(
            LibraryCollageStyle.Slice,
            LibraryCollageStyle.TripleScreen,
            LibraryCollageStyle.ComicPanels,
        )) {
            val bitmap = LibraryCollage.composeBitmaps(
                context, listOf(art(120, 180, Color.rgb(40, 70, 120))), emptyList(),
                rare, style,
            )
            assertNotNull("${style.storedValue} rare glyph", bitmap)
            assertEquals(600, bitmap!!.width)
            assertEquals(300, bitmap.height)
            bitmap.recycle()
        }
    }

    private fun sharedCoverPaint(): Paint =
        LibraryCollage::class.java.getDeclaredField("coverPaint")
            .apply { isAccessible = true }
            .get(LibraryCollage) as Paint

    private fun sharedLinePaint(): Paint =
        LibraryCollage::class.java.getDeclaredField("linePaint")
            .apply { isAccessible = true }
            .get(LibraryCollage) as Paint

    private fun Bitmap.allPixels(): IntArray {
        val pixels = IntArray(width * height)
        getPixels(pixels, 0, width, 0, 0, width, height)
        return pixels
    }
}