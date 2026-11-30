package com.upphysical.app.tennis.match

import kotlinx.serialization.Serializable
import java.util.UUID
import kotlin.math.hypot

@Serializable internal enum class MatchMode { SINGLES, DOUBLES }
@Serializable internal enum class EventKind { BALL, BOUNCE, SHOT }
@Serializable internal data class PlayerMark(val positionMs: Long,val playerId: String,val point: ImagePoint)
@Serializable internal data class MatchEvent(val positionMs: Long,val kind: EventKind,val point: ImagePoint)

@Serializable
internal data class MatchReview(
    val schemaVersion: Int=1,
    val captureId: String,
    val sourceSha256: String,
    val durationMs: Long,
    val mode: MatchMode=MatchMode.SINGLES,
    val courtCorners: List<ImagePoint> = emptyList(),
    val players: List<PlayerMark> = emptyList(),
    val events: List<MatchEvent> = emptyList(),
    val clockBasis: String="PLAYER_MEDIA_POSITION_MS",
    val frameExact: Boolean=false,
) {
    val playerIds: List<String> get()=if(mode==MatchMode.SINGLES) listOf("A1","B1") else listOf("A1","A2","B1","B2")

    fun validate() {
        require(schemaVersion==1 && clockBasis=="PLAYER_MEDIA_POSITION_MS" && !frameExact) { "지원하지 않는 경기 기록 형식입니다" }
        require(UUID.fromString(captureId).toString()==captureId && sourceSha256.matches(Regex("[0-9a-f]{64}"))) { "영상 식별 정보가 올바르지 않습니다" }
        require(durationMs in 1..86_400_000L && courtCorners.size in 0..4 && players.size+events.size<=MAX_MARKS) { "경기 기록 한도를 초과했습니다" }
        if(courtCorners.size==4) CourtCalibration(courtCorners)
        require(players.all { it.positionMs in 0 until durationMs && it.playerId in playerIds } &&
            players.distinctBy { it.positionMs to it.playerId }.size==players.size) { "선수·시각·중복 기록을 확인해 주세요" }
        require(events.all { it.positionMs in 0 until durationMs } &&
            events.distinctBy { it.positionMs to it.kind }.size==events.size) { "이벤트 시각이나 중복 기록을 확인해 주세요" }
    }

    fun withPlayer(mark: PlayerMark)=copy(players=(players.filterNot { it.positionMs==mark.positionMs && it.playerId==mark.playerId }+mark)
        .sortedWith(compareBy({it.positionMs},{it.playerId}))).also { it.validate() }
    fun withEvent(event: MatchEvent)=copy(events=(events.filterNot { it.positionMs==event.positionMs && it.kind==event.kind }+event)
        .sortedWith(compareBy({it.positionMs},{it.kind.ordinal}))).also { it.validate() }

    fun projectEvent(event: MatchEvent): CourtPoint? = if(event.kind==EventKind.BOUNCE && courtCorners.size==4)
        CourtCalibration(courtCorners).project(event.point) else null

    fun statistics(): MatchStatistics {
        validate()
        val calibration=if(courtCorners.size==4) CourtCalibration(courtCorners) else null
        val playerStats=playerIds.map { id ->
            val points=players.filter { it.playerId==id }.sortedBy { it.positionMs }
            var distance=0.0; var duration=0L; var connected=0
            points.zipWithNext().forEach { (a,b) ->
                val dt=b.positionMs-a.positionMs
                val p=calibration?.project(a.point); val q=calibration?.project(b.point)
                if(dt in 1..MAX_GAP_MS && p!=null && q!=null) {
                    distance+=hypot(q.x-p.x,q.y-p.y); duration+=dt; connected++
                }
            }
            PlayerStatistics(id,points.size,if(calibration==null) null else distance,duration,connected,(points.size-1-connected).coerceAtLeast(0))
        }
        val partners=if(mode==MatchMode.DOUBLES && calibration!=null) players.groupBy { it.positionMs }.flatMap { (ms,marks) ->
            listOf("A","B").mapNotNull { team ->
                val a=marks.singleOrNull { it.playerId==team+"1" }?.let { calibration.project(it.point) }
                val b=marks.singleOrNull { it.playerId==team+"2" }?.let { calibration.project(it.point) }
                if(a!=null && b!=null) PartnerDistance(ms,team,hypot(b.x-a.x,b.y-a.y)) else null
            }
        }.sortedWith(compareBy({it.positionMs},{it.team})) else emptyList()
        return MatchStatistics(playerStats,partners,events.count { it.kind==EventKind.SHOT },events.count { it.kind==EventKind.BOUNCE })
    }

    companion object { const val MAX_MARKS=5_000; const val MAX_GAP_MS=2_000L }
}

internal data class PlayerStatistics(val playerId: String,val samples: Int,val observedDistanceM: Double?,
    val observedDurationMs: Long,val connectedPairs: Int,val unconnectedPairs: Int)
internal data class PartnerDistance(val positionMs: Long,val team: String,val metres: Double)
internal data class MatchStatistics(val players: List<PlayerStatistics>,val partnerDistances: List<PartnerDistance>,
    val shots: Int,val bounces: Int)
