package com.upphysical.app.tennis

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.upphysical.app.capture.attachLocalVideo
import com.upphysical.app.capture.displaySideAtMost
import com.upphysical.app.capture.readDisplayFrame
import com.upphysical.app.pose.OpenedMotionArtifact
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionJson
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
internal data class SavedEquipmentFrame(val positionUs: Long, val equipment: TennisEquipment)

@Serializable
internal data class SavedTennisScene(val centerUs: Long, val frames: List<SavedEquipmentFrame>, val impact: TennisImpact?)

@Serializable
internal data class SavedTennisReview(val generation: String, val sourceSha256: String, val offsetUs: Long,
    val probes: Int, val scene: SavedTennisScene?)

// Sidecar stays with the selected person's exact immutable motion generation and never enters TransferTrack.
private const val REVIEW_FILE = "tennis-review-v1.json"
private const val REVIEW_SIZE_LIMIT = 64 * 1024L
private val reviewLock = Mutex()

internal fun cachedTennisReview(preview: MotionFrameSource): SavedTennisReview? {
    val artifact = preview as? OpenedMotionArtifact ?: return null
    val file = File(artifact.generationDirectory, REVIEW_FILE)
    if (file.length() !in 1..REVIEW_SIZE_LIMIT || file.canonicalFile.parentFile != artifact.generationDirectory.canonicalFile) return null
    return runCatching { MotionJson.decodeFromString<SavedTennisReview>(file.readText()) }.getOrNull()?.takeIf {
        it.generation == artifact.generationDirectory.name && it.sourceSha256 == artifact.index.sourceSha256 &&
            it.probes in 0..4 && it.offsetUs >= 0 && it.scene?.isValid(preview.durationUs) != false
    }
}

private fun SavedTennisScene.isValid(durationUs: Long): Boolean {
    if (frames.size !in 1..13 || frames.zipWithNext().any { (a, b) -> a.positionUs >= b.positionUs }) return false
    val positions = frames.map { it.positionUs }
    if (centerUs !in positions || positions.any { it !in 0..durationUs }) return false
    for (entry in frames) {
        val observation = entry.equipment
        if (observation.wristIndex != null && (observation.wristIndex !in 15..16 || observation.racket == null)) return false
        if (listOfNotNull(observation.racket, observation.ball).any {
                it.left !in 0f..1f || it.right !in 0f..1f || it.top !in 0f..1f || it.bottom !in 0f..1f ||
                    it.left >= it.right || it.top >= it.bottom || it.score !in 0f..1f
            }) return false
    }
    val hit = impact ?: return true
    return hit.fromUs in positions && hit.throughUs == centerUs && hit.fromUs < hit.throughUs &&
        hit.x in 0f..1f && hit.y in 0f..1f && hit.flight.all { (time, point) ->
            time in positions && point.x in 0f..1f && point.y in 0f..1f
        }
}

/** No detector or video reader is constructed on a cache hit, including a completed negative search. */
internal suspend fun automaticTennisReview(
    context: Context, sourceUri: Uri, preview: MotionFrameSource, offsetUs: Long,
): SavedTennisReview? = withContext(Dispatchers.IO) {
    val artifact = preview as? OpenedMotionArtifact ?: return@withContext null
    reviewLock.withLock {
        cachedTennisReview(artifact)?.takeIf { it.offsetUs == offsetUs }?.let { return@withLock it }
        val job = currentCoroutineContext()
        val centers = automaticSwingCenters(artifact) { job.ensureActive() }
        var reviewed = 0
        var best: SavedTennisScene? = null
        var bestEvidence = 0
        for (centerUs in centers) {
            job.ensureActive()
            val frames = inspectTennisScene(context, sourceUri, preview, offsetUs, centerUs)
            try {
                reviewed++
                val impact = estimateTennisImpact(frames)
                val confirmed = frames.count { (it.equipment.racket?.score ?: 0f) >= .4f && it.equipment.wristIndex != null }
                // Isolated model boxes must not cause an unrelated, unlabeled workout to open as tennis.
                if (impact == null && (confirmed < 3 || confirmed <= bestEvidence)) continue
                val still = impact?.throughUs ?: frames.filter { it.equipment.wristIndex != null && it.equipment.racket != null }
                    .minByOrNull { kotlin.math.abs(it.positionUs - centerUs) }?.positionUs ?: continue
                best = SavedTennisScene(still, frames.map { SavedEquipmentFrame(it.positionUs, it.equipment) }, impact)
                bestEvidence = confirmed
                if (impact != null) break
            } finally {
                frames.forEach { it.image.recycle() }
            }
        }
        job.ensureActive()
        val directory = artifact.generationDirectory
        val review = SavedTennisReview(directory.name, artifact.index.sourceSha256, offsetUs, reviewed, best)
        val temporary = File.createTempFile("tennis-review-", ".tmp", directory)
        try {
            temporary.writeText(MotionJson.encodeToString(SavedTennisReview.serializer(), review))
            check(temporary.length() <= REVIEW_SIZE_LIMIT)
            Files.move(temporary.toPath(), File(directory, REVIEW_FILE).toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
        review
    }
}

/** Decode just the requested still(s) on reopening. All model outputs come from the saved coordinates. */
internal suspend fun readTennisScene(
    context: Context, sourceUri: Uri, preview: MotionFrameSource, offsetUs: Long, scene: SavedTennisScene,
    onlyUs: Set<Long>? = null,
): List<TennisSceneFrame> {
    val result = ArrayList<TennisSceneFrame>()
    try {
        withContext(Dispatchers.IO) {
            val reader = MediaMetadataRetriever()
            try {
                reader.attachLocalVideo(context, sourceUri)
                val size = reader.displaySideAtMost(1024)
                for (entry in scene.frames) {
                    if (onlyUs != null && entry.positionUs !in onlyUs) continue
                    currentCoroutineContext().ensureActive()
                    val pose = preview.frameAt(entry.positionUs)?.takeIf { it.timestampUs == entry.positionUs }
                    val image = reader.readDisplayFrame(Math.addExact(offsetUs, entry.positionUs), size)
                    result.add(TennisSceneFrame(entry.positionUs, image, entry.equipment, pose))
                }
            } finally {
                reader.release()
            }
        }
        return result
    } catch (error: Throwable) {
        result.forEach { it.image.recycle() }
        throw error
    }
}
