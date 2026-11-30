package com.upphysical.app.tennis

import com.upphysical.app.motionviewer.AthleteRacketDirection
import com.upphysical.app.motionviewer.displayedRacket
import com.upphysical.app.motionviewer.hasBody
import com.upphysical.app.motionviewer.viewerPoseAt
import com.upphysical.motion.*
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.*

/** Host JVM benchmark. The only annotation-derived input supplied here is a list of timestamps;
 * manual hand identities and image coordinates are opened by the scorer AFTER predictions are frozen.
 * Args: raw joint directory, S25 observation JSONL, schedule CSV, output TSV. */
fun main(args: Array<String>) {
    val raw = File(args[0])
    val index = MotionJson.decodeFromString<MotionRecordingIndex>(File(raw,"index.json").readText())
    val chunks = index.chunks.associate { it.fileName to MotionJson.decodeFromString<MotionPreview>(File(raw,it.fileName).readText()) }
    val pts = chunks.values.flatMap { it.frames.map(MotionFrame::timestampUs) }
    val lines = File(args[1]).readLines().map { Json.parseToJsonElement(it).jsonObject }
    val header = lines.first()
    val width = header.getValue("width").jsonPrimitive.int
    val height = header.getValue("height").jsonPrimitive.int
    check(index.sourceSha256 == header.getValue("source_sha256").jsonPrimitive.content)
    check(header.getValue("durationUs").jsonPrimitive.long == index.durationUs)
    val rows = lines.drop(1)
    check(rows.map { it.getValue("positionUs").jsonPrimitive.long } == pts)
    val direct = rows.mapNotNull { row ->
        val v = row["observation"] ?: return@mapNotNull null
        if (v == JsonNull) return@mapNotNull null
        val point = MotionJson.decodeFromJsonElement<RacketObservation>(v)
        check(point.positionUs == row.getValue("positionUs").jsonPrimitive.long)
        point.takeUnless { it.interpolated }
    }
    check(direct.size == header.getValue("count").jsonPrimitive.int)
    val missing = MotionLandmark(0.0,0.0,0.0,0.0)
    fun applyMask(data: List<MotionLandmark>?) = data?.mapIndexed { i,p -> if (i in 15..22) missing else p }
    fun source(fromUs: Long,toUs: Long,maskHands: Boolean): ChunkedMotionTimeline {
        val altered = chunks.mapValues { (_,chunk) -> if (!maskHands) chunk else chunk.copy(frames=chunk.frames.map { f ->
            if (f.timestampUs !in fromUs..toUs) f else f.copy(landmarks=applyMask(f.landmarks),imageLandmarks=applyMask(f.imageLandmarks))
        }) }
        return ChunkedMotionTimeline(index,{ altered.getValue(it.fileName) })
    }
    val dir = Files.createTempDirectory("racket-blind-").toFile()
    val identity = RacketTrackIdentity(dir.name,index.sourceSha256,0,index.durationUs)
    val schedule = File(args[2]).readLines().drop(1)
    try {
        File(args[3]).bufferedWriter().use { out ->
            out.appendLine("frame\tduration\tguard\thandsMasked\talgorithm\tmode\tviewerLive\tviewerNotInferred\tshown\thand\tgripX\tgripY\theadX\theadY\tconfidence\tdirectRemoved\tleftGapUs\trightGapUs")
            for (line in schedule) {
                val (center,length,guard) = line.split(',').map(String::toInt)
                val radius = length/2
                val lo = if (length==0) 1L else pts[maxOf(0,center-radius-guard)]
                val hi = if (length==0) 0L else pts[minOf(pts.lastIndex,center+radius+guard)]
                val keep = direct.filter { it.positionUs !in lo..hi }
                // Overwrite the measured-only track before opening it. No disk or memory result
                // from another trial (or from the complete racket track) enters the sampler.
                writeRacketTrack(dir,identity,width,height) { emit -> keep.forEach(emit) }
                val track = checkNotNull(openRacketTrack(dir,identity))
                val us = pts[center]
                val left = keep.lastOrNull { it.positionUs < us }?.let {us-it.positionUs} ?: -1
                val right = keep.firstOrNull { it.positionUs > us }?.let {it.positionUs-us} ?: -1
                for (hands in if (length==0) listOf(false) else listOf(false,true)) {
                    val timeline = source(lo,hi,hands)
                    val pose = timeline.viewerPoseAt(us)
                    val live = pose.referenceUs == null && pose.avatar.hasBody
                    val observedPose = pose.sample?.inferred != true
                    val playback = RacketPlayback(track,timeline)
                    val estimate = playback.sample(us)
                    val old = track.at(us)
                    fun save(algorithm: String,mode: String,p: RacketObservation?,shown: Boolean) {
                        val values = listOf(center,length,guard,hands,algorithm,mode,live,observedPose,shown,
                            p?.wristIndex,p?.gripX,p?.gripY,p?.headX,p?.headY,p?.confidence,direct.size-keep.size,left,right)
                        out.appendLine(values.joinToString("\t") { it?.toString() ?: "" })
                    }
                    save("before",if (old==null) "Hidden" else if (old.interpolated) "Interpolated" else "Observed",old,old != null && live && observedPose &&
                        AthleteRacketDirection.fromImage(old.wristIndex,old.gripX,old.gripY,old.headX,old.headY,width,height)!=null)
                    save("after",estimate?.mode?.toString() ?: "Hidden",estimate?.observation,pose.displayedRacket(us,playback)!=null)
                }
            }
        }
    } finally {
        dir.deleteRecursively()
    }
}
