package com.dvplayer.player

/** Keeps absolute and relative system-media seeks on the owning session's seek path. */
class MediaSeekActions(
    private val positionMs: () -> Long,
    private val onSeekTo: (Long) -> Unit,
) {
    fun seekTo(positionMs: Long) = onSeekTo(positionMs.coerceAtLeast(0))

    fun forward() = seekTo(positionMs().coerceIn(0, Long.MAX_VALUE - STEP_MS) + STEP_MS)

    fun rewind() = seekTo((positionMs().coerceAtLeast(0) - STEP_MS).coerceAtLeast(0))

    private companion object {
        const val STEP_MS = 10_000L
    }
}
