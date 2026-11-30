package com.upphysical.app.pose

import android.content.Context
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.capture.PersonPickerRequest
import com.upphysical.app.capture.PersonPreviewSession
import com.upphysical.app.capture.pickerSceneTimes
import com.upphysical.app.capture.sampleAutomaticPerson
import com.upphysical.motion.ChunkedMotionTimeline
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionJson
import com.upphysical.motion.MotionPreview
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Run the ordinary analysis writer against the retained source and check continuity before publication. */
internal suspend fun repairPersonContinuity(context: Context, id: String): String = withContext(Dispatchers.IO) {
    val captures = CaptureRepository(context)
    val manifest = captures.store.read(id)
    val source = captures.sourceUri(id)
    val motion = LocalMotionRepository(context)
    val prior = motion.openSaved(manifest)
    val priorTarget = motion.completedTarget(id)
    val range = motion.completedRange(id)
    val video = manifest.video
    check(motion.pendingRange(id) == null) { "Capture has a pending analysis" }
    val progress = File(context.cacheDir, "people-qa-$id.txt")
    progress.writeText("Preparing ${video.durationMs} ms of original source\n")
    val target = priorTarget ?: PersonPreviewSession(context,
        PersonPickerRequest(id, source, video.durationMs, range, video.height, video.rotationDegrees)).use { session ->
        val lastUs = (range.endUs ?: video.durationMs * 1_000L) - 1000L
        val (chosen, samples) = sampleAutomaticPerson(pickerSceneTimes(range.startUs, lastUs, null, null)) { us ->
            val frame = session.load(us) {}
            frame.bitmap.recycle()
            frame.people
        }
        checkNotNull(chosen) { "Automatic intake opened a picker: ${samples.mapValues { it.value.size }}" }
    }
    var reported = -1
    val prepared = motion.prepare(manifest, source, range, target, onStage = { progress.appendText("$it\n") }) {
        val percent = (it * 100).toInt().coerceIn(0, 100)
        if (reported < 0 || percent / 10 > reported / 10) {
            progress.appendText("Pose $percent%\n")
            reported = percent
        }
    }
    try {
        val index = prepared.index
        check(index.sourceSha256 == video.sha256 && index.modelId == SELECTED_POSE_MODEL_ID)
        val preview = ChunkedMotionTimeline(index, loadChunk = { chunk ->
            MotionJson.decodeFromString<MotionPreview>(File(prepared.directory, chunk.fileName).readText())
        })
        val timestamps = measuredFrameTimes(preview)
        if (prior != null) {
            check(preview.durationUs == prior.durationUs && timestamps == measuredFrameTimes(prior)) { "Native frame timestamps changed" }
        }
        val observed = timestamps.filter { preview.frameAt(it)?.landmarks != null }
        val longest = (listOf(0L) + observed + preview.durationUs).zipWithNext().maxOf { (a,b) -> b-a }
        val receipt = "observed=${observed.size}/${timestamps.size} longestGapUs=$longest anchorUs=${target.anchorUs} source=${video.sha256}"
        progress.appendText("Checked $receipt\n")
        check(observed.size * 10 >= timestamps.size * 9 && longest <= 500_000L) { "Tracking did not recover: $receipt" }
        check(motion.completedTarget(id) == priorTarget && motion.completedRange(id) == range)
        motion.publish(prepared)
        check(motion.completedTarget(id) == target && motion.completedCoverage(id)?.observed == observed.size.toLong())
        progress.appendText("Published ${prepared.directory.name}\n")
        "PASS $receipt automatic=${priorTarget == null} generation=${prepared.directory.name}"
    } finally {
        motion.discard(prepared)
    }
}

private fun measuredFrameTimes(source: MotionFrameSource): List<Long> =
    generateSequence(source.nextRecordedUs(-1L, source.durationUs)) { source.nextRecordedUs(it, source.durationUs) }.toList()
