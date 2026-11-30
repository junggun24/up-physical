package com.upphysical.app.pose

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnalysisRunsTest {
    @Test fun aQueuedOrRunningJobOwnsTheSlotUntilCleanupFinishes() {
        val runs = AnalysisRuns()
        assertTrue(runs.begin("first", "clip"))
        assertFalse(runs.begin("other", "another"))
        assertEquals("first", runs.state.value.runId)
        runs.update("first", "중간", .5f)
        assertEquals(.5f, runs.state.value.progress)
        runs.finish("first", AnalysisPhase.Paused, "멈춤")
        assertTrue(runs.begin("other", "another"))
        runs.update("first", "stale", .9f)
        runs.finish("first", AnalysisPhase.Complete, "stale")
        assertEquals("other", runs.state.value.runId)
        assertEquals(AnalysisPhase.Running, runs.state.value.phase)
    }

    @Test fun completionRefersToTheCaptureThatWasPublished() {
        val runs = AnalysisRuns()
        runs.begin("job", "clip")
        runs.finish("job", AnalysisPhase.Complete, "완료")
        assertEquals("clip", runs.state.value.captureId)
        assertEquals(1f, runs.state.value.progress)
        assertTrue(runs.begin("next", "clip"))
    }
}
