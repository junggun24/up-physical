package com.upphysical.app.matchrecords

import com.upphysical.app.account.AccountSession
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody

class RecordMemberClientTest {
 private val user="24b85375-71f5-4e5e-a3bc-a124da6345fd"
 private val target="38fe52cd-3fdb-4745-9799-eeb3778a391d"
 private val guest="d6c399ac-97db-458b-8775-1b9aac84c68c"
 private val link="79e82824-dd41-4591-8bee-15067bb40337"
 private val session=AccountSession("https://records.example/","synthetic-token",user)
 private fun linkResponse(status:String,recipient:Boolean=false)="""{"request":{"id":"$link","guest_id":"${if(recipient)""else guest}","target_user_id":"$target","author_nickname":"작성자","target_nickname":"대상회원","status":"$status","record_count":2,"scope_digest":"${"a".repeat(64)}","expires_at":"2026-11-25T00:00:00Z","stale":false,"changes_requested":false}}"""
 private fun http(block:(Request)->String)=OkHttpClient.Builder().addInterceptor{chain->Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(block(chain.request()).toResponseBody()).build()}.build()
 @Test fun nicknameIsExplicitPublicOptInWithoutPrivateAliasOrEmail()=runBlocking {
  val client=RecordMemberClient(session.origin,http{request->
   assertEquals("/v1/profile/nickname",request.url.encodedPath)
   val body=okio.Buffer();request.body!!.writeTo(body)
   assertEquals("{\"nickname\":\"테니스친구\",\"searchable\":true}",body.readUtf8())
   """{"profile":{"nickname":"테니스친구","searchable":true}}"""
  })
  assertEquals("테니스친구",client.saveProfile(session,"테니스친구",true).nickname)
 }
 @Test fun shortSearchAndWrongOriginNeverSendRequest()=runBlocking {
  var calls=0;val h=http{calls++;error("must not send")}
  assertFailsWith<IllegalArgumentException>{RecordMemberClient(session.origin,h).search(session,"한")}
  assertFailsWith<IllegalArgumentException>{RecordMemberClient("https://other.example/",h).profile(session)}
  assertEquals(0,calls)
 }
 @Test fun writerSendsSelectedStableUserIdRatherThanNicknameMatching()=runBlocking {
  val client=RecordMemberClient(session.origin,http{request->
   assertEquals("/v1/record-links",request.url.encodedPath)
   val buffer=okio.Buffer();request.body!!.writeTo(buffer);val body=buffer.readUtf8()
   assertTrue(body.contains("\"target_user_id\":\"$target\""));assertFalse(body.contains("새닉네임"));assertFalse(body.contains("PRIVATE_ALIAS"))
   linkResponse("pending")
  })
  val g=ServerRecordGuest(guest,"PRIVATE_ALIAS","",2,"a".repeat(64))
  assertEquals(target,client.send(session,g,NicknameMember(target,"새닉네임")).targetUserId)
 }
 @Test fun identityAcceptHasExactlyOneRequestAndNeverCreatesScoreApproval()=runBlocking {
  var calls=0
  val client=RecordMemberClient(session.origin,http{request->calls++;assertEquals("/v1/record-links/$link/accept",request.url.encodedPath);linkResponse("accepted",true)})
  val request=Json{ignoreUnknownKeys=true}.decodeFromString<RecordLinkReply>(linkResponse("pending",true)).request
  assertEquals("accepted",client.accept(session.copy(userId=target),request).status);assertEquals(1,calls)
 }
 @Test fun previewOnlyCarriesRecipientSafeDatedScoreAndTeam()=runBlocking {
  val client=RecordMemberClient(session.origin,http{
   """{"records":[{"id":"$guest","revision":3,"mode":"singles","played_at":"2026-11-17T15:00:00Z","region":"seoul","court":"코트","sets":[{"a":6,"b":2}],"target_team":"b","base_proposal_version":0,"private_alias":"PRIVATE_ALIAS","note":"PRIVATE_NOTE"}],"next_cursor":"older"}"""
  })
  val page=client.preview(session,link)
  assertEquals("2026-11-18",recordDateFromInstant(page.records.single().playedAt));assertEquals("b",page.records.single().targetTeam)
  assertFalse(Json.encodeToString(page).contains("PRIVATE"));assertEquals("older",page.nextCursor)
 }
 @Test fun inboxPreservesOpaquePagingCursor()=runBlocking {
  val client=RecordMemberClient(session.origin,http{request->assertEquals("incoming",request.url.queryParameter("box"));assertEquals("opaque+/=",request.url.queryParameter("cursor"));"""{"requests":[],"next_cursor":"older"}"""})
  assertEquals("older",client.requests(session,"incoming","opaque+/=").nextCursor)
 }
}
