package com.upphysical.app.share

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ClipRangeTest {
    @Test fun `clip keeps the exact requested original timeline in milliseconds`() {
        val range = ClipRange(12_345, 18_456)
        range.validateFor(20_000)
        assertEquals(6_111L, range.durationMs)
        assertEquals(12_345L, range.startMs)
        assertEquals(18_456L, range.endMs)
    }

    @Test fun `rejects negative empty reversed and over limit clips`() {
        for ((start, end) in listOf(-1L to 1L, 5L to 5L, 8L to 7L, 0L to 60_001L, Long.MAX_VALUE to Long.MIN_VALUE)) {
            assertFailsWith<IllegalArgumentException> { ClipRange(start, end) }
        }
        ClipRange(0, 60_000).validateFor(60_000)
    }

    @Test fun `rejects selections outside the actual source and invalid duration`() {
        assertFailsWith<IllegalArgumentException> { ClipRange(0, 500).validateFor(499) }
        assertFailsWith<IllegalArgumentException> { ClipRange(0, 1).validateFor(0) }
        assertFailsWith<IllegalArgumentException> { ClipRange(10, 20).validateFor(10) }
    }

    @Test fun `initial clip has a safe length even for subsecond and long sources`() {
        assertEquals(ClipRange(0, 400), ClipRange.initial(400))
        assertEquals(ClipRange(0, 10_000), ClipRange.initial(500_000))
        assertFailsWith<IllegalArgumentException> { ClipRange.initial(0) }
    }

    @Test fun `seconds input uses exact milliseconds without silently rounding`() {
        assertEquals(ClipRange(12_345, 18_456), clipRangeFromSeconds("12.345", "18.456"))
        assertEquals(ClipRange(0, 1_000), clipRangeFromSeconds(" 0 ", "1"))
        for (bad in listOf("", "NaN", "Infinity", "1e4", "-1", "1.0001", "99999999999999999999")) {
            assertFailsWith<IllegalArgumentException>(bad) { clipRangeFromSeconds(bad, "20") }
        }
    }
}
