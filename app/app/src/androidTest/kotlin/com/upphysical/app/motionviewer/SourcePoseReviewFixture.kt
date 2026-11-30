package com.upphysical.app.motionviewer

import android.content.Context
import android.net.Uri
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionLandmark
import java.io.File

internal suspend fun verifySourcePoseReview(context: Context): String {
    val uri = Uri.fromFile(File(context.filesDir, "floor-3d-review-v1/04-floor-long.mp4"))
    val sha = "5b2adcc8a91589e22ac0dff9087b89bdec075d607b5b9946615633ee96754f7e"
    check(verifiedOriginal(context, uri, sha))
    // The video is real. Controlled landmarks let the check isolate the visibility rule.
    val points = List(33) { id -> MotionLandmark(0.5, 0.5, 0.0, if (id == 15) 0.2 else 0.95) }
    val pose = MotionFrame(80_000, points, points)
    val scene = checkNotNull(readSourcePoseReview(context, uri, pose, 2_000_000))
    try {
        val fullClip = checkNotNull(readSourcePoseReview(context, uri, pose.copy(timestampUs = 2_080_000), 0))
        try {
            check(scene.positionUs == 80_000L && fullClip.positionUs == 2_080_000L)
            check(scene.image.width == 720 && scene.image.height == 720 && scene.image.sameAs(fullClip.image))
            check(scene.evidence.uncertainExtremities == listOf("왼쪽 손목"))
            check(13 to 15 !in scene.evidence.links)
            check(readSourcePoseReview(context, uri, pose.copy(timestampUs = 80_001), 2_000_000) == null)
        } finally { fullClip.image.recycle() }
    } finally { scene.image.recycle() }
    val viewer = verifySourcePoseReviewViewer(context, uri, sha, points)
    return "PASS sample_pts=2080000 relative_pts=80000 matching_pixels=true missing_pts_refused=true $viewer"
}
