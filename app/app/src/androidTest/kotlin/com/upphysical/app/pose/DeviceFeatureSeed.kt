package com.upphysical.app.pose

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.upphysical.app.tennis.match.*
import com.upphysical.capture.*
import com.upphysical.motion.*
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString

/** Explicit persistent synthetic fixtures. Never deletes or overwrites a capture. */
internal suspend fun seedDeviceFeatures(test:Context,app:Context):String=withContext(Dispatchers.IO){
 val spec=DeviceFeatureFixtureTrust.spec(app)
 val testSpec=test.assets.open("device-feature-v1/spec.json").use{it.readBytes()}
 check(seedSha(testSpec)==DeviceFeatureFixtureTrust.SPEC_SHA){"App and test fixture declarations differ"}
 val seedRoot=File(app.filesDir,"device-feature-seed-v1");check(seedRoot.isDirectory||seedRoot.mkdirs())
 RandomAccessFile(File(seedRoot,"seed.lock"),"rw").use{lease->
  val lock=checkNotNull(lease.channel.tryLock()){"Another seed operation is active"}
  try{
   val captureStore=CaptureStore(File(app.filesDir,"captures"))
   val motionStore=MotionArtifactStore(File(app.filesDir,"derived-motion"))
   val matchStore=MatchReviewStore(File(app.filesDir,"match-reviews-v1"))
   val rows=spec.fixtures.map{fixture->
    currentCoroutineContext().ensureActive()
    val expected=fixture.manifest();val directory=File(captureStore.root,fixture.captureId)
    if(directory.exists()){
     check(captureStore.read(fixture.captureId)==expected){"Existing TEST capture metadata differs; refusing overwrite"}
     check(seedSha(captureStore.video(fixture.captureId).readBytes())==fixture.videoSha256){"Existing TEST video differs"}
    }else{
     val handle=captureStore.begin(fixture.draft())
     test.assets.open(fixture.videoAsset).use{input->handle.video.outputStream().use{output->input.copyTo(output)}}
     check(handle.video.length()==fixture.videoBytes&&seedSha(handle.video.readBytes())==fixture.videoSha256)
     captureStore.markSourceComplete(fixture.captureId)
     check(captureStore.complete(fixture.draft()){expected.video}==expected)
    }
    val video=captureStore.video(fixture.captureId)
    val actualPts=decodeSeedPts(video)
    check(actualPts.size==fixture.expectedPtsUs.size&&actualPts.indices.all{kotlin.math.abs(actualPts[it]-fixture.expectedPtsUs[it])<=1}){"Actual decoded PTS differ from the declaration"}
    var motion:OpenedMotionArtifact?=null
    if(fixture.frames.isNotEmpty()){
     motion=motionStore.open(fixture.captureId)
     if(motion==null){
      check(!File(app.filesDir,"derived-motion/runs").listFiles().orEmpty().any{it.name.startsWith(fixture.captureId+"-")}){"Unpublished TEST generation exists; refusing replacement"}
      val frames=fixture.frames.mapIndexed{i,declared->MotionFrame(actualPts[i],declared.world.map(::seedLandmark),declared.image.map(::seedLandmark))}
      val preview=MotionPreview(captureId=fixture.captureId,sourceSha256=fixture.videoSha256,modelId=spec.modelId,modelSha256=DeviceFeatureFixtureTrust.SPEC_SHA,durationUs=fixture.durationMs*1000,frames=frames,maxAnalysisFps=fixture.fps)
      val writer=motionStore.writer(fixture.captureId);writer.append(preview);motionStore.publish(writer.finish(preview.durationUs));motion=checkNotNull(motionStore.open(fixture.captureId))
     }
     check(DeviceFeatureFixtureTrust.framesMatch(motion,fixture)){"Existing TEST trajectory differs; refusing overwrite"}
    }
    var reviewSha:String?=null
    if(fixture.kind!="wave"){
     val expectedReview=MatchReview(captureId=fixture.captureId,sourceSha256=fixture.videoSha256,durationMs=fixture.durationMs,mode=if(fixture.kind=="singles")MatchMode.SINGLES else MatchMode.DOUBLES,courtCorners=fixture.courtCorners,players=fixture.players,events=fixture.events)
     expectedReview.validate();val existing=matchStore.load(fixture.captureId,fixture.videoSha256,fixture.durationMs)
     if(existing==null)matchStore.save(expectedReview) else check(existing==expectedReview){"Existing TEST court marks differ; refusing overwrite"}
     check(matchStore.load(fixture.captureId,fixture.videoSha256,fixture.durationMs)==expectedReview)
     reviewSha=seedSha(File(app.filesDir,"match-reviews-v1/${fixture.captureId}.json").readBytes())
    }
    SeedInventoryRow(captureId=fixture.captureId,sourceSha=fixture.videoSha256,manifestSha=seedSha(File(directory,"manifest.json").readBytes()),generation=motion?.generationDirectory?.name,indexSha=motion?.let{seedSha(File(it.generationDirectory,"index.json").readBytes())},chunks=motion?.let{saved->saved.index.chunks.associate{it.fileName to seedSha(File(saved.generationDirectory,it.fileName).readBytes())}}.orEmpty(),reviewSha=reviewSha,decodedPtsUs=actualPts)
   }
   val inventory=SeedInventory(specSha=DeviceFeatureFixtureTrust.SPEC_SHA,rows=rows)
   val file=File(seedRoot,"inventory.json");val bytes=SeedFixtureJson.encodeToString(inventory).toByteArray()
   if(file.exists())check(file.readBytes().contentEquals(bytes)){"TEST inventory differs; refusing overwrite"}
   else{
    val temporary=File.createTempFile("inventory-",".part",seedRoot)
    try{FileOutputStream(temporary).use{it.write(bytes);it.fd.sync()};Files.move(temporary.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE)}finally{temporary.delete()}
   }
   rows.forEach{row->
    val fixture=spec.fixtures.single{it.captureId==row.captureId}
    check(captureStore.read(row.captureId)==fixture.manifest())
    if(fixture.frames.isNotEmpty())check(DeviceFeatureFixtureTrust.accepts(app,fixture.manifest(),checkNotNull(motionStore.open(row.captureId))))
   }
   "SEEDED TEST_ONLY retained=3 ids=${rows.joinToString(","){it.captureId}} specSHA=${DeviceFeatureFixtureTrust.SPEC_SHA} inventorySHA=${seedSha(bytes)} existing_capture_overwrites=0 actualDecodedPTS=true synthetic_not_model_prediction=true"
  }finally{lock.release()}
 }
}

private fun seedLandmark(v:List<Double>):MotionLandmark{require(v.size==4);return MotionLandmark(v[0],v[1],v[2],v[3])}
private fun seedSha(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it.toInt() and 255)}

/** Read actual MediaCodec output PTS; never label nominal i/fps as decoded time. */
private suspend fun decodeSeedPts(file:File):List<Long> =withTimeout(10_000){
 val extractor=MediaExtractor();var codec:MediaCodec?=null
 try{
  extractor.setDataSource(file.absolutePath);val track=(0 until extractor.trackCount).single{extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/")==true};extractor.selectTrack(track)
  val format=extractor.getTrackFormat(track);val decoder=MediaCodec.createDecoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)));codec=decoder
  decoder.configure(format,null,null,0);decoder.start();var inputEnded=false;var outputEnded=false;val times=mutableListOf<Long>();val info=MediaCodec.BufferInfo()
  while(!outputEnded){
   currentCoroutineContext().ensureActive()
   if(!inputEnded){val slot=decoder.dequeueInputBuffer(10_000);if(slot>=0){val buffer=checkNotNull(decoder.getInputBuffer(slot));val count=extractor.readSampleData(buffer,0);if(count<0){decoder.queueInputBuffer(slot,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);inputEnded=true}else{decoder.queueInputBuffer(slot,0,count,extractor.sampleTime,0);extractor.advance()}}}
   val slot=decoder.dequeueOutputBuffer(info,10_000)
   if(slot>=0){if(info.size>0&&info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0)times+=info.presentationTimeUs;outputEnded=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0;decoder.releaseOutputBuffer(slot,false)}
  }
  check(times.size==90&&times.first()==0L&&times.zipWithNext().all{it.first<it.second});times
 }finally{runCatching{codec?.stop()};codec?.release();extractor.release()}
}
