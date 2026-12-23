package com.dvplayer.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.thread

/**
 * 把阻塞调用（典型是进了原生栈的 JNI）放到独立守护线程上跑，
 * 本协程只挂一个**可取消**的等待收结果。
 *
 * 为什么需要：阻塞调用一旦进了原生栈，协程取消 / 超时都打断不了它。
 * 直接在协程里 `withContext(Dispatchers.IO)` 等的话，外层
 * [withTimeoutOrNull] 的预算要等原生调用自己返回才生效——等待期间
 * 调用方（重连的 busy 标记、对话框的加载态）一直占着，超时形同虚设，
 * 界面表现为永久转圈。挪到独立线程后，等待方能被外层预算按时取消；
 * 线程上的调用随它自己结束（核心侧有自己的网络超时），迟到结果作废。
 *
 * 契约：
 * - [timeoutMs] 非空且预算先到：返回 null（调用方给错误态），不等阻塞
 *   线程收尸，迟到结果直接丢弃；
 * - 调用抛错：包进 [Result.failure] 返回，怎么呈现由调用方定；
 * - 外层协程被取消（弹层关闭 / 上层预算到点）：[kotlinx.coroutines.CancellationException]
 *   原样上抛，阻塞线程不陪葬。
 */
suspend fun <T> awaitBlockingOnDaemon(
    block: () -> T,
    threadName: String = "dv-blocking",
): Result<T> {
    val outcome = awaitOutcomeOnDaemon(block, threadName)
    return outcome.await()
}

/** 带超时预算的版本：预算到点返回 null（放手），见 [awaitBlockingOnDaemon]。 */
suspend fun <T> awaitBlockingOnDaemon(
    block: () -> T,
    timeoutMs: Long,
    threadName: String = "dv-blocking",
): Result<T>? = withTimeoutOrNull(timeoutMs) {
    awaitOutcomeOnDaemon(block, threadName).await()
}

private fun <T> awaitOutcomeOnDaemon(
    block: () -> T,
    threadName: String,
): CompletableDeferred<Result<T>> {
    val outcome = CompletableDeferred<Result<T>>()
    thread(name = threadName, isDaemon = true) {
        // 纯同步代码不可能抛 CancellationException，普通 runCatching 即可
        // （与 RunCatchingNoCancellation 的分工口径一致）。
        outcome.complete(runCatching(block))
    }
    return outcome
}
