package com.upphysical.app.capture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PickerHitTest {
    @Test fun tapSelectsOnlyAnUnambiguousNumberedPerson() {
        val people = listOf(PickerBox(.1f, .1f, .6f, .8f), PickerBox(.4f, .2f, .9f, .9f))
        assertEquals(0, personAt(.2f, .2f, people))
        assertEquals(1, personAt(.8f, .3f, people))
        assertNull(personAt(.5f, .5f, people))
        assertNull(personAt(.95f, .5f, people))
    }
}
