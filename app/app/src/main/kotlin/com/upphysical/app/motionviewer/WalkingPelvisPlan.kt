package com.upphysical.app.motionviewer

import com.upphysical.motion.Vec3

internal data class PelvisHeightSample(val us: Long, val y: Double)

private const val MAX_HEIGHT_WITNESS_GAP_US = 80_000L
private const val WALKING_PELVIS_SPEED_MPS = .30
private const val MAX_PELVIS_LOWERING_M = .065

/** Bound the approach to a reachable root height, including across floor/walk transitions. */
internal class WalkingPelvisPlan(samples: List<PelvisHeightSample>) {
    private val heights = samples.map { it.y }.toDoubleArray()
    private val times = samples.map { it.us }.toLongArray()

    init {
        for (i in 1 until heights.size) {
            val gap = times[i] - times[i - 1]
            if (gap in 1..MAX_HEIGHT_WITNESS_GAP_US) {
                heights[i] = minOf(heights[i], heights[i - 1] + WALKING_PELVIS_SPEED_MPS * gap * 1e-6)
            }
        }
        for (i in heights.lastIndex - 1 downTo 0) {
            val gap = times[i + 1] - times[i]
            if (gap in 1..MAX_HEIGHT_WITNESS_GAP_US) {
                heights[i] = minOf(heights[i], heights[i + 1] + WALKING_PELVIS_SPEED_MPS * gap * 1e-6)
            }
        }
        for (i in heights.indices) heights[i] = maxOf(heights[i], samples[i].y - MAX_PELVIS_LOWERING_M)
    }

    fun heightAt(us: Long): Double? {
        val index = times.binarySearch(us)
        if (index >= 0) return heights[index]
        val next = -index - 1
        if (next !in 1..times.lastIndex) return null
        val gap = times[next] - times[next - 1]
        if (gap !in 1..MAX_HEIGHT_WITNESS_GAP_US) return null
        return heights[next - 1] + (heights[next] - heights[next - 1]) * (us - times[next - 1]).toDouble() / gap
    }
}

internal fun LandingRig.lowerPelvisKeepingFeet(
    result: AthleteRetarget.Result, plannedY: Double,
): AthleteRetarget.Result {
    val pelvis = result.transforms["Hips"]?.copyOf() ?: return result
    val displacement = (plannedY - pelvis[13]).coerceIn(-MAX_PELVIS_LOWERING_M, 0.0)
    if (displacement >= -1e-6) return result
    val shift = Vec3(0.0, displacement, 0.0)
    val transforms = result.transforms.toMutableMap()
    for (side in listOf("Left", "Right")) {
        val leg = LandingChain.from(result.transforms, side) ?: return result
        val direction = leg.foot.position - leg.thigh.position - shift
        if (!aimWalkingLeg(transforms, leg, side, direction)) return result
    }
    pelvis[13] += displacement.toFloat()
    transforms["Hips"] = pelvis
    return result.copy(transforms = transforms)
}
