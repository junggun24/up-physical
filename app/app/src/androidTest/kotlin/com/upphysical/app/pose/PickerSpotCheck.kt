package com.upphysical.app.pose

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.capture.PersonPickerRequest
import com.upphysical.app.capture.PersonPreviewSession
import com.upphysical.capture.requireUuid
import kotlin.math.roundToInt

/** Independent IMAGE-mode observations from the normal picker. Candidate boxes are not identity labels. */
internal suspend fun spotCheckPickerFrames(context: Context, id: String, sensitive: Boolean = false): String {
    requireUuid(id)
    val captures = CaptureRepository(context)
    val manifest = captures.store.read(id)
    val video = manifest.video
    val source = captures.sourceUri(id)
    val motion = LocalMotionRepository(context)
    val anchor = checkNotNull(motion.completedTarget(id)) { "A published person selection is required" }
    val range = motion.completedRange(id)
    check(cancellableSha256(context, source) == video.sha256) { "Source checksum changed" }
    val request = PersonPickerRequest(id, source, video.durationMs, range, video.height, video.rotationDegrees, anchor.anchorUs)
    // Source-relative timestamp, normalized box coordinates (0..1000), median upper/lower clothing RGB.
    fun box(person: PersonTarget): String {
        val bounds = listOf(person.left, person.top, person.right, person.bottom).joinToString(",") { (it * 1000).roundToInt().toString() }
        fun rgb(value: Int) = value.toString(16).padStart(6, '0')
        return "[$bounds ${rgb(person.upperColor)} ${rgb(person.lowerColor)}]"
    }
    val timesMs = if (sensitive) listOf(500, 1500, 1900, 2000, 2100, 4000, 4350, 6850, 7200, 9100, 9350, 9600, 10500, 11000)
        else listOf(500, 1500, 2100, 2500, 4000, 6650, 8500, 9400, 10000, 11000)
    val intakeTimes = com.upphysical.app.capture.pickerSceneTimes(0L, video.durationMs * 1000L - 1000L, null, null)
    val timesUs = timesMs.map { it * 1_000L } + anchor.anchorUs + intakeTimes
    val report = StringBuilder("picker IMAGE eligible; sourceUs; boxes left/top/right/bottom permille upper/lower RGB\n")
    report.appendLine("anchorUs=${anchor.anchorUs} saved=${box(anchor)} rotation=${video.rotationDegrees}")
    val detector = if (sensitive) buildSensitiveDetector(context) else null
    try {
        PersonPreviewSession(context, request).use { session ->
            for (timeUs in timesUs.distinct().sorted()) {
                if (timeUs !in 0 until video.durationMs * 1000L) {
                    report.appendLine("us=$timeUs outsideSource")
                    continue
                }
                val preview = session.load(timeUs) {}
                try {
                    val people = preview.people.sortedBy { it.left }
                    if (timeUs in intakeTimes) report.appendLine("intake=$timeUs targets=$people")
                    report.appendLine("us=$timeUs image=${preview.bitmap.width}x${preview.bitmap.height} eligible=${people.size} ${people.joinToString(" ") { box(it) }}")
                    if (detector != null) {
                        report.appendLine("  " + lumaStats(preview.bitmap))
                        probeScale(detector, preview.bitmap, Rect(0, 0, preview.bitmap.width, preview.bitmap.height), timeUs, report)
                        if (timeUs in setOf(500_000L, 1_500_000L, 9_600_000L, 10_500_000L)) {
                            // Overlapping, location-independent regions. Do not discard a genuine athlete
                            // just because their position differs from the saved anchor near mid-clip.
                            val w = preview.bitmap.width
                            val h = preview.bitmap.height
                            val cw = maxOf(1, w * 2 / 3)
                            val ch = maxOf(1, h * 2 / 3)
                            for (x in setOf(0, w - cw)) for (y in setOf(0, h - ch)) {
                                probeScale(detector, preview.bitmap, Rect(x, y, x + cw, y + ch), timeUs, report)
                            }
                        }
                    }
                } finally { preview.bitmap.recycle() }
            }
        }
    } finally { detector?.close() }
    return report.toString()
}

private fun buildSensitiveDetector(context: Context): PoseLandmarker {
    val options = PoseLandmarker.PoseLandmarkerOptions.builder()
        .setBaseOptions(BaseOptions.builder().setModelAssetPath(POSE_MODEL_ASSET).setDelegate(Delegate.CPU).build())
        .setRunningMode(RunningMode.IMAGE).setNumPoses(MAX_TRACKED_PEOPLE)
        .setMinPoseDetectionConfidence(.30f).setMinPosePresenceConfidence(.30f)
        .setOutputSegmentationMasks(false).build()
    return PoseLandmarker.createFromOptions(context, options)
}

private fun probeScale(detector: PoseLandmarker, original: Bitmap, crop: Rect, us: Long, report: StringBuilder) {
    val region = Bitmap.createBitmap(original, crop.left, crop.top, crop.width(), crop.height())
    try {
        val input = BitmapImageBuilder(region.copy(Bitmap.Config.ARGB_8888, false)).build()
        try {
            val result = detector.detect(input)
            val eligible = indexedPersonTargets(result, region, us).associate { it.index to it.value }
            fun x(value: Float) = ((crop.left + value * crop.width()) * 1000 / original.width).roundToInt()
            fun y(value: Float) = ((crop.top + value * crop.height()) * 1000 / original.height).roundToInt()
            val rows = result.landmarks().mapIndexed { index, points ->
                val torso = listOf(11, 12, 23, 24).mapNotNull(points::getOrNull)
                val visible = points.filter { it.x().isFinite() && it.y().isFinite() && it.visibility().orElse(0f) >= .35f }
                val bounds = if (visible.isEmpty()) "?" else listOf(x(visible.minOf { it.x() }), y(visible.minOf { it.y() }),
                    x(visible.maxOf { it.x() }), y(visible.maxOf { it.y() })).joinToString(",")
                val center = if (torso.size == 4 && torso.all { it.x().isFinite() && it.y().isFinite() }) {
                    "${x(torso.map { it.x() }.average().toFloat())},${y(torso.map { it.y() }.average().toFloat())}"
                } else "?"
                val person = eligible[index]
                val clothes = person?.let { it.upperColor.toString(16).padStart(6, '0') + "/" + it.lowerColor.toString(16).padStart(6, '0') }
                "[$bounds torso=$center ${clothes ?: "ineligible"}]"
            }
            report.appendLine("  low30 roi=${crop.flattenToString()} raw=${rows.size} eligible=${eligible.size} ${rows.joinToString(" ")}")
        } finally { input.close() }
    } finally { if (region !== original) region.recycle() }
}

// Uniform, area-weighted grid of displayed SDR pixels; a brightness summary, not a visibility label.
private fun lumaStats(bitmap: Bitmap): String {
    val samples = IntArray(32 * 32)
    for (row in 0 until 32) for (col in 0 until 32) {
        val color = bitmap.getPixel((2 * col + 1) * bitmap.width / 64, (2 * row + 1) * bitmap.height / 64)
        val r = color ushr 16 and 255
        val g = color ushr 8 and 255
        val b = color and 255
        samples[row * 32 + col] = (54 * r + 183 * g + 19 * b + 128) / 256
    }
    samples.sort()
    fun p(percent: Int) = samples[(samples.size - 1) * percent / 100]
    return "lumaP05/P50/P95=${p(5)}/${p(50)}/${p(95)} nearBlackLt12=${samples.count { it < 12 }}/${samples.size}"
}
