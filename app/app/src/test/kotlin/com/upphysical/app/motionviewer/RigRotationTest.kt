package com.upphysical.app.motionviewer

import com.upphysical.motion.Vec3
import kotlin.math.*
import kotlin.test.*

class RigRotationTest {
    private fun rotation(degrees:Double)=RigRotation.exp(Vec3(0.0,Math.toRadians(degrees),0.0))
    @Test fun quaternionSignsAndNearPiMatricesHaveTheSameFiniteProperRotation() {
        for(angle in listOf(0.0,.000001,90.0,179.999999,180.0,180.000001,359.999)) {
            val q=rotation(angle);val minus=-q
            assertTrue(q.distance(minus)<1e-7)
            for(value in listOf(q,minus,RigRotation.from(q.basis()))) {
                val restored=RigRotation.exp(value.log())
                assertTrue(q.distance(restored)<1e-7)
                val b=restored.basis()
                assertEquals(1.0,b.x.cross(b.y).dot(b.z),1e-9)
                assertTrue(abs(b.x.dot(b.y))<1e-9 && abs(b.x.dot(b.z))<1e-9)
                assertTrue(listOf(b.x.x,b.x.y,b.x.z,b.y.x,b.y.y,b.y.z,b.z.x,b.z.y,b.z.z).all { it.isFinite() })
            }
        }
    }
    @Test fun constantAngularVelocityAndCoherentFastPeakPreserveAmplitudeAndTimingAtThirtyAndSixtyFps() {
        for(fps in listOf(30,60)) {
            fun values(peak:Boolean)= (0..fps*2).map { i ->
                val t=i.toDouble()/fps
                val angle=if(peak)80*exp(-((t-1)/.08).pow(2)) else 150*t
                RotationObservation(i*1_000_000L/fps,rotation(angle),.95)
            }
            for(peak in listOf(false,true)) for(quiet in listOf(0.0,1.0)) {
                val input=values(peak)
                val output=input.map { stabilizeRotation(input,it.us,quietProjection=quiet).rotation }
                for(i in input.indices.drop(4).dropLast(4))assertTrue(input[i].rotation.distance(output[i])<Math.toRadians(2.4))
                if(peak) {
                    val amplitudes=output.map { RigRotation.identity.distance(it) }
                    val index=amplitudes.indices.maxBy { amplitudes[it] }
                    assertTrue(abs(amplitudes[index]-Math.toRadians(80.0))/Math.toRadians(80.0)<.03)
                    assertTrue(abs(input[index].us-1_000_000L)<=16_667)
                }
            }
        }
    }
    @Test fun quietProjectionFurtherDampsRepeatedShallowOscillations() {
        for(fps in listOf(25,60)) {
            val input=(0..fps*2).map { n ->
                RotationObservation(n*1_000_000L/fps,rotation(4*sin(2*PI*8*n/fps)),.95)
            }
            val centers=input.filter { it.us in 250_000..1_750_000 }
            fun energy(quiet:Double)=centers.sumOf {
                RigRotation.identity.distance(stabilizeRotation(input,it.us,quietProjection=quiet).rotation).pow(2)
            }
            val baseline=energy(0.0)
            val stronger=energy(1.0)
            assertTrue(stronger<baseline*.7,"Quiet screen support should damp oscillations at $fps fps: $baseline → $stronger")
        }
    }
    @Test fun smallPureDepthImpulseSurvivesButLargeIsolatedImpulseDamageIsMeasuredExplicitly() {
        for(degrees in listOf(35.0,90.0,180.0)) {
            val input=(-9..9).map { i->RotationObservation(i*16_667L,rotation(if(i==0)degrees else 0.0),.95) }
            val corrected=stabilizeRotation(input,0)
            val peak=Math.toDegrees(RigRotation.identity.distance(corrected.rotation))
            println("genuineIsolatedImpulse inputDeg=$degrees outputDeg=$peak addedDeg=${corrected.degrees} repaired=${corrected.repaired}")
            if(degrees<60 || degrees>=175)assertTrue(abs(peak-degrees)<1e-6)
            else { assertTrue(corrected.repaired);assertTrue(corrected.degrees<=135.0001) }
        }
    }
    @Test fun samePhysicalSixHertzNoiseHasComparableResponseAtThirtyAndSixtyFps() {
        val ratios=listOf(30,60).map { fps ->
            val input=(0..fps*3).map { n->RotationObservation(n*1_000_000L/fps,rotation(4*sin(2*PI*6*n/fps)),.95) }
            val inside=input.filter { it.us in 300_000..2_700_000 }
            val raw=inside.sumOf { RigRotation.identity.distance(it.rotation).pow(2) }
            val fixed=inside.sumOf { RigRotation.identity.distance(stabilizeRotation(input,it.us).rotation).pow(2) }
            sqrt(fixed/raw).also { println("SO3 physical6Hz fps=$fps remainingRms=$it") }
        }
        assertTrue(ratios.all { it<.85 })
        assertTrue(abs(ratios[0]-ratios[1])<.1)
    }
    @Test fun exactPiSignAndRepairProtectionBoundariesAreContinuousInActualRotation() {
        val q=RigRotation(0.0,0.0,1.0,0.0)
        assertTrue((q.log()-(-q).log()).length()<1e-9)
        assertTrue(RigRotation.identity.mix(q,.5).distance(RigRotation.identity.mix(-q,.5))<1e-9)
        fun output(peak:Double,neighbor:Double=0.0):RigRotation {
            val input=listOf(0.0,0.0,peak,neighbor,neighbor).mapIndexed { i,a->RotationObservation((i-2)*16_667L,rotation(a),.95) }
            return stabilizeRotation(input,0).rotation
        }
        for(center in listOf(10.0,45.0,60.0,65.0,145.0,160.0,175.0,180.0)) {
            val delta=Math.toDegrees(output(center-.1).distance(output(center+.1)))
            println("SO3 entryBand=$center inputDifference=.2 outputDifference=$delta")
            assertTrue(delta<2.0,"Entry/ambiguity band introduced a new rotation jump: $center $delta")
        }
        for(neighbor in listOf(25.0,35.0,65.0)) {
            val delta=Math.toDegrees(output(120.0,neighbor-.1).distance(output(120.0,neighbor+.1)))
            println("SO3 neighborBand=$neighbor inputDifference=.2 outputDifference=$delta")
            assertTrue(delta<2.0,"Neighbor agreement introduced a new rotation jump")
        }
        val piA=output(179.9);val piB=output(180.1)
        assertTrue(Math.toDegrees(piA.distance(piB))<.201)
    }

    @Test fun inferredContinuousRotationAcrossPiIsNotAnAmbiguousSingleFrameJump() {
        val input=(-9..9).map { k->RotationObservation(k*16_667L,rotation(100+k*25.0),.2,.2) }
        val result=stabilizeRotation(input,0)
        assertEquals(0.0,result.ambiguityProtection,1e-9)
        assertTrue(result.rotation.distance(rotation(100.0))<1e-7)
    }

    @Test fun nativeThirtyHzNearPiSafetySurvivesDensificationAtLowConfidence() {
        fun output(peak:Double)=stabilizeRotation((-2..2).map { n->
            RotationObservation(n*33_333L,rotation(if(n==0)peak else 0.0),.3,.3,.3)
        },0)
        for(center in listOf(145.0,160.0,175.0,180.0)) {
            val a=output(center-.1);val b=output(center+.1)
            val difference=Math.toDegrees(a.rotation.distance(b.rotation))
            println("native30HzPi band=$center inputDifference=.2 outputDifference=$difference")
            assertTrue(difference<2.0,"Native near-pi evidence lost in densification: $difference")
        }
        assertTrue(output(179.9).degrees<1e-7 && output(180.1).degrees<1e-7)
    }

}
