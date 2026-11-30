package com.upphysical.app.tennis

import kotlin.math.abs

/** Open a saved impact at its observed end frame. Manual inspection follows the user's cursor. */
internal fun reviewFrameIndex(positions: List<Long>, cursorUs: Long, contactUs: Long?): Int? {
    if (contactUs != null) positions.indexOf(contactUs).takeIf { it >= 0 }?.let { return it }
    return positions.indices.minByOrNull { abs(positions[it] - cursorUs) }
}
