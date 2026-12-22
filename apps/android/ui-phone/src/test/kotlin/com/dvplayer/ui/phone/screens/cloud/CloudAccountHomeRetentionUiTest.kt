package com.dvplayer.ui.phone.screens.cloud

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.PlayRecord
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.ui.LocalRepo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 网盘账号首页的状态保留：进详情 / 目录页返回后首页内容不重拉、「继续观看」
 * 原样还在；点刷新、目录修订变化（notifyCatalogChanged）时照常重拉。
 *
 * 「进详情再返回」用把 CloudAccountHomeScreen 移出组合再放回模拟——与媒体栈
 * AnimatedContent 压栈 / 退栈同一机制。catalog 取数走
 * [com.dvplayer.data.CloudCatalogRepository.gateway] 假核心转发（JVM 上
 * JNI 不可用）。每个用例用独立的 sourceId：状态缓存按源寄存，避免用例
 * 之间互相串状态。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CloudAccountHomeRetentionUiTest {

    @get:Rule
    val compose = createComposeRule()

    /** 取数替身：records 计次并回一条该源的播放记录。 */
    private class FakeRepo(context: Context) : DvRepository(context) {
        var sourceId: String = ""
        var recordCalls = 0

        override suspend fun records(): List<PlayRecord> {
            recordCalls++
            return listOf(
                PlayRecord(
                    itemId = "$sourceId-item1",
                    title = "继续观看作品",
                    sourceId = sourceId,
                ),
            )
        }
    }

    private fun homeJson(sourceId: String) =
        """{"ok":true,"data":{"shortcuts":[],"libraries":[{"id":901,"name":"网盘库","count":3,""" +
            """"roots":[{"source":"$sourceId","raw":"0","name":"根目录","kind":"folder",""" +
            """"itemId":"$sourceId:root"}]}]}}"""

    /** 等文本上屏：取数可能切到 IO 调度器，waitForIdle 不等它，轮询到可见为止。 */
    private fun awaitText(text: String) {
        val deadline = System.currentTimeMillis() + 30_000
        while (true) {
            compose.waitForIdle()
            if (compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()) return
            if (System.currentTimeMillis() >= deadline) {
                compose.onNodeWithText(text).assertExists()
            }
            Thread.sleep(25)
        }
    }

    /** 等条件成立：同 awaitText，用于计次类断言（请求在 IO 调度器上发出）。 */
    private fun awaitTrue(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (!condition()) {
            compose.waitForIdle()
            if (System.currentTimeMillis() >= deadline) error("awaitTrue 超时，条件未成立")
            Thread.sleep(25)
        }
    }

    private fun render(repo: FakeRepo, showing: () -> Boolean) {
        compose.setContent {
            DvTheme(darkTheme = true) {
                if (showing()) {
                    CompositionLocalProvider(LocalRepo provides repo) {
                        CloudAccountHomeScreen(
                            repo = repo,
                            sourceId = repo.sourceId,
                            onOpenSwitcher = {},
                            onOpenFiles = {},
                            onOpenLibrary = { _, _ -> },
                            onOpenDetail = {},
                            onOpenWatch = {},
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `returning from detail keeps home without refetching`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeRepo(context).also { it.sourceId = "src-retain-cah" }
        var homeCalls = 0
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"home\"") -> {
                    homeCalls++
                    homeJson(repo.sourceId)
                }
                else -> """{"ok":true,"data":{}}"""
            }
        }
        var showing by mutableStateOf(true)
        render(repo) { showing }
        compose.waitForIdle()
        awaitText("继续观看")
        awaitText("继续观看作品")
        awaitText("网盘库")
        assertEquals(1, homeCalls)

        // 进详情（本页移出组合）再返回：首页复用缓存，不重发 home。
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        assertEquals(1, homeCalls)
        awaitText("继续观看作品")
        // 「继续观看」是播放记录，每次进入顺手刷一次（SourceHomeScreen
        // 的 refreshWatches 同口径），不守卫。
        awaitTrue { repo.recordCalls >= 2 }
        assertEquals(2, repo.recordCalls)
    }

    @Test
    fun `tapping refresh counter refetches home`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeRepo(context).also { it.sourceId = "src-refresh-cah" }
        var homeCalls = 0
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"home\"") -> {
                    homeCalls++
                    homeJson(repo.sourceId)
                }
                else -> """{"ok":true,"data":{}}"""
            }
        }
        render(repo) { true }
        compose.waitForIdle()
        assertEquals(1, homeCalls)

        // 点「媒体库」栏目的计数胶囊（手动刷新）：tick +1 → 照常重拉。
        awaitText("1 个")
        compose.onNodeWithText("1 个").performClick()
        awaitTrue { homeCalls == 2 }
        assertEquals(2, homeCalls)
    }

    @Test
    fun `catalog revision change refetches home on return`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeRepo(context).also { it.sourceId = "src-rev-cah" }
        var homeCalls = 0
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"home\"") -> {
                    homeCalls++
                    homeJson(repo.sourceId)
                }
                else -> """{"ok":true,"data":{}}"""
            }
        }
        var showing by mutableStateOf(true)
        render(repo) { showing }
        compose.waitForIdle()
        awaitText("网盘库")
        assertEquals(1, homeCalls)

        // 建库 / 解绑等会 bump catalogRevision：返回时静默重拉一次，
        // 让库列表跟上（旧内容先留着，不闪加载态）。
        repo.notifyCatalogChanged()
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        awaitTrue { homeCalls == 2 }
        assertEquals(2, homeCalls)
        awaitText("网盘库")
    }
}