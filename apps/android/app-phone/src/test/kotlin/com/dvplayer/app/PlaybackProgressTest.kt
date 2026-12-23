package com.dvplayer.app

import com.dvplayer.player.MediaSeekActions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackProgressTest {
    private fun PlaybackProgress.emit(position: Long, duration: Long): ProgressSnapshot =
        observe(position, duration, seekRevision())

    /** 可控单调时钟：追平窗超时判定用，不依赖真实时间。 */
    private class FakeClock {
        @Volatile var nowMs: Long = 0
    }

    private fun timedProgress(startMs: Long = 0, clock: FakeClock = FakeClock()) =
        PlaybackProgress(startMs) { clock.nowMs }

    @Test
    fun `unknown startup keeps requested resume without inventing a duration`() {
        val cache = PlaybackProgress(42_000)
        assertEquals(ProgressSnapshot(42_000, 0), cache.emit(0, 0))
        assertEquals(ProgressSnapshot(0, 0), PlaybackProgress(-1).snapshot())
    }

    @Test
    fun `position can advance before a duration is known`() {
        val cache = PlaybackProgress(0)
        assertEquals(ProgressSnapshot(300, 0), cache.emit(300, -1))
        assertEquals(ProgressSnapshot(400, 120_000), cache.emit(400, 120_000))
        assertEquals(ProgressSnapshot(500, 120_000), cache.emit(500, -1))
    }

    @Test
    fun `EOF and transient unknown state retain the last complete snapshot`() {
        val cache = PlaybackProgress(0)
        cache.emit(120_000, 120_000)
        repeat(100) { assertEquals(ProgressSnapshot(120_000, 120_000), cache.emit(0, 0)) }
    }

    @Test
    fun `seek to zero followed by immediate close keeps zero and known duration`() {
        val cache = PlaybackProgress(0)
        cache.emit(45_000, 120_000)
        cache.seekTo(0)
        assertEquals(ProgressSnapshot(0, 120_000), cache.closeSnapshot())
    }

    @Test
    fun `one queued pre-seek poll cannot overwrite explicit zero`() {
        val cache = PlaybackProgress(0)
        cache.emit(45_000, 120_000)
        cache.seekTo(0)
        assertEquals(ProgressSnapshot(0, 120_000), cache.emit(45_100, 120_000))
        assertEquals(ProgressSnapshot(0, 120_000), cache.emit(0, 0))
        assertEquals(ProgressSnapshot(200, 120_000), cache.emit(200, 120_000))
    }

    @Test
    fun `an event already being handled cannot undo a newer seek`() {
        val cache = PlaybackProgress(0)
        cache.emit(45_000, 120_000)
        val oldRevision = cache.seekRevision()
        cache.seekTo(10_000)
        assertEquals(ProgressSnapshot(10_000, 120_000), cache.observe(46_000, 120_000, oldRevision))
        assertEquals(ProgressSnapshot(10_000, 120_000), cache.emit(46_100, 120_000))
        assertEquals(ProgressSnapshot(10_100, 120_000), cache.emit(10_100, 120_000))
    }

    @Test
    fun `resume seek target replaces the pre-seek startup sample`() {
        val cache = PlaybackProgress(42_000)
        cache.emit(0, 120_000)
        cache.seekTo(42_000)
        assertEquals(ProgressSnapshot(42_000, 120_000), cache.snapshot())
        cache.emit(0, 120_000)
        assertEquals(ProgressSnapshot(42_000, 120_000), cache.snapshot())
    }

    @Test
    fun `new sessions do not inherit previous media duration or final position`() {
        val previous = PlaybackProgress(0)
        previous.emit(400_000, 600_000)
        previous.closeSnapshot()
        val next = PlaybackProgress(12_000)
        assertEquals(ProgressSnapshot(12_000, 0), next.emit(0, 0))
        assertEquals(ProgressSnapshot(400_000, 600_000), previous.emit(3, 7))
        assertEquals(ProgressSnapshot(12_000, 0), next.snapshot())
    }

    @Test
    fun `system absolute seek to zero is saved without waiting for another engine event`() {
        val cache = PlaybackProgress(0)
        cache.emit(45_000, 120_000)
        val commands = mutableListOf<Long>()
        val controls = MediaSeekActions(
            positionMs = { error("Absolute seek must not poll position") },
            onSeekTo = { target -> cache.seekTo(target); commands += target },
        )
        controls.seekTo(0)
        // The state ticker has not run: this must contain the explicit target already.
        assertEquals(ProgressSnapshot(0, 120_000), cache.closeSnapshot())
        assertEquals(listOf(0L), commands)
    }

    @Test
    fun `system forward updates the session snapshot before immediate close`() {
        val cache = PlaybackProgress(0)
        cache.emit(45_000, 120_000)
        val commands = mutableListOf<Long>()
        val controls = MediaSeekActions(
            positionMs = { cache.snapshot().positionMs },
            onSeekTo = { target -> cache.seekTo(target); commands += target },
        )
        controls.forward()
        assertEquals(ProgressSnapshot(55_000, 120_000), cache.closeSnapshot())
        assertEquals(listOf(55_000L), commands)
    }

    @Test
    fun `system rewind to the start saves zero while the engine still reports its old position`() {
        val cache = PlaybackProgress(0)
        cache.emit(5_000, 120_000)
        val commands = mutableListOf<Long>()
        val controls = MediaSeekActions(
            positionMs = { cache.snapshot().positionMs },
            onSeekTo = { target -> cache.seekTo(target); commands += target },
        )
        controls.rewind()
        // A queued pre-seek sample also must not restore the old five-second position.
        cache.emit(5_000, 120_000)
        assertEquals(ProgressSnapshot(0, 120_000), cache.closeSnapshot())
        assertEquals(listOf(0L), commands)
    }

    @Test
    fun `close freezes exactly once despite concurrent state and repeated close calls`() {
        val cache = PlaybackProgress(0)
        cache.emit(100, 10_000)
        val start = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(8)
        val closers = AtomicInteger()
        try {
            val tasks = (0 until 32).map { index ->
                workers.submit {
                    start.await()
                    repeat(1000) {
                        if (index % 2 == 0) {
                            if (cache.closeSnapshot() != null) closers.incrementAndGet()
                        } else {
                            cache.emit(200, 10_000)
                        }
                    }
                }
            }
            start.countDown()
            tasks.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals(1, closers.get())
            val closed = cache.snapshot()
            assertTrue(cache.isClosed)
            assertNull(cache.closeSnapshot())
            cache.seekTo(0)
            cache.emit(999, 20_000)
            assertEquals(closed, cache.snapshot())
        } finally {
            workers.shutdownNow()
        }
    }

    // ---- 追平窗：seek 在途时拒绝旧位置采样（慢源回跳修复） ----

    @Test
    fun `stale samples are rejected while a slow seek is in flight`() {
        val clock = FakeClock()
        val cache = timedProgress(clock = clock)
        cache.emit(45_000, 120_000)
        cache.seekTo(60_000)
        // 慢源：seek 落地前引擎持续上报旧位置。旧口径只滤第一个采样，第二个
        // 起就把乐观更新覆盖回旧位置（进度条弹回）；追平窗内一律拒绝。
        // 首采样消化排队标志：无拒绝决策。
        assertEquals(60_000L, cache.emit(44_000, 120_000).positionMs)
        assertEquals(PlaybackProgress.CatchUpDecision.NONE, cache.catchUpDecision)
        clock.nowMs = 1_000
        assertEquals(60_000L, cache.emit(43_000, 120_000).positionMs)
        assertEquals(PlaybackProgress.CatchUpDecision.REJECTED, cache.catchUpDecision)
        assertEquals(60_000L, cache.catchUpDecisionTargetMs)
        clock.nowMs = 4_999
        assertEquals(60_000L, cache.emit(42_000, 120_000).positionMs)
        // 引擎追上（进入容差）：采纳并关窗，之后恢复正常。
        assertEquals(59_000L, cache.emit(59_000, 120_000).positionMs)
        assertEquals(PlaybackProgress.CatchUpDecision.CAUGHT_UP, cache.catchUpDecision)
        assertEquals(60_000L, cache.catchUpDecisionTargetMs)
        assertEquals(59_500L, cache.emit(59_500, 120_000).positionMs)
        assertEquals(PlaybackProgress.CatchUpDecision.NONE, cache.catchUpDecision)
    }

    @Test
    fun `catch-up tolerance boundary matches the UI proximity threshold`() {
        val cache = timedProgress()
        cache.emit(45_000, 120_000)
        cache.seekTo(60_000)
        cache.emit(45_000, 120_000)
        // 偏差恰为容差 1500ms：不算追上（严格小于），继续拒绝。
        assertEquals(60_000L, cache.emit(58_500, 120_000).positionMs)
        // 再近 1ms：追上，采纳。
        assertEquals(58_501L, cache.emit(58_501, 120_000).positionMs)
    }

    @Test
    fun `overshoot within tolerance also catches up`() {
        val cache = timedProgress()
        cache.emit(10_000, 120_000)
        cache.seekTo(10_000)
        // 第一个采样消化排队标志、保持显式目标；引擎冲过目标（seek 落地时的
        // 常见形态）在容差内 → 第二个采样即采纳，不会被当成「偏差过大」拒掉。
        assertEquals(10_000L, cache.emit(11_499, 120_000).positionMs)
        assertEquals(11_499L, cache.emit(11_499, 120_000).positionMs)
    }

    @Test
    fun `timeout releases the window and adopts the stale position`() {
        val clock = FakeClock()
        val cache = timedProgress(clock = clock)
        cache.emit(45_000, 120_000)
        cache.seekTo(60_000)
        assertEquals(60_000L, cache.emit(44_000, 120_000).positionMs)
        // 超时（>= 5s）：关窗采纳旧位置——seek 迟迟不落地时显示回到真实位置，
        // 不冻结在目标位。
        clock.nowMs = 5_000
        assertEquals(44_000L, cache.emit(44_000, 120_000).positionMs)
        assertEquals(PlaybackProgress.CatchUpDecision.TIMED_OUT, cache.catchUpDecision)
        assertEquals(60_000L, cache.catchUpDecisionTargetMs)
        assertEquals(43_000L, cache.emit(43_000, 120_000).positionMs)
    }

    @Test
    fun `second seek resets the catch-up window to the newest target`() {
        val clock = FakeClock()
        val cache = timedProgress(clock = clock)
        cache.emit(45_000, 120_000)
        cache.seekTo(60_000)
        cache.emit(44_000, 120_000)
        // 拖动中反复提交：窗口以最新目标重置——距旧目标 60000 仅 16 秒、
        // 距新目标 30000 14 秒的采样同样按「未追上」拒绝。
        cache.seekTo(30_000)
        cache.emit(44_000, 120_000)
        assertEquals(30_000L, cache.emit(44_000, 120_000).positionMs)
        // 新目标追上 → 采纳。
        assertEquals(30_500L, cache.emit(30_500, 120_000).positionMs)
    }

    @Test
    fun `fast seek keeps the optimistic target through the first sample and advances after`() {
        val cache = timedProgress()
        cache.emit(45_000, 120_000)
        cache.seekTo(60_000)
        // 快源：第一个采样即已≈目标 → 保持显式目标（含排队的 seek 前采样），
        // 窗口关闭；第二个采样起正常推进，不回跳也不粘连。
        assertEquals(60_000L, cache.emit(60_000, 120_000).positionMs)
        assertEquals(PlaybackProgress.CatchUpDecision.NONE, cache.catchUpDecision)
        assertEquals(60_200L, cache.emit(60_200, 120_000).positionMs)
        // 偏差在容差内 → 判定追平、关窗；此后无决策。
        assertEquals(PlaybackProgress.CatchUpDecision.CAUGHT_UP, cache.catchUpDecision)
        assertEquals(60_400L, cache.emit(60_400, 120_000).positionMs)
        assertEquals(PlaybackProgress.CatchUpDecision.NONE, cache.catchUpDecision)
    }

    @Test
    fun `plain playback without any seek is unaffected`() {
        val cache = timedProgress()
        assertEquals(300L, cache.emit(300, 120_000).positionMs)
        assertEquals(600L, cache.emit(600, 120_000).positionMs)
        assertEquals(900L, cache.emit(900, 120_000).positionMs)
    }
}
