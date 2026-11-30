package com.upphysical.app.community

import com.upphysical.app.account.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody

class AccountTransportTest {
 private val id="24b85375-71f5-4e5e-a3bc-a124da6345fd"
 @Test fun originMismatchNeverSendsBearer()=runBlocking {
  val calls=AtomicInteger()
  val http=OkHttpClient.Builder().addInterceptor{calls.incrementAndGet();error("must not send")}.build()
  val transport=ApiTransport("https://other.example",http)
  assertFailsWith<IllegalArgumentException>{transport.exchange("GET","v1/community/posts",AccountSession("https://original.example/","private-token",id))}
  assertEquals(0,calls.get())
 }
 @Test fun redirectNeverForwardsCredentialsToAnotherOrigin()=runBlocking {
  val calls=AtomicInteger()
  val http=OkHttpClient.Builder().addInterceptor{chain->calls.incrementAndGet();Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(302).message("Moved").header("Location","https://other.example/private").body("".toResponseBody()).build()}.build()
  val transport=ApiTransport("https://origin.example",http)
  val error=assertFailsWith<ApiHttpException>{transport.exchange("GET","v1/community/posts",AccountSession("https://origin.example/","private-token",id))}
  assertEquals(302,error.status);assertEquals(1,calls.get())
 }
 @Test fun cancellationAndLateCallbackDoNotReturnAuthenticatedContent()=runBlocking {
  val entered=CompletableDeferred<Unit>();val completed=CompletableDeferred<Unit>();val canceled=AtomicInteger()
  val http=OkHttpClient.Builder().eventListener(object:EventListener(){override fun canceled(call:Call){canceled.incrementAndGet()}})
   .addInterceptor{chain->entered.complete(Unit);Thread.sleep(80);completed.complete(Unit);Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("private body".toResponseBody()).build()}.build()
  var delivered=false
  val work=launch {ApiTransport("https://origin.example",http).exchange("GET","v1/community/posts",AccountSession("https://origin.example/","private-token",id));delivered=true}
  entered.await();work.cancelAndJoin();completed.await();delay(30)
  assertFalse(delivered);assertEquals(1,canceled.get())
 }
 @Test fun longUtf8PasswordRejectedBeforeNetworkAndSessionStringRedactsToken()=runBlocking {
  val calls=AtomicInteger();val http=OkHttpClient.Builder().addInterceptor{calls.incrementAndGet();error("must not send")}.build()
  assertFailsWith<AccountInputException>{AccountClient("https://origin.example",http).authenticate("test@example.com","가".repeat(25),true)}
  assertEquals(0,calls.get());assertFalse(AccountSession("https://origin.example/","private-token",id).toString().contains("private-token"))
 }
}
