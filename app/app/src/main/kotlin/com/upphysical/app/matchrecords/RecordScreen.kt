package com.upphysical.app.matchrecords

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.upphysical.app.account.AccountSignIn
import com.upphysical.app.account.AccountViewModel
import com.upphysical.app.matchplay.playRegions
import java.time.OffsetDateTime
import java.time.ZoneId

@Composable internal fun RecordScreen(serverUrl:String,onClose:()->Unit,initialLegacyMeetingId:String?=null){
 val vm:RecordViewModel=viewModel();val account:AccountViewModel=viewModel();val member:RecordMemberViewModel=viewModel()
 val identity=account.session?.let{it.origin to it.userId}
 val bound=vm.session==account.session
 var tab by remember(identity,initialLegacyMeetingId){mutableStateOf(if(initialLegacyMeetingId==null)"local"else "shared")}
 var searchGuest by remember(identity){mutableStateOf<ServerRecordGuest?>(null)}
 var upload by remember(identity){mutableStateOf<LocalMatchRecord?>(null)}
 var remove by remember(identity){mutableStateOf<LocalMatchRecord?>(null)}
 var claimCode by remember(identity){mutableStateOf("")};var claimName by remember(identity){mutableStateOf("")}
 var approve by remember(identity){mutableStateOf<Pair<ServerRecordGuest,GuestClaim>?>(null)}
 LaunchedEffect(serverUrl){account.observeServer(serverUrl)}
 LaunchedEffect(account.session){vm.bind(account.session);member.bind(account.session)}
 LaunchedEffect(account.session,tab){if(tab!="local"&&account.session!=null){vm.bind(account.session);vm.refreshRemote()}}
 LaunchedEffect(account.session,tab){if(account.session!=null&&tab in listOf("profile","requests","guests")){member.bind(account.session);member.refresh()}}
 LaunchedEffect(member.authenticationExpired){if(member.authenticationExpired)account.expire()}
 LaunchedEffect(vm.authenticationExpired){if(vm.authenticationExpired)account.expire()}
 // ViewModels survive Activity recreation. Only explicit navigation ends this editor;
 // disposing a composition must not discard a retained unsaved/error draft.
 val close={when{member.selected!=null->member.close();vm.selectedLocal!=null->vm.closeLocal();vm.selectedRemote!=null->vm.closeRemote();else->{vm.detach();member.bind(null);account.cancelPendingLogin();onClose()}}}
 BackHandler(onBack=close)
 Surface(Modifier.fillMaxSize()){
  Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
   FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
    Text("개인 경기 기록",style=MaterialTheme.typography.titleLarge)
    TextButton(onClick=close){Text(if(vm.selectedLocal!=null||vm.selectedRemote!=null||member.selected!=null)"목록으로"else "닫기")}
   }
   if(bound)vm.notice?.let{Text(it);TextButton(onClick=vm::dismissNotice){Text("알림 닫기")}}
   if(member.session==account.session)member.notice?.let{Text(it);TextButton(onClick=member::dismissNotice){Text("요청 알림 닫기")}}
   if(vm.busy||member.busy)LinearProgressIndicator(Modifier.fillMaxWidth())
   Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)){
    val local=vm.selectedLocal;val remote=vm.selectedRemote
    if(!bound)Text("계정의 기록을 전환하는 중입니다")else when{
     member.session==account.session&&member.selected!=null->{RecordRequestDetail(member,checkNotNull(member.selected)){id->member.close();tab="shared";vm.openRemote(id)}}
     local!=null->{
      LocalRecordEditor(vm,local)
      if(account.session!=null){
       Button(enabled=!vm.busy&&!vm.unsaved,onClick={upload=local}){Text(if(local.serverRevision>0)"공유 경기 항목 다시 전송"else "현재 계정에 연결·전송")}
       Text("개인 별칭·메모는 전송하지 않습니다. 이미 확정된 경기의 공식 점수는 별도 정정이 필요합니다.")
      }else Text("기기 저장은 로그인 없이 됩니다. 동반자 연결과 공식 확인은 로그인 후 명시적으로 전송하세요.")
      TextButton(enabled=!vm.busy&&!vm.unsaved,onClick={remove=local}){Text("기기에서만 삭제")}
     }
     remote!=null&&account.session!=null->SharedRecordDetail(vm,remote,checkNotNull(account.session).userId)
     else->{
      FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)){
       FilterChip(tab=="local",onClick={tab="local"},label={Text("기기 개인 기록")})
       FilterChip(tab=="shared",onClick={tab="shared"},label={Text("참가·공유 기록")})
       FilterChip(tab=="requests",onClick={tab="requests"},label={Text("받은·보낸 참가 요청")} )
       FilterChip(tab=="profile",onClick={tab="profile"},label={Text("공개 닉네임 설정")} )
       FilterChip(tab=="guests",onClick={tab="guests"},label={Text("게스트 가입 연결")})
      }
      if(tab=="local"){
       Text("무료 · 오프라인 저장 · 영상과 무관한 별도 기록입니다")
       if(account.session!=null)Row{Checkbox(vm.scope.anonymous,{vm.chooseDevice(it)});Text("이 기기의 미가입 기록 보기")}
       Text(if(vm.scope.anonymous)"이 기기 개인 기록 · 계정에 자동 전송되지 않습니다"else "현재 계정 개인 기록 · 다른 계정과 분리됩니다")
       FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
        Button(onClick={vm.create("singles")}){Text("단식 기록 만들기")}
        Button(onClick={vm.create("doubles")}){Text("복식 기록 만들기")}
       }
       if(vm.local.isEmpty())Text("아직 기록이 없습니다. 오늘 날짜로 바로 시작해 보세요.")
       vm.local.forEach{r->OutlinedCard(Modifier.fillMaxWidth()){
        Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
         Text("${r.playedOn} · ${if(r.mode=="singles")"단식"else "복식"} · ${recordScore(r.sets)}")
         Text(if(r.dirty)"기기 저장됨 · 서버 전송 완료 아님"else "공유 항목 전송됨 · 별칭·메모는 기기에만")
         TextButton(onClick={vm.openLocal(r)}){Text("기기 기록 열기 · ${r.id.takeLast(6)}")}
        }
       }}
      }else if(account.session==null){
       Text("기기 개인 기록은 가입 없이 사용할 수 있습니다. 가입 후 받은 연결 코드를 입력하면 작성자 승인 뒤 과거 참가 기록을 이어받습니다.")
       Box(Modifier.heightIn(max=500.dp)){AccountSignIn(serverUrl,account)}
      }else{
       FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
        TextButton(enabled=!vm.busy,onClick={vm.refreshRemote();member.refresh()}){Text("새로고침")}
        TextButton(onClick=account::logout){Text("로그아웃")}
       }
       if(tab=="profile"&&member.session==account.session){NicknameProfileForm(member)}else if(tab=="requests"&&member.session==account.session){RecordRequestList(member)}else if(tab=="shared"){
        Text("내가 공유했거나 연결 승인으로 참가한 기록입니다. 개인 메모·별칭은 상대에게 공개하지 않습니다.")
        initialLegacyMeetingId?.let{id->OutlinedButton(enabled=!vm.busy,onClick={vm.importLegacy(id)}){Text("선택한 모집 경기의 개인 기록·정정 열기")}}
        if(vm.remote.isEmpty())Text("공유·참가 기록이 없습니다. 연결 승인 후 새로고침해 주세요.")
        vm.remote.forEach{r->OutlinedCard(Modifier.fillMaxWidth()){
         Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
          val day=recordDateFromInstant(r.playedAt)
          Text("$day · ${if(r.mode=="singles")"단식"else "복식"} · ${recordScore(r.effectiveSets())}")
          Text(if(r.archived)"이전 참가 기록 보관본"else if(r.personalOverlay!=null)"내 개인 수정 점수 · 공식 점수와 구분"else if(r.confirmedVersion>0)"공식 확정 버전 ${r.confirmedVersion}"else "개인 공유 기록 · 공식 반영 전")
          TextButton(enabled=!vm.busy,onClick={vm.openRemote(r.id)}){Text("참가 기록 열기 · ${r.id.takeLast(6)}")}
         }
        }}
        if(vm.nextCursor.isNotEmpty())OutlinedButton(enabled=!vm.busy,onClick=vm::more){Text("과거 기록 더 보기")}
       }else{
        Text("코드를 받은 본인이 로그인한 뒤 신청하세요. 이름이 같아도 자동 연결하지 않습니다.")
        OutlinedTextField(claimCode,{claimCode=it.take(128)},label={Text("받은 게스트 연결 코드")},visualTransformation=PasswordVisualTransformation(),enabled=!vm.busy,modifier=Modifier.fillMaxWidth())
        OutlinedTextField(claimName,{claimName=it.take(40)},label={Text("작성자에게 알려줄 이름 · 선택")},enabled=!vm.busy,modifier=Modifier.fillMaxWidth())
        Button(enabled=!vm.busy&&claimCode.isNotBlank(),onClick={vm.claim(claimCode.trim(),claimName);claimCode=""}){Text("과거 참가 기록 연결 신청")}
        Text("신청만으로 기록·랭킹이 확정되지 않습니다. 작성자 승인 후 내 참가분만 표시됩니다.")
        HorizontalDivider();Text("내가 기록한 게스트",style=MaterialTheme.typography.titleMedium)
        if(vm.serverGuests.isEmpty())Text("기기 기록을 현재 계정에 연결·전송한 뒤 초대 코드를 만들 수 있습니다.")
        vm.serverGuests.forEach{g->OutlinedCard(Modifier.fillMaxWidth()){
         Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
          val localAlias=vm.accountGuestAliases[g.id]
          Text("${localAlias?:"게스트"} · ${g.id.takeLast(6)} · 관련 경기 ${g.recordCount}개")
          if(g.linkedUserId.isNotEmpty())Text("회원 연결 완료 · 같은 게스트의 과거·미래 참가 기록 연결")
          else FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
           OutlinedButton(enabled=!vm.busy&&!member.busy&&g.recordCount>0&&member.session==account.session,onClick={member.clearSearch();searchGuest=g}){Text("회원 찾기·참가 요청 · ${g.id.takeLast(6)}")}
           OutlinedButton(enabled=!vm.busy&&g.recordCount>0,onClick={vm.makeInvite(g)}){Text("연결 코드 만들기 · ${g.id.takeLast(6)}")}
          }
          g.claims.filter{it.status=="pending"}.forEach{c->
           Text("신청자: ${c.claimantDisplayName.ifBlank{"회원 ${c.claimantUserId.takeLast(6)}"}} · ${if(c.claimantKakaoEligible)"카카오 확인 계정"else "이메일 계정"}")
           Text("현재 관련 경기 ${g.recordCount}개. 본인인지 직접 확인한 뒤 승인해 주세요.")
           FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
            Button(enabled=!vm.busy,onClick={approve=g to c}){Text("연결 승인 확인 · ${c.id.takeLast(6)}")}
            TextButton(enabled=!vm.busy,onClick={vm.decide(g,c,false)}){Text("연결 거절 · ${c.id.takeLast(6)}")}
           }
          }
         }
        }}
       }
      }
     }
    }
   }
  }
 }
 upload?.let{r->AlertDialog(onDismissRequest={upload=null},title={Text("현재 계정에 연결·전송")},text={Text("날짜·코트·지역·참가 팀·점수를 현재 계정에 연결합니다. 이후 다른 계정으로 자동 이전하지 않습니다. 기기 별칭과 메모는 전송하지 않습니다. 연결 승인 후 해당 참가자에게 경기 항목이 보입니다.")},confirmButton={TextButton(onClick={upload=null;vm.upload(r)}){Text("이 계정에 연결·전송")}},dismissButton={TextButton(onClick={upload=null}){Text("취소")}})}
 remove?.let{r->AlertDialog(onDismissRequest={remove=null},title={Text("기기 개인 기록 삭제")},text={Text("기기의 이 기록만 삭제합니다. 이미 공유한 경기·상대 참가 기록·랭킹은 삭제되지 않습니다.")},confirmButton={TextButton(onClick={remove=null;vm.removeLocal(r)}){Text("기기에서 삭제")}},dismissButton={TextButton(onClick={remove=null}){Text("취소")}})}
 approve?.let{(g,c)->AlertDialog(onDismissRequest={approve=null},title={Text("게스트 본인 연결 확인")},text={Text("신청자가 이 게스트 본인인지 직접 확인했나요? 현재 ${g.recordCount}개의 참가 경기와 이후 같은 게스트의 경기가 연결됩니다. 개인 별칭·메모는 공유하지 않으며 공식 점수 동의는 별도입니다.")},confirmButton={TextButton(onClick={approve=null;vm.decide(g,c,true)}){Text("본인 확인 후 연결 승인")}},dismissButton={TextButton(onClick={approve=null}){Text("취소")}})}
 if(bound&&member.session==account.session)searchGuest?.let{GuestMemberSearch(member,it,vm.accountGuestAliases[it.id]){searchGuest=null;member.clearSearch()}}
 if(bound)vm.invite?.let{InviteDialog(it,vm::clearInvite)}
}

@Composable private fun InviteDialog(invite:RecordInvite,onClose:()->Unit){
 val context=LocalContext.current
 AlertDialog(onDismissRequest=onClose,title={Text("게스트 연결 코드")},text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
  Text("${invite.recordCount}개 참가 기록 · 7일 이내 · 만료 ${invite.expiresAt}")
  Text("코드는 비밀번호처럼 다뤄 주세요. 가입·로그인 후 받은 코드로 신청하고, 작성자 승인을 받아야 합니다. 재발급하면 이전 코드는 만료됩니다.")
 }},confirmButton={TextButton(onClick={(context.getSystemService(Context.CLIPBOARD_SERVICE)as ClipboardManager).setPrimaryClip(ClipData.newPlainText("게스트 연결 코드",invite.code))}){Text("코드 복사")}},dismissButton={FlowRow{
  TextButton(onClick={context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,"개인 경기 기록의 게스트 연결 코드입니다. 가입·로그인 후 연결 신청에 입력하세요.\n${invite.code}"),"연결 코드 직접 공유"))}){Text("직접 공유")}
  TextButton(onClick=onClose){Text("닫기")}
 }})
}
