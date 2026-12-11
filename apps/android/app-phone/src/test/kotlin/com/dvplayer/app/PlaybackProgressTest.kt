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
}
