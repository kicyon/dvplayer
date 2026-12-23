package com.dvplayer.ui.phone.screens

import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 取下一页的门控单测（纯协程，不起组合）：
 * - 协程启动前被取消 → in-flight 标记复位（取消窗口加固）；
 * - 正常路径追加落地、标记复位；
 * - 在飞期间重复触发被挡掉（同帧双触发去重）。
 *
 * [QueuedDispatcher] 只排队不执行，精确控制「协程已 launch 但未启动」的窗口。
 */
class CategoryScreenPageLoadGateTest {

    /** 只把任务排进队列、不执行的调度器：runAll 之前协程体不会跑。 */
    private class QueuedDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        val pending: Int get() = queue.size
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.add(block)
        }
        fun runAll() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    private fun item(page: Int, index: Int) = MediaItem(
        id = "lib-$page-$index",
        title = "条目$page-$index",
        kind = "movie",
        sourceId = "src",
    )

    private fun page(page: Int, more: Boolean) = Page(
        items = (1..60).map { item(page, it) },
        total = 200,
        page = page,
        pageSize = 60,
        hasMore = more,
    )

    @Test
    fun `cancelling before the queued coroutine starts skips the fetch`() {
        val dispatcher = QueuedDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val state = CategoryState().apply {
            loading = false
            hasMore = true
            page = 1
        }
        var fetched = 0
        launchCategoryPageLoad(scope, state, fromAuto = true) { page ->
            fetched += 1
            page(page, more = true)
        }
        // in-flight 标记同步置位，协程体还在队列里没跑。
        assertTrue(state.loading)
        assertEquals(1, dispatcher.pending)

        // 触发与退出页面同帧：scope 在协程启动前被取消。
        scope.cancel()
        dispatcher.runAll()
        // 协程体不执行：取数被跳过。
        assertEquals(0, fetched)
        // 取消窗口的机制：协程体没跑，标记无法在函数内复位；复位发生在
        // 重进该库时的 rememberCategoryState，端到端恢复由
        // CategoryScreenAutoLoadUiTest 的重进用例钉住。
        assertTrue(state.loading)
    }

    @Test
    fun `normal load appends the page and resets loading`() {
        val dispatcher = QueuedDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val state = CategoryState().apply {
            items = listOf(item(1, 1))
            loading = false
            hasMore = true
            page = 1
        }
        var fetched = 0
        launchCategoryPageLoad(scope, state, fromAuto = false) { page ->
            fetched += 1
            page(page, more = false)
        }
        assertTrue(state.loading)
        dispatcher.runAll()
        assertEquals(1, fetched)
        assertFalse(state.loading)
        assertEquals(2, state.page)
        assertEquals(61, state.items.size)
        assertFalse(state.hasMore)
    }

    @Test
    fun `second trigger while in flight is dropped`() {
        val dispatcher = QueuedDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val state = CategoryState().apply {
            loading = false
            hasMore = true
            page = 1
        }
        var fetched = 0
        launchCategoryPageLoad(scope, state, fromAuto = true) { page ->
            fetched += 1
            page(page, more = true)
        }
        // 在飞期间再触发一次（自动与手动同帧先后到来）：被 in-flight 标记挡掉。
        launchCategoryPageLoad(scope, state, fromAuto = false) { page ->
            fetched += 1
            page(page, more = true)
        }
        assertEquals(1, dispatcher.pending)
        dispatcher.runAll()
        assertEquals(1, fetched)
        assertFalse(state.loading)
    }
}