package com.upphysical.app.matchrecords

import com.upphysical.app.account.AccountSession
import com.upphysical.app.matchplay.PlayResult
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody

class RecordReviewTransportTest {
 private val a="24b85375-71f5-4e5e-a3bc-a124da6345fd"
 private val b="38fe52cd-3fdb-4745-9799-eeb3778a391d"
 private val id="d6c399ac-97db-458b-8775-1b9aac84c68c"
 private val changeId="79e82824-dd41-4591-8bee-15067bb40337"
 private val s=AccountSession("https://records.example/","synthetic-token",a)
 private val r=SharedMatchRecord(id,a,8,"singles","2026-11-17T15:00:00Z","seoul","","",listOf(RecordParticipant("a",a),RecordParticipant("b",b)),listOf(RecordSet(6,2)),true,false,0,myHoldActive=true,canApproveOwnHold=true)
 private val change=RecordScoreRequest(changeId,id,"내닉네임","responded",7,0,listOf(RecordSet(6,3)),"수정","2026-11-18T00:00:00Z",holdActive=true,own=true)
 private fun http(block:(Request)->String)=OkHttpClient.Builder().addInterceptor{chain->Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(block(chain.request()).toResponseBody()).build()}.build()
 @Test fun legacyPlayResultUsesServerQuorumAndPersistentHoldFields(){
  val result=Json.decodeFromString<PlayResult>("""{"id":"$id","meeting_id":"$changeId","submitted_by":"$a","team_a":["$a"],"team_b":["$b"],"sets":[{"a":6,"b":2}],"status":"pending","delta":4,"confirmed_by":[],"created_at":"2026-11-18T00:00:00Z","policy_version":2,"required_votes":2,"approval_count":0,"on_hold":true,"my_hold_active":true}""")
  assertEquals(2,result.policyVersion);assertEquals(2,result.requiredVotes);assertEquals(0,result.approvalCount);assertTrue(result.onHold);assertTrue(result.myHoldActive)
 }
 @Test fun withdrawHasNoVoteBodyOrFollowupApproval()=runBlocking {
  var calls=0
  val c=RecordMemberClient(s.origin,http{req->calls++;assertEquals("DELETE",req.method);assertEquals("/v1/records/$id/review-hold",req.url.encodedPath);assertNull(req.body);"{}"})
  c.withdrawRecordHold(s,r);assertEquals(1,calls)
 }
 @Test fun ownLatestApprovalUsesDisplayedRevisionNotPersonalOverlay()=runBlocking {
  var calls=0
  val c=RecordMemberClient(s.origin,http{req->calls++;assertEquals("/v1/records/$id/score-requests/$changeId/approve",req.url.encodedPath);val bytes=okio.Buffer();req.body!!.writeTo(bytes);assertEquals("{\"base_revision\":8,\"proposal_version\":0}",bytes.readUtf8());"{}"})
  c.approveChange(s,r,change);assertEquals(1,calls)
 }
 @Test fun foreignRequestStaleStateAndArchiveCannotApproveOrSendAnything()=runBlocking {
  var calls=0;val c=RecordMemberClient(s.origin,http{calls++;error("must not send")})
  assertFailsWith<IllegalArgumentException>{c.approveChange(s,r,change.copy(own=false))}
  assertFailsWith<IllegalArgumentException>{c.approveChange(s,r.copy(canApproveOwnHold=false),change)}
  assertFailsWith<IllegalArgumentException>{c.approveChange(s,r.copy(archived=true),change)}
  assertEquals(0,calls)
 }
 @Test fun supersededOfficialVersionCannotBeSentAsLatestHoldApproval()=runBlocking {
  var calls=0;val c=RecordMemberClient(s.origin,http{calls++;"{}"})
  val old=RecordProposal(changeId,2,0,"superseded",listOf(RecordSet(6,3)),3,listOf(a),listOf(b),emptyList(),a)
  assertFailsWith<IllegalArgumentException>{c.approveChange(s,r.copy(proposal=old),change)}
  assertEquals(0,calls)
 }
 @Test fun oldProposalMissingPolicyKeepsFourPersonThreshold(){
  val p=Json.decodeFromString<RecordProposal>("""{"id":"$id","version":1,"base_confirmed_version":0,"status":"pending","sets":[{"a":6,"b":2}],"delta":4,"team_a":["a","b"],"team_b":["c","d"],"confirmations":[],"submitted_by":"$a"}""")
  assertEquals(1,p.policyVersion);assertEquals(4,p.requiredVotes);assertFalse(p.onHold)
 }
}
