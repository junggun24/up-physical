package com.upphysical.app.capture

import com.upphysical.app.pose.PersonTarget
import com.upphysical.app.pose.PersonTorso
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AutomaticPersonTest {
    private fun person(time: Long, color: Int = 0x1155aa) =
        PersonTarget(time, .1f, .2f, .6f, .9f, color, color)

    private fun athlete(second: Int, x: Float, shade: Int) = PersonTarget(second * 1_000_000L,
        x-.07f,.4f,x+.07f,.85f,0x333333,shade * 0x010101,PersonTorso(x,.58f,.09f,.13f))

    @Test fun intermediateObservationsCanConfirmAMovingPlayerWhoseShortsChangeBrightness() {
        val start = athlete(1,.25f,65)
        val middle = athlete(4,.34f,188)
        val end = athlete(7,.52f,220)
        assertNull(automaticPerson(listOf(start,middle,end).map(::listOf)))
        val observations = listOf(start,middle,end,athlete(2,.27f,92),athlete(6,.47f,209))
        assertEquals(start,automaticPerson(observations.map(::listOf)))
    }

    @Test fun matchingClothingDoesNotBridgeAnAbruptCutOrResolveTwoVisiblePlayers() {
        val start = athlete(1,.12f,80)
        val near = athlete(2,.14f,84)
        val cut = athlete(3,.80f,85)
        val end = athlete(4,.82f,83)
        assertNull(automaticPerson(listOf(start,near,cut,end).map(::listOf)))
        assertNull(automaticPerson(listOf(listOf(start),listOf(near),listOf(cut,end))))
    }

    @Test fun choosesTheSingleConsistentPersonAcrossSamples() {
        val first = person(100)
        assertEquals(first, automaticPerson(listOf(emptyList(), listOf(first), listOf(person(800)))))
    }

    @Test fun abstainsWhenTargetsAreMissingAmbiguousOrChangeAppearance() {
        val first = person(100)
        assertNull(automaticPerson(emptyList()))
        assertNull(automaticPerson(listOf(emptyList(), listOf(first), emptyList())))
        assertNull(automaticPerson(listOf(listOf(first), listOf(person(500), person(500)))))
        assertNull(automaticPerson(listOf(listOf(first), listOf(person(500, 0xff2200)))))
        val distantPerson = first.copy(anchorUs = 800, left = .87f, right = .92f, top = .6f, bottom = .72f)
        assertNull(automaticPerson(listOf(listOf(first), listOf(distantPerson))))
    }
}
