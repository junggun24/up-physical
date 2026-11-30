package com.upphysical.motion

import kotlin.math.*

/** Display regularization, not a depth measurement. A smooth independent image trajectory may
 * support a small correction to noisy world estimates. The metric cap limits ambiguous genuine
 * depth-only motion. Both predictors are symmetric in PTS: no playback history or causal lag. */
internal class ScreenSpaceWindow(private val source: (Int) -> MotionFrame?) {
    private val raw = mutableMapOf<Int, MotionFrame?>()
    private val corrected = mutableMapOf<Int, MotionFrame?>()
    private val enhanced=mutableSetOf<Int>()
    fun enhancedBetween(interpolated: Boolean)=0 in enhanced || (interpolated && 1 in enhanced)
    private fun at(i: Int) = raw.getOrPut(i) { source(i) }

    fun frame(index: Int): MotionFrame? = corrected.getOrPut(index) {
        val center = at(index) ?: return@getOrPut null
        val points = center.landmarks ?: return@getOrPut center
        val previous = at(index - 1)?.takeIf { center.timestampUs-it.timestampUs in 1..100_000 && it.landmarks!=null }
        val next = at(index + 1)?.takeIf { it.timestampUs-center.timestampUs in 1..100_000 && it.landmarks!=null }
        val conservative = filtered(previous,center,next)
        val image = center.imageLandmarks ?: return@getOrPut center.copy(landmarks=conservative)
        val predictions = mutableListOf<Pair<MotionFrame, MotionFrame>>()
        if (previous != null && next != null && center.timestampUs - previous.timestampUs in 1..100_000 &&
            next.timestampUs - center.timestampUs in 1..100_000) predictions += previous to next
        val before = boundary(index, center.timestampUs - 33_333, -1)
        val after = boundary(index, center.timestampUs + 33_333, 1)
        if (before != null && after != null) predictions += before to after
        val result = conservative.toMutableList()
        // A confident abrupt image peak protects the complete pose in BOTH windows, avoiding
        // distortion from correcting only its parent. Missing/weak arms provide no evidence of
        // such a peak and must not disable independently supported torso regularization.
        if (abruptNearby(index,center) || predictions.any { (left,right) -> abruptArm(center,left,right) })
            return@getOrPut center.copy(landmarks=conservative)
        for ((left,right) in predictions) {
            if (!compatibleTorso(center,left) || !compatibleTorso(center,right)) continue
            val a = left.landmarks!!; val b = right.landmarks!!
            val ia = left.imageLandmarks!!; val ib = right.imageLandmarks!!
            val t = (center.timestampUs-left.timestampUs).toDouble()/(right.timestampUs-left.timestampUs)
            fun torso(p: List<MotionLandmark>) = ((v(p[11])+v(p[12])-v(p[23])-v(p[24]))*.5).length()
            val body = torso(points)
            val screenBody = hypot((image[11].x+image[12].x-image[23].x-image[24].x)*.5,
                (image[11].y+image[12].y-image[23].y-image[24].y)*.5)
            if (listOf(11,12,23,24).any { id -> listOf(points[id],a[id],b[id],image[id],ia[id],ib[id]).any { it.visibility<.6 } ||
                    listOf(image[id],ia[id],ib[id]).any { it.x !in 0.0..1.0 || it.y !in 0.0..1.0 } }) continue
            if (body !in .16.. .9 || screenBody !in .035..1.0) continue
            val cap = min(.03,body*.06)
            for (id in points.indices) {
                if (id in 13..22 && !quietArm(center,left,right,if(id%2==1)0 else 1)) continue
                if (listOf(points[id],a[id],b[id],image[id],ia[id],ib[id]).any { it.visibility < .6 } ||
                    listOf(image[id],ia[id],ib[id]).any { it.x !in 0.0..1.0 || it.y !in 0.0..1.0 }) continue
                val imagePrediction = v(ia[id])*(1-t)+v(ib[id])*t
                val screenResidual = hypot(image[id].x-imagePrediction.x,image[id].y-imagePrediction.y)/screenBody
                if (screenResidual >= .04) continue
                val predicted = v(a[id])*(1-t)+v(b[id])*t
                val delta = predicted-v(points[id])
                val distance = delta.length()
                if (distance < 1e-8) continue
                val weight = min(.5*(1-(screenResidual/.04).pow(2)),cap/distance)
                val candidate = v(points[id])+delta*weight
                val prior = v(result[id])
                if ((candidate-v(points[id])).length() <= (prior-v(points[id])).length()) continue
                result[id]=points[id].copy(x=candidate.x,y=candidate.y,z=candidate.z)
                enhanced+=index
            }
        }
        center.copy(landmarks=result)
    }



    private fun abruptNearby(index: Int,center: MotionFrame): Boolean {
        for (offset in -2..2) {
            val candidate=at(index+offset) ?: continue
            if (abs(candidate.timestampUs-center.timestampUs)>33_333) continue
            val before=at(index+offset-1) ?: continue
            val after=at(index+offset+1) ?: continue
            if (candidate.timestampUs-before.timestampUs !in 1..100_000 ||
                after.timestampUs-candidate.timestampUs !in 1..100_000) continue
            if (abruptArm(candidate,before,after)) return true
        }
        return false
    }

    private fun screenBody(p: List<MotionLandmark>)=hypot((p[11].x+p[12].x-p[23].x-p[24].x)*.5,
        (p[11].y+p[12].y-p[23].y-p[24].y)*.5)

    private fun armEvidence(center: MotionFrame,left: MotionFrame,right: MotionFrame,side: Int,
                            maxResidual: Double, requireResolved: Boolean): Boolean? {
        val p=center.imageLandmarks ?: return null
        val a=left.imageLandmarks ?: return null
        val b=right.imageLandmarks ?: return null
        val t=(center.timestampUs-left.timestampUs).toDouble()/(right.timestampUs-left.timestampUs)
        val scale=screenBody(p)
        if (scale<.035) return null
        val chain=listOf(11+side,13+side,15+side)
        if (chain.any { id -> listOf(p[id],a[id],b[id]).any { it.visibility<.6 ||
                    it.x !in 0.0..1.0 || it.y !in 0.0..1.0 } }) return null
        for (id in chain) {
            val x=a[id].x*(1-t)+b[id].x*t;val y=a[id].y*(1-t)+b[id].y*t
            if (hypot(p[id].x-x,p[id].y-y)/scale>=maxResidual) return false
        }
        if (requireResolved) for (q in listOf(p,a,b)) {
            val size=screenBody(q)
            if ((0..1).any { link -> hypot(q[chain[link+1]].x-q[chain[link]].x,
                    q[chain[link+1]].y-q[chain[link]].y)<.12*size }) return false
        }
        return true
    }
    private fun abruptArm(center: MotionFrame,left: MotionFrame,right: MotionFrame)=
        (0..1).any { armEvidence(center,left,right,it,.15,false)==false }
    private fun quietArm(center: MotionFrame,left: MotionFrame,right: MotionFrame,side: Int)=
        armEvidence(center,left,right,side,.04,true)==true


    /** Kinematic fitting can amplify a small endpoint displacement. Bound the additional final
     * display change against the exact pre-existing display sampler, after limb-length fitting. */
    fun capAgainst(frame: MotionFrame, baseline: MotionFrame): MotionFrame {
        val a=frame.landmarks ?: return frame
        val b=baseline.landmarks ?: return frame
        val body=((v(b[11])+v(b[12])-v(b[23])-v(b[24]))*.5).length()
        val cap=min(.03,body*.06)
        return frame.copy(landmarks=a.indices.map { id ->
            val delta=v(a[id])-v(b[id]);val length=delta.length()
            if (length<=cap || length<1e-8) a[id] else {
                val p=v(b[id])+delta*(cap/length)
                a[id].copy(x=p.x,y=p.y,z=p.z)
            }
        })
    }

    /** Interpolate raw observations at fixed wall-clock distances. Never cross a detector miss,
     * an incompatible torso or an excessive gap. At most eight neighbors per side are inspected. */
    private fun boundary(index: Int, us: Long, direction: Int): MotionFrame? {
        var near = at(index) ?: return null
        for (step in 1..8) {
            val far = at(index+direction*step) ?: return null
            if (abs(far.timestampUs-near.timestampUs) > 100_000 || !compatibleTorso(near,far)) return null
            if ((far.timestampUs-us)*direction >= 0) {
                val t=(us-near.timestampUs).toDouble()/(far.timestampUs-near.timestampUs)
                fun mix(a: List<MotionLandmark>,b: List<MotionLandmark>) = a.indices.map { id ->
                    val p=v(a[id])*(1-t)+v(b[id])*t
                    a[id].copy(x=p.x,y=p.y,z=p.z,visibility=min(a[id].visibility,b[id].visibility))
                }
                return MotionFrame(us,mix(near.landmarks!!,far.landmarks!!),mix(near.imageLandmarks!!,far.imageLandmarks!!))
            }
            near=far
        }
        return null
    }
    private fun v(p: MotionLandmark) = Vec3(p.x,p.y,p.z)
}
