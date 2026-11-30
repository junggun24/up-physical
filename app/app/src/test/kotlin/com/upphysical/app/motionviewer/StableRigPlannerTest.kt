package com.upphysical.app.motionviewer

import com.upphysical.motion.*
import java.io.File
import kotlin.math.*
import kotlin.test.*

class StableRigPlannerTest {
    private val model=LandingRig.read(File("src/main/assets/athlete.glb").readBytes())
    private fun syntheticTimeline(modelId: String, durationUs: Long, frames: List<MotionFrame>) = MotionTimeline(
        MotionPreview(captureId = "7911d026-2942-48cd-bf8b-f28b17b42d1e", sourceSha256 = "a".repeat(64),
            modelId = modelId, modelSha256 = "b".repeat(64), durationUs = durationUs, frames = frames),
    )
    private fun mul(a:FloatArray,b:FloatArray)=FloatArray(16) { i->(0..3).sumOf { k->(a[k*4+i%4]*b[i/4*4+k]).toDouble() }.toFloat() }
    private fun global(result:AthleteRetarget.Result,bone:String):FloatArray {
        val ids=generateSequence(bone) { StableRigPlanner.parents.getValue(it) }.toList().asReversed()
        return ids.map { result.transforms.getValue(it) }.reduce(::mul)
    }
    private fun angle(a:FloatArray,b:FloatArray)=Math.toDegrees(acos(((0..2).sumOf { c->(0..2).sumOf { r->(a[c*4+r]*b[c*4+r]).toDouble() } }-1).div(2).coerceIn(-1.0,1.0)))

    @Test fun remappingAnObservedProfileToAnInferredPoseDoesNotSnapAtTheFirstGapFrame() {
        val fixture = File("../core-motion/src/test/resources/distant-profile-descent-gap.json").readText()
        val data = MotionJson.decodeFromString<MotionPreview>(fixture)
        val source = MotionTimeline(data)
        val planner = StableRigPlanner(model,source)
        fun handAt(index: Int): Vec3 {
            val result = planner.sampleAt(data.frames[index].timestampUs).result
            val hand = global(result,"LeftHand")
            val hips = global(result,"Hips")
            return Vec3((hand[12]-hips[12]).toDouble(),(hand[13]-hips[13]).toDouble(),(hand[14]-hips[14]).toDouble())
        }
        val entryStep = (handAt(1)-handAt(2)).length()
        assertTrue(entryStep<.40,"First inferred wrist moved $entryStep meters")
        assertNull(source.frameAt(data.frames[2].timestampUs)?.landmarks)
    }

    private fun visibleLegTrajectory(depth: (Int) -> Double, hideAt: Int? = null, screenDepthScale: Double = .8): MotionTimeline {
        val frames = (0..60).map { n ->
            val angle = depth(n)
            val knee = Vec3(-.13, .42, .02)
            val ankle = knee + Vec3(0.0, .38 * cos(angle), .38 * sin(angle))
            val points = List(33) { id ->
                val p = when (id) {
                    11 -> Vec3(-.18, -.45, 0.0)
                    12 -> Vec3(.18, -.45, 0.0)
                    23 -> Vec3(-.12, 0.0, 0.0)
                    24 -> Vec3(.12, 0.0, 0.0)
                    25 -> knee
                    26 -> Vec3(.13, .42, 0.0)
                    27 -> ankle
                    28 -> Vec3(.13, .8, 0.0)
                    29 -> ankle + Vec3(0.0, .035, -.045)
                    30 -> Vec3(.13, .835, -.045)
                    31 -> ankle + Vec3(0.0, .035, .105)
                    32 -> Vec3(.13, .835, .105)
                    else -> Vec3(-.2, -.2, .02)
                }
                MotionLandmark(p.x, p.y, p.z, .95)
            }
            MotionFrame(n * 1_000_000L / 60, points.takeUnless { n == hideAt },
                points.map { it.copy(x = .5 + (it.x + it.z * screenDepthScale) * .4, y = .5 + it.y * .4, z = 0.0) }.takeUnless { n == hideAt })
        }
        return syntheticTimeline("visible-leg-trajectory", 1_000_000, frames)
    }

    @Test fun observedLegJitterIsReducedDuringNormalFullBodyPlayback() {
        // Keep this jitter visible in the image so the earlier depth-only pass leaves it for the rig.
        val source = visibleLegTrajectory(depth = { n -> if (n % 2 == 0) .04 else -.04 }, screenDepthScale = 3.5)
        assertFalse(source.neutralLowerBody)
        val planner = StableRigPlanner(model, source)
        val raw = StableRigPlanner(model, source, enabled = false)
        val times = (12L..48L).map(StableRigPlanner::time)
        fun steps(p: StableRigPlanner) = times.map { global(p.sampleAt(it).result, "LeftShin") }.zipWithNext(::angle).average()
        val before = steps(raw)
        val after = steps(planner)
        assertTrue(before > .5, "The generated movement must reach the avatar")
        assertTrue(after < before * .7, "Observed shin oscillation should be reduced, was $before → $after degrees per step")
    }

    @Test fun fastVisibleLegSwingKeepsItsTravelAndSourceFrames() {
        val source = visibleLegTrajectory(depth = { n -> -Math.toRadians((n - 15) * 4.0) }, hideAt = 51)
        val planner = StableRigPlanner(model, source)
        val raw = StableRigPlanner(model, source, enabled = false)
        val times = (18L..42L).map(StableRigPlanner::time)
        val measured = times.map(source::frameAt)
        val before = times.map { global(raw.sampleAt(it).result, "LeftShin") }
        val after = times.map { global(planner.sampleAt(it).result, "LeftShin") }
        val travel = angle(before.first(), before.last())
        assertTrue(travel > 80.0)
        assertEquals(travel, angle(after.first(), after.last()), 3.0)
        assertTrue(before.zip(after).maxOf { (a, b) -> angle(a, b) } < 3.0)
        assertEquals(measured, times.map(source::frameAt))
        assertNull(source.frameAt(StableRigPlanner.time(51))?.landmarks)
    }

    @Test fun unnaturalWristFoldIsLimitedWhileWholeBodyOrientationAndBindLengthsArePreserved() {
        fun source(inverted: Boolean): MotionTimeline {
            val wrist = Vec3(.44,.06,.02)
            val positions = mapOf(11 to Vec3(.18,.45,0.0), 12 to Vec3(-.18,.45,0.0),
                23 to Vec3(.12,0.0,0.0), 24 to Vec3(-.12,0.0,0.0),
                13 to Vec3(.35,.27,0.0), 15 to wrist,
                17 to (wrist + Vec3(-.021,.049,-.018)), 19 to (wrist + Vec3(-.014,.052,.008)))
            val world = List(33) { id ->
                val p = positions[id] ?: return@List MotionLandmark(0.0,0.0,0.0,.1)
                MotionLandmark(p.x, if (inverted) p.y else -p.y, if (inverted) p.z else -p.z, .99)
            }
            val frames = (0..10).map { n ->
                MotionFrame(n * 33_333L, world, world.map { it.copy(x = .5 + it.x * .4, y = .5 + it.y * .4, z = 0.0) })
            }
            return syntheticTimeline("wrist-fold", 333_334, frames)
        }
        fun direction(result: AthleteRetarget.Result, name: String): Vec3 =
            RigTransform.read(global(result,name)).rotation.world(model.rest.getValue("LeftHand")).normalized()!!
        for (inverted in listOf(false,true)) {
            val timeline = source(inverted)
            val time = 166_665L
            val raw = StableRigPlanner(model,timeline,enabled=false).sampleAt(time).result
            val fixed = StableRigPlanner(model,timeline).sampleAt(time).result
            fun bend(result: AthleteRetarget.Result) = Math.toDegrees(acos(
                direction(result,"LeftForearm").dot(direction(result,"LeftHand")).coerceIn(-1.0,1.0)))
            assertTrue(bend(raw) > 145.0)
            assertTrue(bend(fixed) <= 96.0, "Extreme wrist fold remains at ${bend(fixed)} degrees")
            assertContentEquals(raw.transforms.getValue("Hips"),fixed.transforms.getValue("Hips"))
            for (name in raw.transforms.keys) {
                assertContentEquals(raw.transforms.getValue(name).copyOfRange(12,15),fixed.transforms.getValue(name).copyOfRange(12,15))
            }
        }
    }

    @Test fun actualWholeClipAndTerminalGuideAreTemporallyCoherentWithoutHidingFrames() {
        val data=privateMotionReplay();val source=MotionTimeline(data);val planner=StableRigPlanner(model,source)
        val results=data.frames.map { planner.sampleAt(it.timestampUs) }
        assertEquals(435,results.size)
        val fore=results.map { global(it.result,"LeftForearm") }
        val steps=fore.zipWithNext(::angle)
        assertTrue(steps.max()<40,"Whole clip forearm step remains too large: ${steps.max()}")
        val tail=steps.filterIndexed { i,_->data.frames[i+1].timestampUs>=7_180_000 }
        assertTrue(tail.max()<35,"Uncertain guide must not relocate its terminal snap")
        val index=data.frames.indexOfFirst { it.timestampUs==3_634_288L }
        assertTrue(steps[index-1]<15 && steps[index]<15,"Corroborated isolated rig snap must be regularized")
        for((i,f) in data.frames.withIndex()) assertEquals(f,source.frameAt(f.timestampUs))
    }

    @Test fun actualRightHandDepthOscillationIsReducedWhileImageWristStaysSteady() {
        val data = privateMotionReplay()
        val source = MotionTimeline(data)
        val planner = StableRigPlanner(model, source)
        val times = listOf(5_131_755L, 5_148_577L, 5_165_411L, 5_182_233L)
        val raw = times.map { source.frameAt(it)!! }
        val depth = raw.map { it.landmarks!![16].z - it.landmarks!![12].z }
        val imageWrist = raw.map { it.imageLandmarks!![16] }
        val depthSteps = depth.zipWithNext { a, b -> b - a }
        assertTrue(depthSteps[0] < -.1 && depthSteps[1] > .1 && depthSteps[2] < -.1)
        assertTrue(imageWrist.zipWithNext { a, b -> hypot(a.x - b.x, a.y - b.y) }.max() < .018)

        val palm = times.map { time ->
            val matrix = global(planner.sampleAt(time).result, "RightHand")
            Vec3(matrix[12].toDouble(), matrix[13].toDouble(), matrix[14].toDouble())
        }
        val residual = (1..2).maxOf { i ->
            val t = (times[i] - times[i - 1]).toDouble() / (times[i + 1] - times[i - 1])
            (palm[i] - (palm[i - 1] * (1 - t) + palm[i + 1] * t)).length()
        }
        val largestStep = palm.zipWithNext { a, b -> (a - b).length() }.max()
        println("Right hand unsupported depth oscillation: residual=${residual * 1000}mm step=${largestStep * 1000}mm")
        assertTrue(residual < .065, "The neighboring frame depth reversal still shifts the palm ${residual * 1000}mm")
        assertTrue(largestStep < .1, "The same section still moves the palm ${largestStep * 1000}mm in one frame")
        assertEquals(raw, times.map(source::frameAt))
    }

    @Test fun aCoherentDepthOnlyArmSwingKeepsItsRotationWithAStationaryScreenWrist() {
        val frames = (0..60).map { n ->
            val a = Math.toRadians((n - 30) * 2.0)
            val elbow = Vec3(.34, -.27, 0.0)
            val wrist = elbow + Vec3(.24 * cos(a), 0.0, .24 * sin(a))
            val points = List(33) { id ->
                val p = when (id) {
                    11 -> Vec3(-.18, -.45, 0.0)
                    12 -> Vec3(.18, -.45, 0.0)
                    23 -> Vec3(-.12, 0.0, 0.0)
                    24 -> Vec3(.12, 0.0, 0.0)
                    14 -> elbow
                    16 -> wrist
                    18, 20, 22 -> wrist + Vec3(.03 * cos(a), 0.0, .03 * sin(a))
                    else -> Vec3(-.2, -.2, .02)
                }
                MotionLandmark(p.x, p.y, p.z, .95)
            }
            val image = points.mapIndexed { id, point ->
                val x = when (id) { 16 -> .58; 18, 20, 22 -> .61; else -> point.x }
                point.copy(x = .5 + x * .4, y = .5 + point.y * .4, z = 0.0)
            }
            MotionFrame(n * 1_000_000L / 60, points, image)
        }
        val source = syntheticTimeline("coherent-depth-arm-swing", 1_000_000, frames)
        val planner = StableRigPlanner(model, source)
        val byTime = frames.subList(12, 49).map { frame ->
            val us = frame.timestampUs
            val baseline = model.retarget.evaluate(source.viewerPoseAt(us).avatar)
            val stable = planner.sampleAt(us)
            val prior = global(baseline, "RightForearm")
            val adjusted = global(stable.result, "RightForearm")
            assertTrue(angle(prior, adjusted) < 2.4)
            prior to adjusted
        }
        val originalTravel = angle(byTime.first().first, byTime.last().first)
        val correctedTravel = angle(byTime.first().second, byTime.last().second)
        assertTrue(originalTravel > 55.0)
        assertEquals(originalTravel, correctedTravel, 3.0)
    }
    @Test fun nativeThirtyHzAmbiguousArmStepIsProtectedAfterPlannerResampling() {
        fun run(peak:Double):Pair<RigRotation,StableRigSample> {
            val frames=(0..60).map { n ->
                val a=Math.toRadians(if(n==30)peak else 0.0)
                val wrist=Vec3(-.35+.23*cos(a),-.25+.23*sin(a),0.0)
                val points=List(33) { id ->
                    val p=when(id) {
                        11->Vec3(-.18,-.45,0.0);12->Vec3(.18,-.45,0.0)
                        23->Vec3(-.12,0.0,0.0);24->Vec3(.12,0.0,0.0)
                        13->Vec3(-.35,-.25,0.0);15->wrist
                        17,19,21->wrist+Vec3(.04*cos(a),.04*sin(a),0.0)
                        else->Vec3(.2,-.2,.02)
                    }
                    MotionLandmark(p.x,p.y,p.z,if(id in listOf(13,15,17,19,21)).3 else .95)
                }
                MotionFrame(n*1_000_000L/30,points,points.map { it.copy(x=.5+it.x*.4,y=.5+it.y*.4,z=0.0) })
            }
            val timeline=MotionTimeline(MotionPreview(captureId="7911d026-2942-48cd-bf8b-f28b17b42d1e",sourceSha256="a".repeat(64),modelId="native-pi-synthetic",modelSha256="b".repeat(64),durationUs=2_000_000,frames=frames))
            val source=object:MotionFrameSource by timeline {
                override fun displaySampleAt(positionUs:Long)=timeline.displaySampleAt(positionUs)?.copy(recoveredJoints=setOf(13,15,17,19,21))
            }
            val base=model.retarget.evaluate(source.viewerPoseAt(1_000_000).avatar)
            val prepared=StableRigPlanner(model,source).sampleAt(1_000_000)
            return RigRotation.fromMatrix(global(base,"LeftForearm")) to prepared
        }
        val (rawA,a)=run(179.9);val (rawB,b)=run(180.1)
        val outA=RigRotation.fromMatrix(global(a.result,"LeftForearm"));val outB=RigRotation.fromMatrix(global(b.result,"LeftForearm"))
        println("plannerNativePi rawDiff=${Math.toDegrees(rawA.distance(rawB))} outputDiff=${Math.toDegrees(outA.distance(outB))} addedA=${Math.toDegrees(rawA.distance(outA))} addedB=${Math.toDegrees(rawB.distance(outB))}")
        assertTrue(rawA.distance(outA)<1e-5 && rawB.distance(outB)<1e-5,"Native ambiguity must survive fixed-grid fitting and final interpolation")
        assertTrue(outA.distance(outB)<Math.toRadians(1.0))
    }

    @Test fun cacheEvictionAndReverseSeeksReturnTheSamePreparedRigAtMissingAndObservedTimes() {
        val data=privateMotionReplay();val forward=StableRigPlanner(model,MotionTimeline(data))
        val reverse=StableRigPlanner(model,MotionTimeline(data))
        val indices=(data.frames.indices.filter { it%17==0 }+data.frames.indices.filter { data.frames[it].landmarks==null }).distinct().sorted()
        val expected=indices.associateWith { forward.sampleAt(data.frames[it].timestampUs) }
        for(i in indices.reversed()) {
            val a=expected.getValue(i);val b=reverse.sampleAt(data.frames[i].timestampUs)
            assertEquals(a.correctionDegrees,b.correctionDegrees)
            assertEquals(a.sourceInferred,b.sourceInferred)
            for(name in a.result.transforms.keys)assertContentEquals(a.result.transforms[name],b.result.transforms[name],"Seek order changed $i $name")
            assertContentEquals(a.result.correctives,b.result.correctives)
        }
        for(p in listOf(forward,reverse)) {
            val stats=p.statistics()
            assertTrue(stats.getValue("rawCacheSize")<=128 && stats.getValue("filteredCacheSize")<=96 && stats.getValue("resultCacheSize")<=96)
            println("deterministicSeek states=${indices.size} stats=$stats")
        }
    }

}
