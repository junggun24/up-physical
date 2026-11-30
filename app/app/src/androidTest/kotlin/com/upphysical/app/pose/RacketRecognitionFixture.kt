package com.upphysical.app.pose

import android.content.Context
import android.os.SystemClock
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.tennis.RACKET_TRACK_FILE
import com.upphysical.app.tennis.RacketTrack
import com.upphysical.app.tennis.RacketTrackIdentity
import com.upphysical.app.tennis.extractRacketTrack
import com.upphysical.app.tennis.openRacketTrack
import com.upphysical.app.tennis.racketIdentity
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionJson
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import org.json.JSONObject

/** Run the measurement writer on original decoder frames, using the same saved body poses. */
internal suspend fun evaluateRacketRecognition(context: Context, id: String, startUs: Long, endUs: Long?): String =
    withContext(Dispatchers.IO) {
        val captures = CaptureRepository(context)
        val manifest = captures.store.read(id)
        val uri = captures.sourceUri(id)
        check(cancellableSha256(context, uri) == manifest.video.sha256)
        val store = LocalMotionRepository(context)
        val saved = checkNotNull(store.openSaved(manifest))
        val stop = endUs ?: saved.durationUs
        require(startUs >= 0 && stop <= saved.durationUs && stop - startUs in 1..20_000_000L)
        val offset = store.completedRange(id).startUs + startUs
        val section = object : MotionFrameSource {
            override val durationUs = stop - startUs
            override fun frameAt(positionUs: Long) = positionUs.takeIf { it in 0..durationUs }
                ?.let { saved.frameAt(it + startUs) }?.let { it.copy(timestampUs = it.timestampUs - startUs) }
            override fun nextRecordedUs(afterUs: Long, throughUs: Long): Long? =
                saved.nextRecordedUs(afterUs + startUs, minOf(throughUs + startUs, stop - 1))?.minus(startUs)
        }
        val scratch = Files.createTempDirectory(context.cacheDir.toPath(), "racket-recognition-").toFile()
        val begin = SystemClock.elapsedRealtime()
        try {
            val track = extractRacketTrack(context, uri, section,
                RacketTrackIdentity(scratch.name, manifest.video.sha256, offset, section.durationUs), scratch)
            val file = File(context.cacheDir, "racket-recognition-evaluation.jsonl")
            exportRacketMeasurements(file, track, manifest.video.sha256, offset, startUs, stop)
            "PASS count=${track.count} interval=$startUs..$stop elapsedMs=${SystemClock.elapsedRealtime() - begin} file=${file.name}"
        } finally { scratch.deleteRecursively() }
    }

private fun exportRacketMeasurements(file: File, track: RacketTrack, sha: String, offset: Long, start: Long, stop: Long) {
    file.bufferedWriter().use { out ->
        out.appendLine(JSONObject().put("sourceSha256", sha).put("offsetUs", offset)
            .put("startUs", start).put("endUs", stop).put("count", track.count)
            .put("width", track.width).put("height", track.height).toString())
        for (i in 0 until track.count) {
            val raw = track.observationAtIndex(i)
            out.appendLine(MotionJson.encodeToString(raw.copy(positionUs = raw.positionUs + start)))
        }
    }
}

/** Two-phase test operation. Stage on the real source, then install only the verified equipment sidecar. */
internal suspend fun refreshSampleRacketRecognition(context: Context, id: String, publish: Boolean): String =
    withContext(Dispatchers.IO) {
        val captures = CaptureRepository(context)
        val manifest = captures.store.read(id)
        val store = LocalMotionRepository(context)
        val saved = checkNotNull(store.openSaved(manifest) as? OpenedMotionArtifact)
        val offset = store.completedRange(id).startUs
        val identity = saved.racketIdentity(offset)
        val stage = File(context.cacheDir, "qa-racket-refresh-${saved.generationDirectory.name}")
        if (!publish) {
            check(saved.durationUs in 1..180_000_000L)
            val uri = captures.sourceUri(id)
            check(cancellableSha256(context, uri) == manifest.video.sha256)
            check(stage.isDirectory || stage.mkdirs())
            val progress = File(context.cacheDir, "racket-recognition-refresh-progress.txt")
            progress.writeText("Racket refresh starting\n")
            var reported = -1
            val start = SystemClock.elapsedRealtime()
            val raw = extractRacketTrack(context, uri, saved, identity, stage) {
                val percent = (it * 100).toInt().coerceIn(0,100)
                if (reported < 0 || percent / 10 > reported / 10) {
                    progress.appendText("$percent%\n")
                    reported = percent
                }
            }
            check(raw.usesCurrentDetector && raw.count > 0)
            val file = File(context.cacheDir, "racket-recognition-staged.jsonl")
            exportRacketMeasurements(file, raw, manifest.video.sha256, offset, 0, saved.durationUs)
            progress.appendText("Staged ${raw.count} observations\n")
            return@withContext "PASS staged=${raw.count} elapsedMs=${SystemClock.elapsedRealtime()-start} file=${file.name}"
        }
        val planned = checkNotNull(openRacketTrack(stage, identity, includeLegacy = false))
        check(planned.usesCurrentDetector && planned.count > 0)
        Files.move(File(stage, RACKET_TRACK_FILE).toPath(), File(saved.generationDirectory, RACKET_TRACK_FILE).toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        val active = checkNotNull(openRacketTrack(saved.generationDirectory, identity, includeLegacy = false))
        check(active.count == planned.count && active.usesCurrentDetector)
        "PASS saved=${active.count} generation=${saved.generationDirectory.name} file=$RACKET_TRACK_FILE"
    }
