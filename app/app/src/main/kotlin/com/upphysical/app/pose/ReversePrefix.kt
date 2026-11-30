package com.upphysical.app.pose

import com.upphysical.motion.MAX_MOTION_CHUNK_FRAMES
import com.upphysical.motion.MAX_POSE_ANALYSIS_FPS
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionJson
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** Candidate data stays in memory for one short window. Only the chosen person's frame may reach disk. */
internal data class PoseObservation(val target: PersonTarget, val pose: MotionFrame, val refined: MotionFrame? = null)
internal data class CandidateFrame(val sourceUs: Long, val people: List<PoseObservation>, val rawCount: Int = people.size,
    val focusedDuplicate: PoseObservation? = null, val focusedTorso: PoseObservation? = null)

/** An opt-in observer for the local instrumentation runner. Production never installs one. */
internal fun interface MatchTrace {
    fun frame(backwards: Boolean, sourceUs: Long, rawCount: Int, candidates: List<PersonTarget>, selected: Int?, before: TrackerCheckpoint)
    fun focusedRecovery(sourceUs: Long, primaryCount: Int) {}
    fun bracketedRecovery(sourceUs: Long) {}
}

@Serializable
private data class SelectedWindow(
    val startUs: Long, val endUs: Long, val checkpoint: TrackerCheckpoint, val frames: List<MotionFrame>,
)

/** An unpublished generation owns these reverse-order files, alongside its ordinary chronological chunks. */
internal class ReversePrefix(private val directory: File, private val trace: MatchTrace? = null) {
    private val windowUs = 4_000_000L
    private fun file(startUs: Long) = File(directory, "prefix-$startUs.json")

    suspend fun collect(startUs: Long, anchor: PersonTarget, scan: suspend (MotionRange) -> List<CandidateFrame>,
        onProgress: suspend (Long) -> Unit) {
        require(startUs in 0..anchor.anchorUs)
        var end = anchor.anchorUs
        var tracker = PersonTracker(anchor, backwards = true)
        while (end > startUs) {
            currentCoroutineContext().ensureActive()
            val start = maxOf(startUs, end - windowUs)
            val saved = file(start)
            if (saved.isFile) {
                val checkpoint = read(start, end).checkpoint
                tracker = PersonTracker(anchor, checkpoint, backwards = true)
            } else {
                val observations = scan(MotionRange(start, end))
                require(observations.size <= 1 + windowUs / MIN_FRAME_STEP_US)
                val bracket = BracketedPoseRecovery(tracker.state,occludedTorso=anchor.needsTorsoOnlyCrop()) { sourceUs ->
                    trace?.bracketedRecovery(sourceUs)
                }
                val complete = observations.asReversed().flatMap { frame ->
                    require(frame.sourceUs in start until end)
                    val candidates = frame.people.map { it.target }
                    val poses = frame.people.map { it.pose.imageLandmarks }
                    val before = tracker.state
                    val index = tracker.choose(frame.sourceUs, candidates, poses)
                    val recovered = frame.focusedDuplicate?.takeIf {
                        index == null && tracker.confirmFocusedDuplicate(before, frame.sourceUs, candidates, poses, it)
                    } ?: frame.focusedTorso?.takeIf {
                        index == null && tracker.corroboratesTorsoOnlyObservation(frame.sourceUs,it)
                    } ?: frame.people.singleOrNull()?.takeIf {
                        index == null && frame.rawCount==1 && tracker.corroboratesTorsoOnlyObservation(frame.sourceUs,it)
                    }
                    if (recovered != null) {
                        trace?.focusedRecovery(frame.sourceUs, frame.rawCount)
                        trace?.frame(true, frame.sourceUs, frame.rawCount, listOf(recovered.target), 0, before)
                    } else trace?.frame(true, frame.sourceUs, frame.rawCount, candidates, index, before)
                    val accepted = recovered ?: index?.let { frame.people[it] }
                    val chosen = accepted?.let { it.refined ?: it.pose } ?: MotionFrame(frame.sourceUs, null)
                    val candidate = frame.people.singleOrNull()?.takeIf {
                        accepted == null && frame.rawCount == 1 && !before.ambiguous && !tracker.state.ambiguous
                    }
                    bracket.offer(PoseBracketFrame(frame.sourceUs, chosen.copy(timestampUs = frame.sourceUs - startUs),
                        selected = accepted, candidate = candidate))
                }
                val frames = extendOccludedPrefix(anchor,complete+bracket.finish(),observations)
                    .asReversed().map { it.frame }
                val window = SelectedWindow(start, end, tracker.state, frames)
                writeMotionJson(saved, MotionJson.encodeToString(window))
            }
            onProgress(anchor.anchorUs - start)
            end = start
        }
    }

    /** Public artifacts and players always receive frames in increasing clip-relative PTS order. */
    suspend fun emit(startUs: Long, anchorUs: Long, resumeAfterUs: Long?, emitChunk: suspend (List<MotionFrame>) -> Unit) {
        var start = startUs
        var last = resumeAfterUs
        while (start < anchorUs) {
            currentCoroutineContext().ensureActive()
            val remainder = (anchorUs - start) % windowUs
            val end = Math.addExact(start, if (remainder == 0L) windowUs else remainder)
            if (last?.let { end - startUs > it } != false) {
                val frames = read(start, end).frames.filter { frame ->
                    require(frame.timestampUs in (start - startUs) until (end - startUs))
                    val keep = last?.let { frame.timestampUs - it >= MIN_FRAME_STEP_US } ?: true
                    if (keep) last = frame.timestampUs
                    keep
                }
                for (chunk in frames.chunked(MAX_MOTION_CHUNK_FRAMES)) emitChunk(chunk)
            }
            start = end
        }
    }

    private fun read(start: Long, end: Long): SelectedWindow {
        val saved = file(start)
        require(saved.canonicalFile.parentFile == directory.canonicalFile && saved.length() in 1..(32L shl 20))
        return MotionJson.decodeFromString<SelectedWindow>(saved.readText()).also {
            require(it.startUs == start && it.endUs == end && it.frames.size <= 1 + windowUs / MIN_FRAME_STEP_US)
        }
    }
}

private const val MIN_FRAME_STEP_US = 1_000_000L / MAX_POSE_ANALYSIS_FPS
