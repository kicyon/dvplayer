package com.dvplayer.ui.tv

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.dvplayer.data.TvKeyboardMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 系统键盘输入区与键盘模式口径：
 * - 纯口径：两值标签、「用系统键盘」的判定（选了且设备有可用 IME）；
 * - [TvImeInput] 本体：占位回显、「完成」按钮回调、输入落值
 *  （Robolectric 下 IME 拉不起真键盘，只钉控件契约；真键盘链路在
 *  tv4k 模拟器实跑验证）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvImeInputTest : TvScreenTestBase() {

    // ------------------------------------------------------------ 纯口径

    @Test
    fun `mode labels`() {
        assertEquals("屏幕键盘", tvKeyboardModeLabel(TvKeyboardMode.Screen))
        assertEquals("系统键盘", tvKeyboardModeLabel(TvKeyboardMode.System))
    }

    @Test
    fun `system keyboard is used only when chosen and an ime is available`() {
        // 屏幕键盘档：有没有 IME 都不用系统键盘。
        assertFalse(tvUseSystemKeyboard(TvKeyboardMode.Screen, imeAvailable = true))
        assertFalse(tvUseSystemKeyboard(TvKeyboardMode.Screen, imeAvailable = false))
        // 系统键盘档但设备没有可用 IME：回退（调用方渲染屏幕键盘并提示）。
        assertFalse(tvUseSystemKeyboard(TvKeyboardMode.System, imeAvailable = false))
        assertTrue(tvUseSystemKeyboard(TvKeyboardMode.System, imeAvailable = true))
    }

    // ------------------------------------------------------------ 控件契约

    private val editableField = SemanticsMatcher("editable text field") { node ->
        SemanticsProperties.EditableText in node.config
    }

    @Test
    fun `ime input shows placeholder and done drives the callback`() {
        var done = 0
        compose.setContent {
            TvImeInput(value = "", onValueChange = {}, onDone = { done++ })
        }
        compose.onNodeWithText("在这里输入…").assertExists()
        compose.onNodeWithText("完成").performClick()
        assertEquals(1, done)
    }

    @Test
    fun `ime input types into the field`() {
        var value = ""
        compose.setContent {
            TvImeInput(value = value, onValueChange = { value = it }, onDone = {})
        }
        compose.onNode(editableField).performTextInput("ab")
        settle()
        assertEquals("ab", value)
    }
}