package com.upphysical.app.matchrecords

import android.app.DatePickerDialog
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.upphysical.app.matchplay.playRegions
import java.time.LocalDate

internal fun recordScore(sets:List<RecordSet>)=sets.joinToString(" · "){"${it.a}:${it.b}"}
internal fun signedGames(value:Int)=if(value>0)"+$value"else value.toString()

@Composable internal fun RecordScoreEditor(sets:List<RecordSet>,enabled:Boolean=true,labelA:String="A팀",labelB:String="B팀",onChange:(List<RecordSet>)->Unit) {
 sets.forEachIndexed{index,set->
  FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
   ScoreNumber("${index+1}세트 $labelA",set.a,enabled){a->onChange(sets.mapIndexed{i,s->if(i==index)s.copy(a=a)else s})}
   ScoreNumber("${index+1}세트 $labelB",set.b,enabled){b->onChange(sets.mapIndexed{i,s->if(i==index)s.copy(b=b)else s})}
   if(sets.size>1)TextButton(enabled=enabled,onClick={onChange(sets.filterIndexed{i,_->i!=index})}){Text("${index+1}세트 삭제")}
  }
 }
 FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
  OutlinedButton(enabled=enabled&&sets.size<5,onClick={onChange(sets+RecordSet())}){Text("세트 추가")}
  TextButton(enabled=enabled,onClick={onChange(sets.map{RecordSet(it.b,it.a)})}){Text("A·B 점수 뒤집기")}
 }
}
@Composable private fun ScoreNumber(label:String,value:Int,enabled:Boolean,onChange:(Int)->Unit){
 var open by remember{mutableStateOf(false)}
 Box{
  OutlinedButton(onClick={open=true},enabled=enabled){Text("$label: $value")}
  DropdownMenu(open,{open=false},modifier=Modifier.heightIn(max=280.dp)){
   (0..99).forEach{score->DropdownMenuItem(text={Text(score.toString())},onClick={open=false;onChange(score)})}
  }
 }
}

@Composable internal fun LocalRecordEditor(vm:RecordViewModel,r:LocalMatchRecord){
 val context=LocalContext.current
 var regionOpen by remember(r.id){mutableStateOf(false)}
 var guestMenu by remember(r.id){mutableStateOf<Int?>(null)}
 var guestSearch by remember(r.id){mutableStateOf("")}
 var addSlot by remember(r.id){mutableStateOf<Int?>(null)}
 var newAlias by remember(r.id){mutableStateOf("")}
 var rename by remember(r.id){mutableStateOf<LocalRecordGuest?>(null)}
 val enabled=!vm.syncingLocal
 Text(if(r.mode=="singles")"단식 개인 기록"else "복식 개인 기록",style=MaterialTheme.typography.titleLarge)
 Text(if(vm.saving)"기기에 저장 중"else if(vm.unsaved)"변경 저장 대기 · 화면을 닫기 전에 확인해 주세요"else "기기에 저장됨 · 가입·네트워크 없이 열 수 있어요")
 if(vm.unsaved)OutlinedButton(onClick=vm::retrySave){Text("저장 재시도")}
 val date=LocalDate.parse(r.playedOn)
 TextButton(enabled=enabled,onClick={DatePickerDialog(context,{_,y,m,d->vm.editLocal(r.copy(playedOn=LocalDate.of(y,m+1,d).toString()))},date.year,date.monthValue-1,date.dayOfMonth).show()}){Text("날짜: ${r.playedOn}")}
 Box{
  OutlinedButton(onClick={regionOpen=true},enabled=enabled){Text("지역: ${playRegions[r.region]?:"선택 안 함"}")}
  DropdownMenu(regionOpen,{regionOpen=false}){
   DropdownMenuItem(text={Text("선택 안 함")},onClick={regionOpen=false;vm.editLocal(r.copy(region=""))})
   playRegions.forEach{(key,label)->DropdownMenuItem(text={Text(label)},onClick={regionOpen=false;vm.editLocal(r.copy(region=key))})}
  }
 }
 OutlinedTextField(r.court,{vm.editLocal(r.copy(court=it.take(100)))},label={Text("코트 · 선택")},enabled=enabled,modifier=Modifier.fillMaxWidth())
 Text("참가자 · 별칭은 이 기기에만 저장됩니다",style=MaterialTheme.typography.titleMedium)
 r.participants.forEachIndexed{index,seat->
  val guest=vm.guests.find{it.id==seat.guestId}
  FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
   Box{
    OutlinedButton(enabled=enabled,onClick={guestMenu=index;guestSearch=""}){Text("${seat.team.uppercase()}팀: ${if(seat.guestId.isEmpty())"나"else guest?.alias?:"게스트"}")}
    DropdownMenu(guestMenu==index,{guestMenu=null},modifier=Modifier.heightIn(max=360.dp)){
     OutlinedTextField(guestSearch,{guestSearch=it},label={Text("기기 게스트 검색")},modifier=Modifier.width(220.dp))
     DropdownMenuItem(text={Text("나")},onClick={guestMenu=null;vm.replaceGuest(index,"")})
     vm.guests.filter{it.alias.contains(guestSearch,true)}.take(50).forEach{g->DropdownMenuItem(text={Text(g.alias)},onClick={guestMenu=null;vm.replaceGuest(index,g.id)})}
     DropdownMenuItem(text={Text("새 게스트 만들기")},onClick={guestMenu=null;newAlias="";addSlot=index})
    }
   }
   if(guest!=null)TextButton(enabled=enabled,onClick={rename=guest;newAlias=guest.alias}){Text("별칭 수정")}
  }
 }
 Text("모르는 동반자는 게스트로 남겨도 됩니다. 같은 동반자는 기존 게스트를 선택해 주세요.")
 val ownTeam=r.participants.single{it.guestId.isEmpty()}.team
 RecordScoreEditor(r.sets,enabled,if(ownTeam=="a")"A팀(내 팀)"else "A팀(상대 팀)",if(ownTeam=="b")"B팀(내 팀)"else "B팀(상대 팀)"){vm.editLocal(r.copy(sets=it))}
 Text("미완료 세트도 개인 기록으로 저장할 수 있어요. 공식 반영은 완료 세트와 참가자 확인이 필요합니다.")
 OutlinedTextField(r.memo,{vm.editLocal(r.copy(memo=it.take(500)))},label={Text("개인 메모 · 기기에만 저장")},enabled=enabled,modifier=Modifier.fillMaxWidth(),minLines=2)
 if(addSlot!=null||rename!=null)AlertDialog(onDismissRequest={addSlot=null;rename=null},title={Text("기기 게스트 별칭")},text={OutlinedTextField(newAlias,{newAlias=it.take(40)},label={Text("별칭")})},confirmButton={TextButton(enabled=newAlias.isNotBlank(),onClick={addSlot?.let{vm.addGuest(it,newAlias)};rename?.let{vm.renameGuest(it.id,newAlias)};addSlot=null;rename=null}){Text("저장")}},dismissButton={TextButton(onClick={addSlot=null;rename=null}){Text("취소")}})
}

@Composable internal fun RecordTeams(r:SharedMatchRecord){
 for(team in listOf("a","b")){
  val names=r.participants.filter{it.team==team}.mapIndexed{index,p->when{p.alias.isNotBlank()&&r.own->p.alias;p.userId.isNotBlank()->"회원 ${p.userId.takeLast(6)}";else->"참가자 ${index+1}"}}
  Text("${team.uppercase()}팀: ${names.joinToString(" · ")}")
 }
}
@Composable internal fun OfficialTeams(p:RecordProposal){
 Text("A팀: ${p.teamA.joinToString(" · "){"회원 ${it.takeLast(6)}"}}")
 Text("B팀: ${p.teamB.joinToString(" · "){"회원 ${it.takeLast(6)}"}}")
}
