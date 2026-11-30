package com.upphysical.app.community

import kotlin.test.*
import com.upphysical.app.account.AccountClient
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody

class CommunityClientTest {
 @Test fun requiresHttpsOriginWithoutCredentialsOrQuery() {
  for (url in listOf("http://example.com", "https://name:password@example.com", "https://example.com/path", "https://example.com/?token=x", "https://example.com/#x")) {
   assertFailsWith<IllegalArgumentException> { CommunityClient(url) }
  }
  CommunityClient("https://example.com")
 }
 @Test fun authenticatesWithoutLeakingEmailOrPasswordToPostBody() = runBlocking {
  val requests=mutableListOf<Request>()
  val http=OkHttpClient.Builder().addInterceptor { chain ->
   val request=chain.request();requests+=request
   val text=if (request.url.encodedPath.endsWith("login")) """{"token":"secret-token","user_id":"24b85375-71f5-4e5e-a3bc-a124da6345fd"}""" else """{"posts":[],"next_cursor":""}"""
   Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(text.toResponseBody()).build()
  }.build()
  val client=CommunityClient("https://example.com",http)
  val session=AccountClient("https://example.com",http).authenticate("test@example.com","password",false)
  assertEquals(emptyList(),client.posts(session).posts)
  assertNull(requests[0].header("Authorization"));assertEquals("Bearer secret-token",requests[1].header("Authorization"))
  assertEquals("/v1/community/posts",requests[1].url.encodedPath)
 }
}
