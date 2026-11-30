package com.upphysical.app.motionviewer

import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.Vec3
import com.upphysical.motion.compatibleTorso
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Prepare the expensive pose at 60 Hz. Use the same rational grid across long clips. */
internal object AvatarPoseGrid {
    fun time(tick: Long): Long = tick / 60 * 1_000_000 + tick % 60 * 1_000_000 / 60

    fun tickAtOrBefore(us: Long): Long = us / 1_000_000 * 60 + ((us % 1_000_000 + 1) * 60 - 1) / 1_000_000

    fun next(us: Long, durationUs: Long): Long {
        return time(tickAtOrBefore(us) + 1).coerceAtMost(durationUs)
    }
}

internal fun shouldPresentAvatarFrame(previousUs: Long, requestedUs: Long, durationUs: Long): Boolean =
    requestedUs in 0..durationUs && requestedUs > previousUs

internal data class AvatarPoseKey(
    val us: Long,
    val display: ViewerPose,
    val status: DisplayStatus,
    val rig: AthleteRetarget.Result,
    val racket: DisplayedRacket?,
)

internal data class AvatarPresentation(
    val key: AvatarPoseKey,
    val rig: AthleteRetarget.Result = key.rig,
    val racket: AthleteRacketDirection? = key.racket?.direction,
    val poseUs: Long = key.us,
    val interpolated: Boolean = false,
)

/** Prepared on IO with exact endpoint rigs. Sampling can only interpolate within this interval. */
internal class AvatarPoseSegment private constructor(
    val left: AvatarPoseKey,
    val right: AvatarPoseKey,
    private val bones: Map<String, BoneBlend>?,
    private val racketBlend: RacketBlend?,
) {
    fun sample(us: Long): AvatarPresentation {
        if (us >= right.us) return AvatarPresentation(right)
        if (us <= left.us || bones == null) return AvatarPresentation(left)
        val fraction = (us - left.us).toDouble() / (right.us - left.us)
        val transforms = bones.mapValues { (_, bone) -> bone.at(fraction) }
        val morph = FloatArray(left.rig.correctives.size) { i ->
            mix(left.rig.correctives[i], right.rig.correctives[i], fraction)
        }
        return AvatarPresentation(left, AthleteRetarget.Result(transforms, morph), racketBlend?.at(fraction), us, true)
    }

    companion object {
        fun prepare(left: AvatarPoseKey, right: AvatarPoseKey, source: MotionFrameSource): AvatarPoseSegment {
            val a = left.display.sample
            val b = right.display.sample
            val racketA = left.racket?.direction
            val racketB = right.racket?.direction
            if (right.us - left.us !in 1..16_667L || left.display.referenceUs != null || right.display.referenceUs != null ||
                a == null || b == null || a.inferred != b.inferred || !compatibleTorso(a.frame, b.frame) ||
                left.rig.transforms.isEmpty() || left.rig.transforms.keys != right.rig.transforms.keys ||
                left.rig.correctives.size != right.rig.correctives.size ||
                racketA?.wristIndex != racketB?.wristIndex || racketA?.handRelative != racketB?.handRelative ||
                !continuousBetween(source, left.us, right.us, leftFrame = a.frame, rightFrame = b.frame)) {
                return AvatarPoseSegment(left, right, null, null)
            }
            val bones = left.rig.transforms.mapValues { (name, from) ->
                BoneBlend(from, right.rig.transforms.getValue(name))
            }
            val racket = if (racketA != null && racketB != null) RacketBlend(racketA, racketB) else null
            return AvatarPoseSegment(left, right, bones, racket)
        }

        private fun continuousBetween(
            source: MotionFrameSource, fromUs: Long, toUs: Long,
            leftFrame: MotionFrame, rightFrame: MotionFrame,
        ): Boolean {
            var previousUs = fromUs
            var previous = leftFrame
            // Respect any explicitly stored gap or cut within a grid interval. Limit
            // the number of archive reads even for malformed or unusually dense sources.
            repeat(4) {
                val next = source.nextRecordedUs(previousUs, toUs - 1) ?: return compatibleTorso(previous, rightFrame)
                if (next <= previousUs || next >= toUs) return false
                val frame = source.frameAt(next) ?: return false
                if (frame.timestampUs != next || !compatibleTorso(previous, frame)) return false
                previous = frame
                previousUs = next
            }
            return false
        }
    }
}

private class BoneBlend(private val from: FloatArray, private val to: FloatArray) {
    private val origin = RigRotation.fromMatrix(from)
    private val turn = (origin.inverse() * RigRotation.fromMatrix(to)).log()
    private val support = 1 - rotationEase(Math.toDegrees(turn.length()), 145.0, 175.0)
    private val unchanged = from.contentEquals(to)

    fun at(fraction: Double): FloatArray {
        // A nearly opposite orientation does not tell us the direction of rotation.
        if (unchanged) return from
        val position = Vec3(
            mix(from[12], to[12], fraction).toDouble(),
            mix(from[13], to[13], fraction).toDouble(),
            mix(from[14], to[14], fraction).toDouble(),
        )
        return (origin * RigRotation.exp(turn * (fraction * support))).basis().matrix(position)
    }
}

private class RacketBlend(private val from: AthleteRacketDirection, private val to: AthleteRacketDirection) {
    private val angle = atan2(from.y.toDouble(), from.x.toDouble())
    private val turn = atan2((from.x * to.y - from.y * to.x).toDouble(), (from.x * to.x + from.y * to.y).toDouble())
    private val support = 1 - rotationEase(Math.toDegrees(kotlin.math.abs(turn)), 145.0, 175.0)

    fun at(fraction: Double): AthleteRacketDirection {
        if (from == to) return from
        val direction = angle + fraction * turn * support
        return from.copy(x = cos(direction).toFloat(), y = sin(direction).toFloat(), handWeight = mix(from.handWeight, to.handWeight, fraction))
    }
}

private fun mix(a: Float, b: Float, fraction: Double): Float = (a + (b - a) * fraction).toFloat()
