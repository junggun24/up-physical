package com.upphysical.app.account

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Public native client identifier and the only backend allowed to receive a Kakao token. */
internal data class KakaoLoginConfig(val nativeKey:String,val apiOrigin:String) {
 private fun origin(value:String):String?=value.trim().toHttpUrlOrNull()?.takeIf {
  it.isHttps&&it.username.isEmpty()&&it.password.isEmpty()&&it.encodedPath=="/"&&it.query==null&&it.fragment==null
 }?.toString()
 val configured:Boolean get()=nativeKey.matches(Regex("[0-9a-fA-F]{32}"))&&origin(apiOrigin)!=null
 fun permits(url:String)=configured&&origin(url)!=null&&origin(url)==origin(apiOrigin)
 fun requireOrigin(url:String){if(!permits(url))throw AccountInputException("카카오 로그인은 설정된 HTTPS 서버에서만 사용할 수 있습니다")}
}
internal sealed interface KakaoLoginResult {
 class Token(val value:String):KakaoLoginResult { override fun toString()="KakaoToken(<redacted>)" }
 data object Cancelled:KakaoLoginResult
 data object Failed:KakaoLoginResult
 data object Invalid:KakaoLoginResult
}
internal interface KakaoLoginGateway {
 fun talkAvailable():Boolean
 fun loginTalk(callback:(KakaoLoginResult)->Unit)
 fun loginAccount(callback:(KakaoLoginResult)->Unit)
 fun clear()
}
internal class KakaoLoginCancelled:CancellationException("카카오 로그인을 취소했습니다")
internal class KakaoLoginFailure:Exception("카카오 로그인을 완료하지 못했습니다. 다시 시도해 주세요")

/** A serialized gate prevents a close/cancel from launching a later fallback or exchange. */
internal suspend fun awaitKakaoAccessToken(sdk:KakaoLoginGateway):String=suspendCancellableCoroutine { continuation->
 val gate=Any()
 var stage=0 // 1 talk, 2 account, 3 finished/cancelled
 continuation.invokeOnCancellation{synchronized(gate){stage=3;sdk.clear()}}
 fun finish(expected:Int,result:KakaoLoginResult)=synchronized(gate) {
  if(stage!=expected||stage==3||!continuation.isActive)return@synchronized
  stage=3;sdk.clear()
  when(result){
   is KakaoLoginResult.Token->continuation.resume(result.value)
   KakaoLoginResult.Cancelled->continuation.resumeWithException(KakaoLoginCancelled())
   else->continuation.resumeWithException(KakaoLoginFailure())
  }
 }
 fun account()=synchronized(gate){
  if(stage!=2||!continuation.isActive)return@synchronized
  try{sdk.loginAccount{finish(2,it)}}catch(_:Exception){finish(2,KakaoLoginResult.Failed)}
 }
 synchronized(gate){
  sdk.clear()
  if(!continuation.isActive)return@synchronized
  try {
   if(sdk.talkAvailable()) {
    stage=1
    sdk.loginTalk { result->synchronized(gate){
     if(stage!=1||!continuation.isActive)return@synchronized
     if(result==KakaoLoginResult.Failed){stage=2;account()}else finish(1,result)
    }}
   } else {stage=2;account()}
  }catch(_:Exception){if(stage==1&&continuation.isActive){stage=2;account()}else finish(stage,KakaoLoginResult.Failed)}
 }
}
internal suspend fun authenticateWithKakao(config:KakaoLoginConfig,url:String,sdk:KakaoLoginGateway,
 exchange:suspend(String,String)->AccountSession):AccountSession {
 config.requireOrigin(url)
 try{return exchange(url,awaitKakaoAccessToken(sdk))}finally{sdk.clear()}
}
