package com.upphysical.app.pose

import android.content.Context
import android.net.Uri
import com.upphysical.app.motionviewer.AthleteRacketDirection
import com.upphysical.app.motionviewer.hasBody
import com.upphysical.app.motionviewer.viewerPoseAt
import com.upphysical.app.tennis.RacketPlayback
import com.upphysical.app.tennis.RacketPlaybackMode
import com.upphysical.app.tennis.RacketTrackIdentity
import com.upphysical.app.tennis.extractRacketTrack
import com.upphysical.motion.ChunkedMotionTimeline
import com.upphysical.motion.MotionJson
import com.upphysical.motion.MotionPreview
import com.upphysical.motion.MotionRecordingIndex
import com.upphysical.motion.validate
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlinx.serialization.encodeToString
import org.json.JSONObject

/** Use a pixel-masked clip and poses extracted from that exact clip; no clean hand data enters the solver. */
internal suspend fun measureMaskedRacket(context: Context, sha: String): String {
    require(Regex("[a-f0-9]{64}").matches(sha))
    val uri = Uri.fromFile(File(context.cacheDir, "tennis-sample.mp4"))
    require(cancellableSha256(context, uri) == sha)
    val archive = File(context.cacheDir, "sample-joints-$sha.zip")
    val scratch = Files.createTempDirectory(context.cacheDir.toPath(), "masked-racket-").toFile()
    try {
        return ZipFile(archive).use { zip ->
            fun read(name: String): String {
                val entry = requireNotNull(zip.getEntry(name))
                require(entry.size in 1..16_777_216)
                return zip.getInputStream(entry).bufferedReader().use { it.readText() }
            }
            val index = MotionJson.decodeFromString<MotionRecordingIndex>(read("index.json"))
            index.validate()
            require(index.sourceSha256 == sha && index.durationUs <= 60_000_000)
            val poses = ChunkedMotionTimeline(index, loadChunk = { info ->
                MotionJson.decodeFromString<MotionPreview>(read(info.fileName))
            })
            val track = extractRacketTrack(context, uri, poses,
                RacketTrackIdentity(index.captureId, sha, 0L, index.durationUs), scratch)
            val playback = RacketPlayback(track, poses)
            val output = File(context.cacheDir, "pixel-mask-racket.jsonl")
            var rows = 0
            output.bufferedWriter().use { writer ->
                var next = poses.nextRecordedUs(-1, poses.durationUs)
                while (next != null) {
                    val us = next
                    val display = poses.viewerPoseAt(us)
                    val old = if (display.referenceUs == null && display.avatar.hasBody && display.sample?.inferred != true) track.at(us) else null
                    // Measure only evidence-based recovery. The viewer's always-present prop
                    // has no measured pixel position during its unsupported intervals.
                    val restored = if (display.referenceUs != null || display.avatar.torso == null) null else
                        playback.sample(us)?.takeIf { row ->
                            (display.sample?.inferred != true || row.mode == RacketPlaybackMode.HandCoupled) &&
                                row.observation.let { o -> AthleteRacketDirection.fromImage(o.wristIndex,o.gripX,o.gripY,
                                    o.headX,o.headY,playback.width,playback.height) != null }
                        }
                    val json = JSONObject().put("t", us).put("sha256", sha)
                        .put("before", old?.let { JSONObject(MotionJson.encodeToString(it)) } ?: JSONObject.NULL)
                        .put("after", restored?.let { JSONObject(MotionJson.encodeToString(it.observation)) } ?: JSONObject.NULL)
                        .put("mode", restored?.mode?.name ?: "Hidden")
                    writer.appendLine(json.toString())
                    rows++
                    next = poses.nextRecordedUs(us, poses.durationUs)
                }
            }
            "source=$sha frames=$rows directCount=${track.count}"
        }
    } finally { scratch.deleteRecursively() }
}
