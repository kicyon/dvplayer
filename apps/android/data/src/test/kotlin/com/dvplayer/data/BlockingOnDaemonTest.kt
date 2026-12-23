package com.dvplayer.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [awaitBlockingOnDaemon] 的放手等待语义。
 *
 * 钉住核心契约：阻塞调用（进了原生栈的 JNI）打断不了，等待方必须
 * 能按预算 / 取消及时脱身，不能陪着阻塞线程一起悬着——否则调用方的
 * busy / 加载态被慢调用劫持，界面表现为永久转圈、超时形同虚设。
 *
 * 「慢调用」用不响应取消的 latch 模拟，与真实阻塞 JNI 同构：进了原生
 * 栈就只能等它自己返回。latch 都带兜底超时，实现回归成「等阻塞方」时
 * 测试会失败而不是挂死。
 */
class BlockingOnDaemonTest {

    /** 预算到点：返回 null 放手，不等不协作的阻塞调用收场。 */
    @Test
    fun timeoutReleasesWaiterWithoutJoiningBlockedBlock() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockFinished = AtomicBoolean(false)
        val startedAt = System.nanoTime()
        val result = awaitBlockingOnDaemon(
            block = {
                started.countDown()
                try {
                    release.await(3, TimeUnit.SECONDS)
                } finally {
                    blockFinished.set(true)
                }
            },
            timeoutMs = 200,
            threadName = "dv-test-timeout",
        )
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue("阻塞调用应已开始跑", started.await(2, TimeUnit.SECONDS))
        assertNull("预算到点应返回 null 放手，而不是继续等阻塞调用", result)
        assertTrue("放手不能等阻塞调用收场", !blockFinished.get())
        assertTrue("应在预算点附近放手（实际 ${elapsedMs}ms）", elapsedMs < 2_000)
        release.countDown()
    }

    /** 调用抛错：包进 Result.failure 交还，怎么呈现由调用方定。 */
    @Test
    fun blockFailureIsWrappedIntoResult() = runBlocking {
        val result = awaitBlockingOnDaemon(
            block = { throw IllegalStateException("连接被拒绝") },
            timeoutMs = 2_000,
            threadName = "dv-test-failure",
        )
        assertTrue("应返回失败 Result 而不是抛出", result?.isFailure == true)
        assertEquals("连接被拒绝", result?.exceptionOrNull()?.message)
    }

    /** 正常路径：结果原样交还。 */
    @Test
    fun successfulBlockReturnsResult() = runBlocking {
        val result = awaitBlockingOnDaemon(
            block = { listOf("a", "b") },
            timeoutMs = 2_000,
            threadName = "dv-test-success",
        )
        assertEquals(listOf("a", "b"), result?.getOrNull())
    }

    /**
     * 外层取消（弹层关闭 / 上层预算到点）：等待方终止，
     * 阻塞线程不陪葬——取消分支必须真能脱身。
     */
    @Test
    fun outerCancellationReleasesWaiter() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val job = launch {
            awaitBlockingOnDaemon(
                block = {
                    started.countDown()
                    release.await(3, TimeUnit.SECONDS)
                },
                threadName = "dv-test-cancel",
            )
        }
        // 阻塞等 latch 必须挪出 runBlocking 的事件循环线程：直接等会把
        // 唯一的循环线程堵住，launch 的协程根本没机会起跑。
        withContext(Dispatchers.Default) {
            assertTrue("阻塞调用应已开始跑", started.await(2, TimeUnit.SECONDS))
        }
        val startedAt = System.nanoTime()
        job.cancelAndJoin()
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue(
            "取消应立即结束等待方，不等阻塞调用（实际 ${elapsedMs}ms）",
            elapsedMs < 1_500,
        )
        release.countDown()
    }
}
