package com.upphysical.motion

/** Storage-layout invariant, bounded display convention. Sample the same global PTS schedule
 * for legacy and chunked recordings; never confuse repeated floor-frame lookups with witnesses.
 * This does not certify that every unsampled instant lacks lower-body observations. */
internal fun neutralLowerReference(totalFrames:Long,firstUs:Long,lastUs:Long,at:(Long)->MotionFrame?):Boolean {
    val count=minOf(32L,totalFrames).toInt()
    if(count<24)return false
    val samples=linkedMapOf<Long,MotionFrame>()
    for(i in 0 until count) {
        val us=firstUs+(lastUs-firstUs)*i/(count-1)
        val frame=at(us) ?: continue
        samples[frame.timestampUs]=frame
    }
    var torsos=0;var upright=0;var lowerSeen=0
    for(frame in samples.values) {
        val image=frame.imageLandmarks ?: continue
        if(!listOf(11,12,23,24).all(frame::visibleInSource))continue
        torsos++
        val dx=(image[11].x+image[12].x-image[23].x-image[24].x)*.5
        val dy=(image[11].y+image[12].y-image[23].y-image[24].y)*.5
        if(dy<-.035 && kotlin.math.abs(dx)<-.5*dy)upright++
        if((0..1).any { s -> frame.visibleInSource(25+s) &&
                (frame.visibleInSource(27+s) || frame.visibleInSource(29+s) || frame.visibleInSource(31+s)) })lowerSeen++
    }
    return torsos>=24 && upright*10>=torsos*9 && lowerSeen==0
}

/** Protect real lower-body observations that fall between the bounded profile samples. A cosine
 * confidence envelope around recorded PTS fades the prior out continuously instead of switching
 * the pelvis at an instantaneous visibility threshold. Missing people/cuts terminate each side. */
fun MotionFrameSource.neutralLowerWeightAt(us:Long):Double=neutralLowerWeightAt(us,null)

fun MotionFrameSource.neutralLowerWeightAt(us:Long,displayedFrame:MotionFrame?):Double {
    if(!neutralLowerBody)return 0.0
    // Only an already permitted display bridge may supply missing-current evidence. This
    // never creates a new bridge or borrows across a missing person/cut on its own.
    val current=displayedFrame ?: frameAt(us) ?: return 1.0
    if(current.landmarks==null)return 1.0
    fun strength(frame:MotionFrame):Double {
        val image=frame.imageLandmarks ?: return 0.0
        val world=frame.landmarks ?: return 0.0
        fun confidence(id:Int)=if(image[id].x in 0.0..1.0 && image[id].y in 0.0..1.0)
            minOf(image[id].visibility,world[id].visibility) else 0.0
        val value=(0..1).maxOf { s -> minOf(confidence(25+s),maxOf(confidence(27+s),confidence(29+s),confidence(31+s))) }
        val x=((value-.4)/.35).coerceIn(0.0,1.0)
        val lower=x*x*(3-2*x)
        // A short real horizontal/inverted phase can fall between global profile samples.
        // Only the independent image up direction vetoes this prior; a large estimated
        // world-depth pitch by itself must not feed the original tilt noise back in.
        val orientation=if(listOf(11,12,23,24).all { confidence(it)>=.6 }) {
            val dx=(image[11].x+image[12].x-image[23].x-image[24].x)*.5
            val dy=(image[11].y+image[12].y-image[23].y-image[24].y)*.5
            val length=kotlin.math.hypot(dx,dy)
            val cosine=if(length<.035)0.0 else -dy/length
            val q=((.85-cosine)/.3).coerceIn(0.0,1.0)
            q*q*(3-2*q)
        } else 0.0
        return maxOf(lower,orientation)
    }
    var evidence=0.0
    fun observe(frame:MotionFrame) {
        val dt=kotlin.math.abs(frame.timestampUs-us)
        if(dt>150_000)return
        val kernel=.5+.5*kotlin.math.cos(kotlin.math.PI*dt/150_000.0)
        evidence=maxOf(evidence,strength(frame)*kernel)
    }
    observe(current)
    for(direction in listOf(-1,1)) {
        var previous=current
        for(step in 0 until 10) {
            val frame=if(direction<0)frameAt(previous.timestampUs-1) else
                nextRecordedUs(previous.timestampUs,minOf(durationUs,us+150_000))?.let(::frameAt)
            if(frame==null || kotlin.math.abs(frame.timestampUs-us)>150_000 || !compatibleTorso(current,frame))break
            if(frame.timestampUs==previous.timestampUs)break
            observe(frame);previous=frame
        }
    }
    return (1-evidence).coerceIn(0.0,1.0)
}
