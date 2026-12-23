package com.dvplayer.ui.phone.player

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalView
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
 * 切集时加载壳顶栏标题的显示路径回归：切集意图一确定（旧会话即关、加载壳
 * 立即顶上来），顶栏就该显示现拼的新集名，而不是一直顶着起播时的旧集标题。
 *
 * 标题怎么拼（剧名 + 集标签、占位过滤、拼不出的兜底）是纯逻辑，钉在
 * PlayerUiModelFactoryTest 的 episodeSwitchTitle 用例；这里钉显示路径：
 * [PlayerLoadingScreen] 把传入标题原样摆进顶栏，没有标题才退「正在播放」。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class PlayerLoadingScreenUiTest {

    @get:Rule
    val compose = createComposeRule()

    private fun render(title: String?) {
        compose.setContent {
            DvTheme(darkTheme = true) {
                PlayerLoadingScreen(
                    title = title,
                    onBack = {},
                )
            }
        }
        // 加载胶囊是循环动画：先推进几帧让组合收敛，再断言。
        repeat(5) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    @Test
    fun `切集加载壳顶栏显示新集标题`() {
        // 切到第 2 集时加载壳拿到的标题（episodeSwitchTitle 的产出）。
        render("漫长的季节  第 2 集")
        compose.onNodeWithText("漫长的季节  第 2 集").assertExists()
    }

    @Test
    fun `无标题时顶栏退正在播放`() {
        // 首次打开还没拿到标题（initialTitle 为空）：兜底文案照旧。
        render(null)
        compose.onNodeWithText("正在播放").assertExists()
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
            val v = LocalView.current
            LaunchedEffect(v) { root = v }
            DvTheme(darkTheme = true) {
                PlayerLoadingScreen(
                    title = "漫长的季节  第 2 集",
                    onBack = {},
                )
            }
        }
        repeat(5) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
        val view = root ?: error("root view not captured")
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(image))
        java.io.File(dir, "01-phone-loading-switch-title.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}