package com.upphysical.app.tennis

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.upphysical.app.capture.attachLocalVideo
import com.upphysical.app.capture.displaySideAtMost
import com.upphysical.app.capture.readDisplayFrame
import com.upphysical.app.pose.CropBox
import com.upphysical.app.pose.FrameAccessException
import com.upphysical.app.pose.MotionRange
import com.upphysical.app.pose.OpenedMotionArtifact
import com.upphysical.app.pose.cancellableSha256
import com.upphysical.app.pose.VideoPoseExtractor
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionLandmark
import java.io.File
import java.util.TreeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private val racketAnalysisLock = Mutex()

private class NarrowRacketCrop(private val bitmap: Bitmap, private val search: TennisSearch,
    private val width: Int, private val height: Int) : AutoCloseable {
    fun detect(detector: TennisEquipmentDetector, points: List<MotionLandmark>): TennisEquipment? =
        search.racketFromNarrowerCrop(detector.readRegionCandidates(bitmap, search, width, height).rackets, points)

    override fun close() {
        if (!bitmap.isRecycled) bitmap.recycle()
    }
}

internal suspend fun automaticRacketTrack(context: Context, sourceUri: Uri, preview: MotionFrameSource, offsetUs: Long,
    onProgress: suspend (Float) -> Unit = {}): RacketTrack? = withContext(Dispatchers.IO) {
    val artifact = preview as? OpenedMotionArtifact ?: return@withContext null
    val identity = artifact.racketIdentity(offsetUs)
    racketAnalysisLock.withLock {
        openRacketTrack(artifact.generationDirectory, identity, includeLegacy = false)
            ?: extractRacketTrack(context, sourceUri, artifact, identity, artifact.generationDirectory, onProgress)
    }
}

/** Write derivative coordinates into the selected generation. QA may build an isolated fresh copy. */
internal suspend fun extractRacketTrack(context: Context, uri: Uri, source: MotionFrameSource,
    identity: RacketTrackIdentity, directory: File, onProgress: suspend (Float) -> Unit = {}): RacketTrack {
    val reader = MediaMetadataRetriever()
    val narrow = ArrayList<NarrowRacketCrop?>(9)
    try {
        reader.attachLocalVideo(context, uri)
        val rotation = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        val codedWidth = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        val codedHeight = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        val width = if (rotation % 180 == 0) codedWidth else codedHeight
        val height = if (rotation % 180 == 0) codedHeight else codedWidth
        val side = reader.displaySideAtMost(1024)
        val end = Math.addExact(identity.offsetUs, source.durationUs)
        writeRacketTrack(directory, identity, width, height) { emit ->
            val confirmed = TreeMap<Long, RacketObservation>()
            val evidence = RacketEvidenceFilter(width, height) { confirmed[it.positionUs] = it }
            TennisEquipmentDetector(context).use { detector ->
                var next = source.nextRecordedUs(-1, source.durationUs)
                var lastPercent = -1
                val window = ArrayList<RacketEvidence>(9)
                val rims = ArrayList<RacketHeadEstimate?>(9)
                var pending = 0
                var canReadNarrowCrop = true
                fun publishOne() {
                    val frame = window[pending]
                    val equipment = window.corroborateRacketHands(width, height)
                    fun primary(i: Int) = measuredRacket(window[i].us, equipment[i], window[i].points, width, height, rims[i])
                    val observation = primary(pending)
                    if (observation != null) evidence.accept(observation)
                    narrow[pending].use { closer ->
                        if (closer != null && observation == null && frame.points != null) {
                            // Wait for an original measurement before running the model a second time.
                            val before = (pending - 1 downTo 0).asSequence()
                                .takeWhile { frame.us - window[it].us <= RACKET_EVIDENCE_GAP_US }
                                .firstNotNullOfOrNull(::primary)
                            val after = (pending + 1 until window.size).asSequence()
                                .takeWhile { window[it].us - frame.us <= RACKET_EVIDENCE_GAP_US }
                                .firstNotNullOfOrNull(::primary)
                            val anchors = listOfNotNull(before, after)
                            if (anchors.isNotEmpty()) {
                                val retry = closer.detect(detector, frame.points)?.let {
                                    measuredRacket(frame.us, it, frame.points, width, height, null)
                                }
                                if (retry != null && anchors.all { compatible(it, retry, width, height) }) {
                                    confirmed[retry.positionUs] = retry
                                }
                            }
                        }
                    }
                    narrow[pending] = null
                    // The original detector may still settle a pair up to 100 ms behind this frame.
                    evidence.advance(frame.us)
                    while (true) {
                        val nextConfirmed = confirmed.firstEntry() ?: break
                        if (nextConfirmed.key >= frame.us - RACKET_EVIDENCE_GAP_US) break
                        emit(nextConfirmed.value)
                        confirmed.pollFirstEntry()
                    }
                    pending++
                    if (pending > 4) {
                        window.removeAt(0)
                        rims.removeAt(0)
                        narrow.removeAt(0)
                        pending--
                    }
                }
                suspend fun measure(positionUs: Long, bitmap: Bitmap?, crop: TennisSearch? = null, fullW: Int = width, fullH: Int = height,
                    readCrop: ((CropBox) -> Bitmap)? = null) {
                    val pose = source.frameAt(positionUs)?.takeIf { it.timestampUs == positionUs }
                    val points = pose?.imageLandmarks
                    val result = when {
                        bitmap == null || points == null -> TennisEquipment(null, null, null)
                        crop == null -> detector.detect(bitmap, points)
                        else -> detector.detectRegion(bitmap.copy(Bitmap.Config.ARGB_8888, false), crop, fullW, fullH)
                    }
                    val region = if (crop == null) EquipmentRegion(0, 0, fullW, fullH, fullW, fullH)
                        else EquipmentRegion(crop.x, crop.y, crop.side, crop.side, fullW, fullH)
                    val rim = bitmap?.let { racketRimInImage(it, region, result.racket, points) }
                    rims.add(rim)
                    val retry = if (canReadNarrowCrop && rim == null && crop != null && points != null && readCrop != null) {
                        crop.narrowerRacketSearch(result, points)?.let { close ->
                            try {
                                val image = readCrop(CropBox(close.x, close.y, close.x + close.side, close.y + close.side))
                                NarrowRacketCrop(image, close, fullW, fullH)
                            } catch (failure: FrameAccessException) {
                                canReadNarrowCrop = false
                                android.util.Log.i("UpPhysicalRacket", "Narrow racket crop unavailable", failure)
                                null
                            }
                        }
                    } else null
                    narrow.add(retry)
                    window.add(RacketEvidence(positionUs, result, points))
                    if (window.size - pending >= 5) publishOne()
                    next = source.nextRecordedUs(positionUs, source.durationUs)
                    val percent = (100.0 * positionUs / source.durationUs).toInt()
                    if (percent > lastPercent) {
                        lastPercent = percent
                        onProgress(percent / 100f)
                    }
                }
                // For legacy conversions/unsupported codec outputs, finish any outstanding stored timestamps
                // using Android's display-oriented reader. A missing frame throws, leaving the cache retryable.
                suspend fun drainBefore(limitUs: Long) {
                    while (true) {
                        val positionUs = next ?: break
                        if (positionUs >= limitUs) break
                        currentCoroutineContext().ensureActive()
                        val bitmap = if (source.frameAt(positionUs)?.imageLandmarks == null) null
                            else reader.readDisplayFrame(Math.addExact(identity.offsetUs, positionUs), side)
                        try { measure(positionUs, bitmap) } finally { bitmap?.recycle() }
                    }
                }
                try {
                    val range = MotionRange(identity.offsetUs, end)
                    var cropped: TennisSearch? = null
                    var fullW = width
                    var fullH = height
                    VideoPoseExtractor(context).scanReviewImages(uri, range, rotation, end, wanted = { us ->
                        val time = us - identity.offsetUs
                        next?.let { time >= it } == true && source.frameAt(time)?.let { it.timestampUs == time && it.imageLandmarks != null } == true
                    }, selectCrop = { us, w, h ->
                        fullW = w
                        fullH = h
                        cropped = TennisSearch.from(w,h, source.frameAt(us - identity.offsetUs)?.imageLandmarks)
                        cropped?.let { CropBox(it.x, it.y, it.x+it.side, it.y+it.side) }
                    }) { us, image, readCrop ->
                        val time = us - identity.offsetUs
                        drainBefore(time)
                        if (next == time) measure(time, image, cropped, fullW, fullH, readCrop)
                    }
                } catch (failure: FrameAccessException) {
                    android.util.Log.i("UpPhysicalRacket", "Using presentation-time frame retrieval", failure)
                } catch (failure: MediaCodec.CodecException) {
                    android.util.Log.i("UpPhysicalRacket", "Codec unavailable for equipment pass", failure)
                }
                drainBefore(Long.MAX_VALUE)
                while (pending < window.size) publishOne()
                evidence.finish()
                confirmed.values.forEach(emit)
                if (uri.scheme == "content") {
                    require(cancellableSha256(context, uri) == identity.sourceSha256) { "라켓 추적 중 원본 영상이 변경되었습니다" }
                }
                currentCoroutineContext().ensureActive()
            }
        }
    } finally {
        narrow.forEach { it?.close() }
        reader.release()
    }
    return checkNotNull(openRacketTrack(directory, identity, includeLegacy = false)) { "라켓 추적 결과를 열 수 없습니다" }
}

/** Pose supplies a hand anchor. The head direction comes from the detected racket in the source image. */
internal fun measuredRacket(us: Long, equipment: TennisEquipment, points: List<MotionLandmark>?, width: Int, height: Int,
    rim: RacketHeadEstimate?): RacketObservation? {
    val boxHead = equipment.estimatedHead(points, width, height)
    val head = when {
        rim == null -> boxHead ?: return null
        boxHead?.wristIndex == rim.wristIndex -> RacketHeadEstimate(rim.wristIndex,
            rim.x*.8f + boxHead.x*.2f, rim.y*.8f + boxHead.y*.2f)
        else -> rim
    }
    val wrist = points?.getOrNull(head.wristIndex) ?: return null
    val fingers = listOf(head.wristIndex + 2, head.wristIndex + 4).map { points[it] }.filter {
        it.visibility >= .65 && it.x in 0.0..1.0 && it.y in 0.0..1.0
    }
    // The index/little midpoint approximates the handle when both fingers stay near the wrist.
    val palmX = fingers.takeIf { it.size == 2 }?.map { it.x }?.average()
    val palmY = fingers.takeIf { it.size == 2 }?.map { it.y }?.average()
    val usePalm = palmX != null && palmY != null && kotlin.math.hypot((palmX - wrist.x) * width, (palmY - wrist.y) * height) <
        .5 * kotlin.math.hypot((head.x - wrist.x) * width, (head.y - wrist.y) * height)
    val gripX = if (usePalm) palmX!! else wrist.x
    val gripY = if (usePalm) palmY!! else wrist.y
    if (gripX !in 0.0..1.0 || gripY !in 0.0..1.0) return null
    return RacketObservation(us, head.wristIndex, gripX.toFloat(), gripY.toFloat(), head.x, head.y, checkNotNull(equipment.racket).score)
}
