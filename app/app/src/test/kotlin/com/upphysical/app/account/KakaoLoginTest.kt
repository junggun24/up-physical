package com.upphysical.app.account

import kotlin.test.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.atomic.AtomicInteger
import java.util.Date
import com.kakao.sdk.auth.model.OAuthToken

class KakaoLoginTest {
 private val key="a".repeat(32)
 private val config=KakaoLoginConfig(key,"https://api.example/")
 private class Gateway(var available:Boolean=true):KakaoLoginGateway {
  var talks=0;var accounts=0;var clears=0
  var talk:((KakaoLoginResult)->Unit)?=null;var account:((KakaoLoginResult)->Unit)?=null
  override fun talkAvailable()=available
  override fun loginTalk(callback:(KakaoLoginResult)->Unit){talks++;talk=callback}
  override fun loginAccount(callback:(KakaoLoginResult)->Unit){accounts++;account=callback}
  override fun clear(){clears++}
 }
 @Test fun missingConfigAndUntrustedOriginsFailClosed() {
  for(c in listOf(KakaoLoginConfig("","https://api.example/"),KakaoLoginConfig(key,""),KakaoLoginConfig(key,"http://api.example/")))assertFalse(c.permits("https://api.example/"))
  for(url in listOf("http://api.example/","https://other.example/","https://api.example:8443/","https://api.example/path","https://api.example/?q=x","https://user@api.example/"))assertFalse(config.permits(url))
  assertTrue(config.permits("https://API.EXAMPLE:443"))
 }
 @Test fun mismatchStartsNeitherSdkNorNetwork()=runBlocking {
  val sdk=Gateway();val calls=AtomicInteger()
  val http=OkHttpClient.Builder().addInterceptor{calls.incrementAndGet();error("must not send")}.build()
  assertFailsWith<AccountInputException>{authenticateWithKakao(config,"https://other.example/",sdk){url,token->AccountClient(url,http).authenticateKakao(token,config)}}
  assertEquals(0,sdk.talks+sdk.accounts);assertEquals(0,calls.get())
 }
 @Test fun talkCancelNeverFallsBack()=runBlocking {
  val sdk=Gateway();val pending=async(start=CoroutineStart.UNDISPATCHED){awaitKakaoAccessToken(sdk)}
  sdk.talk!!(KakaoLoginResult.Cancelled)
  assertFailsWith<KakaoLoginCancelled>{pending.await()};assertEquals(0,sdk.accounts);assertTrue(sdk.clears>0)
 }
 @Test fun talkFailureFallsBackOnceAndIgnoresDuplicateCallbacks()=runBlocking {
  val sdk=Gateway();val pending=async(start=CoroutineStart.UNDISPATCHED){awaitKakaoAccessToken(sdk)}
  sdk.talk!!(KakaoLoginResult.Failed);sdk.talk!!(KakaoLoginResult.Failed)
  assertEquals(1,sdk.accounts)
  sdk.account!!(KakaoLoginResult.Token("synthetic-access"));sdk.account!!(KakaoLoginResult.Token("late-token"))
  assertEquals("synthetic-access",pending.await())
 }
 @Test fun noTalkUsesAccountAndNullReplyDoesNotFallback()=runBlocking { supervisorScope {
  val sdk=Gateway(false);val p=async(start=CoroutineStart.UNDISPATCHED){awaitKakaoAccessToken(sdk)}
  assertEquals(0,sdk.talks);assertEquals(1,sdk.accounts)
  sdk.account!!(KakaoLoginResult.Invalid)
  assertFailsWith<KakaoLoginFailure>{p.await()};assertEquals(1,sdk.accounts)
 }}
 @Test fun cancellationIgnoresLateTokenAndNeverExchanges()=runBlocking {
  val sdk=Gateway();var exchanges=0
  val p=launch(start=CoroutineStart.UNDISPATCHED){authenticateWithKakao(config,"https://api.example/",sdk){_,_->exchanges++;error("must not exchange")}}
  p.cancelAndJoin();sdk.talk!!(KakaoLoginResult.Failed);sdk.talk!!(KakaoLoginResult.Token("late-token"))
  assertEquals(0,sdk.accounts);assertEquals(0,exchanges);assertTrue(sdk.clears>0)
 }
 @Test fun cancellationAfterTokenResumeBeforeDispatchNeverExchanges()=runBlocking {
  val sdk=Gateway();var exchanges=0
  val pending=launch(start=CoroutineStart.UNDISPATCHED){authenticateWithKakao(config,"https://api.example/",sdk){_,_->exchanges++;error("must not exchange")}}
  sdk.talk!!(KakaoLoginResult.Token("synthetic-access"));pending.cancelAndJoin()
  assertEquals(0,exchanges)
 }
 @Test fun validReplyReturnsExistingOriginBoundSession()=runBlocking {
  val id="24b85375-71f5-4e5e-a3bc-a124da6345fd"
  val http=OkHttpClient.Builder().addInterceptor{chain->Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("{\"token\":\"synthetic-jwt\",\"user_id\":\"$id\"}".toResponseBody()).build()}.build()
  val session=AccountClient("https://api.example/",http).authenticateKakao("synthetic-access",config)
  assertEquals("https://api.example/",session.origin);assertEquals(id,session.userId);assertEquals("synthetic-jwt",session.token)
 }
 @Test fun transportUsesStrictContractAndNoRedirect()=runBlocking {
  var calls=0
  val http=OkHttpClient.Builder().addInterceptor{chain->calls++;assertEquals("https://api.example/v1/auth/kakao",chain.request().url.toString());assertEquals("POST",chain.request().method)
   val body=okio.Buffer();chain.request().body!!.writeTo(body);assertEquals("{\"access_token\":\"synthetic-access\"}",body.readUtf8())
   Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(302).message("Moved").header("Location","https://other.example/").body("".toResponseBody()).build()
  }.build()
  val e=assertFailsWith<ApiHttpException>{AccountClient("https://api.example/",http).authenticateKakao("synthetic-access",config)}
  assertEquals(302,e.status);assertEquals(1,calls)
 }
 @Test fun invalidTokensNeverReachNetwork()=runBlocking {
  var calls=0;val http=OkHttpClient.Builder().addInterceptor{calls++;error("must not send")}.build()
  for(token in listOf("","x y","x\r\ny","a".repeat(4097)))assertFailsWith<AccountInputException>{AccountClient("https://api.example/",http).authenticateKakao(token,config)}
  assertEquals(0,calls)
 }
 @Test fun sdkAdapterClearsStoredAccessAndRefreshBeforeStaleReplyAndNewAttempt()=runBlocking {
  val memory=MemoryKakaoTokenManager()
  val sdk=Gateway();val old=launch(start=CoroutineStart.UNDISPATCHED){awaitKakaoAccessToken(sdk)}
  val stale=sdk.talk!!;old.cancelAndJoin()
  val fresh=async(start=CoroutineStart.UNDISPATCHED){awaitKakaoAccessToken(sdk)}
  val token=OAuthToken("synthetic-old-access",Date(5000),"synthetic-refresh",Date(9000))
  memory.setToken(token);assertNotNull(memory.getToken())
  kakaoSdkCallback(memory,stale)(token,null)
  assertNull(memory.getToken());assertFalse(fresh.isCompleted);assertEquals(0,sdk.accounts)
  val newToken=token.copy(accessToken="synthetic-new-access")
  memory.setToken(newToken);kakaoSdkCallback(memory,sdk.talk!!)(newToken,null)
  assertNull(memory.getToken());assertEquals("synthetic-new-access",fresh.await())
 }
}
