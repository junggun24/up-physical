package com.upphysical.app.capture

internal fun pickerSceneTimes(firstUs: Long, lastUs: Long, sceneUs: Long?, chosenUs: Long?): List<Long> {
    val exactUs = chosenUs ?: sceneUs
    if (exactUs != null) return listOf(exactUs.coerceIn(firstUs, lastUs))
    // Look away from opening titles first, then cover the rest of the video.
    val spanUs = lastUs - firstUs
    return listOf(1, 4, 7, 2, 6, 0, 8).map { eighth ->
        firstUs + (spanUs / 8) * eighth + (spanUs % 8) * eighth / 8
    }.distinct()
}
