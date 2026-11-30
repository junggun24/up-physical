package com.upphysical.app.matchplay

import com.upphysical.app.account.AccountSession
import com.upphysical.app.account.ApiTransport
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

internal val playRegions=linkedMapOf("seoul" to "서울","busan" to "부산","daegu" to "대구","incheon" to "인천","gwangju" to "광주","daejeon" to "대전","ulsan" to "울산","sejong" to "세종","gyeonggi" to "경기","gangwon" to "강원","chungbuk" to "충북","chungnam" to "충남","jeonbuk" to "전북","jeonnam" to "전남","gyeongbuk" to "경북","gyeongnam" to "경남","jeju" to "제주")
@Serializable internal data class PlayMember(@SerialName("user_id")val userId:String,@SerialName("display_name")val displayName:String,val state:String)
@Serializable internal data class PlaySet(val a:Int,val b:Int) {
    fun valid()=(a==6&&b in 0..4)||(b==6&&a in 0..4)||(a==7&&b in 5..6)||(b==7&&a in 5..6)
}
@Serializable internal data class PlayResult(val id:String,@SerialName("meeting_id")val meetingId:String,@SerialName("submitted_by")val submittedBy:String,
    @SerialName("team_a")val teamA:List<String>,@SerialName("team_b")val teamB:List<String>,val sets:List<PlaySet>,val status:String,val delta:Int,
    @SerialName("confirmed_by")val confirmedBy:List<String>,@SerialName("created_at")val createdAt:String,@SerialName("policy_version")val policyVersion:Int=1,@SerialName("required_votes")val requiredVotes:Int=teamA.size+teamB.size,@SerialName("approval_count")val approvalCount:Int=confirmedBy.size,@SerialName("on_hold")val onHold:Boolean=false,@SerialName("my_hold_active")val myHoldActive:Boolean=false)
@Serializable internal data class PlayOfficialCorrection(val version:Long,val sets:List<PlaySet>,val delta:Int,val pending:Boolean)
@Serializable internal data class PlayMeeting(val id:String,@SerialName("host_id")val hostId:String,val region:String,val mode:String,val title:String,val court:String,
    @SerialName("starts_at")val startsAt:String,@SerialName("created_at")val createdAt:String,val status:String,val accepted:Int,val capacity:Int,
    @SerialName("own_state")val ownState:String="",val own:Boolean=false,@SerialName("was_participant")val wasParticipant:Boolean=false,
    val members:List<PlayMember> = emptyList(),val result:PlayResult?=null,@SerialName("source_record_id")val sourceRecordId:String="",@SerialName("official_correction")val officialCorrection:PlayOfficialCorrection?=null)
@Serializable internal data class PlayPage(val meetings:List<PlayMeeting>,@SerialName("next_cursor")val nextCursor:String="")
@Serializable internal data class PlayRank(@SerialName("user_id")val userId:String,@SerialName("display_name")val displayName:String,val points:Int,val matches:Int,val rank:Int)
@Serializable private data class MeetingReply(val meeting:PlayMeeting)
@Serializable private data class RankReply(val rankings:List<PlayRank>)
@Serializable private data class NewMeeting(val region:String,val mode:String,val title:String,val court:String,@SerialName("starts_at")val startsAt:String,@SerialName("display_name")val displayName:String)
@Serializable private data class JoinMeeting(@SerialName("display_name")val displayName:String)
@Serializable private data class NewResult(@SerialName("team_a")val teamA:List<String>,@SerialName("team_b")val teamB:List<String>,val sets:List<PlaySet>)

internal fun parsePlaySets(value:String):List<PlaySet> {
    require(value.length in 1..100) { "세트 점수를 확인해 주세요" }
    return value.split(',').map { entry ->
        val match=Regex("([0-7])\\s*:\\s*([0-7])").matchEntire(entry.trim()) ?: error("6:2,4:6처럼 완료 세트를 입력해 주세요")
        PlaySet(match.groupValues[1].toInt(),match.groupValues[2].toInt()).also { require(it.valid()) { "완료된 6게임 세트 또는 7:5·7:6만 지원합니다" } }
    }.also { require(it.size in 1..5) { "1~5세트를 입력해 주세요" } }
}
private fun playUuid(value:String) { require(value.length==36 && runCatching { UUID.fromString(value).toString()==value && value!="00000000-0000-0000-0000-000000000000" }.getOrDefault(false)) }
private fun playFilter(region:String,mode:String) { require(region in playRegions && mode in listOf("singles","doubles")) }
private fun validateMeeting(m:PlayMeeting) {
    playUuid(m.id);playUuid(m.hostId);playFilter(m.region,m.mode);OffsetDateTime.parse(m.startsAt);OffsetDateTime.parse(m.createdAt)
    val capacity=if(m.mode=="singles")2 else 4
    require(m.capacity==capacity && m.accepted in 0..capacity && m.title.length in 1..320 && m.court.length in 1..400 && m.status in listOf("open","closed","cancelled"))
    require(m.ownState in listOf("","pending","accepted","rejected","left") && m.members.size<=100 && m.members.distinctBy { it.userId }.size==m.members.size)
    m.members.forEach { playUuid(it.userId);require(it.displayName.length in 1..256 && it.state in listOf("pending","accepted","rejected","left")) }
    m.result?.let { r ->
        playUuid(r.id);playUuid(r.submittedBy);require(r.meetingId==m.id && r.status in listOf("pending","confirmed","rejected"));OffsetDateTime.parse(r.createdAt)
        com.upphysical.app.matchrecords.RecordApprovalRule(r.policyVersion,capacity,r.requiredVotes);require(r.approvalCount in 0..capacity)
        val all=r.teamA+r.teamB;require(r.teamA.size==capacity/2 && r.teamB.size==capacity/2 && all.distinct().size==capacity);all.forEach(::playUuid)
        require(r.sets.size in 1..5 && r.sets.all { it.valid() } && r.delta==r.sets.sumOf { it.a-it.b })
        require(r.confirmedBy.distinct().size==r.confirmedBy.size && r.confirmedBy.all { it in all })
    }
    if(m.sourceRecordId.isNotEmpty()){playUuid(m.sourceRecordId);require(m.result?.status=="confirmed")}
    m.officialCorrection?.let{c->require(m.sourceRecordId.isNotEmpty()&&c.version>0&&c.sets.size in 1..5&&c.sets.all{it.valid()}&&c.delta==c.sets.sumOf{it.a-it.b})}
}

/** Real authenticated JSON requests only; media files never enter this transport. */
internal class PlayClient(url:String,http:OkHttpClient=OkHttpClient()) {
    private val transport=ApiTransport(url,http)
    private val json=Json { ignoreUnknownKeys=true;encodeDefaults=true }
    suspend fun meetings(session:AccountSession,region:String,mode:String,mine:Boolean,cursor:String=""):PlayPage {
        playFilter(region,mode);require(cursor.length<=200)
        val q=buildMap { put("region",region);put("mode",mode);if(mine)put("mine","true");if(cursor.isNotEmpty())put("cursor",cursor) }
        return json.decodeFromString<PlayPage>(transport.exchange("GET","v1/play/meetings",session,query=q)).also { p ->
            require(p.meetings.size<=50 && p.nextCursor.length<=200);p.meetings.forEach(::validateMeeting)
        }
    }
    suspend fun meeting(session:AccountSession,id:String)=decodeMeeting(transport.exchange("GET",path(id),session),id)
    suspend fun create(session:AccountSession,id:String,region:String,mode:String,title:String,court:String,startsAt:String,name:String):PlayMeeting {
        playFilter(region,mode);require(title.isNotBlank() && title.codePointCount(0,title.length)<=80 && court.isNotBlank() && court.codePointCount(0,court.length)<=100 && name.codePointCount(0,name.length)<=40);OffsetDateTime.parse(startsAt)
        return decodeMeeting(transport.exchange("PUT",path(id),session,json.encodeToString(NewMeeting(region,mode,title,court,startsAt,name))),id)
    }
    suspend fun apply(session:AccountSession,id:String,name:String):PlayMeeting {
        require(name.codePointCount(0,name.length)<=40)
        return decodeMeeting(transport.exchange("PUT",path(id)+"/applications",session,json.encodeToString(JoinMeeting(name))),id)
    }
    suspend fun leave(session:AccountSession,id:String)=mutate(session,id,"/applications","DELETE")
    suspend fun decideMember(session:AccountSession,id:String,user:String,accept:Boolean):PlayMeeting {
        playUuid(user);return mutate(session,id,"/members/$user"+if(accept)"/accept" else "",if(accept)"PUT" else "DELETE")
    }
    suspend fun close(session:AccountSession,id:String,cancel:Boolean)=mutate(session,id,if(cancel)"" else "/close",if(cancel)"DELETE" else "PUT")
    suspend fun propose(session:AccountSession,id:String,resultId:String,teamA:List<String>,teamB:List<String>,sets:List<PlaySet>):PlayMeeting {
        playUuid(resultId);require(teamA.size in 1..2 && teamA.size==teamB.size && (teamA+teamB).distinct().size==teamA.size*2);(teamA+teamB).forEach(::playUuid)
        require(sets.size in 1..5 && sets.all { it.valid() })
        return decodeMeeting(transport.exchange("PUT",path(id)+"/results/$resultId",session,json.encodeToString(NewResult(teamA,teamB,sets))),id)
    }
    suspend fun confirm(session:AccountSession,id:String,resultId:String,approve:Boolean):PlayMeeting {
        playUuid(resultId);return mutate(session,id,"/results/$resultId/"+if(approve)"confirm" else "reject","PUT")
    }
    suspend fun withdrawHold(session:AccountSession,id:String)=mutate(session,id,"/review-hold","DELETE")
    suspend fun rankings(session:AccountSession,region:String,mode:String):List<PlayRank> {
        playFilter(region,mode)
        return json.decodeFromString<RankReply>(transport.exchange("GET","v1/play/rankings",session,query=mapOf("region" to region,"mode" to mode))).rankings.also { rows ->
            require(rows.size<=100 && rows.distinctBy { it.userId }.size==rows.size)
            rows.forEach { playUuid(it.userId);require(it.displayName.length in 1..256 && it.matches>0 && it.rank>0) }
        }
    }
    private fun path(id:String):String { playUuid(id);return "v1/play/meetings/$id" }
    private fun decodeMeeting(raw:String,id:String)=json.decodeFromString<MeetingReply>(raw).meeting.also { validateMeeting(it);require(it.id==id) }
    private suspend fun mutate(session:AccountSession,id:String,suffix:String,method:String)=decodeMeeting(transport.exchange(method,path(id)+suffix,session,if(method=="PUT")"" else null),id)
}
