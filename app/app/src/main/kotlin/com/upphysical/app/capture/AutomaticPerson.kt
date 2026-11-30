package com.upphysical.app.capture

import com.upphysical.app.pose.PersonTarget
import com.upphysical.app.pose.colorDifference
import kotlin.math.hypot
import kotlin.math.min

private fun clothingMatches(a: PersonTarget, b: PersonTarget, corroborated: Boolean = false): Boolean {
    val upper = colorDifference(a.upperColor, b.upperColor)
    val lower = colorDifference(a.lowerColor, b.lowerColor)
    return if (corroborated) upper + lower <= .54f && maxOf(upper, lower) <= .39f
        else upper + lower <= .38f && maxOf(upper, lower) <= .25f
}

private fun continuousPosition(a: PersonTarget, b: PersonTarget): Boolean {
    val first = a.torso.takeIf { b.torso != null }
    val second = b.torso.takeIf { first != null }
    val height = min(first?.spanY ?: a.height, second?.spanY ?: b.height)
    val width = min(first?.spanX ?: a.width, second?.spanX ?: b.width)
    val elapsed = ((b.anchorUs - a.anchorUs) / 1_000_000f).coerceIn(0f, 2.5f)
    val dx = (second?.x ?: b.centerX) - (first?.x ?: a.centerX)
    val dy = (second?.y ?: b.centerY) - (first?.y ?: a.centerY)
    val scale = (second?.spanY ?: b.height) / (first?.spanY ?: a.height)
    return scale in .5f..2f && hypot(dx / (.035f + width * (.8f + 1.6f * elapsed)),
        dy / (.025f + height * (.6f + elapsed))) <= 1f
}

/** Sparse frames provide a starting identity. The full-video tracker still checks every observation. */
internal fun automaticPerson(samples: List<List<PersonTarget>>): PersonTarget? {
    if (samples.any { it.size > 1 }) return null
    val people = samples.mapNotNull { it.singleOrNull() }.distinctBy { it.anchorUs }.sortedBy { it.anchorUs }
    if (people.size < 2) return null
    if (!people.zipWithNext().all { (a, b) -> continuousPosition(a, b) }) return null
    val anchor = people.first()
    if (people.any { person ->
        val scale = if (anchor.torso != null && person.torso != null) person.torso.spanY / anchor.torso.spanY
            else person.height / anchor.height
        scale !in .5f..2f
    }) return null
    if (people.all { clothingMatches(anchor, it) }) return anchor

    // A turn can move the clothing sample from shadow to sun. Require a second
    // independent view matching every observation, and a common appearance across
    // the track. Never bridge an abrupt cut or a frame with competing candidates.
    if (people.size < 4 || people.any { it.torso == null }) return null
    val sizes = people.map { it.torso!!.spanY }
    if (sizes.max() / sizes.min() > 1.55f) return null
    if (people.any { a -> people.none { b -> a !== b && clothingMatches(a, b) } }) return null
    if (!people.zipWithNext().all { (a,b) -> clothingMatches(a,b,corroborated = true) }) return null
    return anchor.takeIf { people.any { a -> people.all { b -> clothingMatches(a,b,corroborated = true) } } }
}

/** Sample extra intermediate positions only when the first three cannot settle the identity. */
internal suspend fun sampleAutomaticPerson(times: List<Long>, load: suspend (Long) -> List<PersonTarget>):
        Pair<PersonTarget?, Map<Long, List<PersonTarget>>> {
    val samples = linkedMapOf<Long,List<PersonTarget>>()
    val probes = times.distinct().take(5)
    for ((index, time) in probes.withIndex()) {
        val people = load(time)
        samples[time] = people
        if (people.size > 1) break
        if (index == 2 || index == probes.lastIndex) {
            val chosen = automaticPerson(samples.values.toList())
            if (chosen != null) return chosen to samples
        }
    }
    return null to samples
}
