package com.upphysical.app.pose

import android.content.Context
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.motion.visibleInSource
import com.upphysical.motion.ChunkedMotionTimeline
import com.upphysical.motion.MotionChunkInfo
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionPreview
import com.upphysical.motion.MotionRecordingIndex
import com.upphysical.motion.validate
import com.upphysical.motion.MotionJson
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val SERVE_SHA = "19f7a84b09d95b75ac877a4e16781ccc8ddc6f26abdf09f53900016c1b4b28e9"
private val major = listOf(11, 12, 13, 14, 15, 16, 23, 24, 25, 26, 27, 28)

private class PairCount {
    var both = 0
    var gained = 0
    var lost = 0
    fun add(old: Boolean, new: Boolean) {
        if (old && new) both++ else if (old) lost++ else if (new) gained++
    }
    override fun toString() = "${both + lost}->${both + gained}(+$gained/-$lost)"
}

private class Counts {
    val selected = PairCount()
    val all = PairCount()
    val joint = major.associateWith { PairCount() }
    var frames = 0
    var modifiedStrong = 0
    var alteredTorso = 0
    fun add(old: MotionFrame, new: MotionFrame) {
        frames++
        selected.add(old.landmarks != null, new.landmarks != null)
        all.add(major.all(old::visibleInSource), major.all(new::visibleInSource))
        if (old.landmarks != null && new.landmarks != null && listOf(11,12,23,24).any {
                old.imageLandmarks?.get(it) != new.imageLandmarks?.get(it) || old.landmarks?.get(it) != new.landmarks?.get(it)
            }) alteredTorso++
        for ((id, counts) in joint) {
            val oldVisible = old.visibleInSource(id)
            counts.add(oldVisible, new.visibleInSource(id))
            if (oldVisible && (old.imageLandmarks?.get(id) != new.imageLandmarks?.get(id) ||
                    old.landmarks?.get(id) != new.landmarks?.get(id))) modifiedStrong++
        }
    }
    fun summary() = "frames=$frames selected=$selected all12=$all wrists=${joint[15]},${joint[16]} elbow=${joint[13]},${joint[14]}"
}

private fun localChunk(directory: File, info: MotionChunkInfo): MotionPreview {
    val file = File(directory, info.fileName)
    require(file.canonicalFile.parentFile == directory.canonicalFile && file.length() in 1..32L*1024*1024)
    return MotionJson.decodeFromString<MotionPreview>(file.readText())
}

/** Recognize only this test fixture's world-only QA projection; never overwrite a usable newer result. */
private fun originalServeReference(active: OpenedMotionArtifact): OpenedMotionArtifact {
    val captureId = active.index.captureId
    require(active.index.sourceSha256 == SERVE_SHA && active.index.modelId == FOCUSED_SELECTED_POSE_MODEL_ID)
    var frames = 0
    active.index.chunks.forEach { info ->
        val chunk = localChunk(active.generationDirectory, info)
        require(chunk.frames.all { it.imageLandmarks == null && it.landmarks != null })
        frames += chunk.frames.size
    }
    require(frames == 561)
    val runs = active.generationDirectory.parentFile!!
    val references = runs.listFiles().orEmpty().filter { dir ->
        dir.isDirectory && dir.name.startsWith("$captureId-") && dir.canonicalFile.parentFile == runs.canonicalFile &&
            File(dir,"index.json").isFile
    }.mapNotNull { dir ->
        val index = MotionJson.decodeFromString<MotionRecordingIndex>(File(dir,"index.json").readText())
        if (index.captureId != captureId || index.sourceSha256 != SERVE_SHA ||
            !index.modelId.endsWith("-selected-v4") || index.durationUs != active.durationUs) return@mapNotNull null
        index.validate()
        val read: (MotionChunkInfo) -> MotionPreview = { info -> localChunk(dir, info) }
        OpenedMotionArtifact(dir, index, ChunkedMotionTimeline(index, read), TransferTrack(index) { n -> read(index.chunks[n]) })
    }
    return references.single()
}

/** Run the real extractor with the saved selection/range using a disposable motion store. */
internal suspend fun compareWristTracking(
    context: Context, captureId: String, publish: Boolean, repair: Boolean, crossingProbeUs: Long?,
): String {
    val captures = CaptureRepository(context)
    val manifest = captures.store.read(captureId)
    val source = captures.sourceUri(captureId)
    val motions = LocalMotionRepository(context)
    val active = checkNotNull(motions.openSaved(manifest) as? OpenedMotionArtifact)
    check(motions.pendingRange(captureId) == null)
    val anchor = checkNotNull(motions.completedTarget(captureId))
    val range = motions.completedRange(captureId)
    val serve = manifest.video.sha256 == SERVE_SHA &&
        range == MotionRange() && anchor.anchorUs == 3_500_000L && active.durationUs == 9_350_000L
    require(!publish || serve) { "Only the known public serve fixture can be updated" }
    require(!repair || serve && publish)
    require(crossingProbeUs == null || (!publish && crossingProbeUs in 0 until active.durationUs))
    val baseline = if (repair) originalServeReference(active) else active
    check(baseline.index.modelId != SELECTED_POSE_MODEL_ID) { "Cannot compare a model to its own cached result" }
    check(cancellableSha256(context, source) == manifest.video.sha256)
    val scratch = Files.createTempDirectory(context.cacheDir.toPath(), "wrist-paired-").toFile()
    try {
        val temporary = MotionArtifactStore(scratch)
        val work = MotionWork(manifest.video.sha256, SELECTED_POSE_MODEL_ID, POSE_MODEL_SHA256, range, anchor)
        val writer = temporary.resumeWriter(captureId, work)
        val started = android.os.SystemClock.elapsedRealtime()
        val duration = try {
            VideoPoseExtractor(context).extract(source, manifest, range, null, anchor, null,
                reversePrefix = writer.reversePrefix,
                onChunk = { chunk, checkpoint -> writer.append(chunk, checkpoint) }, onStage = {}, onProgress = {})
        } catch (error: Throwable) { writer.discard(); throw error }
        val extractionMs = android.os.SystemClock.elapsedRealtime() - started
        val prepared = writer.finish(duration)
        temporary.publish(prepared)
        val candidate = checkNotNull(temporary.open(captureId))
        check(candidate.durationUs == baseline.durationUs && candidate.index.sourceSha256 == baseline.index.sourceSha256)
        check(cancellableSha256(context, source) == manifest.video.sha256)
        val overall = Counts()
        val seconds = sortedMapOf<Long, Counts>()
        var crossingMissing = false
        var previous = -1L
        val output = File(scratch, "gains.jsonl")
        output.bufferedWriter().use { log ->
            while (true) {
                val nextBaseline = baseline.nextRecordedUs(previous, baseline.durationUs)
                val newUs = candidate.nextRecordedUs(previous, candidate.durationUs)
                check(nextBaseline == newUs) { "Unpaired timestamps at $nextBaseline / $newUs" }
                val oldUs = nextBaseline ?: break
                check(oldUs > previous)
                previous = oldUs
                val old = checkNotNull(baseline.frameAt(oldUs)?.takeIf { it.timestampUs == oldUs })
                val new = checkNotNull(candidate.frameAt(oldUs)?.takeIf { it.timestampUs == oldUs })
                overall.add(old, new)
                val sourceUs = Math.addExact(range.startUs, oldUs)
                seconds.getOrPut(sourceUs / 1_000_000L) { Counts() }.add(old, new)
                if (sourceUs == crossingProbeUs) crossingMissing = old.landmarks == null && new.landmarks == null
                if (serve) for (id in 15..16) {
                    if (old.visibleInSource(id) || !new.visibleInSource(id)) continue
                    val p = checkNotNull(new.imageLandmarks)[id]
                    log.appendLine(buildJsonObject {
                        put("sourceUs", sourceUs); put("joint", id); put("x", p.x); put("y", p.y)
                        put("visibility", p.visibility); put("all12", major.all(new::visibleInSource))
                    }.toString())
                }
            }
        }
        if (serve) Files.move(output.toPath(), File(context.cacheDir,"wrist-pair-gains.jsonl").toPath(),
            StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        check(overall.frames > 0)
        if (crossingProbeUs != null) check(crossingMissing && overall.selected.lost == 0) { "Crossing-control regression" }
        if (publish) {
            if (repair) check(overall.all.both + overall.all.lost == 226)
            check(baseline.index.modelId.endsWith("-selected-v4") && overall.frames == 561 &&
                overall.selected.both == 561 && overall.alteredTorso == 0 && overall.modifiedStrong == 0 &&
                overall.joint.values.all { it.lost == 0 } && overall.all.gained > 0 &&
                overall.joint.getValue(15).gained + overall.joint.getValue(16).gained > 0) {
                "Keeping baseline: ${overall.summary()} changedStrong=${overall.modifiedStrong} alteredTorso=${overall.alteredTorso}"
            }
            val real = MotionArtifactStore(File(context.filesDir, "derived-motion"))
            check(real.pendingRange(captureId) == null)
            val replacement = real.resumeWriter(captureId, work)
            try {
                check(real.open(captureId)?.generationDirectory == active.generationDirectory)
                check(replacement.resumeAfterUs == null)
                for ((i, chunk) in candidate.index.chunks.withIndex()) {
                    val name = chunk.fileName.replaceFirst("chunk-", "tracking-")
                    val checkpoint = MotionJson.decodeFromString<TrackerCheckpoint>(File(candidate.generationDirectory, name).readText())
                    // TransferTrack deliberately strips image coordinates for server export.
                    val measured = localChunk(candidate.generationDirectory, chunk)
                    checkChunk(candidate.index, i, measured)
                    replacement.append(measured, checkpoint)
                }
                val verified = replacement.finish(candidate.durationUs)
                check(verified.index == candidate.index)
                // Verify the serialized destination before moving the live pointer. Include image landmarks.
                for (info in candidate.index.chunks) {
                    check(localChunk(verified.directory, info) == localChunk(candidate.generationDirectory, info)) {
                        "Replacement differs from measured source chunk ${info.fileName}"
                    }
                }
                real.publish(verified)
                val reopened = checkNotNull(real.open(captureId))
                check(reopened.generationDirectory == verified.directory && reopened.index == candidate.index)
                for (chunk in candidate.index.chunks) {
                    for (frame in localChunk(candidate.generationDirectory, chunk).frames) {
                        check(reopened.frameAt(frame.timestampUs) == frame) { "Published data differs at ${frame.timestampUs}" }
                    }
                }
            } catch (e: Throwable) { replacement.discard(); throw e }
        }
        return buildString {
            appendLine("${baseline.index.modelId} -> ${candidate.index.modelId} published=$publish extractionMs=$extractionMs")
            appendLine(overall.summary() + " modifiedStrong=${overall.modifiedStrong} alteredTorso=${overall.alteredTorso}")
            appendLine("joint ${overall.joint.entries.joinToString { "${it.key}=${it.value}" }}")
            seconds.forEach { (second, counts) -> appendLine("second=$second ${counts.summary()}") }
            if (crossingProbeUs != null) appendLine("crossingUs=$crossingProbeUs remainedMissing=true")
        }
    } finally { scratch.deleteRecursively() }
}
