package com.upphysical.app.motionviewer

import com.upphysical.motion.*
import java.io.IOException
import kotlin.math.*

/** Seekable offline landing and standing correction. Read and build on IO; keep only one bounded
 * tile plus overlap for stance/takeoff context. Raw frame/analysis paths stay untouched. */
internal class AthleteLandingPlanner private constructor(internal val model: LandingRig, private val source: MotionFrameSource, internal val stable: StableRigPlanner) {
    companion object {
        fun fromGlb(bytes: ByteArray,source: MotionFrameSource) = fromGlbMode(bytes,source,true)
        fun fromGlbMode(bytes: ByteArray,source: MotionFrameSource,stabilize:Boolean):AthleteLandingPlanner {
            val model=LandingRig.read(bytes)
            return AthleteLandingPlanner(model,source,StableRigPlanner(model,source,stabilize))
        }
        internal fun time(i: Long) = i/30*1_000_000 + i%30*1_000_000/30
        private fun tick(us: Long) = us/1_000_000*30 + ((us%1_000_000)*30+29)/1_000_000
    }
    private var tileIndex = -1L
    private var cache = LandingTile()
    private fun tileAt(positionUs: Long): LandingTile? {
        if (positionUs !in 0..source.durationUs) return null
        val tile = tick(positionUs)/360
        if (tileIndex!=tile) {
            // A neighboring broken chunk can prevent temporal inference even
            // when the current pose itself still renders correctly.
            cache = try {
                val first = max(0L,tile*360-90)
                val last = min(tick(source.durationUs),tile*360+449)
                val contacts = build(first,last)
                contacts.copy(pelvisPlan = planPelvis(contacts,first,last))
            } catch (_: IOException) {
                LandingTile()
            } catch (_: IllegalArgumentException) {
                LandingTile()
            }
            tileIndex = tile
        }
        return cache
    }

    @Synchronized private fun floorSupportAt(positionUs: Long): GroundSupport? =
        tileAt(positionUs)?.floorSupport?.firstOrNull { positionUs in it.startUs..it.endUs }

    fun supportWeightAt(positionUs: Long): Double = floorSupportAt(positionUs)?.weightAt(positionUs) ?: 0.0

    @Synchronized fun renderedAt(positionUs: Long, display: ViewerPose): StableRigSample {
        val reference = display.referenceUs
        val base = stable.sampleAt(reference ?: positionUs, display.takeIf { reference == null })
        if (reference != null || !display.avatar.hasBody) return base
        val tile = tileAt(positionUs) ?: return base
        val grounded = applyContact(tile, positionUs, base.result)
        val result = tile.pelvisPlan?.heightAt(positionUs)?.let { model.lowerPelvisKeepingFeet(grounded, it) }
            ?: grounded
        return if (result === base.result) base else base.copy(result = result)
    }

    private fun applyContact(tile: LandingTile, positionUs: Long, result: AthleteRetarget.Result): AthleteRetarget.Result {
        val floor = tile.floorSupport.firstOrNull { positionUs in it.startUs..it.endUs }
        val walk = if (floor == null) tile.walking.filter { it.weightAt(positionUs) > 0.0 } else emptyList()
        val landed = if (walk.isEmpty()) correctionAt(tile, positionUs)?.apply(result) ?: result
            else model.alignWalkingFeet(result, walk, positionUs)
        return floor?.let { model.alignToFloor(landed, it, positionUs) } ?: landed
    }

    private fun planPelvis(tile: LandingTile, first: Long, last: Long): WalkingPelvisPlan? {
        if (tile.walking.isEmpty()) return null
        val endUs = if (last == tick(source.durationUs)) source.durationUs else time(last)
        val bounds = time(first)..endUs
        val samples = sortedSetOf<Long>()
        (first..last).mapTo(samples) { time(it) }
        recordedFrames(first, last).mapTo(samples) { it.timestampUs }
        source.frameAt(endUs)?.let { samples.add(it.timestampUs) }
        for (support in tile.floorSupport) {
            samples.add(support.startUs)
            samples.add(support.endUs)
            samples.add(support.endUs + 1L)
        }
        for (plant in tile.walking) {
            samples.add(plant.startUs)
            samples.add(plant.releaseUs)
        }
        val heights = samples.mapNotNull { us ->
            if (us !in bounds || tile.walking.none { us >= it.startUs - 300_000 && us <= it.releaseUs + 300_000 }) {
                return@mapNotNull null
            }
            val view = source.viewerPoseAt(us)
            if (view.referenceUs != null || !view.avatar.hasBody) return@mapNotNull null
            val pose = applyContact(tile, us, stable.sampleAt(us, view).result)
            val y = pose.transforms["Hips"]?.get(13)?.toDouble() ?: return@mapNotNull null
            PelvisHeightSample(us, y)
        }
        return heights.takeIf { it.size >= 2 }?.let(::WalkingPelvisPlan)
    }

    @Synchronized fun correctionAt(positionUs: Long): LandingCorrection? =
        tileAt(positionUs)?.let { correctionAt(it, positionUs) }

    private fun correctionAt(tile: LandingTile, positionUs: Long): LandingCorrection? {
        val idx = tick(positionUs)
        tile.openings.firstOrNull { positionUs in it.fromUs until it.knotUs }?.let { opening ->
            return opening.correctionAt(positionUs)
        }
        tile.brief.firstOrNull { positionUs in it.contactUs until it.witnessUs }?.let { return it.correctionAt(positionUs) }
        val at = tile.corrections[idx]
        val begin = time(idx)
        if (positionUs==begin) return at
        val next = tile.corrections[idx+1]
        val t = (positionUs-begin).toDouble()/(time(idx+1)-begin)
        return when {
            at!=null && next!=null && at.side==next.side -> at.mix(next,t)
            at!=null -> at.scaled(1-t)
            next!=null -> next.scaled(t)
            else -> null
        }
    }
    private fun build(start: Long,end: Long): LandingTile {
        val rows = recordedFrames(start,end)
        val corrected = rows.mapIndexedNotNull { index, raw ->
            reconcileMeasuredLegLabels(raw,index,rows::getOrNull).takeUnless { it === raw }?.let { it.timestampUs to it }
        }.toMap()
        fun frameAt(us: Long): MotionFrame? = source.frameAt(us)?.let { corrected[it.timestampUs] ?: it }
        fun observation(us: Long,raw: MotionFrame?) = LandingObservation(us,raw,raw?.timestampUs in corrected)
        val observations = (start..end).map { i ->
            val us = time(i)
            val before = frameAt(us)
            val frame = if (before?.timestampUs==us) before else {
                val next = source.nextRecordedUs(us, min(source.durationUs,us+18_000))?.let(::frameAt)
                if (next!=null && (before==null || next.timestampUs-us<us-before.timestampUs)) next else before
            }
            observation(us,frame)
        }
        // A long planted run after a jump becomes ordinary standing. Finish its
        // landing constraint within the look-ahead, including an eased release.
        val support = supportRuns(observations).map { run ->
            if (run.landed) run.copy(last=min(run.last,run.first+36)) else run
        }
        val native = rows.map { raw -> observation(raw.timestampUs,corrected[raw.timestampUs] ?: raw) }
        val floorSupport = groundSupport(native, source.durationUs)
        val walking = walkingPlants(native).mapNotNull { plant ->
            val side = if (plant.side == 0) "Left" else "Right"
            val toe = model.walkingToePatch(plant.side)
            val anchors = plant.anchorTimes.mapNotNull { us ->
                LandingChain.from(stable.sampleAt(us).result.transforms, side)?.foot?.point(toe)
            }
            if (anchors.size < 2) null else plant.copy(anchor = anchors.medianPoint())
        }
        val measured = measuredContacts(start,support,native)
        val brief = measured.filter { it.brief }.mapNotNull { briefLanding(it) }
        val nativeContacts = nativeFootContacts(native).filterNot { cameraFollowsTakeoff(native,it) }
            .map { settleDescendingShoes(native,it) }
        val quick = quickShoeContacts(native).filter { contact ->
            nativeContacts.none { abs(it.onsetUs-contact.onsetUs)<=45_000L }
        }
        val rebounds = reboundAfterMeasuredSupport(native,nativeContacts).filter { contact ->
            quick.none { abs(it.onsetUs-contact.onsetUs)<=110_000 }
        }
        val nativeBrief = (quick + rebounds + nativeContacts.filter { contact ->
            quick.none { abs(it.onsetUs-contact.onsetUs)<=180_000L }
        }).filter { contact ->
            measured.none { abs(it.onsetUs-contact.onsetUs)<=180_000L } &&
                support.none { it.landed && abs(time(start+it.first)-contact.onsetUs)<=180_000L }
        }.mapNotNull { briefLanding(it, keepStationaryContact = true) }
        val runs = support + measured.filterNot { it.brief }.map { contact ->
            SupportRun((tick(contact.onsetUs)-start).toInt(),(tick(contact.endUs)-start).toInt(),
                contact.side,landed=true,onsetUs=contact.onsetUs)
        }
        if (runs.none { it.landed }) return LandingTile(brief = brief + nativeBrief, floorSupport = floorSupport, walking = walking)
        val sections = runs.mapNotNull { run ->
            val name = if (run.side==0) "Left" else "Right"
            val usable = mutableListOf<Boolean>()
            val times = mutableListOf<Long>()
            val chains = (run.first..run.last).map { i ->
                val obs = observations[i]
                val view = source.viewerPoseAt(obs.us)
                if (!view.avatar.hasBody || view.referenceUs!=null) return@mapNotNull null
                usable.add(view.sample?.inferred!=true && !obs.borrowed[run.side])
                times.add(obs.us)
                LandingChain.from(stable.sampleAt(obs.us,view).result.transforms,name) ?: return@mapNotNull null
            }
            val sole = model.soles[run.side]
            val lowest = chains.map { c -> sole.minOf { c.foot.point(it).y } }
            val elevations = sole.map { point -> chains.indices.map { i -> chains[i].foot.point(point).y-lowest[i] }.quantile(.5) }
            val cutoff = elevations.quantile(.2)+.001
            val patch = sole.filterIndexed { i,_ -> elevations[i]<=cutoff }.let { points -> points.fold(Vec3.ZERO,Vec3::plus)*(1.0/points.size) }
            LandingSection(run,chains,usable,times,patch,chains.map { it.foot.point(patch) })
        }
        if (sections.none { it.run.landed }) return LandingTile(brief = brief + nativeBrief, floorSupport = floorSupport, walking = walking)
        val clipFloor = if (source.durationUs <= 12_000_000L)
            sections.filter { it.run.onsetUs == null }.flatMap { s -> s.track.map { it.y } }
                .takeIf { it.isNotEmpty() }?.quantile(.5) else null
        val openings = mutableListOf<LandingOpening>()
        val corrections = buildMap {
            sections.filter { it.run.landed }.forEach { s ->
                // On long recordings a landing uses its own floor estimate. A seek
                // across a tile boundary must not depend on unrelated remote stances.
                val floor = clipFloor.takeIf { s.run.onsetUs == null } ?: s.track.map { it.y }.quantile(.5)
                val solved = landingCorrections(s,floor,model.rest)
                solved.forEachIndexed { i,correction ->
                    if (correction!=null) put(start+s.run.first+i,correction)
                }
                val first = solved.getOrNull(1) ?: return@forEach
                val gain = first.openingGain() ?: return@forEach
                val onset = s.run.onsetUs ?: run {
                    if (!s.usable.first()) return@forEach
                    landingSourceOnset(::frameAt, observations[s.run.first], s.run.side) ?: return@forEach
                }
                if (onset < s.times[1]) openings += LandingOpening(s.times.first(), onset, s.times[1], first, gain)
            }
        }
        return LandingTile(corrections, openings, brief + nativeBrief, floorSupport, walking)
    }

    private fun recordedFrames(start: Long,end: Long): List<MotionFrame> = buildList {
            val through = time(end)
            var us = source.nextRecordedUs(time(start)-1,through)
            while (us != null) {
                // Shoe-contact tests combine frame-count and elapsed-time windows calibrated
                // through 60fps. Use measured frames at that cadence, even in a 240fps track.
                val previous = lastOrNull()
                if (previous == null || us - previous.timestampUs >= 1_000_000L / 60) {
                    add(source.frameAt(us)?.takeIf { it.timestampUs == us } ?: MotionFrame(us, null))
                }
                us = source.nextRecordedUs(us,through)
            }
    }

    private fun measuredContacts(start: Long,support: List<SupportRun>,observed: List<LandingObservation>): List<MeasuredShoeContact> {
        return measuredShoeContacts(observed).map { earlierPlatformPlant(observed,it) }.filter { contact ->
            val first = (tick(contact.onsetUs)-start).toInt()
            val last = (tick(contact.endUs)-start).toInt()
            (contact.brief || last-first >= 3) && support.none { it.landed && first <= it.last+6 && last >= it.first-6 }
        }
    }

    /** With one consecutive witness, correct only the initial root discrepancy during that interval. */
    private fun briefLanding(contact: MeasuredShoeContact, keepStationaryContact: Boolean = false): BriefLanding? {
        val side = if (contact.side==0) "Left" else "Right"
        val patch = model.soles[contact.side].minBy { it.y }
        fun point(us: Long): Vec3? {
            val view = source.viewerPoseAt(us)
            if (!view.avatar.hasBody || view.referenceUs != null) return null
            return LandingChain.from(stable.sampleAt(us,view).result.transforms,side)?.foot?.point(patch)
        }
        val first = point(contact.onsetUs) ?: return null
        val anchor = point(contact.endUs) ?: return null
        val shift = anchor-first
        val distance = shift.length()
        if (distance < .001 && !keepStationaryContact) return null
        val correction = LandingCorrection(side,shift*min(1.0,.012/distance.coerceAtLeast(.001)),patch,anchor,emptyMap())
        return BriefLanding(contact.onsetUs,contact.endUs,correction)
    }
}

private data class LandingTile(val corrections: Map<Long, LandingCorrection> = emptyMap(),
    val openings: List<LandingOpening> = emptyList(), val brief: List<BriefLanding> = emptyList(),
    val floorSupport: List<GroundSupport> = emptyList(), val walking: List<WalkingPlant> = emptyList(),
    val pelvisPlan: WalkingPelvisPlan? = null)

private data class BriefLanding(val contactUs: Long, val witnessUs: Long, val correction: LandingCorrection) {
    fun correctionAt(us: Long) = correction.scaled((witnessUs-us).toDouble()/(witnessUs-contactUs))
}

private data class LandingOpening(val gridUs: Long, val onsetUs: Long, val knotUs: Long,
    val correction: LandingCorrection, val gain: Double) {
    val fromUs = minOf(gridUs, onsetUs)

    fun correctionAt(us: Long): LandingCorrection? {
        if (us < onsetUs) return null
        val t = (us - onsetUs).toDouble() / (knotUs - onsetUs)
        return correction.scaled(gain + (1 - gain) * t)
    }
}
