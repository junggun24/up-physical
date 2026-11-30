package com.upphysical.motion

/** Correct a swapped wrist or an isolated false extension while the hands cross. */
internal fun repairCrossedWrist(center: MotionFrame, left: MotionFrame?, right: MotionFrame?): Pair<MotionFrame, Set<Int>>? {
    if (left == null || right == null || center.timestampUs-left.timestampUs !in 1..45_000 ||
        right.timestampUs-center.timestampUs !in 1..45_000 ||
        !compatibleTorso(left,center) || !compatibleTorso(center,right) || !compatibleTorso(left,right)) return null
    if ((11..16).any { joint -> !left.visibleInSource(joint) || !center.visibleInSource(joint) || !right.visibleInSource(joint) }) return null
    val screen = center.imageLandmarks!!
    val world = center.landmarks!!
    val t = (center.timestampUs-left.timestampUs).toDouble()/(right.timestampUs-left.timestampUs)
    fun point(p: MotionLandmark, planar: Boolean) = Vec3(p.x,p.y,if (planar) 0.0 else p.z)
    val shoulders = point(screen[11],true)-point(screen[12],true)
    val lateral = shoulders.normalized() ?: return null
    val torso = ((point(screen[11],true)+point(screen[12],true)-point(screen[23],true)-point(screen[24],true))*.5).length()
    if (torso<.06 || shoulders.length() < .26*torso) return null
    fun separation(f: MotionFrame, joint: Int): Double {
        val p=f.imageLandmarks!!
        return (point(p[joint],true)-point(p[joint+1],true)).dot(lateral)
    }
    val order=separation(left,15)
    val labelSwap = kotlin.math.abs(order)>=.045*torso && separation(right,15)*order>0 &&
        kotlin.math.abs(separation(right,15))>=.045*torso && separation(center,15)*order<0 &&
        listOf(left,center,right).all { separation(it,13)>=.25*torso }
    val handsClose = listOf(left, right).all { frame ->
        val points = checkNotNull(frame.imageLandmarks)
        (point(points[15], true)-point(points[16], true)).length() < .35*torso
    }
    if (!labelSwap && !handsClose) return null

    fun relative(f: MotionFrame, joint: Int, shoulder: Int, planar: Boolean): Vec3 {
        val points=if (planar) f.imageLandmarks!! else f.landmarks!!
        return point(points[joint],planar)-point(points[shoulder],planar)
    }
    fun predicted(joint: Int, shoulder: Int, planar: Boolean): Vec3 =
        relative(left,joint,shoulder,planar)*(1-t)+relative(right,joint,shoulder,planar)*t
    fun deviation(joint: Int, shoulder: Int, planar: Boolean) =
        (relative(center,joint,shoulder,planar)-predicted(joint,shoulder,planar)).length()
    fun falseExtension(side: Int): Boolean {
        val shoulder = 11+side
        val wrist = 15+side
        return handsClose && relative(center,wrist,shoulder,true).length() > 1.20*torso &&
            predicted(wrist,shoulder,true).length() < .65*torso &&
            deviation(wrist,shoulder,true) > .85*torso
    }
    val side = (0..1).singleOrNull { side ->
        val shoulder=11+side
        val wrist=15+side
        val travel=(relative(left,wrist,shoulder,true)-relative(right,wrist,shoulder,true)).length()
        (labelSwap || falseExtension(side)) && deviation(wrist,shoulder,true)>maxOf(.35*torso,1.45*travel) &&
            deviation(15+1-side,11+1-side,true)<.23*torso &&
            deviation(13+side,shoulder,true)<.32*torso && deviation(wrist,shoulder,false)>.11
    } ?: return null
    val wrist=15+side
    val shoulder=11+side
    val elbow=wrist-2
    val repairElbow = falseExtension(side)
    val joints=setOf(wrist,wrist+2,wrist+4,wrist+6) + if (repairElbow) setOf(elbow) else emptySet()
    fun repaired(points: List<MotionLandmark>, planar: Boolean): List<MotionLandmark> {
        val shift=predicted(wrist,shoulder,planar)-relative(center,wrist,shoulder,planar)
        val elbowShift = if (repairElbow) predicted(elbow,shoulder,planar)-relative(center,elbow,shoulder,planar) else shift
        return points.mapIndexed { i,p ->
            if (i !in joints) p else {
                val offset = if (i == elbow) elbowShift else shift
                p.copy(x=p.x+offset.x,y=p.y+offset.y,z=p.z+offset.z)
            }
        }
    }
    return center.copy(landmarks=repaired(world,false),imageLandmarks=repaired(screen,true)) to joints
}
