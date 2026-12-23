package com.dvplayer.app

import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

internal data class ProgressSnapshot(val positionMs: Long, val durationMs: Long)

/** Per-session event cache. Reading or freezing it never calls the playback engine. */
internal class PlaybackProgress(
    startPositionMs: Long,
    // 单调时钟（ms）：追平窗超时判定用，墙钟被系统改时不会算错；单测可注入。
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class Value(
        val snapshot: ProgressSnapshot,
        val seekRevision: Long = 0,
        val skipQueuedSample: Boolean = false,
        /**
         * 在途 seek 的目标位置与追平窗开启时刻。非 null = seek 已提交但引擎
         * 还没追上：期间拒绝与目标偏差过大的采样。慢源（网络流）seek 可耗时
         * 数秒，引擎在落地前一直上报旧位置；只滤掉 seek 后的第一个采样不够，
         * 第二个采样起旧位置就会覆盖乐观更新，进度条弹回旧位置再跳回目标。
         */
        val catchUpTargetMs: Long? = null,
        val catchUpSinceMs: Long? = null,
        val closed: Boolean = false,
    )

    private val value = AtomicReference(Value(ProgressSnapshot(startPositionMs.coerceAtLeast(0), 0)))

    val isClosed: Boolean get() = value.get().closed
    fun snapshot(): ProgressSnapshot = value.get().snapshot
    fun seekRevision(): Long = value.get().seekRevision

    /** 单次 observe 的追平窗结果：供会话层打决策日志；本类保持纯逻辑不打日志。 */
    internal enum class CatchUpDecision { NONE, REJECTED, CAUGHT_UP, TIMED_OUT }

    /** 最近一次 observe 的追平窗结果与对应目标（ms，-1=无目标）。 */
    @Volatile internal var catchUpDecision: CatchUpDecision = CatchUpDecision.NONE
        private set
    @Volatile internal var catchUpDecisionTargetMs: Long = -1L
        private set

    fun observe(positionMs: Long, durationMs: Long, revision: Long): ProgressSnapshot {
        return value.updateAndGet { previous ->
            if (previous.closed || previous.seekRevision != revision) {
                catchUpDecision = CatchUpDecision.NONE
                catchUpDecisionTargetMs = -1L
                return@updateAndGet previous
            }
            val duration = durationMs.takeIf { it > 0 } ?: previous.snapshot.durationMs
            // A poll already in flight when seek was requested can arrive after the command.
            // Keep the explicit target for that first sample, including an intentional zero.
            // 追平窗保持开着：首采样消化后引擎可能还在报旧位置（慢源）。
            if (previous.skipQueuedSample) {
                catchUpDecision = CatchUpDecision.NONE
                catchUpDecisionTargetMs = -1L
                return@updateAndGet previous.copy(
                    snapshot = ProgressSnapshot(previous.snapshot.positionMs, duration),
                    skipQueuedSample = false,
                )
            }
            val target = previous.catchUpTargetMs
            if (target != null && previous.catchUpSinceMs != null) {
                val near = abs(positionMs - target) < CATCH_UP_TOLERANCE_MS
                val timedOut = clockMs() - previous.catchUpSinceMs >= CATCH_UP_TIMEOUT_MS
                if (!near && !timedOut) {
                    // 引擎还没追上且窗口未超时：拒绝这条旧位置采样，保持目标。
                    catchUpDecision = CatchUpDecision.REJECTED
                    catchUpDecisionTargetMs = target
                    return@updateAndGet previous
                }
                catchUpDecision = if (near) CatchUpDecision.CAUGHT_UP else CatchUpDecision.TIMED_OUT
                catchUpDecisionTargetMs = target
            } else {
                catchUpDecision = CatchUpDecision.NONE
                catchUpDecisionTargetMs = -1L
            }
            val position = when {
                durationMs <= 0 && positionMs <= 0 -> previous.snapshot.positionMs
                else -> positionMs.coerceAtLeast(0)
            }
            previous.copy(
                snapshot = ProgressSnapshot(position, duration),
                // 追平（或超时兜底）：关窗，恢复常规采纳。
                catchUpTargetMs = null,
                catchUpSinceMs = null,
            )
        }.snapshot
    }

    fun seekTo(positionMs: Long): ProgressSnapshot = value.updateAndGet { previous ->
        if (previous.closed) previous else {
            val target = positionMs.coerceAtLeast(0)
            previous.copy(
                snapshot = previous.snapshot.copy(positionMs = target),
                seekRevision = previous.seekRevision + 1,
                skipQueuedSample = true,
                // 追平窗从这次 seek 起算；连续 seek（拖动中反复提交）以最新目标重置。
                catchUpTargetMs = target,
                catchUpSinceMs = clockMs(),
            )
        }
    }.snapshot

    /** Only the first caller receives the final progress; later events cannot change it. */
    fun closeSnapshot(): ProgressSnapshot? {
        while (true) {
            val previous = value.get()
            if (previous.closed) return null
            if (value.compareAndSet(previous, previous.copy(closed = true))) return previous.snapshot
        }
    }

    companion object {
        /**
         * 追平容差（ms）：引擎位置与目标相差在此以内视为已追上，关窗采纳采样。
         * 与 UI 层 pendingSeekMs 守卫的邻近阈值（PlayerScreen 里的 1500ms）取
         * 同值：进度层判定追上的那一刻，UI 守卫也恰好解除，两层不打架。
         */
        internal const val CATCH_UP_TOLERANCE_MS = 1_500L

        /**
         * 追平窗超时（ms）：超时后不再拒采样（显示回到引擎真实位置，视频若在
         * 旧位置播、进度条就如实显示旧位置），避免 seek 永远不落地时进度显示
         * 冻结在目标位。正常源的 seek 远小于此值。
         */
        internal const val CATCH_UP_TIMEOUT_MS = 5_000L
    }
}