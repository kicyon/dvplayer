package com.dvplayer.ui.phone.player

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.dvplayer.core.DanmakuSettings
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.danmaku.DanmakuAss
import com.dvplayer.ui.phone.danmaku.DanmakuComment
import com.dvplayer.ui.phone.danmaku.DanmakuMatchStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 弹幕字号的渲染口径回归：基准 29 → 38（≈屏高 3.5%）后，覆盖层按
 * 「脚本字号 × 内容高 / 1080」实际画出来的墨迹高度必须跟着变。
 *
 * 横屏真机坐标注入不可靠（多次披露），字号观感以这里的 Robolectric
 * 像素断言为准：同一套 Compose 代码路径渲染进位图，量白色填充墨迹的
 * 包围盒高度，和字面 em 高比对。上限方案走「脚本上限 54 → 58、面板
 * 上限 36 → 39px」，滑块 70–150% 两端不触限（映射边界见 DanmakuAssTest）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class DanmakuFontSizeUiTest {

    @get:Rule
    val compose = createComposeRule()

    private class Rendered(val image: Bitmap, val density: Float)

    /** 起播 1 秒处画一条默认白色滚动弹幕，把组合根 View 画进位图。 */
    private fun renderOverlay(fontPercent: Int): Rendered {
        var root: android.view.View? = null
        compose.setContent {
            val v = LocalView.current
            LaunchedEffect(v) { root = v }
            DvTheme(darkTheme = true) {
                Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                    DanmakuOverlay(
                        plan = DanmakuAss.plan(
                            listOf(
                                DanmakuComment(
                                    time = 0.0,
                                    mode = 1,
                                    size = 0,
                                    color = 0xFFFFFF,
                                    text = "弹幕字号测试",
                                ),
                            ),
                            DanmakuSettings(areaPercent = 100, fontPercent = fontPercent),
                        ),
                        positionMs = 1_000,
                        paused = true,
                        contentWidth = 1280.dp,
                        contentHeight = 720.dp,
                    )
                }
            }
        }
        compose.waitForIdle()
        val view = root ?: error("root view not captured")
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(image))
        return Rendered(image, view.resources.displayMetrics.density)
    }

    /** 白色填充墨迹（弹幕填充色）的包围盒高度；黑色描边不计。无墨迹返回 0。 */
    private fun fillInkHeight(image: Bitmap): Int {
        var min = Int.MAX_VALUE
        var max = Int.MIN_VALUE
        for (y in 0 until image.height) {
            for (x in 0 until image.width) {
                val c = image.getPixel(x, y)
                if ((c ushr 24) >= 128 &&
                    (c shr 16 and 0xFF) >= 200 &&
                    (c shr 8 and 0xFF) >= 200 &&
                    (c and 0xFF) >= 200
                ) {
                    if (y < min) min = y
                    if (y > max) max = y
                }
            }
        }
        return if (max < min) 0 else max - min + 1
    }

    /**
     * 墨迹高度落在字面 em 的 0.72–1.10 倍内：中文字形墨迹约占 em 的
     * 0.75–0.95（无 CJK 字体时的豆腐块也在此区间）。em 按字面基准算而
     * 非读运行时常量——基准回退到 29 时墨迹会掉出带外，能被这里拦住。
     */
    private fun assertInkFits(rendered: Rendered, script: Int, tag: String) {
        val emPx = script * (720f * rendered.density) / DanmakuAss.HEIGHT
        val ink = fillInkHeight(rendered.image)
        println("danmaku-font $tag: density=${rendered.density} em=$emPx ink=$ink")
        assertTrue(
            "[$tag] 墨迹高度 $ink 不在 em($emPx) 的 0.72–1.10 倍内",
            ink >= emPx * 0.72 && ink <= emPx * 1.10,
        )
        exportEvidence(rendered.image, "danmaku-font-$tag.png")
    }

    @Test
    fun `默认100%字号渲染墨迹贴合基准38`() {
        // 映射本身先钉死（DanmakuAssTest 同口径），再看渲染。
        assertEquals(38, DanmakuAss.scriptSize(100))
        assertInkFits(renderOverlay(100), 38, "100")
    }

    @Test
    fun `70%字号渲染墨迹贴合脚本27不触下限`() {
        assertEquals(27, DanmakuAss.scriptSize(70))
        assertInkFits(renderOverlay(70), 27, "70")
    }

    @Test
    fun `150%字号渲染墨迹贴合脚本57不触上限`() {
        assertEquals(57, DanmakuAss.scriptSize(150))
        assertInkFits(renderOverlay(150), 57, "150")
    }

    @Test
    fun `弹幕面板状态条透明展示匹配到的作品与集`() {
        val status = DanmakuMatchStatus.text("弹弹play", "一路迎光", "20261220期", 123)
        var root: android.view.View? = null
        compose.setContent {
            val v = LocalView.current
            LaunchedEffect(v) { root = v }
            DvTheme(darkTheme = true) {
                PlayerDanmakuMenu(
                    settings = DanmakuSettings(enabled = true),
                    itemEnabled = true,
                    available = true,
                    status = status,
                    searching = false,
                    searchResults = emptyList(),
                    searchError = null,
                    searchTitle = "一路迎光",
                    searchEpisode = 2,
                    onToggle = {},
                    onChange = {},
                    onSearch = { _, _, _ -> },
                    onPickResult = {},
                    onImport = {},
                    backdrop = null,
                )
            }
        }
        compose.waitForIdle()
        // 匹配到的作品 + 集标题 + 条数都进状态条（错配可被用户一眼看见）。
        compose.onNodeWithText(status).assertExists()
        val view = root
        if (view != null) {
            val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(image))
            exportEvidence(image, "danmaku-panel-status.png")
        }
    }

    private fun exportEvidence(image: Bitmap, name: String) {
        val dir = System.getenv("DV_EVIDENCE_DIR") ?: return
        java.io.File(dir).mkdirs()
        java.io.File(dir, name).outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}