package com.upphysical.app.pose

import android.content.Context
import android.os.SystemClock
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.tennis.automaticTennisReview
import com.upphysical.app.tennis.cachedTennisReview
import com.upphysical.app.tennis.readTennisScene

internal suspend fun probeAutomaticTennis(context: Context, id: String, serveGolden: Boolean): String {
    val captures = CaptureRepository(context)
    val manifest = captures.store.read(id)
    val motions = LocalMotionRepository(context)
    val preview = requireNotNull(motions.openSaved(manifest))
    val offset = motions.completedRange(id).startUs
    val uri = captures.sourceUri(id)
    val priorCached = cachedTennisReview(preview) != null
    val start = SystemClock.elapsedRealtime()
    val result = requireNotNull(automaticTennisReview(context, uri, preview, offset))
    val firstMs = SystemClock.elapsedRealtime() - start
    val reopened = requireNotNull(motions.openSaved(manifest))
    val second = SystemClock.elapsedRealtime()
    check(cachedTennisReview(reopened) == result)
    check(automaticTennisReview(context, uri, reopened, offset) == result)
    val cacheMs = SystemClock.elapsedRealtime() - second
    val scene = result.scene
    val impact = scene?.impact
    val stillStart = SystemClock.elapsedRealtime()
    if (scene != null) {
        val frames = readTennisScene(context, uri, reopened, offset, scene, setOf(scene.centerUs))
        try {
            check(frames.single().positionUs == scene.centerUs && frames.single().image.width > 0)
        } finally {
            frames.forEach { it.image.recycle() }
        }
    }
    if (serveGolden) {
        check(manifest.video.sha256 == "19f7a84b09d95b75ac877a4e16781ccc8ddc6f26abdf09f53900016c1b4b28e9")
        check(offset == 0L && impact != null && impact.fromUs <= 3_516_667L && impact.throughUs >= 3_500_000L &&
            impact.x * 984 in 273f..303f && impact.y * 660 in 232f..262f) {
            "Expected the labeled contact in the serve. Automatic scene=${scene?.centerUs}, impact=$impact"
        }
    }
    return "priorCached=$priorCached firstMs=$firstMs cacheMs=$cacheMs stillMs=${SystemClock.elapsedRealtime()-stillStart} " +
        "probes=${result.probes} centerUs=${scene?.centerUs} frames=${scene?.frames?.size} " +
        "impact=${impact?.fromUs}..${impact?.throughUs} flight=${impact?.flight?.size}"
}
