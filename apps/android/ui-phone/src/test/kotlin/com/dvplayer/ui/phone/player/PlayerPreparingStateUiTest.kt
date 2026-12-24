package com.dvplayer.ui.phone.player

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.dvplayer.design.DvTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 播放页单屏状态机的准备态显示路径回归。
 *
 * 完整 [PlayerScreen] 组合依赖玻璃取景库（Java 21 字节码），Robolectric 的
 * JVM（17）加载不了，这里逐件钉准备态用到的组件显示路径：
 * - 顶栏：切集意图一确定就显示现拼的新集名（[PlayerTopBar] 原样摆标题），
 *   没有标题退「正在播放」（占位模型兜底，见 PlayerUiModelFactoryTest）；
 *   准备中右侧入口交互门控（enabled=false：视觉正常、点击不响应）但关闭钮照常。
 * - 加载指示（轻量转圈 + 小字）：常规「正在加载…」；慢加载改「网络较慢，
 *   仍在加载…」并露出轻量「重试」入口（[PlayerBufferingOverlay] 的 retry）。
 * - 加载失败：页内错误蒙层（[PlayerPlaybackErrorOverlay]），不整页换页。
 *
 * 标题怎么拼（剧名 + 集标签、占位过滤）钉在 PlayerUiModelFactoryTest 的
 * episodeSwitchTitle / placeholder 用例；准备态整屏观感走真机截图验收。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class PlayerPreparingStateUiTest {

    @get:Rule
    val compose = createComposeRule()

    /** 语义禁用的节点（clickable(enabled=false) 挂 Disabled 语义；交互门控的等效验证）。 */
    private val disabledNode =
        SemanticsMatcher.keyIsDefined(SemanticsProperties.Disabled)

    private fun renderTopBar(title: String, enabled: Boolean = true) {
        compose.setContent {
            DvTheme(darkTheme = true) {
                PlayerTopBar(
                    title = title,
                    onBack = {},
                    onPip = {},
                    onSettings = {},
                    enabled = enabled,
                )
            }
        }
        compose.waitForIdle()
    }

    private fun renderOverlay(
        text: String,
        retry: (() -> Unit)? = null,
    ) {
        compose.setContent {
            DvTheme(darkTheme = true) {
                PlayerBufferingOverlay(
                    visible = true,
                    text = text,
                    retry = retry,
                )
            }
        }
        // 转圈是循环动画：先推进几帧让组合收敛，再断言。
        repeat(5) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    @Test
    fun `切集准备态顶栏显示新集标题`() {
        // 切到第 2 集时准备态拿到的标题（episodeSwitchTitle 的产出）。
        renderTopBar("漫长的季节  第 2 集")
        compose.onNodeWithText("漫长的季节  第 2 集").assertExists()
    }

    @Test
    fun `无标题时顶栏退正在播放`() {
        // 占位模型的兜底文案（placeholder(null) → 「正在播放」）原样进顶栏。
        renderTopBar(PlayerUiModelFactory.placeholder(null).title)
        compose.onNodeWithText("正在播放").assertExists()
    }

    @Test
    fun `准备态禁用顶栏右侧入口`() {
        // enabled=false：右侧入口（画中画 + 设置，恰好两枚）挂 Disabled 语义
        // （视觉正常但点击不响应）；关闭钮不受影响（不在禁用集合里）。图标只挂
        // onClickLabel、没有 contentDescription 语义，用「禁用节点计数」钉住。
        renderTopBar("漫长的季节  第 2 集", enabled = false)
        compose.onNodeWithText("漫长的季节  第 2 集").assertExists()
        assertEquals(2, compose.onAllNodes(disabledNode).fetchSemanticsNodes().size)
    }

    @Test
    fun `常规顶栏没有禁用入口`() {
        renderTopBar("漫长的季节  第 2 集", enabled = true)
        assertEquals(0, compose.onAllNodes(disabledNode).fetchSemanticsNodes().size)
    }

    @Test
    fun `慢加载改文案并露出重试入口`() {
        renderOverlay("网络较慢，仍在加载…", retry = {})
        compose.onNodeWithText("网络较慢，仍在加载…").assertExists()
        compose.onNodeWithText("重试").assertExists()
    }

    @Test
    fun `常规加载指示无重试入口`() {
        renderOverlay("正在加载…")
        compose.onNodeWithText("正在加载…").assertExists()
        compose.onNodeWithText("重试").assertDoesNotExist()
    }

    @Test
    fun `加载失败盖页内错误蒙层`() {
        compose.setContent {
            DvTheme(darkTheme = true) {
                PlayerPlaybackErrorOverlay(
                    message = "源 xxx 未连上",
                    onRetry = {},
                    onBack = {},
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("播放失败").assertExists()
        compose.onNodeWithText("源 xxx 未连上").assertExists()
    }
}