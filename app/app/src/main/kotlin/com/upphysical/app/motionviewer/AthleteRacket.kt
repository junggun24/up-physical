package com.upphysical.app.motionviewer

import com.upphysical.app.tennis.RacketPlayback
import com.upphysical.app.tennis.RacketPlaybackMode
import com.upphysical.app.tennis.RacketPresentation
import com.upphysical.motion.Vec3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** The 2D evidence and the hand-relative display pose share one palm attachment. */
internal data class AthleteRacketDirection(
    val wristIndex: Int,
    val x: Float,
    val y: Float,
    val handWeight: Float = 0f,
    val handRelative: Boolean = false,
) {
    companion object {
        fun fromImage(wristIndex: Int, gripX: Float, gripY: Float, headX: Float, headY: Float,
                      width: Int, height: Int): AthleteRacketDirection? {
            if (wristIndex !in 15..16 || width <= 0 || height <= 0) return null
            val dx = (headX - gripX) * width
            val dy = (gripY - headY) * height
            val length = kotlin.math.hypot(dx, dy)
            if (!length.isFinite() || length < 1f) return null
            return AthleteRacketDirection(wristIndex, dx / length, dy / length)
        }
    }

    /** Asset shaft is local +Y. The grip anchor is 75 mm from a butt at local y=-70 mm. */
    fun transform(local: Map<String, FloatArray>): FloatArray? {
        val side = if (wristIndex == 16) "Right" else "Left"
        // Center of high-weight palm vertices 6–8 cm from the bind wrist; mirrored left hand.
        val sideSign = if (wristIndex == 16) -1.0 else 1.0
        var point = Vec3(sideSign*.0046,-.0311,.0510)
        var grip = if (handWeight > 0f || handRelative) Basis.identity.aim(Basis.identity.y,Vec3(sideSign*.23,.96,.16)) else null
        for (joint in listOf(side+"Hand", side+"Forearm", side+"UpperArm", side+"Clavicle", "Chest", "Hips")) {
            val m = local[joint] ?: return null
            fun rotate(p: Vec3) = Vec3(m[0]*p.x + m[4]*p.y + m[8]*p.z,
                m[1]*p.x + m[5]*p.y + m[9]*p.z,m[2]*p.x + m[6]*p.y + m[10]*p.z)
            point = rotate(point) + Vec3(m[12].toDouble(),m[13].toDouble(),m[14].toDouble())
            grip = grip?.let { Basis(rotate(it.x),rotate(it.y),rotate(it.z)) }
        }
        val image = Basis(Vec3(y.toDouble(),-x.toDouble(),0.0),Vec3(x.toDouble(),y.toDouble(),0.0),Basis.identity.z)
        val shaft = when {
            grip == null -> image
            handRelative -> grip
            else -> {
                // The evidence supplies a stable heading even when the wrist turns over.
                // Use bounded tilt from the actual hand instead of a shortest-arc rotation
                // toward it, which can instantaneously reverse direction near 180 degrees.
                val yaw = -grip.y.dot(image.x)*Math.toRadians(56.0)*handWeight
                val turned = image.rotate(image.z,yaw)
                turned.rotate(turned.x,grip.y.z*Math.toRadians(40.0)*handWeight)
            }
        }
        return shaft.matrix(point-shaft.y*.005)
    }
}


internal data class DisplayedRacket(val direction: AthleteRacketDirection, val mode: RacketPlaybackMode)

/** Automatic shot review also probes generic videos. Only tennis or racket evidence adds a prop. */
internal fun shouldDisplayRacket(sport: String?, hasObservations: Boolean): Boolean =
    hasObservations || sport?.trim()?.lowercase() in setOf("테니스", "tennis")

/** Both normal playback and the GPU comparison use this display decision at the same pose PTS. */
internal fun ViewerPose.displayedRacket(
    positionUs: Long, playback: RacketPlayback?, observedOnly: Boolean = false,
    showEstimated: Boolean = playback?.hasObservations == true,
): DisplayedRacket? {
    if (observedOnly || !showEstimated || avatar.torso == null) return null
    // A held body and its racket evaluate at the same timestamp. A missing sidecar still
    // permits an explicitly labeled prop whose shaft is carried by the rendered hand.
    val presentation = try { playback?.presentation(referenceUs ?: positionUs) }
        catch (_: java.io.IOException) { null }
        catch (_: IllegalArgumentException) { null }
        catch (_: IllegalStateException) { null }
    val display = presentation ?: RacketPresentation(wristIndex = 16)
    val angle = display.angle ?: -PI/2
    val estimatedBody = referenceUs != null || (sample?.inferred == true && display.mode != RacketPlaybackMode.HandCoupled)
    return DisplayedRacket(
        AthleteRacketDirection(display.wristIndex,cos(angle).toFloat(),-sin(angle).toFloat(),display.handWeight,display.angle == null),
        if (estimatedBody) RacketPlaybackMode.Estimated else display.mode,
    )
}
