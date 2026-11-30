package com.upphysical.app.tennis

import com.upphysical.motion.MotionLandmark
import kotlin.math.hypot
import kotlin.math.roundToInt

/** All boxes are expressed in normalized coordinates of the display-oriented source image. */
@kotlinx.serialization.Serializable
internal data class EquipmentBox(val left: Float, val top: Float, val right: Float, val bottom: Float, val score: Float)
@kotlinx.serialization.Serializable
internal data class TennisEquipment(
    val racket: EquipmentBox?, val ball: EquipmentBox?, val wristIndex: Int?,
    val handCorroborated: Boolean = false,
)

internal class TennisSearch private constructor(
    val x: Int, val y: Int, val side: Int,
    private val width: Int, private val height: Int,
    private val torso: Double, private val wrists: Map<Int, MotionLandmark>,
) {
    companion object {
        fun from(width: Int, height: Int, landmarks: List<MotionLandmark>?, torsoPadding: Double = 4.5): TennisSearch? {
            if (landmarks?.size != 33 || minOf(width, height) < 32) return null
            fun usable(p: MotionLandmark) = p.visibility >= .45 && p.x in 0.0..1.0 && p.y in 0.0..1.0
            val core = listOf(11,12,23,24).map(landmarks::get)
            if (!core.all(::usable)) return null
            val torso = hypot((core[0].x + core[1].x - core[2].x - core[3].x) * width / 2,
                (core[0].y + core[1].y - core[2].y - core[3].y) * height / 2)
            if (torso < 8) return null
            val wrists = listOf(15,16).associateWith(landmarks::get).filterValues(::usable)
            if (wrists.isEmpty()) return null
            val xs = wrists.values.map { it.x * width }
            val ys = wrists.values.map { it.y * height }
            val span = maxOf(xs.max() - xs.min(), ys.max() - ys.min())
            val side = (span + torsoPadding * torso).roundToInt().coerceIn(32, minOf(width,height))
            val x = (xs.average() - side * .5).roundToInt().coerceIn(0, width - side)
            val y = (ys.average() - side * .5).roundToInt().coerceIn(0, height - side)
            return TennisSearch(x, y, side, width, height, torso, wrists)
        }
    }

    fun select(rackets: List<EquipmentBox>, balls: List<EquipmentBox>): TennisEquipment {
        fun distance(px: Double, py: Double, box: EquipmentBox) = hypot(
            (px - px.coerceIn(box.left.toDouble(),box.right.toDouble())) * width,
            (py - py.coerceIn(box.top.toDouble(),box.bottom.toDouble())) * height)
        val held = rackets.mapNotNull { box ->
            val length = hypot((box.right - box.left) * width.toDouble(), (box.bottom - box.top) * height.toDouble())
            if (length !in .40 * torso..3.2 * torso) return@mapNotNull null
            val nearest = wrists.minBy { distance(it.value.x, it.value.y, box) }
            val gap = distance(nearest.value.x, nearest.value.y, box)
            // A confident racket inside the selected player's immediate reach can still be
            // shown in the original when its grip is too far from the wrist to attach in 3D.
            if (gap > .75 * torso || (gap > .45 * torso && box.score < .50f)) return@mapNotNull null
            val hand = nearest.key.takeIf { gap <= .45 * torso }
            Triple(box, hand, box.score - .3 * gap / torso)
        }.maxByOrNull { it.third }
        val ball = balls.filter { box ->
            val w = (box.right-box.left) * width
            val h = (box.bottom-box.top) * height
            val cx = (box.left+box.right) / 2.0
            val cy = (box.top+box.bottom) / 2.0
            if (maxOf(w,h) > .48 * torso || w/h !in .45f..2.2f) return@filter false
            if (held != null) box.score >= .38f && distance(cx, cy, held.first) <= 2 * torso
            else box.score >= .55f && wrists.values.any { distance(it.x, it.y, box) <= 2.8 * torso }
        }.singleOrNull()
        return TennisEquipment(held?.first, ball, held?.second)
    }

    /** The tracking pass can examine another crop of the same decoded frame. */
    fun narrowerRacketSearch(primary: TennisEquipment, points: List<MotionLandmark>): TennisSearch? {
        if (primary.estimatedHead(points, width, height) != null || wrists.values.none { it.visibility >= .6 }) return null
        val close = from(width, height, points, torsoPadding = 2.4) ?: return null
        // A second pass is worthwhile only if the racket will occupy more model pixels.
        if (close.side > side * .85 || close.x < x || close.y < y ||
            close.x + close.side > x + side || close.y + close.side > y + side) return null
        return close
    }

    fun racketFromNarrowerCrop(boxes: List<EquipmentBox>, points: List<MotionLandmark>): TennisEquipment? {
        val candidate = select(boxes.filter { it.score >= .50f }, emptyList())
        return candidate.takeIf { it.estimatedHead(points, width, height) != null }
    }
}

/** Approximate position on the camera image; single-view boxes have no string-bed angle or depth. */
internal data class RacketHeadEstimate(val wristIndex: Int, val x: Float, val y: Float)

internal fun TennisEquipment.estimatedHead(
    imageLandmarks: List<MotionLandmark>?, width: Int, height: Int,
): RacketHeadEstimate? {
    val box = racket ?: return null
    val hand = wristIndex ?: return null
    val wrist = imageLandmarks?.getOrNull(hand) ?: return null
    if (width <= 0 || height <= 0 || (box.score < .40f && !handCorroborated) || wrist.visibility < .6) return null
    val centerX = (box.left + box.right) * .5
    val centerY = (box.top + box.bottom) * .5
    val dx = centerX - wrist.x
    val dy = centerY - wrist.y
    val diagonal = hypot((box.right - box.left) * width.toDouble(), (box.bottom - box.top) * height.toDouble())
    val separation = hypot(dx * width, dy * height)
    if (diagonal <= 0 || separation < .25 * diagonal || separation > diagonal) return null
    // Follow the wrist→box-center ray partway from the box center toward its far edge.
    val untilX = if (dx == 0.0) Double.POSITIVE_INFINITY else (box.right - box.left) * .5 / kotlin.math.abs(dx)
    val untilY = if (dy == 0.0) Double.POSITIVE_INFINITY else (box.bottom - box.top) * .5 / kotlin.math.abs(dy)
    val along = minOf(untilX, untilY) * .38
    return RacketHeadEstimate(hand, (centerX + along * dx).toFloat(), (centerY + along * dy).toFloat())
}

/** Resolve side labels within one short inspection window. Never create or move an observation. */
internal fun List<TennisEquipment>.consistentRacketHands(): List<TennisEquipment> {
    val votes = mapNotNull { it.wristIndex }
    val counts = votes.groupingBy { it }.eachCount()
    if (counts.size < 2) return this
    val majority = counts.maxBy { it.value }
    val accepted = majority.key.takeIf { majority.value >= 3 && majority.value * 4 >= votes.size * 3 }
    return map { sample ->
        if (sample.wristIndex == accepted) sample else sample.copy(wristIndex = null)
    }
}

internal data class RacketEvidence(val us: Long, val equipment: TennisEquipment, val points: List<MotionLandmark>?)

/** Compare only independent strong measurements on both sides. An accepted rescue cannot support another. */
internal fun List<RacketEvidence>.corroborateRacketHands(width: Int, height: Int): List<TennisEquipment> {
    val consistent = map { it.equipment }.consistentRacketHands()
    val anchors = mapIndexed { i, frame -> consistent[i].estimatedHead(frame.points, width, height)?.wristIndex }
    return mapIndexed { i, frame ->
        val sample = consistent[i]
        val box = sample.racket
        val points = frame.points
        val droppedByVote = frame.equipment.wristIndex != null && sample.wristIndex == null
        if (box == null || points?.size != 33 || anchors[i] != null || droppedByVote) return@mapIndexed sample
        val before = (i-1 downTo 0).firstOrNull { frame.us - this[it].us in 1..60_000 && anchors[it] != null }
        val after = (i+1 until size).firstOrNull { this[it].us - frame.us in 1..60_000 && anchors[it] != null }
        val hand = before?.let { anchors[it] } ?: return@mapIndexed sample
        if (after == null || anchors[after] != hand || (sample.wristIndex != null && sample.wristIndex != hand))
            return@mapIndexed sample
        val wrist = points[hand]
        val other = points[if (hand == 16) 15 else 16]
        if (wrist.visibility < .8 || other.visibility < .25 || other.x !in 0.0..1.0 || other.y !in 0.0..1.0)
            return@mapIndexed sample
        fun gap(p: MotionLandmark) = hypot((p.x - p.x.coerceIn(box.left.toDouble(), box.right.toDouble())) * width,
            (p.y - p.y.coerceIn(box.top.toDouble(), box.bottom.toDouble())) * height)
        val diagonal = hypot((box.right - box.left) * width.toDouble(), (box.bottom - box.top) * height.toDouble())
        val closest = gap(wrist)
        if (closest > diagonal * .55 || gap(other) < closest + diagonal * .40) return@mapIndexed sample
        // Even when flanking measurements agree, the current wrist-to-head ray must be well-defined.
        val verified = sample.copy(wristIndex = hand, handCorroborated = true)
        if (verified.estimatedHead(points,width,height) == null) sample else verified
    }
}
