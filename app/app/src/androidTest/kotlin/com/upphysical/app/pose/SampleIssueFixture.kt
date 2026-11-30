package com.upphysical.app.pose

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.PowerManager
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.capture.attachLocalVideo
import com.upphysical.app.capture.displaySideAtMost
import com.upphysical.app.capture.readDisplayFrame
import com.upphysical.app.tennis.RacketTrackIdentity
import com.upphysical.app.tennis.extractRacketTrack
import com.upphysical.motion.ChunkedMotionTimeline
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionJson
import com.upphysical.motion.MotionPreview
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject

internal suspend fun <T> withSampleAnalysisWakeLock(context: Context, block: suspend () -> T): T {
    val lock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UpPhysical:sample-test")
    lock.acquire(15 * 60_000L)
    return try { block() } finally { if (lock.isHeld) lock.release() }
}

/** Local comparison stills from the exact saved source. Never writes the capture or its analysis. */
internal suspend fun exportSampleIssueFrames(context: Context, id: String): String = withContext(Dispatchers.IO) {
    val capture = CaptureRepository(context)
    val manifest = capture.store.read(id)
    val uri = capture.sourceUri(id)
    check(cancellableSha256(context, uri) == manifest.video.sha256)
    val duration = manifest.video.durationMs * 1_000L
    val times = listOf(8_957_500L, 10_988_922L, 11_322_133L, 11_488_733L, 11_655_300L,
        12_022_055L, 13_021_400L, 14_020_722L, 15_020_066L, 16_019_411L, 18_018_066L,
        22_015_411L, 30_010_077L, 40_003_411L, 50_000_000L, 60_000_000L, 70_000_000L)
        .filter { it < duration }
    val archive = File(context.cacheDir, "sample-issue-frames.zip")
    val reader = MediaMetadataRetriever()
    try {
        reader.attachLocalVideo(context, uri)
        val side = reader.displaySideAtMost(1440)
        ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            for (us in times) {
                val frame = reader.readDisplayFrame(us, side)
                try {
                    zip.putNextEntry(ZipEntry("$us.jpg"))
                    check(frame.compress(Bitmap.CompressFormat.JPEG, 93, zip))
                    zip.closeEntry()
                } finally { frame.recycle() }
            }
        }
    } finally { reader.release() }
    "capture=$id source=${manifest.video.sha256} frames=${times.size} archive=${archive.name}"
}

/** Copy only a short compressed range so a host decoder can independently check the source pixels. */
internal suspend fun exportSampleBitstream(context: Context, id: String): String = withContext(Dispatchers.IO) {
    val capture = CaptureRepository(context)
    val manifest = capture.store.read(id)
    val uri = capture.sourceUri(id)
    check(cancellableSha256(context, uri) == manifest.video.sha256)
    val extractor = MediaExtractor()
    val output = File(context.cacheDir, "sample-issue-video.mp4")
    try {
        extractor.setDataSource(context, uri, null)
        val video = (0 until extractor.trackCount).first { i ->
            extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        }
        extractor.selectTrack(video)
        extractor.seekTo(8_000_000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val start = extractor.sampleTime
        check(start in 0..8_000_000L)
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var count = 0
        try {
            muxer.setOrientationHint(manifest.video.rotationDegrees)
            val track = muxer.addTrack(extractor.getTrackFormat(video))
            muxer.start()
            var bytes = ByteBuffer.allocateDirect(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            while (extractor.sampleTime in start until 22_000_000L) {
                val size = extractor.sampleSize
                check(size in 1..16_777_216)
                if (size > bytes.capacity()) bytes = ByteBuffer.allocateDirect(size.toInt())
                bytes.clear()
                check(extractor.readSampleData(bytes, 0).toLong() == size)
                bytes.position(0)
                bytes.limit(size.toInt())
                val key = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                info.set(0, size.toInt(), extractor.sampleTime - start, key)
                muxer.writeSampleData(track, bytes, info)
                count++
                if (!extractor.advance()) break
            }
            check(count > 0)
            muxer.stop()
        } finally { muxer.release() }
        "capture=$id source=${manifest.video.sha256} originUs=$start frames=$count bytes=${output.length()} file=${output.name}"
    } finally { extractor.release() }
}

/** Replace only this saved analysis, after rechecking its native frame grid and the reported interval. */
internal suspend fun applySampleIssueRepair(context: Context, id: String): String = withContext(Dispatchers.IO) {
    val capture = CaptureRepository(context)
    val store = LocalMotionRepository(context)
    val manifest = capture.store.read(id)
    val uri = capture.sourceUri(id)
    val saved = checkNotNull(store.openSaved(manifest))
    val originalCoverage = checkNotNull(store.completedCoverage(id))
    val range = store.completedRange(id)
    val target = checkNotNull(store.completedTarget(id))
    check(store.pendingRange(id) == null)
    val receipt = File(context.cacheDir, "sample-issue-apply-progress.txt")
    receipt.writeText("Preparing ${manifest.video.durationMs} ms of verified source\n")
    var lastPercent = -1
    val prepared = store.prepare(manifest, uri, range, target, onStage = { receipt.appendText("$it\n") }) {
        val percent = (it * 100).toInt().coerceIn(0, 100)
        if (percent / 5 > lastPercent / 5 || lastPercent < 0) {
            receipt.appendText("Pose $percent%\n")
            lastPercent = percent
        }
    }
    try {
        val pointer = MotionJson.parseToJsonElement(prepared.pointer.readText()).jsonObject
        val coverage = MotionJson.decodeFromString<TrackingCoverage>(pointer.getValue("coverage").toString())
        val index = prepared.index
        val next = ChunkedMotionTimeline(index, loadChunk = { chunk ->
            MotionJson.decodeFromString<MotionPreview>(File(prepared.directory, chunk.fileName).readText())
        })
        fun points(source: MotionFrameSource): List<Long> = buildList {
            var us = source.nextRecordedUs(-1L, source.durationUs)
            while (us != null) { add(us); us = source.nextRecordedUs(us, source.durationUs) }
        }
        check(index.sourceSha256 == manifest.video.sha256 && range.startUs == 0L)
        check(coverage.total == originalCoverage.total && coverage.observed > originalCoverage.observed)
        val pts = points(next)
        check(next.durationUs == saved.durationUs && pts == points(saved)) { "Native timestamps changed" }
        val focus = pts.filter { it in 13_500_000L..16_500_000L }
        val observed = focus.count { next.frameAt(it)?.landmarks != null }
        check(focus.size >= 60 && observed * 5 >= focus.size * 4) { "Reported interval remains untracked: $observed/${focus.size}" }
        receipt.appendText("Pose ready $coverage, reported interval $observed/${focus.size}. Racket analysis starting.\n")
        lastPercent = -1
        val track = extractRacketTrack(context, uri, next,
            RacketTrackIdentity(prepared.directory.name, index.sourceSha256, range.startUs, index.durationUs), prepared.directory) {
            val percent = (it * 100).toInt().coerceIn(0, 100)
            if (percent / 10 > lastPercent / 10 || lastPercent < 0) {
                receipt.appendText("Racket $percent%\n")
                lastPercent = percent
            }
        }
        val racketsInFocus = (0 until track.count).count { track.observationAtIndex(it).positionUs in 13_500_000L..16_500_000L }
        check(racketsInFocus > 0) { "No measured racket heading in the reported interval" }
        store.publish(prepared)
        check(store.completedTarget(id) == target && store.completedRange(id) == range)
        receipt.appendText("Published ${prepared.directory.name}\n")
        "PASS before=$originalCoverage after=$coverage targetFrames=$observed/${focus.size} racketRows=${track.count} racketRowsInFocus=$racketsInFocus exactPts=true generation=${prepared.directory.name}"
    } finally { store.discard(prepared) }
}
