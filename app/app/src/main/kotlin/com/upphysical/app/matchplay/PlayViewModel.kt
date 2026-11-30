package com.upphysical.app.matchplay

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.upphysical.app.account.AccountSession
import com.upphysical.app.account.ApiHttpException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class PlayViewModel:ViewModel() {
    var session by mutableStateOf<AccountSession?>(null);private set
    var region by mutableStateOf("");private set
    var mode by mutableStateOf("singles");private set
    var mine by mutableStateOf(false);private set
    var meetings by mutableStateOf<List<PlayMeeting>>(emptyList());private set
    var rankings by mutableStateOf<List<PlayRank>>(emptyList());private set
    var selected by mutableStateOf<PlayMeeting?>(null);private set
    var nextCursor by mutableStateOf("");private set
    var busy by mutableStateOf(false);private set
    var notice by mutableStateOf<String?>(null);private set
    var authenticationExpired by mutableStateOf(false);private set
    var displayName by mutableStateOf("")
    var draftId=UUID.randomUUID().toString();private set
    var resultId=UUID.randomUUID().toString();private set
    private var api:PlayClient?=null
    private var work:Job?=null
    private var generation=0L
    fun bindSession(value:AccountSession?) {
        if(session==value)return
        generation++;work?.cancel();work=null;session=value;api=value?.let { PlayClient(it.origin) };busy=false
        meetings=emptyList();rankings=emptyList();selected=null;nextCursor="";region="";mode="singles";mine=false;displayName="";notice=null;authenticationExpired=false
        draftId=UUID.randomUUID().toString();resultId=UUID.randomUUID().toString()
    }
    fun filter(selectedRegion:String=region,selectedMode:String=mode,onlyMine:Boolean=mine) {
        if(busy)return
        region=selectedRegion;mode=selectedMode;mine=onlyMine;selected=null;rankings=emptyList()
        if(region in playRegions) refresh() else notice="시·도를 직접 선택해 주세요"
    }
    fun refresh()=runAction { val page=client().meetings(token(),region,mode,mine);meetings=page.meetings;nextCursor=page.nextCursor }
    fun more() { if(nextCursor.isNotEmpty())runAction { val page=client().meetings(token(),region,mode,mine,nextCursor);meetings=(meetings+page.meetings).distinctBy { it.id };nextCursor=page.nextCursor } }
    fun open(id:String)=runAction { selected=client().meeting(token(),id);resultId=UUID.randomUUID().toString() }
    fun closeDetails() { generation++;work?.cancel();work=null;busy=false;selected=null;notice=null }
    fun create(title:String,court:String,startsAt:String,onSuccess:()->Unit)=runAction {
        selected=client().create(token(),draftId,region,mode,title,court,startsAt,displayName);draftId=UUID.randomUUID().toString();onSuccess();notice="모집 글을 등록했습니다. 참가 신청은 직접 수락해 주세요"
    }
    fun newDraft() { draftId=UUID.randomUUID().toString() }
    fun apply()=change { a,s,m -> a.apply(s,m.id,displayName) }
    fun leave()=change { a,s,m -> a.leave(s,m.id) }
    fun decide(user:String,accept:Boolean)=change { a,s,m -> a.decideMember(s,m.id,user,accept) }
    fun close(cancel:Boolean)=change { a,s,m -> a.close(s,m.id,cancel) }
    fun propose(teamA:List<String>,sets:List<PlaySet>)=change { a,s,m ->
        val members=m.members.filter { it.state=="accepted" }.map { it.userId }
        val result=a.propose(s,m.id,resultId,teamA,members.filterNot { it in teamA },sets)
        resultId=UUID.randomUUID().toString();result
    }
    fun confirm(approve:Boolean)=change { a,s,m -> a.confirm(s,m.id,requireNotNull(m.result).id,approve) }
    fun withdrawHold()=change{a,s,m->a.withdrawHold(s,m.id)}
    fun loadRankings()=runAction { rankings=client().rankings(token(),region,mode);selected=null }
    private fun change(action:suspend(PlayClient,AccountSession,PlayMeeting)->PlayMeeting)=runAction {
        val current=requireNotNull(selected);selected=action(client(),token(),current);notice="경기 정보를 반영했습니다"
    }
    private fun client()=requireNotNull(api)
    private fun token()=requireNotNull(session)
    private fun runAction(action:suspend()->Unit) {
        if(busy||session==null)return
        busy=true;notice=null;val current=generation
        work=viewModelScope.launch {
            try { action() }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                if(current==generation) {
                    notice=when { e is ApiHttpException && e.status==400 -> "입력과 지원 세트 점수를 확인해 주세요"
                        e is ApiHttpException && e.status==409 -> "정원·참가자·결과 상태가 바뀌었습니다. 새로고침해 주세요"
                        e is ApiHttpException -> e.message
                        e is IllegalArgumentException || e is IllegalStateException -> "입력과 서버 응답을 확인해 주세요"
                        else -> "연결하지 못했습니다. 같은 요청으로 다시 시도해 주세요" }
                    if(e is ApiHttpException && e.status==401) { bindSession(null);authenticationExpired=true;notice="다시 로그인해 주세요" }
                }
            } finally { if(current==generation)busy=false }
        }
    }
}
