package com.dvplayer.ui.phone.screens.cloud

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 网盘目录页的状态保留：进详情返回后目录内容不重拉、条目原样还在；
 * 换排序时照常重拉；目录修订变化（notifyCatalogChanged）后返回静默重拉。
 *
 * 「进详情再返回」用把 CloudFolderScreen 移出组合再放回模拟——与媒体栈
 * AnimatedContent 压栈 / 退栈同一机制。catalog 取数走
 * [com.dvplayer.data.CloudCatalogRepository.gateway] 假核心转发（JVM 上
 * JNI 不可用）。每个用例用独立的 sourceId：状态缓存按（源, 入口目录）
 * 寄存，避免用例之间互相串状态。
 *
 * 组合规则用 v2（StandardTestDispatcher）：effect 启动与 IO 续体都排进
 * 测试调度器、在主线程执行。旧版 v1 的 UnconfinedTestDispatcher 会让
 * withContext(Dispatchers.IO) 的续体直接在 IO 线程跑，首个 page 响应可能
 * 抢在第二个 effect 启动前写好「已取回」标记，第二个 effect 据此跳过，
 * 首组合只发出 1 次请求；高负载下这个窗口被放大，固定等 2 次请求的断言
 * 就会超时。测试也不再假设首组合的请求条数，只以「内容上屏且加载结束」
 * 作为首轮落定的条件。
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

    private fun homeJson() = """{"ok":true,"data":{"shortcuts":[],"libraries":[]}}"""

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

    /** 等首轮目录内容上屏且加载结束（状态行显示排序摘要，loading 已落回 false）。 */
    private fun awaitFolderLoaded() {
        awaitText(compose, "文件1")
        awaitText(compose, "按名称升序", substring = true)
    }

    @Test
    fun `returning from detail keeps folder content without refetching`() {
        val context = RuntimeEnvironment.getApplication()
        val sourceId = "src-retain-cf"
        val repo = DvRepository(context)
        val gate = RequestGate()
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"page\"") -> {
                    gate.record()
                    pageJson(sourceId)
                }
                else -> homeJson()
            }
        }
        var showing by mutableStateOf(true)
        render(repo, sourceId) { showing }
        awaitFolderLoaded()
        val firstRound = gate.count()
        assertTrue("首轮应至少发出 1 次 page 请求", firstRound >= 1)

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
                else -> homeJson()
            }
        }
        render(repo, sourceId) { true }
        awaitFolderLoaded()

        // 切「日期」排序：照常重拉，且请求带上新排序。断言切换后记到的
        // 请求里存在带新排序的，不依赖记录队尾（首轮请求的到达顺序无关）。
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
        // 只扣住「切排序」触发的 page 请求（按 payload 识别），不依赖首轮
        // 请求条数；等待上限与等待预算一致，测试失败时 IO 线程也能自行退出。
        val holdSortFetch = AtomicBoolean(false)
        val release = CountDownLatch(1)
        val gate = RequestGate()
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"page\"") -> {
                    gate.record(payload)
                    if (holdSortFetch.get() && payload.contains("\"sort\":\"modified\"")) {
                        release.await(RETENTION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    }
                    pageJson(sourceId)
                }
                else -> homeJson()
            }
        }
        var showing by mutableStateOf(true)
        render(repo, sourceId) { showing }
        awaitFolderLoaded()
        val firstRound = gate.count()
        assertTrue("首轮应至少发出 1 次 page 请求", firstRound >= 1)

        // 切排序触发新一轮拉取，响应被 latch 扣住（模拟慢网络）。
        holdSortFetch.set(true)
        compose.onNodeWithText("日期").performClick()
        assertTrue(
            "切排序应发出带新排序的 page 请求",
            gate.awaitPayload(compose, { it.contains("\"sort\":\"modified\"") }),
        )

        // 在飞期间目录有新文件：revision 变化。
        repo.notifyCatalogChanged()

        // 放行在飞响应并等它落账、重组上屏：它对应旧修订时发出的请求，
        // 落账不得把「已取到最新修订」的标记推进到新 revision。
        release.countDown()
        awaitText(compose, "按修改时间升序", substring = true)
        awaitText(compose, "文件1")
        holdSortFetch.set(false)
        val beforeReturn = gate.count()

        // 进详情再返回：守卫若被陈旧响应骗过就会跳过重拉，这里必须重拉。
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        assertTrue("返回时应重拉（陈旧响应不得吸收修订变化）", gate.awaitAtLeast(compose, beforeReturn + 1))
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
                else -> homeJson()
            }
        }
        var showing by mutableStateOf(true)
        render(repo, sourceId) { showing }
        awaitFolderLoaded()
        val firstRound = gate.count()
        assertTrue("首轮应至少发出 1 次 page 请求", firstRound >= 1)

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
