package com.upphysical.app.matchrecords

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.upphysical.app.matchplay.playRegions

@Composable internal fun NicknameProfileForm(vm:RecordMemberViewModel){
 var name by remember(vm.session?.origin,vm.session?.userId,vm.profile){mutableStateOf(vm.profile.nickname)}
 var searchable by remember(vm.session?.origin,vm.session?.userId,vm.profile){mutableStateOf(vm.profile.searchable)}
 Text("공개 닉네임 · 선택",style=MaterialTheme.typography.titleMedium)
 Text("닉네임을 설정하면 작성자가 회원을 찾아 참가 연결 요청을 보낼 수 있습니다. 개인 별칭·이메일·메모는 검색되지 않습니다.")
 OutlinedTextField(name,{name=it.take(80)},label={Text("공개 닉네임 · 2~20자")},enabled=!vm.busy,modifier=Modifier.fillMaxWidth())
 Row{Checkbox(searchable,{searchable=it},enabled=!vm.busy);Text("다른 회원의 닉네임 검색에 내 계정 표시")}
 Button(enabled=!vm.busy,onClick={vm.saveProfile(name,searchable)}){Text("닉네임 설정 저장")}
 Text("글자·숫자·_·-만 사용할 수 있습니다. 같은 닉네임은 사용할 수 없으며, 비워서 검색 표시를 끄면 해제됩니다.")
}

@Composable internal fun GuestMemberSearch(vm:RecordMemberViewModel,g:ServerRecordGuest,privateAlias:String?,onClose:()->Unit){
 var query by remember(g.id){mutableStateOf("")};var target by remember(g.id){mutableStateOf<NicknameMember?>(null)}
 var checked by remember(g.id,target?.userId,g.scopeDigest){mutableStateOf(false)}
 AlertDialog(onDismissRequest=onClose,title={Text("게스트의 회원 찾기")},text={Column(Modifier.heightIn(max=500.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
  Text("내 게스트 ${privateAlias?:"게스트"} · ${g.id.takeLast(6)} · 관련 경기 ${g.recordCount}개. 동일한 이름만으로 연결하지 않습니다. 실제 본인인지 확인한 회원을 직접 선택하세요.")
  if(vm.profile.nickname.isEmpty())Text("요청을 보내기 전에 공개 닉네임을 설정해 주세요.",color=MaterialTheme.colorScheme.error)
  OutlinedTextField(query,{query=it.take(80);target=null;vm.clearSearch()},label={Text("회원 닉네임 검색")},modifier=Modifier.fillMaxWidth(),enabled=!vm.busy)
  OutlinedButton(enabled=!vm.busy,onClick={target=null;vm.search(query)}){Text("닉네임 검색")}
  vm.members.forEach{m->Row{RadioButton(target?.userId==m.userId,{target=m},enabled=!vm.busy);Text(m.nickname)}}
  if(vm.searchLimited)Text("후보는 최대 10명입니다. 더 정확한 닉네임으로 검색하세요.")
  target?.let{Text("선택한 회원: ${it.nickname}");Row{Checkbox(checked,{checked=it},enabled=!vm.busy);Text("이 게스트 본인에게 관련 경기의 날짜·팀·점수 확인 요청을 보냅니다")}}
  Text("상대가 직접 수락해야 연결됩니다. 과거와 이후 같은 게스트의 참가 기록이 이어지며 개인 별칭·메모는 보내지 않습니다. 점수 동의는 별도입니다.")
  vm.notice?.let{Text(it)}
 }},confirmButton={TextButton(enabled=!vm.busy&&checked&&target!=null&&vm.profile.nickname.isNotEmpty(),onClick={vm.send(g,checkNotNull(target));target=null;checked=false}){Text("선택한 회원에게 요청 보내기")}},dismissButton={TextButton(onClick=onClose){Text("닫기")}})
}

@Composable internal fun RecordRequestList(vm:RecordMemberViewModel){
 var inbox by remember{mutableStateOf(true)}
 FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
  FilterChip(inbox,{inbox=true},label={Text("받은 요청")});FilterChip(!inbox,{inbox=false},label={Text("보낸 요청")})
 }
 Text("본인 참가 연결을 수락해도 공식 점수에는 자동 동의하지 않습니다.")
 val rows=if(inbox)vm.incoming else vm.outgoing
 if(rows.isEmpty())Text(if(inbox)"받은 참가 요청이 없습니다"else "보낸 참가 요청이 없습니다")
 rows.forEach{r->OutlinedCard(Modifier.fillMaxWidth()){Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
  Text("${if(inbox)r.authorNickname else r.targetNickname} · 경기 ${r.recordCount}개 · ${linkStatus(r.status)}")
  if(r.stale)Text("점수나 참가 기록 변경됨 · 최신 요청 필요")
  if(r.changesRequested)Text("점수 수정 요청이 있습니다")
  TextButton(enabled=!vm.busy,onClick={vm.open(r.id)}){Text("${if(inbox)"받은"else "보낸"} 참가 요청 열기 · ${r.id.takeLast(6)}")}
 }}}
 if((if(inbox)vm.incomingCursor else vm.outgoingCursor).isNotEmpty())OutlinedButton(enabled=!vm.busy,onClick={vm.more(inbox)}){Text("이전 요청 더 보기")}
}
private fun linkStatus(value:String)=when(value){"pending"->"본인 확인 대기";"accepted"->"본인 연결 수락됨";"declined"->"거절됨";"revoked"->"이전 요청 무효";else->"만료됨"}

@Composable internal fun RecordRequestDetail(vm:RecordMemberViewModel,r:RecordLinkRequest,onOpenRecord:(String)->Unit){
 val recipient=vm.session?.userId==r.targetUserId
 var checked by remember(r.id,r.scopeDigest,r.stale){mutableStateOf(false)}
 var change by remember(r.id,r.scopeDigest){mutableStateOf<RecordLinkPreview?>(null)}
 Text("${r.authorNickname} → ${r.targetNickname}",style=MaterialTheme.typography.titleLarge)
 Text("${linkStatus(r.status)} · 참가 경기 ${r.recordCount}개 · 요청 당시 내용")
 TextButton(enabled=!vm.busy,onClick={vm.open(r.id)}){Text("참가 요청 새로고침")}
 if(r.stale)Text("요청 뒤 기록이 변경됐습니다. 이전 점수로 수락하지 말고 작성자에게 최신 요청을 부탁해 주세요.",color=MaterialTheme.colorScheme.error)
 if(r.changesRequested)Text("점수 수정 요청 중 · 랭킹 반영 보류")
 vm.previews.forEach{p->OutlinedCard(Modifier.fillMaxWidth()){Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
  Text("${recordDateFromInstant(p.playedAt)} · ${if(p.mode=="singles")"단식"else "복식"} · ${playRegions[p.region]?:"지역 미선택"} ${p.court}")
  Text("참가 팀: ${if(p.targetTeam=="a")"A팀"else "B팀"} · 기록 버전 ${p.revision}")
  Text("전체 세트: ${recordScore(p.sets)}")
  if(recipient&&r.status=="pending")OutlinedButton(enabled=!vm.busy&&!r.stale,onClick={change=p}){Text("이 경기 점수 수정 요청 · ${p.id.takeLast(6)}")}
  if(recipient&&r.status=="accepted")TextButton(enabled=!vm.busy,onClick={onOpenRecord(p.id)}){Text("연결된 참가 기록·점수 확인 · ${p.id.takeLast(6)}")}
 }}}
 if(vm.previewCursor.isNotEmpty())TextButton(enabled=!vm.busy,onClick=vm::morePreview){Text("요청의 과거 경기 더 보기")}
 Text("개인 별칭·메모와 다른 참가자 계정은 공개하지 않습니다. 신원 수락은 점수 동의가 아닙니다.")
 if(recipient&&r.status=="pending"){
  Row{Checkbox(checked,{checked=it},enabled=!vm.busy&&!r.stale);Text("내 참가 기록과 날짜·팀·전체 점수를 확인했습니다. 본인 참가 연결만 수락합니다")}
  FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
   Button(enabled=!vm.busy&&checked&&!r.stale,onClick={checked=false;vm.accept(r)}){Text("본인 참가 연결 수락 · 점수 동의 아님")}
   OutlinedButton(enabled=!vm.busy,onClick={vm.act(r,"decline")}){Text("참가 연결 거절")}
  }
 }else if(!recipient&&r.status=="pending")TextButton(enabled=!vm.busy,onClick={vm.act(r,"cancel")}){Text("보낸 참가 요청 취소")}
 vm.changes.forEach{c->
  Text("점수 수정 요청 · ${recordScore(c.sets)} · ${c.reason}")
  if(c.holdActive)Text("점수 수정 요청 중 · 랭킹 반영 보류")
  if(recipient&&r.status=="pending"&&c.own&&c.holdActive)TextButton(enabled=!vm.busy,onClick={vm.withdraw(r,c)}){Text("내 수정 요청 철회 · 점수 동의 아님")}
 }
 change?.let{p->RecordScoreChangeDialog(p.sets,p.targetTeam,vm.busy,vm.notice,{change=null}){sets,reason->vm.requestChanges(r,p,sets,reason)}}
}

@Composable internal fun RecordScoreChangeDialog(initial:List<RecordSet>,ownTeam:String?,busy:Boolean,error:String?,onClose:()->Unit,onSave:(List<RecordSet>,String)->Unit){
 var sets by remember{mutableStateOf(initial)};var reason by remember{mutableStateOf("")}
 AlertDialog(onDismissRequest=onClose,title={Text("점수 수정 요청")},text={Column(Modifier.heightIn(max=460.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
  Text("수정 요청이 남아 있으면 랭킹 반영을 보류합니다. 작성자 응답 후에도 본인이 최신 점수를 확인하거나 요청을 철회해야 합니다. 이미 확정된 점수는 새 정정 완료 전까지 유지됩니다.")
  RecordScoreEditor(sets,!busy,if(ownTeam=="a")"A팀(내 팀)"else if(ownTeam=="b")"A팀(상대 팀)"else "A팀",if(ownTeam=="b")"B팀(내 팀)"else if(ownTeam=="a")"B팀(상대 팀)"else "B팀"){sets=it}
  OutlinedTextField(reason,{reason=it.take(300)},label={Text("작성자에게 보낼 수정 이유")},modifier=Modifier.fillMaxWidth(),minLines=2,enabled=!busy)
  error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
 }},confirmButton={TextButton(enabled=!busy&&reason.isNotBlank(),onClick={onSave(sets,reason)}){Text("이 점수로 수정 요청 보내기")}},dismissButton={TextButton(onClick=onClose){Text("닫기")}})
}
