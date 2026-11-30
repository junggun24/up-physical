package com.upphysical.app.motionviewer

import com.upphysical.motion.*
import kotlin.math.*
import kotlin.test.*

class DisplayStabilityRigTest {
    private val rig=LandingRig.read(java.io.File("src/main/assets/athlete.glb").readBytes()).retarget
    private fun avatar(source: MotionFrameSource,us:Long)=source.viewerPoseAt(us).avatar
    private fun mul(a:FloatArray,b:FloatArray)=FloatArray(16) { i -> (0..3).sumOf { k->(a[k*4+i%4]*b[i/4*4+k]).toDouble() }.toFloat() }
    private fun matrices(p:AvatarPose):Map<String,FloatArray> {
        val m=rig.evaluate(p).transforms
        fun chain(vararg ids:String)=ids.map { m.getValue(it) }.reduce(::mul)
        return mapOf("upper" to chain("Hips","Chest","LeftClavicle","LeftUpperArm"),
            "fore" to chain("Hips","Chest","LeftClavicle","LeftUpperArm","LeftForearm"))
    }
    private fun angle(a:FloatArray,b:FloatArray)=Math.toDegrees(acos(((0..2).sumOf { c->(0..2).sumOf { r->(a[c*4+r]*b[c*4+r]).toDouble() } }-1).div(2).coerceIn(-1.0,1.0)))

    @Test fun actualTerminalArmDoesNotSnapAfterTheFirstRecoveredFrame() {
        val data=privateMotionReplay()
        assertEquals(435,data.frames.size)
        val source=MotionTimeline(data)
        val frames=data.frames.filter { it.timestampUs in 7_180_000..7_332_000 }
        val shown=frames.map { matrices(avatar(source,it.timestampUs)) }
        for ((i,pair) in shown.zipWithNext().withIndex()) {
            for (bone in listOf("upper","fore")) {
                val step=angle(pair.first.getValue(bone),pair.second.getValue(bone))
                println("actualTail us=${frames[i+1].timestampUs} bone=$bone step=$step")
                assertTrue(step<60,"Tail must not relocate a 150-degree guide snap: ${frames[i+1].timestampUs} $bone $step")
            }
        }
        for (f in frames) {
            val sample=source.displaySampleAt(f.timestampUs)!!
            assertEquals(f.landmarks!!.map { it.visibility },sample.frame.landmarks!!.map { it.visibility })
            assertEquals(f,source.frameAt(f.timestampUs))
        }
    }
    @Test fun actualRigExpiryIsContinuousAndObservedReturnPreservesBaselineForEachArmChainCase() {
        for (weak in listOf(setOf(13),setOf(15),setOf(13,15))) {
            val frames=(0..20).map { n ->
                val points=List(33) { id ->
                    val side=if(id%2==1)-1.0 else 1.0
                    val p=when(id) {
                        11,12->MotionLandmark(side*.15,-.45,0.0,.95)
                        13,14->MotionLandmark(side*.35,-.48,0.0,.95)
                        15,16->MotionLandmark(side*.39,-.68,0.0,.95)
                        23,24->MotionLandmark(side*.13,0.0,0.0,.95)
                        else->MotionLandmark(side*.12,-.3,0.0,.1)
                    }
                    if(n>3 && n<15 && id in weak)p.copy(visibility=.3) else p
                }
                MotionFrame(n*20_000L,points,points.map { it.copy(x=.5+it.x*.5,y=.55+it.y*.5,z=0.0) })
            }
            val preview=MotionPreview(captureId="7911d026-2942-48cd-bf8b-f28b17b42d1e",sourceSha256="a".repeat(64),modelId="fade-test",modelSha256="b".repeat(64),durationUs=400_001,frames=frames)
            val source=MotionTimeline(preview)
            val expected=listOf(159_000L,160_000L,161_000L,209_000L,210_000L,211_000L,300_000L).associateWith { matrices(avatar(source,it)) }
            for (bone in listOf("upper","fore")) {
                val exact=expected.getValue(210_000).getValue(bone)
                assertTrue(angle(expected.getValue(209_000).getValue(bone),exact)<1.0)
                assertTrue(angle(expected.getValue(211_000).getValue(bone),exact)<1.0)
            }
            for(us in listOf(300_000L,211_000L,159_000L,210_000L,160_000L,209_000L,161_000L)) {
                val actual=matrices(avatar(source,us))
                for (bone in listOf("upper","fore")) assertContentEquals(expected.getValue(us).getValue(bone),actual.getValue(bone))
            }
            assertTrue(source.displaySampleAt(300_000)!!.recoveredJoints.none { it in 13..16 })
            // Reappearance after a long dropout retains the original measured pose. This does
            // not claim continuity between a prior rest convention and a new observation.
            val baselineReturn=matrices(AvatarGeometry.build(source.playbackFrameAt(300_000)))
            for (bone in listOf("upper","fore")) {
                val actual=expected.getValue(300_000).getValue(bone)
                assertTrue(actual.indices.all { abs(actual[it]-baselineReturn.getValue(bone)[it])<1e-5 })
            }
        }
    }

    @Test fun actualAbruptImageHandPeakIsPreservedWhileIndependentChestJitterShrinks() {
        val data=privateMotionReplay()
        val source=MotionTimeline(data)
        val left=matrices(avatar(source,3_617_466)).getValue("fore")
        val peak=matrices(avatar(source,3_634_288)).getValue("fore")
        val right=matrices(avatar(source,3_651_111)).getValue("fore")
        assertTrue(angle(left,peak)<=84.3)
        assertTrue(angle(peak,right)<=89.3)
        fun chest(us:Long):FloatArray {
            val m=rig.evaluate(avatar(source,us)).transforms
            return mul(m.getValue("Hips"),m.getValue("Chest"))
        }
        val residual=angle(chest(4_492_388),chest(4_509_211))
        println("actualChest4509Step=$residual baseline=20.813843")
        assertTrue(residual<19.0)
    }

}
