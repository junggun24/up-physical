package com.upphysical.app.motionviewer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PlaybackReadoutTest {
    private val ready = DisplayStatus(PoseStatus.Ready)
    private val held = DisplayStatus(PoseStatus.Held, referenceUs = 1_300_000)
    private val estimated = DisplayStatus(PoseStatus.Partial, inferred = true, neutralLimbs = true)

    @Test fun textDoesNotAlternateWithQualityDuringPlaybackOrDragging() {
        for ((playing, scrubbing) in listOf(true to false, false to true)) {
            val labels = listOf(ready, held, estimated, DisplayStatus(PoseStatus.Missing)).mapIndexed { i, status ->
                status.label(i * 600_000L, 0, playing, scrubbing)
            }
            assertEquals(1, labels.distinct().size)
        }
    }

    @Test fun pausedFrameExplainsItsOwnQualityAndSourceTime() {
        assertTrue(held.label(2_000_000, 4_000_000, false, false).contains("마지막 관측 자세(5.300초)"))
        assertTrue(estimated.label(0, 0, false, false).contains("보간"))
        assertNotEquals(ready.label(0, 0, false, false), estimated.label(0, 0, false, false))
    }

    @Test fun playingClockChangesOncePerSecondAndPauseRetainsTenths() {
        assertEquals("1:00", playbackLabel(60_100_000, true))
        assertEquals("1:00", playbackLabel(60_999_999, true))
        assertEquals("1:01", playbackLabel(61_000_000, true))
        assertEquals("1:00.9", playbackLabel(60_999_999, false))
    }
    @Test fun correctedPlaybackIsExplicitWhenPausedWithoutChangingThePlayingLabel() {
        val corrected=DisplayStatus(PoseStatus.Ready,rotationAdjusted=true)
        assertTrue(corrected.label(0,0,false,false).contains("보정 재생"))
        assertEquals(ready.label(0,0,true,false),corrected.label(0,0,true,false))
        assertTrue(held.copy(rotationAdjusted=true).label(0,0,false,false).contains("보정 재생"))
    }

}
