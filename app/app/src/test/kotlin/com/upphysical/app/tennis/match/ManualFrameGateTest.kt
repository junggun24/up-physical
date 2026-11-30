package com.upphysical.app.tennis.match

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ManualFrameGateTest {
    @Test fun readyOrEndedAloneDoesNotEstablishDisplayedFrame() {
        val ready=ManualFrameGate().onReady(true)
        assertFalse(ready.canMark)
        assertTrue(ready.onFrameRendered().canMark)
    }
    @Test fun seekingMustInvalidatePriorFrameUntilNewFrameActuallyRenders() {
        val shown=ManualFrameGate().onReady(true).onFrameRendered()
        val seeking=shown.onSeek()
        assertFalse(seeking.canMark)
        assertFalse(seeking.onReady(true).canMark)
        assertTrue(seeking.onFrameRendered().canMark)
    }
    @Test fun bufferingOrErrorBlocksMarkEvenIfAnOlderFrameExists() {
        val shown=ManualFrameGate().onReady(true).onFrameRendered()
        assertFalse(shown.onReady(false).canMark)
        assertFalse(shown.onError().canMark)
        assertFalse(shown.onError().onReady(true).canMark)
    }
}
