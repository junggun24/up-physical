package com.upphysical.app.pose

import android.content.Context
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.capture.PersonPickerRequest
import com.upphysical.app.capture.PersonPreviewSession
import com.upphysical.app.capture.sceneWindow
import com.upphysical.capture.requireUuid
import java.nio.file.Files

/** Use a caller-specified local capture. Never publish over the user's existing avatar. */
internal suspend fun verifySceneSelection(context: Context, id: String, positionMs: Long): String {
    requireUuid(id)
    val captures = CaptureRepository(context)
    val manifest = captures.store.read(id)
    val source = captures.sourceUri(id)
    val video = manifest.video
    val scene = sceneWindow(positionMs, video.durationMs)
    val request = PersonPickerRequest(id, source, video.durationMs, scene.range, video.height, video.rotationDegrees, scene.anchorUs)
    val picker = PersonPreviewSession(context, request)
    val person = try {
        val first = picker.load(scene.anchorUs) {}
        val selected = try { first.people.first() } finally { first.bitmap.recycle() }
        val neighbour = picker.load((scene.anchorUs - 100_000).coerceAtLeast(scene.range.startUs)) {}
        neighbour.bitmap.recycle()
        selected
    } finally { picker.close() }

    var before = 0
    var after = 0
    var total = 0
    var previousUs = -1L
    val scratch = Files.createTempDirectory(context.cacheDir.toPath(), "scene-fixture-").toFile()
    val durationUs = try {
        VideoPoseExtractor(context).extract(source, manifest, scene.range, null, person, null,
            reversePrefix = ReversePrefix(scratch), onChunk = { chunk, _ ->
                for (frame in chunk.frames) {
                    check(frame.timestampUs > previousUs)
                    previousUs = frame.timestampUs
                    total++
                    if (frame.landmarks != null) {
                        if (scene.range.startUs + frame.timestampUs < person.anchorUs) before++ else after++
                    }
                }
            }, onStage = {}, onProgress = {})
    } finally { scratch.deleteRecursively() }
    check(before > 0 && after > 0) { "Expected observed poses on both sides: before=$before after=$after total=$total" }
    check(durationUs == (scene.range.endUs ?: video.durationMs * 1_000) - scene.range.startUs)
    return "PASS before=$before after=$after total=$total durationUs=$durationUs"
}
