package com.upphysical.app.community

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.upphysical.app.account.AccountViewModel
import com.upphysical.app.account.AccountSignIn

private val categories=linkedMapOf("practice" to "연습일지","question" to "질문","equipment" to "장비","court" to "코트 정보")
private val reportReasons=linkedMapOf("spam" to "스팸","abuse" to "욕설·괴롭힘","privacy" to "개인정보 노출","rights" to "권리 침해","other" to "기타")
private data class ReportTarget(val id:String,val comment:Boolean)

@Composable
internal fun CommunityScreen(serverUrl:String,onClose:()->Unit,vm:CommunityViewModel=viewModel(),account:AccountViewModel=viewModel()){
 val identity=account.session
 val drafts=remember(identity){CommunityDrafts()}
 var writing by remember(identity){mutableStateOf(false)}
 var title by drafts::title;var body by drafts::body;var category by remember(identity){mutableStateOf("practice")}
 var publishConfirmed by drafts::publishConfirmed;var comment by remember(identity,vm.selected?.id){mutableStateOf("")}
 var report by remember(identity){mutableStateOf<ReportTarget?>(null)};var reportReason by remember(identity){mutableStateOf("spam")};var reportDetail by drafts::reportDetail
 var blockUser by remember(identity){mutableStateOf<String?>(null)};var deletePost by remember(identity){mutableStateOf<String?>(null)}
 var showingBlocks by remember(identity){mutableStateOf(false)}
 fun leave(){vm.logout();drafts.clear();comment="";onClose()}
 BackHandler{
  when{report!=null->report=null;writing->{writing=false;publishConfirmed=false};showingBlocks->showingBlocks=false;vm.selected!=null->vm.cancelDetail();else->leave()}
 }
 LaunchedEffect(serverUrl){account.observeServer(serverUrl)}
 LaunchedEffect(identity){vm.bindSession(identity)}
 LaunchedEffect(vm.authenticationExpired){if(vm.authenticationExpired)account.expire()}
 DisposableEffect(drafts){onDispose{drafts.clear();vm.logout()}}
 Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
  Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
   TextButton(onClick={leave()}){Text("닫기")};Text("커뮤니티",style=MaterialTheme.typography.titleLarge)
   if(identity!=null)TextButton(onClick={drafts.clear();comment="";vm.logout();account.logout();writing=false;showingBlocks=false}){Text("로그아웃")}
  }
  if(vm.busy)LinearProgressIndicator(Modifier.fillMaxWidth())
  vm.notice?.let{message->Card(Modifier.fillMaxWidth()){Text(message,Modifier.padding(12.dp));TextButton(onClick=vm::clearNotice){Text("확인")}}}
  if(identity==null){
   AccountSignIn(serverUrl,account)
  }else if(writing){
   Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
    Text("새 글",style=MaterialTheme.typography.titleMedium)
    NameField(vm.displayName,{vm.displayName=it},!vm.busy)
    FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)){categories.forEach{(key,label)->FilterChip(selected=category==key,onClick={category=key},label={Text(label)},enabled=!vm.busy)}}
    OutlinedTextField(title,{if(it.codePointCount(0,it.length)<=120)title=it},label={Text("제목 · 120자 이내")},enabled=!vm.busy,modifier=Modifier.fillMaxWidth())
    OutlinedTextField(body,{if(it.codePointCount(0,it.length)<=5000)body=it},label={Text("내용 · 5,000자 이내")},minLines=6,enabled=!vm.busy,modifier=Modifier.fillMaxWidth())
    Row{Checkbox(publishConfirmed,{publishConfirmed=it},enabled=!vm.busy);Text("이 글을 로그인한 모든 회원에게 공개합니다. 타인의 개인정보는 포함하지 않았어요.",Modifier.weight(1f))}
    Button(onClick={vm.create(title,body,category){writing=false;title="";body="";publishConfirmed=false}},enabled=!vm.busy&&title.isNotBlank()&&body.isNotBlank()&&publishConfirmed,modifier=Modifier.fillMaxWidth()){Text("게시하기")}
    TextButton(onClick={writing=false;publishConfirmed=false},enabled=!vm.busy){Text("작성 취소")}
   }
  }else if(showingBlocks){
   Text("내가 차단한 회원",style=MaterialTheme.typography.titleMedium)
   Text("차단한 회원의 글과 댓글은 서로 볼 수 없어요.")
   LazyColumn(Modifier.weight(1f)) {
    items(vm.blocks,key={it.userId}) { blocked ->
     Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
      Text("회원 "+blocked.userId.takeLast(6))
      TextButton(onClick={vm.unblock(blocked.userId)},enabled=!vm.busy) { Text("차단 해제") }
     }
    }
    if(vm.blocks.isEmpty())item { Text("차단한 회원이 없습니다") }
   }
   TextButton(onClick={showingBlocks=false}){Text("목록으로")}
  }else{
   val post=vm.selected
   if(post==null){
    FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)){Button(onClick={writing=true;vm.newDraft()},enabled=!vm.busy){Text("글쓰기")};OutlinedButton(onClick={vm.refresh()},enabled=!vm.busy){Text("새로고침")};TextButton(onClick={showingBlocks=true;vm.loadBlocks()},enabled=!vm.busy){Text("차단 관리")}}
    Row{FilterChip(selected=!vm.bookmarked,onClick={vm.refresh(false)},label={Text("전체 글")},enabled=!vm.busy);Spacer(Modifier.width(8.dp));FilterChip(selected=vm.bookmarked,onClick={vm.refresh(true)},label={Text("내 북마크")},enabled=!vm.busy)}
    LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)){
     if(vm.posts.isEmpty()&&!vm.busy)item{Text(if(vm.bookmarked)"저장한 북마크가 없습니다" else "아직 게시물이 없습니다. 첫 이야기를 남겨보세요")}
     items(vm.posts,key={it.id}){p->Card(onClick={if(!vm.busy)vm.open(p.id)},modifier=Modifier.fillMaxWidth()){Column(Modifier.padding(14.dp)){Text(categories[p.category]?:p.category,style=MaterialTheme.typography.labelMedium);Text(p.title,style=MaterialTheme.typography.titleMedium);Text(p.displayName+" · "+p.createdAt.take(10),style=MaterialTheme.typography.bodySmall)}}}
     if(vm.nextPosts.isNotEmpty())item{OutlinedButton(onClick=vm::morePosts,enabled=!vm.busy,modifier=Modifier.fillMaxWidth()){Text("더 보기")}}
    }
   }else{
    TextButton(onClick=vm::cancelDetail){Text("목록으로")}
    LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(12.dp)){
     item{Text(post.title,style=MaterialTheme.typography.titleLarge);Text(post.displayName+" · 표시명은 본인 인증 정보가 아니에요",style=MaterialTheme.typography.bodySmall);Text(post.body,Modifier.padding(vertical=12.dp))
      Row{TextButton(onClick={vm.bookmark(post)},enabled=!vm.busy){Text(if(post.bookmarked)"북마크 해제" else "북마크")};if(post.own){TextButton(onClick={deletePost=post.id},enabled=!vm.busy){Text("삭제")}}else{TextButton(onClick={report=ReportTarget(post.id,false)},enabled=!vm.busy){Text("신고")};TextButton(onClick={blockUser=post.authorId},enabled=!vm.busy){Text("회원 차단")}}}}
     item{HorizontalDivider();Text("댓글",style=MaterialTheme.typography.titleMedium);NameField(vm.displayName,{vm.displayName=it},!vm.busy)
      OutlinedTextField(comment,{if(it.codePointCount(0,it.length)<=2000)comment=it},label={Text("댓글 · 2,000자 이내")},modifier=Modifier.fillMaxWidth(),enabled=!vm.busy)
      Button(onClick={vm.addComment(post.id,comment){comment=""}},enabled=!vm.busy&&comment.isNotBlank()){Text("댓글 게시")}}
     items(vm.comments,key={it.id}){c->Column{Text(c.displayName,style=MaterialTheme.typography.labelLarge);Text(c.body);Row{if(c.own){TextButton(onClick={vm.deleteComment(post.id,c.id)},enabled=!vm.busy){Text("삭제")}}else{TextButton(onClick={report=ReportTarget(c.id,true)},enabled=!vm.busy){Text("신고")};TextButton(onClick={blockUser=c.authorId},enabled=!vm.busy){Text("회원 차단")}}}}}
     if(vm.nextComments.isNotEmpty())item{TextButton(onClick=vm::moreComments,enabled=!vm.busy){Text("댓글 더 보기")}}
    }
   }
  }
 }
 report?.let{target->AlertDialog(onDismissRequest={if(!vm.busy)report=null},title={Text("신고하기")},text={Column(Modifier.verticalScroll(rememberScrollState())){Text("신고는 운영자 검토를 위해 접수됩니다.");reportReasons.forEach{(key,label)->Row{RadioButton(selected=reportReason==key,onClick={reportReason=key},enabled=!vm.busy);Text(label)}};OutlinedTextField(reportDetail,{if(it.codePointCount(0,it.length)<=1000)reportDetail=it},label={Text("추가 설명 · 선택")})}},confirmButton={TextButton(onClick={vm.report(target.id,target.comment,reportReason,reportDetail){report=null;reportDetail=""}},enabled=!vm.busy){Text("신고 접수")}},dismissButton={TextButton(onClick={report=null},enabled=!vm.busy){Text("취소")}})}
 blockUser?.let{user->AlertDialog(onDismissRequest={blockUser=null},title={Text("이 회원을 차단할까요?")},text={Text("서로의 게시물과 댓글을 볼 수 없고 댓글을 남길 수 없어요. 내가 설정한 차단은 차단 관리에서 해제할 수 있어요.")},confirmButton={TextButton(onClick={blockUser=null;vm.block(user)},enabled=!vm.busy){Text("차단")}},dismissButton={TextButton(onClick={blockUser=null}){Text("취소")}})}
 deletePost?.let{id->AlertDialog(onDismissRequest={deletePost=null},title={Text("게시물을 삭제할까요?")},text={Text("본문과 댓글을 더 이상 볼 수 없으며 되돌릴 수 없어요.")},confirmButton={TextButton(onClick={deletePost=null;vm.deletePost(id)},enabled=!vm.busy){Text("삭제")}},dismissButton={TextButton(onClick={deletePost=null}){Text("취소")}})}
}

@Composable private fun NameField(name:String,onChange:(String)->Unit,enabled:Boolean){OutlinedTextField(name,{if(it.codePointCount(0,it.length)<=40)onChange(it)},label={Text("표시 이름 · 선택, 40자 이내")},supportingText={Text("미입력 시 익명회원으로 표시돼요. 본명이나 이메일은 쓰지 마세요.")},singleLine=true,enabled=enabled,modifier=Modifier.fillMaxWidth())}
