package com.upphysical.app.motionviewer

import com.upphysical.motion.Vec3
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt

private const val MAX_TOE_WITNESS_GAP_US = 205_000L
private const val MAX_STEP_US = 925_000L
private const val SWING_BLEND_US = 200_000L
private const val PLANT_BLEND_US = 65_000L

internal data class WalkingPlant(
    val side: Int,
    val startUs: Long,
    val releaseUs: Long,
    val seenRelease: Boolean,
    val anchorTimes: List<Long>,
    val anchor: Vec3 = Vec3.ZERO,
) {
    fun weightAt(us: Long): Double {
        val approach = maxOf(0L, startUs - PLANT_BLEND_US)
        if (us < approach || us >= releaseUs + SWING_BLEND_US) return 0.0
        val entry = if (startUs == 0L) 1.0
            else rotationEase((us - approach).toDouble(), 0.0, PLANT_BLEND_US.toDouble())
        val exit = 1.0 - rotationEase((us - releaseUs).toDouble(), 0.0, SWING_BLEND_US.toDouble())
        return minOf(entry, exit)
    }

    fun clearanceAt(us: Long): Double =
        if (us < releaseUs || !seenRelease) .002 else
            .012 + .018 * rotationEase((us - releaseUs).toDouble(), 0.0, 55_000.0)
}

private data class ToeWitness(val index: Int, val frame: LandingObservation, val tip: Vec3, val heel: Vec3?)
private data class ToePlateau(
    val side: Int, val witnesses: List<ToeWitness>, val direction: Double, val score: Double,
) {
    val first get() = witnesses.first()
    val last get() = witnesses.last()
    val level = witnesses.map { it.tip.y }.quantile(.5)
}

/** Evidence of walking needs alternating shoes fixed in the image while the pelvis
 * translates. Neighboring support intervals can briefly overlap in walking. */
internal fun walkingPlants(frames: List<LandingObservation>): List<WalkingPlant> {
    if (frames.size < 10) return emptyList()
    fun witnesses(side: Int) = frames.mapIndexed { i, row ->
        val toe = row.toes[side]
        if (row.upright && !row.inverted && toe != null && row.height >= .055)
            ToeWitness(i, row, toe.tip, row.shoe[side]?.get(1)) else null
    }
    val evidence = (0..1).map(::witnesses)
    val plateaus = evidence.flatMapIndexed { side, rows ->
        val candidates = rows.mapNotNull { seed ->
            seed ?: return@mapNotNull null
            val scale = seed.frame.height
            fun nearby(step: Int): List<ToeWitness> = buildList {
                var i = seed.index + step
                var lastUs = seed.frame.us
                while (i in rows.indices && abs(frames[i].us - seed.frame.us) <= MAX_STEP_US &&
                    abs(frames[i].us - lastUs) <= MAX_TOE_WITNESS_GAP_US) {
                    val r = rows[i]
                    if (r != null && r.frame.height / scale in .72..1.38 &&
                        abs(r.tip.x - seed.tip.x) <= .095 * scale && abs(r.tip.y - seed.tip.y) <= .14 * scale) {
                        add(r)
                        lastUs = r.frame.us
                    }
                    i += step
                }
            }
            val nearbyShoes = nearby(-1).asReversed() + seed + nearby(1)
            val centerX = nearbyShoes.map { it.tip.x }.quantile(.5)
            val centerY = nearbyShoes.map { it.tip.y }.quantile(.5)
            val found = nearbyShoes.dropWhile {
                abs(it.tip.x - centerX) > .085 * scale || centerY - it.tip.y > .17 * scale
            }
            if (found.size < 5) return@mapNotNull null
            val a = found.first()
            val b = found.last()
            val span = b.frame.us - a.frame.us
            val count = b.index - a.index + 1
            if (found.size < .55 * count || span !in 270_000L..MAX_STEP_US) return@mapNotNull null
            // Endpoints sometimes swap or jump as a toe is occluded. Compare
            // the body movement over several witnesses at each end of the plant.
            val edgeCount = maxOf(2, found.size / 4)
            val early = found.take(edgeCount)
            val late = found.takeLast(edgeCount)
            val dx = late.map { it.frame.pelvisX }.quantile(.5) - early.map { it.frame.pelvisX }.quantile(.5)
            val dy = late.map { it.frame.pelvisY }.quantile(.5) - early.map { it.frame.pelvisY }.quantile(.5)
            if (abs(dx) < .145 * scale || abs(dy) > .48 * scale) return@mapNotNull null
            ToePlateau(side, found, dx, found.size - .28 * (count - found.size))
        }.sortedByDescending { it.score }
        buildList {
            for (p in candidates) if (none { other: ToePlateau ->
                p.first.frame.us <= other.last.frame.us + 145_000 && other.first.frame.us <= p.last.frame.us + 145_000
            }) add(p)
        }
    }
    val alternating = plateaus.sortedBy { it.first.frame.us }.filter { p ->
        plateaus.any { q ->
            q.side != p.side && q.direction * p.direction > 0.0 &&
                abs(q.first.frame.us - p.first.frame.us) in 280_000L..1_080_000L &&
                maxOf(q.first.frame.us, p.first.frame.us) - minOf(q.last.frame.us, p.last.frame.us) <= 75_000L &&
                abs(q.level - p.level) <= .24 * p.first.frame.height
        }
    }
    if (alternating.size < 3) return emptyList()
    return alternating.mapNotNull { plateau ->
        val first = plateau.first
        val last = plateau.last
        val side = plateau.side
        val scale = plateau.witnesses.map { it.frame.height }.quantile(.5)
        val level = plateau.level
        val x = plateau.witnesses.map { it.tip.x }.quantile(.5)
        val rows = evidence[side]
        // Accept an early release cue only when the toe departs while the heel
        // is already raised, with a second measured observation in the same direction.
        fun leaves(row: ToeWitness): Boolean {
            val heel = row.heel ?: return false
            return row.tip.y - heel.y >= .16 * scale &&
                ((row.tip.x - x) * kotlin.math.sign(plateau.direction) >= .075 * scale ||
                    level - row.tip.y >= .062 * scale)
        }
        val vicinity = (maxOf(first.index + 4, last.index - 3)..minOf(rows.lastIndex - 1, last.index + 2))
        val departure = vicinity.firstNotNullOfOrNull { i ->
            val row = rows[i] ?: return@firstNotNullOfOrNull null
            val next = rows[i + 1] ?: return@firstNotNullOfOrNull null
            row.takeIf { leaves(it) && leaves(next) && next.frame.us - it.frame.us <= 70_000L }
        }
        val following = frames.getOrNull(last.index + 1)
        // A toe switch can look like a sudden displacement while its heel is
        // still flat. Keep the stance only if a later, measured heel rise
        // and continued toe travel agree with the next alternating step.
        val opposite = alternating.firstOrNull {
            it.side != side && it.direction * plateau.direction > 0.0 &&
                it.first.frame.us > first.frame.us + 250_000 &&
                it.first.frame.us in (last.frame.us - 200_000)..(last.frame.us + 450_000)
        }
        val provisional = rows.getOrNull(last.index + 1)
        val delayed = if (departure == null && opposite != null && following != null &&
            provisional?.heel?.let { provisional.tip.y - it.y < .12 * scale } == true) {
            (last.index + 2 until rows.lastIndex).asSequence()
                .takeWhile { frames[it].us <= following.us + 310_000 }
                .mapNotNull { i ->
                    val row = rows[i] ?: return@mapNotNull null
                    val next = rows[i + 1] ?: return@mapNotNull null
                    val heel = row.heel ?: return@mapNotNull null
                    val nextHeel = next.heel ?: return@mapNotNull null
                    val direction = kotlin.math.sign(plateau.direction)
                    row.takeIf {
                        row.frame.us in (opposite.first.frame.us - 140_000)..(opposite.first.frame.us + 320_000) &&
                            next.frame.us - row.frame.us in 8_000L..70_000L &&
                            abs(row.tip.y - level) <= .24 * scale && row.tip.y - heel.y >= .12 * scale &&
                            next.tip.y - nextHeel.y >= .14 * scale &&
                            (row.tip.x - x) * direction >= .065 * scale &&
                            (next.tip.x - row.tip.x) * direction >= -.025 * scale
                    }
                }.firstOrNull()
        } else null
        val hasDeparture = departure != null || delayed != null || provisional?.let {
            abs(it.tip.x - x) > .09 * scale || level - it.tip.y > .085 * scale
        } == true
        val releaseUs = departure?.frame?.us ?: delayed?.frame?.us ?: following?.us ?: (last.frame.us + 35_000L)
        val anchors = plateau.witnesses.takeWhile { it.frame.us < releaseUs }
        if (anchors.size < 3) return@mapNotNull null
        val anchorTimes = (1..3).map { j -> anchors[anchors.size * j / 4].frame.us }
        WalkingPlant(side, first.frame.us, releaseUs, hasDeparture, anchorTimes)
    }
}

internal fun LandingRig.walkingToePatch(side: Int): Vec3 {
    val sole = soles[side]
    val back = sole.minOf { it.z }
    val front = sole.maxOf { it.z }
    return sole.filter { it.z >= front - .10 * (front - back) }.medianPoint()
}

private data class ShoeAdjustment(
    val leg: LandingChain, val side: Int, val displacement: Vec3, val clearance: Double?,
    val stanceWeight: Double,
)

internal fun LandingRig.alignWalkingFeet(
    result: AthleteRetarget.Result, plants: List<WalkingPlant>, us: Long,
): AthleteRetarget.Result {
    val adjustments = plants.mapNotNull { plant ->
        val weight = plant.weightAt(us)
        if (weight <= 0.0) return@mapNotNull null
        val name = if (plant.side == 0) "Left" else "Right"
        val chain = LandingChain.from(result.transforms, name) ?: return@mapNotNull null
        val toe = chain.foot.point(walkingToePatch(plant.side))
        val lowest = soles[plant.side].minOf { chain.foot.point(it).y }
        val stance = us in plant.startUs until plant.releaseUs
        val released = plant.seenRelease && us >= plant.releaseUs
        val lift = released && us - plant.releaseUs <= 175_000L
        val clearance = plant.clearanceAt(us)
        val vertical = FloorGrid.Y + clearance - lowest
        val horizontalWeight = if (released) {
            1.0 - rotationEase((us - plant.releaseUs).toDouble(), 0.0, 55_000.0)
        } else weight
        val horizontal = Vec3(plant.anchor.x - toe.x, 0.0, plant.anchor.z - toe.z)
        val limited = horizontal * minOf(1.0, .69 / maxOf(horizontal.length(), 1e-8))
        val approach = maxOf(0L, plant.startUs - PLANT_BLEND_US)
        val entry = if (plant.startUs == 0L) 1.0 else
            rotationEase((us - approach).toDouble(), 0.0, PLANT_BLEND_US.toDouble())
        val exit = 1.0 - rotationEase((us - plant.releaseUs).toDouble(), -25_000.0, 80_000.0)
        val rise = when {
            stance -> vertical
            lift -> vertical.coerceAtLeast(0.0)
            released -> vertical.coerceAtLeast(0.0) * weight
            else -> vertical.coerceAtMost(0.0) * entry
        }.coerceIn(-.16, .26)
        ShoeAdjustment(chain, plant.side, limited * horizontalWeight + Vec3(0.0, rise, 0.0),
            if (stance) 0.0 else if (lift) .010 else null, entry * exit)
    }
    if (adjustments.isEmpty()) return result
    val transforms = result.transforms.toMutableMap()

    // Compute the smallest extra reach before solving either knee. Compensate
    // the other leg in world coordinates to keep the foot's swing trajectory.
    val drop = adjustments.maxOf { a ->
        if (a.stanceWeight <= 0.0) return@maxOf 0.0
        val name = if (a.side == 0) "Left" else "Right"
        val target = a.leg.foot.position - a.leg.thigh.position + a.displacement
        val upper = rest.getValue(name + "Shin").length()
        val lower = rest.getValue(name + "Foot").length()
        val reachSquared = upper * upper + lower * lower + 2 * upper * lower * cos(Math.toRadians(6.0))
        val verticalReach = sqrt((reachSquared - target.x * target.x - target.z * target.z).coerceAtLeast(0.0))
        (-target.y - verticalReach).coerceIn(0.0, .080) * a.stanceWeight
    }
    if (drop > 0.0) {
        val pelvis = transforms.getValue("Hips").copyOf()
        pelvis[13] -= drop.toFloat()
        transforms["Hips"] = pelvis
    }
    for (side in 0..1) {
        val name = if (side == 0) "Left" else "Right"
        val adjustment = adjustments.firstOrNull { it.side == side }
        if (adjustment == null && drop <= 0.0) continue
        val leg = adjustment?.leg ?: LandingChain.from(result.transforms, name) ?: continue
        val direction = leg.foot.position - leg.thigh.position + (adjustment?.displacement ?: Vec3.ZERO) +
            Vec3(0.0, drop, 0.0)
        aimWalkingLeg(transforms, leg, name, direction)
    }
    // An anatomically limited solve can still leave the contact below the plane.
    // Give that short residual to the root rather than stretching a lower leg.
    val residual = adjustments.maxOf { a ->
        val clearance = a.clearance ?: return@maxOf 0.0
        val name = if (a.side == 0) "Left" else "Right"
        val foot = LandingChain.from(transforms, name)?.foot ?: return@maxOf 0.0
        val minimum = soles[a.side].minOf { foot.point(it).y }
        (FloorGrid.Y + clearance - minimum).coerceIn(0.0, .035)
    }
    if (residual > 0.0) {
        val pelvis = transforms.getValue("Hips").copyOf()
        pelvis[13] += residual.toFloat()
        transforms["Hips"] = pelvis
    }
    return result.copy(transforms = transforms)
}


internal fun LandingRig.aimWalkingLeg(
    transforms: MutableMap<String, FloatArray>, leg: LandingChain, side: String, direction: Vec3,
): Boolean {
    val rotations = aimLeg(rest.getValue(side + "Shin"), rest.getValue(side + "Foot"), direction,
        leg.pole.takeIf { it.length() > .01 } ?: leg.foot.rotation.z, leg.thigh.rotation, leg.shin.rotation) ?: return false
    val (thigh, shin) = rotations
    fun set(part: String, rotation: Basis) {
        val name = side + part
        transforms[name] = rotation.matrix(RigTransform.read(transforms.getValue(name)).position)
    }
    set("Thigh", thigh.relativeTo(leg.hip.rotation))
    set("Shin", shin.relativeTo(thigh))
    set("Foot", leg.foot.rotation.relativeTo(shin))
    return true
}
