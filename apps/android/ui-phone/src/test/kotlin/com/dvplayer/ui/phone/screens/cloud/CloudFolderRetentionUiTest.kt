package com.dvplayer.ui.phone.screens.cloud

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.CatalogNode
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.screens.RequestGate
import com.dvplayer.ui.phone.screens.RETENTION_TIMEOUT_MS
import com.dvplayer.ui.phone.screens.awaitAtLeast
import com.dvplayer.ui.phone.screens.awaitPayload
import com.dvplayer.ui.phone.screens.awaitText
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
        // 首组合目录 / 排序两个 effect 各发一次 page 请求，且可能在两个 IO
        // 工作线程上同时到达：计次走 [RequestGate]（原子 + 信号），不裸 ++。
        val gate = RequestGate()
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"page\"") -> {
                    gate.record()
                    pageJson(sourceId)
                }
                else -> """{"ok":true,"data":{"shortcuts":[],"libraries":[]}}"""
            }
        }
        var showing by mutableStateOf(true)
        render(repo, sourceId) { showing }
        compose.waitForIdle()
        // 等两个并行请求都落定再读基线（事件驱动，非轮询）。
        assertTrue("目录首组合应发出 2 次 page 请求", gate.awaitAtLeast(compose, 2))
        awaitText(compose, "文件1")
        val firstRound = gate.count()

        // 进详情（本页移出组合）再返回：目录复用缓存，不重拉。
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        assertEquals(firstRound, gate.count())
        awaitText(compose, "文件1")
    }

    @Test
    fun `changing sort still refetches the page`() {
        val context = RuntimeEnvironment.getApplication()
        val sourceId = "src-sort-cf"
        val repo = DvRepository(context)
        val gate = RequestGate()
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"page\"") -> {
                    gate.record(payload)
                    pageJson(sourceId)
                }
                else -> """{"ok":true,"data":{"shortcuts":[],"libraries":[]}}"""
            }
        }
        render(repo, sourceId) { true }
        compose.waitForIdle()
        awaitText(compose, "文件1")

        // 切「日期」排序：照常重拉，且请求带上新排序。
        // 高负载下首组合的两个请求在两个 IO 线程上乱序到达，迟到的首轮
        // 请求会把「最后一条记录」挤回旧排序，不能按记录队尾断言；改为
        // 断言切换之后记到的请求里存在带新排序的。
        val preSwitch = gate.count()
        compose.onNodeWithText("日期").performClick()
        assertTrue(
            "切排序后应出现带新排序的 page 请求",
            gate.awaitPayload(compose, { it.contains("\"sort\":\"modified\"") }),
        )
        assertTrue(
            "带新排序的请求应记在切换之后",
            gate.recorded().drop(preSwitch).any { it.contains("\"sort\":\"modified\"") },
        )
    }

    @Test
    fun `revision bump while a fetch is in flight is not absorbed by the stale response`() {
        val context = RuntimeEnvironment.getApplication()
        val sourceId = "src-inflight-cf"
        val repo = DvRepository(context)
        // 第 3 个 page 请求（切排序触发的重拉）的响应扣在 latch 上：
        // 精确构造「请求发出后、响应落账前目录修订变化」的时序。
        // 计次走 [RequestGate]：首组合两个 page 请求可能同时在两个 IO 线程
        // 上到达，裸 ++ 会丢更新，「第 3 个请求」的判定就不可靠了。
        val release = java.util.concurrent.CountDownLatch(1)
        val gate = RequestGate()
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"page\"") -> {
                    gate.record()
                    // 扣住时长的上限与等待预算一致：主线程在 awaitAtLeast(3)
                    // 返回后必然走到 countDown，高负载下固定短超时会让「在飞」
                    // 窗口提前塌缩，构造失真。
                    if (gate.count() > 2) release.await(RETENTION_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                    pageJson(sourceId)
                }
                else -> """{"ok":true,"data":{"shortcuts":[],"libraries":[]}}"""
            }
        }
        var showing by mutableStateOf(true)
        render(repo, sourceId) { showing }
        compose.waitForIdle()
        assertTrue("目录首组合应发出 2 次 page 请求", gate.awaitAtLeast(compose, 2))
        awaitText(compose, "文件1")
        val firstRound = gate.count()

        // 切排序触发第 3 次拉取，响应被 latch 扣住（模拟慢网络）。
        compose.onNodeWithText("日期").performClick()
        assertTrue("切排序应触发第 3 次 page 请求", gate.awaitAtLeast(compose, firstRound + 1))

        // 在飞期间目录有新文件：revision 变化。
        repo.notifyCatalogChanged()

        // 放行在飞响应并等它落账：它对应的是旧修订时发出的请求，
        // 落账不得把「已取到最新修订」的标记推进到新 revision。
        // （固定窗口等待，非轮询：让被扣住的响应在切换组合前完成落账。）
        release.countDown()
        repeat(20) { compose.waitForIdle(); Thread.sleep(50) }

        // 进详情再返回：守卫若被陈旧响应骗过就会跳过重拉，这里必须重拉。
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        assertTrue("返回时应重拉（陈旧响应不得吸收修订变化）", gate.awaitAtLeast(compose, firstRound + 2))
        awaitText(compose, "文件1")
    }

    @Test
    fun `catalog revision change refetches folder on return`() {
        val context = RuntimeEnvironment.getApplication()
        val sourceId = "src-rev-cf"
        val repo = DvRepository(context)
        val gate = RequestGate()
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"page\"") -> {
                    gate.record()
                    pageJson(sourceId)
                }
                else -> """{"ok":true,"data":{"shortcuts":[],"libraries":[]}}"""
            }
        }
        var showing by mutableStateOf(true)
        render(repo, sourceId) { showing }
        compose.waitForIdle()
        assertTrue("目录首组合应发出 2 次 page 请求", gate.awaitAtLeast(compose, 2))
        awaitText(compose, "文件1")
        val firstRound = gate.count()

        // 目录里有新文件会 bump catalogRevision：返回时静默重拉一次。
        repo.notifyCatalogChanged()
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        assertTrue("返回时应重拉（修订变化）", gate.awaitAtLeast(compose, firstRound + 1))
        awaitText(compose, "文件1")
    }
}