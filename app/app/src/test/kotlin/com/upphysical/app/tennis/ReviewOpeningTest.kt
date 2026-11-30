package com.upphysical.app.tennis

import kotlin.test.Test
import kotlin.test.assertEquals

class ReviewOpeningTest {
    @Test fun automaticReviewOpensTheContactFrameAndManualReviewStaysAtTheCursor() {
        val times = listOf(3_483_333L, 3_500_000L, 3_516_666L)
        assertEquals(2, reviewFrameIndex(times, 3_500_000L, 3_516_666L))
        assertEquals(1, reviewFrameIndex(times, 3_504_000L, null))
        assertEquals(1, reviewFrameIndex(times, 3_504_000L, 99_000_000L))
        assertEquals(null, reviewFrameIndex(emptyList(), 0L, null))
    }
}
