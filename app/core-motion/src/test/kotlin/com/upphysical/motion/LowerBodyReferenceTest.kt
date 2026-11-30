package com.upphysical.motion

import kotlin.test.*

class LowerBodyReferenceTest {
    private fun frame(us:Long,lower:Double=.1):MotionFrame {
        val points=List(33) { id ->MotionLandmark(if(id%2==1)-.15 else .15,
            when(id){11,12->-.45;23,24->0.0;else->.5},if(id in 11..12).26 else 0.0,if(id in 25..32)lower else .95) }
        return MotionFrame(us,points,points.map { it.copy(x=.5+it.x*.4,y=.5+it.y*.4,z=0.0) })
    }
    private fun preview(frames:List<MotionFrame>)=MotionPreview(captureId="7911d026-2942-48cd-bf8b-f28b17b42d1e",sourceSha256="a".repeat(64),
        modelId="synthetic-lower-reference",modelSha256="b".repeat(64),durationUs=frames.last().timestampUs+1,frames=frames)
    private fun chunked(frames:List<MotionFrame>,gap:Long=100_000,loaded:(()->Unit)?=null):ChunkedMotionTimeline {
        val p=preview(frames.take(1)).copy(durationUs=frames.last().timestampUs+1)
        val info=frames.mapIndexed { i,f->MotionChunkInfo("chunk-%08d.json".format(i),f.timestampUs,f.timestampUs,1) }
        val index=MotionRecordingIndex(captureId=p.captureId,sourceSha256=p.sourceSha256,modelId=p.modelId,modelSha256=p.modelSha256,durationUs=p.durationUs,chunks=info)
        return ChunkedMotionTimeline(index,{ part->loaded?.invoke();p.copy(frames=listOf(frames[info.indexOf(part)])) },gap)
    }
    @Test fun profileUsesTheSameGlobalTimesForLegacyAndSingleFrameChunks() {
        for(n in listOf(31,60,435)) {
            val frames=(0 until n).map { frame(it*16_667L) }
            val legacy=MotionTimeline(preview(frames));val chunks=chunked(frames)
            assertTrue(legacy.neutralLowerBody);assertEquals(legacy.neutralLowerBody,chunks.neutralLowerBody)
            for(t in listOf(frames.last().timestampUs,0L,frames[n/2].timestampUs)) {
                assertEquals(legacy.neutralLowerWeightAt(t),chunks.neutralLowerWeightAt(t))
            }
        }
    }
    @Test fun repeatedFloorFramesAreNotMistakenForTwentyFourIndependentWitnesses() {
        val frames=(0..58).map { frame(it*1_000L) }+frame(1_000_000)
        assertFalse(MotionTimeline(preview(frames),2_000_000).neutralLowerBody)
        assertFalse(chunked(frames,2_000_000).neutralLowerBody)
    }
    @Test fun fullBodyEvidenceIsConservativeAndLongRecordingsKeepProfileReadsBounded() {
        assertFalse(MotionTimeline(preview((0..60).map { frame(it*16_667L,.95) })).neutralLowerBody)
        var reads=0;val frames=(0 until 6000).map { frame(it*16_667L) };val source=chunked(frames,loaded={reads++})
        assertTrue(source.neutralLowerBody);assertTrue(reads<=64,"Global profile must stay bounded: $reads")
        val initial=reads;assertTrue(source.neutralLowerBody);assertEquals(initial,reads)
    }
    @Test fun unsampledLowerConfidenceNearPointSixFadesThePriorContinuously() {
        val frames=(0 until 600).map { n->frame(n*16_667L,when(n){257->.55;258->.59;259->.61;260->.65;else->.1}) }
        val source=MotionTimeline(preview(frames));assertTrue(source.neutralLowerBody)
        val weights=(257..260).map { source.neutralLowerWeightAt(it*16_667L) }
        assertTrue(weights.zipWithNext().all { (a,b)->kotlin.math.abs(a-b)<.2 },"Reference cannot switch at visibility .6: $weights")
    }
}
