package com.upphysical.app.pose

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.tennis.TennisEquipmentDetector
import com.upphysical.app.tennis.TennisSearch
import com.upphysical.app.tennis.estimatedHead
import com.upphysical.motion.MotionJson
import java.io.File
import java.util.zip.ZipFile
import kotlinx.serialization.encodeToString
import org.json.JSONArray
import org.json.JSONObject

/** Audit model output before selection on bounded, exact-time, independently decoded fixtures. */
internal fun diagnoseRacketDetector(context: Context): String {
    val samples = File(context.cacheDir, "racket-diagnosis-input.zip")
    val receipt = File(context.cacheDir, "racket-diagnosis.jsonl")
    val repository = CaptureRepository(context)
    val motion = LocalMotionRepository(context)
    val config = File(context.cacheDir, "racket-diagnosis-input.json")
    require(config.length() in 1..4096) { "Provide local racket-diagnosis-input.json for the selected captures" }
    val mappings = JSONObject(config.readText())
    val ids = mappings.keys().asSequence().associateWith(mappings::getString)
    require(ids.isNotEmpty() && ids.keys.all { it in setOf("practice", "serve", "masked", "squat") })
    val sources = ids.values.toSet().associateWith { id ->
        checkNotNull(motion.openSaved(repository.store.read(id)))
    }
    val started = SystemClock.elapsedRealtime()
    var count = 0
    ZipFile(samples).use { zip ->
        val names = zip.entries().asSequence().filterNot { it.isDirectory }.toList()
        check(names.size in 1..180)
        TennisEquipmentDetector(context, scoreThreshold = .12f).use { detector ->
            receipt.bufferedWriter().use { out ->
                for (entry in names) {
                    val match = checkNotNull(Regex("(practice|serve|masked|squat)/(\\d{1,10})\\.jpg").matchEntire(entry.name))
                    val (kind, time) = match.destructured
                    val requested = time.toLong()
                    val source = sources.getValue(ids.getValue(kind))
                    val us = source.nextRecordedUs((requested - 1_200).coerceAtLeast(-1L), requested + 1_200)
                    val points = us?.let { source.frameAt(it)?.imageLandmarks }
                    check(entry.size in 1..1_200_000)
                    val frame = zip.getInputStream(entry).use { checkNotNull(BitmapFactory.decodeStream(it)) }
                    try {
                        val details = JSONArray()
                        for (padding in listOf(4.5, 3.3, 2.4)) {
                            val search = TennisSearch.from(frame.width, frame.height, points, torsoPadding = padding) ?: continue
                            val crop = Bitmap.createBitmap(frame, search.x, search.y, search.side, search.side)
                            val size = minOf(crop.width, 384)
                            val resized = if (crop.width != size) Bitmap.createScaledBitmap(crop, size, size, true) else crop
                            if (resized !== crop && crop !== frame) crop.recycle()
                            val owned = if (resized === frame) frame.copy(Bitmap.Config.ARGB_8888, false) else resized
                            val start = SystemClock.elapsedRealtime()
                            val candidate = detector.readRegionCandidates(owned, search, frame.width, frame.height)
                            val elapsed = SystemClock.elapsedRealtime() - start
                            val normal = search.select(candidate.rackets.filter { it.score >= .28f }, candidate.balls.filter { it.score >= .28f })
                            val relaxed = search.select(candidate.rackets, candidate.balls)
                            details.put(JSONObject().put("padding", padding)
                                .put("crop", JSONArray(listOf(search.x, search.y, search.side)))
                                .put("rackets", JSONArray(MotionJson.encodeToString(candidate.rackets)))
                                .put("normal", JSONObject(MotionJson.encodeToString(normal)))
                                .put("relaxed", JSONObject(MotionJson.encodeToString(relaxed)))
                                .put("normalHead", normal.estimatedHead(points, frame.width, frame.height)?.let { JSONObject().put("wristIndex", it.wristIndex).put("x", it.x).put("y", it.y) } ?: JSONObject.NULL)
                                .put("modelMs", elapsed))
                        }
                        out.appendLine(JSONObject().put("kind", kind).put("requestedUs", requested).put("nativeUs", us ?: JSONObject.NULL)
                            .put("width", frame.width).put("height", frame.height).put("pose", points != null).put("crops", details).toString())
                        count++
                    } finally { frame.recycle() }
                }
            }
        }
    }
    return "PASS frames=$count elapsedMs=${SystemClock.elapsedRealtime() - started} file=${receipt.name}"
}
