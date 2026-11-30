package com.upphysical.app.pose

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.upphysical.app.capture.PersonPickerRequest
import com.upphysical.app.capture.PersonPreviewSession
import com.upphysical.app.capture.automaticPerson
import com.upphysical.app.capture.pickerSceneTimes
import com.upphysical.app.motionviewer.measureAvatarCoverage
import com.upphysical.capture.Activity
import com.upphysical.capture.CaptureDevice
import com.upphysical.capture.CaptureManifest
import com.upphysical.capture.CaptureTiming
import com.upphysical.capture.VideoInfo
import com.upphysical.capture.sha256
import com.upphysical.motion.MAX_POSE_ANALYSIS_FPS
import com.upphysical.motion.MotionJson
import com.upphysical.motion.visibleInSource
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

private val sampleJoints = listOf(11, 12, 13, 14, 15, 16, 23, 24, 25, 26, 27, 28)

@Serializable
private data class RecordedSampleSelection(val sourceSha256: String, val target: PersonTarget)

/** Test-only, bounded public clips. Count eligible video samples even when the picker requests a person. */
internal fun sampleInfo(file: File, hash: String): Pair<VideoInfo, List<Long>> {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(file.path)
        val track = (0 until extractor.trackCount).first {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")
        }
        val format = extractor.getTrackFormat(track)
        val durationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000
        require(durationMs in 1..60_000) { "Use a public fixture of at most one minute" }
        extractor.selectTrack(track)
        val pts = mutableListOf<Long>()
        while (extractor.sampleTime >= 0) {
            pts.add(extractor.sampleTime)
            check(pts.size <= 36_000)
            if (!extractor.advance()) break
        }
        pts.sort()
        val sampler = ClipPtsSampler(MAX_POSE_ANALYSIS_FPS, pts.first(), 0, null, null)
        val video = VideoInfo("video.mp4", "video/mp4", file.length(), hash, durationMs,
            format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT),
            format.integerOrNull(MediaFormat.KEY_ROTATION) ?: 0)
        return video to pts.mapNotNull(sampler::sample)
    } finally { extractor.release() }
}

internal suspend fun measurePublicTennisSample(context: Context, sha: String, manual: String?, exportJoints: Boolean = false): String {
    val file = File(context.cacheDir, "tennis-sample.mp4")
    check(file.isFile && file.inputStream().use(::sha256) == sha) { "Incorrect public sample file or SHA-256" }
    val (video, eligible) = sampleInfo(file, sha)
    val id = UUID.randomUUID().toString()
    val manifest = CaptureManifest(sessionId = id, captureId = id, activity = Activity("tennis", "sample"),
        cameraView = "sample", source = "import", device = CaptureDevice(id, "public", "fixture"),
        createdAt = Instant.EPOCH.toString(), timing = CaptureTiming(), video = video).also { it.validate() }
    val uri = Uri.fromFile(file)
    val range = MotionRange()
    val request = PersonPickerRequest(id, uri, video.durationMs, range, video.height, video.rotationDegrees)
    val choices = linkedMapOf<Long, List<PersonTarget>>()
    val recorded = if (manual == "recorded") {
        val saved = MotionJson.decodeFromString<RecordedSampleSelection>(File(context.cacheDir, "pose-sample-anchor.json").readText())
        require(saved.sourceSha256 == sha) { "Selection belongs to a different source" }
        saved.target.also { require(it.anchorUs in 0 until video.durationMs * 1000) }
    } else null
    val anchor = recorded ?: PersonPreviewSession(context, request).use { session ->
        suspend fun people(us: Long): List<PersonTarget> {
            return choices[us] ?: session.load(us) {}.let {
                it.bitmap.recycle()
                it.people.also { targets -> choices[us] = targets }
            }
        }
        for (us in pickerSceneTimes(0, (video.durationMs - 1) * 1000, null, null).take(3)) {
            if (people(us).size > 1) break
        }
        if (manual == null) automaticPerson(choices.values.toList()) else {
            val (time, index) = manual.split(':')
            val us = time.toLong()
            require(us in 0 until video.durationMs * 1000)
            people(us)[index.toInt()]
        }
    }
    val report = StringBuilder("sha=$sha durationMs=${video.durationMs} eligible=${eligible.size} model=$SELECTED_POSE_MODEL_ID\n")
    report.appendLine("choices=" + choices.entries.joinToString { (us, targets) -> "$us " + MotionJson.encodeToString(targets) })
    if (recorded != null) report.appendLine("anchor_mode=recorded")
    val rows = File(context.cacheDir, "tennis-sample-frames.csv")
    rows.bufferedWriter().use { output ->
        output.appendLine("us,observed,visible_ids,left,top,right,bottom,left_wrist_x,left_wrist_y,right_wrist_x,right_wrist_y")
        if (anchor == null) {
            // No extraction ran. Do not turn abstentions into failed joint observations.
            report.appendLine("selection=requires_person extracted=0")
            return report.toString()
        }
        report.appendLine("selection=${if (manual == null) "automatic" else "explicit"} anchor=" + MotionJson.encodeToString(anchor))
        val scratch = Files.createTempDirectory(context.cacheDir.toPath(), "public-tennis-").toFile()
        try {
            val store = MotionArtifactStore(scratch)
            val work = MotionWork(sha, SELECTED_POSE_MODEL_ID, POSE_MODEL_SHA256, range, anchor)
            val writer = store.resumeWriter(id, work)
            val phaseNanos = LongArray(PoseStage.entries.size)
            val calls = IntArray(PoseStage.entries.size)
            val timing = PoseTiming { stage, nanos ->
                phaseNanos[stage.ordinal] += nanos
                calls[stage.ordinal]++
            }
            val traceRows = mutableListOf<String>()
            val selectionTrace = if (exportJoints) MatchTrace { _, us, raw, choices, selected, before ->
                val coordinates = choices.joinToString("|") { target ->
                    val torso = target.torso
                    listOf(torso?.x,torso?.y,torso?.spanX,torso?.spanY,
                        target.width,target.height,target.upperColor,target.lowerColor).joinToString(":")
                }
                traceRows += "$us,$raw,${choices.size},${selected ?: -1},${before.lastSeen.anchorUs},$coordinates"
            } else null
            val prefix = if (selectionTrace == null) writer.reversePrefix else
                ReversePrefix(File(scratch,"sample-prefix").apply { mkdirs() },selectionTrace)
            val start = android.os.SystemClock.elapsedRealtime()
            val duration = try {
                VideoPoseExtractor(context, trace = selectionTrace, profile = timing).extract(uri, manifest, range, null, anchor, null,
                    reversePrefix = prefix, onStage = {}, onProgress = {},
                    onChunk = { chunk, checkpoint -> writer.append(chunk, checkpoint) })
            } catch (e: Throwable) { writer.discard(); throw e }
            store.publish(writer.finish(duration))
            report.appendLine("extractAndSaveMs=${android.os.SystemClock.elapsedRealtime() - start}")
            report.appendLine("phaseMs/calls=" + PoseStage.entries.joinToString { stage ->
                "${stage.name}=${phaseNanos[stage.ordinal] / 1_000_000}/${calls[stage.ordinal]}"
            })
            val digest = MessageDigest.getInstance("SHA-256")
            val artifact = checkNotNull(store.open(id))
            val coverage = measureAvatarCoverage(artifact)
            report.appendLine("coverage=" + MotionJson.encodeToString(coverage))
            if (traceRows.isNotEmpty()) report.appendLine("selectionTrace=" + traceRows.joinToString(";"))
            var previous = -1L
            val recorded = mutableListOf<Long>()
            while (true) {
                val us = artifact.nextRecordedUs(previous, duration) ?: break
                check(us > previous)
                previous = us
                recorded.add(us)
                val frame = checkNotNull(artifact.frameAt(us)?.takeIf { it.timestampUs == us })
                digest.update(MotionJson.encodeToString(frame).encodeToByteArray())
                val visible = sampleJoints.filter(frame::visibleInSource)
                val image = frame.imageLandmarks
                val points = visible.map { checkNotNull(image)[it] }
                val left = image?.get(15)
                val right = image?.get(16)
                output.appendLine(listOf(us, if (frame.landmarks == null) 0 else 1, visible.joinToString("|"),
                    points.minOfOrNull { it.x }, points.minOfOrNull { it.y }, points.maxOfOrNull { it.x },
                    points.maxOfOrNull { it.y }, left?.x, left?.y, right?.x, right?.y).joinToString(",") { it?.toString().orEmpty() })
            }
            check(recorded.size == coverage.total && recorded.isNotEmpty())
            if (exportJoints) {
                check(recorded == eligible) {
                    "Recorded ${recorded.size}/${eligible.size} expected PTS. " +
                        "Missing: ${(eligible.toSet() - recorded.toSet()).take(8)}. " +
                        "Unexpected: ${(recorded.toSet() - eligible.toSet()).take(8)}"
                }
                val archive = File(context.cacheDir, "sample-joints-$sha.zip")
                val pending = File.createTempFile("sample-joints-", ".tmp", context.cacheDir)
                try {
                    java.util.zip.ZipOutputStream(pending.outputStream().buffered()).use { zip ->
                        for (name in listOf("index.json") + artifact.index.chunks.map { it.fileName }) {
                            zip.putNextEntry(java.util.zip.ZipEntry(name))
                            File(artifact.generationDirectory, name).inputStream().use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                    Files.move(pending.toPath(), archive.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                } finally { pending.delete() }
            }
            report.appendLine("exactPoseSha256=" + digest.digest().joinToString("") { "%02x".format(it) })
            report.appendLine("observedPts=${recorded.size} matchesEligiblePts=${recorded == eligible} firstUs=${recorded.first()} lastUs=${recorded.last()} elapsedMs=${android.os.SystemClock.elapsedRealtime()-start}")
        } finally { scratch.deleteRecursively() }
    }
    return report.toString()
}
