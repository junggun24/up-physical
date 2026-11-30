package com.upphysical.app.pose

import android.content.Context
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.motionviewer.AthleteLandingPlanner
import com.upphysical.app.motionviewer.displayedRacket
import com.upphysical.app.motionviewer.viewerPoseAt
import com.upphysical.app.tennis.RACKET_TRACK_FILE
import com.upphysical.app.tennis.RacketPlayback
import com.upphysical.app.tennis.RacketTrack
import com.upphysical.app.tennis.RacketTrackIdentity
import com.upphysical.app.tennis.cachedRacketTrack
import com.upphysical.app.tennis.extractRacketTrack
import com.upphysical.capture.requireUuid
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionJson
import com.upphysical.motion.MotionPreview
import com.upphysical.motion.MotionTimeline
import com.upphysical.motion.validate
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** Re-extract the racket against scratch pose rows from the recovered interval, without publishing either. */
internal suspend fun extractSampleRacketRecovery(context: Context, id: String): String {
    requireUuid(id)
    val captures = CaptureRepository(context)
    val manifest = captures.store.read(id)
    val source = captures.sourceUri(id)
    val offset = checkNotNull(LocalMotionRepository(context).completedTarget(id)).anchorUs
    val poseFile = File(context.cacheDir, "sample-selection-motion.json")
    val preview = MotionJson.decodeFromString<MotionPreview>(poseFile.readText()).also { it.validate() }
    require(preview.captureId == id && preview.sourceSha256 == manifest.video.sha256)
    require(preview.durationUs in 1..20_000_000L && offset + preview.durationUs <= manifest.video.durationMs * 1000L)
    check(cancellableSha256(context, source) == manifest.video.sha256) { "Source checksum changed" }

    val motion = MotionTimeline(preview)
    val scratch = Files.createTempDirectory(context.cacheDir.toPath(), "sample-racket-recovery-").toFile()
    try {
        val identity = RacketTrackIdentity(scratch.name, manifest.video.sha256, offset, motion.durationUs)
        val track = extractRacketTrack(context, source, motion, identity, scratch)
        val rows = File(scratch, "rows.jsonl")
        val measuredNearReport = writeRacketRows(context, rows, id, identity, motion, track, preview.frames.map { it.timestampUs })
        val publishedRows = File(context.cacheDir, "sample-recovery-racket.jsonl")
        val publishedTrack = File(context.cacheDir, "sample-recovery-racket.bin")
        Files.move(File(scratch, RACKET_TRACK_FILE).toPath(), publishedTrack.toPath(), StandardCopyOption.REPLACE_EXISTING)
        Files.move(rows.toPath(), publishedRows.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return "PASS source=${manifest.video.sha256} offsetUs=$offset durationUs=${preview.durationUs} " +
            "measurements=${track.count} near14to16=$measuredNearReport rows=${publishedRows.name} track=${publishedTrack.name}"
    } finally {
        scratch.deleteRecursively()
    }
}

/** Read the actual installed analysis and its full-length racket track without altering them. */
internal suspend fun measurePublishedSampleRacket(context: Context, id: String): String {
    requireUuid(id)
    val captures = CaptureRepository(context)
    val manifest = captures.store.read(id)
    val repository = LocalMotionRepository(context)
    val motion = checkNotNull(repository.openSaved(manifest) as? OpenedMotionArtifact)
    val offset = repository.completedRange(id).startUs
    val identity = RacketTrackIdentity(motion.generationDirectory.name, manifest.video.sha256, offset, motion.durationUs)
    val track = checkNotNull(cachedRacketTrack(motion, offset)) { "Full racket track was not published" }
    val start = maxOf(0L, 8_950_000L - offset)
    val end = minOf(motion.durationUs, 18_500_000L - offset)
    require(start < end)
    val times = generateSequence(motion.nextRecordedUs(start - 1, end)) { t -> motion.nextRecordedUs(t, end) }
        .take(1500).toList()
    require(times.isNotEmpty() && times.size < 1500)
    val stage = File.createTempFile("sample-published-racket-", ".jsonl", context.cacheDir)
    try {
        val measuredNearReport = writeRacketRows(context, stage, id, identity, motion, track, times)
        val output = File(context.cacheDir, "sample-published-racket.jsonl")
        Files.move(stage.toPath(), output.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return "PASS source=${manifest.video.sha256} generation=${identity.generation} rows=${times.size} " +
            "fullMeasurements=${track.count} near14to16=$measuredNearReport file=${output.name}"
    } finally {
        stage.delete()
    }
}

private fun writeRacketRows(
    context: Context, file: File, id: String, identity: RacketTrackIdentity,
    motion: MotionFrameSource, track: RacketTrack, times: List<Long>,
): Int {
    val playback = RacketPlayback(track, motion)
    val planner = AthleteLandingPlanner.fromGlb(context.assets.open("athlete.glb").use { it.readBytes() }, motion)
    val observations = times.map { t -> track.at(t)?.takeIf { it.positionUs == t && !it.interpolated } }
    file.bufferedWriter().use { writer ->
        writer.appendLine(buildJsonObject {
            put("type", "header")
            put("captureId", id)
            put("sourceSha256", identity.sourceSha256)
            put("generation", identity.generation)
            put("offsetUs", identity.offsetUs)
            put("durationUs", motion.durationUs)
            put("width", track.width)
            put("height", track.height)
            put("measurementCount", observations.count { it != null })
            put("fullTrackMeasurementCount", track.count)
        }.toString())
        for ((i, t) in times.withIndex()) {
            val sourceUs = identity.offsetUs + t
            val exact = observations[i]
            val pose = motion.viewerPoseAt(t)
            val display = pose.displayedRacket(t, playback)
            val shaft = display?.let {
                val reference = pose.referenceUs
                val base = planner.stable.sampleAt(reference ?: t, pose.takeIf { reference == null }).result
                val rig = if (reference == null) planner.correctionAt(t)?.apply(base) ?: base else base
                it.direction.transform(rig.transforms)
            }
            writer.appendLine(buildJsonObject {
                put("type", "frame")
                put("sourceUs", sourceUs)
                put("poseObserved", motion.frameAt(t)?.takeIf { it.timestampUs == t }?.landmarks != null)
                put("racket", exact?.let { MotionJson.encodeToJsonElement(it) } ?: JsonNull)
                put("displayMode", display?.mode?.name?.let(::JsonPrimitive) ?: JsonNull)
                put("displayWrist", display?.direction?.wristIndex?.let(::JsonPrimitive) ?: JsonNull)
                put("shaftTransform", shaft?.let { MotionJson.encodeToJsonElement(it) } ?: JsonNull)
            }.toString())
        }
    }
    return times.indices.count { i -> identity.offsetUs + times[i] in 14_000_000L..16_000_000L && observations[i] != null }
}
