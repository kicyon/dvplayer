package com.dvplayer.ui.phone.screens

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.LineInfo
import com.dvplayer.core.SourceConfig
import com.dvplayer.design.DvTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 线路对话框（[LineSheet]）的读取状态机：清单读取卡住 / 抛错时要落
 * 明确的错误态并给重试入口，不能永远停在「正在读取线路…」。
 *
 * 读取函数经 [LineSheet.readLines] 注入（JVM 上核心 JNI 不可用）；
 * 「卡住」用不响应取消的 latch 模拟，与进了原生栈的阻塞调用同构。
 * 用例只给单条线路，避开自动测速（那条路走核心 JNI）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class LineSheetReadStateUiTest {

    @get:Rule
    val compose = createComposeRule()

    private fun server(id: String) = SourceConfig(
        id = id,
        name = "测试源$id",
        kind = "emby",
        base = "http://10.0.0.9:8096",
    )

    private fun remoteLine(url: String, name: String, current: Boolean) = LineInfo(
        url = url,
        name = name,
        kind = "remote",
        kindLabel = "远程",
        scheme = "http",
        host = "10.0.0.9",
        port = 8096,
        address = "10.0.0.9:8096",
        current = current,
    )

    /** 读取卡住：预算到点落「线路读取失败」+ 重试；重试后正常加载出列表。 */
    @Test
    fun hungReadFallsToErrorStateAndRetryReloads() {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val calls = AtomicInteger()
        val altLine = remoteLine("http://10.0.0.9:8096", "备用线路", false)
        compose.setContent {
            DvTheme(darkTheme = true) {
                LineSheet(
                    config = server("ln-hang"),
                    onDismiss = {},
                    onSwitch = {},
                    readTimeoutMs = 300,
                    readLines = {
                        if (calls.incrementAndGet() == 1) {
                            firstStarted.countDown()
                            // latch 带兜底超时：实现回归成「等阻塞方」时
                            // 用例失败而不是挂死。
                            releaseFirst.await(5, TimeUnit.SECONDS)
                            emptyList()
                        } else {
                            listOf(altLine)
                        }
                    },
                )
            }
        }
        assertTrue("卡住的读取应已开始", firstStarted.await(2, TimeUnit.SECONDS))
        // 第一次读取卡住：预算到点应落错误态，而不是永远转圈。
        awaitText(compose, "线路读取失败", timeoutMs = 15_000)
        compose.onNodeWithText("重试").performClick()
        // 重试：第二次读取正常返回列表，线路行上屏。
        awaitText(compose, altLine.name, timeoutMs = 15_000)
        releaseFirst.countDown()
    }

    /** 读取抛错：同样落错误态（不转圈、不崩溃）。 */
    @Test
    fun failedReadFallsToErrorState() {
        compose.setContent {
            DvTheme(darkTheme = true) {
                LineSheet(
                    config = server("ln-fail"),
                    onDismiss = {},
                    onSwitch = {},
                    readTimeoutMs = 2_000,
                    readLines = { throw IllegalStateException("模拟读取失败") },
                )
            }
        }
        awaitText(compose, "线路读取失败", timeoutMs = 15_000)
        compose.onNodeWithText("重试").assertExists()
    }

    /** 正常路径：列表照旧上屏。 */
    @Test
    fun successfulReadShowsLines() {
        val line = remoteLine("http://10.0.0.9:8096", "主线路", true)
        compose.setContent {
            DvTheme(darkTheme = true) {
                LineSheet(
                    config = server("ln-ok"),
                    onDismiss = {},
                    onSwitch = {},
                    readTimeoutMs = 2_000,
                    readLines = { listOf(line) },
                )
            }
        }
        awaitText(compose, line.name, timeoutMs = 15_000)
    }
}
