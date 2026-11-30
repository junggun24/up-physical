package com.upphysical.app.pose

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.capture.PersonPickerRequest
import com.upphysical.app.capture.PersonPreviewSession
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Same displayed frame, same pose detector. Only aggregate confidence leaves the device. */
internal suspend fun probeLegVisibility(context: Context, id: String): String {
    val repo = CaptureRepository(context)
    val manifest = repo.store.read(id)
    val local = LocalMotionRepository(context)
    val target = requireNotNull(local.completedTarget(id))
    val range = local.completedRange(id)
    val track = requireNotNull(local.openSaved(manifest))
    val request = PersonPickerRequest(id, repo.sourceUri(id), manifest.video.durationMs, range,
        manifest.video.height, manifest.video.rotationDegrees, target.anchorUs)
    val options = PoseLandmarker.PoseLandmarkerOptions.builder()
        .setBaseOptions(BaseOptions.builder().setModelAssetPath(POSE_MODEL_ASSET).build())
        .setRunningMode(RunningMode.IMAGE).setNumPoses(MAX_TRACKED_PEOPLE).build()
    val report = StringBuilder()
    PoseLandmarker.createFromOptions(context, options).use { detector ->
        PersonPreviewSession(context, request).use { session ->
            for (offset in listOf(-1_200_000L, -600_000L, -100_000L, 0L, 250_000L, 600_000L, 1_200_000L)) {
                val us = target.anchorUs + offset
                val points = track.frameAt(us - range.startUs)?.imageLandmarks ?: continue
                val image = session.load(us) {}.bitmap
                try {
                    val torso = listOf(11,12,23,24)
                    val cx = torso.map { points[it].x }.average()
                    val cy = torso.map { points[it].y }.average()
                    val ys = points.map { it.y }.sorted()
                    val personHeight = ((ys[30]-ys[2])*image.height).coerceIn(image.height*.18,image.height*1.5)
                    val midY = (ys[30]+ys[2])*.5*image.height
                    val side = (personHeight*1.33).coerceAtLeast(32.0)
                    fun edge(center: Double, offset: Double, limit: Int) = (center+offset).roundToInt().coerceIn(0,limit)
                    val focus = Rect(edge(cx*image.width,-side/2,image.width),edge(midY,-side/2,image.height),
                        edge(cx*image.width,side/2,image.width),edge(midY,side/2,image.height))
                    report.append("pts=$us ")
                    for (box in listOf(Rect(0,0,image.width,image.height),focus)) {
                        val cropped = Bitmap.createBitmap(image,box.left,box.top,box.width(),box.height())
                        val backing = if (cropped === image) image.copy(Bitmap.Config.ARGB_8888,false) else cropped
                        val input = BitmapImageBuilder(backing).build()
                        try {
                            val candidates = detector.detect(input).landmarks().mapNotNull { p ->
                                val x=torso.map { p[it].x().toDouble() }.average()
                                val y=torso.map { p[it].y().toDouble() }.average()
                                val d=hypot((box.left+x*box.width())/image.width-cx,(box.top+y*box.height())/image.height-cy)
                                if (d < .075) d to p else null
                            }
                            val p=candidates.singleOrNull()?.second
                            report.append(if (p==null) "unmatched " else (25..28).joinToString(",") { (p[it].visibility().orElse(0f)*100).roundToInt().toString() }+" ")
                        } finally { input.close() }
                    }
                    report.appendLine()
                } finally { image.recycle() }
            }
        }
    }
    return report.toString()
}
