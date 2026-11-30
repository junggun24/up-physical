package com.upphysical.app.tennis

import com.upphysical.app.pose.CropBox
import com.upphysical.app.pose.codedRegion
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RacketRimTest {
    @Test fun sameScreenRegionUsesCorrectCodedPixelsAtEachRotation() {
        val c = CropBox(7, 13, 48, 54)
        assertEquals(c, codedRegion(c, 120, 80, 0))
        assertEquals(CropBox(13, 32, 54, 73), codedRegion(c, 120, 80, 90))
        assertEquals(CropBox(72, 26, 113, 67), codedRegion(c, 120, 80, 180))
        assertEquals(CropBox(66, 7, 107, 48), codedRegion(c, 120, 80, 270))
    }

    @Test fun closedRimSupportsHandleEvenWhenOtherHandIsNearCenterOfBox() {
        val w = 112
        val h = 68
        val model = RimBounds(8.0, 11.0, 103.0, 57.0)
        val hands = listOf(RimGrip(15, 70.0, 35.0), RimGrip(16, 8.0, 34.0))
        val gray = IntArray(w*h) { 155 }
        for (y in 0 until h) for (x in 0 until w) {
            val radius = hypot((x - 77.0)/25, (y - 34.0)/21)
            if (abs(radius - 1.0) < .07 || (x in 8..51 && abs(y - 34) < 2)) gray[y*w + x] = 35
        }
        val result = checkNotNull(fitRacketRim(gray, w, h, model, hands))
        assertEquals(16, result.hand)
        assertTrue(hypot(result.x-77, result.y-34) <= 5)
        assertNull(fitRacketRim(gray, w, h, model, listOf(RimGrip(15, 8.0, 34.0), RimGrip(16, 8.0, 34.0))))
        assertNull(fitRacketRim(IntArray(w*h) { 155 }, w, h, model, hands))
        val stripe = IntArray(w*h) { if (it/w in 32..35) 30 else 180 }
        assertNull(fitRacketRim(stripe, w, h, model, hands))
    }
}
