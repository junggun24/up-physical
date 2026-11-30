package com.upphysical.app.motionviewer

import com.upphysical.motion.Vec3
import kotlin.math.*

/** Banded Cholesky on the PTS-weighted acceleration penalty. The first/last roots are pinned to zero. */
internal fun landingRoot(times: List<Long>, desired: List<Vec3>): List<Vec3> {
    val n = times.size
    if (n < 4) return List(n) { Vec3.ZERO }
    val dt = times.zipWithNext { a,b -> (b-a)*1e-6 }
    val m = n-2
    val diag = DoubleArray(m) { 1.0 }
    val sub1 = DoubleArray(m)
    val sub2 = DoubleArray(m)
    for (i in 0 until n-2) {
        val s = 2.0 / (dt[i]+dt[i+1])
        val d = doubleArrayOf(s/dt[i],-s*(1/dt[i]+1/dt[i+1]),s/dt[i+1])
        for (j in 0..2) for (k in 0..j) {
            val r = i+j-1
            if (r !in 0 until m || i+k-1 !in 0 until m) continue
            val band = when(j-k) { 0 -> diag; 1 -> sub1; else -> sub2 }
            band[r] += .043.pow(4) * d[j]*d[k]
        }
    }
    val row = MutableList(m) { Vec3.ZERO }
    for (i in 0 until m) {
        if (i>=2) sub2[i] /= diag[i-2]
        if (i>=1) sub1[i] = (sub1[i] - sub2[i]*sub1[i-1])/diag[i-1]
        diag[i] = sqrt(diag[i] - sub1[i]*sub1[i] - sub2[i]*sub2[i])
        val j = i+1
        val center = desired.subList(max(0,j-2), min(n,j+3)).medianPoint()
        val residual = desired[j]-center
        val target = center + residual*min(1.0,.065/max(residual.length(),1e-8))
        row[i] = (target - (row.getOrNull(i-1) ?: Vec3.ZERO)*sub1[i] -
            (row.getOrNull(i-2) ?: Vec3.ZERO)*sub2[i])*(1/diag[i])
    }
    for (i in m-1 downTo 0) row[i] = (row[i] - (row.getOrNull(i+1) ?: Vec3.ZERO)*(sub1.getOrNull(i+1) ?: 0.0) -
        (row.getOrNull(i+2) ?: Vec3.ZERO)*(sub2.getOrNull(i+2) ?: 0.0))*(1/diag[i])
    val path = listOf(Vec3.ZERO) + row + Vec3.ZERO
    val blended = path.mapIndexed { i, p ->
        val u = min(1.0, min(times[i]-times.first(),times.last()-times[i])/105_000.0)
        p*(u*u*(3-2*u))
    }
    val speeds = blended.zipWithNext { a,b -> b-a }.mapIndexed { i,v -> v*(1/dt[i]) }
    val edgeSpeeds = listOf(Vec3.ZERO) + speeds + Vec3.ZERO
    val acc = edgeSpeeds.zipWithNext { a,b -> (b-a).length() }.mapIndexed { i,v ->
        v/(if (i==0) dt.first() else if (i==n-1) dt.last() else (dt[i-1]+dt[i])*.5)
    }.max()
    val scale = minOf(1.0,.25/max(blended.maxOf { it.length() },1e-8),
        1.30/max(speeds.maxOf { it.length() },1e-8),20/max(acc,1e-8))
    return blended.map { it*scale }
}

internal data class LandingChain(val hip: RigTransform,val thigh: RigTransform,val shin: RigTransform,val foot: RigTransform) {
    val pole: Vec3 get() {
        val axis = (foot.position-thigh.position).normalized() ?: return Vec3.ZERO
        val offset = shin.position-thigh.position
        return offset - axis*offset.dot(axis)
    }
    companion object {
        fun from(transforms: Map<String,FloatArray>, side: String): LandingChain? {
            fun bone(name: String) = transforms[name]?.let(RigTransform::read)
            val hip = bone("Hips") ?: return null
            val thigh = hip.compose(bone(side+"Thigh") ?: return null)
            val shin = thigh.compose(bone(side+"Shin") ?: return null)
            return LandingChain(hip, thigh, shin, shin.compose(bone(side+"Foot") ?: return null))
        }
    }
}

internal class LandingCorrection(
    val side: String, val offset: Vec3, val localSole: Vec3, val anchor: Vec3,
    private val turns: Map<String,Basis>
) {
    fun apply(result: AthleteRetarget.Result): AthleteRetarget.Result {
        if (result.transforms.isEmpty()) return result
        val out = result.transforms.toMutableMap()
        val hips = out.getValue("Hips").copyOf()
        hips[12] += offset.x.toFloat(); hips[13] += offset.y.toFloat(); hips[14] += offset.z.toFloat()
        out["Hips"] = hips
        for ((bone, turn) in turns) {
            val original = RigTransform.read(out.getValue(bone))
            out[bone] = turn.compose(original.rotation).matrix(original.position)
        }
        return result.copy(transforms=out)
    }
    fun scaled(t: Double) = LandingCorrection(side,offset*t,localSole,anchor,
        turns.mapValues { Basis.identity.mix(it.value,t) })
    fun openingGain(): Double? {
        val distance = offset.length()
        val angle = turns.values.maxOfOrNull { it.angularDistance(Basis.identity) } ?: 0.0
        if (distance < .0001 && angle < .001) return null
        return minOf(.16, .006 / max(distance, 1e-8), Math.toRadians(3.0) / max(angle, 1e-8))
    }
    fun mix(next: LandingCorrection,t: Double) = LandingCorrection(side,offset*(1-t)+next.offset*t,localSole,anchor,
        (turns.keys+next.turns.keys).associateWith { (turns[it] ?: Basis.identity).mix(next.turns[it] ?: Basis.identity,t) })
}

internal data class LandingSection(val run: SupportRun,val chain: List<LandingChain>,val usable: List<Boolean>,
    val times: List<Long>,val patch: Vec3,val track: List<Vec3>)

internal fun aimLeg(thighVector: Vec3, shinVector: Vec3, direction: Vec3, pole: Vec3,
    thigh: Basis, shin: Basis): Pair<Basis, Basis>? {
    val axis = direction.normalized() ?: return null
    val bend = (pole - axis * pole.dot(axis)).normalized() ?: return null
    val l1 = thighVector.length()
    val l2 = shinVector.length()
    fun reach(degrees: Double) = sqrt(l1*l1+l2*l2+2*l1*l2*cos(Math.toRadians(degrees)))
    val dist = direction.length().coerceIn(reach(145.0), reach(6.0))
    val along = (dist*dist+l1*l1-l2*l2)/(2*dist)
    val knee = axis * along + bend * sqrt(max(0.0,l1*l1-along*along))
    return thigh.aim(thighVector, knee) to shin.aim(shinVector, axis * dist - knee)
}

internal fun landingCorrections(section: LandingSection, floor: Double, rest: Map<String,Vec3>): List<LandingCorrection?> {
    val (run, chains, usable, times, patch, track) = section
    val side = if (run.side==0) "Left" else "Right"
    val anchor = track.medianPoint().copy(y=floor)
    val offsets = landingRoot(times,track.map { anchor-it })
    val headings = chains.mapIndexedNotNull { i,c ->
        val h = c.foot.rotation.z.copy(y=0.0)
        if (usable[i] && h.length()>.4) h.normalized() else null
    }
    val heading = headings.minByOrNull { h -> headings.sumOf { acos(h.dot(it).coerceIn(-1.0,1.0)) } }
    val planted = heading?.let { Basis(Basis.identity.y.cross(it),Basis.identity.y,it) }
    val thighVector = rest.getValue(side+"Shin")
    val shinVector = rest.getValue(side+"Foot")
    return chains.mapIndexed { i, c ->
        val edge = min(times[i]-times.first(), times.last()-times[i])
        if (edge==0L) return@mapIndexed null
        val root = LandingCorrection(side,offsets[i],patch,anchor,emptyMap())
        if (planted==null) return@mapIndexed root
        var thigh = c.thigh.rotation
        var shin = c.shin.rotation
        var foot = c.foot.rotation
        var pole = c.pole
        if (!usable[i]) {
            val l = (i-1 downTo 0).firstOrNull { usable[it] && times[i]-times[it]<=140_000 } ?: return@mapIndexed root
            val r = (i+1 until times.size).firstOrNull { usable[it] && times[it]-times[i]<=140_000 } ?: return@mapIndexed root
            val t = (times[i]-times[l]).toDouble()/(times[r]-times[l])
            pole = chains[l].pole*(1-t) + chains[r].pole*t
            thigh = chains[l].thigh.rotation.mix(chains[r].thigh.rotation,t)
            shin = chains[l].shin.rotation.mix(chains[r].shin.rotation,t)
            foot = chains[l].foot.rotation.mix(chains[r].foot.rotation,t)
        }
        fun blend(duration: Double): Double {
            val u = min(1.0, edge/duration)
            return u*u*(3-2*u)
        }
        val boundary = if (times[i]-times.first()<times.last()-times[i]) chains.first() else chains.last()
        val footR = boundary.foot.rotation.mix(planted.mix(foot,.08),blend(110_000.0))
        val hip = c.thigh.position+offsets[i]
        val target = anchor-footR.world(patch)
        val (solvedThigh, solvedShin) = aimLeg(thighVector, shinVector, target - hip, pole, thigh, shin)
            ?: return@mapIndexed root
        val strength = blend(67_000.0)*min(1.0,Math.toRadians(70.0)/max(1e-8,max(thigh.angularDistance(solvedThigh),shin.angularDistance(solvedShin))))
        val thighR = c.thigh.rotation.mix(solvedThigh,strength)
        val shinR = c.shin.rotation.mix(solvedShin,strength)
        val original = listOf(c.thigh.rotation.relativeTo(c.hip.rotation), c.shin.rotation.relativeTo(c.thigh.rotation),
            c.foot.rotation.relativeTo(c.shin.rotation))
        val solved = listOf(thighR.relativeTo(c.hip.rotation), shinR.relativeTo(thighR),footR.relativeTo(shinR))
        val keys = listOf(side+"Thigh",side+"Shin",side+"Foot")
        LandingCorrection(side,offsets[i],patch,anchor,keys.indices.associate { keys[it] to solved[it].compose(original[it].transpose()) })
    }
}
