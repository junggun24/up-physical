package com.upphysical.app.capture

import com.upphysical.app.pose.MotionRange
import kotlin.test.Test
import kotlin.test.assertEquals

class SceneWindowTest {
    @Test fun includesBothSidesOfTheTappedPlaybackTime() {
        val scene = sceneWindow(42_123, 90_000)
        assertEquals(42_123_000L, scene.anchorUs)
        assertEquals(MotionRange(37_123_000, 47_123_000), scene.range)
    }

    @Test fun limitsTheWindowToTheSourceAtBothEnds() {
        assertEquals(MotionRange(0, 6_000_000), sceneWindow(1_000, 8_000).range)
        val end = sceneWindow(8_000, 8_000)
        assertEquals(MotionRange(3_000_000, null), end.range)
        assertEquals(7_999_000L, end.anchorUs)
        assertEquals(end, sceneWindow(10_000, 8_000))
        assertEquals(MotionRange(), sceneWindow(500, 1_000).range)
    }
}
