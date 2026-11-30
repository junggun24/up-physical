package com.upphysical.app.tennis

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TennisImpactTest {
    private val times = listOf(0L, 16_000, 32_000, 48_000, 64_000, 80_000)
    private val racket = EquipmentBox(.43f, .44f, .54f, .55f, .8f)
    private fun ball(x: Float, y: Float) = EquipmentBox(x-.005f,y-.005f,x+.005f,y+.005f,.8f)
    private val turn = times.map { us ->
        val ms = (us - 40_000) / 1000f
        val box = if (ms < 0) ball(.5f, .5f + .001f * ms) else ball(.5f + .004f * ms, .5f)
        ImpactSample(us, box, racket)
    }
    @Test fun changingPathAtRacketGivesBracketInOriginalTimeline() {
        val hit = assertNotNull(impactFromSamples(turn, 1000, 660))
        assertEquals(32_000L,hit.fromUs)
        assertEquals(48_000L,hit.throughUs)
        assertTrue(kotlin.math.abs(hit.x - .5f) < .002f && kotlin.math.abs(hit.y - .5f) < .002f)
    }
    @Test fun overlapOrMissingEvidenceAloneGivesNoMarker() {
        assertNull(impactFromSamples(turn.map { it.copy(ball=ball(.5f,.5f)) },1000,660))
        assertNull(impactFromSamples(turn.map { it.copy(racket=null) },1000,660))
        assertNull(impactFromSamples(turn.drop(1),1000,660))
        assertNull(impactFromSamples(turn.map { it.copy(ball=ball(.45f+it.us*.000001f,.5f)) },1000,660))
        assertNull(impactFromSamples(turn.map { it.copy(racket=EquipmentBox(.1f,.1f,.2f,.2f,.9f)) },1000,660))
        assertNull(impactFromSamples(turn.map { if(it.us >= 48_000) it.copy(us=it.us+80_000) else it },1000,660))
    }
}
