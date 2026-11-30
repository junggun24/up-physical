package com.upphysical.app.pose

import kotlin.test.*

class SyntheticFixturePolicyTest {
 private val source="1".repeat(64)
 private val model="2".repeat(64)
 private val capture="8f5e1d30-4618-4d31-9b75-202611180101"
 private fun claim()=SyntheticFixtureClaim(capture,source,"synthetic-device-feature-v1",model,"5".repeat(64),"5".repeat(64),"6".repeat(64),"6".repeat(64),"$capture-8f5e1d30-4618-4d31-9b75-202611180099","$capture-8f5e1d30-4618-4d31-9b75-202611180099",mapOf("chunk-00000000.json" to "a".repeat(64)),mapOf("chunk-00000000.json" to "a".repeat(64)),true,true)
 @Test fun onlyPinnedFixtureAndExactSidecarEvidenceAreAccepted(){
  val policy=SyntheticFixturePolicy(mapOf(capture to source),"synthetic-device-feature-v1",model)
  assertTrue(policy.accepts(claim()))
  for(bad in listOf(claim().copy(captureId="8f5e1d30-4618-4d31-9b75-202611180999"),claim().copy(sourceSha="3".repeat(64)),claim().copy(modelId="mediapipe-pose"),claim().copy(modelSha="4".repeat(64)),claim().copy(sidecarManifestSha="bad"),claim().copy(sidecarIndexSha="bad"),claim().copy(sidecarGeneration="../wrong"),claim().copy(sidecarChunks=emptyMap()),claim().copy(declaredFramesMatch=false),claim().copy(ownedPaths=false))){assertFalse(policy.accepts(bad),bad.toString())}
 }
 @Test fun disabledReleasePolicyRejectsEvenAnOtherwiseCorrectFixture(){assertFalse(SyntheticFixturePolicy(mapOf(capture to source),"synthetic-device-feature-v1",model,enabled=false).accepts(claim()))}
}
