package com.upphysical.app.community

import java.util.UUID
import com.upphysical.app.account.AccountSession
import com.upphysical.app.account.ApiTransport
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.*

@Serializable internal data class CommunityPost(
 val id:String,@SerialName("author_id")val authorId:String,@SerialName("display_name")val displayName:String,
 val category:String,val title:String,val body:String,@SerialName("created_at")val createdAt:String,
 val own:Boolean=false,val bookmarked:Boolean=false,
)
@Serializable internal data class CommunityComment(
 val id:String,@SerialName("post_id")val postId:String,@SerialName("author_id")val authorId:String,
 @SerialName("display_name")val displayName:String,val body:String,@SerialName("created_at")val createdAt:String,val own:Boolean=false,
)
@Serializable internal data class CommunityPosts(val posts:List<CommunityPost>,@SerialName("next_cursor")val nextCursor:String="")
@Serializable internal data class CommunityComments(val comments:List<CommunityComment>,@SerialName("next_cursor")val nextCursor:String="")
@Serializable internal data class CommunityBlock(@SerialName("user_id")val userId:String,@SerialName("created_at")val createdAt:String)
@Serializable private data class Blocks(val blocks:List<CommunityBlock>)
@Serializable private data class PostInput(val title:String,val body:String,val category:String,@SerialName("display_name")val displayName:String)
@Serializable private data class CommentInput(val body:String,@SerialName("display_name")val displayName:String)
@Serializable private data class ReportInput(val reason:String,val detail:String)
/** Text-only authenticated API. Credentials and token are never persisted. */
internal class CommunityClient(url:String,http:OkHttpClient=OkHttpClient()){
 private val transport=ApiTransport(url,http)
 private val json=Json{ignoreUnknownKeys=true;encodeDefaults=true}
 suspend fun posts(session:AccountSession,bookmarked:Boolean=false,cursor:String=""):CommunityPosts{
  val reply=json.decodeFromString<CommunityPosts>(exchange("GET","v1/community/posts",session,null,buildMap{if(bookmarked)put("bookmarked","true");if(cursor.isNotEmpty())put("cursor",cursor)}))
  require(reply.posts.size<=50&&reply.nextCursor.length<=180);reply.posts.forEach(::validatePost);return reply
 }
 suspend fun post(session:AccountSession,id:String):CommunityPost=json.decodeFromString<CommunityPost>(exchange("GET",postPath(id),session)).also{validatePost(it);require(it.id==id)}
 suspend fun create(session:AccountSession,id:String,title:String,body:String,category:String,name:String):CommunityPost{
  require(title.isNotBlank()&&title.codePointCount(0,title.length)<=120&&body.isNotBlank()&&body.codePointCount(0,body.length)<=5000&&name.codePointCount(0,name.length)<=40)
  val result=json.decodeFromString<CommunityPost>(exchange("PUT",postPath(id),session,json.encodeToString(PostInput(title,body,category,name))));validatePost(result);require(result.id==id);return result
 }
 suspend fun remove(session:AccountSession,id:String){exchange("DELETE",postPath(id),session)}
 suspend fun comments(session:AccountSession,id:String,cursor:String=""):CommunityComments{
  val result=json.decodeFromString<CommunityComments>(exchange("GET",postPath(id)+"/comments",session,null,if(cursor.isEmpty())emptyMap() else mapOf("cursor" to cursor)))
  require(result.comments.size<=50&&result.nextCursor.length<=180);result.comments.forEach{communityUuid(it.id);communityUuid(it.authorId);require(it.postId==id&&it.body.length<=8000&&it.displayName.length<=256)};return result
 }
 suspend fun comment(session:AccountSession,post:String,id:String,body:String,name:String){
  communityUuid(id);require(body.isNotBlank()&&body.codePointCount(0,body.length)<=2000&&name.codePointCount(0,name.length)<=40)
  val result=json.decodeFromString<CommunityComment>(exchange("PUT",postPath(post)+"/comments/$id",session,json.encodeToString(CommentInput(body,name))));require(result.id==id&&result.postId==post)
 }
 suspend fun removeComment(session:AccountSession,post:String,id:String){communityUuid(id);exchange("DELETE",postPath(post)+"/comments/$id",session)}
 suspend fun bookmark(session:AccountSession,post:String,on:Boolean){exchange(if(on)"PUT" else "DELETE",postPath(post)+"/bookmark",session,if(on)"" else null)}
 suspend fun report(session:AccountSession,id:String,comment:Boolean,reason:String,detail:String){
  communityUuid(id);require(detail.codePointCount(0,detail.length)<=1000)
  exchange("POST","v1/community/"+(if(comment)"comments/" else "posts/")+id+"/reports",session,json.encodeToString(ReportInput(reason,detail)))
 }
 suspend fun block(session:AccountSession,user:String,on:Boolean){communityUuid(user);exchange(if(on)"PUT" else "DELETE","v1/community/blocks/$user",session,if(on)"" else null)}
 suspend fun blocks(session:AccountSession):List<CommunityBlock>{val result=json.decodeFromString<Blocks>(exchange("GET","v1/community/blocks",session)).blocks;require(result.size<=1000);result.forEach{communityUuid(it.userId)};return result}
 private fun postPath(id:String):String{communityUuid(id);return "v1/community/posts/$id"}
 private fun validatePost(p:CommunityPost){communityUuid(p.id);communityUuid(p.authorId);require(p.title.length<=480&&p.body.length<=20000&&p.displayName.length<=256)}
 private suspend fun exchange(method:String,path:String,session:AccountSession,body:String?=null,query:Map<String,String> = emptyMap()):String =
  transport.exchange(method,path,session,body,query)

}
internal fun communityUuid(value:String){require(value.length==36&&runCatching{UUID.fromString(value).toString()==value&&value!="00000000-0000-0000-0000-000000000000"}.getOrDefault(false)){"요청 식별자가 올바르지 않습니다"}}
