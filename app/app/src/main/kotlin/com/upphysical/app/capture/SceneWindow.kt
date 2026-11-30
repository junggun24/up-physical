package com.upphysical.app.capture

import com.upphysical.app.pose.MotionRange

internal data class SceneWindow(val range: MotionRange, val anchorUs: Long)

internal fun sceneWindow(positionMs: Long, durationMs: Long): SceneWindow {
    require(durationMs in 1..Long.MAX_VALUE / 1_000)
    val position = positionMs.coerceIn(0, durationMs)
    val marginMs = 5_000L
    val startMs = (position - marginMs).coerceAtLeast(0)
    val endMs = (position + marginMs).coerceAtMost(durationMs)
    // Null means through EOF, including the last frame if container durations are rounded.
    val range = MotionRange(startMs * 1_000, endMs.takeIf { it < durationMs }?.times(1_000))
    return SceneWindow(range, position.coerceAtMost(durationMs - 1) * 1_000)
}
