package com.upphysical.app.motionviewer

import com.upphysical.motion.*
import kotlin.math.*

internal data class StableRigSample(val result:AthleteRetarget.Result,
    val correctionDegrees:Map<String,Double> = emptyMap(),val isolatedRepairs:Set<String> = emptySet(),
    val protectedBones:Set<String> = emptySet(),val lowerReferenceWeight:Double=0.0,val sourceInferred:Boolean=false,
    val anatomyAdjusted:Boolean=false)

/** Bounded, seekable pre-landing rig. Prepare/query on IO, never in a GL frame callback.
 * Source-time caches are accelerators only: result is independent of playback/query order. */
internal class StableRigPlanner(private val model:LandingRig,private val source:MotionFrameSource,
                               private val enabled:Boolean=true) {
    companion object {
        fun time(tick:Long)=tick/60*1_000_000+tick%60*1_000_000/60
        private fun tick(us:Long)=us/1_000_000*60+us%1_000_000*60/1_000_000
        private fun <T> lru(limit:Int)=object:LinkedHashMap<Long,T>(limit,.75f,true) {
            override fun removeEldestEntry(eldest:MutableMap.MutableEntry<Long,T>?)=size>limit
        }
        val parents=buildMap<String,String?> {
            put("Hips",null);put("Chest","Hips");put("Neck","Chest");put("Head","Neck")
            for(side in listOf("Left","Right")) {
                put(side+"Clavicle","Chest");put(side+"UpperArm",side+"Clavicle");put(side+"Forearm",side+"UpperArm");put(side+"Hand",side+"Forearm")
                put(side+"Thigh","Hips");put(side+"Shin",side+"Thigh");put(side+"Foot",side+"Shin")
            }
        }
        private val upper=parents.keys.filterNot { it=="Hips" || it.endsWith("Thigh") || it.endsWith("Shin") || it.endsWith("Foot") }.toSet()
        private val boneLandmarks=parents.keys.associateWith { name ->
            val side=if(name.startsWith("Right"))1 else 0
            when {
                name=="Hips"->listOf(23,24)
                name=="Chest"->listOf(11,12,23,24)
                name=="Neck"->listOf(11,12,7,8)
                name=="Head"->listOf(0,7,8)
                name.endsWith("Clavicle") || name.endsWith("UpperArm")->listOf(11+side,13+side)
                name.endsWith("Forearm")->listOf(13+side,15+side)
                name.endsWith("Hand")->listOf(15+side,17+side,19+side)
                name.endsWith("Thigh")->listOf(23+side,25+side)
                name.endsWith("Shin")->listOf(25+side,27+side)
                else->listOf(27+side,29+side,31+side)
            }
        }
    }
    private data class Raw(val result:AthleteRetarget.Result,val global:Map<String,RigRotation>,
        val confidence:Map<String,Double>,val motionConfidence:Map<String,Double>,val regularizationConfidence:Map<String,Double>,val valid:Boolean,val bridge:Boolean,
        val center:Vec3,val span:Double,val lowerWeight:Double,val armDepth:List<ArmDepth?>,
        val nativeImage:List<MotionLandmark>?,val observedShoes:Map<Int,Double>,val rigBlendBoundsUs:LongRange?)
    private data class ArmDepth(val frame:MotionFrame,val projection:Vec3,val depth:Double,val torsoLength:Double,val visibility:Double)
    private data class DepthOscillation(val startUs:Long,val endUs:Long,val strength:Double) {
        fun strengthAt(us:Long):Double {
            val distance = maxOf(startUs - us, us - endUs, 0L)
            return strength * (1 - rotationEase(distance.toDouble(), 0.0, 50_000.0))
        }
    }
    private data class Filtered(val rotations:Map<String,RotationCorrection>)
    private val rawCache=lru<Raw>(128)
    private val filteredCache=lru<Filtered>(96)
    private val resultCache=lru<StableRigSample>(96)
    private var rawEvaluations=0L;private var filteredEvaluations=0L;private var windowLookups=0L;private var nativeLookups=0L
    @Synchronized fun statistics()=mapOf("rawEvaluations" to rawEvaluations,"filteredEvaluations" to filteredEvaluations,
        "windowLookups" to windowLookups,"nativeLookups" to nativeLookups,"rawCacheSize" to rawCache.size.toLong(),"filteredCacheSize" to filteredCache.size.toLong(),"resultCacheSize" to resultCache.size.toLong())

    private fun raw(us:Long,display:ViewerPose?=null):Raw=rawCache.getOrPut(us) {
        rawEvaluations++
        val view=display ?: source.viewerPoseAt(us)
        val result=model.retarget.evaluate(view.avatar)
        val global=linkedMapOf<String,RigRotation>()
        for((name,parent)in parents)result.transforms[name]?.let { m ->
            global[name]=(parent?.let(global::get) ?: RigRotation.identity)*RigRotation.fromMatrix(m)
        }
        val frame=source.frameAt(us)
        val bridge=view.referenceUs==null && view.sample?.inferred==true && view.sample.frame.landmarks!=null
        val world=if(bridge)null else frame?.landmarks
        val image=if(bridge)null else frame?.imageLandmarks
        val displayWorld=if(bridge)view.sample!!.frame.landmarks else world
        val displayImage=if(bridge)view.sample!!.frame.imageLandmarks else image
        fun confidence(ids:List<Int>,points:List<MotionLandmark>?=world,screen:List<MotionLandmark>?=image):Double=
            if(points==null || screen==null)0.0 else ids.minOf { id ->
                if(screen[id].x in 0.0..1.0 && screen[id].y in 0.0..1.0)min(points[id].visibility,screen[id].visibility) else 0.0
            }
        val confidences=boneLandmarks.mapValues { (_,ids)->confidence(ids) }
        val torso=listOf(11,12,23,24)
        val good=displayImage!=null && displayWorld!=null && confidence(torso,displayWorld,displayImage)>=.6 && view.referenceUs==null && (bridge || world!=null)
        val center=if(displayImage==null)Vec3.ZERO else torso.map { Vec3(displayImage[it].x,displayImage[it].y,0.0) }.reduce(Vec3::plus)*.25
        val span=if(displayImage==null)0.0 else hypot(torso.maxOf { displayImage[it].x }-torso.minOf { displayImage[it].x },torso.maxOf { displayImage[it].y }-torso.minOf { displayImage[it].y })
        val effective=confidences.toMutableMap()
        if(view.lowerReferenceWeight>0)effective["Hips"]=min(confidences.getValue("Hips"),1-.85*view.lowerReferenceWeight)
        val regularization=if(bridge)boneLandmarks.mapValues { (_,ids)->confidence(ids,displayWorld,displayImage) }.toMutableMap() else effective.toMutableMap()
        if(view.lowerReferenceWeight>0)regularization["Hips"]=min(regularization.getValue("Hips"),1-.85*view.lowerReferenceWeight)
        // A validated bridge already carries the minimum endpoint visibility. Reuse that
        // solely as coherent-motion protection support; fitting confidence remains zero,
        // and raw source visibility/coverage and inferred provenance remain unchanged.
        val motionSupport=if(bridge)boneLandmarks.mapValues { (_,ids)->confidence(ids,displayWorld,displayImage) } else confidences
        val armDepth = if (frame?.timestampUs == us && world != null && image != null && span > .025) {
            fun point(joint: Int) = world[joint].let { Vec3(it.x, it.y, it.z) }
            val torsoLength = ((point(11) + point(12) - point(23) - point(24)) * .5).length()
            (0..1).map { side ->
                val shoulder = 11 + side
                val wrist = 15 + side
                val visibility = confidence(listOf(shoulder, 13 + side, wrist))
                if (torsoLength < .15 || visibility <= .5) null else ArmDepth(
                    frame,
                    Vec3(image[wrist].x - image[shoulder].x, image[wrist].y - image[shoulder].y, 0.0),
                    world[wrist].z - world[shoulder].z, torsoLength, visibility,
                )
            }
        } else emptyList()
        val observedShoes = if (frame == null || bridge || view.referenceUs != null) emptyMap() else
            view.avatar.shoes.associate { shoe ->
                val side = shoe.fromId - 29
                side to confidence(listOf(23+side,25+side,27+side,29+side,31+side))
            }
        Raw(result,global,effective,motionSupport,regularization,good,bridge,center,span,view.lowerReferenceWeight,
            armDepth,image.takeIf { frame?.timestampUs==us },observedShoes,view.sample?.rigBlendBoundsUs)
    }
    private fun compatible(a:Raw,b:Raw)=a.valid && b.valid && min(a.span,b.span)>.025 &&
        b.span/a.span in .7..1.43 && (a.center-b.center).length()<=.025+.5*min(a.span,b.span)

    /** Screen evidence is relative to the observed torso, so a translating person does not
     * mask a stationary joint. Interpolated or inferred image rows cannot support this check. */
    private fun quietProjection(samples:List<Raw>,name:String):Double {
        if(samples.isEmpty())return 0.0
        val confidence=samples.minOf { it.confidence.getValue(name) }
        if(confidence<=.6)return 0.0
        val reference=samples.first()
        val image=checkNotNull(reference.nativeImage)
        val movement=samples.maxOf { state ->
            val points=checkNotNull(state.nativeImage)
            val dx=state.center.x-reference.center.x
            val dy=state.center.y-reference.center.y
            boneLandmarks.getValue(name).maxOf { id ->
                hypot(points[id].x-image[id].x-dx,points[id].y-image[id].y-dy)/min(state.span,reference.span)
            }
        }
        return rotationEase(confidence,.6,.82)*(1-rotationEase(movement,.035,.10))
    }

    /** Consecutive depth reversals with little corresponding screen motion. One fast depth
     * change or turnaround does not qualify. Only native observed rows can support this prior. */
    private fun depthOscillations(native:List<Pair<Long,Raw>>,side:Int):List<DepthOscillation> =
        native.windowed(4).mapNotNull { window ->
            val offsets = window.zipWithNext { a, b -> b.first - a.first }
            if (offsets.any { it !in 1..40_000 }) return@mapNotNull null
            val points = window.map { it.second.armDepth.getOrNull(side) ?: return@mapNotNull null }
            val depth = points.zipWithNext { a, b -> b.depth - a.depth }
            if (depth[0] * depth[1] >= 0 || depth[1] * depth[2] >= 0) return@mapNotNull null
            val projection = points.zipWithNext { a, b -> (a.projection - b.projection).length() }.max()
            val smallestDepthStep = depth.minOf(::abs) / points.map(ArmDepth::torsoLength).average()
            val visible = rotationEase(points.minOf(ArmDepth::visibility), .50, .65)
            val strength = visible * rotationEase(smallestDepthStep, .09, .20) *
                (1 - rotationEase(projection / window.minOf { it.second.span }, .045, .12))
            if (strength == 0.0 || !points.zipWithNext().all { (a, b) -> compatibleTorso(a.frame, b.frame) }) return@mapNotNull null
            DepthOscillation(window.first().first, window.last().first, strength)
        }

    private fun filtered(index:Long):Filtered=filteredCache.getOrPut(index) {
        filteredEvaluations++
        val us=time(index);val current=raw(us)
        if(!current.valid || current.global.isEmpty())return@getOrPut Filtered(emptyMap())
        val samples=mutableListOf(us to current)
        for(direction in listOf(-1,1))for(step in 1..9) {
            val t=time(index+direction*step)
            if(t !in 0..source.durationUs)break
            windowLookups++
            val next=raw(t)
            if(!compatible(current,next))break
            samples+=t to next
        }
        samples.sortBy { it.first }
        // Native recorded timestamps are independent of the 60 Hz fitting grid. Keep
        // their adjacent-step ambiguity evidence so a 30 Hz pi step cannot be hidden by
        // interpolation. Work is bounded even for malformed/high-density sources.
        val native=mutableListOf<Pair<Long,Raw>>()
        var nativeUs=source.frameAt(samples.first().first)?.timestampUs
            ?: source.nextRecordedUs(samples.first().first-1,samples.last().first)
        var overflow=false
        while(nativeUs!=null && nativeUs<=samples.last().first) {
            if(native.size>=32) { overflow=true;break }
            nativeLookups++
            val state=raw(nativeUs)
            if(!compatible(current,state))break
            native+=nativeUs to state
            val following=source.nextRecordedUs(nativeUs,samples.last().first)
            if(following!=null && following<=nativeUs) { overflow=true;break }
            nativeUs=following
        }
        val armOscillations = if (overflow) List(2) { emptyList() } else (0..1).map { depthOscillations(native,it) }
        val close=native.filter { abs(it.first-us)<=85_000 }
        val screenSamples=if(!overflow && close.size>=3 && close.first().first<us && close.last().first>us &&
            close.all { it.second.nativeImage!=null } && close.zipWithNext().all { (a,b)->b.first-a.first<=45_000 })
            close.map { it.second } else emptyList()
        Filtered(parents.keys.mapNotNull { name ->
            val depthPrior = if (name.endsWith("UpperArm") || name.endsWith("Forearm") || name.endsWith("Hand")) {
                armOscillations[if (name.startsWith("Right")) 1 else 0]
            } else emptyList()
            val observations=samples.mapNotNull { (t,state)->state.global[name]?.let {
                val strength = depthPrior.maxOfOrNull { oscillation -> oscillation.strengthAt(t) } ?: 0.0
                val confidence = state.regularizationConfidence.getValue(name)
                RotationObservation(t,it,state.confidence.getValue(name),state.motionConfidence.getValue(name)*(1-strength),
                    confidence - maxOf(0.0, confidence - .38) * strength)
            } }
            val nativeMax=if(overflow)Math.PI else native.zipWithNext().maxOfOrNull { (a,b)->
                val left=a.second.global[name];val right=b.second.global[name]
                if(left==null || right==null)Math.PI else left.distance(right)
            } ?: 0.0
            val quiet=quietProjection(screenSamples,name)
            if(observations.isEmpty())null else name to stabilizeRotation(observations,us,nativeMax,quiet)
        }.toMap())
    }

    @Synchronized fun sampleAt(us:Long,display:ViewerPose?=null):StableRigSample=resultCache.getOrPut(us) {
        val base=raw(us,display)
        fun finish(result:AthleteRetarget.Result,corrections:Map<String,Double> = emptyMap(),
            repaired:Set<String> = emptySet(),protected:Set<String> = emptySet()):StableRigSample {
            val limited=if(enabled)model.anatomy.constrain(result,base.observedShoes) else result
            return StableRigSample(limited,corrections,repaired,protected,base.lowerWeight,base.bridge,limited!==result)
        }
        if(!enabled || !base.valid || base.result.transforms.isEmpty())return@getOrPut finish(base.result)
        base.rigBlendBoundsUs?.let { bounds ->
            blendMeasuredRigs(us,bounds)?.let { return@getOrPut finish(it) }
        }
        val index=tick(us);val start=time(index);val next=time(index+1)
        val a=filtered(index);val b=if(us==start)a else filtered(index+1)
        val fraction=if(us==start)0.0 else (us-start).toDouble()/(next-start)
        val target=base.global.toMutableMap();val corrections=linkedMapOf<String,Double>();val repaired=mutableSetOf<String>();val protected=mutableSetOf<String>()
        for(name in parents.keys) {
            val original=base.global[name] ?: continue
            val left=a.rotations[name] ?: continue;val right=b.rotations[name] ?: left
            val repair=left.repairStrength*(1-fraction)+right.repairStrength*fraction
            val support=1-(left.ambiguityProtection*(1-fraction)+right.ambiguityProtection*fraction)
            val interpolationSupport=1-rotationEase(Math.toDegrees(left.rotation.distance(right.rotation)),145.0,175.0)
            var rotation=left.rotation.mix(right.rotation,fraction)
            var delta=(original.inverse()*rotation).log()
            var budget=left.budgetDegrees*(1-fraction)+right.budgetDegrees*fraction
            if(name !in upper) {
                // Bound changes to observed leg rotations before the existing landing solve.
                // The standing reference can retain its wider budget when observations are absent.
                val observedBudget=when {
                    name=="Hips" -> 10.0
                    name.endsWith("Foot") -> 12.0
                    else -> 18.0
                }
                budget=min(budget,observedBudget+(budget-observedBudget).coerceAtLeast(0.0)*base.lowerWeight)
            }
            val cap=Math.toRadians(budget)
            if(delta.length()>cap && delta.length()>1e-12)delta=delta*(cap/delta.length())
            val targetSupport=1-rotationEase(Math.toDegrees(original.distance(rotation)),145.0,175.0)
            val keep=rotationEase(min(left.motionProtection*(1-left.repairStrength),right.motionProtection*(1-right.repairStrength)),.9,1.0)
            rotation=original*RigRotation.exp(delta*((1-keep)*support*interpolationSupport*targetSupport))
            if(keep>.999 || support*interpolationSupport*targetSupport<1e-6)protected+=name
            val degrees=Math.toDegrees(original.distance(rotation))
            if(degrees>.001) {
                target[name]=rotation
                corrections[name]=degrees
            }
            if(repair>.5)repaired+=name
        }
        if(corrections.isEmpty())return@getOrPut finish(base.result,protected=protected)
        val output=base.result.transforms.toMutableMap()
        for((name,parent)in parents) {
            if(name !in corrections && parent !in corrections)continue
            val world=target[name] ?: continue
            val local=(parent?.let(target::get)?.inverse() ?: RigRotation.identity)*world
            val old=base.result.transforms.getValue(name)
            output[name]=local.basis().matrix(Vec3(old[12].toDouble(),old[13].toDouble(),old[14].toDouble()))
        }
        val morph=FloatArray(4)
        val chest=target.getValue("Chest").basis()
        for((sideIndex,side)in listOf("Left","Right").withIndex()) {
            val upperDirection=target.getValue(side+"UpperArm").basis().world(model.rest.getValue(side+"Forearm")).normalized()!!
            val foreDirection=target.getValue(side+"Forearm").basis().world(model.rest.getValue(side+"Hand")).normalized()!!
            val elevation=upperDirection.dot(chest.y).coerceIn(0.0,1.0)
            val flexion=acos(upperDirection.dot(foreDirection).coerceIn(-1.0,1.0))
            morph[sideIndex]=(elevation/.7071).coerceAtMost(1.0).toFloat()
            morph[2+sideIndex]=((flexion-Math.PI/6)/Math.toRadians(80.0)).coerceIn(0.0,1.0).toFloat()
        }
        finish(AthleteRetarget.Result(output,morph),corrections,repaired,protected)
    }

    /** Blend retargeted joints when low-confidence arms switch between estimate and observation at a gap. */
    private fun blendMeasuredRigs(us: Long, bounds: LongRange): AthleteRetarget.Result? {
        if (us <= bounds.first || us >= bounds.last) return null
        val first = sampleAt(bounds.first).result
        val last = sampleAt(bounds.last).result
        if (first.transforms.keys!=last.transforms.keys || first.correctives.size!=last.correctives.size) return null
        val t = (us-bounds.first).toDouble()/(bounds.last-bounds.first)
        val transforms = first.transforms.mapValues { (name,a) ->
            val b = last.transforms.getValue(name)
            val rotation = RigRotation.fromMatrix(a).mix(RigRotation.fromMatrix(b),t).basis()
            fun position(index: Int) = a[index].toDouble()+(b[index]-a[index])*t
            rotation.matrix(Vec3(position(12),position(13),position(14)))
        }
        val correctives = FloatArray(first.correctives.size) { index ->
            val start = first.correctives[index]
            (start+(last.correctives[index]-start)*t).toFloat()
        }
        return AthleteRetarget.Result(transforms,correctives)
    }
}
