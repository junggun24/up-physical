package com.upphysical.app.matchrecords

import com.upphysical.app.account.AccountSession
import com.upphysical.app.account.ApiTransport
import java.text.Normalizer
import java.time.OffsetDateTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

internal fun publicNickname(value:String):String {
 val name=Normalizer.normalize(value.trim(),Normalizer.Form.NFKC)
 require(name.codePointCount(0,name.length) in 2..20&&name.codePoints().allMatch{Character.isLetterOrDigit(it)||it=='_'.code||it=='-'.code}){"닉네임은 2~20자의 글자·숫자·_·-로 입력해 주세요"}
 return name
}
@Serializable internal data class NicknameProfile(val nickname:String="",val searchable:Boolean=false)
@Serializable internal data class NicknameMember(@SerialName("user_id")val userId:String,val nickname:String)
@Serializable internal data class NicknameSearch(val members:List<NicknameMember>,val limited:Boolean=false)
@Serializable internal data class RecordLinkRequest(val id:String,@SerialName("guest_id")val guestId:String="",@SerialName("target_user_id")val targetUserId:String,@SerialName("author_nickname")val authorNickname:String,@SerialName("target_nickname")val targetNickname:String,val status:String,@SerialName("record_count")val recordCount:Int,@SerialName("scope_digest")val scopeDigest:String,@SerialName("expires_at")val expiresAt:String,val stale:Boolean,@SerialName("changes_requested")val changesRequested:Boolean)
@Serializable internal data class RecordLinkReply(val request:RecordLinkRequest)
@Serializable internal data class RecordLinkPage(val requests:List<RecordLinkRequest>,@SerialName("next_cursor")val nextCursor:String="")
@Serializable internal data class RecordLinkPreview(val id:String,val revision:Long,val mode:String,@SerialName("played_at")val playedAt:String,val region:String,val court:String,val sets:List<RecordSet>,@SerialName("target_team")val targetTeam:String,@SerialName("base_proposal_version")val baseProposalVersion:Long)
@Serializable internal data class RecordLinkPreviewPage(val records:List<RecordLinkPreview>,@SerialName("next_cursor")val nextCursor:String="")
@Serializable internal data class RecordScoreRequest(val id:String,@SerialName("record_id")val recordId:String,@SerialName("requester_nickname")val requesterNickname:String,val status:String,@SerialName("base_revision")val baseRevision:Long,@SerialName("base_proposal_version")val baseProposalVersion:Long,val sets:List<RecordSet>,val reason:String,@SerialName("created_at")val createdAt:String,@SerialName("resolved_revision")val resolvedRevision:Long=0,@SerialName("resolved_proposal_version")val resolvedProposalVersion:Long=0,@SerialName("hold_active")val holdActive:Boolean,val own:Boolean=false)
@Serializable private data class NicknameProfileReply(val profile:NicknameProfile)
@Serializable private data class SendRecordLink(@SerialName("guest_id")val guestId:String,@SerialName("target_user_id")val targetUserId:String,@SerialName("expected_record_count")val count:Int,@SerialName("expected_scope_digest")val digest:String)
@Serializable private data class AcceptRecordLink(@SerialName("expected_record_count")val count:Int,@SerialName("expected_scope_digest")val digest:String)
@Serializable private data class ScoreRequestInput(@SerialName("base_revision")val revision:Long,@SerialName("base_proposal_version")val proposalVersion:Long,val sets:List<RecordSet>,val reason:String)
@Serializable private data class LinkScoreRequestInput(@SerialName("record_id")val recordId:String,@SerialName("base_revision")val revision:Long,@SerialName("base_proposal_version")val proposalVersion:Long,val sets:List<RecordSet>,val reason:String)
@Serializable private data class ResolveScoreRequest(@SerialName("base_revision")val revision:Long,@SerialName("base_proposal_version")val proposalVersion:Long,val decision:String)
@Serializable private data class ApproveScoreRequest(@SerialName("base_revision")val revision:Long,@SerialName("proposal_version")val proposalVersion:Long)
@Serializable private data class ScoreRequestReply(@SerialName("score_request")val request:RecordScoreRequest)
@Serializable private data class ScoreRequestsReply(@SerialName("score_requests")val requests:List<RecordScoreRequest>)

/** Optional public profiles and recipient-scoped requests. Never infers identity from a label. */
internal class RecordMemberClient(url:String,http:OkHttpClient=OkHttpClient()) {
 private val transport=ApiTransport(url,http)
 private val json=Json{ignoreUnknownKeys=true;encodeDefaults=true}
 private fun path(id:String):String{recordUuid(id);return "v1/record-links/$id"}
 private fun pageQuery(cursor:String):Map<String,String>{require(cursor.length<=512&&cursor.none{it.isISOControl()});return buildMap{put("limit","30");if(cursor.isNotEmpty())put("cursor",cursor)}}
 private fun validateLink(r:RecordLinkRequest,s:AccountSession):RecordLinkRequest {
  recordUuid(r.id);recordUuid(r.targetUserId);if(r.guestId.isNotEmpty())recordUuid(r.guestId)
  if(r.targetUserId==s.userId)require(r.guestId.isEmpty())
  publicNickname(r.authorNickname);publicNickname(r.targetNickname)
  require(r.status in listOf("pending","accepted","declined","revoked","expired")&&r.recordCount in 1..1000&&r.scopeDigest.matches(Regex("[0-9a-f]{64}")));OffsetDateTime.parse(r.expiresAt)
  return r
 }
 private fun decode(raw:String,s:AccountSession)=validateLink(json.decodeFromString<RecordLinkReply>(raw).request,s)
 private fun validateScoreRequest(r:RecordScoreRequest):RecordScoreRequest {
  recordUuid(r.id);recordUuid(r.recordId);require(r.status in listOf("open","responded","approved","withdrawn")&&r.baseRevision>0&&r.baseProposalVersion>=0&&r.resolvedRevision>=0&&r.resolvedProposalVersion>=0)
  require(r.reason.isNotBlank()&&r.reason.codePointCount(0,r.reason.length)<=300&&r.requesterNickname.codePointCount(0,r.requesterNickname.length)<=40)
  require(r.sets.size in 1..5);r.sets.forEach{it.validate()};OffsetDateTime.parse(r.createdAt);return r
 }
 private fun scoreInput(sets:List<RecordSet>,reason:String){require(sets.size in 1..5&&reason.isNotBlank()&&reason.codePointCount(0,reason.length)<=300);sets.forEach{it.validate()}}
 suspend fun profile(s:AccountSession):NicknameProfile=json.decodeFromString<NicknameProfileReply>(transport.exchange("GET","v1/profile/nickname",s)).profile.also{if(it.nickname.isNotEmpty())publicNickname(it.nickname);require(it.nickname.isNotEmpty()||!it.searchable)}
 suspend fun saveProfile(s:AccountSession,nickname:String,searchable:Boolean):NicknameProfile {
  val name=if(nickname.isBlank()){require(!searchable);""}else publicNickname(nickname)
  return json.decodeFromString<NicknameProfileReply>(transport.exchange("PUT","v1/profile/nickname",s,json.encodeToString(NicknameProfile(name,searchable)))).profile.also{require(it.nickname==name&&it.searchable==searchable)}
 }
 suspend fun search(s:AccountSession,query:String):NicknameSearch {
  val name=publicNickname(query)
  return json.decodeFromString<NicknameSearch>(transport.exchange("GET","v1/members/nickname-search",s,query=mapOf("q" to name))).also{r->require(r.members.size<=10&&r.members.distinctBy{it.userId}.size==r.members.size);r.members.forEach{recordUuid(it.userId);require(it.userId!=s.userId);publicNickname(it.nickname)}}
 }
 suspend fun send(s:AccountSession,g:ServerRecordGuest,target:NicknameMember):RecordLinkRequest {
  recordUuid(g.id);recordUuid(target.userId);require(target.userId!=s.userId&&g.linkedUserId.isEmpty()&&g.recordCount in 1..1000&&g.scopeDigest.matches(Regex("[0-9a-f]{64}")))
  return decode(transport.exchange("POST","v1/record-links",s,json.encodeToString(SendRecordLink(g.id,target.userId,g.recordCount,g.scopeDigest))),s).also{require(it.guestId==g.id&&it.targetUserId==target.userId)}
 }
 suspend fun requests(s:AccountSession,box:String,cursor:String=""):RecordLinkPage {
  require(box in listOf("incoming","outgoing"))
  return json.decodeFromString<RecordLinkPage>(transport.exchange("GET","v1/record-links",s,query=pageQuery(cursor)+("box" to box))).also{p->require(p.requests.size<=100&&p.nextCursor.length<=512);p.requests.forEach{validateLink(it,s)}}
 }
 suspend fun request(s:AccountSession,id:String)=decode(transport.exchange("GET",path(id),s),s).also{require(it.id==id)}
 suspend fun preview(s:AccountSession,id:String,cursor:String=""):RecordLinkPreviewPage=json.decodeFromString<RecordLinkPreviewPage>(transport.exchange("GET",path(id)+"/records",s,query=pageQuery(cursor))).also{p->require(p.records.size<=100&&p.nextCursor.length<=512);p.records.forEach{r->recordUuid(r.id);require(r.revision>0&&r.baseProposalVersion>=0&&r.mode in listOf("singles","doubles")&&r.targetTeam in listOf("a","b")&&r.sets.size in 1..5&&r.court.codePointCount(0,r.court.length)<=100);r.sets.forEach{it.validate()};OffsetDateTime.parse(r.playedAt)}}
 suspend fun accept(s:AccountSession,r:RecordLinkRequest):RecordLinkRequest {
  require(r.targetUserId==s.userId&&!r.stale&&r.status in listOf("pending","accepted"))
  return decode(transport.exchange("PUT",path(r.id)+"/accept",s,json.encodeToString(AcceptRecordLink(r.recordCount,r.scopeDigest))),s)
 }
 suspend fun act(s:AccountSession,r:RecordLinkRequest,action:String):RecordLinkRequest {
  require(action in listOf("decline","cancel"));if(action=="decline")require(r.targetUserId==s.userId)else require(r.guestId.isNotEmpty()&&r.targetUserId!=s.userId)
  return decode(transport.exchange("PUT",path(r.id)+"/$action",s,"{}"),s)
 }
 suspend fun requestChanges(s:AccountSession,r:SharedMatchRecord,sets:List<RecordSet>,reason:String):RecordScoreRequest {
  require(!r.archived);scoreInput(sets,reason)
  return validateScoreRequest(json.decodeFromString<ScoreRequestReply>(transport.exchange("POST","v1/records/${r.id}/score-requests",s,json.encodeToString(ScoreRequestInput(r.revision,r.proposal?.version?:r.confirmedVersion,sets,reason)))).request)
 }
 suspend fun requestLinkChanges(s:AccountSession,request:RecordLinkRequest,r:RecordLinkPreview,sets:List<RecordSet>,reason:String):RecordScoreRequest {
  require(request.targetUserId==s.userId&&!request.stale&&request.status=="pending");scoreInput(sets,reason)
  return validateScoreRequest(json.decodeFromString<ScoreRequestReply>(transport.exchange("POST",path(request.id)+"/score-requests",s,json.encodeToString(LinkScoreRequestInput(r.id,r.revision,r.baseProposalVersion,sets,reason)))).request)
 }
 suspend fun scoreRequests(s:AccountSession,id:String,linkScope:Boolean=false):List<RecordScoreRequest> {
  recordUuid(id);val route=if(linkScope)path(id)else "v1/records/$id"
  return json.decodeFromString<ScoreRequestsReply>(transport.exchange("GET",route+"/score-requests",s)).requests.also{require(it.size<=100);it.forEach(::validateScoreRequest)}
 }
 suspend fun resolve(s:AccountSession,r:SharedMatchRecord,change:RecordScoreRequest,decision:String):String {
  require(r.own&&change.recordId==r.id&&decision in listOf("apply","decline"))
  return transport.exchange("PUT","v1/records/${r.id}/score-requests/${change.id}/resolve",s,json.encodeToString(ResolveScoreRequest(r.revision,r.proposal?.version?:r.confirmedVersion,decision)))
 }
 suspend fun approveChange(s:AccountSession,r:SharedMatchRecord,change:RecordScoreRequest):String {
  require(change.own&&change.holdActive&&!r.archived&&r.canApproveOwnHold&&change.recordId==r.id&&(r.proposal==null||r.proposal.status=="pending"))
  return transport.exchange("PUT","v1/records/${r.id}/score-requests/${change.id}/approve",s,json.encodeToString(ApproveScoreRequest(r.revision,r.proposal?.version?:0)))
 }
 suspend fun withdrawRecordHold(s:AccountSession,r:SharedMatchRecord):String {require(r.myHoldActive);return transport.exchange("DELETE","v1/records/${r.id}/review-hold",s)}
 suspend fun withdrawLinkChange(s:AccountSession,r:RecordLinkRequest,change:RecordScoreRequest):RecordScoreRequest {
  require(r.targetUserId==s.userId&&change.own&&change.holdActive)
  return validateScoreRequest(json.decodeFromString<ScoreRequestReply>(transport.exchange("PUT",path(r.id)+"/score-requests/${change.id}/withdraw",s,"{}")).request)
 }
}
