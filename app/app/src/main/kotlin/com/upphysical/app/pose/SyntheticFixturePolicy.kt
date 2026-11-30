package com.upphysical.app.pose

import java.util.UUID

/** Evidence comes from bounded local files, not request parameters. */
internal data class SyntheticFixtureClaim(
 val captureId:String,val sourceSha:String,val modelId:String,val modelSha:String,
 val actualManifestSha:String,val sidecarManifestSha:String,
 val actualIndexSha:String,val sidecarIndexSha:String,
 val generation:String,val sidecarGeneration:String,
 val actualChunks:Map<String,String>,val sidecarChunks:Map<String,String>,
 val declaredFramesMatch:Boolean,val ownedPaths:Boolean,
)

/** Additional debug-only trust never changes the normal learned-model registry. */
internal class SyntheticFixturePolicy(
 private val pinnedSources:Map<String,String>,private val modelId:String,private val modelSha:String,
 private val enabled:Boolean=true,
) {
 fun accepts(c:SyntheticFixtureClaim):Boolean {
  if(!enabled||pinnedSources[c.captureId]!=c.sourceSha||c.modelId!=modelId||c.modelSha!=modelSha||!c.declaredFramesMatch||!c.ownedPaths)return false
  val sha=Regex("[0-9a-f]{64}")
  if(listOf(c.sourceSha,c.modelSha,c.actualManifestSha,c.actualIndexSha).any{!it.matches(sha)})return false
  if(c.actualManifestSha!=c.sidecarManifestSha||c.actualIndexSha!=c.sidecarIndexSha||c.generation!=c.sidecarGeneration)return false
  val suffix=c.generation.removePrefix(c.captureId+"-")
  if(suffix==c.generation||runCatching{UUID.fromString(suffix).toString()!=suffix}.getOrDefault(true))return false
  if(c.actualChunks.isEmpty()||c.actualChunks!=c.sidecarChunks||c.actualChunks.any{(name,value)->!name.matches(Regex("chunk-[0-9]{8}\\.json"))||!value.matches(sha)})return false
  return true
 }
}
