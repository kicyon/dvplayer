package com.dvplayer.ui.tv

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.data.TvKeyboardMode
import com.dvplayer.design.DvToastDuration
import com.dvplayer.design.DvToastHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * TvConfirmDialog / TvInputDialog 的按钮点击、输入回填与取消试点。
 *
 * 用 Activity 规则：两个弹层都有 BackHandler（BACK 取消是输入弹层唯一的
 * 取消通路），BackHandler 挂在 Activity 的 OnBackPressedDispatcher 上。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvDialogsUiTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `confirm dialog buttons drive callbacks`() {
        var dismissed = 0
        var confirmed = 0
        compose.setContent {
            TvConfirmDialog(
                title = "删除源",
                message = "删除后需要重新添加",
                confirmText = "删除",
                onConfirm = { confirmed++ },
                onDismiss = { dismissed++ },
            )
        }
        compose.onNodeWithText("删除源").assertExists()
        compose.onNodeWithText("删除后需要重新添加").assertExists()
        compose.onNodeWithText("删除").performClick()
        assertEquals(1, confirmed)
        compose.onNodeWithText("取消").performClick()
        assertEquals(1, dismissed)
    }

    @Test
    fun `input dialog echoes draft and confirms typed value`() {
        var saved: String? = null
        compose.setContent {
            TvInputDialog(title = "改名称", initial = "ab", onConfirm = { saved = it }, onDismiss = {})
        }
        compose.onNodeWithText("改名称").assertExists()
        // 草稿实时回显。
        compose.onNodeWithText("ab").assertExists()
        compose.onNodeWithText("c").performClick()
        compose.onNodeWithText("abc").assertExists()
        compose.onNodeWithText("完成").performClick()
        assertEquals("abc", saved)
    }

    @Test
    fun `input dialog shows placeholder when empty and masks secret`() {
        compose.setContent {
            TvInputDialog(title = "密码", initial = "", onConfirm = {}, onDismiss = {}, secret = true)
        }
        // 空草稿给占位保证输入框「在」。
        compose.onNodeWithText("在这里输入…").assertExists()
        compose.onNodeWithText("p").performClick()
        // secret 回显 • 掩码，占位撤下。
        compose.onNodeWithText("•").assertExists()
        compose.onNodeWithText("在这里输入…").assertDoesNotExist()
        // 草稿有内容即给眼睛切换目标。
        compose.onNodeWithContentDescription("显示明文").assertExists()
    }

    @Test
    fun `secret input dialog echoes the saved value masked and reveals on toggle`() {
        // 设置页 Token 的口径：已存值作为初始草稿，打开即脱敏回显（非空白）。
        var saved: String? = null
        compose.setContent {
            TvInputDialog(
                title = "MoviePilot API Token",
                initial = "tok123",
                onConfirm = { saved = it },
                onDismiss = {},
                secret = true,
            )
        }
        compose.onNodeWithText("••••••").assertExists()
        // 眼睛切换：明文 ↔ 脱敏，只影响回显。
        compose.onNodeWithContentDescription("显示明文").performClick()
        compose.onNodeWithText("tok123").assertExists()
        compose.onNodeWithText("••••••").assertDoesNotExist()
        compose.onNodeWithContentDescription("隐藏明文").performClick()
        compose.onNodeWithText("tok123").assertDoesNotExist()
        compose.onNodeWithText("••••••").assertExists()
        // 切换不改草稿值：确认时存的仍是原值。
        compose.onNodeWithText("完成").performClick()
        assertEquals("tok123", saved)
    }

    @Test
    fun `input dialog back dismisses without saving`() {
        var saved: String? = null
        var dismissed = 0
        compose.setContent {
            TvInputDialog(
                title = "改名称",
                initial = "ab",
                onConfirm = { saved = it },
                onDismiss = { dismissed++ },
            )
        }
        compose.onNodeWithText("ab").assertExists()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        assertEquals(1, dismissed)
        assertNull(saved)
    }

    @Test
    fun `system keyboard mode falls back to screen keyboard without a usable ime`() {
        // Robolectric 环境没有可用 IME：选了系统键盘也回退屏幕键盘
        //（键面照常可用），并提示一次——不留「弹不出来且无提示」的死路。
        var saved: String? = null
        // 键盘模式先落屏幕键盘档、组合收敛后再切系统键盘档：回退提示由
        // TvImeFallbackNotice 的 LaunchedEffect(mode) 在模式变化时触发，
        // 此时通知宿主已订阅，不依赖同帧内 effect 的执行顺序。
        val mode = mutableStateOf(TvKeyboardMode.Screen)
        compose.setContent {
            CompositionLocalProvider(LocalTvKeyboardMode provides mode.value) {
                Box {
                    TvInputDialog(title = "改名称", initial = "ab", onConfirm = { saved = it }, onDismiss = {})
                    // 生产里宿主在 TvRoot 根部；这里直组弹层，宿主随组合补上。
                    DvToastHost(Modifier.align(Alignment.BottomCenter))
                }
            }
        }
        compose.onNodeWithText("ab").assertExists()
        compose.onNodeWithText("c").performClick()
        compose.onNodeWithText("abc").assertExists()
        compose.onNodeWithText("完成").performClick()
        assertEquals("abc", saved)
        // 切系统键盘档：无可用 IME → 暗色应用内通知（替代系统 Toast）。
        mode.value = TvKeyboardMode.System
        compose.waitForIdle()
        compose.onNodeWithText("未检测到可用输入法，已使用屏幕键盘").assertExists()
        // 时长对齐原 LENGTH_LONG 档（约 3.5 秒）：到期自动消失。
        compose.mainClock.advanceTimeBy(DvToastDuration.LONG_MS)
        compose.waitForIdle()
        compose.onNodeWithText("未检测到可用输入法，已使用屏幕键盘").assertDoesNotExist()
    }
}