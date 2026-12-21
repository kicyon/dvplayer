package com.dvplayer.ui.tv

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 路线 A（Robolectric JVM + compose ui-test-junit4）的全链路冒烟。
 *
 * 验证链路：setContent 渲染语义树、performClick 驱动状态、弹层随状态开合、
 * BACK 经 Activity 的 OnBackPressedDispatcher 收合、按键注入与 DPAD 移焦
 * （focusable 节点）、FocusRequester 纯 JVM 实例化（见 TvPlaybackUiJvmTest）。
 *
 * 三个必须的环境结论（spike 实测）：
 * - **GraphicsMode.NATIVE 必选**：默认 LEGACY 模式下文本测量零宽、布局几何
 *   失真，焦点搜索没有意义；NATIVE 下才有真实 bounds（:data 的
 *   LibraryCollageRenderTest 同款声明）。
 * - **Robolectric 处于触摸模式**（isInTouchMode=true）：生产 TV 组件的
 *   clickable 节点在该模式下不可聚焦，焦点请求静默失败——生产组件侧的
 *   DPAD 移焦不可测（见试点注释与 spike 结论）；按键注入管线本身用
 *   focusable() 节点验证（本文件）。
 * - **屏幕必须设 TV 口径**（qualifiers = "w1280dp-h720dp"）：默认手机宽
 *   320dp 会裁掉键盘等宽布局，视口外节点 bounds 为零；performClick 按
 *   节点中心合成触摸，零 bounds 节点的触点落在 (0,0)，会错击到别的键。
 *
 * 工具链组合：Robolectric 4.16.1 × Compose BOM 2026.06.01（ui 1.11.4）×
 * JDK 17 × sdk 35 × Kotlin 2.2.21。sdk 固定 35 的口径与 :data 一致
 * （36+ 要 Java 21）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvComposeSmokeTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `setContent renders and semantics nodes are assertable`() {
        compose.setContent {
            Column {
                Text("TV 冒烟")
                Text("第二行")
            }
        }
        compose.onNodeWithText("TV 冒烟").assertExists()
        compose.onNodeWithText("第二行").assertExists()
        compose.onNodeWithText("不存在").assertDoesNotExist()
    }

    @Test
    fun `click drives state and re-renders`() {
        compose.setContent {
            var count by remember { mutableStateOf(0) }
            Column {
                Text("已点 $count", Modifier.testTag("count"))
                Text("点我", Modifier.testTag("btn").clickable { count++ })
            }
        }
        compose.onNodeWithTag("count").assertTextEquals("已点 0")
        compose.onNodeWithTag("btn").performClick()
        compose.onNodeWithTag("count").assertTextEquals("已点 1")
    }

    @Test
    fun `dialog opens and closes`() {
        compose.setContent {
            var open by remember { mutableStateOf(false) }
            Column {
                Text("打开", Modifier.testTag("open").clickable { open = true })
                if (open) {
                    DialogShell {
                        Text("弹层内容", Modifier.testTag("dialog"))
                        Text("取消", Modifier.testTag("cancel").clickable { open = false })
                    }
                }
            }
        }
        compose.onNodeWithTag("dialog").assertDoesNotExist()
        compose.onNodeWithTag("open").performClick()
        compose.onNodeWithTag("dialog").assertExists()
        compose.onNodeWithTag("cancel").performClick()
        compose.onNodeWithTag("dialog").assertDoesNotExist()
    }
}

/**
 * 需要 Activity 的链路：BACK 收合（[BackHandler] 挂在 Activity 的
 * OnBackPressedDispatcher 上，内容规则没有 Activity）与按键注入 / DPAD 移焦。
 *
 * 按键用例用 focusable() 节点：Robolectric 触摸模式下 clickable 不可聚焦
 * （生产组件侧的限制），但注入管线与焦点搜索本身在 focusable 节点上是通的
 * ——方向键移焦、焦点语义断言都与真机 Compose 焦点系统同套代码。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvComposeKeySmokeTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `performKeyInput injects dpad key events into focused node`() {
        compose.setContent {
            var received by remember { mutableStateOf("") }
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            Text(
                received,
                Modifier
                    .testTag("sink")
                    .focusRequester(focus)
                    .focusable()
                    .onKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown) {
                            received = "down"
                        }
                        true
                    },
            )
        }
        compose.waitForIdle()
        compose.onNodeWithTag("sink").assertIsFocused()
        // 1.11 的按键注入口：performKeyInput { pressKey(Key) }
        // （规则级 pressKey(KeyEvent) 已移除；performKeyPress 的 compose
        // KeyEvent 包装类型构造器私有，外部只能用 Key 常量这条公共路径）。
        compose.onNodeWithTag("sink").performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithTag("sink").assertTextEquals("down")
    }

    @Test
    fun `dpad navigation moves focus`() {
        compose.setContent {
            val first = remember { FocusRequester() }
            LaunchedEffect(Unit) { first.requestFocus() }
            Column {
                Text("一", Modifier.testTag("first").focusRequester(first).focusable())
                Text("二", Modifier.testTag("second").focusable())
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("first").assertIsFocused()
        compose.onNodeWithTag("first").performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithTag("second").assertIsFocused()
        compose.onNodeWithTag("first").assertIsNotFocused()
    }

    @Test
    fun `back handler receives back and dismisses`() {
        var dismissed = 0
        compose.setContent {
            var open by remember { mutableStateOf(true) }
            BackHandler(enabled = open) {
                open = false
                dismissed++
            }
            if (open) {
                Text("弹层", Modifier.testTag("dlg"))
            }
        }
        compose.onNodeWithTag("dlg").assertExists()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        compose.onNodeWithTag("dlg").assertDoesNotExist()
        assertEquals(1, dismissed)
    }
}

/**
 * [TvPlaybackUi] 的纯 JVM 可行性（无 Robolectric）：FocusRequester 与
 * mutableStateOf 能否实例化读写。能，则状态类可直接按纯 JVM 单测口径测；
 * 不能，键路由类测试要吃状态快照。本文件即验证结论：能。
 */
class TvPlaybackUiJvmTest {
    @Test
    fun `TvPlaybackUi instantiates and mutates on plain JVM`() {
        val ui = TvPlaybackUi()
        org.junit.Assert.assertNotNull(ui.infoFocusRequester)
        ui.controlsTick = 3
        ui.drawerOpen = true
        ui.seekHint = "快进 10s"
        org.junit.Assert.assertEquals(3, ui.controlsTick)
        org.junit.Assert.assertEquals(true, ui.drawerOpen)
        org.junit.Assert.assertEquals("快进 10s", ui.seekHint)
    }
}