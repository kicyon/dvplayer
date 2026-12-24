package com.dvplayer.ui.phone.screens

import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 取数等待的兜底超时。正常路径是毫秒级事件驱动等待；这里只防「请求永远
 * 没发出」的硬故障。取值依据：高负载下单次 waitForIdle 可被空闲策略占用
 * 近 60s（Espresso 主空闲策略上限），同一用例全链路墙钟实测可从秒级漂移
 * 到 60s+；预算必须大于单次 pump 的上限，否则等待预算会被一次 pump 整体
 * 吃掉、条件还没落地就误判超时。又须远小于 CI job 的 30 分钟上限。
 */
internal const val RETENTION_TIMEOUT_MS = 120_000L

/**
 * 信号等待的单轮片上限：没有新事件时最多阻塞这么久就回去 pump 一次，
 * 保证 effect 协程在高负载下也持续获得推进机会。
 */
private const val RETENTION_SIGNAL_SLICE_MS = 50L

/**
 * [awaitText] 场景已空闲但条件未达成时的单轮暂停：waitForIdle 空闲时秒回，
 * 不暂停就会裸 spin，高负载下与取数链路抢 CPU 反而拖慢它。
 */
private const val RETENTION_PUMP_SLICE_MS = 10L

/**
 * retention 套件共享的取数同步件。
 *
 * gateway / 取数替身会被多个 IO 工作线程**并发**调用——同一组合的多个
 * effect 各自发请求（如 CloudFolderScreen 首组合的目录 + 排序两个 page
 * 请求），高负载下两个请求几乎同时到达。裸的 `var count++` / `list += x`
 * 在这里会丢更新 / 丢元素：计数停在低于目标值，轮询断言等不到而超时
 * （已实锤的 flaky 机制：两个请求各把计数从 0 加到 1，计数永远到不了 2）。
 *
 * [RequestGate] 用原子计数 + semaphore 信号替代：替身记到请求即 release，
 * 测试侧经 [awaitAtLeast] / [awaitPayload] 阻塞等真实事件（带超时兜底）。
 * 等待循环里穿插 [ComposeContentTestRule.waitForIdle]：取数链由组合的
 * effect 协程发起，只有 pump 主线程它才推进——纯阻塞等信号会把它饿死。
 */
internal class RequestGate {

    private val permits = Semaphore(0)
    private val calls = AtomicInteger()
    private val payloads = ConcurrentLinkedQueue<String>()

    /** 替身侧：记一次请求到达（可带 payload）。多线程安全，先落数据再放信号。 */
    fun record(payload: String? = null) {
        if (payload != null) payloads.add(payload)
        calls.incrementAndGet()
        permits.release()
    }

    /** 已记录的请求总数。 */
    fun count(): Int = calls.get()

    /** 已记录 payload 的快照（按记录顺序）。 */
    fun recorded(): List<String> = payloads.toList()

    /** 阻塞等一个「请求已记录」信号；超时返回 false。 */
    fun acquire(timeoutMs: Long): Boolean =
        permits.tryAcquire(TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L)), TimeUnit.NANOSECONDS)
}

/**
 * 等 [RequestGate] 至少记到 [target] 次请求。
 *
 * 每轮：pump 主线程（发起 / 推进取数 effect）→ 阻塞等信号（有新请求立即醒，
 * 没有就最多等一个片）→ 复查计数。事件驱动 + 周期 pump，不做固定步长的
 * 实时 sleep 轮询；[timeoutMs] 只兜「请求永远没发出」的硬故障。
 */
internal fun RequestGate.awaitAtLeast(
    rule: ComposeContentTestRule,
    target: Int,
    timeoutMs: Long = RETENTION_TIMEOUT_MS,
): Boolean {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (count() < target) {
        rule.waitForIdle()
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) return false
        acquire(minOf(remaining / 1_000_000, RETENTION_SIGNAL_SLICE_MS))
    }
    return true
}

/**
 * 等 [RequestGate] 记到某个满足 [matching] 的 payload。每轮先查队列，
 * 没有匹配就 pump 后阻塞等下一个信号，不做实时轮询。
 */
internal fun RequestGate.awaitPayload(
    rule: ComposeContentTestRule,
    matching: (String) -> Boolean,
    timeoutMs: Long = RETENTION_TIMEOUT_MS,
): Boolean {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
        if (recorded().any(matching)) return true
        rule.waitForIdle()
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) return false
        acquire(minOf(remaining / 1_000_000, RETENTION_SIGNAL_SLICE_MS))
    }
}

/**
 * 等文本上屏：waitForIdle + 条件语义，不做实时 sleep 轮询。
 *
 * 数据事件（请求发出 / 响应落账）应先由 [RequestGate] 等到；这里只等
 * 「IO 续体回主线程写状态 → 重组 → 节点可见」这段主线程内的收尾。
 * waitForIdle 在场景忙时会阻塞（天然节流），每轮循环头复查 deadline。
 * 高负载下单次 waitForIdle 可被占用近 60s（见 [RETENTION_TIMEOUT_MS] 的
 * 取值依据），预算须覆盖多次 pump；场景空闲而条件未达成时短暂停一拍，
 * 避免裸 spin 与取数链路抢 CPU。
 */
internal fun awaitText(
    rule: ComposeContentTestRule,
    text: String,
    substring: Boolean = false,
    timeoutMs: Long = RETENTION_TIMEOUT_MS,
) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
        if (rule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()) return
        rule.waitForIdle()
        if (System.nanoTime() >= deadline) {
            // 超时兜底：走原生断言，失败信息里带语义树，便于定位。
            rule.onNodeWithText(text, substring = substring).assertExists()
        }
        Thread.sleep(RETENTION_PUMP_SLICE_MS)
    }
}