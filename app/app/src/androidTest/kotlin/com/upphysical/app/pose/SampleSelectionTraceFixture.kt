package com.upphysical.app.pose

import android.content.Context
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.capture.requireUuid
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionJson
import com.upphysical.motion.MotionPreview
import com.upphysical.motion.validate
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

/** Rerun only the requested forward interval. Preserve the existing generation. */
internal suspend fun traceSampleSelection(context: Context, id: String, endUs: Long): String {
    requireUuid(id)
    val captures = CaptureRepository(context)
    val manifest = captures.store.read(id)
    val source = captures.sourceUri(id)
    val motion = LocalMotionRepository(context)
    val published = checkNotNull(motion.openSaved(manifest))
    val savedRange = motion.completedRange(id)
    val anchor = checkNotNull(motion.completedTarget(id))
    val range = MotionRange(anchor.anchorUs, endUs)
    require(endUs > anchor.anchorUs && endUs - anchor.anchorUs <= 20_000_000L)
    require(endUs <= (savedRange.endUs ?: manifest.video.durationMs * 1_000L))
    check(cancellableSha256(context, source) == manifest.video.sha256) { "Source checksum changed" }
    var total = 0
    var observed = 0
    var savedObserved = 0
    var differences = 0
    var lastObservedUs: Long? = null
    var template: MotionPreview? = null
    val frames = ArrayList<MotionFrame>()
    val output = File(context.cacheDir, "sample-selection-trace.jsonl")
    val motionOutput = File(context.cacheDir, "sample-selection-motion.json")
    val staging = File.createTempFile("sample-selection-", ".jsonl", context.cacheDir)
    val stagingMotion = File.createTempFile("sample-motion-", ".json", context.cacheDir)
    try {
        val durationUs = staging.bufferedWriter().use { writer ->
            writer.appendLine(buildJsonObject {
                put("type", "header")
                put("captureId", id)
                put("sourceSha256", manifest.video.sha256)
                put("anchor", MotionJson.encodeToJsonElement(anchor))
                put("beginUs", range.startUs)
                put("endUs", endUs)
            }.toString())
            val trace = object : MatchTrace {
                override fun focusedRecovery(sourceUs: Long, primaryCount: Int) {
                    writer.appendLine(buildJsonObject {
                        put("type", "focusedRecovery")
                        put("sourceUs", sourceUs)
                        put("primaryCount", primaryCount)
                    }.toString())
                }

                override fun bracketedRecovery(sourceUs: Long) {
                    writer.appendLine(buildJsonObject {
                        put("type", "bracketedRecovery")
                        put("sourceUs", sourceUs)
                    }.toString())
                }

                override fun frame(backwards: Boolean, sourceUs: Long, rawCount: Int, candidates: List<PersonTarget>,
                    selected: Int?, before: TrackerCheckpoint) {
                    writer.appendLine(buildJsonObject {
                        put("type", "candidates")
                        put("sourceUs", sourceUs)
                        put("rawCount", rawCount)
                        put("candidates", MotionJson.encodeToJsonElement(candidates))
                        put("selected", selected?.let(::JsonPrimitive) ?: JsonNull)
                        put("before", MotionJson.encodeToJsonElement(before.copy(lastImagePose = null)))
                    }.toString())
                }
            }
            VideoPoseExtractor(context, trace).extract(source, manifest, range, resumeAfterUs = null,
                target = anchor, resumeState = null, reversePrefix = null,
                onChunk = { chunk, _ ->
                    if (template == null) template = chunk
                    frames.addAll(chunk.frames)
                    for (frame in chunk.frames) {
                        val sourceUs = frame.timestampUs + range.startUs
                        val savedUs = sourceUs - savedRange.startUs
                        val saved = published.frameAt(savedUs)?.takeIf { it.timestampUs == savedUs }
                        val hasPose = frame.landmarks != null
                        val originallyObserved = saved?.landmarks != null
                        total++
                        if (hasPose) {
                            observed++
                            lastObservedUs = sourceUs
                        }
                        if (originallyObserved) savedObserved++
                        if (hasPose != originallyObserved) differences++
                        writer.appendLine(buildJsonObject {
                            put("type", "emitted")
                            put("sourceUs", sourceUs)
                            put("observed", hasPose)
                            put("publishedObserved", originallyObserved)
                        }.toString())
                    }
                }, onStage = {}, onProgress = {})
        }
        val result = checkNotNull(template).copy(durationUs = durationUs, frames = frames)
        result.validate()
        stagingMotion.writeText(MotionJson.encodeToString(result))
        Files.move(stagingMotion.toPath(), motionOutput.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        Files.move(staging.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return "PASS total=$total observed=$observed savedObserved=$savedObserved differences=$differences lastObservedUs=$lastObservedUs offsetUs=${range.startUs} trace=cache/${output.name} motion=cache/${motionOutput.name}"
    } finally {
        staging.delete()
        stagingMotion.delete()
    }
}
