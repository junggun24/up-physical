package com.upphysical.app.motionviewer

import com.upphysical.motion.Vec3
import kotlin.math.*

/** Unit quaternion. Log uses atan2 and a common hemisphere, including near pi; no sin(theta)
 * denominator or quaternion-sign interpolation. Coordinates represent a display rotation only. */
internal data class RigRotation(val w:Double,val x:Double,val y:Double,val z:Double) {
    fun normalized():RigRotation { val n=sqrt(w*w+x*x+y*y+z*z);return if(n<1e-12)identity else RigRotation(w/n,x/n,y/n,z/n) }
    operator fun unaryMinus()=RigRotation(-w,-x,-y,-z)
    operator fun times(b:RigRotation)=RigRotation(w*b.w-x*b.x-y*b.y-z*b.z,w*b.x+x*b.w+y*b.z-z*b.y,
        w*b.y-x*b.z+y*b.w+z*b.x,w*b.z+x*b.y-y*b.x+z*b.w).normalized()
    fun inverse()=RigRotation(w,-x,-y,-z).normalized()
    fun log():Vec3 {
        val q=normalized().let {
            val axis=listOf(it.x,it.y,it.z).maxBy { v->abs(v) }
            if(it.w< -1e-12 || (abs(it.w)<=1e-12 && axis<0))-it else it
        }
        val v=Vec3(q.x,q.y,q.z);val length=v.length()
        return if(length<1e-10)v*2.0 else v*(2*atan2(length,q.w)/length)
    }
    fun distance(b:RigRotation)=(inverse()*b).log().length()
    fun mix(b:RigRotation,t:Double)=this*exp((inverse()*b).log()*t)
    fun basis():Basis {
        val q=normalized();val a=q.w;val b=q.x;val c=q.y;val d=q.z
        return Basis(Vec3(1-2*(c*c+d*d),2*(b*c+a*d),2*(b*d-a*c)),
            Vec3(2*(b*c-a*d),1-2*(b*b+d*d),2*(c*d+a*b)),
            Vec3(2*(b*d+a*c),2*(c*d-a*b),1-2*(b*b+c*c)))
    }
    companion object {
        val identity=RigRotation(1.0,0.0,0.0,0.0)
        fun exp(v:Vec3):RigRotation { val a=v.length();val s=if(a<1e-10).5 else sin(a*.5)/a;return RigRotation(cos(a*.5),v.x*s,v.y*s,v.z*s).normalized() }
        fun from(b:Basis):RigRotation {
            val trace=b.x.x+b.y.y+b.z.z
            val q=when {
                trace>0->{val s=sqrt(trace+1)*2;RigRotation(s*.25,(b.y.z-b.z.y)/s,(b.z.x-b.x.z)/s,(b.x.y-b.y.x)/s)}
                b.x.x>b.y.y && b.x.x>b.z.z->{val s=sqrt(max(0.0,1+b.x.x-b.y.y-b.z.z))*2;RigRotation((b.y.z-b.z.y)/s,s*.25,(b.y.x+b.x.y)/s,(b.z.x+b.x.z)/s)}
                b.y.y>b.z.z->{val s=sqrt(max(0.0,1+b.y.y-b.x.x-b.z.z))*2;RigRotation((b.z.x-b.x.z)/s,(b.y.x+b.x.y)/s,s*.25,(b.z.y+b.y.z)/s)}
                else->{val s=sqrt(max(0.0,1+b.z.z-b.x.x-b.y.y))*2;RigRotation((b.x.y-b.y.x)/s,(b.z.x+b.x.z)/s,(b.z.y+b.y.z)/s,s*.25)}
            }
            return q.normalized()
        }
        fun fromMatrix(m:FloatArray):RigRotation {
            fun axis(i:Int)=Vec3(m[i].toDouble(),m[i+1].toDouble(),m[i+2].toDouble()).normalized()!!
            return from(Basis(axis(0),axis(4),axis(8)))
        }
    }
}

internal data class RotationObservation @JvmOverloads constructor(val us:Long,val rotation:RigRotation,val confidence:Double,val motionConfidence:Double=confidence,val regularizationConfidence:Double=confidence)
internal data class RotationCorrection(val rotation:RigRotation,val degrees:Double=0.0,val repaired:Boolean=false,val protectedMotion:Boolean=false,
    val repairStrength:Double=0.0,val motionProtection:Double=0.0,val ambiguityProtection:Double=0.0,val budgetDegrees:Double=0.0)

internal fun rotationEase(value:Double,start:Double,end:Double):Double {
    val x=((value-start)/(end-start)).coerceIn(0.0,1.0)
    return x*x*(3-2*x)
}

/** Source-time local polynomial regression on SO(3). Coherent observed motion is protected;
 * unsupported rotations receive a wider linear prior. Large isolated snaps are explicitly
 * estimated display repairs. A genuine identically sampled impulse is intrinsically ambiguous. */
@JvmOverloads
internal fun stabilizeRotation(input:List<RotationObservation>,centerUs:Long,nativeMaxStep:Double=0.0,
    quietProjection:Double=0.0):RotationCorrection {
    val current=input.firstOrNull { it.us==centerUs } ?: return RotationCorrection(input.first().rotation)
    val c=current.regularizationConfidence.coerceIn(0.0,1.0);val x=((c-.25)/.35).coerceIn(0.0,1.0)
    val u=1-x*x*(3-2*x)
    val radius=85_000+65_000*u
    val neighborhood=input.filter { abs(it.us-centerUs)<=170_000 }
    // Normalize 30 Hz observations onto the same physical 60 Hz grid used by the planner.
    // Interpolation introduces no observations/confidence and never fills an excessive gap.
    val dense=if(neighborhood.zipWithNext().any { (a,b)->b.us-a.us>25_000 }) {
        (-9..9).mapNotNull { k ->
            val time=centerUs+k*1_000_000L/60
            val exact=neighborhood.firstOrNull { it.us==time }
            if(exact!=null)exact else {
                val a=neighborhood.lastOrNull { it.us<time };val b=neighborhood.firstOrNull { it.us>time }
                if(a==null || b==null || b.us-a.us>40_000)null else {
                    val t=(time-a.us).toDouble()/(b.us-a.us)
                    RotationObservation(time,a.rotation.mix(b.rotation,t),min(a.confidence,b.confidence),min(a.motionConfidence,b.motionConfidence),min(a.regularizationConfidence,b.regularizationConfidence))
                }
            }
        }
    } else neighborhood
    val points=dense.filter { abs(it.us-centerUs)<=radius }
    if(points.size<3)return RotationCorrection(current.rotation)
    val i=points.indexOfFirst { it.us==centerUs }
    if(i<0)return RotationCorrection(current.rotation)
    val velocity=points.zipWithNext().map { (a,b)->a.rotation.basis().world((a.rotation.inverse()*b.rotation).log()) }
    val path=points.zipWithNext().sumOf { (a,b)->a.rotation.distance(b.rotation) }
    val reversals=velocity.zipWithNext().sumOf { (a,b)->
        val na=a.length();val nb=b.length()
        if(na<1e-12 || nb<1e-12)0.0 else rotationEase(-a.dot(b)/(na*nb),.2,.8)*
            (min(na,nb)/Math.toRadians(1.0)).coerceIn(0.0,1.0)
    }
    val neighbors=if(i>=2 && i+2<points.size)listOf(points[i-2],points[i-1],points[i+1],points[i+2])else emptyList()
    val entry=if(neighbors.size==4)min(current.rotation.distance(points[i-1].rotation),current.rotation.distance(points[i+1].rotation))else 0.0
    val disagreement=if(neighbors.size==4)neighbors.maxOf { a->neighbors.maxOf { b->a.rotation.distance(b.rotation) } }else Math.PI
    // Preserve recorded-step ambiguity before any resampling: a native 180-degree step
    // becomes two 90-degree steps on a denser grid, but that adds no axis evidence.
    val originalMax=neighborhood.zipWithNext().maxOfOrNull { (a,b)->a.rotation.distance(b.rotation) } ?: 0.0
    val maxDistance=max(nativeMaxStep,max(originalMax,points.zipWithNext().maxOfOrNull { (a,b)->a.rotation.distance(b.rotation) } ?: 0.0))
    // Shortest-arc direction is unobservable at pi. Fade all correction out before that
    // singularity instead of selecting opposite residual axes after a 0.2-degree perturbation.
    val support=1-rotationEase(Math.toDegrees(maxDistance),145.0,175.0)
    val repair=rotationEase(Math.toDegrees(entry),45.0,65.0)*
        (1-rotationEase(Math.toDegrees(disagreement),25.0,65.0))*support
    val protection=rotationEase(Math.toDegrees(path),20.0,40.0)*
        (1-rotationEase(reversals,1.0,1.5))*rotationEase(current.motionConfidence,.45,.6)
    // A steady screen trajectory can strengthen the filter only for repeated small
    // direction changes. A single turnaround or an ambiguous large rotation keeps its safeguards.
    val quietOscillation=quietProjection*rotationEase(reversals,1.0,2.0)*
        (1-rotationEase(Math.toDegrees(maxDistance),18.0,35.0))
    val fitUncertainty=max(u,.65*quietOscillation)
    // A common neighboring anchor prevents changing logarithm charts at a repair threshold.
    val reference=if(i>0)points[i-1].rotation else current.rotation
    val times=points.map { (it.us-centerUs)*1e-6 }
    // Unwrap the logarithm along adjacent short arcs, not against a single +/-pi chart.
    // A continuous 200-degree motion is not an ambiguous 180-degree one-frame jump.
    val referenceIndex=if(i>0)i-1 else i
    val values=MutableList(points.size){Vec3.ZERO}
    fun unwrap(index:Int,previous:Vec3):Vec3 {
        val direct=(reference.inverse()*points[index].rotation).log()
        val axis=direct.normalized() ?: previous.normalized() ?: Vec3(1.0,0.0,0.0)
        return (-2..2).map { k->direct+axis*(2*Math.PI*k) }.minBy { (it-previous).length() }
    }
    for(j in referenceIndex+1 until points.size)values[j]=unwrap(j,values[j-1])
    for(j in referenceIndex-1 downTo 0)values[j]=unwrap(j,values[j+1])
    val sigma=.04+.04*fitUncertainty
    val weights=points.mapIndexed { index,p->
        exp(-.5*(times[index]/sigma).pow(2))*max(.08,p.confidence)*(if(index==i)1-repair else 1.0)
    }
    fun fit(degree:Int):Vec3? {
        val size=degree+1;val matrix=Array(size){DoubleArray(size)};val rhs=Array(size){Vec3.ZERO}
        for(j in points.indices) {
            val powers=DoubleArray(size*2){k->times[j].pow(k)}
            for(a in 0 until size) {
                rhs[a]=rhs[a]+values[j]*(weights[j]*powers[a])
                for(b in 0 until size)matrix[a][b]+=weights[j]*powers[a+b]
            }
        }
        // Small pivoted system (at most 3x3); timestamps are seconds centered at the query.
        for(a in 0 until size) {
            val pivot=(a until size).maxBy { abs(matrix[it][a]) }
            if(abs(matrix[pivot][a])<1e-12)return null
            val row=matrix[a];matrix[a]=matrix[pivot];matrix[pivot]=row
            val value=rhs[a];rhs[a]=rhs[pivot];rhs[pivot]=value
            val scale=matrix[a][a];for(b in a until size)matrix[a][b]/=scale;rhs[a]=rhs[a]*(1/scale)
            for(k in 0 until size)if(k!=a) {
                val f=matrix[k][a];for(b in a until size)matrix[k][b]-=f*matrix[a][b]
                rhs[k]=rhs[k]-rhs[a]*f
            }
        }
        return rhs[0]
    }
    val linear=fit(1) ?: return RotationCorrection(current.rotation)
    val quadratic=fit(2) ?: linear
    val target=reference*RigRotation.exp(quadratic*(1-fitUncertainty)+linear*fitUncertainty)
    var delta=(current.rotation.inverse()*target).log()
    val budget=(8+82*u+10*quietOscillation)*(1-repair)+150*repair
    val cap=Math.toRadians(budget)
    if(delta.length()>cap)delta=delta*(cap/delta.length())
    val gain=.9*(1-protection*(1-repair))*support
    val result=current.rotation*RigRotation.exp(delta*gain)
    return RotationCorrection(result,Math.toDegrees(current.rotation.distance(result)),repair>.5,
        protection*(1-repair)>.999 || support<1e-6,repair,protection,1-support,budget*.9*support)
}
