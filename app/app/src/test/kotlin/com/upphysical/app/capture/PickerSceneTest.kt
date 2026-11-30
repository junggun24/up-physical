package com.upphysical.app.capture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PickerSceneTest {
    @Test fun wholeVideoSamplesBothEarlierAndLaterScenesWhenOpeningFrameIsEmpty() {
        val times = pickerSceneTimes(0, 40_000_000, sceneUs = null, chosenUs = null)
        assertTrue(times.size in 3..8)
        assertTrue(times.any { it in 1..10_000_000 })
        assertTrue(times.any { it in 30_000_000..40_000_000 })
        assertEquals(times.distinct(), times)
    }

    @Test fun playbackReferenceIsExactUntilUserMovesItWithinTheFixedScene() {
        assertEquals(listOf(12_340_000L), pickerSceneTimes(8_000_000, 18_000_000, 12_340_000, null))
        assertEquals(listOf(9_000_000L), pickerSceneTimes(8_000_000, 18_000_000, 12_340_000, 9_000_000))
        assertEquals(listOf(18_000_000L), pickerSceneTimes(8_000_000, 18_000_000, 19_000_000, null))
    }

    @Test fun singleFrameRangeAndManualWholeVideoSeekDoNotTriggerExtraSamples() {
        assertEquals(listOf(73L), pickerSceneTimes(73, 73, null, null))
        assertEquals(listOf(42L), pickerSceneTimes(0, 90, null, 42))
    }
}
