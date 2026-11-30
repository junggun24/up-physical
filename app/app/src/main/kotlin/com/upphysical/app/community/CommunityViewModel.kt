package com.upphysical.app.community

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.upphysical.app.account.AccountSession
import com.upphysical.app.account.ApiHttpException
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Session, password and draft content remain in memory; logout cancels work. */
internal class CommunityViewModel:ViewModel(){
 var session by mutableStateOf<AccountSession?>(null);private set
 var posts by mutableStateOf<List<CommunityPost>>(emptyList());private set
 var selected by mutableStateOf<CommunityPost?>(null);private set
 var comments by mutableStateOf<List<CommunityComment>>(emptyList());private set
 var blocks by mutableStateOf<List<CommunityBlock>>(emptyList());private set
 var nextPosts by mutableStateOf("");private set
 var nextComments by mutableStateOf("");private set
 var busy by mutableStateOf(false);private set
 var notice by mutableStateOf<String?>(null);private set
 var bookmarked by mutableStateOf(false);private set
 var displayName by mutableStateOf("")
 var draftId=UUID.randomUUID().toString();private set
 var commentId=UUID.randomUUID().toString();private set
 private var client:CommunityClient?=null
 private var work:Job?=null
 private var generation=0L
 fun logout(){generation++;work?.cancel();work=null;client=null;session=null;posts=emptyList();selected=null;comments=emptyList();blocks=emptyList();nextPosts="";nextComments="";bookmarked=false;busy=false;notice=null;displayName="";newDraft()}
 fun newDraft(){draftId=UUID.randomUUID().toString();commentId=UUID.randomUUID().toString()}
 fun clearNotice(){notice=null}
 var authenticationExpired by mutableStateOf(false);private set
 fun bindSession(value:AccountSession?){
  if(session==value)return
  logout();authenticationExpired=false;session=value
  if(value!=null){client=CommunityClient(value.origin);refresh()}
 }
 fun refresh(onlyBookmarks:Boolean=bookmarked){runAction{bookmarked=onlyBookmarks;selected=null;comments=emptyList();reload()}}
 fun morePosts(){if(nextPosts.isEmpty())return;runAction{val page=api().posts(token(),bookmarked,nextPosts);posts=(posts+page.posts).distinctBy{it.id};nextPosts=page.nextCursor}}
 fun open(id:String){runAction{commentId=UUID.randomUUID().toString();selected=api().post(token(),id);val page=api().comments(token(),id);comments=page.comments;nextComments=page.nextCursor}}
 fun closePost(){selected=null;comments=emptyList();nextComments=""}
 fun cancelDetail(){generation++;work?.cancel();work=null;busy=false;closePost()}
 fun create(title:String,body:String,category:String,onSuccess:()->Unit){runAction{api().create(token(),draftId,title,body,category,displayName);newDraft();reload();notice="게시했습니다";onSuccess()}}
 fun deletePost(id:String){runAction{api().remove(token(),id);closePost();reload();notice="게시물을 삭제했습니다"}}
 fun bookmark(post:CommunityPost){runAction{api().bookmark(token(),post.id,!post.bookmarked);selected=api().post(token(),post.id);reload()}}
 fun addComment(post:String,body:String,onSuccess:()->Unit){runAction{api().comment(token(),post,commentId,body,displayName);commentId=UUID.randomUUID().toString();val page=api().comments(token(),post);comments=page.comments;nextComments=page.nextCursor;onSuccess()}}
 fun moreComments(){val post=selected?:return;if(nextComments.isEmpty())return;runAction{val page=api().comments(token(),post.id,nextComments);comments=(comments+page.comments).distinctBy{it.id};nextComments=page.nextCursor}}
 fun deleteComment(post:String,id:String){runAction{api().removeComment(token(),post,id);val page=api().comments(token(),post);comments=page.comments;nextComments=page.nextCursor}}
 fun report(id:String,isComment:Boolean,reason:String,detail:String,onSuccess:()->Unit){runAction{api().report(token(),id,isComment,reason,detail);notice="신고를 접수했습니다. 검토 결과를 의미하지 않습니다";onSuccess()}}
 fun block(user:String){runAction{api().block(token(),user,true);closePost();reload();notice="이 회원을 차단했습니다"}}
 fun loadBlocks(){runAction{blocks=api().blocks(token())}}
 fun unblock(user:String){runAction{api().block(token(),user,false);blocks=api().blocks(token());reload();notice="내가 설정한 차단을 해제했습니다"}}
 private suspend fun reload(){val page=api().posts(token(),bookmarked);posts=page.posts;nextPosts=page.nextCursor}
 private fun api()=checkNotNull(client){"로그인이 필요합니다"}
 private fun token()=checkNotNull(session){"로그인이 필요합니다"}
 private fun runAction(block:suspend()->Unit){
  if(busy)return;busy=true;notice=null;val current=generation
  work=viewModelScope.launch{try{block()}catch(e:CancellationException){throw e}catch(e:Exception){if(current==generation){notice=if(e is ApiHttpException)e.message else "요청을 처리하지 못했습니다. 입력과 연결 상태를 확인해 주세요";if(e is ApiHttpException&&e.status==401){val message=notice;logout();notice=message;authenticationExpired=true}}}finally{if(current==generation)busy=false}}
 }
}
