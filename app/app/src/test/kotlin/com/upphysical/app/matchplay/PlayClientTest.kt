package com.upphysical.app.matchplay

import com.upphysical.app.account.AccountSession
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlin.test.*

class PlayClientTest {
    private val id="00000000-0000-0000-0000-000000000001"
    private val other="00000000-0000-0000-0000-000000000002"
    @Test fun setParserUsesCompletedGameScoresAndAllSetsIncludingSplitResult() {
        assertEquals(2,parsePlaySets("6:2, 4:6").sumOf { it.a-it.b })
        for(value in listOf("10:8","6:5","7:4","8:6","0:0","-1:6","6:2,")) assertFails { parsePlaySets(value) }
        assertEquals(2,parsePlaySets("7:5").single().a-parsePlaySets("7:5").single().b)
    }
    @Test fun clientUsesSharedOriginBoundBearerAndNoMediaBody():Unit=runBlocking {
        var seen:Request?=null
        val body="""{"meetings":[{"id":"$id","host_id":"$id","region":"seoul","mode":"singles","title":"테니스","court":"공개코트","starts_at":"2026-11-18T12:00:00+09:00","created_at":"2026-11-18T02:00:00Z","status":"open","accepted":1,"capacity":2,"own_state":"accepted","own":true,"was_participant":true}]}"""
        val http=OkHttpClient.Builder().addInterceptor { chain -> seen=chain.request();Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody("application/json".toMediaType())).build() }.build()
        val api=PlayClient("https://example.invalid/",http)
        val session=AccountSession("https://example.invalid/","not-a-real-token",id)
        val result=api.meetings(session,"seoul","singles",false)
        assertEquals(1,result.meetings.size);assertTrue(result.meetings.single().members.isEmpty());assertNull(result.meetings.single().result)
        assertEquals("Bearer not-a-real-token",seen?.header("Authorization"));assertEquals("seoul",seen?.url?.queryParameter("region"))
        assertFails { api.meetings(session.copy(origin="https://other.invalid/"),"seoul","singles",false) }
    }
    @Test fun confirmUsesEmptyJSONBodyAndPreservesExactRequestResource():Unit=runBlocking {
        var seen:Request?=null
        val json="""{"meeting":{"id":"$id","host_id":"$id","region":"seoul","mode":"singles","title":"테니스","court":"코트","starts_at":"2026-11-18T12:00:00Z","created_at":"2026-11-18T12:00:00Z","status":"open","accepted":2,"capacity":2,"own_state":"accepted","own":true,"members":[{"user_id":"$id","display_name":"A","state":"accepted"},{"user_id":"$other","display_name":"B","state":"accepted"}]}}"""
        val http=OkHttpClient.Builder().addInterceptor { c -> seen=c.request();Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(json.toResponseBody("application/json".toMediaType())).build() }.build()
        PlayClient("https://example.invalid/",http).confirm(AccountSession("https://example.invalid/","token",id),id,other,true)
        assertEquals("PUT",seen?.method);assertNotNull(seen?.body);assertTrue(seen?.url?.encodedPath?.endsWith("/$other/confirm")==true)
    }
    @Test fun invalidServerRosterAndRankingsAreNotAcceptedAsSuccess():Unit=runBlocking {
        val http=OkHttpClient.Builder().addInterceptor { c -> Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("""{"rankings":[{"user_id":"bad","display_name":"x","points":1,"matches":1,"rank":1}]}""".toResponseBody("application/json".toMediaType())).build() }.build()
        assertFails { PlayClient("https://example.invalid/",http).rankings(AccountSession("https://example.invalid/","token",id),"seoul","singles") }
    }
}
