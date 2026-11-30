package com.upphysical.app.tennis

import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionLandmark
import kotlin.test.Test
import kotlin.test.assertEquals

class TennisSceneTimesTest {
    private val points = List(33) { MotionLandmark(.5, .5, 0.0, .9) }
    private val source = object : MotionFrameSource {
        val times = listOf(0L, 33_000L, 91_000L, 250_000L)
        override val durationUs = 260_000L
        override fun nextRecordedUs(afterUs: Long, throughUs: Long) =
            times.firstOrNull { it > afterUs && it <= throughUs }
        override fun frameAt(positionUs: Long) = MotionFrame(positionUs, points,
            points.takeUnless { positionUs == 33_000L })
    }

    @Test fun keepsExactStoredTimestampsEvenWhenImageLandmarksAreMissing() {
        assertEquals(listOf(0L, 33_000L, 91_000L), tennisScenePoses(source, 20_000L).map { it.timestampUs })
    }

    @Test fun includesAvailableEndFrameWithoutReusingPreviousObservation() {
        assertEquals(listOf(250_000L), tennisScenePoses(source, source.durationUs).map { it.timestampUs })
    }
}
