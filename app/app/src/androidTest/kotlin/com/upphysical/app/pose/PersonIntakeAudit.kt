package com.upphysical.app.pose

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.capture.PersonPickerRequest
import com.upphysical.app.capture.PersonPreviewSession
import com.upphysical.app.capture.pickerSceneTimes
import com.upphysical.app.capture.sampleAutomaticPerson
import com.upphysical.capture.requireUuid
import com.upphysical.motion.MotionJson
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.encodeToString
import org.json.JSONArray
import org.json.JSONObject

/** Record the production intake decisions and the frames shown to the picker without writing an analysis. */
internal suspend fun auditPersonIntake(context: Context, id: String, extraProbesUs: List<Long> = emptyList()): String {
    requireUuid(id)
    val captures = CaptureRepository(context)
    val manifest = captures.store.read(id)
    val source = captures.sourceUri(id)
    val video = manifest.video
    check(cancellableSha256(context, source) == video.sha256) { "Source checksum changed" }
    val target = LocalMotionRepository(context).completedTarget(id)
    val request = PersonPickerRequest(id, source, video.durationMs, MotionRange(), video.height, video.rotationDegrees)
    val lastUs = maxOf(0L, Math.multiplyExact(video.durationMs, 1_000L) - 1_000L)
    val intakeTimes = pickerSceneTimes(0L, lastUs, null, null).take(5)
    val output = File(context.cacheDir, "person-intake-audit-$id.zip")
    val staging = File.createTempFile("person-intake-audit-", ".zip", context.cacheDir)
    try {
        val samples = linkedMapOf<Long, List<PersonTarget>>()
        val rows = JSONArray()
        val automatic = ZipOutputStream(staging.outputStream().buffered()).use { zip ->
            PersonPreviewSession(context, request).use { session ->
                suspend fun save(timeUs: Long) {
                    if (timeUs in samples) return
                    val preview = session.load(timeUs) {}
                    val bitmap = preview.bitmap
                    try {
                        val entry = "frames/$timeUs.jpg"
                        zip.putNextEntry(ZipEntry(entry))
                        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 94, zip)) { "Cannot write picker frame" }
                        zip.closeEntry()
                        val row = JSONObject().put("requestedUs", timeUs).put("image", entry)
                            .put("width", bitmap.width).put("height", bitmap.height)
                            .put("people", JSONArray(MotionJson.encodeToString(preview.people)))
                        if (preview.people.size > 1) row.put("imageRetry", probeIntakeGeometry(context, bitmap, timeUs))
                        rows.put(row)
                        samples[timeUs] = preview.people
                    } finally { bitmap.recycle() }
                }

                for (timeUs in intakeTimes) save(timeUs)
                val (chosen, visited) = sampleAutomaticPerson(intakeTimes) { samples.getValue(it) }
                val multiTimes = intakeTimes.filter { samples.getValue(it).size > 1 }
                for (timeUs in multiTimes) {
                    for (offset in listOf(-300_000L, -150_000L, 150_000L, 300_000L)) {
                        save((timeUs + offset).coerceIn(0L, lastUs))
                    }
                }
                target?.anchorUs?.takeIf { it in 0..lastUs }?.let { save(it) }
                for (timeUs in extraProbesUs.distinct().take(20)) if (timeUs in 0..lastUs) save(timeUs)
                val pickerTime = if (chosen == null) (visited.entries.firstOrNull { it.value.size > 1 }
                    ?: visited.entries.firstOrNull { it.value.isNotEmpty() })?.key else null
                val report = JSONObject().put("captureId", id).put("sourceSha256", video.sha256)
                    .put("sourceDurationUs", video.durationMs * 1_000L).put("intakeTimesUs", JSONArray(intakeTimes))
                    .put("visitedUs", JSONArray(visited.keys)).put("pickerTimeUs", pickerTime ?: JSONObject.NULL)
                    .put("automaticTarget", chosen?.let { JSONObject(MotionJson.encodeToString(it)) } ?: JSONObject.NULL)
                    .put("savedTarget", target?.let { JSONObject(MotionJson.encodeToString(it)) } ?: JSONObject.NULL)
                    .put("frames", rows)
                zip.putNextEntry(ZipEntry("report.json"))
                zip.write(report.toString(2).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                "automaticUs=${chosen?.anchorUs} pickerUs=$pickerTime sampled=${intakeTimes.map { samples.getValue(it).size }} frames=${rows.length()}"
            }
        }
        Files.move(staging.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return "PASS $automatic file=cache/${output.name}"
    } finally { staging.delete() }
}

/** The retry records landmarks for comparison; decisions are always taken from the production session above. */
private fun probeIntakeGeometry(context: Context, bitmap: Bitmap, requestedUs: Long): JSONObject {
    val options = PoseLandmarker.PoseLandmarkerOptions.builder()
        .setBaseOptions(BaseOptions.builder().setModelAssetPath(POSE_MODEL_ASSET).setDelegate(Delegate.CPU).build())
        .setRunningMode(RunningMode.IMAGE).setNumPoses(MAX_TRACKED_PEOPLE).setOutputSegmentationMasks(false).build()
    return PoseLandmarker.createFromOptions(context, options).use { detector ->
        val image = BitmapImageBuilder(bitmap.copy(Bitmap.Config.ARGB_8888, false)).build()
        try {
            val result = detector.detect(image)
            val eligible = indexedPersonTargets(result, bitmap, requestedUs).sortedBy { it.value.left }
            val poses = eligible.map { motionFrame(result, it.index, requestedUs).imageLandmarks }
            JSONObject().put("rawPoseCount", result.landmarks().size)
                .put("people", JSONArray(MotionJson.encodeToString(eligible.map { it.value })))
                .put("imageLandmarks", JSONArray(MotionJson.encodeToString(poses)))
        } finally { image.close() }
    }
}
