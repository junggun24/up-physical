package com.upphysical.app.motionviewer

import com.upphysical.motion.*
import java.io.File
import kotlin.math.*
import kotlin.test.*

class HiddenLowerReferenceTest {
    private val model=LandingRig.read(File("src/main/assets/athlete.glb").readBytes())
    private fun basis(m:FloatArray)=Vec3(m[4].toDouble(),m[5].toDouble(),m[6].toDouble()).normalized()!!
    private fun mul(a:FloatArray,b:FloatArray)=FloatArray(16) { i->(0..3).sumOf { k->(a[k*4+i%4]*b[i/4*4+k]).toDouble() }.toFloat() }

    @Test fun missingLowerBodyDoesNotCopySpinePitchIntoTheEntirePelvis() {
        val source=MotionTimeline(privateMotionReplay())
        val us=4_500_000L;val display=source.viewerPoseAt(us)
        val result=model.retarget.evaluate(display.avatar)
        val up=basis(result.transforms.getValue("Hips"))
        assertTrue(Math.toDegrees(acos(up.y.coerceIn(-1.0,1.0)))<8.0,"Unobserved neutral pelvis must not inherit the ~44 degree spine lean")
        val baseline=AvatarGeometry.build(display.sample!!.frame,recoveredJoints=display.sample!!.recoveredJoints)
        val prior=model.retarget.evaluate(baseline)
        val chest=mul(result.transforms.getValue("Hips"),result.transforms.getValue("Chest"))
        val oldChest=mul(prior.transforms.getValue("Hips"),prior.transforms.getValue("Chest"))
        assertTrue((basis(chest)-basis(oldChest)).length()<1e-5,"Observed global chest lean must remain")
        val points=display.sample!!.frame.landmarks!!
        val hip=(points[23].graphicsPosition()+points[24].graphicsPosition())*.5
        val root=result.transforms.getValue("Hips")
        assertEquals(hip.x,root[12].toDouble(),1e-5);assertEquals(hip.y,root[13].toDouble(),1e-5);assertEquals(hip.z,root[14].toDouble(),1e-5)
    }
    @Test fun anAlreadyPermittedBridgeDoesNotResetTheNeutralReferenceBetweenMeasuredLegWitnesses() {
        val frames=(0 until 600).map { n ->
            if(n==260)MotionFrame(n*16_667L,null) else {
                val strong=n==259 || n==261
                val p=List(33) { id ->
                    val side=if(id%2==1)-1.0 else 1.0
                    when(id) {
                        11,12->MotionLandmark(side*.15,-.45,.26,.95)
                        23,24->MotionLandmark(side*.13,0.0,0.0,.95)
                        25,26->MotionLandmark(side*.15,.32,0.0,if(strong).95 else .1)
                        27,28,29,30,31,32->MotionLandmark(side*.15,.65,.05,if(strong).95 else .1)
                        else->MotionLandmark(side*.2,-.2,.1,.95)
                    }
                }
                MotionFrame(n*16_667L,p,p.map { it.copy(x=.5+it.x*.4,y=.5+it.y*.4,z=0.0) })
            }
        }
        val source=MotionTimeline(MotionPreview(captureId="7911d026-2942-48cd-bf8b-f28b17b42d1e",sourceSha256="a".repeat(64),modelId="profile-test",modelSha256="b".repeat(64),durationUs=10_000_000,frames=frames))
        assertTrue(source.neutralLowerBody)
        val states=(259..261).map { n ->source.viewerPoseAt(n*16_667L) }
        assertTrue(states[1].sample!!.inferred)
        val ups=states.map { basis(model.retarget.evaluate(it.avatar).transforms.getValue("Hips")) }
        assertTrue(ups.zipWithNext().all { (a,b)->Math.toDegrees(acos(a.dot(b).coerceIn(-1.0,1.0)))<1.0 },"Existing inferred bridge must retain the neighboring witnessed convention")
    }

    @Test fun aShortRealImageInversionCannotBeForcedUprightByTheClipPrior() {
        val frames=(0 until 600).map { n ->
            val inverted=n in 259..276
            val points=List(33) { id ->
                val side=if(id%2==1)-1.0 else 1.0
                val p=when(id) {
                    11,12->MotionLandmark(side*.15,-.45,.26,.95)
                    23,24->MotionLandmark(side*.13,0.0,0.0,.95)
                    else->MotionLandmark(side*.2,.3,0.0,.1)
                }
                if(inverted)p.copy(y=-p.y,z=-p.z)else p
            }
            MotionFrame(n*16_667L,points,points.map { it.copy(x=.5+it.x*.4,y=.5+it.y*.4,z=0.0) })
        }
        val source=MotionTimeline(MotionPreview(captureId="7911d026-2942-48cd-bf8b-f28b17b42d1e",sourceSha256="a".repeat(64),modelId="inversion-test",modelSha256="b".repeat(64),durationUs=10_000_000,frames=frames))
        assertTrue(source.neutralLowerBody)
        val display=source.viewerPoseAt(264*16_667L)
        val result=model.retarget.evaluate(display.avatar)
        val hips=basis(result.transforms.getValue("Hips"))
        assertTrue(hips.y<-.8,"A reliable inverted-image phase must retain the original inverted pelvis")
        assertTrue(display.lowerReferenceWeight<1e-6)
    }

    @Test fun observedFullBodyLeanSquatPlankInversionAndRootLiftKeepTheirMotion() {
        for(mode in listOf("lean30","dynamic-lean30","squat","plank","inverted","root-lift","yaw-turn")) {
            val frames=(0..60).map { n ->
                val angle=when(mode){"lean30"->30.0;"dynamic-lean30"->30.0*sin(PI*n/60);"plank"->90.0;"inverted"->180.0;else->0.0}
                val a=Math.toRadians(angle);val yaw=if(mode=="yaw-turn")n*.02 else 0.0
                val lift=if(mode=="root-lift").25*sin(PI*n/60).pow(2)else 0.0
                val points=List(33) { id ->
                    val side=if(id%2==1)-1.0 else 1.0
                    val p=when(id){11,12->Vec3(side*.15,-.45,0.0);23,24->Vec3(side*.13,0.0,0.0)
                        25,26->Vec3(side*.15,if(mode=="squat").22 else .35,if(mode=="squat")-.25 else 0.0)
                        27,28,29,30,31,32->Vec3(side*.15,if(mode=="squat").45 else .70,0.0)
                        else->Vec3(side*.23,-.25,.02)}
                    val v=if(mode=="plank")Vec3(p.x*cos(a)-p.y*sin(a),p.x*sin(a)+p.y*cos(a),p.z)
                        else if(mode=="inverted")Vec3(p.x,p.y*cos(a)-p.z*sin(a),p.y*sin(a)+p.z*cos(a))
                        else if(id in 11..22 || id<11)Vec3(p.x,p.y*cos(a),p.y*sin(a))else p
                    MotionLandmark(v.x*cos(yaw)+v.z*sin(yaw),v.y-lift,-v.x*sin(yaw)+v.z*cos(yaw),.95)
                }
                MotionFrame(n*16_667L,points,points.map { it.copy(x=.5+it.x*.35,y=.5+it.y*.35,z=0.0) })
            }
            val data=MotionPreview(captureId="7911d026-2942-48cd-bf8b-f28b17b42d1e",sourceSha256="a".repeat(64),modelId="synthetic-physical-$mode",modelSha256="b".repeat(64),durationUs=1_100_000,frames=frames)
            val source=MotionTimeline(data);assertFalse(source.neutralLowerBody,mode)
            val stable=StableRigPlanner(model,source)
            for(f in frames) {
                val display=source.viewerPoseAt(f.timestampUs)
                val original=model.retarget.evaluate(AvatarGeometry.build(display.sample!!.frame,recoveredJoints=display.sample!!.recoveredJoints))
                val current=model.retarget.evaluate(display.avatar)
                for(name in original.transforms.keys)assertContentEquals(original.transforms[name],current.transforms[name],mode+name)
                val prepared=stable.sampleAt(f.timestampUs,display).result
                for(name in listOf("Hips","LeftThigh","LeftShin","LeftFoot","RightThigh","RightShin","RightFoot")) {
                    val measured = current.transforms.getValue(name)
                    val stabilized = prepared.transforms.getValue(name)
                    assertContentEquals(measured.copyOfRange(12,15),stabilized.copyOfRange(12,15),"Preserve root and bind offsets: $mode $name")
                    val angle = Math.toDegrees(RigRotation.fromMatrix(measured).distance(RigRotation.fromMatrix(stabilized)))
                    assertTrue(angle < .5,"Coherent lower-body motion changed by $angle degrees: $mode $name")
                }
                assertTrue(prepared.correctives.all { it.isFinite() && it in 0f..1f })
            }
        }
    }

}
