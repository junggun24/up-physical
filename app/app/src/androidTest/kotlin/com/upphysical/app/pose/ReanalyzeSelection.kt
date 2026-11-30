package com.upphysical.app.pose

import android.content.Context
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.capture.requireUuid
import com.upphysical.motion.MotionJson
import kotlinx.serialization.json.jsonObject

/** Explicit device QA action; keep the previous completed generation for paired comparison. */
internal suspend fun applyVerifiedImprovement(context: Context, captureId: String): String {
    requireUuid(captureId)
    val captures = CaptureRepository(context)
    val source = captures.sourceUri(captureId)
    val manifest = captures.store.read(captureId)
    val motions = LocalMotionRepository(context)
    check(motions.pendingRange(captureId) == null) { "Analysis is already pending" }
    val prior = checkNotNull(motions.completedCoverage(captureId))
    val target = checkNotNull(motions.completedTarget(captureId))
    val range = motions.completedRange(captureId)
    val prepared = motions.prepare(manifest, source, range, target, onProgress = {})
    try {
        val pointer = MotionJson.parseToJsonElement(prepared.pointer.readText()).jsonObject
        val next = MotionJson.decodeFromString<TrackingCoverage>(pointer.getValue("coverage").toString())
        check(next.total == prior.total && next.observed > prior.observed) { "Not publishing: before=$prior after=$next" }
        motions.publish(prepared)
        return "PASS before=$prior after=$next"
    } finally {
        motions.discard(prepared)
    }
}
