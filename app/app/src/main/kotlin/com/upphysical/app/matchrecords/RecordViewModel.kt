package com.upphysical.app.matchrecords

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.upphysical.app.account.AccountSession
import com.upphysical.app.account.ApiHttpException
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class RecordViewModel(app:Application):AndroidViewModel(app) {
 private val repo=LocalRecordRepository(File(app.filesDir,"personal-match-records-v1"))
 var session by mutableStateOf<AccountSession?>(null);private set
 var scope by mutableStateOf(RecordOwner());private set
 var local by mutableStateOf<List<LocalMatchRecord>>(emptyList());private set
 var guests by mutableStateOf<List<LocalRecordGuest>>(emptyList());private set
 var selectedLocal by mutableStateOf<LocalMatchRecord?>(null);private set
 var unsaved by mutableStateOf(false);private set
 var saving by mutableStateOf(false);private set
 var syncingLocal by mutableStateOf(false);private set
 var remote by mutableStateOf<List<SharedMatchRecord>>(emptyList());private set
 var nextCursor by mutableStateOf("");private set
 var selectedRemote by mutableStateOf<SharedMatchRecord?>(null);private set
 var accountGuestAliases by mutableStateOf<Map<String,String>>(emptyMap());private set
 var serverGuests by mutableStateOf<List<ServerRecordGuest>>(emptyList());private set
 var history by mutableStateOf<List<RecordProposal>>(emptyList());private set
 var scoreRequests by mutableStateOf<List<RecordScoreRequest>>(emptyList());private set
 var invite by mutableStateOf<RecordInvite?>(null);private set
 var busy by mutableStateOf(false);private set
 var notice by mutableStateOf<String?>(null);private set
 var authenticationExpired by mutableStateOf(false);private set
 private var generation=0L;private var network:Job?=null;private var refreshJob:Job?=null
 private class Editor(var draft:LocalMatchRecord,var base:Long){var version=0L;var saved=0L;var worker:Job?=null}
 private var editor:Editor?=null
 init{refreshLocal()}
 private fun owner(s:AccountSession)=RecordOwner(s.origin,s.userId)
 fun bind(s:AccountSession?){
  if(session==s)return
  generation++;network?.cancel();refreshJob?.cancel();session=s;scope=s?.let(::owner)?:RecordOwner()
  editor=null;selectedLocal=null;selectedRemote=null;invite=null;scoreRequests=emptyList();history=emptyList();remote=emptyList();nextCursor="";serverGuests=emptyList();accountGuestAliases=emptyMap();local=emptyList();guests=emptyList();busy=false;syncingLocal=false;unsaved=false;saving=false;notice=null;authenticationExpired=false
  refreshLocal()
 }
 fun detach(){bind(null);editor=null;selectedLocal=null;unsaved=false;saving=false;clearInvite()}
 fun chooseDevice(value:Boolean){editor=null;selectedLocal=null;local=emptyList();guests=emptyList();unsaved=false;saving=false;scope=if(value||session==null)RecordOwner()else owner(checkNotNull(session));refreshLocal()}
 private fun refreshLocal(){
  val selectedScope=scope;val current=generation;refreshJob?.cancel()
  refreshJob=viewModelScope.launch{try{val rows=withContext(Dispatchers.IO){repo.records(selectedScope) to repo.guests(selectedScope)};if(current==generation&&scope==selectedScope){local=rows.first;guests=rows.second}}catch(e:CancellationException){throw e}catch(_:Exception){if(current==generation&&scope==selectedScope)notice="기기 개인 기록을 읽지 못했습니다. 기존 파일은 유지됩니다"}}
 }
 fun create(mode:String){val target=scope;viewModelScope.launch{try{val r=withContext(Dispatchers.IO){repo.create(target,mode,LocalDate.now().toString())};if(scope==target){openLocal(r);refreshLocal()}}catch(_:Exception){notice="기기에 기록을 저장하지 못했습니다. 저장 공간을 확인해 주세요"}}}
 fun openLocal(r:LocalMatchRecord){require(r.owner==scope);editor=Editor(r,r.revision);selectedLocal=r;selectedRemote=null;unsaved=false;saving=false;notice=null}
 fun closeLocal(){if(unsaved){notice="변경이 아직 저장되지 않았습니다. 저장 재시도를 눌러 주세요";retrySave();return};editor=null;selectedLocal=null}
 fun editLocal(r:LocalMatchRecord){val e=editor?:return;require(r.id==e.draft.id&&r.owner==e.draft.owner);r.validate();e.draft=r;e.version++;selectedLocal=r;unsaved=true;startSave(e)}
 fun retrySave(){editor?.let(::startSave)}
 private fun startSave(e:Editor){
  if(e.worker?.isActive==true)return
  e.worker=viewModelScope.launch{
   delay(350)
   while(e.saved!=e.version){
    val version=e.version;val snapshot=e.draft;val base=e.base
    if(editor===e)saving=true
    try{
     val saved=withContext(NonCancellable+Dispatchers.IO){repo.save(snapshot,base)}
     e.base=saved.revision;e.saved=version;e.draft=if(e.version==version)saved else e.draft.copy(revision=saved.revision,serverRevision=saved.serverRevision)
     if(editor===e){selectedLocal=e.draft;unsaved=e.saved!=e.version;notice=null;refreshLocal()}
    }catch(e2:Exception){if(editor===e){unsaved=true;notice=if(e2 is RecordRevisionConflict)e2.message else "자동 저장에 실패했습니다. 변경을 유지하고 있으니 저장 재시도를 눌러 주세요"};break}
    finally{if(editor===e)saving=false}
   }
  }
 }
 fun replaceGuest(index:Int,id:String){val r=selectedLocal?:return;val people=r.participants.toMutableList();val previous=people[index].guestId;val existing=people.indexOfFirst{it.guestId==id};people[index]=people[index].copy(guestId=id);if(existing>=0&&existing!=index)people[existing]=people[existing].copy(guestId=previous);editLocal(r.copy(participants=people))}
 fun addGuest(index:Int,alias:String){val r=selectedLocal?:return;viewModelScope.launch{try{val guest=withContext(Dispatchers.IO){repo.addGuest(r.owner,alias)};if(selectedLocal?.id==r.id){refreshLocal();replaceGuest(index,guest.id)}}catch(_:Exception){notice="게스트 별칭을 저장하지 못했습니다"}}}
 fun renameGuest(id:String,alias:String){val target=scope;viewModelScope.launch{try{withContext(Dispatchers.IO){repo.renameGuest(target,id,alias)};if(scope==target)refreshLocal()}catch(_:Exception){notice="게스트 별칭을 저장하지 못했습니다"}}}
 private fun request(kind:String="general",block:suspend(AccountSession,RecordClient)->Unit){
  val s=session?:run{notice="공유·가입 연결은 로그인 후 사용할 수 있습니다";return};if(busy)return
  val current=generation;busy=true;notice=null;authenticationExpired=false
  network=viewModelScope.launch{try{block(s,RecordClient(s.origin))}catch(e:CancellationException){throw e}catch(e:Exception){if(current==generation){authenticationExpired=e is ApiHttpException&&e.status==401;notice=when{e is ApiHttpException&&e.status==409->"경기나 연결 대상이 변경됐습니다. 새로고침한 내용을 확인한 뒤 다시 요청해 주세요";e is ApiHttpException&&e.status==401->"로그인이 만료됐습니다. 다시 로그인해 주세요";kind=="official"->"개인 기록과 기존 확정 점수·랭킹은 유지됩니다. 공식 반영을 완료하지 못했습니다. 카카오 계정 전원·회원 연결·지역·완료 세트를 확인해 주세요";kind=="personal"->"내 개인 수정 내용을 서버에 저장하지 못했습니다. 화면의 입력 내용은 유지됩니다. 다시 시도해 주세요";else->"서버 요청을 완료하지 못했습니다. 기기에 저장한 개인 기록과 기존 확정 점수는 유지됩니다"}}}finally{if(current==generation){busy=false;refreshLocal()}}}
 }
 private suspend fun loadRecords(s:AccountSession,c:RecordClient,append:Boolean=false){val page=c.records(s,if(append)nextCursor else "");remote=if(append)(remote+page.records).distinctBy{it.id}else page.records;nextCursor=page.nextCursor}
 fun refreshRemote()=request{s,c->loadRecords(s,c);serverGuests=c.guests(s);accountGuestAliases=withContext(Dispatchers.IO){repo.guests(owner(s)).associate{it.id to it.alias}}}
 fun more(){if(nextCursor.isNotEmpty())request{s,c->loadRecords(s,c,true)}}
 private suspend fun loadDetail(s:AccountSession,c:RecordClient,id:String){
  val state=c.detailState(s,id)
  selectedRemote=state.record;history=state.history;scoreRequests=state.scoreRequests
  // Refresh after rights changes and score actions, including when a shared tab was
  // already selected and its LaunchedEffect would not run again on return.
  remote=state.page.records;nextCursor=state.page.nextCursor
 }
 fun openRemote(id:String)=request{s,c->loadDetail(s,c,id);selectedLocal=null;editor=null;invite=null}
 fun closeRemote(){selectedRemote=null;history=emptyList();scoreRequests=emptyList()}
 fun upload(r:LocalMatchRecord){
  if(unsaved){notice="개인 기록 저장이 끝난 뒤 전송해 주세요";return}
  request{s,c->
   syncingLocal=true
   try{
   val reserved=withContext(NonCancellable+Dispatchers.IO){repo.reserveUpload(r.id,r.revision,owner(s))}
   // The durable account reservation survives a lost reply/logout; never revert it to anonymous.
   scope=owner(s);editor=Editor(reserved,reserved.revision);selectedLocal=reserved;refreshLocal()
   reserved.participants.map{it.guestId}.filter{it.isNotEmpty()}.distinct().forEach{c.ensureGuest(s,it)}
   val result=c.save(s,reserved)
   val synced=withContext(NonCancellable+Dispatchers.IO){repo.markSynced(owner(s),r.id,reserved.revision,result.revision)}
   selectedLocal=synced;editor=Editor(synced,synced.revision);selectedRemote=result;loadRecords(s,c);serverGuests=c.guests(s)
   notice="공유할 경기 항목을 전송했습니다. 개인 별칭과 메모는 기기에만 남습니다"
   }finally{if(session==s)syncingLocal=false}
  }
 }
 fun makeInvite(g:ServerRecordGuest)=request{s,c->invite=c.invite(s,g.id)}
 fun clearInvite(){invite=null}
 fun claim(code:String,name:String)=request{s,c->val result=c.claim(s,code,name);notice="연결을 신청했습니다. 작성자 승인 후 내 참가 기록에 ${result.recordCount}경기가 표시됩니다"}
 fun decide(g:ServerRecordGuest,claim:GuestClaim,approve:Boolean)=request{s,c->c.decideClaim(s,g,claim,approve);serverGuests=c.guests(s);loadRecords(s,c);notice=if(approve)"본인 확인 후 연결을 승인했습니다. 랭킹 확인과는 별도입니다"else "연결 신청을 거절했습니다"}
 fun propose(r:SharedMatchRecord,sets:List<RecordSet>)=request("official"){s,c->c.propose(s,r,sets);loadDetail(s,c,r.id)}
 fun vote(r:SharedMatchRecord,action:String){val p=r.proposal?:return;request("official"){s,c->c.vote(s,r.id,p.id,action);loadDetail(s,c,r.id)}}
 fun requestScoreChange(r:SharedMatchRecord,sets:List<RecordSet>,reason:String)=request{s,c->RecordMemberClient(s.origin).requestChanges(s,r,sets,reason);loadDetail(s,c,r.id);notice="수정 요청을 보냈습니다. 해결 전까지 랭킹 반영은 보류되며 기존 확정 점수는 유지됩니다"}
 fun resolveScoreChange(r:SharedMatchRecord,change:RecordScoreRequest,decision:String)=request{s,c->RecordMemberClient(s.origin).resolve(s,r,change,decision);loadDetail(s,c,r.id);notice="작성자 응답과 새 버전을 저장했습니다. 요청자의 최신 점수 확인 또는 직접 철회 전까지 보류가 유지됩니다"}
 fun approveScoreChange(r:SharedMatchRecord,change:RecordScoreRequest)=request("official"){s,c->RecordMemberClient(s.origin).approveChange(s,r,change);loadDetail(s,c,r.id)}
 fun withdrawHold(r:SharedMatchRecord)=request{s,c->RecordMemberClient(s.origin).withdrawRecordHold(s,r);loadDetail(s,c,r.id);notice="내 보류 요청을 철회했습니다. 점수 동의나 자동 확정은 처리하지 않았습니다"}
 fun personal(r:SharedMatchRecord,sets:List<RecordSet>,note:String)=request("personal"){s,c->selectedRemote=c.personal(s,r,sets,note);notice="내 개인 점수·메모를 저장했습니다. 공식 점수와 랭킹은 바뀌지 않습니다"}
 fun importLegacy(id:String)=request{s,c->selectedRemote=c.importLegacy(s,id);history=c.history(s,checkNotNull(selectedRemote).id,checkNotNull(selectedRemote).mode)}
 fun hide(r:SharedMatchRecord)=request{s,c->c.hide(s,r.id);loadRecords(s,c);selectedRemote=null}
 fun removeLocal(r:LocalMatchRecord){viewModelScope.launch{try{withContext(Dispatchers.IO){repo.remove(r.owner,r.id,r.revision)};if(selectedLocal?.id==r.id){selectedLocal=null;editor=null};refreshLocal()}catch(_:Exception){notice="기기 기록을 삭제하지 못했습니다"}}}
 fun dismissNotice(){notice=null}
}
