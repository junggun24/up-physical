package com.upphysical.app.tennis

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.upphysical.app.capture.attachLocalVideo
import com.upphysical.app.capture.readDisplayFrame
import com.upphysical.app.capture.displaySideAtMost
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionFrameSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class TennisSceneFrame(val positionUs: Long, val image: Bitmap, val equipment: TennisEquipment,
    val pose: MotionFrame? = null)

internal fun tennisScenePoses(source: MotionFrameSource, centerUs: Long): List<MotionFrame> {
    val center = centerUs.coerceIn(0L, source.durationUs)
    val start = (center - 100_000L).coerceAtLeast(0L)
    val end = center + minOf(100_000L, source.durationUs - center)
    var previous = start - 1
    return buildList {
        // The recording contract caps analysis at 60 Hz (at most thirteen samples in 200 ms).
        while (size < 13) {
            val next = source.nextRecordedUs(previous, end) ?: break
            require(next > previous && next <= end)
            add(checkNotNull(source.frameAt(next)).also { require(it.timestampUs == next) })
            previous = next
        }
    }
}

internal suspend fun inspectTennisScene(
    context: Context, sourceUri: Uri, preview: MotionFrameSource, offsetUs: Long, centerUs: Long,
): List<TennisSceneFrame> {
    val result = ArrayList<TennisSceneFrame>()
    try {
        withContext(Dispatchers.Default) {
            val poses = tennisScenePoses(preview, centerUs)
            if (poses.isEmpty()) return@withContext
            val reader = MediaMetadataRetriever()
            try {
                reader.attachLocalVideo(context, sourceUri)
                val frameSize = reader.displaySideAtMost(1024)
                TennisEquipmentDetector(context).use { detector ->
                    for (frame in poses) {
                        currentCoroutineContext().ensureActive()
                        val image = reader.readDisplayFrame(Math.addExact(offsetUs, frame.timestampUs), frameSize)
                        try {
                            val found = detector.detect(image, frame.imageLandmarks)
                            result.add(TennisSceneFrame(frame.timestampUs, image, found, frame))
                        } catch (error: Throwable) {
                            image.recycle()
                            throw error
                        }
                    }
                }
            } finally {
                reader.release()
            }
        }
        val first = result.firstOrNull()?.image ?: return emptyList()
        val consistent = result.map { RacketEvidence(it.positionUs, it.equipment, it.pose?.imageLandmarks) }
            .corroborateRacketHands(first.width, first.height)
        return result.mapIndexed { i, frame -> frame.copy(equipment = consistent[i]) }
    } catch (error: Throwable) {
        result.forEach { it.image.recycle() }
        throw error
    }
}
