package com.upphysical.motion

import kotlin.math.*
import kotlin.test.*

class DisplayStabilityTest {
    private fun pose(us: Long, depth: Double = 0.0, imageShift: Double = 0.0, weak: Set<Int> = emptySet()): MotionFrame {
        val points = List(33) { i ->
            val side = if (i % 2 == 1) -1 else 1
            val p = when (i) {
                11,12 -> MotionLandmark(side*.15, -.45, depth, .95)
                13,14 -> MotionLandmark(side*.35, -.48, depth, .95)
                15,16 -> MotionLandmark(side*.39, -.68, depth, .95)
                23,24 -> MotionLandmark(side*.13, 0.0, 0.0, .95)
                else -> MotionLandmark(side*.12, -.3, depth, .1)
            }
            if (i in weak) p.copy(visibility=.3) else p
        }
        val image = points.map { it.copy(x=.5+it.x*.5+imageShift, y=.55+it.y*.5,z=0.0) }
        return MotionFrame(us,points,image)
    }
    private fun preview(frames: List<MotionFrame>) = MotionPreview(captureId="7911d026-2942-48cd-bf8b-f28b17b42d1e",
        sourceSha256="a".repeat(64),modelId="stability-test",modelSha256="b".repeat(64), durationUs=frames.last().timestampUs+1,frames=frames)

    private fun anklePose(n: Int, depth: Double, imageLift: Double = 0.0): MotionFrame {
        val base = pose(n * 40_000L)
        val ankle = MotionLandmark(-.13, .68, depth, .95)
        val points = base.landmarks!!.toMutableList()
        points[25] = MotionLandmark(-.14, .34, 0.02, .95)
        points[27] = ankle
        points[29] = ankle.copy(y = .72, z = depth - .05)
        points[31] = ankle.copy(x = -.16, y = .73, z = depth + .13)
        val image = points.mapIndexed { id, p ->
            p.copy(x = .5 + p.x * .4, y = .55 + p.y * .4 - if (id in listOf(27,29,31)) imageLift else 0.0, z = 0.0)
        }
        return base.copy(landmarks = points, imageLandmarks = image)
    }

    @Test fun aDepthSpikeWithASteadyShoeIsDampedWithoutChangingMeasurements() {
        val frames = (0..12).map { n -> anklePose(n, if (n == 6) .12 else 0.0) }
        val source = MotionTimeline(preview(frames))
        val observed = frames[6]
        val display = source.displaySampleAt(observed.timestampUs)!!
        assertTrue(display.frame.landmarks!![27].z < .075)
        assertEquals(observed, source.frameAt(observed.timestampUs))
        assertEquals(observed.imageLandmarks, display.frame.imageLandmarks)
        assertTrue(27 in display.depthCorrectedJoints)
    }

    @Test fun legDepthRepairDoesNotBorrowAcrossMissesOrEraseVisibleFootLift() {
        val frames = (0..12).map { n -> anklePose(n, if (n == 6) .12 else 0.0, if (n == 6) .07 else 0.0) }
        val visible = MotionTimeline(preview(frames)).displaySampleAt(frames[6].timestampUs)!!
        assertTrue(27 !in visible.depthCorrectedJoints)
        assertTrue(visible.frame.landmarks!![27].z > .10)
        val missing = frames.mapIndexed { n, f ->
            when (n) {
                5 -> MotionFrame(f.timestampUs, null)
                6 -> anklePose(n, .12)
                else -> f
            }
        }
        assertTrue(27 !in MotionTimeline(preview(missing)).displaySampleAt(frames[6].timestampUs)!!.depthCorrectedJoints)
    }

    @Test fun reliableSmoothImageAllowsBoundedModerateWorldJitterCorrection() {
        val frames=(0..24).map { pose(it*16_667L, if (it%2==0) .03 else -.03) }
        val source=MotionTimeline(preview(frames))
        val raw=source.frameAt(200_004)!!
        val corrected=source.displaySampleAt(200_004)!!.frame
        assertTrue(abs(corrected.landmarks!![11].z)<.02, "3 cm alternating world noise must be attenuated")
        assertEquals(raw.imageLandmarks,corrected.imageLandmarks)
        assertEquals(raw,source.frameAt(200_004))
        assertEquals(raw.landmarks!!.map { it.visibility },corrected.landmarks!!.map { it.visibility })
    }

    @Test fun visibleSharpPeakAndConstantVelocitySurviveAndMissingEvidenceIsNotBorrowed() {
        val peak=(0..12).map { i -> pose(i*16_667L,if(i==6) .19 else 0.0,if(i==6) .15 else 0.0) }
        val shown=MotionTimeline(preview(peak)).displaySampleAt(100_002)!!.frame
        assertTrue(shown.landmarks!![11].z>.185)
        val linear=(0..12).map { pose(it*16_667L,it*.018,it*.008) }
        assertEquals(linear[6].landmarks!![11].z,MotionTimeline(preview(linear)).displaySampleAt(100_002)!!.frame.landmarks!![11].z,1e-6)
        val noImage=(0..12).map { pose(it*16_667L,if(it%2==0) .03 else -.03).copy(imageLandmarks=null) }
        val absent=MotionTimeline(preview(noImage))
        assertEquals(absent.playbackFrameAt(100_002),absent.displaySampleAt(100_002)!!.frame)
    }

    @Test fun trailingWeakArmFadesToCurrentGuideWithoutInventingConfidence() {
        val frames=(0..24).map { pose(it*10_000L,weak=if(it>5)setOf(13,15) else emptySet()) }
        val source=MotionTimeline(preview(frames))
        val early=source.displaySampleAt(60_000)!!
        assertTrue(early.recoveredJoints.containsAll(listOf(13,15)), "terminal arm loss needs a labeled fading guide")
        assertEquals(.3,early.frame.landmarks!![13].visibility)
        assertEquals(frames[6],source.frameAt(60_000))
        assertTrue(source.displaySampleAt(201_000)!!.recoveredJoints.none { it in 13..16 })
    }

    @Test fun randomSeeksAndSingleFrameChunkBoundariesMatchWithBoundedReads() {
        val frames=(0..30).map { pose(it*16_667L,if(it%2==0) .03 else -.03,weak=if(it>18)setOf(13,15) else emptySet()) }
        val data=preview(frames)
        val infos=frames.mapIndexed { i,f->MotionChunkInfo("chunk-%08d.json".format(i),f.timestampUs,f.timestampUs,1) }
        var loads=0
        val index=MotionRecordingIndex(captureId=data.captureId,sourceSha256=data.sourceSha256,modelId=data.modelId,modelSha256=data.modelSha256,durationUs=data.durationUs,chunks=infos)
        val chunked=ChunkedMotionTimeline(index,{ info->loads++;data.copy(frames=listOf(frames[infos.indexOf(info)])) })
        val legacy=MotionTimeline(data)
        for(us in listOf(350_007L,200_004L,410_000L,100_002L,350_007L)) {
            loads=0
            assertEquals(legacy.displaySampleAt(us),chunked.displaySampleAt(us))
            println("singleFrameChunk seek=$us loads=$loads")
            assertTrue(loads<120,"per-seek work must remain bounded: $loads")
        }
    }
    @Test fun physicalSixHertzNoiseUsesSimilarTimeSupportAtThirtyAndSixtyFps() {
        val ratios=listOf(30,60).map { fps ->
            val frames=(0..fps*2).map { n -> pose(n*1_000_000L/fps,.03*sin(2*PI*6*n/fps)) }
            val source=MotionTimeline(preview(frames))
            val chosen=frames.filter { it.timestampUs in 200_000..1_800_000 }
            val raw=chosen.sumOf { it.landmarks!![11].z.pow(2) }
            val filtered=chosen.sumOf { source.displaySampleAt(it.timestampUs)!!.frame.landmarks!![11].z.pow(2) }
            sqrt(filtered/raw).also { println("physical6Hz fps=$fps remainingRms=$it") }
        }
        assertTrue(ratios.all { it<.8 })
        assertTrue(abs(ratios[0]-ratios[1])<.1)
        val alternating=(0..30).map { pose(it*16_667L,if(it%2==0) .007 else -.007) }
        assertTrue(abs(MotionTimeline(preview(alternating)).displaySampleAt(250_005)!!.frame.landmarks!![11].z)<.003)
    }

    @Test fun ambiguousPureDepthPeakIsBoundedRatherThanClaimedAsTruth() {
        val frames=(0..12).map { pose(it*16_667L,if(it==6) .19 else 0.0) }
        val displayed=MotionTimeline(preview(frames)).displaySampleAt(100_002)!!.frame.landmarks!![11]
        val change=abs(.19-displayed.z)
        println("pureDepthPeak alterationMeters=$change")
        assertTrue(change<.03,"Ambiguous depth correction must remain metric bounded")
        assertEquals(100_002,MotionTimeline(preview(frames)).displaySampleAt(100_002)!!.frame.timestampUs)
    }

    @Test fun rapidSmoothVisibleArmRotationKeepsDirectionAndPeakTime() {
        val frames=(0..60).map { n ->
            val f=pose(n*16_667L)
            val points=f.landmarks!!.toMutableList()
            val angle=n*.18
            points[13]=points[11].copy(x=points[11].x+.25*cos(angle),y=points[11].y+.25*sin(angle))
            points[15]=points[13].copy(x=points[13].x+.2*cos(angle+.2),y=points[13].y+.2*sin(angle+.2))
            f.copy(landmarks=points,imageLandmarks=points.map { it.copy(x=.5+it.x*.5,y=.55+it.y*.5,z=0.0) })
        }
        val source=MotionTimeline(preview(frames))
        for (f in frames.drop(4).dropLast(4)) {
            val p=source.displaySampleAt(f.timestampUs)!!.frame.landmarks!!
            val before=(f.landmarks!![13].graphicsPosition()-f.landmarks!![11].graphicsPosition()).normalized()!!
            val after=(p[13].graphicsPosition()-p[11].graphicsPosition()).normalized()!!
            assertTrue(acos(before.dot(after).coerceIn(-1.0,1.0))<.04)
        }
    }

    @Test fun terminalFadeExpiresContinuouslyAndRejectsCutsMissesOrWeakTorso() {
        for (weak in listOf(setOf(13),setOf(15),setOf(13,15))) {
            val frames=(0..20).map { pose(it*20_000L,weak=if(it>3)weak else emptySet()) }
            val source=MotionTimeline(preview(frames))
            fun avatar(us: Long)=source.displaySampleAt(us)!!.let { AvatarGeometry.build(it.frame,recoveredJoints=it.recoveredJoints) }
            fun directions(p: AvatarPose)=(p.segments+p.estimatedArms+p.neutralArms).filter { it.fromId in listOf(11,13) && it.toId==it.fromId+2 }.associate { it.fromId to Vec3(it.transform.matrix[4].toDouble(),it.transform.matrix[5].toDouble(),it.transform.matrix[6].toDouble()).normalized()!! }
            val before=directions(avatar(209_000));val exact=directions(avatar(210_000));val after=directions(avatar(211_000))
            for (id in before.keys) {
                assertTrue(acos(before.getValue(id).dot(exact.getValue(id)).coerceIn(-1.0,1.0))<.01)
                assertTrue(acos(after.getValue(id).dot(exact.getValue(id)).coerceIn(-1.0,1.0))<.01)
            }
            val base=directions(AvatarGeometry.build(source.playbackFrameAt(210_000)))
            for (id in exact.keys) assertTrue((exact.getValue(id)-base.getValue(id)).length()<1e-5)
            val expected=listOf(159_000L,160_000L,209_000L,210_000L,211_000L).associateWith { directions(avatar(it)) }
            for(us in listOf(211_000L,159_000L,209_000L,160_000L,210_000L,159_000L)) assertEquals(expected[us],directions(avatar(us)))
        }
        val measured=pose(0)
        val weak=pose(80_000,weak=setOf(13,15))
        fun recovered(fs: List<MotionFrame>)=MotionTimeline(preview(fs)).displaySampleAt(80_000)!!.recoveredJoints
        assertTrue(recovered(listOf(measured,MotionFrame(40_000,null),weak)).none { it in 13..16 })
        assertTrue(recovered(listOf(measured,weak.copy(imageLandmarks=weak.imageLandmarks!!.map { it.copy(x=it.x+.5) }))).none { it in 13..16 })
        val lowTorso=weak.copy(landmarks=weak.landmarks!!.mapIndexed { i,p->if(i==11)p.copy(visibility=.2) else p })
        assertTrue(recovered(listOf(measured,lowTorso)).none { it in 13..16 })
        val returns=listOf(pose(0),pose(30_000,weak=setOf(13,15)),pose(80_000))
        assertTrue(MotionTimeline(preview(returns)).displaySampleAt(80_000)!!.recoveredJoints.none { it in 13..16 })
    }

    @Test fun nearAntipodalFadeHasAStableBodyPlaneAndNoCollapsedBone() {
        val start=Vec3(0.0,1.0,0.0);val pole=Vec3(0.0,0.0,1.0);val lateral=Vec3(1.0,0.0,0.0)
        val a=(start*-1.0+pole*.0001).normalized()!!
        val b=(start*-1.0-pole*.0001).normalized()!!
        for(t in listOf(.1,.3,.5,.7,.9,1.0)) {
            val x=fadeArmDirection(start,a,pole,lateral,t);val y=fadeArmDirection(start,b,pole,lateral,t)
            assertEquals(1.0,x.length(),1e-5)
            assertTrue(acos(x.dot(y).coerceIn(-1.0,1.0))<.001)
        }
        val nearA=Vec3(sqrt(1-.9801*.9801),-.9801,0.0)
        val nearB=Vec3(sqrt(1-.9799*.9799),-.9799,0.0)
        assertTrue((fadeArmDirection(start,nearA,pole,lateral,.5)-fadeArmDirection(start,nearB,pole,lateral,.5)).length()<.01)
    }

    @Test fun weakArmDoesNotVetoIndependentTorsoButConfidentChildPeakProtectsEntirePose() {
        val frames=(0..18).map { pose(it*16_667L,if(it%2==0).03 else -.03,weak=setOf(15)) }
        val source=MotionTimeline(preview(frames))
        assertTrue(abs(source.displaySampleAt(150_003)!!.frame.landmarks!![11].z)<.02)
        val peak=(0..12).map { n ->
            val f=pose(n*16_667L,if(n%2==0).03 else -.03)
            if(n!=6)f else f.copy(imageLandmarks=f.imageLandmarks!!.mapIndexed { id,p->if(id==15)p.copy(x=p.x+.15) else p })
        }
        val skeleton=PlaybackSkeleton(calibrationSamples(peak))
        val baseline=sampleFrames(100_002,100_000,true,{ offset->peak.getOrNull(6+offset) },skeleton)
        val display=MotionTimeline(preview(peak)).displaySampleAt(100_002)!!.frame
        assertEquals(baseline,display,"Unchanged enhancement must return the exact original sampler")
    }

}
