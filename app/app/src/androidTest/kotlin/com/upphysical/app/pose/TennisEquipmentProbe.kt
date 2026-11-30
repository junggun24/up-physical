package com.upphysical.app.pose

import android.content.Context
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.motionviewer.renderTennisFixture
import com.upphysical.app.tennis.EquipmentBox
import com.upphysical.app.tennis.TennisSceneFrame
import com.upphysical.app.tennis.estimateTennisImpact
import com.upphysical.app.tennis.inspectTennisScene
import java.io.File
import kotlin.math.roundToInt

/** Run the same local inspection as the viewer, exporting coordinates and, for the public golden, avatar renders. */
internal suspend fun probeTennisEquipment(context: Context, captureId: String, positionMs: Long, serveGolden: Boolean): String {
    val repository = CaptureRepository(context)
    val manifest = repository.store.read(captureId)
    val motion = LocalMotionRepository(context)
    val preview = requireNotNull(motion.openSaved(manifest))
    val offsetUs = motion.completedRange(captureId).startUs
    val frames = inspectTennisScene(context, repository.sourceUri(captureId), preview, offsetUs, positionMs * 1000)
    try {
        check(frames.isNotEmpty())
        check(frames.zipWithNext().all { (a, b) -> a.positionUs < b.positionUs })
        val estimate = estimateTennisImpact(frames)
        val report = File(context.cacheDir, "qa-tennis-equipment.tsv")
        report.bufferedWriter().use { writer ->
            writer.appendLine("range_pts_us\twidth\theight\twrist\tracket_box_score\tball_box_score\tflight_xy")
            for (frame in frames) {
                val result = frame.equipment
                check(result.wristIndex == null || (result.racket != null && result.wristIndex in listOf(15, 16)))
                val fields = listOf(frame.positionUs, frame.image.width, frame.image.height, result.wristIndex ?: "",
                    result.racket.csv(), result.ball.csv(), estimate?.flight?.get(frame.positionUs)?.let { "${it.x},${it.y}" } ?: "")
                writer.appendLine(fields.joinToString("\t"))
            }
        }
        val rackets = frames.count { it.equipment.racket != null }
        val balls = frames.count { it.equipment.ball != null }
        val impact = estimate?.let { "${it.fromUs}..${it.throughUs} @ ${it.x},${it.y}" }
        val golden = if (serveGolden) {
            require(manifest.video.sha256 == "19f7a84b09d95b75ac877a4e16781ccc8ddc6f26abdf09f53900016c1b4b28e9")
            require(offsetUs == 0L && positionMs == 3500L)
            // The ball descends on the left of the racket head and leaves toward screen right
            // between source frames 210 and 211. A returned candidate must agree with the clip.
            estimate?.let {
                check(it.fromUs <= 3_516_667L && it.throughUs >= 3_500_000L &&
                    it.x * 984 in 273f..303f && it.y * 660 in 232f..262f) {
                    "Automatic candidate disagrees with the hand-labeled ball turn: $impact"
                }
            }
            val hits = checkServeRackets(frames)
            val render = renderTennisFixture(context, preview, frames)
            "$hits $render"
        } else null
        return "headHits=$golden flightPoints=${estimate?.flight?.size ?: 0} impact=$impact frames=${frames.size} rackets=$rackets balls=$balls times=${frames.first().positionUs}..${frames.last().positionUs}"
    } finally {
        frames.forEach { it.image.recycle() }
    }
}

private fun EquipmentBox?.csv(): String {
    if (this == null) return ""
    check(left in 0f..1f && right in 0f..1f && left < right && top in 0f..1f && bottom in 0f..1f && top < bottom)
    check(score in 0f..1f)
    return listOf(left, top, right, bottom, score).joinToString(",")
}

// Hand-labeled centers of the visible racket head in the 984×660 public serve crop, frames
// 204 through 216 at 60 fps. A small margin allows for blur and manual center uncertainty.
private fun checkServeRackets(frames: List<TennisSceneFrame>): Int {
    val centers = listOf(227 to 480, 227 to 474, 225 to 462, 218 to 441, 208 to 404,
        205 to 348, 240 to 275, 314 to 259, 378 to 266, 408 to 319, 422 to 375, 411 to 412, 397 to 450)
    val hits = frames.count { frame ->
        val box = frame.equipment.racket ?: return@count false
        val n = (frame.positionUs * 60 / 1e6).roundToInt() - 204
        val (x, y) = centers.getOrNull(n) ?: return@count false
        frame.equipment.wristIndex == 16 && (box.right - box.left) * (box.bottom - box.top) < .1f &&
            x.toFloat() in (box.left * 984 - 8)..(box.right * 984 + 8) &&
            y.toFloat() in (box.top * 660 - 8)..(box.bottom * 660 + 8)
    }
    check(hits >= 7) { "Only $hits of 13 source frames locate the racket head beside the correct player's right hand" }
    return hits
}
