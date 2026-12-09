package com.dvplayer.ui.phone.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryCollageRenderTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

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
