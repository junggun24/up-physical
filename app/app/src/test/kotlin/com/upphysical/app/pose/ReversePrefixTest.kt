package com.upphysical.app.pose

import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionPreview
import com.upphysical.motion.MotionLandmark
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class ReversePrefixTest {
    @Test fun highFrameRatePrefixKeepsEveryPresentationTimeAndBoundsPublishedChunks() = runBlocking {
        val directory = Files.createTempDirectory("reverse-high-fps").toFile()
        try {
            val selected = PersonTarget(4_000_000, .2f, .1f, .6f, .8f, 0x101010, 0x181818)
            val times = (0L until 960).map { it * 1_000_000 / 240 }
            val prefix = ReversePrefix(directory)
            prefix.collect(0, selected, scan = { window ->
                times.filter { it in window.startUs until window.endUs!! }.map { CandidateFrame(it, emptyList(), 0) }
            }, onProgress = {})
            val chunks = mutableListOf<List<MotionFrame>>()
            prefix.emit(0, selected.anchorUs, null) { chunks.add(it) }
            assertEquals(listOf(600, 360), chunks.map { it.size })
            assertEquals(times, chunks.flatten().map { it.timestampUs })
            val remaining = mutableListOf<MotionFrame>()
            prefix.emit(0, selected.anchorUs, times[599]) { remaining.addAll(it) }
            assertEquals(times.drop(600), remaining.map { it.timestampUs })
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun measuredUpperBodyContinuesBeforeTheFirstSelectedSmallTorso() = runBlocking {
        val dir = Files.createTempDirectory("reverse-occluded").toFile()
        try {
            val selected = PersonTarget(500_000,.44f,.22f,.56f,.44f,0x101010,0x181818,PersonTorso(.50f,.33f,.079f,.14f))
            fun candidate(at: Long, x: Double, occluded: Boolean): CandidateFrame {
                val pose = List(33) { joint ->
                    val px = x + when (joint) { 11 -> .018; 12 -> -.018; else -> 0.0 }
                    val y = if (joint == 0) .25 else if (joint in 11..12) .29 else .35
                    MotionLandmark(px,y,0.0,.94)
                }
                val person = if (occluded) selected.copy(anchorUs=at,upperColor=0xeee0d0,lowerColor=0xa0a080,
                    torso=PersonTorso(x.toFloat(),.34f,.055f,.097f)) else selected.copy(anchorUs=at)
                return CandidateFrame(at,listOf(PoseObservation(person,MotionFrame(at,pose,pose))))
            }
            val prefix = ReversePrefix(dir)
            prefix.collect(0L,selected, scan = {
                listOf(candidate(100_000,.50,true),candidate(440_000,.49,true),
                    candidate(460_000,.495,true),candidate(480_000,.50,false))
            }, onProgress = {})
            val emitted = mutableListOf<MotionFrame>()
            prefix.emit(0,selected.anchorUs,null,emitted::addAll)
            assertEquals(listOf(false,true,true,true),emitted.map { it.landmarks!=null })
        } finally { dir.deleteRecursively() }
    }

    private val range = MotionRange(1_000_000, 20_000_000)
    private val anchor = PersonTarget(9_000_000, .46f, .15f, .60f, .86f, 0xcc3030, 0x202020)

    @Test fun earlierTimesFollowThePersonBackwardsAcrossWindowsAndCommitChronologically() = runBlocking {
        val dir = Files.createTempDirectory("reverse").toFile()
        try {
            val scans = mutableListOf<Long>()
            val frames = mutableListOf<MotionFrame>()
            suspend fun scan(window: MotionRange): List<CandidateFrame> {
                scans.add(window.startUs)
                return (window.startUs until window.endUs!! step 100_000).map { us ->
                    val dx = (us - anchor.anchorUs) / 1_000_000f * .025f
                    val chosen = anchor.copy(anchorUs = us, left = anchor.left + dx, right = anchor.right + dx)
                    val wrong = chosen.copy(upperColor = 0x3040c8)
                    fun observation(candidate: PersonTarget, identity: Double) = PoseObservation(candidate,
                        MotionFrame(us, List(33) { MotionLandmark(identity, 0.0, 0.0, 1.0) }))
                    val observations = listOf(observation(wrong, -1.0), observation(chosen, 1.0))
                    CandidateFrame(us, if (us % 200_000L == 0L) observations.reversed() else observations)
                }
            }
            val prefix = ReversePrefix(dir)
            var interrupted = true
            assertFailsWith<IllegalStateException> {
                prefix.collect(range.startUs, anchor, scan = { window ->
                    if (scans.size == 1 && interrupted) error("simulated interruption")
                    scan(window)
                }, onProgress = {})
            }
            interrupted = false
            prefix.collect(range.startUs, anchor, ::scan) {}
            assertEquals(scans.distinct().sortedDescending(), scans)
            prefix.emit(range.startUs, anchor.anchorUs, null) { frames.addAll(it) }
            assertEquals((0L until anchor.anchorUs - range.startUs step 100_000L).toList(), frames.map { it.timestampUs })
            assertTrue(frames.all { it.landmarks!!.first().x == 1.0 })
            val after = mutableListOf<MotionFrame>()
            prefix.emit(range.startUs, anchor.anchorUs, 5_000_000) { after.addAll(it) }
            assertEquals(frames.filter { it.timestampUs > 5_000_000 }, after)
        } finally { dir.deleteRecursively() }
    }
    @Test fun aRejectedMeasuredFrameIsReconnectedBeforeTheReverseWindowIsPublished() = runBlocking {
        val dir = Files.createTempDirectory("reverse-bracket").toFile()
        try {
            val selected = anchor.copy(torso = PersonTorso(.53f, .48f, .15f, .23f))
            val at = selected.anchorUs - 66_000
            fun observation(us: Long, rejected: Boolean = false): PoseObservation {
                var candidate = selected.copy(anchorUs = us)
                if (rejected) candidate = candidate.copy(top = .38f, bottom = .62f,
                    torso = candidate.torso!!.copy(spanY = .31f))
                val image = List(33) { MotionLandmark(.49 + (it % 2) * .06, .23 + it * .015, 0.0, .98) }
                val world = image.map { it.copy(z = if (rejected) .2 else .1) }
                return PoseObservation(candidate, MotionFrame(us, world, image))
            }
            val lost = observation(at, rejected = true)
            val rejectedByTracker = PersonTracker(selected, backwards = true)
            val later = observation(at + 33_000)
            assertEquals(0, rejectedByTracker.choose(later.target.anchorUs, listOf(later.target)))
            assertNull(rejectedByTracker.choose(at, listOf(lost.target)))

            val prefix = ReversePrefix(dir)
            val earlier = observation(at - 33_000)
            val start = earlier.target.anchorUs
            prefix.collect(start, selected, scan = {
                listOf(earlier, lost, later).map { CandidateFrame(it.target.anchorUs, listOf(it)) }
            }, onProgress = {})
            val frames = mutableListOf<MotionFrame>()
            prefix.emit(start, selected.anchorUs, null) { frames.addAll(it) }
            assertEquals(listOf(0L, 33_000L, 66_000L), frames.map { it.timestampUs })
            assertEquals(.2, frames[1].landmarks!!.first().z)
        } finally { dir.deleteRecursively() }
    }

    @Test fun interiorAnchorResumesPrefixOnlyAndForwardCheckpointsInSameGeneration() = runBlocking {
        val dir = Files.createTempDirectory("reverse-store").toFile()
        val id = "11111111-1111-4111-8111-111111111111"
        val work = MotionWork("a".repeat(64), SELECTED_POSE_MODEL_ID, POSE_MODEL_SHA256, range, anchor)
        fun preview(frames: List<MotionFrame>) = MotionPreview(captureId = id, sourceSha256 = work.sourceSha256,
            modelId = work.modelId, modelSha256 = work.modelSha256, durationUs = range.endUs!! - range.startUs, frames = frames)
        try {
            val store = MotionArtifactStore(dir)
            val writer = store.resumeWriter(id, work)
            writer.reversePrefix.collect(range.startUs, anchor, scan = { window ->
                listOf(CandidateFrame(window.endUs!! - 100_000, emptyList()))
            }, onProgress = {})
            writer.pause()
            val prefixOnly = store.resumeWriter(id, work)
            assertNull(prefixOnly.resumeAfterUs)
            prefixOnly.reversePrefix.collect(range.startUs, anchor, scan = { error("committed window was rescanned") }, onProgress = {})
            prefixOnly.reversePrefix.emit(range.startUs, anchor.anchorUs, null) { frames ->
                prefixOnly.append(preview(frames), TrackerCheckpoint(anchor))
            }
            prefixOnly.pause()
            val continued = store.resumeWriter(id, work)
            assertEquals(7_900_000L, continued.resumeAfterUs)
            assertEquals(TrackerCheckpoint(anchor), continued.trackerCheckpoint)
            val atAnchor = MotionFrame(anchor.anchorUs - range.startUs, List(33) { MotionLandmark(0.0, 0.0, 0.0, 1.0) })
            continued.append(preview(listOf(atAnchor)), TrackerCheckpoint(anchor))
            val prepared = continued.finish(range.endUs!! - range.startUs)
            store.publish(prepared)
            assertFalse(prepared.directory.listFiles()!!.any { it.name.startsWith("prefix-") })
            assertEquals(range, store.completedRange(id))
            assertEquals(anchor, store.completedTarget(id))
            assertEquals(TrackingCoverage(1, 3), store.completedCoverage(id))
        } finally { dir.deleteRecursively() }
    }

}
