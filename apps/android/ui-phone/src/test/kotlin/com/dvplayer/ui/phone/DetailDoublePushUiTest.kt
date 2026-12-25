package com.dvplayer.ui.phone

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 详情页同 id 双栈的导航契约与前提钉扎。
 *
 * 列表项连击（第二击落在换页前的旧布局上）或从其他标签再进同一详情（栈顶
 * 仍是该详情），压栈回调都会触发两次。媒体栈对栈顶相同路由去重后只压一层：
 * 返回键一下即回列表页。没有去重时栈里多出同 id 的一层，第一下返回只弹掉
 * 重复层（路由相等、画面不变，表现为返回键失灵），「一下返回」断言失败。
 *
 * 支架结构与媒体栈一致：按栈顶路由渲染页面；页面内容用占位块——本用例钉
 * 的是导航层语义，详情页自身的状态寄存由 DetailRetentionUiTest 覆盖。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class DetailDoublePushUiTest {

    @get:Rule
    val compose = createComposeRule()

    /** 组合入口计数（JUnit 每个用例新建实例，天然清零）。 */
    private var entries = 0

    @Test
    fun `double tapped poster opens one detail and one back returns`() {
        val stack = MediaStack(PhoneRoute.Sources)
        compose.setContent {
            when (val route = stack.routes.last()) {
                is PhoneRoute.Detail -> Column {
                    Text("详情页 ${route.itemId}")
                    Button(onClick = { stack.pop() }) { Text("返回") }
                }
                else -> Column {
                    Text("列表页")
                    Button(onClick = { stack.push(PhoneRoute.Detail("item-1")) }) {
                        Text("打开详情")
                    }
                }
            }
        }

        // 第一击：经列表按钮打开详情。
        compose.onNodeWithText("打开详情").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("详情页 item-1").assertIsDisplayed()

        // 第二击（连击竞态）：落在换页帧渲染之前，压栈回调再触发一次。测试里
        // 触摸注入会等一帧、复现不了竞态（第二击时按钮已不在语义树），直接调
        // 按钮同款压栈回调——连击的最终效果就是回调触发两次。
        stack.push(PhoneRoute.Detail("item-1"))
        compose.waitForIdle()
        compose.onNodeWithText("详情页 item-1").assertIsDisplayed()

        // 一下返回即回列表页；没有去重时这里仍停在详情页（幻影层），失败。
        compose.onNodeWithText("返回").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("列表页").assertIsDisplayed()
        compose.onNodeWithText("详情页 item-1").assertDoesNotExist()
    }

    /**
     * 钉扎「同 id 双页不会同时挂载」所依赖的框架行为：AnimatedContent 对
     * 相等的 targetState 不会重新触发组合（contentKey 参数正是为等值下强制
     * 变化而设）。媒体栈只渲染栈顶，同 id 的 Detail 路由彼此相等，因此即使
     * 栈里出现同 id 两层（如资源卡跨源切源的链式压栈），任何时刻也只有一个
     * 详情页面在组合里——两个视口共享一份滚动状态、互相污染排版账目的问题
     * 在详情页不存在。若 Compose 升级改变该行为，本用例失败提醒。
     */
    @Test
    fun `animated content does not recompose for equal target state`() {
        var route by mutableStateOf(ProbeRoute("a"))
        compose.setContent {
            AnimatedContent(targetState = route) { current ->
                LaunchedEffect(current) { entries++ }
                Text("探针-${current.id}")
            }
        }
        awaitEntries(1)

        // 等值赋新实例：不应产生新的组合入口。
        route = ProbeRoute("a")
        compose.waitForIdle()
        compose.waitForIdle()
        assertEquals(1, entries)

        // 不同值：进场页面是新组合，计数 +1。
        route = ProbeRoute("b")
        awaitEntries(2)
    }

    /** 等组合入口计数到达期望值：效果协程随帧时钟调度，轮询到为止。 */
    private fun awaitEntries(expected: Int) {
        val deadline = System.currentTimeMillis() + 10_000
        while (entries < expected) {
            compose.waitForIdle()
            if (System.currentTimeMillis() >= deadline) break
            Thread.sleep(25)
        }
        compose.waitForIdle()
        assertEquals(expected, entries)
    }

    private data class ProbeRoute(val id: String)
}
