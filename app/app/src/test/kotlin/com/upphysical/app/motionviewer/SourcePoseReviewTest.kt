package com.upphysical.app.motionviewer

import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionLandmark
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourcePoseReviewTest {
    private val points = List(33) { MotionLandmark(.4, .5, 0.0, .9) }

    @Test fun comparisonSelectsClosestRecordedTimeAndPreservesAnExplicitMiss() {
        val track = track(MotionFrame(0, points, points), MotionFrame(40_000, null), MotionFrame(80_000, points, points))

        assertEquals(40_000L, track.poseReviewSample(29_000)?.timestampUs)
        assertNull(track.poseReviewSample(40_000)?.imageLandmarks)
        assertEquals(80_000L, track.poseReviewSample(76_000)?.timestampUs)
        assertNull(track.poseReviewSample(200_000))
    }

    @Test fun lineEndsRequireVisibleInBoundsImageCoordinates() {
        val measured = points.toMutableList().apply {
            this[15] = MotionLandmark(.4, .5, 0.0, .2)
            this[28] = MotionLandmark(1.1, .5, 0.0, .9)
        }
        val result = sourcePoseEvidence(MotionFrame(80_000, points, measured))

        assertTrue(11 to 13 in result.links)
        assertFalse(13 to 15 in result.links)
        assertFalse(26 to 28 in result.links)
        assertEquals(listOf("왼쪽 손목", "오른쪽 발목"), result.uncertainExtremities)
    }

    @Test fun legacyAndMissingFramesProvideNoImageEvidence() {
        assertTrue(sourcePoseEvidence(MotionFrame(0, points)).links.isEmpty())
        assertTrue(sourcePoseEvidence(MotionFrame(0, null)).uncertainExtremities.isEmpty())
    }

    private fun track(vararg frames: MotionFrame) = object : MotionFrameSource {
        override val durationUs = 250_000L
        override fun frameAt(positionUs: Long) = frames.lastOrNull { it.timestampUs <= positionUs }
        override fun nextRecordedUs(afterUs: Long, throughUs: Long) =
            frames.firstOrNull { it.timestampUs > afterUs && it.timestampUs <= throughUs }?.timestampUs
    }
}
