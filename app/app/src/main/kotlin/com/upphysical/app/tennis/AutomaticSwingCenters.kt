package com.upphysical.app.tennis

import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionLandmark
import com.upphysical.motion.Vec3

internal fun isTennisActivity(sport: String): Boolean =
    sport.trim().lowercase().replace(" ", "") in setOf("테니스", "tennis", "미지정", "일반운동", "운동", "")

private data class SwingPeak(val us: Long, val speed: Double)
private const val MAX_PROBES = 4
private const val SECTION_US = 4_000_000L
private const val MAX_SECTIONS = 32

/** Rank sustained motion of the selected athlete's wrist relative to their moving shoulder.
 * World-space points are used to nominate times only; equipment and contact need image evidence.
 * Long recordings are sampled in evenly spaced sections rather than allocating a full-clip frame list.
 */
internal fun automaticSwingCenters(source: MotionFrameSource, checkActive: () -> Unit = {}): List<Long> {
    val duration = source.durationUs
    if (duration <= 0) return emptyList()
    val sections = ((duration - 1) / SECTION_US + 1).coerceAtMost(MAX_SECTIONS.toLong()).toInt()
    val candidates = ArrayList<SwingPeak>()
    for (i in 0 until sections) {
        checkActive()
        val start = when {
            duration <= MAX_SECTIONS * SECTION_US -> i * SECTION_US
            else -> ((duration - SECTION_US) * (i.toDouble() / (sections - 1))).toLong()
        }
        val end = minOf(duration, start + SECTION_US)
        // Include neighbours for derivatives and the averaging window at section boundaries.
        var previous = (start - 240_000L).coerceAtLeast(0L) - 1
        val frames = ArrayList<MotionFrame>()
        while (frames.size < 285) {
            val next = source.nextRecordedUs(previous, minOf(duration, end + 240_000L)) ?: break
            check(next > previous)
            source.frameAt(next)?.takeIf { it.timestampUs == next }?.let(frames::add)
            previous = next
        }
        val left = handSpeeds(frames, 15, 11)
        val right = handSpeeds(frames, 16, 12)
        for (j in frames.indices) {
            val center = frames[j].timestampUs
            if (center !in start..end || frames[j].imageLandmarks == null) continue
            var leftTotal = 0.0
            var rightTotal = 0.0
            // At most 15 measured poses at 60 Hz in this window. Ignore isolated jitter.
            var k = j
            while (k > 0 && center - frames[k-1].timestampUs <= 120_000) k--
            while (k < frames.size && frames[k].timestampUs - center <= 120_000) {
                leftTotal += left[k]
                rightTotal += right[k]
                k++
            }
            val average = maxOf(leftTotal, rightTotal) / 240_000.0
            if (average >= .55) candidates.add(SwingPeak(center, average))
        }
    }
    val chosen = ArrayList<Long>(MAX_PROBES)
    for (peak in candidates.sortedByDescending { it.speed }) {
        if (chosen.none { kotlin.math.abs(it - peak.us) < 350_000 }) chosen.add(peak.us)
        if (chosen.size == MAX_PROBES) break
    }
    return chosen
}

private fun List<MotionLandmark>.relativeHand(wrist: Int, shoulder: Int): Vec3? {
    val a = this[wrist]
    val b = this[shoulder]
    if (minOf(a.visibility, b.visibility) < .58) return null
    return Vec3(a.x - b.x, a.y - b.y, a.z - b.z)
}

private fun handSpeeds(frames: List<MotionFrame>, wrist: Int, shoulder: Int): DoubleArray {
    val samples = frames.map { it.landmarks?.relativeHand(wrist, shoulder) }
    val result = DoubleArray(frames.size)
    for (i in 2 until frames.size-2) {
        val before = samples[i-2] ?: continue
        val after = samples[i+2] ?: continue
        val center = samples[i] ?: continue
        val interval = frames[i+2].timestampUs - frames[i-2].timestampUs
        if (interval !in 1..280_000L) continue
        val step = (frames[i+1].timestampUs - frames[i-1].timestampUs) * .5
        val extension = (center.length() / .5).coerceAtMost(1.0)
        result[i] = (after - before).length() * 1_000_000 / interval * extension * extension * step
    }
    return result
}
