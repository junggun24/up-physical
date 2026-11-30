package com.upphysical.app.matchrecords

import com.upphysical.app.account.AccountSession
import com.upphysical.app.account.ApiTransport
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

@Serializable internal data class RecordParticipant(val team:String,@SerialName("user_id")val userId:String="",@SerialName("guest_id")val guestId:String="",val alias:String="")
@Serializable internal data class RecordVote(@SerialName("user_id")val userId:String,val approved:Boolean)
@Serializable internal data class RecordProposal(val id:String,val version:Long,@SerialName("base_confirmed_version")val baseConfirmedVersion:Long,val status:String,val sets:List<RecordSet>,val delta:Int,@SerialName("team_a")val teamA:List<String>,@SerialName("team_b")val teamB:List<String>,val confirmations:List<RecordVote>,@SerialName("submitted_by")val submittedBy:String,@SerialName("policy_version")val policyVersion:Int=1,@SerialName("required_votes")val requiredVotes:Int=teamA.size+teamB.size,@SerialName("approval_count")val approvalCount:Int=confirmations.count{it.approved},@SerialName("on_hold")val onHold:Boolean=false)
@Serializable internal data class PersonalRecordOverlay(val revision:Long,val sets:List<RecordSet>,val note:String)
@Serializable internal data class SharedMatchRecord(val id:String,@SerialName("owner_id")val ownerId:String,val revision:Long,val mode:String,@SerialName("played_at")val playedAt:String,val region:String,val court:String,val note:String,val participants:List<RecordParticipant>,val sets:List<RecordSet>,val own:Boolean,val hidden:Boolean,@SerialName("confirmed_version")val confirmedVersion:Long,val proposal:RecordProposal?=null,val confirmed:RecordProposal?=null,@SerialName("personal_overlay")val personalOverlay:PersonalRecordOverlay?=null,val archived:Boolean=false,@SerialName("score_requests_pending")val scoreRequestsPending:Int=0,@SerialName("my_hold_active")val myHoldActive:Boolean=false,@SerialName("can_approve_own_hold")val canApproveOwnHold:Boolean=false) {
 fun effectiveSets()=personalOverlay?.sets?:confirmed?.sets?:sets
}
@Serializable internal data class GuestClaim(val id:String,@SerialName("claimant_user_id")val claimantUserId:String,val status:String,@SerialName("record_count")val recordCount:Int,@SerialName("claimant_display_name")val claimantDisplayName:String="",@SerialName("claimant_kakao_eligible")val claimantKakaoEligible:Boolean=false)
@Serializable internal data class ServerRecordGuest(val id:String,val alias:String,@SerialName("linked_user_id")val linkedUserId:String,@SerialName("record_count")val recordCount:Int,@SerialName("scope_digest")val scopeDigest:String,val claims:List<GuestClaim> = emptyList())
@Serializable internal data class RecordInvite(val code:String,@SerialName("expires_at")val expiresAt:String,@SerialName("record_count")val recordCount:Int) {override fun toString()="RecordInvite(code=<redacted>)"}
@Serializable internal data class SubmittedGuestClaim(val id:String,val status:String,@SerialName("record_count")val recordCount:Int)
@Serializable internal data class RecordPage(val records:List<SharedMatchRecord>,@SerialName("next_cursor")val nextCursor:String="")
@Serializable private data class RecordReply(val record:SharedMatchRecord)
@Serializable private data class GuestsReply(val guests:List<ServerRecordGuest>)
@Serializable private data class GuestReply(val guest:ServerRecordGuest)
@Serializable private data class ClaimReply(val claim:SubmittedGuestClaim)
@Serializable private data class HistoryReply(val proposals:List<RecordProposal>)
@Serializable private data class RecordInput(@SerialName("base_revision")val baseRevision:Long,val mode:String,@SerialName("played_at")val playedAt:String,val region:String,val court:String,val note:String="",val participants:List<RecordParticipant>,val sets:List<RecordSet>)
@Serializable private data class GuestInput(val alias:String="게스트")
@Serializable private data class ClaimInput(val code:String,@SerialName("display_name")val displayName:String)
@Serializable private data class ApproveClaim(@SerialName("expected_record_count")val count:Int,@SerialName("expected_scope_digest")val digest:String)
@Serializable private data class ProposalInput(@SerialName("base_revision")val revision:Long,@SerialName("base_confirmed_version")val confirmed:Long,val sets:List<RecordSet>)
@Serializable private data class OverlayInput(@SerialName("base_revision")val revision:Long,val sets:List<RecordSet>,val note:String)

internal data class RecordDetailState(val record:SharedMatchRecord,val history:List<RecordProposal>,val scoreRequests:List<RecordScoreRequest>,val page:RecordPage)

internal class RecordClient(url:String,private val http:OkHttpClient=OkHttpClient()) {
 private val transport=ApiTransport(url,http)
 private val json=Json{ignoreUnknownKeys=true;encodeDefaults=true}
 private fun path(id:String):String{recordUuid(id);return "v1/records/$id"}
 private fun validateSets(sets:List<RecordSet>){require(sets.size in 1..5);sets.forEach{it.validate()}}
 private fun validateProposal(p:RecordProposal,mode:String){
  recordUuid(p.id);recordUuid(p.submittedBy);require(p.version>0&&p.baseConfirmedVersion>=0&&p.status in listOf("pending","confirmed","rejected","superseded","cancelled"))
  validateSets(p.sets);require(p.sets.all{it.complete()}&&p.delta==p.sets.sumOf{it.a-it.b})
  val n=if(mode=="singles")1 else 2;require(p.teamA.size==n&&p.teamB.size==n&&(p.teamA+p.teamB).distinct().size==2*n)
  RecordApprovalRule(p.policyVersion,n*2,p.requiredVotes);require(p.approvalCount in 0..n*2)
  (p.teamA+p.teamB).forEach(::recordUuid);require(p.confirmations.map{it.userId}.distinct().size==p.confirmations.size&&p.confirmations.all{it.userId in p.teamA+p.teamB})
 }
 private fun validate(r:SharedMatchRecord,session:AccountSession):SharedMatchRecord {
  recordUuid(r.id);require(r.scoreRequestsPending>=0);require(r.revision>0&&r.confirmedVersion>=0&&r.mode in listOf("singles","doubles"));OffsetDateTime.parse(r.playedAt)
  require(r.region.isEmpty()||r.region in com.upphysical.app.matchplay.playRegions);require(r.court.codePointCount(0,r.court.length)<=100&&r.note.codePointCount(0,r.note.length)<=500)
  validateSets(r.sets);val n=if(r.mode=="singles")1 else 2;require(r.participants.size==n*2&&r.participants.count{it.team=="a"}==n&&r.participants.count{it.team=="b"}==n)
  if(r.own){recordUuid(r.ownerId);require(r.ownerId==session.userId)}else{require(r.ownerId.isEmpty()&&r.note.isEmpty()&&r.participants.all{it.alias.isEmpty()&&it.guestId.isEmpty()})}
  r.participants.forEach{if(it.userId.isNotEmpty())recordUuid(it.userId);if(it.guestId.isNotEmpty())recordUuid(it.guestId);require(it.alias.codePointCount(0,it.alias.length)<=40)}
  r.proposal?.let{validateProposal(it,r.mode)};r.confirmed?.let{validateProposal(it,r.mode);require(it.status=="confirmed"&&it.version==r.confirmedVersion)}
  require((r.confirmedVersion==0L)==(r.confirmed==null))
  if(r.archived)require(!r.own&&r.proposal==null&&r.confirmed==null)
  r.personalOverlay?.let{require(it.revision>0&&it.note.codePointCount(0,it.note.length)<=500);validateSets(it.sets)}
  return r
 }
 private fun decode(raw:String,session:AccountSession)=validate(json.decodeFromString<RecordReply>(raw).record,session)
 private fun validateGuest(g:ServerRecordGuest):ServerRecordGuest {
  recordUuid(g.id);if(g.linkedUserId.isNotEmpty())recordUuid(g.linkedUserId)
  require(g.alias.codePointCount(0,g.alias.length)<=40&&g.recordCount in 0..1000&&g.scopeDigest.matches(Regex("[0-9a-f]{64}"))&&g.claims.size<=100)
  g.claims.forEach{recordUuid(it.id);recordUuid(it.claimantUserId);require(it.status in listOf("pending","approved","rejected","revoked")&&it.recordCount in 0..1000&&it.claimantDisplayName.codePointCount(0,it.claimantDisplayName.length)<=40)}
  return g
 }
 suspend fun records(s:AccountSession,cursor:String=""):RecordPage {
  require(cursor.length<=256&&!cursor.any{it.isISOControl()})
  val query=buildMap{put("limit","30");if(cursor.isNotEmpty())put("cursor",cursor)}
  return json.decodeFromString<RecordPage>(transport.exchange("GET","v1/records",s,query=query)).also{p->require(p.records.size<=100&&p.records.distinctBy{it.id}.size==p.records.size&&p.nextCursor.length<=256);p.records.forEach{r->validate(r,s)}}
 }
 suspend fun record(s:AccountSession,id:String)=decode(transport.exchange("GET",path(id),s),s).also{require(it.id==id)}
 /** Detail navigation can follow newly granted guest rights. Refresh the list in the same
  * completed read bundle at the UI boundary instead of retaining a pre-acceptance empty cache. */
 suspend fun detailState(s:AccountSession,id:String):RecordDetailState {
  val r=record(s,id)
  val h=if(r.archived)emptyList()else history(s,id,r.mode)
  val reviews=RecordMemberClient(s.origin,http).scoreRequests(s,id)
  val page=records(s)
  return RecordDetailState(r,h,reviews,page)
 }
 suspend fun save(s:AccountSession,r:LocalMatchRecord):SharedMatchRecord {
  r.validate();require(r.owner==RecordOwner(s.origin,s.userId))
  val people=r.participants.map{RecordParticipant(it.team,if(it.guestId.isEmpty())s.userId else "",it.guestId)}
  val input=RecordInput(r.serverRevision,r.mode,recordDateToInstant(r.playedOn),r.region,r.court,participants=people,sets=r.sets)
  return decode(transport.exchange("PUT",path(r.id),s,json.encodeToString(input)),s).also{require(it.id==r.id)}
 }
 suspend fun hide(s:AccountSession,id:String){transport.exchange("DELETE",path(id),s)}
 suspend fun guests(s:AccountSession)=json.decodeFromString<GuestsReply>(transport.exchange("GET","v1/records/guests",s)).guests.also{require(it.size<=200);it.forEach(::validateGuest)}
 suspend fun ensureGuest(s:AccountSession,id:String):ServerRecordGuest {recordUuid(id);return validateGuest(json.decodeFromString<GuestReply>(transport.exchange("PUT","v1/records/guests/$id/profile",s,json.encodeToString(GuestInput()))).guest).also{require(it.id==id)}}
 suspend fun invite(s:AccountSession,id:String):RecordInvite {recordUuid(id);return json.decodeFromString<RecordInvite>(transport.exchange("POST","v1/records/guests/$id/invite",s,"{}")).also{require(it.code.matches(Regex("[A-Za-z0-9_-]{43}"))&&it.recordCount in 1..1000);OffsetDateTime.parse(it.expiresAt)}}
 suspend fun claim(s:AccountSession,code:String,name:String):SubmittedGuestClaim {
  require(code.matches(Regex("[A-Za-z0-9_-]{43}"))&&name.codePointCount(0,name.length)<=40)
  return json.decodeFromString<ClaimReply>(transport.exchange("POST","v1/records/claims",s,json.encodeToString(ClaimInput(code,name)))).claim.also{recordUuid(it.id);require(it.status in listOf("pending","approved")&&it.recordCount in 0..1000)}
 }
 suspend fun decideClaim(s:AccountSession,g:ServerRecordGuest,c:GuestClaim,approve:Boolean):ServerRecordGuest {
  validateGuest(g);recordUuid(c.id)
  val body=if(approve)json.encodeToString(ApproveClaim(g.recordCount,g.scopeDigest))else "{}"
  return validateGuest(json.decodeFromString<GuestReply>(transport.exchange("PUT","v1/records/guests/${g.id}/claims/${c.id}/"+if(approve)"approve" else "reject",s,body)).guest)
 }
 suspend fun history(s:AccountSession,id:String,mode:String)=json.decodeFromString<HistoryReply>(transport.exchange("GET",path(id)+"/history",s)).proposals.also{require(it.size<=100);it.forEach{p->validateProposal(p,mode)}}
 suspend fun propose(s:AccountSession,r:SharedMatchRecord,sets:List<RecordSet>):SharedMatchRecord {
  validateSets(sets);require(sets.all{it.complete()})
  return decode(transport.exchange("POST",path(r.id)+"/proposals",s,json.encodeToString(ProposalInput(r.revision,r.confirmedVersion,sets))),s)
 }
 suspend fun vote(s:AccountSession,id:String,proposal:String,action:String):SharedMatchRecord {
  recordUuid(proposal);require(action in listOf("confirm","reject","cancel"));return decode(transport.exchange("PUT",path(id)+"/proposals/$proposal/$action",s,"{}"),s)
 }
 suspend fun personal(s:AccountSession,r:SharedMatchRecord,sets:List<RecordSet>,note:String):SharedMatchRecord {
  validateSets(sets);require(note.codePointCount(0,note.length)<=500)
  return decode(transport.exchange("PUT",path(r.id)+"/personal",s,json.encodeToString(OverlayInput(r.personalOverlay?.revision?:0,sets,note))),s)
 }
 suspend fun importLegacy(s:AccountSession,meeting:String):SharedMatchRecord {recordUuid(meeting);return decode(transport.exchange("POST","v1/records/legacy/$meeting/import",s,"{}"),s)}
}
