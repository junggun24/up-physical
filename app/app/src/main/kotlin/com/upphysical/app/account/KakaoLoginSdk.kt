package com.upphysical.app.account

import android.content.Context
import com.kakao.sdk.auth.TokenManageable
import com.kakao.sdk.auth.TokenManagerProvider
import com.kakao.sdk.auth.model.OAuthToken
import com.kakao.sdk.common.KakaoSdk
import com.kakao.sdk.common.model.ClientError
import com.kakao.sdk.common.model.ClientErrorCause
import com.kakao.sdk.user.UserApiClient
import com.upphysical.app.BuildConfig

/** Never serializes OAuth access/refresh/ID tokens or delegates to SharedPreferences. */
internal class MemoryKakaoTokenManager:TokenManageable {
 private var token:OAuthToken?=null
 @Synchronized override fun getToken()=token
 @Synchronized override fun setToken(token:OAuthToken){this.token=token}
 @Synchronized override fun clear(){token=null}
}
/** Also used for cancelled/stale SDK replies: clear before any caller can reject the result. */
internal fun kakaoSdkCallback(memory:MemoryKakaoTokenManager,block:(KakaoLoginResult)->Unit):(OAuthToken?,Throwable?)->Unit={token,error->
 memory.clear()
 block(when{
  error is ClientError&&error.reason==ClientErrorCause.Cancelled->KakaoLoginResult.Cancelled
  error!=null->KakaoLoginResult.Failed
  token!=null->KakaoLoginResult.Token(token.accessToken)
  else->KakaoLoginResult.Invalid
 })
}
internal object KakaoLoginSdk {
 val config=KakaoLoginConfig(BuildConfig.KAKAO_NATIVE_APP_KEY,BuildConfig.KAKAO_API_ORIGIN)
 private val memory=MemoryKakaoTokenManager()
 var ready=false;private set
 /** Called once on the main thread in Application.onCreate, before any Activity/auth call. */
 fun initialize(context:Context) {
  if(ready||!config.configured)return
  KakaoSdk.init(context,config.nativeKey,loggingEnabled=false)
  // SDK 2.26.0's provider constructs/reads its default prefs manager once. No auth has
  // started yet. Clear legacy contents before replacing the provider's shared reference.
  val provider=TokenManagerProvider.instance
  provider.manager.clear()
  provider.manager=memory
  ready=true
 }
 fun clear(){memory.clear()}
 fun gateway(context:Context):KakaoLoginGateway {
  check(ready)
  return object:KakaoLoginGateway {
   override fun talkAvailable()=UserApiClient.instance.isKakaoTalkLoginAvailable(context)
   override fun loginTalk(callback:(KakaoLoginResult)->Unit){UserApiClient.instance.loginWithKakaoTalk(context,callback=kakaoSdkCallback(memory,callback))}
   override fun loginAccount(callback:(KakaoLoginResult)->Unit){UserApiClient.instance.loginWithKakaoAccount(context,callback=kakaoSdkCallback(memory,callback))}
   override fun clear(){memory.clear()}
  }
 }
}
