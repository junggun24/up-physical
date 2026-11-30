package com.upphysical.app.motionviewer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FloorReviewTimelineTest {
    @Test
    fun selectsTheSameSourceFrameAtTheSameTimeForBothModels() {
        val timestamps = longArrayOf(0, 16_666, 33_333, 50_000)
        assertEquals(0, floorReviewFrame(timestamps, 16_665))
        assertEquals(1, floorReviewFrame(timestamps, 16_666))
        assertEquals(1, floorReviewFrame(timestamps, 33_332))
        assertEquals(2, floorReviewFrame(timestamps, 33_333))
        assertEquals(3, floorReviewFrame(timestamps, 66_667))
    }
    @Test
    fun preservesAllFramesOfTheNative25FpsSample() {
        val timestamps = floorReviewTimestamps(380, 25, 15_200_000L)
        assertEquals(380, timestamps.size)
        assertEquals(15_160_000L, timestamps.last())
        assertFailsWith<IllegalArgumentException> { floorReviewTimestamps(380, 30, 15_200_000L) }
    }
}
