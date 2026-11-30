package com.upphysical.app.account

import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/** Origin-bound, memory-only account credentials. Never serialize this value. */
internal data class AccountSession(val origin:String,val token:String,val userId:String){
 override fun toString()="AccountSession(origin=$origin,userId=$userId,token=<redacted>)"
}
internal class AccountInputException(message:String):IllegalArgumentException(message)
private fun accountRequire(condition:Boolean,message:String){if(!condition)throw AccountInputException(message)}
internal class ApiHttpException(val status:Int):IOException(when(status){
 401->"인증 정보를 확인하고 다시 로그인해 주세요"
 404->"삭제됐거나 접근할 수 없는 항목입니다"
 409->"이미 처리된 요청과 내용이 다릅니다. 새로고침해 주세요"
 413->"보낼 수 있는 크기를 넘었습니다"
 else->"서버 요청을 처리하지 못했습니다 (HTTP $status)"
})

internal class ApiTransport(url:String,http:OkHttpClient=OkHttpClient()) {
 private val base=runCatching{url.trim().toHttpUrl()}.getOrElse{throw AccountInputException("HTTPS 서버 주소를 확인해 주세요")}
 val origin:String=base.toString()
 private val http=http.newBuilder().followRedirects(false).followSslRedirects(false)
  .connectTimeout(15,TimeUnit.SECONDS).callTimeout(45,TimeUnit.SECONDS).build()
 init{accountRequire(base.isHttps&&base.username.isEmpty()&&base.password.isEmpty()&&base.encodedPath=="/"&&base.query==null&&base.fragment==null,"HTTPS 서버 주소만 입력해 주세요")}
 suspend fun exchange(method:String,path:String,session:AccountSession?=null,body:String?=null,query:Map<String,String> = emptyMap()):String {
  require(path.startsWith("v1/")&&!path.contains("..")&&!path.contains('?')&&!path.contains('#'))
  val uri=base.newBuilder().addPathSegments(path).apply{query.forEach{(k,v)->addQueryParameter(k,v)}}.build()
  val request=Request.Builder().url(uri).apply{session?.let{require(it.origin==origin&&it.token.isNotBlank()){ "서버가 변경됐습니다. 다시 로그인해 주세요" };header("Authorization","Bearer ${it.token}")}}
   .method(method,body?.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
  val done=CompletableDeferred<String>();val call=http.newCall(request)
  call.enqueue(object:Callback{
   override fun onFailure(call:Call,e:IOException){done.completeExceptionally(IOException("서버에 연결하지 못했습니다"))}
   override fun onResponse(call:Call,response:Response){
    try{val text=response.use{if(!it.isSuccessful)throw ApiHttpException(it.code);val source=it.body.source();require(it.body.contentLength()<=2*1024*1024L&&!source.request(2*1024*1024L+1)){"서버 응답이 너무 큽니다"};source.readUtf8()};done.complete(text)}catch(e:Exception){done.completeExceptionally(e)}
   }
  })
  // Atomic completion handles callback/cancellation races without double resume.
  try{return done.await()}finally{call.cancel();done.cancel()}
 }
}

@Serializable private data class Credentials(val email:String,val password:String)
@Serializable private data class KakaoCredentials(@SerialName("access_token")val accessToken:String)
@Serializable private data class LoginReply(val token:String,@SerialName("user_id")val userId:String)
internal class AccountClient(url:String,http:OkHttpClient=OkHttpClient()) {
 private val transport=ApiTransport(url,http)
 private val json=Json{ignoreUnknownKeys=true}
 suspend fun authenticate(email:String,password:String,signup:Boolean):AccountSession {
  accountRequire(email.trim().length in 3..254&&password.codePointCount(0,password.length)>=6,"이메일과 6자 이상 비밀번호를 확인해 주세요")
  accountRequire(password.toByteArray(Charsets.UTF_8).size<=72,"비밀번호가 너무 깁니다. 더 짧은 비밀번호를 입력해 주세요")
  val raw=transport.exchange("POST","v1/auth/"+(if(signup)"signup" else "login"),body=json.encodeToString(Credentials(email.trim(),password)))
  return sessionFrom(raw)
 }
 suspend fun authenticateKakao(accessToken:String,config:KakaoLoginConfig):AccountSession {
  config.requireOrigin(transport.origin)
  accountRequire(accessToken.toByteArray(Charsets.UTF_8).size in 1..4096&&accessToken.none{it.isWhitespace()||it.isISOControl()},"카카오 로그인 응답을 확인하지 못했습니다")
  return sessionFrom(transport.exchange("POST","v1/auth/kakao",body=json.encodeToString(KakaoCredentials(accessToken))))
 }
 private fun sessionFrom(raw:String):AccountSession {
  val reply=json.decodeFromString<LoginReply>(raw)
  require(runCatching{UUID.fromString(reply.userId).toString()==reply.userId&&reply.userId!="00000000-0000-0000-0000-000000000000"}.getOrDefault(false)&&reply.token.length in 1..8192)
  return AccountSession(transport.origin,reply.token,reply.userId)
 }
}
