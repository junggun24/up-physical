package com.upphysical.app.pose

import android.content.Context
import android.media.MediaMetadataRetriever
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.capture.attachLocalVideo
import com.upphysical.app.capture.displaySideAtMost
import com.upphysical.app.capture.readDisplayFrame
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionLandmark
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Test-only, aggregate full-frame/crop IMAGE passes on the same still. Neither is ground truth. */
internal suspend fun probeWristVisibility(context: Context, id: String): String {
    val repo = CaptureRepository(context)
    val manifest = repo.store.read(id)
    val uri = repo.sourceUri(id)
    check(cancellableSha256(context, uri) == manifest.video.sha256)
    val local = LocalMotionRepository(context)
    val source = checkNotNull(local.openSaved(manifest))
    val offset = local.completedRange(id).startUs
    val reader = MediaMetadataRetriever()
    val report = StringBuilder()
    val major = listOf(11, 13, 15, 12, 14, 16, 23, 25, 27, 24, 26, 28)
    var paired = 0
    val all = IntArray(3)
    val wrists = IntArray(3)
    val joints = IntArray(3)
    fun visible(frame: MotionFrame, joint: Int): Boolean {
        val world = frame.landmarks?.get(joint) ?: return false
        val p = frame.imageLandmarks?.get(joint) ?: return false
        return minOf(world.visibility, p.visibility) >= .6 && p.x in 0.0..1.0 && p.y in 0.0..1.0
    }
    try {
        reader.attachLocalVideo(context, uri)
        val side = reader.displaySideAtMost(1440)
        val options = PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(POSE_MODEL_ASSET).build())
            .setRunningMode(RunningMode.IMAGE).setNumPoses(MAX_TRACKED_PEOPLE).build()
        PoseLandmarker.createFromOptions(context, options).use { fullDetector ->
            FocusedPoseDetector(context).use { focused ->
                for (i in 0 until 10) {
                    val time = source.nextRecordedUs((i + .5).times(source.durationUs / 10.0).toLong() - 1, source.durationUs) ?: continue
                    val saved = source.frameAt(time)?.takeIf { it.timestampUs == time }
                    val image = saved?.imageLandmarks
                    report.append("pts=$time ")
                    if (image == null) { report.appendLine("noSavedTarget"); continue }
                    val bitmap = reader.readDisplayFrame(offset + time, side)
                    try {
                        val anchor = wristReference(image, time + offset, bitmap.width, bitmap.height)
                        if (anchor == null) { report.appendLine("noTorso"); continue }
                        val core = checkNotNull(anchor.torso)
                        report.append("framePx=${bitmap.width}x${bitmap.height} torsoPx=${(core.spanY * bitmap.height).roundToInt()} ")
                        val input = BitmapImageBuilder(bitmap.copy(android.graphics.Bitmap.Config.ARGB_8888,false)).build()
                        val full = try {
                            val result = fullDetector.detect(input)
                            val candidates = indexedPersonTargets(result, bitmap, offset + time).filter { item ->
                                val t = item.value.torso ?: return@filter false
                                hypot((core.x - t.x) / core.spanX, (core.y - t.y) / core.spanY) <= 1.20f
                            }
                            val only = candidates.singleOrNull()
                            val t = only?.value?.torso
                            if (only == null || t == null || hypot((core.x - t.x) / core.spanX, (core.y - t.y) / core.spanY) > .6f ||
                                abs(ln(t.spanY / core.spanY)) > .30f) null
                            else motionFrame(result, only.index, time)
                        } finally { input.close() }
                        if (full == null) { report.appendLine("ambiguousOrMissingFullTarget"); continue }
                        val crop = focused.observe(bitmap, anchor, offset + time, time)?.pose
                        if (crop == null) { report.appendLine("ambiguousOrMissingCropTarget"); continue }
                        paired++
                        for ((k, frame) in listOf(saved, full, crop).withIndex()) {
                            val count = major.count { visible(frame, it) }
                            val w = listOf(15,16).count { visible(frame, it) }
                            joints[k] += count
                            wrists[k] += w
                            if (count == 12) all[k]++
                            report.append("$count/12,w=$w ")
                        }
                        report.appendLine()
                    } finally { bitmap.recycle() }
                }
            }
        }
    } finally { reader.release() }
    return report.append("paired=$paired saved/full/crop joints=${joints.joinToString("/")} of ${12*paired}; " +
        "wrists=${wrists.joinToString("/")} of ${2*paired}; all12=${all.joinToString("/")} of $paired").toString()
}

private fun wristReference(points: List<MotionLandmark>, time: Long, width: Int, height: Int): PersonTarget? {
    val torso = listOf(11,12,23,24).map(points::get)
    if (torso.any { it.visibility < .6 || it.x !in 0.0..1.0 || it.y !in 0.0..1.0 }) return null
    val cx = torso.map { it.x }.average()
    val cy = torso.map { it.y }.average()
    val diameter = sqrt(torso.sumOf { val x = (it.x - cx) * width; val y = (it.y - cy) * height; x*x + y*y })
    if (diameter < 2) return null
    val trusted = points.filter { it.visibility >= .35 && it.x in 0.0..1.0 && it.y in 0.0..1.0 }
    return PersonTarget(time, trusted.minOf { it.x }.toFloat(), trusted.minOf { it.y }.toFloat(),
        trusted.maxOf { it.x }.toFloat(), trusted.maxOf { it.y }.toFloat(), 0, 0,
        PersonTorso(cx.toFloat(), cy.toFloat(), (diameter / width).toFloat(), (diameter / height).toFloat()))
}
