package com.dvplayer.app

import java.util.concurrent.atomic.AtomicReference

internal data class ProgressSnapshot(val positionMs: Long, val durationMs: Long)

/** Per-session event cache. Reading or freezing it never calls the playback engine. */
internal class PlaybackProgress(startPositionMs: Long) {
    private data class Value(
        val snapshot: ProgressSnapshot,
        val seekRevision: Long = 0,
        val skipQueuedSample: Boolean = false,
        val closed: Boolean = false,
    )

    private val value = AtomicReference(Value(ProgressSnapshot(startPositionMs.coerceAtLeast(0), 0)))

    val isClosed: Boolean get() = value.get().closed
    fun snapshot(): ProgressSnapshot = value.get().snapshot
    fun seekRevision(): Long = value.get().seekRevision

    fun observe(positionMs: Long, durationMs: Long, revision: Long): ProgressSnapshot {
        return value.updateAndGet { previous ->
            if (previous.closed || previous.seekRevision != revision) return@updateAndGet previous
            val duration = durationMs.takeIf { it > 0 } ?: previous.snapshot.durationMs
            // A poll already in flight when seek was requested can arrive after the command.
            // Keep the explicit target for that first sample, including an intentional zero.
            val position = when {
                previous.skipQueuedSample -> previous.snapshot.positionMs
                durationMs <= 0 && positionMs <= 0 -> previous.snapshot.positionMs
                else -> positionMs.coerceAtLeast(0)
            }
            previous.copy(snapshot = ProgressSnapshot(position, duration), skipQueuedSample = false)
        }.snapshot
    }

    fun seekTo(positionMs: Long): ProgressSnapshot = value.updateAndGet { previous ->
        if (previous.closed) previous else previous.copy(
            snapshot = previous.snapshot.copy(positionMs = positionMs.coerceAtLeast(0)),
            seekRevision = previous.seekRevision + 1,
            skipQueuedSample = true,
        )
    }.snapshot

    /** Only the first caller receives the final progress; later events cannot change it. */
    fun closeSnapshot(): ProgressSnapshot? {
        while (true) {
            val previous = value.get()
            if (previous.closed) return null
            if (value.compareAndSet(previous, previous.copy(closed = true))) return previous.snapshot
        }
    }
}
