package com.upphysical.motion

/** Each play/resume starts at the chosen pose timestamp on the platform's monotonic clock. */
class PlaybackRun(
    private val startPositionUs: Long,
    private val durationUs: Long,
    private val startedAtNanos: Long,
) {
    init {
        require(startPositionUs in 0..durationUs && startedAtNanos >= 0)
    }

    fun positionAt(nowNanos: Long): Long {
        val elapsedUs = (nowNanos.coerceAtLeast(startedAtNanos) - startedAtNanos) / 1_000
        return startPositionUs + minOf(elapsedUs, durationUs - startPositionUs)
    }
}
