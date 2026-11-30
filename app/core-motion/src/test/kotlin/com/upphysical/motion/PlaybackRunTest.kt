package com.upphysical.motion

import kotlin.test.Test
import kotlin.test.assertEquals

class PlaybackRunTest {
    @Test fun `irregular render ticks track elapsed time from the selected position`() {
        val play = PlaybackRun(1_000_000, 9_000_000, 20_000)
        assertEquals(1_000_000L, play.positionAt(20_000))
        assertEquals(1_437_001L, play.positionAt(437_021_000))
        val resumed = PlaybackRun(play.positionAt(437_021_000), 9_000_000, 9_000_000_000)
        assertEquals(1_438_001L, resumed.positionAt(9_001_000_000))
        assertEquals(9_000_000L, resumed.positionAt(99_000_000_000))
    }

    @Test fun `end of long timeline saturates without adding past the long maximum`() {
        val play = PlaybackRun(Long.MAX_VALUE - 3, Long.MAX_VALUE, 5_000)
        assertEquals(Long.MAX_VALUE, play.positionAt(15_000))
    }
}
