package com.upphysical.app.deviceqa

import android.app.Instrumentation
import android.os.Bundle
import androidx.lifecycle.ViewModelProvider
import com.upphysical.app.account.*
import com.upphysical.app.matchrecords.*
import com.upphysical.app.matchplay.PlayClient
import java.io.File
import java.time.LocalDate
import java.time.OffsetDateTime
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable private data class NicknameRecordsInput(val schema_version:String,val synthetic_only:Boolean,val mode:String,val server_url:String,val accounts:List<RecordsTestAccount>,val record_ids:List<String>,val guest_ids:List<String>,val past_record_ids:List<String> = emptyList(),val past_guest_id:String="",val resume_stage:String="past-created",val accepted_link_request_id:String="")

/** New isolated database only. Real email signup, real public-profile UI and server policy fixtures. */
internal suspend fun verifyNicknameRecordsDevice(test:Instrumentation,profileDiagnostic:Boolean=false,radioDiagnostic:Boolean=false,holdDiagnostic:Boolean=false):String {
 var phase="READ_PRIVATE_INPUT";var ui:RecordsTestUi?=null
 fun mark(value:String){phase=value;test.sendStatus(0,Bundle().apply{putString("nicknameRecordsPhase",value)})}
 try{
  val f=File(test.targetContext.cacheDir,"nickname-records-qa-input.json")
  val bytes=try{check(f.isFile&&f.length() in 1..32768);f.readBytes().also{check(it.size<=32768)}}finally{check(!f.exists()||f.delete())}
  val input=Json.decodeFromString<NicknameRecordsInput>(bytes.decodeToString(throwOnInvalidSequence=true))
  check(input.schema_version=="up-physical-nickname-records-device-v2"&&input.synthetic_only&&input.mode=="nickname-recipient-v2"&&input.server_url=="https://localhost:18445/")
  val labels=setOf("author","recipient","a","b","c","d");check(input.accounts.size==6&&input.accounts.map{it.label}.toSet()==labels)
  input.accounts.forEach{a->check(a.email=="nickname-records-qa-${a.label}@up-physical.invalid"&&a.password.length>=6&&a.password.toByteArray().size<=72);val synthetic=a.label in setOf("a","b","c","d");check(a.synthetic_kakao_identity==synthetic);if(synthetic)recordUuid(a.user_id)else check(a.user_id.isEmpty())}
  check(input.record_ids.size==3&&input.guest_ids.size==3&&(input.record_ids+input.guest_ids).distinct().size==6);(input.record_ids+input.guest_ids).forEach(::recordUuid)
  check((input.past_record_ids.isEmpty()&&input.past_guest_id.isEmpty())||(input.past_record_ids.size==2&&input.past_guest_id.isNotEmpty()))
  if(input.past_record_ids.isNotEmpty()){check((input.past_record_ids+input.past_guest_id).distinct().size==3);(input.past_record_ids+input.past_guest_id).forEach(::recordUuid);check(input.past_record_ids.none{it in input.record_ids})}
  check(input.resume_stage in setOf("past-created","linked-reviewed"))
  if(input.resume_stage=="linked-reviewed"){check(input.past_record_ids.size==2&&input.accepted_link_request_id.isNotEmpty());recordUuid(input.accepted_link_request_id)}else check(input.accepted_link_request_id.isEmpty())
  mark("INPUT_VALIDATED_ISOLATED_ONLY")
  val screen=RecordsTestUi(test,input.server_url,input.accounts.associateBy{it.label});ui=screen;screen.start()
  check(listOf(profileDiagnostic,radioDiagnostic,holdDiagnostic).count{it}<=1)
  if(holdDiagnostic){
   mark("HOLD_DIAGNOSTIC_EXACT_EXISTING_B_AND_HELD_RECORD_READONLY")
   val b=screen.authenticate("b");val id=input.record_ids[2];val r=RecordClient(screen.origin).record(b,id)
   check(r.id==id&&r.revision==2L&&r.confirmed?.version==1L&&r.confirmed.sets==listOf(RecordSet(6,1))&&r.proposal?.version==3L&&r.proposal.status=="pending"&&r.proposal.sets==listOf(RecordSet(6,4))&&r.myHoldActive&&r.canApproveOwnHold)
   val reviews=RecordMemberClient(screen.origin).scoreRequests(b,id);check(reviews.any{it.own&&it.recordId==id&&it.status=="responded"&&it.holdActive&&it.resolvedProposalVersion==3L})
   screen.login("b");screen.shared(id)
   withContext(Dispatchers.Main){val selected=screen.vm.selectedRemote;test.sendStatus(0,Bundle().apply{putString("holdModelProbe","expectedRecordSelected=${selected?.id==id} bound=${screen.vm.session==screen.account.session} memberRequestSelected=${memberVmNow(screen).selected!=null} revision=${selected?.revision} pendingVersion=${selected?.proposal?.version} pendingStatus=${selected?.proposal?.status} pendingCorrectSets=${selected?.proposal?.sets==listOf(RecordSet(6,4))} onHold=${selected?.proposal?.onHold} ownHold=${selected?.myHoldActive} canApproveOwnHold=${selected?.canApproveOwnHold} ownActiveReviews=${screen.vm.scoreRequests.count{it.own&&it.holdActive}} respondedReviews=${screen.vm.scoreRequests.count{it.own&&it.holdActive&&it.status=="responded"}}")})}
   mark("HOLD_DIAGNOSTIC_HOLD_BANNER_LABEL");screen.label("점수 수정 요청 중 · 랭킹 반영 보류",RecordsLabelProbe.HOLD_BANNER,true)
   mark("HOLD_DIAGNOSTIC_LATEST_CORRECTED_SCORE_LABEL");screen.label("최신 점수: 6:4",RecordsLabelProbe.LATEST_SCORE,true)
   return "PASS mode=hold-diagnostic exactExistingB=true signup=false profilesRecordsReviewsVotesWritten=false providerRefreshedOwnVisibleLabels=true rawCredentialsLogged=false"
  }
  if(radioDiagnostic){
   check(input.past_record_ids.size==2&&input.past_guest_id.isNotEmpty())
   mark("RADIO_DIAGNOSTIC_EXISTING_AUTHOR_LOGIN_NO_WRITES")
   val author=screen.authenticate("author");val recipient=screen.authenticate("recipient");screen.login("author")
   val client=RecordMemberClient(screen.origin);check(client.profile(author).nickname=="닉네임QA작성자");check(client.profile(recipient).nickname=="닉네임QA참가자")
   check(RecordClient(screen.origin).guests(author).single{it.id==input.past_guest_id}.let{it.recordCount==2&&it.linkedUserId.isEmpty()})
   mark("RADIO_DIAGNOSTIC_REAL_SEARCH_FIXED_TARGET")
   val member=memberVm(screen);screen.tap("게스트 가입 연결");screen.waitMain{!screen.vm.busy&&screen.vm.serverGuests.any{it.id==input.past_guest_id}&&!member.busy}
   screen.tap("회원 찾기·참가 요청 · ${input.past_guest_id.takeLast(6)}");screen.field("회원 닉네임 검색","닉네임QA참가자");screen.tap("닉네임 검색")
   screen.waitMain{!member.busy&&member.members.singleOrNull()?.userId==recipient.userId}
   mark("RADIO_DIAGNOSTIC_CLICK_AND_FRESH_CHECKED_STATE");screen.radio("닉네임QA참가자")
   return "PASS mode=radio-diagnostic actualProductionLogin=true profileSaved=false signup=false recordsWritten=false linkSent=false rawCredentialsLogged=false"
  }
  if(profileDiagnostic){
   mark("DIAGNOSTIC_EXISTING_RECIPIENT_REAL_LOGIN_ONLY");screen.authenticate("recipient");screen.login("recipient")
   mark("DIAGNOSTIC_PROFILE_TAB");screen.tap("공개 닉네임 설정");val member=memberVm(screen);screen.waitMain{!member.busy&&member.session==screen.account.session}
   mark("DIAGNOSTIC_PROFILE_MEMORY_FIELD");screen.field("공개 닉네임 · 2~20자","닉네임QA참가자")
   mark("DIAGNOSTIC_PROFILE_CHECK_SEARCH_OPTIN");screen.check("다른 회원의 닉네임 검색에 내 계정 표시")
   mark("DIAGNOSTIC_PROFILE_CHECK_UNIQUE_CHECKED_NO_SAVE")
   return "PASS mode=profile-diagnostic actualProductionLogin=true profileSaved=false signup=false recordsWritten=false rawCredentialsLogged=false"
  }
  verifyNicknameRecipient(screen,input,::mark)
  verifyNewQuorum(screen,input,::mark)
  mark("PASS_NICKNAME_RECIPIENT_AND_NEW_QUORUM")
  return "PASS mode=nickname-recipient-v2 privateInputDeleted=true actualProductionClients=true actualProfileSearchInboxAndScoreUI=true otherActorsActualHTTP=true realKakaoOAuth=false originalCapturesSelected=false rawCredentialsLogged=false"
 }catch(e:Exception){runCatching{ui?.diagnostic()};return "FAIL phase=$phase type=${e.javaClass.simpleName} lastAction=${ui?.lastAction?:"NONE"} rawCredentialsLogged=false"}
 finally{withContext(NonCancellable){ui?.close()}}
}

private fun memberVmNow(ui:RecordsTestUi)=ViewModelProvider(ui.activity)[RecordMemberViewModel::class.java]
private suspend fun memberVm(ui:RecordsTestUi)=withContext(Dispatchers.Main){memberVmNow(ui)}
private suspend fun profileUi(ui:RecordsTestUi,name:String){
 ui.tap("공개 닉네임 설정");val member=memberVm(ui);ui.waitMain{!member.busy&&member.session==ui.account.session}
 ui.field("공개 닉네임 · 2~20자",name);ui.check("다른 회원의 닉네임 검색에 내 계정 표시");ui.tap("닉네임 설정 저장")
 ui.waitMain{!member.busy&&member.profile.nickname==name&&member.profile.searchable}
}
private suspend fun sendUi(ui:RecordsTestUi,guest:String,targetName:String){
 val m=memberVm(ui);ui.tap("게스트 가입 연결");ui.waitMain{!ui.vm.busy&&ui.vm.serverGuests.any{it.id==guest}&&!m.busy}
 ui.tap("회원 찾기·참가 요청 · ${guest.takeLast(6)}");ui.field("회원 닉네임 검색",targetName);ui.tap("닉네임 검색")
 ui.waitMain{!m.busy&&m.members.size==1&&m.members.single().nickname==targetName}
 ui.radio(targetName);ui.check("이 게스트 본인에게 관련 경기의 날짜·팀·점수 확인 요청을 보냅니다");ui.tap("선택한 회원에게 요청 보내기")
 ui.waitMain{!m.busy&&m.outgoing.any{it.targetNickname==targetName&&it.status=="pending"}}
 ui.tap("닫기")
}
private suspend fun openIncoming(ui:RecordsTestUi,id:String){
 val m=memberVm(ui);ui.tap("받은·보낸 참가 요청");ui.waitMain{!m.busy&&m.incoming.any{it.id==id}}
 ui.tap("받은 참가 요청 열기 · ${id.takeLast(6)}");ui.waitMain{!m.busy&&m.selected?.id==id}
}
private suspend fun verifyNicknameRecipient(ui:RecordsTestUi,input:NicknameRecordsInput,mark:(String)->Unit){
 if(input.resume_stage=="linked-reviewed"){verifyLinkedReviewed(ui,input,mark);return}
 val records=RecordClient(ui.origin);val members=RecordMemberClient(ui.origin)
 val first:LocalMatchRecord;val second:LocalMatchRecord;val author:AccountSession;val guest:String
 if(input.past_record_ids.isNotEmpty()){
  mark("RESUME_EXACT_V1_PAST_RECORDS_NO_RECREATION")
  author=ui.authenticate("author",true);ui.login("author")
  val owner=RecordOwner(author.origin,author.userId)
  val saved=withContext(Dispatchers.IO){LocalRecordRepository(File(ui.test.targetContext.filesDir,"personal-match-records-v1")).records(owner)}
  first=saved.single{it.id==input.past_record_ids[0]};second=saved.single{it.id==input.past_record_ids[1]};guest=input.past_guest_id
  check(first.owner==owner&&second.owner==owner&&first.serverRevision>0&&second.serverRevision>0&&first.region=="seoul"&&second.region=="seoul")
  check(first.sets==listOf(RecordSet(6,2))&&second.sets==listOf(RecordSet(6,4))&&first.id!=second.id)
  check(listOf(first,second).all{it.participants.single{p->p.guestId.isNotEmpty()}.guestId==guest})
  for(local in listOf(first,second)){
   val remote=records.record(author,local.id)
   check(remote.own&&remote.ownerId==author.userId&&recordDateFromInstant(remote.playedAt)==local.playedOn&&remote.sets==local.sets&&remote.participants.single{it.guestId.isNotEmpty()}.guestId==guest&&remote.confirmedVersion==0L&&remote.proposal==null)
  }
  check(records.guests(author).single{it.id==guest}.let{it.recordCount==2&&it.linkedUserId.isEmpty()})
  mark("RESUME_V1_OWNER_IDS_DATES_SCORES_GUEST_VERIFIED")
 }else{
  mark("EMAIL_PAST_GUEST_RECORDS_CREATED_BEFORE_RECIPIENT_SIGNUP")
  ui.tap("단식 기록 만들기");ui.waitMain{ui.vm.selectedLocal!=null}
  ui.score("A팀(내 팀)",0,6);ui.score("B팀(상대 팀)",0,2);ui.tap("지역: 선택 안 함");ui.tap("서울")
  ui.field("개인 메모 · 기기에만 저장","[테스트] NICKNAME_PRIVATE_NOTE")
  ui.waitMain{!ui.vm.unsaved&&!ui.vm.saving}
  first=withContext(Dispatchers.Main){checkNotNull(ui.vm.selectedLocal)};val g=first.participants.single{it.guestId.isNotEmpty()}.guestId
  ui.localList(true);ui.tap("단식 기록 만들기");ui.waitMain{ui.vm.selectedLocal?.id!=first.id&&ui.vm.selectedLocal!=null}
  withContext(Dispatchers.Main){ui.vm.replaceGuest(1,g);val r=checkNotNull(ui.vm.selectedLocal);ui.vm.editLocal(r.copy(playedOn=LocalDate.now().minusDays(1).toString(),sets=listOf(RecordSet(6,4)),region="seoul"))}
  ui.waitMain{!ui.vm.unsaved&&!ui.vm.saving};second=withContext(Dispatchers.Main){checkNotNull(ui.vm.selectedLocal)}
  author=ui.authenticate("author",true);ui.login("author")
  for(r in listOf(first,second)){ui.openLocal(r,true);ui.tap("현재 계정에 연결·전송");ui.tap("이 계정에 연결·전송");ui.waitMain{!ui.vm.busy&&ui.vm.selectedLocal?.id==r.id&&checkNotNull(ui.vm.selectedLocal).serverRevision>0}}
  guest=records.record(author,first.id).participants.single{it.guestId.isNotEmpty()}.guestId
  check(records.record(author,second.id).participants.any{it.guestId==guest})
 }

 mark(if(input.past_record_ids.isEmpty())"NEW_RECIPIENT_REAL_SIGNUP_AFTER_PAST_RECORDS"else "RESUME_EXISTING_RECIPIENT_REAL_LOGIN_AFTER_V1_SIGNUP")
 val recipient=ui.authenticate("recipient",true);ui.login("recipient");withContext(Dispatchers.Main){ui.vm.closeLocal();ui.vm.closeRemote()}
 profileUi(ui,"닉네임QA참가자");ui.login("author");profileUi(ui,"닉네임QA작성자")
 mark("WRITER_REAL_UI_SEARCH_FIXED_TARGET_AND_REQUEST")
 sendUi(ui,guest,"닉네임QA참가자");var link=members.requests(author,"outgoing").requests.single{it.targetUserId==recipient.userId&&it.status=="pending"}
 check(records.records(recipient).records.none{it.id==first.id||it.id==second.id})
 ui.login("recipient");openIncoming(ui,link.id);ui.label(first.playedOn);ui.label("전체 세트: 6:2");ui.label("참가 팀: B팀")
 check(ownTree(ui.test).none{it.text?.toString()?.contains("NICKNAME_PRIVATE")==true})
 mark("RECIPIENT_PREIDENTITY_SCORE_CHANGE_NO_GENERAL_RECORD_RIGHTS")
 ui.tap("이 경기 점수 수정 요청 · ${first.id.takeLast(6)}");ui.score("B팀(내 팀)",2,3);ui.field("작성자에게 보낼 수정 이유","점수 확인 부탁합니다");ui.tap("이 점수로 수정 요청 보내기")
 val m=memberVm(ui);ui.waitMain{!m.busy&&m.changes.any{it.recordId==first.id&&it.holdActive}}
 ui.tap("닫기");check(records.records(recipient).records.none{it.id==first.id});ui.tap("목록으로")
 mark("AUTHOR_RESPONSE_AND_LATEST_SCOPE_RESEND_DO_NOT_CLEAR_HOLD")
 ui.login("author");ui.shared(first.id);ui.label("점수 수정 요청 중 · 랭킹 반영 보류");ui.tap("요청 점수 반영·새 버전")
 ui.waitMain{!ui.vm.busy&&ui.vm.selectedRemote?.sets==listOf(RecordSet(6,3))&&ui.vm.scoreRequests.any{it.status=="responded"&&it.holdActive}}
 ui.tap("목록으로");sendUi(ui,guest,"닉네임QA참가자");link=members.requests(author,"outgoing").requests.single{it.targetUserId==recipient.userId&&it.status=="pending"}
 mark("RECIPIENT_LATEST_PREVIEW_EXPLICIT_IDENTITY_ACCEPT_WITHOUT_VOTE")
 ui.login("recipient");openIncoming(ui,link.id);ui.label("전체 세트: 6:3")
 mark("ACTUAL_RECIPIENT_IDENTITY_ACCEPT_ACTION")
 ui.check("내 참가 기록과 날짜·팀·전체 점수를 확인했습니다. 본인 참가 연결만 수락합니다");ui.tap("본인 참가 연결 수락 · 점수 동의 아님");ui.waitMain{!m.busy&&m.selected?.status=="accepted"}
 var received=records.record(recipient,first.id);val past=records.record(recipient,second.id)
 check(received.id==first.id&&past.id==second.id&&received.sets==listOf(RecordSet(6,3))&&past.sets==second.sets)
 check(recordDateFromInstant(received.playedAt)==first.playedOn&&recordDateFromInstant(past.playedAt)==second.playedOn)
 check(received.note.isEmpty()&&received.ownerId.isEmpty()&&received.participants.all{it.guestId.isEmpty()&&it.alias.isEmpty()}&&received.confirmedVersion==0L&&received.proposal==null&&records.history(recipient,first.id,"singles").isEmpty())
 check(received.myHoldActive)
 mark("ACTUAL_OPEN_FIRST_LINKED_DETAIL_BEFORE_SCORE_CONFIRM")
 ui.tap("연결된 참가 기록·점수 확인 · ${first.id.takeLast(6)}");ui.waitMain{!ui.vm.busy&&ui.vm.selectedRemote?.id==first.id}
 mark("ACTUAL_LATEST_PRIVATE_SCORE_CONFIRMATION")
 ui.check("최신 팀·전체 점수를 확인하고 내 수정 요청을 해결합니다");ui.tap("최신 개인 점수 확인·내 보류 해결");ui.waitMain{!ui.vm.busy&&ui.vm.selectedRemote?.myHoldActive==false}
 received=records.record(recipient,first.id);check(!received.myHoldActive&&received.confirmedVersion==0L&&records.history(recipient,first.id,"singles").isEmpty())
 mark("ACTUAL_RETURN_AND_OPEN_SECOND_RECEIVED_RECORD")
 ui.tap("목록으로");ui.shared(second.id);ui.label(second.playedOn);ui.label("6:4")
 mark("EMAIL_IDENTITY_AND_SCORE_SEPARATE_HISTORY_AND_PRIVACY_PASS")
 mark("NEW_EMAIL_ACCOUNTS_CREATED_${ui.createdAccounts}_REUSED_WITH_REAL_LOGIN_${ui.reusedAccounts}")
}

private suspend fun verifyLinkedReviewed(ui:RecordsTestUi,input:NicknameRecordsInput,mark:(String)->Unit){
 mark("RESUME_V7_COMPLETED_IDENTITY_AND_REVIEW_READONLY_VERIFICATION")
 val author=ui.authenticate("author");val recipient=ui.authenticate("recipient");check(author.userId!=recipient.userId)
 val rs=RecordClient(ui.origin);val ms=RecordMemberClient(ui.origin)
 val owner=RecordOwner(author.origin,author.userId)
 val local=withContext(Dispatchers.IO){LocalRecordRepository(File(ui.test.targetContext.filesDir,"personal-match-records-v1")).records(owner)}
 val savedFirst=local.single{it.id==input.past_record_ids[0]};val savedSecond=local.single{it.id==input.past_record_ids[1]}
 val first=rs.record(author,savedFirst.id);val second=rs.record(author,savedSecond.id)
 check(first.own&&second.own&&first.ownerId==author.userId&&second.ownerId==author.userId&&first.region=="seoul"&&second.region=="seoul")
 check(first.sets==listOf(RecordSet(6,3))&&second.sets==listOf(RecordSet(6,4)))
 check(recordDateFromInstant(first.playedAt)==savedFirst.playedOn&&recordDateFromInstant(second.playedAt)==savedSecond.playedOn)
 check(listOf(first,second).all{r->r.participants.single{it.guestId.isNotEmpty()}.let{it.guestId==input.past_guest_id&&it.userId==recipient.userId}&&r.confirmedVersion==0L&&r.proposal==null})
 val linkedGuest=rs.guests(author).single{it.id==input.past_guest_id}
 check(linkedGuest.linkedUserId==recipient.userId&&linkedGuest.recordCount==2)
 val accepted=ms.request(recipient,input.accepted_link_request_id)
 check(accepted.status=="accepted"&&accepted.targetUserId==recipient.userId&&accepted.guestId.isEmpty()&&accepted.recordCount==2&&!accepted.stale&&accepted.scopeDigest==linkedGuest.scopeDigest)
 val previews=ms.preview(recipient,accepted.id).records;check(previews.map{it.id}.toSet()==setOf(first.id,second.id))
 for(p in previews){val canonical=listOf(first,second).single{it.id==p.id};check(p.revision==canonical.revision&&p.sets==canonical.sets&&OffsetDateTime.parse(p.playedAt).toInstant()==OffsetDateTime.parse(canonical.playedAt).toInstant()&&p.targetTeam==canonical.participants.single{it.userId==recipient.userId}.team&&p.baseProposalVersion==0L)}
 for(r in listOf(first,second)){
  val own=rs.record(recipient,r.id)
  check(!own.own&&own.ownerId.isEmpty()&&own.note.isEmpty()&&own.participants.all{it.alias.isEmpty()&&it.guestId.isEmpty()}&&own.sets==r.sets&&OffsetDateTime.parse(own.playedAt).toInstant()==OffsetDateTime.parse(r.playedAt).toInstant()&&!own.myHoldActive&&own.scoreRequestsPending==0&&own.confirmedVersion==0L&&own.proposal==null)
  check(rs.history(recipient,r.id,r.mode).isEmpty())
 }
 check(ms.scoreRequests(recipient,first.id).any{it.recordId==first.id&&it.own&&it.status=="approved"&&!it.holdActive&&it.sets==listOf(RecordSet(6,3))})
 mark("PREVIOUS_V7_ACTIONS_VERIFIED_NOT_REPLAYED_NEW_ACTIONS_BEGIN")
 ui.login("recipient");openIncoming(ui,accepted.id)
 mark("ACTUAL_REOPEN_ACCEPTED_REQUEST_AND_FIRST_RECEIVED_DETAIL")
 ui.label("전체 세트: 6:3");ui.tap("연결된 참가 기록·점수 확인 · ${first.id.takeLast(6)}")
 ui.waitMain{!ui.vm.busy&&ui.vm.selectedRemote?.id==first.id}
 ui.label(savedFirst.playedOn);ui.label("6:3")
 mark("ACTUAL_RETURN_TO_AUTOMATICALLY_REFRESHED_RECEIVED_LIST")
 ui.tap("목록으로")
 ui.waitMain{ui.vm.selectedRemote==null&&ui.vm.remote.any{it.id==first.id}&&ui.vm.remote.any{it.id==second.id}}
 mark("ACTUAL_OPEN_SECOND_PAST_RECORD_FROM_RECEIVED_LIST")
 ui.shared(second.id);ui.label(savedSecond.playedOn);ui.label("6:4")
 check(withContext(Dispatchers.Main){ui.vm.selectedRemote?.id==second.id})
 mark("LINKED_REVIEWED_REOPEN_TWO_HISTORY_UI_PASS_NO_IDENTITY_OR_SCORE_WRITES")
 mark("EMAIL_EXISTING_ACCOUNTS_AUTHENTICATED_${listOf(author.userId,recipient.userId).distinct().size}_SIGNUP_REQUESTS_0")
}

private suspend fun verifyNewQuorum(ui:RecordsTestUi,input:NicknameRecordsInput,mark:(String)->Unit){
 val rs=RecordClient(ui.origin);val ms=RecordMemberClient(ui.origin);val play=PlayClient(ui.origin)
 for(label in listOf("a","b","c","d"))ui.authenticate(label)
 val a=checkNotNull(ui.sessions["a"]);val b=checkNotNull(ui.sessions["b"]);val c=checkNotNull(ui.sessions["c"]);val d=checkNotNull(ui.sessions["d"])
 for((label,s)in listOf("a" to a,"b" to b,"c" to c,"d" to d))ms.saveProfile(s,"공식QA회원$label",true)
 input.guest_ids.forEach{rs.ensureGuest(a,it)}
 val owner=RecordOwner(a.origin,a.userId)
 val single=LocalMatchRecord(input.record_ids[0],owner,1,LocalDate.now().toString(),"singles",listOf(RecordSeat("a"),RecordSeat("b",input.guest_ids[0])),listOf(RecordSet(6,2)),region="seoul")
 val teams=listOf(RecordSeat("a"),RecordSeat("a",input.guest_ids[0]),RecordSeat("b",input.guest_ids[1]),RecordSeat("b",input.guest_ids[2]))
 val double=LocalMatchRecord(input.record_ids[1],owner,1,LocalDate.now().toString(),"doubles",teams,listOf(RecordSet(6,2)),region="seoul")
 val held=double.copy(id=input.record_ids[2],sets=listOf(RecordSet(6,1)))
 listOf(single,double,held).forEach{rs.save(a,it)}
 for((index,s)in listOf(b,c,d).withIndex()){val g=rs.guests(a).single{it.id==input.guest_ids[index]};val link=ms.send(a,g,NicknameMember(s.userId,"공식QA회원${listOf("b","c","d")[index]}"));ms.accept(s,ms.request(s,link.id))}
 mark("SYNTHETIC_POLICY_ONLY_SINGLES_TWO_EXPLICIT_VOTES")
 var r=rs.propose(a,rs.record(a,single.id),single.sets);var p=checkNotNull(r.proposal);check(p.policyVersion==2&&p.requiredVotes==2&&p.approvalCount==0)
 rs.vote(a,r.id,p.id,"confirm");check(rs.record(b,r.id).confirmedVersion==0L)
 ui.login("b");ui.voteOnScreen(r.id,p.version);check(rs.record(a,r.id).confirmedVersion==p.version)
 mark("DOUBLES_ANY_THREE_WITHOUT_AUTHOR_ACTUAL_LATEST_SNAPSHOT_UI")
 r=rs.propose(a,rs.record(a,double.id),double.sets);p=checkNotNull(r.proposal);check(p.requiredVotes==3&&p.approvalCount==0)
 rs.vote(b,r.id,p.id,"confirm");rs.vote(c,r.id,p.id,"confirm");check(rs.record(a,r.id).confirmedVersion==0L)
 ui.login("d");ui.shared(r.id);ui.label("4명 중 3명 동의");ui.voteOnScreen(r.id,p.version)
 r=rs.record(a,r.id);check(r.confirmedVersion==p.version&&r.confirmed?.confirmations?.none{it.userId==a.userId}==true)
 for((s,points)in listOf(a to 4,b to 4,c to -4,d to -4)){val row=play.rankings(s,"seoul","doubles").single{it.userId==s.userId};check(row.points==points&&row.matches==1)}
 mark("CORRECTION_HOLD_SURVIVES_OWNER_RESPONSE_AND_NEW_VERSION")
 r=rs.propose(a,rs.record(a,held.id),held.sets);p=checkNotNull(r.proposal)
 rs.vote(b,r.id,p.id,"confirm");rs.vote(c,r.id,p.id,"confirm");rs.vote(d,r.id,p.id,"confirm")
 check(rs.record(a,r.id).confirmedVersion==p.version)
 r=rs.propose(a,rs.record(a,r.id),listOf(RecordSet(6,3)));val prior=checkNotNull(r.proposal)
 val change=ms.requestChanges(b,rs.record(b,r.id),listOf(RecordSet(6,4)),"실제 점수 수정 요청")
 check(change.holdActive&&rs.record(a,r.id).confirmed?.sets==held.sets)
 ms.resolve(a,rs.record(a,r.id),change,"apply");r=rs.record(a,r.id);p=checkNotNull(r.proposal)
 check(p.version>prior.version&&p.onHold&&p.approvalCount==0)
 for(s in listOf(a,c,d)){try{rs.vote(s,r.id,p.id,"confirm")}catch(e:ApiHttpException){check(e.status==409)}}
 check(rs.record(a,r.id).confirmed?.sets==held.sets&&rs.record(a,r.id).confirmedVersion<p.version)
 ui.login("b");ui.shared(r.id);ui.label("점수 수정 요청 중 · 랭킹 반영 보류");ui.label("최신 점수: 6:4")
 ui.check("최신 팀·전체 점수를 확인하고 내 수정 요청을 해결합니다");ui.tap("최신 점수 동의·내 보류 해결");ui.waitMain{!ui.vm.busy&&ui.vm.selectedRemote?.myHoldActive==false}
 for(s in listOf(c,d)){if(rs.record(s,r.id).confirmedVersion<p.version)rs.vote(s,r.id,p.id,"confirm")}
 r=rs.record(a,r.id);check(r.confirmedVersion==p.version&&r.confirmed?.sets==listOf(RecordSet(6,4)))
 rs.vote(d,r.id,p.id,"confirm") // replay must not add a second ranked match.
 for((s,points)in listOf(a to 6,b to 6,c to -6,d to -6)){val row=play.rankings(s,"seoul","doubles").single{it.userId==s.userId};check(row.points==points&&row.matches==2)}
 mark("SYNTHETIC_POLICY_ANY_THREE_NO_AUTO_VOTE_HOLD_AND_EXACT_ONCE_PASS")
}
