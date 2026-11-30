package com.upphysical.app.motionviewer

import android.content.Context
import android.os.Debug
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.pose.LocalMotionRepository
import com.upphysical.motion.*
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

/** Numeric source-PTS CPU/lookup evidence only; no media or source writes. Matches the normal
 * IO preparation -> shared stable base -> landing pipeline. This is not an interactive FPS test. */
internal fun profileRigStability(context:Context,capture:String):String=runBlocking(Dispatchers.IO) {
    val manifest=CaptureRepository(context).store.read(capture)
    val source=checkNotNull(LocalMotionRepository(context).openSaved(manifest))
    val planner=AthleteLandingPlanner.fromGlb(context.assets.open("athlete.glb").use { it.readBytes() },source)
    data class Timing(val wall:Double,val cpu:Double,val raw:Long,val windows:Long)
    var empty=0;var corrected=0;var repaired=0;var maxExtra=0.0
    fun lookup(us:Long):Timing {
        val before=planner.stable.statistics();val cpu=Debug.threadCpuTimeNanos();val start=System.nanoTime()
        val display=source.viewerPoseAt(us)
        val sample=planner.stable.sampleAt(display.referenceUs ?: us,if(display.referenceUs==null)display else null)
        val correction=if(display.referenceUs==null)planner.correctionAt(us)else null
        val result=correction?.apply(sample.result) ?: sample.result
        val elapsed=(System.nanoTime()-start)/1e6;val usedCpu=(Debug.threadCpuTimeNanos()-cpu)/1e6
        val after=planner.stable.statistics()
        if(result.transforms.isEmpty())empty++
        if(sample.correctionDegrees.isNotEmpty())corrected++
        if(sample.isolatedRepairs.isNotEmpty())repaired++
        maxExtra=maxOf(maxExtra,sample.correctionDegrees.values.maxOrNull() ?: 0.0)
        check(result.correctives.all { it.isFinite() && it in 0f..1f })
        check(result.transforms.values.all { m->m.all(Float::isFinite) })
        return Timing(elapsed,usedCpu,after.getValue("rawEvaluations")-before.getValue("rawEvaluations"),after.getValue("windowLookups")-before.getValue("windowLookups"))
    }
    val cold=lookup(minOf(4_500_000L,source.durationUs))
    val count=((source.durationUs*30+999_999)/1_000_000).toInt().coerceAtMost(300)
    val sequential=(0 until count).map { i->lookup(i*1_000_000L/30) }
    val count60=((source.durationUs*60+999_999)/1_000_000).toInt().coerceAtMost(600)
    val sequential60=(0 until count60).map { i->lookup(i*1_000_000L/60) }
    val hot=(0 until 64).map { i ->
        val us=(count-1-i%32).coerceAtLeast(0)*1_000_000L/30
        val start=System.nanoTime();planner.stable.sampleAt(us);(System.nanoTime()-start)/1e6
    }
    val seek=listOf(.9,.1,.5,.2,.8,.3,.7,.4).map { lookup((source.durationUs*it).toLong()) }
    fun distribution(values:List<Double>)=buildJsonObject {
        val sorted=values.sorted()
        put("p50_ms",sorted[((sorted.size-1)*.5).toInt()]);put("p95_ms",sorted[((sorted.size-1)*.95).toInt()]);put("max_ms",sorted.last())
    }
    val stats=planner.stable.statistics()
    check(stats.getValue("rawCacheSize")<=128 && stats.getValue("filteredCacheSize")<=96 && stats.getValue("resultCacheSize")<=96)
    val json=buildJsonObject {
        put("capture_id",capture);put("duration_us",source.durationUs);put("neutral_lower_reference",source.neutralLowerBody)
        put("note","IO-thread wall and thread CPU lookup timings; not interactive FPS or physical accuracy")
        put("cold_wall_ms",cold.wall);put("cold_cpu_ms",cold.cpu)
        put("sequential_full_lookup",distribution(sequential.map { it.wall }));put("sequential_cpu",distribution(sequential.map { it.cpu }))
        put("sequential_60hz_full_lookup",distribution(sequential60.map { it.wall }));put("sequential_60hz_cpu",distribution(sequential60.map { it.cpu }));
        put("cached_result_lookup",distribution(hot));put("random_seek_full_lookup",distribution(seek.map { it.wall }))
        put("sequential_queries",count);put("sequential_60hz_queries",count60);put("all_queries_empty_rigs",empty);put("corrected_queries",corrected);put("repair_queries",repaired);put("max_added_degrees",maxExtra)
        put("max_new_raw_evaluations_per_sequential_query",sequential.maxOf { it.raw });put("max_window_lookups_per_sequential_query",sequential.maxOf { it.windows })
        put("statistics",buildJsonObject { for((key,value)in stats)put(key,value) })
    }
    File(context.cacheDir,"rig-stability-timing.json").writeText(json.toString())
    "PASS sequential30=$count sequential60=$count60 empty=$empty coldMs=${cold.wall} hot=${distribution(hot)} sequential=${distribution(sequential.map { it.wall })} archive=rig-stability-timing.json"
}
