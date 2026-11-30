package com.upphysical.app.pose

import com.upphysical.motion.AvatarGeometry
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.visibleInSource
import com.upphysical.motion.MotionLandmark
import kotlin.math.hypot
import kotlin.math.sqrt

private val torsoIds = intArrayOf(11, 12, 23, 24)
private val armIds = intArrayOf(13, 14, 15, 16)

internal fun needsArmRefinement(frame: MotionFrame): Boolean =
    torsoIds.all(frame::visibleInSource) && armIds.any { !frame.visibleInSource(it) }

private fun separation(a: MotionLandmark, b: MotionLandmark): Double {
    val dx = a.x - b.x
    val dy = a.y - b.y
    val dz = a.z - b.z
    return sqrt(dx * dx + dy * dy + dz * dz)
}

/** Fuse measured arm directions only. Both inferences use camera axes, but their hip origins may differ. */
internal fun refineArms(primary: MotionFrame, detail: MotionFrame, imageAspect: Double = 1.0): MotionFrame {
    if (primary.timestampUs != detail.timestampUs || !needsArmRefinement(primary) || !torsoIds.all(detail::visibleInSource)) return primary
    val a = primary.imageLandmarks!!
    val b = detail.imageLandmarks!!
    val aw = primary.landmarks!!
    val bw = detail.landmarks!!
    fun screen(i: MotionLandmark, j: MotionLandmark) = hypot((i.x-j.x)*imageAspect, i.y-j.y)
    val height = (screen(a[11],a[23]) + screen(a[12],a[24])) * .5
    val worldHeight = (separation(aw[11],aw[23]) + separation(aw[12],aw[24])) * .5
    if (height < .008 || worldHeight < .10) return primary
    // Compare labelled left/right anchors in both views, including depth for a side-on athlete.
    if (torsoIds.any { screen(a[it], b[it]) > height * .34 || separation(aw[it], bw[it]) > worldHeight * .34 }) return primary
    val own = torsoIds.sumOf { screen(a[it], b[it]) / height + separation(aw[it], bw[it]) / worldHeight }
    val swapped = torsoIds.sumOf { val partner = if (it % 2 == 1) it+1 else it-1
        screen(a[it], b[partner]) / height + separation(aw[it], bw[partner]) / worldHeight }
    if (own + .3 >= swapped) return primary

    val world = aw.toMutableList()
    val image = a.toMutableList()
    var changed = false
    for (joint in armIds) {
        val parent = joint - 2
        if (primary.visibleInSource(joint) || !detail.visibleInSource(joint) || !detail.visibleInSource(parent)) continue
        if (image[parent].visibility < AvatarGeometry.MIN_VISIBILITY || screen(image[parent], b[parent]) > height * .32 ||
            separation(world[parent], bw[parent]) > worldHeight * .36) continue
        val length = separation(bw[joint], bw[parent]) / worldHeight
        if (length !in .24..1.05 || screen(b[joint],b[parent]) > height * 1.25) continue
        if (joint <= 14 && primary.visibleInSource(joint + 2)) {
            // A reliable distal joint remains fixed; the new elbow must also fit that forearm.
            val dist = separation(bw[joint], aw[joint+2]) / worldHeight
            if (dist !in .24..1.10 || screen(a[joint+2], b[joint]) > height * 1.25) continue
        }
        val p = world[parent]
        val q = bw[parent]
        val measured = bw[joint]
        val aligned = measured.copy(x=p.x+(measured.x-q.x), y=p.y+(measured.y-q.y), z=p.z+(measured.z-q.z))
        if (joint == 15 || joint == 16) {
            val otherWrist = if (joint == 15) 16 else 15
            val comparableOther = if (primary.visibleInSource(otherWrist)) a[otherWrist]
                else b[otherWrist].takeIf { detail.visibleInSource(otherWrist) }
            if (comparableOther != null && screen(b[joint], comparableOther) < height * .18) {
                // Near a two-handed grip, require both views to resolve the same two wrists and
                // their finger landmarks. A coincident point or hand-label swap is ambiguous.
                val gap = screen(b[joint], comparableOther)
                if (!primary.visibleInSource(otherWrist) || !detail.visibleInSource(otherWrist) ||
                    gap < height * .065 || screen(a[joint], b[joint]) > gap * .4 ||
                    screen(a[otherWrist], b[otherWrist]) > gap * .4) continue
                val tips = listOf(joint + 2, joint + 4, joint + 6)
                val supported = tips.count { tip ->
                    val other = tip + otherWrist - joint
                    primary.visibleInSource(tip) && detail.visibleInSource(tip) && detail.visibleInSource(other) &&
                        screen(a[tip], b[tip]) < gap * .5 && screen(b[tip], b[other]) >= gap * .5
                }
                if (supported < 2) continue
            }
            // A stable observation of a finger constrains the location of the wrist on that hand.
            val fingers = (joint + 2)..(joint + 6) step 2
            if (fingers.any { primary.visibleInSource(it) && (screen(b[joint], a[it]) > height * .62 ||
                    separation(aligned, aw[it]) > worldHeight * .55) }) continue
        }
        world[joint] = aligned
        image[joint] = b[joint]
        changed = true
    }
    return if (changed) primary.copy(landmarks=world, imageLandmarks=image) else primary
}

/** The hand can be visible beyond an occluded elbow. Anchor its measured 3D offset to the
 * same shoulder and leave the unobserved elbow untouched. A confident opposite hand is
 * required as an identity reference when the forearm cannot establish laterality. */
internal fun recoverIndependentHands(base: MotionFrame, detail: MotionFrame, aspect: Double): MotionFrame {
    if (base.timestampUs != detail.timestampUs || !torsoIds.all { base.visibleInSource(it) && detail.visibleInSource(it) }) return base
    val src = base.imageLandmarks!!
    val crop = detail.imageLandmarks!!
    val world = base.landmarks!!
    val aux = detail.landmarks!!
    fun imageDist(a: MotionLandmark, b: MotionLandmark) = hypot((a.x-b.x)*aspect, a.y-b.y)
    val h = (imageDist(src[11],src[23]) + imageDist(src[12],src[24])) * .5
    val height3d = (separation(world[11],world[23]) + separation(world[12],world[24])) * .5
    if (h < .008 || height3d < .10 || torsoIds.any { imageDist(src[it],crop[it]) > h * .30 }) return base
    // A flipped shoulder axis in depth invalidates the 3D orientation even if projections overlap.
    val mainWidth = separation(world[11],world[12])
    val auxWidth = separation(aux[11],aux[12])
    val dot = (world[12].x-world[11].x)*(aux[12].x-aux[11].x) +
        (world[12].y-world[11].y)*(aux[12].y-aux[11].y) + (world[12].z-world[11].z)*(aux[12].z-aux[11].z)
    if (mainWidth < .05 || auxWidth < .05 || dot < mainWidth * auxWidth * .60) return base
    for (wrist in 15..16) {
        val other = 31 - wrist
        if (base.visibleInSource(wrist) || !detail.visibleInSource(wrist) ||
            !base.visibleInSource(other) || !detail.visibleInSource(other)) continue
        val gap = imageDist(crop[wrist],src[other])
        if (gap < h * .08 || imageDist(crop[other],src[other]) > minOf(h * .18, gap * .65) ||
            imageDist(crop[wrist],src[wrist]) > h * .48) continue
        val fingers = (wrist+2)..(wrist+6) step 2
        val supported = fingers.count { tip ->
            detail.visibleInSource(tip) && imageDist(crop[tip],crop[wrist]) in h*.015..h*.50 &&
                separation(aux[tip],aux[wrist]) in height3d*.025..height3d*.55
        }
        if (supported < 2) continue
        val shoulder = wrist - 4
        val parent = world[shoulder]
        val anchor = aux[shoulder]
        val hand = aux[wrist]
        if (separation(hand,anchor) !in height3d*.25..height3d*1.9 || imageDist(crop[wrist],src[shoulder]) > h*1.9) continue
        val aligned = hand.copy(x=parent.x+(hand.x-anchor.x), y=parent.y+(hand.y-anchor.y), z=parent.z+(hand.z-anchor.z))
        val elbow = wrist - 2
        if (base.visibleInSource(elbow) && (separation(aligned,world[elbow]) !in height3d*.24..height3d*1.10 ||
                imageDist(crop[wrist],src[elbow]) > h*1.25)) continue
        return base.copy(landmarks=world.toMutableList().also { it[wrist]=aligned },
            imageLandmarks=src.toMutableList().also { it[wrist]=crop[wrist] })
    }
    return base
}
