package com.upphysical.app.motionviewer

import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.Vec3
import java.util.Locale
import kotlin.math.hypot

/** Independent FK/2D checks for the saved public 9.35 s serve. The measured source
 * ankle displacement A→B is used only here, never read by the playback planner. */
internal fun measureServeLanding(source: MotionFrameSource, glb: ByteArray): String {
    val planner = AthleteLandingPlanner.fromGlb(glb,source)
    val retarget = LandingRig.read(glb).retarget
    val center = checkNotNull(planner.correctionAt(3_900_000)) { "No landing at the saved serve contact" }
    val firstContact = 3_766_666L
    check(planner.correctionAt(3_750_000L) == null) { "Landing correction started in flight" }
    val start = checkNotNull(planner.correctionAt(firstContact)) { "Landing correction missed source contact" }
    val pose = planner.stable.sampleAt(firstContact).result
    val corrected = start.apply(pose)
    check(pose.transforms.any { (name, matrix) -> !matrix.contentEquals(corrected.transforms.getValue(name)) })
    val xyz = Array(2) { mutableListOf<Vec3>() }
    val image = Array(2) { mutableListOf<Vec3>() }
    val referenceImage = Array(2) { mutableListOf<Vec3>() }
    val changed = mutableListOf<Long>()
    fun at(r: AthleteRetarget.Result, vararg names: String): Vec3 {
        var global = RigTransform(Basis.identity,Vec3.ZERO)
        for (name in names) global = global.compose(RigTransform.read(r.transforms.getValue(name)))
        return global.position
    }
    for (i in 0..280) {
        val us = i * 1_000_000L/30
        val fix = planner.correctionAt(us)
        if (fix!=null) changed += us
        if (i !in 113..121) continue
        // Landing rotations are solved against the same stabilized pose used by playback.
        val view = source.viewerPoseAt(us)
        val baseline = planner.stable.sampleAt(us, view).result
        val versions = listOf(baseline,fix?.apply(baseline) ?: baseline)
        for ((n,rig) in versions.withIndex()) xyz[n] += LandingChain.from(rig.transforms,"Left")!!.foot.point(center.localSole)
        if (i==115 || i==118) {
            val source2d = source.frameAt(us)!!.imageLandmarks!!
            val p = listOf(11,12,23,24).map { Vec3(source2d[it].x*984,source2d[it].y*660,0.0) }
            fun xy(q: Vec3) = Vec3(q.x,-q.y,0.0)
            val pc = p.fold(Vec3.ZERO,Vec3::plus)*.25
            fun project(rig: AthleteRetarget.Result, into: Array<MutableList<Vec3>>) {
                val m = listOf(at(rig,"Hips","Chest","LeftClavicle","LeftUpperArm"),
                    at(rig,"Hips","Chest","RightClavicle","RightUpperArm"),
                    at(rig,"Hips","LeftThigh"),at(rig,"Hips","RightThigh")).map(::xy)
                val mc = m.fold(Vec3.ZERO,Vec3::plus)*.25
                val scale = m.indices.sumOf { (m[it]-mc).dot(p[it]-pc) } / m.sumOf { (it-mc).dot(it-mc) }
                for ((n,result) in listOf(rig,fix?.apply(rig) ?: rig).withIndex()) {
                    val ankle = LandingChain.from(result.transforms,"Left")!!.foot.position
                    into[n] += pc + (xy(ankle)-mc)*scale
                }
            }
            project(baseline,image)
            // Keep the archived 2D registration check on its original reference rig.
            project(retarget.evaluate(view.avatar),referenceImage)
        }
    }
    val steps = xyz.map { points -> points.zipWithNext { a,b -> hypot(a.x-b.x,a.z-b.z)*100 } }
    val pixels = image.map { ((it.last()-it.first())-Vec3(-2.0,0.0,0.0)).length() }
    val referencePixels = referenceImage.map { ((it.last()-it.first())-Vec3(-2.0,0.0,0.0)).length() }
    val text = String.format(Locale.ROOT,"landing corrected=%d firstUs=%d lastUs=%d soleXZcm=%.3f/%.3f maxStepCm=%.3f/%.3f anklePx=%.3f/%.3f referenceAnklePx=%.3f/%.3f",
        changed.size,changed.firstOrNull() ?: -1,changed.lastOrNull() ?: -1,steps[0].sum(),steps[1].sum(),steps[0].max(),steps[1].max(),
        pixels[0],pixels[1],referencePixels[0],referencePixels[1])
    check(changed == (113..120).map { it*1_000_000L/30 }) { text }
    check(steps[1].sum() in 20.0..22.6 && steps[1].max() in 8.1..9.1) { text }
    check(pixels[1] <= 17.5 && pixels[1] < pixels[0] && referencePixels[1] in 15.8..16.9) { text }
    return text
}
