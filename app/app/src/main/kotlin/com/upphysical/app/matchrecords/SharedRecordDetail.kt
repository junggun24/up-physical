package com.upphysical.app.matchrecords

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.upphysical.app.matchplay.playRegions
import java.time.OffsetDateTime
import java.time.ZoneId

@Composable internal fun SharedRecordDetail(vm:RecordViewModel,r:SharedMatchRecord,user:String){
 var personal by remember(r.id,r.personalOverlay?.revision){mutableStateOf(false)}
 var proposal by remember(r.id,r.revision,r.confirmedVersion,r.proposal?.id){mutableStateOf(false)}
 var requestChange by remember(r.id,r.revision){mutableStateOf(false)}
 var hide by remember(r.id){mutableStateOf(false)}
 val confirmed=r.confirmed
 val ownTeam=when{confirmed!=null&&user in confirmed.teamA->"a";confirmed!=null&&user in confirmed.teamB->"b";else->r.participants.find{it.userId==user}?.team}
 val labelA=if(ownTeam=="a")"A팀(내 팀)"else if(ownTeam=="b")"A팀(상대 팀)"else "A팀"
 val labelB=if(ownTeam=="b")"B팀(내 팀)"else if(ownTeam=="a")"B팀(상대 팀)"else "B팀"
 Text("참가 기록 · ${r.id.takeLast(6)}",style=MaterialTheme.typography.titleLarge)
 if(r.archived){Text("이전 참가 기록 보관본",style=MaterialTheme.typography.titleMedium);Text("이후 수정본은 공유되지 않습니다. 보관본의 내 개인 점수·메모와 목록 숨기기만 바꿀 수 있으며 현재 팀의 공식 요청·투표 권한은 없습니다.")}
 val day=recordDateFromInstant(r.playedAt)
 Text("$day · ${if(r.mode=="singles")"단식"else "복식"} · ${playRegions[r.region]?:"지역 미선택"} ${r.court}")
 TextButton(enabled=!vm.busy,onClick={vm.openRemote(r.id)}){Text("이 기록 새로고침")}
 RecordTeams(r)
 if(confirmed!=null){
  Text("현재 공식 확정 · 버전 ${confirmed.version}",style=MaterialTheme.typography.titleMedium)
  OfficialTeams(confirmed)
  Text("전체 세트: ${recordScore(confirmed.sets)}")
  Text("A팀 게임 차 ${signedGames(confirmed.delta)} / B팀 ${signedGames(-confirmed.delta)}")
 }else Text("공식 반영 전 개인 공유 기록: ${recordScore(r.sets)}")
 if(r.personalOverlay!=null){
  Text("내 개인 수정 점수: ${recordScore(r.personalOverlay.sets)}",style=MaterialTheme.typography.titleMedium)
  Text("공식 점수와 다릅니다. 나만 보는 개인 메모·점수는 내 계정으로 서버에 저장됩니다.")
  if(r.personalOverlay.note.isNotEmpty())Text("내 개인 메모: ${r.personalOverlay.note}")
 }
 OutlinedButton(enabled=!vm.busy,onClick={vm.dismissNotice();personal=true}){Text("내 개인 점수·메모 수정")}
 Text("확정 후에도 내 개인 점수·메모는 바로 수정할 수 있습니다. 다른 참가자 기록과 랭킹은 바뀌지 않습니다.")
 val pending=r.proposal?.takeIf{!r.archived&&it.status=="pending"}
 if(pending!=null){
  HorizontalDivider()
  Text("참가자 확인 · 버전 ${pending.version}",style=MaterialTheme.typography.titleLarge)
  OfficialTeams(pending)
  Text("전체 세트: ${recordScore(pending.sets)}")
  Text("제안 게임 차 A팀 ${signedGames(pending.delta)} / B팀 ${signedGames(-pending.delta)}")
  if(confirmed!=null)Text("정정 전 ${recordScore(confirmed.sets)} → 정정 제안 ${recordScore(pending.sets)}. 필요 인원의 새 버전 동의와 수정 요청 해결 전에는 기존 점수·랭킹을 유지합니다.")
  val roster=pending.teamA+pending.teamB
  val rule=RecordApprovalRule(pending.policyVersion,roster.size,pending.requiredVotes)
  Text("확인 정책 v${pending.policyVersion} · ${rule.requirement()} 동의 · 현재 ${pending.approvalCount}명")
  if(pending.onHold)Text("점수 수정 요청 중 · 랭킹 반영 보류")
  roster.forEach{id->Text("회원 ${id.takeLast(6)}: ${if(pending.confirmations.any{it.userId==id&&it.approved})"이 버전 동의함"else "확인 대기"}")}
  var checked by remember(r.id,pending.id,pending.version){mutableStateOf(false)}
  if(user in roster){
   Row{Checkbox(checked,{checked=it},enabled=!vm.busy);Text("버전 ${pending.version}의 참가자·팀·전체 세트를 확인했습니다")}
   FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
    Button(enabled=!vm.busy&&checked&&rule.canVote(pending.version,pending.version,user in roster,pending.onHold,pending.status,r.canApproveOwnHold),onClick={checked=false;vm.vote(r,"confirm")}){Text("버전 ${pending.version} 점수에 동의")}
    OutlinedButton(enabled=!vm.busy,onClick={vm.vote(r,"reject")}){Text("이 버전 반려")}
    if(pending.submittedBy==user)TextButton(enabled=!vm.busy,onClick={vm.vote(r,"cancel")}){Text("제안 취소")}
   }
  }
  Text("${rule.requirement()}가 같은 버전에 직접 동의해야 확정됩니다. 작성자도 자동 동의하지 않습니다. 새 버전에서는 다시 확인하고, 남아 있는 수정 요청도 해결해야 합니다.")
 }else{
  val canPropose=!r.archived&&(if(confirmed!=null)user in confirmed.teamA+confirmed.teamB else r.own)
  if(canPropose)Button(enabled=!vm.busy,onClick={vm.dismissNotice();proposal=true}){Text(if(confirmed==null)"공식 점수 참가자 확인 요청"else "랭킹 점수 정정 요청")}
 }
 if(r.scoreRequestsPending>0||r.myHoldActive){Text("점수 수정 요청 중 · 랭킹 반영 보류",style=MaterialTheme.typography.titleMedium);Text("작성자가 새 버전을 만들어도 요청자의 보류는 남습니다. 최신 점수 확인 또는 본인 철회가 필요합니다. 기존 확정 점수·랭킹은 유지됩니다.")}
 if(!r.archived)OutlinedButton(enabled=!vm.busy,onClick={requestChange=true}){Text("작성자에게 점수 수정 요청")}
 if(r.myHoldActive)OutlinedButton(enabled=!vm.busy,onClick={vm.withdrawHold(r)}){Text("내 보류 철회 · 점수 동의 아님")}
 vm.scoreRequests.forEach{change->
  OutlinedCard(Modifier.fillMaxWidth()){Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
   Text("${change.requesterNickname.ifBlank{if(change.own)"내 요청"else "참가자"}} · 수정 요청 ${change.status}")
   Text("요청 점수: ${recordScore(change.sets)} · ${change.reason}")
   if(change.holdActive)Text("점수 수정 요청 중 · 랭킹 반영 보류")
   if(r.own&&!r.archived&&change.holdActive&&change.status=="open")FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
    OutlinedButton(enabled=!vm.busy,onClick={vm.resolveScoreChange(r,change,"apply")}){Text("요청 점수 반영·새 버전")}
    TextButton(enabled=!vm.busy,onClick={vm.resolveScoreChange(r,change,"decline")}){Text("현재 점수 유지·응답")}
   }
   if(change.own&&change.holdActive&&!r.archived&&r.canApproveOwnHold&&(r.proposal==null||r.proposal.status=="pending")){
    var reviewed by remember(r.id,r.revision,pending?.version,change.id){mutableStateOf(false)}
    Text("최신 점수: ${recordScore(pending?.sets?:confirmed?.sets?:r.sets)} · 기록 버전 ${r.revision}${pending?.let{" / 공식 버전 ${it.version}"}?:""}")
    Row{Checkbox(reviewed,{reviewed=it},enabled=!vm.busy);Text("최신 팀·전체 점수를 확인하고 내 수정 요청을 해결합니다")}
    Button(enabled=!vm.busy&&reviewed,onClick={reviewed=false;vm.approveScoreChange(r,change)}){Text(if(pending!=null)"최신 점수 동의·내 보류 해결"else "최신 개인 점수 확인·내 보류 해결")}
   }
  }}
 }
 Text("새 공식 반영은 서버가 등록 앱의 카카오 계정 전원·회원 연결·지역·완료 세트를 검증합니다. 이메일 가입도 개인 기록 연결은 가능합니다. 기존 확정 경기의 정정 권한은 보존됩니다.")
 if(!r.archived&&vm.history.isNotEmpty()){
  HorizontalDivider();Text("공식 제안·정정 이력",style=MaterialTheme.typography.titleMedium)
  vm.history.forEach{p->
   val status=when(p.status){"confirmed"->"확정";"pending"->"참가자 확인 대기";"rejected"->"반려";"cancelled"->"취소";else->"이전 버전"}
   Text("버전 ${p.version} · $status · ${recordScore(p.sets)} · A팀 ${signedGames(p.delta)} · 정책 v${p.policyVersion} / ${p.requiredVotes}명 필요${if(p.onHold)" · 수정 요청 보류"else ""}")
  }
 }
 TextButton(enabled=!vm.busy,onClick={hide=true}){Text("내 공유 목록에서만 숨기기")}
 if(requestChange)RecordScoreChangeDialog(pending?.sets?:confirmed?.sets?:r.sets,ownTeam,vm.busy,vm.notice,{requestChange=false}){sets,reason->vm.requestScoreChange(r,sets,reason)}
 if(personal)ScoreMemoDialog("내 개인 점수·메모",r.effectiveSets(),r.personalOverlay?.note?:"",labelA,labelB,false,vm.busy,true,vm.notice,{personal=false}){sets,note->vm.personal(r,sets,note)}
 if(proposal)ScoreMemoDialog(if(confirmed==null)"공식 점수 확인 요청"else "랭킹 점수 정정 요청",confirmed?.sets?:r.sets,"",labelA,labelB,true,vm.busy,confirmed!=null,vm.notice,{proposal=false}){sets,_->vm.propose(r,sets)}
 if(hide)AlertDialog(onDismissRequest={hide=false},title={Text("내 목록에서만 숨기기")},text={Text("다른 참가자의 기록과 확정 점수·랭킹은 유지됩니다.")},confirmButton={TextButton(onClick={hide=false;vm.hide(r)}){Text("내 목록에서 숨기기")}},dismissButton={TextButton(onClick={hide=false}){Text("취소")}})
}

@Composable private fun ScoreMemoDialog(title:String,initial:List<RecordSet>,initialNote:String,labelA:String,labelB:String,official:Boolean,busy:Boolean,editable:Boolean,error:String?,onClose:()->Unit,onSave:(List<RecordSet>,String)->Unit){
 var sets by remember{mutableStateOf(initial)};var note by remember{mutableStateOf(initialNote)};var acknowledged by remember{mutableStateOf(false)}
 AlertDialog(onDismissRequest=onClose,title={Text(title)},text={Column(Modifier.heightIn(max=460.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
  if(official)Text("정정 초기값은 현재 공식 점수입니다. 내 개인 수정 점수를 자동으로 사용하지 않습니다. 새 버전에 필요한 인원의 확인과 수정 요청 해결 전까지 기존 랭킹은 유지됩니다. 새 복식은 4명 중 3명, 단식은 2명이며 기존 정책은 화면의 기준을 따릅니다.")else Text("나만 보는 점수·메모를 내 계정에 저장합니다. 공식 점수와 랭킹은 유지됩니다.")
  error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
  if(official&&!editable)Text("첫 공식 요청은 현재 공유한 원본 점수로 보냅니다. 점수를 바꾸려면 기기 개인 기록에서 수정·전송한 뒤 새로고침해 주세요.")
  RecordScoreEditor(sets,!busy&&editable,labelA,labelB){sets=it}
  if(!official)OutlinedTextField(note,{note=it.take(500)},label={Text("나만 보는 메모 · 서버 저장")},modifier=Modifier.fillMaxWidth(),minLines=2)
  if(official&&!sets.all{it.complete()})Text("공식 반영은 6게임 종료 또는 7:5·7:6 완료 세트만 지원합니다. 미완료 점수는 개인 기록에 저장하세요.")
  if(official)Row{Checkbox(acknowledged,{acknowledged=it});Text("이 점수로 참가자 확인 요청을 보냅니다")}
 }},confirmButton={TextButton(enabled=!busy&&(!official||(acknowledged&&sets.all{it.complete()})),onClick={onSave(sets,note)}){Text(if(official)"새 버전 확인 요청"else "내 개인 기록 저장")}},dismissButton={TextButton(onClick=onClose){Text("취소")}})
}
