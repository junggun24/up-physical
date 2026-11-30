package com.upphysical.app.matchrecords

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.upphysical.app.account.AccountSession
import com.upphysical.app.account.ApiHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/** No nickname, search result, request preview or draft survives an origin/account transition. */
internal class RecordMemberViewModel:ViewModel(){
 var session by mutableStateOf<AccountSession?>(null);private set
 var profile by mutableStateOf(NicknameProfile());private set
 var members by mutableStateOf<List<NicknameMember>>(emptyList());private set
 var searchLimited by mutableStateOf(false);private set
 var incoming by mutableStateOf<List<RecordLinkRequest>>(emptyList());private set
 var outgoing by mutableStateOf<List<RecordLinkRequest>>(emptyList());private set
 var incomingCursor by mutableStateOf("");private set
 var outgoingCursor by mutableStateOf("");private set
 var selected by mutableStateOf<RecordLinkRequest?>(null);private set
 var previews by mutableStateOf<List<RecordLinkPreview>>(emptyList());private set
 var previewCursor by mutableStateOf("");private set
 var changes by mutableStateOf<List<RecordScoreRequest>>(emptyList());private set
 var busy by mutableStateOf(false);private set
 var notice by mutableStateOf<String?>(null);private set
 var authenticationExpired by mutableStateOf(false);private set
 private var generation=0L;private var job:Job?=null
 fun bind(s:AccountSession?){if(session==s)return;generation++;job?.cancel();session=s;profile=NicknameProfile();members=emptyList();searchLimited=false;incoming=emptyList();outgoing=emptyList();incomingCursor="";outgoingCursor="";selected=null;previews=emptyList();previewCursor="";changes=emptyList();busy=false;notice=null;authenticationExpired=false}
 private fun request(block:suspend(AccountSession,RecordMemberClient)->Unit){
  val s=session?:return;if(busy)return;val current=generation;busy=true;notice=null
  job=viewModelScope.launch{try{block(s,RecordMemberClient(s.origin))}catch(e:CancellationException){throw e}catch(e:Exception){if(current==generation){authenticationExpired=e is ApiHttpException&&e.status==401;notice=when{authenticationExpired->"로그인이 만료됐습니다. 다시 로그인해 주세요";e is ApiHttpException&&e.status==409->"요청 범위나 점수가 변경됐습니다. 새로고침 후 최신 내용을 다시 확인하세요. 기존 동의는 자동 재사용하지 않습니다";e is ApiHttpException&&e.status==410->"만료된 요청입니다. 작성자에게 새 요청을 부탁해 주세요";e is IllegalArgumentException->"닉네임·대상 회원·점수와 요청 상태를 확인해 주세요";else->"요청을 완료하지 못했습니다. 입력 내용과 기존 기록은 유지됩니다"}}}finally{if(current==generation)busy=false}}
 }
 private suspend fun active(s:AccountSession){coroutineContext.ensureActive();check(session==s)}
 fun refresh()=request{s,c->val p=c.profile(s);val i=c.requests(s,"incoming");val o=c.requests(s,"outgoing");active(s);profile=p;incoming=i.requests;incomingCursor=i.nextCursor;outgoing=o.requests;outgoingCursor=o.nextCursor}
 fun saveProfile(name:String,searchable:Boolean)=request{s,c->val p=c.saveProfile(s,name,searchable);active(s);profile=p;notice="공개 닉네임 설정을 저장했습니다. 개인 별칭과 메모는 공개되지 않습니다"}
 fun search(query:String)=request{s,c->members=emptyList();val r=c.search(s,query);active(s);members=r.members;searchLimited=r.limited}
 fun clearSearch(){members=emptyList();searchLimited=false}
 fun send(g:ServerRecordGuest,target:NicknameMember)=request{s,c->val r=c.send(s,g,target);active(s);outgoing=(listOf(r)+outgoing).distinctBy{it.id};notice="회원에게 확인 요청을 보냈습니다. 상대방 수락 전에는 연결되지 않으며 점수 동의는 별도입니다"}
 fun more(inbox:Boolean)=request{s,c->val cursor=if(inbox)incomingCursor else outgoingCursor;if(cursor.isNotEmpty()){val p=c.requests(s,if(inbox)"incoming"else "outgoing",cursor);active(s);if(inbox){incoming=(incoming+p.requests).distinctBy{it.id};incomingCursor=p.nextCursor}else{outgoing=(outgoing+p.requests).distinctBy{it.id};outgoingCursor=p.nextCursor}}}
 private suspend fun load(s:AccountSession,c:RecordMemberClient,id:String){val r=c.request(s,id);val p=c.preview(s,id);val cs=if(r.targetUserId==s.userId)c.scoreRequests(s,id,true)else emptyList();active(s);selected=r;previews=p.records;previewCursor=p.nextCursor;changes=cs}
 fun open(id:String)=request{s,c->selected=null;previews=emptyList();changes=emptyList();load(s,c,id)}
 fun close(){selected=null;previews=emptyList();changes=emptyList();previewCursor=""}
 fun morePreview()=request{s,c->val id=selected?.id?:return@request;val p=c.preview(s,id,previewCursor);active(s);previews=(previews+p.records).distinctBy{it.id};previewCursor=p.nextCursor}
 fun accept(r:RecordLinkRequest)=request{s,c->val updated=c.accept(s,r);active(s);selected=updated;notice="본인 참가 연결을 수락했습니다. 점수에는 아직 동의하지 않았습니다. 참가·공유 기록에서 최신 점수를 따로 확인하세요";incoming=incoming.map{if(it.id==r.id)updated else it}}
 fun act(r:RecordLinkRequest,action:String)=request{s,c->val updated=c.act(s,r,action);active(s);selected=updated;incoming=incoming.map{if(it.id==r.id)updated else it};outgoing=outgoing.map{if(it.id==r.id)updated else it};notice=if(action=="cancel")"보낸 요청을 취소했습니다"else "참가 연결 요청을 거절했습니다"}
 fun requestChanges(r:RecordLinkRequest,p:RecordLinkPreview,sets:List<RecordSet>,reason:String)=request{s,c->c.requestLinkChanges(s,r,p,sets,reason);load(s,c,r.id);notice="점수 수정 요청을 보냈습니다. 본인 연결이나 공식 점수 동의를 자동으로 처리하지 않습니다"}
 fun withdraw(r:RecordLinkRequest,change:RecordScoreRequest)=request{s,c->c.withdrawLinkChange(s,r,change);load(s,c,r.id);notice="내 수정 요청을 철회했습니다. 점수 동의는 보내지 않았습니다"}
 fun dismissNotice(){notice=null}
}
