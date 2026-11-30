package com.upphysical.app.pose

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AnalysisPhase { Idle, Running, Complete, Paused, Failed }

data class AnalysisStatus(
    val phase: AnalysisPhase = AnalysisPhase.Idle,
    val runId: String? = null,
    val captureId: String? = null,
    val stage: String = "",
    val progress: Float = 0f,
)

/** Reserve the one video decoder before Android asynchronously delivers the start intent. */
internal class AnalysisRuns {
    private val current = MutableStateFlow(AnalysisStatus())
    val state = current.asStateFlow()

    @Synchronized fun begin(runId: String, captureId: String): Boolean {
        if (current.value.phase == AnalysisPhase.Running) return false
        current.value = AnalysisStatus(AnalysisPhase.Running, runId, captureId, "3D 분석 준비 중")
        return true
    }

    @Synchronized fun update(runId: String, stage: String, progress: Float) {
        val old = current.value
        if (old.runId == runId && old.phase == AnalysisPhase.Running) {
            current.value = old.copy(stage = stage, progress = progress.coerceIn(0f, 1f))
        }
    }

    @Synchronized fun finish(runId: String, phase: AnalysisPhase, message: String) {
        require(phase in setOf(AnalysisPhase.Complete, AnalysisPhase.Paused, AnalysisPhase.Failed))
        val old = current.value
        if (old.runId == runId && old.phase == AnalysisPhase.Running) {
            current.value = old.copy(phase = phase, stage = message,
                progress = if (phase == AnalysisPhase.Complete) 1f else old.progress)
        }
    }
}
