package com.upphysical.app.matchrecords

import com.upphysical.app.account.AccountSession
import com.upphysical.app.account.ApiHttpException
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody

class RecordDetailStateTest {
 private val user="24b85375-71f5-4e5e-a3bc-a124da6345fd"
 private val first="38fe52cd-3fdb-4745-9799-eeb3778a391d"
 private val second="d6c399ac-97db-458b-8775-1b9aac84c68c"
 private val s=AccountSession("https://records.example/","synthetic-token",user)
 private fun record(id:String,archived:Boolean=false)="""{"id":"$id","owner_id":"","revision":2,"mode":"singles","played_at":"2026-11-17T15:00:00Z","region":"seoul","court":"","note":"","participants":[{"team":"a","user_id":"","guest_id":"","alias":""},{"team":"b","user_id":"$user","guest_id":"","alias":""}],"sets":[{"a":6,"b":3}],"own":false,"hidden":false,"confirmed_version":0,"archived":$archived}"""
 private fun http(reply:(Request)->Pair<Int,String>)=OkHttpClient.Builder().addInterceptor{chain->val r=reply(chain.request());Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(r.first).message("response").body(r.second.toResponseBody()).build()}.build()
 @Test fun openingNewlyAcceptedDetailReplacesPreviouslyEmptyListWithBothPastRecords()=runBlocking {
  var accepted=false;var listReads=0
  val c=RecordClient(s.origin,http{request->assertEquals("GET",request.method);200 to when(request.url.encodedPath){
   "/v1/records"->{listReads++;if(!accepted)"""{"records":[],"next_cursor":""}"""else """{"records":[${record(first)},${record(second)}],"next_cursor":"older"}"""}
   "/v1/records/$first"->{assertTrue(accepted);"""{"record":${record(first)}}"""}
   "/v1/records/$first/history"->"""{"proposals":[]}"""
   "/v1/records/$first/score-requests"->"""{"score_requests":[]}"""
   else->error("unexpected request")
  }})
  assertTrue(c.records(s).records.isEmpty());accepted=true
  val state=c.detailState(s,first)
  assertEquals(first,state.record.id);assertEquals(listOf(first,second),state.page.records.map{it.id});assertEquals("older",state.page.nextCursor);assertEquals(2,listReads)
 }
 @Test fun archivedDetailStillRefreshesListWithoutReadingFutureHistory()=runBlocking {
  val c=RecordClient(s.origin,http{request->assertFalse(request.url.encodedPath.endsWith("/history"));200 to when(request.url.encodedPath){
   "/v1/records/$first"->"""{"record":${record(first,true)}}"""
   "/v1/records/$first/score-requests"->"""{"score_requests":[]}"""
   "/v1/records"->"""{"records":[${record(first,true)}],"next_cursor":""}"""
   else->error("unexpected request")
  }})
  val state=c.detailState(s,first);assertTrue(state.record.archived);assertTrue(state.history.isEmpty());assertEquals(first,state.page.records.single().id)
 }
 @Test fun failedRefreshNeverPretendsOldEmptyListIsCurrentReceivedState()=runBlocking {
  val c=RecordClient(s.origin,http{request->when(request.url.encodedPath){
   "/v1/records/$first"->200 to """{"record":${record(first)}}"""
   "/v1/records/$first/history"->200 to """{"proposals":[]}"""
   "/v1/records/$first/score-requests"->200 to """{"score_requests":[]}"""
   "/v1/records"->503 to "{}"
   else->error("unexpected request")
  }})
  assertFailsWith<ApiHttpException>{c.detailState(s,first)};Unit
 }
}
