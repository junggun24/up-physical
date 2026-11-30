package com.upphysical.app.matchplay

import kotlin.test.*

class PlayFormsTest {
    @Test fun `Korean court time is converted to an unambiguous UTC instant`() {
        assertEquals("2026-11-19T10:00:00Z", parsePlayStart("2026-11-19 19:00"))
        assertEquals("2026-11-18T15:30:00Z", parsePlayStart("2026-11-19 00:30"))
    }
    @Test fun `invalid calendar times and ambiguous formats are rejected`() {
        for (input in listOf("2026-02-30 19:00", "2026-11-19 25:00", "11/19/2026", "", "2026-11-19T19:00Z")) {
            assertFailsWith<IllegalArgumentException>(input) { parsePlayStart(input) }
        }
    }
    @Test fun `team selection covers exactly the current accepted roster`() {
        val roster = listOf("a", "b", "c", "d")
        assertEquals(listOf("b", "d") to listOf("a", "c"), selectedPlayTeams(roster, 4, setOf("d", "b")))
        assertFailsWith<IllegalArgumentException> { selectedPlayTeams(roster, 4, setOf("a", "outsider")) }
        assertFailsWith<IllegalArgumentException> { selectedPlayTeams(roster.take(3), 4, setOf("a", "b")) }
        assertFailsWith<IllegalArgumentException> { selectedPlayTeams(listOf("a", "a"), 2, setOf("a")) }
        assertFailsWith<IllegalArgumentException> { selectedPlayTeams(roster, 4, setOf("a")) }
    }
}
