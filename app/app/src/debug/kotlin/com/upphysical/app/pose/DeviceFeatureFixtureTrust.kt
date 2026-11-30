package com.upphysical.app.pose

import android.content.Context
import com.upphysical.app.tennis.match.ImagePoint
import com.upphysical.app.tennis.match.MatchEvent
import com.upphysical.app.tennis.match.PlayerMark
import com.upphysical.capture.*
import com.upphysical.motion.*
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal val SeedFixtureJson=Json{encodeDefaults=true;ignoreUnknownKeys=false;explicitNulls=true}
@Serializable internal data class DeclaredSeedFrame(val ordinal:Int,val world:List<List<Double>>,val image:List<List<Double>>)
@Serializable internal data class DeclaredSeedFixture(
 val captureId:String,val sessionId:String,val deviceId:String,val movement:String,val kind:String,
 val videoAsset:String,val videoSha256:String,val videoBytes:Long,val durationMs:Long,
 val width:Int,val height:Int,val fps:Int,val expectedPtsUs:List<Long>,val frames:List<DeclaredSeedFrame>,
 val courtCorners:List<ImagePoint> = emptyList(),val players:List<PlayerMark> = emptyList(),val events:List<MatchEvent> = emptyList(),
) {
 fun draft()=CaptureDraft(sessionId,captureId,Activity("테스트",movement),if(kind=="wave")"합성 정면" else "합성 전체 코트","import",CaptureDevice(deviceId,"SYNTHETIC","declared-fixture-v1"),"2026-11-18T00:00:00Z")
 fun manifest()=draft().complete(VideoInfo("video.mp4","video/mp4",videoBytes,videoSha256,durationMs,width,height,0,fps.toDouble(),audioRecorded=false))
}
@Serializable internal data class DeclaredSeedSpec(val schemaVersion:Int,val modelId:String,val generatorSha256:String,val provenance:String,val fixtures:List<DeclaredSeedFixture>)
@Serializable internal data class SeedInventoryRow(
 val captureId:String,val sourceSha:String,val manifestSha:String,val generation:String?=null,
 val indexSha:String?=null,val chunks:Map<String,String> = emptyMap(),val reviewSha:String?=null,val decodedPtsUs:List<Long>,
)
@Serializable internal data class SeedInventory(val schemaVersion:Int=1,val specSha:String,val rows:List<SeedInventoryRow>)

/** The signed debug APK's pinned declaration is the trust anchor, never a prefix. */
internal object DeviceFeatureFixtureTrust {
 const val SPEC_SHA="a3384ea9d44001f45538d93accaed1b1b5ad94dcb27dedca0fb5e8d4644191ca"
 private val ids=setOf("8f5e1d30-4618-4d31-9b75-202611180101","8f5e1d30-4618-4d31-9b75-202611180102","8f5e1d30-4618-4d31-9b75-202611180103")
 fun spec(context:Context):DeclaredSeedSpec{
  val bytes=context.assets.open("device-feature-v1/spec.json").use{it.readBytes()}
  check(bytes.size<=1_000_000&&sha(bytes)==SPEC_SHA){"Synthetic declaration changed"}
  return SeedFixtureJson.decodeFromString<DeclaredSeedSpec>(bytes.toString(Charsets.UTF_8)).also{
   check(it.schemaVersion==1&&it.modelId=="synthetic-device-feature-v1"&&it.fixtures.map{f->f.captureId}.toSet()==ids&&it.fixtures.size==3)
  }
 }
 fun accepts(context:Context,manifest:CaptureManifest,opened:OpenedMotionArtifact):Boolean=runCatching{
  if(manifest.captureId !in ids)return false
  val spec=spec(context);val fixture=spec.fixtures.single{it.captureId==manifest.captureId}
  if(fixture.frames.isEmpty()||manifest!=fixture.manifest())return false
  val captureRoot=File(context.filesDir,"captures").canonicalFile
  val capture=File(captureRoot,fixture.captureId)
  val video=File(capture,"video.mp4");val manifestFile=File(capture,"manifest.json")
  val runs=File(context.filesDir,"derived-motion/runs").canonicalFile
  val generation=opened.generationDirectory
  val seedRoot=File(context.filesDir,"device-feature-seed-v1").canonicalFile
  val sidecar=File(seedRoot,"inventory.json")
  if(!sidecar.isFile||sidecar.length() !in 1..65536)return false
  val inventoryBytes=sidecar.readBytes();val inventory=SeedFixtureJson.decodeFromString<SeedInventory>(inventoryBytes.toString(Charsets.UTF_8))
  if(inventory.schemaVersion!=1||inventory.specSha!=SPEC_SHA||inventory.rows.size!=3||inventory.rows.map{it.captureId}.toSet()!=ids)return false
  if(!inventoryBytes.contentEquals(SeedFixtureJson.encodeToString(inventory).toByteArray()))return false
  val row=inventory.rows.single{it.captureId==manifest.captureId}
  if(row.sourceSha!=fixture.videoSha256||row.decodedPtsUs.size!=fixture.expectedPtsUs.size)return false
  if(!video.isFile||video.length()!=fixture.videoBytes||sha(video.readBytes())!=fixture.videoSha256)return false
  if(!manifestFile.isFile||!manifestFile.readBytes().contentEquals(CaptureJson.encodeToString(fixture.manifest()).toByteArray()))return false
  val owned=listOf(capture,video,manifestFile,generation,sidecar).none{Files.isSymbolicLink(it.toPath())}&&
   capture.canonicalFile.parentFile==captureRoot&&capture.canonicalFile.name==fixture.captureId&&
   video.canonicalFile.parentFile==capture.canonicalFile&&manifestFile.canonicalFile.parentFile==capture.canonicalFile&&
   generation.canonicalFile.parentFile==runs&&sidecar.canonicalFile.parentFile==seedRoot
  val chunks=opened.index.chunks.associate{info->
   val f=File(generation,info.fileName);check(f.canonicalFile.parentFile==generation.canonicalFile&&!Files.isSymbolicLink(f.toPath())&&f.length() in 1..1_000_000)
   info.fileName to sha(f.readBytes())
  }
  val index=File(generation,"index.json")
  if(!index.isFile||index.length() !in 1..65536||Files.isSymbolicLink(index.toPath()))return false
  val claim=SyntheticFixtureClaim(manifest.captureId,manifest.video.sha256,opened.index.modelId,opened.index.modelSha256,
   sha(manifestFile.readBytes()),row.manifestSha,sha(index.readBytes()),row.indexSha?:"",generation.name,row.generation?:"",chunks,row.chunks,
   framesMatch(opened,fixture)&&readFrames(opened).map{it.timestampUs}==row.decodedPtsUs,owned)
  SyntheticFixturePolicy(spec.fixtures.associate{it.captureId to it.videoSha256},spec.modelId,SPEC_SHA).accepts(claim)
 }.getOrDefault(false)

 fun framesMatch(opened:OpenedMotionArtifact,fixture:DeclaredSeedFixture):Boolean=runCatching{
  val index=opened.index
  if(index.captureId!=fixture.captureId||index.sourceSha256!=fixture.videoSha256||index.modelId!="synthetic-device-feature-v1"||index.modelSha256!=SPEC_SHA||index.durationUs!=fixture.durationMs*1000||index.maxAnalysisFps!=fixture.fps)return false
  index.validate();val actual=readFrames(opened)
  if(actual.size!=fixture.frames.size||actual.size!=fixture.expectedPtsUs.size)return false
  actual.indices.all{i->
   val declared=fixture.frames[i];val frame=actual[i]
   declared.ordinal==i&&kotlin.math.abs(frame.timestampUs-fixture.expectedPtsUs[i])<=1&&
    frame.landmarks==declared.world.map(::landmark)&&frame.imageLandmarks==declared.image.map(::landmark)
  }
 }.getOrDefault(false)
 private fun readFrames(opened:OpenedMotionArtifact):List<MotionFrame>{
  check(opened.index.chunks.size==1)
  return opened.index.chunks.flatMapIndexed{ordinal,info->
   val file=File(opened.generationDirectory,info.fileName)
   check(file.canonicalFile.parentFile==opened.generationDirectory.canonicalFile&&file.length() in 1..1_000_000&&!Files.isSymbolicLink(file.toPath()))
   val raw=file.readBytes();val chunk=MotionJson.decodeFromString<MotionPreview>(raw.toString(Charsets.UTF_8));checkChunk(opened.index,ordinal,chunk)
   check(raw.contentEquals(MotionJson.encodeToString(chunk).toByteArray()))
   chunk.frames
  }
 }
 private fun landmark(v:List<Double>):MotionLandmark{check(v.size==4);return MotionLandmark(v[0],v[1],v[2],v[3])}
 private fun sha(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it.toInt() and 255)}
}
