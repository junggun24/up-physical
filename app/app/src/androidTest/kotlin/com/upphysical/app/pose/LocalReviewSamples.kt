package com.upphysical.app.pose

import android.content.Context
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.capture.PersonPickerRequest
import com.upphysical.app.capture.PersonPreviewSession
import com.upphysical.app.capture.installBundledSample
import com.upphysical.app.capture.pickerSceneTimes
import com.upphysical.app.capture.sampleAutomaticPerson
import com.upphysical.capture.Activity
import com.upphysical.capture.CaptureDevice
import com.upphysical.capture.CaptureDraft
import com.upphysical.capture.sha256
import java.io.File
import java.time.Instant
import java.util.UUID

private val reviewFiles = mapOf(
    "floor" to ("01-floor-15s.mp4" to "바닥 동작"),
    "indoor" to ("02-indoor-motion-18s.mp4" to "실내 전신 동작"),
    "practice" to ("03-practice-19s.mp4" to "운동 영상"),
)

internal suspend fun localReviewSample(context: Context, key: String, analyze: Boolean, reviewedAnchorUs: Long?): String {
    val (fileName, label) = reviewFiles.getValue(key)
    val root = File(context.cacheDir, "local-review-samples")
    val original = File(root, fileName)
    require(original.isFile && original.canonicalFile.parentFile == root.canonicalFile &&
        original.length() in 1..(12L shl 20))
    val digest = original.inputStream().use(::sha256)
    fun id(kind: String) = UUID.nameUUIDFromBytes("up-physical/local-review/$digest/$kind".encodeToByteArray()).toString()
    val captures = CaptureRepository(context)
    val draft = CaptureDraft(
        sessionId = id("session"), captureId = id("capture"),
        activity = Activity("3D 샘플", label), cameraView = "샘플 원본", source = "import",
        device = CaptureDevice(id("device"), "local", "review"), createdAt = Instant.now().toString(),
    )
    val staging = File(captures.store.root, ".bundled-sample-staging")
    check(!staging.exists()) { "A different sample import is already in progress" }
    val manifest = installBundledSample(captures.store, draft, 12L shl 20, original::inputStream) { file, fingerprint ->
        check(fingerprint.sha256 == digest)
        sampleInfo(file, digest).first.also { require(it.durationMs >= 15_000) }
    }
    check(manifest.video.sha256 == digest)
    val receipt = "capture=${manifest.captureId} durationMs=${manifest.video.durationMs} sha=$digest"
    if (!analyze) return "IMPORTED $receipt"

    val motion = LocalMotionRepository(context)
    val uri = captures.sourceUri(manifest.captureId)
    val whole = MotionRange()
    val ready = motion.openSaved(manifest) as? OpenedMotionArtifact
    if (ready?.index?.modelId == SELECTED_POSE_MODEL_ID && motion.completedRange(manifest.captureId) == whole)
        return "READY $receipt model=${ready.index.modelId}"
    val request = PersonPickerRequest(manifest.captureId, uri, manifest.video.durationMs, whole,
        manifest.video.height, manifest.video.rotationDegrees)
    val lastUs = (manifest.video.durationMs - 1) * 1000
    val target = PersonPreviewSession(context, request).use { session ->
        suspend fun peopleAt(at: Long): List<PersonTarget> {
            val preview = session.load(at) {}
            preview.bitmap.recycle()
            return preview.people
        }
        if (reviewedAnchorUs == null) {
            sampleAutomaticPerson(pickerSceneTimes(0, lastUs, null, null), ::peopleAt).first
        } else {
            require(reviewedAnchorUs in 0..lastUs)
            peopleAt(reviewedAnchorUs).singleOrNull()
        }
    } ?: return "PERSON_NEEDED $receipt"

    val prepared = motion.prepare(manifest, uri, whole, target, onProgress = {})
    motion.publish(prepared)
    val saved = checkNotNull(motion.openSaved(manifest) as? OpenedMotionArtifact)
    check(saved.index.modelId == SELECTED_POSE_MODEL_ID)
    check(saved.nextObservedUs(-1, saved.durationUs) != null)
    val coverage = motion.completedCoverage(manifest.captureId)
    return "READY $receipt model=${saved.index.modelId} coverage=$coverage"
}
