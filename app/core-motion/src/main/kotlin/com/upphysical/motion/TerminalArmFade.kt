package com.upphysical.motion

import kotlin.math.*

/** Keep an isolated confidence jump out of the limb fit when only the other arm remains observed. */
internal fun suppressUncorroboratedWrists(sample: DisplayPoseSample, at: (Int) -> MotionFrame?): DisplayPoseSample {
    val current = at(0) ?: return sample
    val rawImage = current.imageLandmarks ?: return sample
    val before = at(-1) ?: return sample
    val after = at(1) ?: return sample
    val previousImage = before.imageLandmarks ?: return sample
    val nextImage = after.imageLandmarks ?: return sample
    if (current.timestampUs-before.timestampUs !in 1..45_000L || after.timestampUs-current.timestampUs !in 1..45_000L) return sample
    val folded = foreshortenedArmWindow(before,current,after,previousImage,rawImage,nextImage)
    val suppressed = (15..16).flatMap { wrist ->
        val elbow = wrist-2
        val oppositeElbow = if (elbow==13) 14 else 13
        fun hasChain(frame: MotionFrame) = frame.visibleInSource(elbow) && frame.visibleInSource(wrist)
        val wristVisibility = rawImage[wrist].visibility
        val adjacentVisibility = max(previousImage[wrist].visibility,nextImage[wrist].visibility)
        val confidenceFlash = if (folded) wristVisibility in .55.. .82 &&
            wristVisibility-adjacentVisibility >= .25 && rawImage[elbow].visibility<.60
        else wristVisibility in .40.. .75 && wristVisibility-adjacentVisibility >= .14 && rawImage[elbow].visibility<.58
        if (confidenceFlash &&
            current.visibleInSource(oppositeElbow) && current.visibleInSource(oppositeElbow+2) &&
            !hasChain(before) && !hasChain(after)) {
            (elbow..wrist+6 step 2).toList()
        } else emptyList()
    }
    if (suppressed.isEmpty() || !folded && (!compatibleTorso(before,current) || !compatibleTorso(current,after))) return sample
    fun mask(points: List<MotionLandmark>?) = points?.mapIndexed { i,point ->
        if (i in suppressed) point.copy(visibility = 0.0) else point
    }
    return sample.copy(frame = sample.frame.copy(landmarks=mask(sample.frame.landmarks),
        imageLandmarks=mask(sample.frame.imageLandmarks)),recoveredJoints = sample.recoveredJoints-suppressed.toSet())
}

private fun foreshortenedArmWindow(before: MotionFrame,current: MotionFrame,after: MotionFrame,
    previous: List<MotionLandmark>,image: List<MotionLandmark>,next: List<MotionLandmark>): Boolean {
    if (current.timestampUs-before.timestampUs > 24_000 || after.timestampUs-current.timestampUs > 24_000 ||
        listOf(before,current,after).any { !it.visibleInSource(0) }) return false
    fun torsoLength(p: List<MotionLandmark>) = hypot(
        (p[11].x+p[12].x-p[23].x-p[24].x)*.5,
        (p[11].y+p[12].y-p[23].y-p[24].y)*.5,
    )
    return torsoLength(image) in .009.. .035 && torsoLength(next) in .009.. .035 &&
        torsoLength(previous) in .035.. .085 &&
        listOf(previous,next).all { frame -> hypot(frame[0].x-image[0].x,frame[0].y-image[0].y) < .022 }
}

/** A short, labeled transition from a recent measured arm into the current display convention.
 * This is neither extrapolation nor a measurement. Its influence reaches zero continuously at
 * 150 ms, including at clip ends. Query order and playback direction cannot affect the result. */
internal fun fadeTerminalArms(sample: DisplayPoseSample, at: (Int) -> MotionFrame?): DisplayPoseSample {
    val frame=sample.frame
    val points=frame.landmarks ?: return sample
    val image=frame.imageLandmarks ?: return sample
    val weak=(13..16).filter { points[it].visibility < .6 && it !in sample.recoveredJoints }
    if (weak.isEmpty()) return sample
    fun basis(p: List<MotionLandmark>): List<Vec3>? {
        if (listOf(11,12,23,24).any { p[it].visibility<.6 }) return null
        val x=(p[11].graphicsPosition()-p[12].graphicsPosition()).normalized() ?: return null
        val y=(p[11].graphicsPosition()+p[12].graphicsPosition()-p[23].graphicsPosition()-p[24].graphicsPosition()).normalized() ?: return null
        val z=x.cross(y).normalized() ?: return null
        return listOf(x,z.cross(x),z)
    }
    if (listOf(11,12,23,24).any { minOf(points[it].visibility,image[it].visibility)<.6 ||
            image[it].x !in 0.0..1.0 || image[it].y !in 0.0..1.0 }) return sample
    val current=basis(points) ?: return sample
    val base=AvatarGeometry.build(frame,recoveredJoints=sample.recoveredJoints)
    val guides=base.estimatedArms+base.neutralArms
    fun targetBone(joint: Int): Vec3? = guides.firstOrNull { it.toId==joint && it.fromId==joint-2 }?.transform?.let {
        val m=it.matrix
        Vec3(m[4].toDouble(),m[5].toDouble(),m[6].toDouble())
    }
    val targets=weak.associateWith(::targetBone)
    val found=mutableMapOf<Int,MotionFrame>()
    var lastUs=frame.timestampUs
    for (step in 0..10) {
        val prior=at(-step) ?: break
        if (frame.timestampUs-prior.timestampUs !in 0..150_000 || lastUs-prior.timestampUs>100_000 || !compatibleTorso(frame,prior)) break
        lastUs=prior.timestampUs
        val p=prior.landmarks!!;val s=prior.imageLandmarks!!
        for (joint in weak) {
            val parent=joint-2
            if (joint in found || targets[joint]==null) continue
            if (listOf(joint,parent).all { id -> minOf(p[id].visibility,s[id].visibility)>=.6 &&
                    s[id].x in 0.0..1.0 && s[id].y in 0.0..1.0 }) found[joint]=prior
        }
        if (found.size==weak.size) break
    }
    if (found.isEmpty()) return sample
    val updated=points.toMutableList()
    val recovered=sample.recoveredJoints.toMutableSet()
    for (joint in weak) {
        val prior=found[joint] ?: continue
        val age=frame.timestampUs-prior.timestampUs
        if (age !in 1 until 150_000) continue
        val old=prior.landmarks!!
        val reference=basis(old) ?: continue
        val parent=joint-2
        if (points[parent].visibility<.6 && parent !in recovered) continue
        val offset=old[joint].graphicsPosition()-old[parent].graphicsPosition()
        if (offset.length() !in .04.. .8) continue
        val held=current[0]*offset.dot(reference[0])+current[1]*offset.dot(reference[1])+current[2]*offset.dot(reference[2])
        val target=targets[joint] ?: continue
        val start=held.normalized() ?: continue
        val end=target.normalized() ?: continue
        val t=age/150_000.0
        val fade=t*t*(3-2*t)
        // Opposing endpoint vectors must never collapse through zero or choose opposite
        // spherical paths after tiny tracker noise. Bias their spherical midpoint toward a
        // body-forward pole continuously near the antipode, then traverse two finite arcs.
        val direction=fadeArmDirection(start,end,current[2],current[0],fade)
        val length=held.length()*(1-fade)+target.length()*fade
        val point=updated[parent].graphicsPosition()+direction*length
        updated[joint]=points[joint].copy(x=point.x,y=-point.y,z=-point.z)
        recovered+=joint
    }
    return sample.copy(frame=frame.copy(landmarks=updated),recoveredJoints=recovered)
}

internal fun fadeArmDirection(start: Vec3,end: Vec3,forward: Vec3,lateral: Vec3,t: Double): Vec3 {
    val dot=start.dot(end).coerceIn(-1.0,1.0)
    val pole=(forward-start*forward.dot(start)).normalized()
        ?: (lateral-start*lateral.dot(start)).normalized() ?: return start
    val bias=((-dot-.9)/.1).coerceIn(0.0,1.0)
    val middle=(start+end+pole*bias).normalized() ?: pole
    fun arc(a: Vec3,b: Vec3,f: Double): Vec3 {
        val cosine=a.dot(b).coerceIn(-1.0,1.0)
        if(cosine>.9995) return (a*(1-f)+b*f).normalized() ?: a
        val angle=acos(cosine)
        return a*(sin((1-f)*angle)/sin(angle))+b*(sin(f*angle)/sin(angle))
    }
    return if(t<=.5) arc(start,middle,t*2) else arc(middle,end,(t-.5)*2)
}
