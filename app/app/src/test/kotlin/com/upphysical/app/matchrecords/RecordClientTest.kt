package com.upphysical.app.matchrecords

import com.upphysical.app.account.AccountSession
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody

class RecordClientTest {
 private val user="24b85375-71f5-4e5e-a3bc-a124da6345fd"
 private val guest="38fe52cd-3fdb-4745-9799-eeb3778a391d"
 private val id="d6c399ac-97db-458b-8775-1b9aac84c68c"
 private val session=AccountSession("https://records.example/","synthetic-jwt",user)
 private val local=LocalMatchRecord(id,RecordOwner(session.origin,user),1,"2026-11-18","singles",listOf(RecordSeat("a"),RecordSeat("b",guest)),listOf(RecordSet(3,2)),memo="PRIVATE_NOTE_NEVER_WIRE")
 private fun response(own:Boolean=true,note:String="")="""{"record":{"id":"$id","owner_id":"${if(own)user else ""}","revision":1,"mode":"singles","played_at":"2026-11-17T15:00:00Z","region":"","court":"","note":"$note","participants":[{"team":"a","user_id":"$user","guest_id":"","alias":""},{"team":"b","user_id":"","guest_id":"${if(own)guest else ""}","alias":""}],"sets":[{"a":3,"b":2}],"own":$own,"hidden":false,"confirmed_version":0,"proposal":null,"confirmed":null,"personal_overlay":null}}"""
 @Test fun uploadOmitsPrivateMemoAndUsesOwnerOnlyFromBoundSession()=runBlocking {
  val http=OkHttpClient.Builder().addInterceptor{chain->
   val b=okio.Buffer();chain.request().body!!.writeTo(b);val body=b.readUtf8()
   assertFalse(body.contains("PRIVATE_NOTE"));assertTrue(body.contains("\"note\":\"\""));assertTrue(body.contains("\"base_revision\":0"));assertTrue(body.contains(guest));assertEquals("https://records.example/v1/records/$id",chain.request().url.toString())
   assertTrue(body.contains("2026-11-17T15:00:00Z"))
   Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(response().toResponseBody()).build()
  }.build()
  assertEquals(1,RecordClient(session.origin,http).save(session,local).revision)
 }
 @Test fun anotherAccountOrOriginNeverSendsPersonalRecord()=runBlocking {
  val calls=AtomicInteger();val http=OkHttpClient.Builder().addInterceptor{calls.incrementAndGet();error("must not send")}.build()
  assertFailsWith<IllegalArgumentException>{RecordClient("https://other.example/",http).save(session,local)}
  assertFailsWith<IllegalArgumentException>{RecordClient(session.origin,http).save(session.copy(userId=guest),local)}
  assertEquals(0,calls.get())
 }
 @Test fun invalidInviteNeverReachesNetwork()=runBlocking {
  var calls=0;val http=OkHttpClient.Builder().addInterceptor{calls++;error("must not send")}.build()
  for(code in listOf("","x y","A".repeat(44)))assertFailsWith<IllegalArgumentException>{RecordClient(session.origin,http).claim(session,code,"")}
  assertEquals(0,calls)
 }
 @Test fun privatePeerNoteInParticipantResponseIsRejected()=runBlocking {
  val http=OkHttpClient.Builder().addInterceptor{chain->Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(response(false,"NOT_FOR_PARTICIPANT").toResponseBody()).build()}.build()
  assertFailsWith<IllegalArgumentException>{RecordClient(session.origin,http).record(session,id)};Unit
 }
 @Test fun revokedClaimAfterInviteRotationDoesNotBreakGuestList()=runBlocking {
  val body="""{"guests":[{"id":"$guest","alias":"게스트","linked_user_id":"","record_count":2,"scope_digest":"${"a".repeat(64)}","claims":[{"id":"$id","claimant_user_id":"$user","status":"revoked","record_count":2,"claimant_display_name":"신청자","claimant_kakao_eligible":false}]}]}"""
  val http=OkHttpClient.Builder().addInterceptor{chain->Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()}.build()
  assertEquals("revoked",RecordClient(session.origin,http).guests(session).single().claims.single().status)
 }
 @Test fun oldParticipationPagesSendOpaqueCursorAndKeepNextCursor()=runBlocking {
  val cursor="opaque+/=next"
  val http=OkHttpClient.Builder().addInterceptor{chain->
   assertEquals("30",chain.request().url.queryParameter("limit"));assertEquals(cursor,chain.request().url.queryParameter("cursor"))
   Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("{\"records\":[],\"next_cursor\":\"older-page\"}".toResponseBody()).build()
  }.build()
  val page=RecordClient(session.origin,http).records(session,cursor)
  assertTrue(page.records.isEmpty());assertEquals("older-page",page.nextCursor)
 }
}
