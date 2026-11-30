package com.upphysical.app.pose

import android.content.Context
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.capture.requireUuid
import com.upphysical.motion.MotionJson
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.*

/** Stream only matcher inputs and decisions. The target, range and source are exactly those of the published result. */
internal suspend fun auditPublishedSelection(context: Context, id: String): String {
    requireUuid(id)
    val captures = CaptureRepository(context)
    val manifest = captures.store.read(id)
    val source = captures.sourceUri(id)
    val motion = LocalMotionRepository(context)
    val anchor = checkNotNull(motion.completedTarget(id)) { "Expected an existing selected-person result" }
    val range = motion.completedRange(id)
    val published = checkNotNull(motion.openSaved(manifest))
    check(cancellableSha256(context, source) == manifest.video.sha256) { "Source checksum changed" }
    val scratch = Files.createTempDirectory(context.cacheDir.toPath(), "audit-work-").toFile()
    val output = File(context.cacheDir, "selection-audit.jsonl")
    val staging = File(scratch, "audit.jsonl")
    var total = 0
    var observed = 0
    var baseline = 0
    var differs = 0
    try {
        staging.bufferedWriter().use { writer ->
            fun row(value: JsonObject) { writer.appendLine(value.toString()) }
            row(buildJsonObject {
                put("type", "header")
                put("captureId", id)
                put("sourceSha256", manifest.video.sha256)
                put("anchor", MotionJson.encodeToJsonElement(anchor))
                put("range", MotionJson.encodeToJsonElement(range))
                put("durationUs", published.durationUs)
            })
            val diagnostics = object : MatchTrace {
                override fun focusedRecovery(sourceUs: Long, primaryCount: Int) {
                    row(buildJsonObject { put("type", "focusedRecovery"); put("sourceUs", sourceUs); put("primaryCount", primaryCount) })
                }
                override fun bracketedRecovery(sourceUs: Long) {
                    row(buildJsonObject { put("type", "bracketedRecovery"); put("sourceUs", sourceUs) })
                }
                override fun frame(backwards: Boolean, sourceUs: Long, rawCount: Int, candidates: List<PersonTarget>,
                    selected: Int?, before: TrackerCheckpoint) {
                    row(buildJsonObject {
                        put("type", "frame")
                        put("sourceUs", sourceUs)
                        put("backwards", backwards)
                        put("rawCount", rawCount)
                        put("eligibleCount", candidates.size)
                        put("candidates", MotionJson.encodeToJsonElement(candidates))
                        put("selected", selected?.let(::JsonPrimitive) ?: JsonNull)
                        put("before", MotionJson.encodeToJsonElement(before.copy(lastImagePose = null)))
                    })
                }
            }
            VideoPoseExtractor(context, diagnostics).extract(source, manifest, range, null, anchor, null,
                reversePrefix = ReversePrefix(scratch, diagnostics),
                onChunk = { chunk, _ ->
                    for (frame in chunk.frames) {
                        val prior = published.frameAt(frame.timestampUs)
                        val matched = frame.landmarks != null
                        val baselineMatched = prior?.landmarks != null && prior.timestampUs == frame.timestampUs
                        total++
                        if (matched) observed++
                        if (baselineMatched) baseline++
                        if (matched != baselineMatched) differs++
                        row(buildJsonObject {
                            put("type", "emitted")
                            put("sourceUs", Math.addExact(range.startUs, frame.timestampUs))
                            put("observed", matched)
                            put("publishedObserved", baselineMatched)
                        })
                    }
                },
                onStage = { stage -> row(buildJsonObject { put("type", "stage"); put("name", stage) }) },
                onProgress = {})
        }
        Files.move(staging.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return "PASS trace=cache/${output.name} observed=$observed publishedObserved=$baseline total=$total differences=$differs"
    } finally { scratch.deleteRecursively() }
}
