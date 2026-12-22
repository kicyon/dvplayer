package com.dvplayer.ui.phone.screens.cloud

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.CatalogNode
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 网盘目录页的状态保留：进详情返回后目录内容不重拉、条目原样还在；
 * 换排序时照常重拉；目录修订变化（notifyCatalogChanged）后返回静默重拉。
 *
 * 「进详情再返回」用把 CloudFolderScreen 移出组合再放回模拟——与媒体栈
 * AnimatedContent 压栈 / 退栈同一机制。catalog 取数走
 * [com.dvplayer.data.CloudCatalogRepository.gateway] 假核心转发（JVM 上
 * JNI 不可用）。每个用例用独立的 sourceId：状态缓存按（源, 入口目录）
 * 寄存，避免用例之间互相串状态。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CloudFolderRetentionUiTest {

    @get:Rule
    val compose = createComposeRule()

    private fun pageJson(sourceId: String) =
        """{"ok":true,"data":{"nodes":[""" +
            (1..3).joinToString(",") { i ->
                """{"source":"$sourceId","raw":"f$i","name":"文件$i","kind":"video",""" +
                    """"itemId":"$sourceId:f$i"}"""
            } +
            """],"next":null}}"""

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

    private fun render(repo: DvRepository, sourceId: String, showing: () -> Boolean) {
        compose.setContent {
            DvTheme(darkTheme = true) {
                if (showing()) {
                    CloudFolderScreen(
                        repo = repo,
                        parentId = "$sourceId:root",
                        title = "测试目录",
                        onBack = {},
                        onOpenDetail = {},
                        startNode = CatalogNode.root(sourceId, "根目录"),
                    )
                }
            }
        }
    }

    @Test
    fun `returning from detail keeps folder content without refetching`() {
        val context = RuntimeEnvironment.getApplication()
        val sourceId = "src-retain-cf"
        val repo = DvRepository(context)
        var pageCalls = 0
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"page\"") -> {
                    pageCalls++
                    pageJson(sourceId)
                }
                else -> """{"ok":true,"data":{"shortcuts":[],"libraries":[]}}"""
            }
        }
        var showing by mutableStateOf(true)
        render(repo, sourceId) { showing }
        compose.waitForIdle()
        awaitText("文件1")
        // 首次组合目录 / 排序两个 effect 各拉一次（既有首组合行为）；
        // 等两个并行请求都落定再读基线。
        awaitTrue { pageCalls >= 2 }
        val firstRound = pageCalls

        // 进详情（本页移出组合）再返回：目录复用缓存，不重拉。
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        assertEquals(firstRound, pageCalls)
        awaitText("文件1")
    }

    @Test
    fun `changing sort still refetches the page`() {
        val context = RuntimeEnvironment.getApplication()
        val sourceId = "src-sort-cf"
        val repo = DvRepository(context)
        val payloads = mutableListOf<String>()
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"page\"") -> {
                    payloads += payload
                    pageJson(sourceId)
                }
                else -> """{"ok":true,"data":{"shortcuts":[],"libraries":[]}}"""
            }
        }
        render(repo, sourceId) { true }
        compose.waitForIdle()
        awaitText("文件1")

        // 切「日期」排序：照常重拉，且请求带上新排序。
        compose.onNodeWithText("日期").performClick()
        awaitTrue { payloads.any { it.contains("\"sort\":\"modified\"") } }
        assertTrue(payloads.last().contains("\"sort\":\"modified\""))
    }

    @Test
    fun `revision bump while a fetch is in flight is not absorbed by the stale response`() {
        val context = RuntimeEnvironment.getApplication()
        val sourceId = "src-inflight-cf"
        val repo = DvRepository(context)
        // 第 3 个 page 请求（切排序触发的重拉）的响应扣在 latch 上：
        // 精确构造「请求发出后、响应落账前目录修订变化」的时序。
        val release = java.util.concurrent.CountDownLatch(1)
        var pageCalls = 0
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"page\"") -> {
                    pageCalls++
                    if (pageCalls > 2) release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    pageJson(sourceId)
                }
                else -> """{"ok":true,"data":{"shortcuts":[],"libraries":[]}}"""
            }
        }
        var showing by mutableStateOf(true)
        render(repo, sourceId) { showing }
        compose.waitForIdle()
        awaitText("文件1")
        awaitTrue { pageCalls >= 2 }
        val firstRound = pageCalls

        // 切排序触发第 3 次拉取，响应被 latch 扣住（模拟慢网络）。
        compose.onNodeWithText("日期").performClick()
        awaitTrue { pageCalls > firstRound }

        // 在飞期间目录有新文件：revision 变化。
        repo.notifyCatalogChanged()

        // 放行在飞响应并等它落账：它对应的是旧修订时发出的请求，
        // 落账不得把「已取到最新修订」的标记推进到新 revision。
        release.countDown()
        repeat(20) { compose.waitForIdle(); Thread.sleep(50) }

        // 进详情再返回：守卫若被陈旧响应骗过就会跳过重拉，这里必须重拉。
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        awaitTrue { pageCalls > firstRound + 1 }
        awaitText("文件1")
    }

    @Test
    fun `catalog revision change refetches folder on return`() {
        val context = RuntimeEnvironment.getApplication()
        val sourceId = "src-rev-cf"
        val repo = DvRepository(context)
        var pageCalls = 0
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"page\"") -> {
                    pageCalls++
                    pageJson(sourceId)
                }
                else -> """{"ok":true,"data":{"shortcuts":[],"libraries":[]}}"""
            }
        }
        var showing by mutableStateOf(true)
        render(repo, sourceId) { showing }
        compose.waitForIdle()
        awaitText("文件1")
        awaitTrue { pageCalls >= 2 }
        val firstRound = pageCalls

        // 目录里有新文件会 bump catalogRevision：返回时静默重拉一次。
        repo.notifyCatalogChanged()
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        awaitTrue { pageCalls > firstRound }
        awaitText("文件1")
    }
}