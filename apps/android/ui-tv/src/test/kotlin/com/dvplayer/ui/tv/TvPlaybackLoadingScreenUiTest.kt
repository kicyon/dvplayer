package com.dvplayer.ui.tv

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.dvplayer.design.DvTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 切集时 TV 加载壳顶栏标题的显示路径回归：切集意图一确定（旧会话即关、加载壳
 * 立即顶上来），顶栏就该摆现拼的新集标题（episodeSwitchTopBarTitle 的产出），
 * 而不是空着等新集 load 完成；拼不出时维持无标题壳。
 *
 * 标题怎么拼（季 / 集号 / 集名的降级、占位过滤）是纯逻辑，钉在
 * TvPlaybackActivityTest 的 episodeSwitchTopBarTitle 用例；这里钉显示路径：
 * [TvPlaybackLoadingScreen] 把传入标题原样摆进顶栏，null 就不摆。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvPlaybackLoadingScreenUiTest {

    @get:Rule
    val compose = createComposeRule()

    private fun render(title: String?) {
        compose.setContent {
            DvTheme(darkTheme = true) {
                TvPlaybackLoadingScreen(title = title)
            }
        }
        // 加载胶囊是循环动画：先推进几帧让组合收敛，再断言。
        repeat(5) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    @Test
    fun `切集加载壳顶栏显示新集标题`() {
        // 切到第 2 集时加载壳拿到的标题（episodeSwitchTopBarTitle 的产出）。
        render("泪雨王国（第1季 第2集 决斗：复仇）")
        compose.onNodeWithText("泪雨王国（第1季 第2集 决斗：复仇）").assertExists()
    }

    @Test
    fun `无标题时维持无标题壳`() {
        // 首次打开 / 拼不出：顶栏不摆标题，只有加载胶囊。
        render(null)
        compose.onNodeWithText("正在加载…").assertExists()
    }

    /**
     * 观感留证：设 `DV_EVIDENCE_DIR` 才落盘，常规测试跑静默跳过
     * （与 DetailSkeletonUiTest 同一约定）。切集加载壳顶栏摆新集名的整屏截图。
     */
    @Test
    fun `dump switching loading png for evidence when env set`() {
        val dir = System.getenv("DV_EVIDENCE_DIR") ?: return
        var root: android.view.View? = null
        compose.setContent {
            val v = androidx.compose.ui.platform.LocalView.current
            androidx.compose.runtime.LaunchedEffect(v) { root = v }
            DvTheme(darkTheme = true) {
                TvPlaybackLoadingScreen(title = "泪雨王国（第1季 第2集 决斗：复仇）")
            }
        }
        repeat(5) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
        val view = root ?: error("root view not captured")
        val image = android.graphics.Bitmap.createBitmap(
            view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888,
        )
        view.draw(android.graphics.Canvas(image))
        java.io.File(dir, "02-tv-loading-switch-title.png").outputStream().use {
            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}