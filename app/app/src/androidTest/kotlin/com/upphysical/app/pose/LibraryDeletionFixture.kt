package com.upphysical.app.pose

import android.content.Context
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.capture.Activity
import com.upphysical.capture.CaptureDevice
import com.upphysical.capture.CaptureDraft
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionLandmark
import com.upphysical.motion.MotionPreview
import java.io.File
import java.time.Instant
import java.util.UUID

/** Only a fresh, generated ID may be deleted by this probe. */
internal suspend fun verifyLibraryDeletion(test: Context, app: Context, seedOnly: Boolean): String {
    val repository = CaptureRepository(app)
    val id = UUID.randomUUID().toString()
    val draft = CaptureDraft(sessionId = UUID.randomUUID().toString(), captureId = id,
        activity = Activity("테스트", "삭제 검증 ${id.take(8)}"), cameraView = "정면", source = "camera",
        device = CaptureDevice(UUID.randomUUID().toString(), "fixture", "fixture"), createdAt = Instant.now().toString())
    val handle = repository.store.begin(draft)
    test.assets.open("hevc-main10-pq.mp4").use { input -> handle.video.outputStream().use { input.copyTo(it) } }
    repository.store.markSourceComplete(id)
    val manifest = repository.finish(draft)
    val preview = MotionPreview(captureId = id, sourceSha256 = manifest.video.sha256, modelId = POSE_MODEL_ID,
        modelSha256 = POSE_MODEL_SHA256, durationUs = manifest.video.durationMs * 1000,
        frames = listOf(MotionFrame(0, List(33) { MotionLandmark(0.0, 0.0, 0.0, 1.0) })))
    val local = MotionArtifactStore(File(app.filesDir, "derived-motion"))
    local.publish(local.writer(id).also { it.append(preview) }.finish(preview.durationUs))
    if (seedOnly) return "SEEDED id=$id title=${draft.activity.movement}"
    val restored = MotionArtifactStore(File(app.filesDir, "restored-avatars"))
    restored.publish(restored.writer(id).also { it.append(preview) }.finish(preview.durationUs))
    LocalMotionRepository(app).deleteRestored(id)
    check(restored.open(id) == null && local.open(id) != null && handle.video.isFile)
    repository.deleteCapture(id)
    check(!handle.directory.exists() && !local.hasFile(id) && id !in repository.store.pendingDeletions())
    return "PASS capture and restored avatar removed independently; private original removed"
}
