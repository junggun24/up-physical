package com.upphysical.app.pose

import android.content.Context
import android.os.SystemClock
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.tennis.automaticRacketTrack
import com.upphysical.app.tennis.cachedRacketTrack
import com.upphysical.app.tennis.extractRacketTrack
import com.upphysical.app.tennis.racketIdentity
import com.upphysical.motion.MotionJson
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.encodeToString
import org.json.JSONObject

internal suspend fun probeAutomaticRacketTrack(context: Context, id: String): String {
    val repository = CaptureRepository(context)
    val manifest = repository.store.read(id)
    val motion = LocalMotionRepository(context)
    val artifact = requireNotNull(motion.openSaved(manifest) as? OpenedMotionArtifact)
    val offset = motion.completedRange(id).startUs
    val source = repository.sourceUri(id)
    check(cancellableSha256(context, source) == manifest.video.sha256)
    val prior = cachedRacketTrack(artifact, offset)
    val scratch = Files.createTempDirectory(context.cacheDir.toPath(), "qa-racket-").toFile()
    try {
        val started = SystemClock.elapsedRealtime()
        val fresh = if (prior == null) requireNotNull(automaticRacketTrack(context, source, artifact, offset))
            else extractRacketTrack(context, source, artifact, artifact.racketIdentity(offset), scratch)
        val coldMs = SystemClock.elapsedRealtime() - started
        val next = requireNotNull(motion.openSaved(manifest))
        val reopenStart = SystemClock.elapsedRealtime()
        val warm = requireNotNull(automaticRacketTrack(context, source, next, offset))
        val warmMs = SystemClock.elapsedRealtime() - reopenStart
        check(fresh.width == warm.width && fresh.height == warm.height && fresh.count == warm.count)
        val output = File(context.cacheDir, "qa-racket-track.jsonl")
        var observed = 0
        var visible = 0
        var poses = 0
        output.bufferedWriter().use { out ->
            out.appendLine(JSONObject().put("width", warm.width).put("height", warm.height).put("count", warm.count)
                .put("durationUs", artifact.durationUs).put("offsetUs", offset).put("source_sha256", manifest.video.sha256).toString())
            var position = artifact.nextRecordedUs(-1, artifact.durationUs)
            while (position != null) {
                val us = position
                val observation = warm.at(us)
                check(fresh.at(us) == observation) { "Fresh and durable result disagree at $us" }
                if (observation != null) {
                    visible++
                    if (!observation.interpolated) observed++
                }
                val value = observation?.let { JSONObject(MotionJson.encodeToString(it)).put("interpolated", it.interpolated) } ?: JSONObject.NULL
                out.appendLine(JSONObject().put("positionUs", us).put("observation", value).toString())
                poses++
                position = artifact.nextRecordedUs(us, artifact.durationUs)
            }
        }
        check(observed == warm.count)
        return "cachePreviouslyPresent=${prior != null} coldMs=$coldMs warmMs=$warmMs frames=$poses observed=$observed " +
            "interpolated=${visible-observed} missing=${poses-visible} size=${warm.width}x${warm.height} output=${output.name}"
    } finally { scratch.deleteRecursively() }
}
