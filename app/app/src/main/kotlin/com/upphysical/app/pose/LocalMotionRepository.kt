package com.upphysical.app.pose

import android.content.Context
import android.net.Uri
import com.upphysical.capture.CaptureManifest
import com.upphysical.capture.fingerprint
import com.upphysical.capture.requireUuid
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionJson
import com.upphysical.motion.MotionPreview
import com.upphysical.motion.MotionTimeline
import com.upphysical.motion.validate
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.ensureActive

internal class LocalMotionRepository(private val context: Context) {
    private val root = File(context.filesDir, "derived-motion")
    private val artifacts = MotionArtifactStore(root)
    private val restoredRoot = File(context.filesDir, "restored-avatars")
    private val restored = MotionArtifactStore(restoredRoot)
    private companion object { val restoredMutation = Mutex() }

    fun deleteCaptureArtifacts(id: String, stageCapture: () -> Unit) = artifacts.delete(id, stageCapture)

    private fun restoredDeletion(id: String): File {
        requireUuid(id)
        return File(restoredRoot, ".deleting-$id")
    }

    private fun finishRestoredDeletion(id: String) {
        restored.delete(id)
        java.nio.file.Files.deleteIfExists(restoredDeletion(id).toPath())
    }

    suspend fun deleteRestored(id: String) = restoredMutation.withLock {
        val marker = restoredDeletion(id)
        check(marker.isFile || (restored.hasFile(id) && marker.createNewFile())) { "삭제할 아바타가 없습니다" }
        finishRestoredDeletion(id)
    }

    fun hasFile(captureId: String): Boolean = artifacts.hasFile(captureId) || legacyFile(captureId).isFile

    fun pendingRange(captureId: String): MotionRange? = artifacts.pendingRange(captureId)
    fun completedRange(captureId: String): MotionRange = artifacts.completedRange(captureId)

    fun pendingTarget(captureId: String): PersonTarget? = artifacts.pendingTarget(captureId)
    fun completedTarget(captureId: String): PersonTarget? = artifacts.completedTarget(captureId)
    fun completedCoverage(captureId: String): TrackingCoverage? = artifacts.completedCoverage(captureId)

    suspend fun cached(manifest: CaptureManifest, source: Uri, range: MotionRange = MotionRange(), target: PersonTarget? = null, currentModelOnly: Boolean = false): MotionFrameSource? {
        if (!hasFile(manifest.captureId) || completedRange(manifest.captureId) != range || completedTarget(manifest.captureId) != target) return null
        currentCoroutineContext().ensureActive()
        require(cancellableSha256(context, source) == manifest.video.sha256) { "원본 영상 체크섬이 변경되었습니다" }
        val saved = openSaved(manifest)
        if (currentModelOnly) {
            val modelId = if (target == null) POSE_MODEL_ID else SELECTED_POSE_MODEL_ID
            return (saved as? OpenedMotionArtifact)?.takeIf { it.index.modelId == modelId }
        }
        return saved
    }

    /** A completed motion is independently playable even after the gallery original moves. */
    fun openSaved(manifest: CaptureManifest): MotionFrameSource? {
        if (!hasFile(manifest.captureId)) return null
        verifyBundledPoseModel(context)
        val opened = runCatching { artifacts.open(manifest.captureId) }.getOrNull()
        if (opened != null && opened.index.sourceSha256 == manifest.video.sha256 &&
            opened.index.modelId in setOf(
                POSE_MODEL_ID, PREVIOUS_AUTO_POSE_PIPELINE_ID, PREVIOUS_POSE_MODEL_ID, FIRST_SELECTED_POSE_MODEL_ID,
                PREVIOUS_SELECTED_POSE_MODEL_ID, TORSO_SELECTED_POSE_MODEL_ID, RECOVERY_SELECTED_POSE_MODEL_ID,
                FOCUSED_SELECTED_POSE_MODEL_ID, ARM_REFINED_SELECTED_POSE_MODEL_ID, NESTED_SELECTED_POSE_MODEL_ID,
                CONTINUITY_SELECTED_POSE_MODEL_ID, BRACKETED_SELECTED_POSE_MODEL_ID, DISTANT_SELECTED_POSE_MODEL_ID,
                UPRIGHT_SELECTED_POSE_MODEL_ID, PREVIOUS_SELECTED_TRACKER_ID, REENTRY_SELECTED_TRACKER_ID,
                OCCLUDED_SELECTED_TRACKER_ID, UPPER_BODY_SELECTED_TRACKER_ID, PREVIOUS_SELECTED_POSE_PIPELINE_ID, SELECTED_POSE_MODEL_ID,
            ) &&
            opened.index.modelSha256 == POSE_MODEL_SHA256) return opened
        if (opened != null && DeviceFeatureFixtureTrust.accepts(context, manifest, opened)) return opened
        if (artifacts.hasFile(manifest.captureId)) return null
        val legacy = legacyFile(manifest.captureId)
        if (legacy.length() !in 1..(32L * 1024 * 1024)) return null
        val cached = runCatching { MotionJson.decodeFromString<MotionPreview>(legacy.readText()).also { it.validate() } }.getOrNull() ?: return null
        return cached.takeIf {
            it.captureId == manifest.captureId && it.sourceSha256 == manifest.video.sha256 &&
                it.modelId == LEGACY_POSE_MODEL_ID && it.modelSha256 == POSE_MODEL_SHA256
        }?.let(::MotionTimeline)
    }

    fun transfer(manifest: CaptureManifest): TransferTrack {
        val id = manifest.captureId
        val local = artifacts.open(id)?.track ?: run {
            val legacy = legacyFile(id)
            require(legacy.isFile && legacy.length() in 1..(32L * 1024 * 1024)) { "먼저 3D 만들기를 완료해 주세요" }
            TransferTrack.fromLegacy(MotionJson.decodeFromString<MotionPreview>(legacy.readText()))
        }
        require(local.index.captureId == id && local.index.sourceSha256 == manifest.video.sha256)
        return local
    }

    suspend fun download(client: MotionSyncClient, id: String): MotionFrameSource = restoredMutation.withLock {
        if (restoredDeletion(id).exists()) finishRestoredDeletion(id)
        val index = client.index(id)
        val writer = restored.writer(id)
        var published = false
        try {
            for (ordinal in index.chunks.indices) {
                currentCoroutineContext().ensureActive()
                writer.append(client.chunk(index, ordinal))
            }
            val prepared = writer.finish(index.durationUs)
            require(prepared.index == index) { "복원한 동작 색인이 일치하지 않습니다" }
            currentCoroutineContext().ensureActive()
            restored.publish(prepared)
            published = true
            restored.prune(id)
            openRestored(id)
        } finally {
            if (!published) writer.discard()
        }
    }

    suspend fun restoredIds(): List<String> = restoredMutation.withLock {
        restoredRoot.listFiles().orEmpty().filter { it.name.startsWith(".deleting-") }.forEach { file ->
            val id = file.name.removePrefix(".deleting-")
            if (runCatching { requireUuid(id) }.isSuccess) runCatching { finishRestoredDeletion(id) }
        }
        publishedRestoredIds()
    }

    private fun publishedRestoredIds(): List<String> = restoredRoot.listFiles().orEmpty().mapNotNull { file ->
        if (!file.name.endsWith(".motion.json")) return@mapNotNull null
        file.name.removeSuffix(".motion.json").takeIf { runCatching { requireUuid(it) }.isSuccess }
    }.sorted()

    fun openRestored(id: String): MotionFrameSource =
        checkNotNull(restored.open(id)) { "저장된 아바타가 없습니다" }

    suspend fun prepare(
        manifest: CaptureManifest, source: Uri, range: MotionRange = MotionRange(), target: PersonTarget? = null,
        onStage: suspend (String) -> Unit = {}, onProgress: suspend (Float) -> Unit,
    ): PreparedMotionArtifact {
        val sourceDuration = checkedDurationUs(manifest.video.durationMs)
        range.validateFor(sourceDuration)
        require(target == null || target.anchorUs in range.startUs until (range.endUs ?: sourceDuration)) { "선택한 인물의 시점이 분석 구간을 벗어났습니다" }
        onStage("원본 영상 확인 중")
        require(cancellableSha256(context, source) == manifest.video.sha256) { "원본 영상이 변경되었습니다. 다시 가져와 주세요" }
        val job = currentCoroutineContext()
        val modelId = if (target == null) POSE_MODEL_ID else SELECTED_POSE_MODEL_ID
        val identity = MotionWork(manifest.video.sha256, modelId, POSE_MODEL_SHA256, range, target)
        onStage("저장된 분석 구간 확인 중")
        val writer = artifacts.resumeWriter(manifest.captureId, identity) { job.ensureActive() }
        try {
            writer.resumeAfterUs?.let { last ->
                onProgress((last.toDouble() / ((range.endUs ?: sourceDuration) - range.startUs)).toFloat().coerceIn(0f, 1f))
            }
            val durationUs = VideoPoseExtractor(context).extract(source, manifest, range, writer.resumeAfterUs, target, writer.trackerCheckpoint, reversePrefix = writer.reversePrefix, onChunk = { chunk, checkpoint ->
                currentCoroutineContext().ensureActive()
                writer.append(chunk, checkpoint)
            }, onStage = onStage, onProgress = onProgress)
            // SAF providers can replace the original while a long decode is running.
            if (source.scheme == "content") {
                onStage("결과 저장 전 원본 확인 중")
                require(cancellableSha256(context, source) == manifest.video.sha256) { "분석 중 원본 영상이 변경되었습니다. 다시 가져와 주세요" }
            }
            currentCoroutineContext().ensureActive()
            return writer.finish(durationUs)
        } catch (cancelled: CancellationException) {
            writer.pause()
            throw cancelled
        } catch (failure: Throwable) {
            // Preserve useful work for storage/provider failures; terminal invalid input starts fresh.
            if (failure is IllegalArgumentException || (writer.resumeAfterUs == null && (target == null || target.anchorUs == range.startUs))) writer.discard() else writer.pause()
            throw failure
        }
    }

    fun publish(prepared: PreparedMotionArtifact) = artifacts.publish(prepared)
    fun discard(prepared: PreparedMotionArtifact) = artifacts.discard(prepared)
    fun open(captureId: String): MotionFrameSource = checkNotNull(artifacts.open(captureId)) { "완료된 3D 결과를 열 수 없습니다" }
    fun prune(captureId: String) = artifacts.prune(captureId)
    private fun legacyFile(captureId: String): File { requireUuid(captureId); return File(root, "$captureId.json") }
}

/** Large originals are hashed with cancellation checks instead of one uninterruptible helper. */
internal suspend fun cancellableSha256(context: Context, source: Uri): String {
    val job = currentCoroutineContext()
    job.ensureActive()
    val stream = checkNotNull(context.contentResolver.openInputStream(source)) { "원본 영상을 열 수 없습니다" }
    return fingerprint(stream) { job.ensureActive() }.sha256
}
