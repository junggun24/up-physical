package com.upphysical.app.motionviewer

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.upphysical.app.capture.attachLocalVideo
import com.upphysical.app.pose.MotionRange
import com.upphysical.app.pose.VideoPoseExtractor
import com.upphysical.motion.AvatarGeometry
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionLandmark
import kotlin.math.roundToInt

private const val MAX_SNAP_US = 50_000L

internal fun MotionFrameSource.poseReviewSample(positionUs: Long): MotionFrame? {
    val cursor = positionUs.coerceIn(0, durationUs)
    val previous = frameAt(cursor)?.takeIf { cursor - it.timestampUs in 0..MAX_SNAP_US }
    if (previous?.timestampUs == cursor) return previous
    val next = nextRecordedUs(cursor, cursor + minOf(MAX_SNAP_US, durationUs - cursor))
    return if (next != null && (previous == null || next - cursor < cursor - previous.timestampUs)) {
        frameAt(next)?.takeIf { it.timestampUs == next }
    } else previous
}

private val bodyLinks = listOf(
    11 to 12, 11 to 23, 12 to 24, 23 to 24,
    11 to 13, 13 to 15, 12 to 14, 14 to 16,
    23 to 25, 25 to 27, 24 to 26, 26 to 28,
    27 to 29, 29 to 31, 28 to 30, 30 to 32,
)
private val bodyPoints = bodyLinks.flatMap { (a, b) -> listOf(a, b) }.toSet()
private val extremities = mapOf(15 to "왼쪽 손목", 16 to "오른쪽 손목", 27 to "왼쪽 발목", 28 to "오른쪽 발목")

internal data class SourcePoseEvidence(
    val points: Map<Int, MotionLandmark>,
    val links: List<Pair<Int, Int>>,
    val uncertainExtremities: List<String>,
)

internal fun sourcePoseEvidence(frame: MotionFrame): SourcePoseEvidence {
    val image = frame.imageLandmarks ?: return SourcePoseEvidence(emptyMap(), emptyList(), emptyList())
    val visible = bodyPoints.mapNotNull { id ->
        image.getOrNull(id)?.takeIf {
            it.visibility >= AvatarGeometry.MIN_VISIBILITY && it.x in 0.0..1.0 && it.y in 0.0..1.0
        }?.let { id to it }
    }.toMap()
    return SourcePoseEvidence(visible, bodyLinks.filter { (a, b) -> a in visible && b in visible },
        extremities.filterKeys { it !in visible }.values.toList())
}

internal data class SourcePoseReview(val positionUs: Long, val image: Bitmap, val evidence: SourcePoseEvidence)

internal suspend fun readSourcePoseReview(context: Context, uri: Uri, pose: MotionFrame, offsetUs: Long): SourcePoseReview? {
    val sourceUs = Math.addExact(offsetUs, pose.timestampUs)
    val endUs = Math.addExact(sourceUs, 1)
    val rotation = MediaMetadataRetriever().let { reader ->
        try {
            reader.attachLocalVideo(context, uri)
            reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } finally { reader.release() }
    }
    var image: Bitmap? = null
    VideoPoseExtractor(context).scanReviewImages(uri, MotionRange(sourceUs, endUs), rotation, endUs,
        primarySide = 960, wanted = { it == sourceUs }, selectCrop = { _, _, _ -> null }) { _, bitmap, _ ->
        // The decoder owns and recycles its bitmap after the callback.
        image = bitmap.copy(Bitmap.Config.ARGB_8888, false)
    }
    return image?.let { SourcePoseReview(pose.timestampUs, it, sourcePoseEvidence(pose)) }
}

@Composable
internal fun SourcePoseReviewImage(review: SourcePoseReview, modifier: Modifier = Modifier) {
    val bitmap = remember(review.image) { review.image.asImageBitmap() }
    Canvas(modifier.fillMaxSize().semantics { contentDescription = "원본 영상에서 확인된 관절 위치" }) {
        drawImage(bitmap, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()))
        val screen = review.evidence.points.mapValues { (_, point) ->
            Offset(point.x.toFloat() * size.width, point.y.toFloat() * size.height)
        }
        val green = Color(0xFF5EFFE2)
        for ((a, b) in review.evidence.links) {
            val start = screen.getValue(a)
            val end = screen.getValue(b)
            drawLine(Color.Black, start, end, 4.dp.toPx())
            drawLine(green, start, end, 2.dp.toPx())
        }
        for (point in screen.values) {
            drawCircle(Color.Black, 3.5.dp.toPx(), point)
            drawCircle(green, 2.dp.toPx(), point)
        }
    }
}
