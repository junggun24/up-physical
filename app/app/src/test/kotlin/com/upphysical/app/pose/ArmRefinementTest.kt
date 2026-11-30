package com.upphysical.app.pose

import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionLandmark
import com.upphysical.motion.visibleInSource
import kotlin.test.*

class ArmRefinementTest {
    private val world = List(33) { i ->
        val x = if (i % 2 == 0) .15 else -.15
        val y = when(i) { 11,12 -> -.43; 13,14 -> -.20; 15,16 -> .03; in 17..22 -> .07; else -> 0.0 }
        MotionLandmark(x,y,.01,.91)
    }
    private val image = world.map { it.copy(x=.5+it.x*.5, y=.5+it.y*.5) }
    private val fresh = MotionFrame(100,world,image)
    private val primary = fresh.copy(landmarks=world.mapIndexed { i,p -> if(i==15)p.copy(visibility=.22) else p },
        imageLandmarks=image.mapIndexed { i,p -> if(i==15)p.copy(visibility=.22) else p })

    @Test fun usesOnlyAnIndependentConfidentSameFrameArm() {
        assertTrue(needsArmRefinement(primary))
        val updated = refineArms(primary,fresh)
        assertEquals(fresh.landmarks!![15], updated.landmarks!![15])
        assertEquals(.91, updated.imageLandmarks!![15].visibility)
        for(i in world.indices.filter { it!=15 }) assertEquals(primary.landmarks!![i],updated.landmarks!![i])
        assertSame(primary, refineArms(primary,fresh.copy(timestampUs=99)))
        assertSame(primary, refineArms(primary,primary))
    }
    @Test fun handOverlapOrDetachedFingersDoNotSupplyWristEvidence() {
        val onOtherWrist = fresh.copy(imageLandmarks=image.toMutableList().also { it[15]=it[16] })
        assertSame(primary, refineArms(primary, onOtherWrist))
        val detached = primary.copy(imageLandmarks=primary.imageLandmarks!!.toMutableList().also {
            it[19]=it[19].copy(y=it[19].y+.3)
        })
        assertSame(detached, refineArms(detached, fresh))
    }
    @Test fun swappedSidesRemoteTorsoAndIncompatibleArmAreRejected() {
        fun change(ids: Set<Int>, f:(MotionLandmark)->MotionLandmark) = fresh.copy(
            imageLandmarks=image.mapIndexed { i,p -> if (i in ids) f(p) else p })
        assertSame(primary, refineArms(primary,change(setOf(11,12,23,24)) { it.copy(x=1-it.x) }))
        assertSame(primary, refineArms(primary,change(setOf(11,12,23,24)) { it.copy(y=it.y+.25) }))
        assertSame(primary, refineArms(primary,change(setOf(13,15)) { it.copy(x=it.x+.3) }))
    }

    @Test fun nearbyHandsNeedTwoViewsThatAgreeOnTheirOrderAndSeparateFingerLandmarks() {
        fun paired(points: List<MotionLandmark>) = points.mapIndexed { id, p ->
            when (id) {
                15,17,19,21 -> p.copy(x=.491)
                16,18,20,22 -> p.copy(x=.509)
                else -> p
            }
        }
        val base = primary.copy(imageLandmarks=paired(primary.imageLandmarks!!))
        val close = fresh.copy(imageLandmarks=paired(image))
        assertTrue(refineArms(base, close).visibleInSource(15))
        val swapped = close.copy(imageLandmarks=close.imageLandmarks!!.mapIndexed { id,p ->
            if (id in 15..22) p.copy(x=1-p.x) else p
        })
        assertSame(base, refineArms(base, swapped))
    }

    @Test fun independentlyMeasuredHandCanUseShoulderWhenElbowIsOccluded() {
        fun weak(frame: MotionFrame, vararg ids: Int) = frame.copy(
            landmarks=frame.landmarks!!.mapIndexed { i,p -> if(i in ids) p.copy(visibility=.15) else p },
            imageLandmarks=frame.imageLandmarks!!.mapIndexed { i,p -> if(i in ids) p.copy(visibility=.15) else p })
        val base = weak(fresh,14,16)
        val detail = weak(fresh,14)
        val recovered = recoverIndependentHands(base, detail, 1.0)
        assertTrue(recovered.visibleInSource(16))
        assertFalse(recovered.visibleInSource(14))
        assertEquals(base.landmarks!![14], recovered.landmarks!![14])
        assertSame(base, recoverIndependentHands(base, weak(detail,18,20,22), 1.0))
        val ambiguous = detail.copy(imageLandmarks=detail.imageLandmarks!!.toMutableList().also { it[16]=it[15] })
        assertSame(base, recoverIndependentHands(base, ambiguous, 1.0))
    }
}
