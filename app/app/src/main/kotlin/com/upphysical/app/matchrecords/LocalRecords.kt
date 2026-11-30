package com.upphysical.app.matchrecords

import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun recordUuid(value:String){require(runCatching{UUID.fromString(value).toString()==value&&value!="00000000-0000-0000-0000-000000000000"}.getOrDefault(false)){"기록 식별자를 확인해 주세요"}}
internal fun recordDateToInstant(day:String)=LocalDate.parse(day).atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant().toString()
internal fun recordDateFromInstant(value:String)=OffsetDateTime.parse(value).atZoneSameInstant(ZoneId.of("Asia/Seoul")).toLocalDate().toString()
@Serializable internal data class RecordOwner(val origin:String="",val userId:String="") {
 val anonymous get()=origin.isEmpty()&&userId.isEmpty()
 fun validate(){
  if(anonymous)return
  recordUuid(userId)
  val url=origin.toHttpUrlOrNull()
  require(url!=null&&url.isHttps&&url.username.isEmpty()&&url.password.isEmpty()&&url.encodedPath=="/"&&url.query==null&&url.fragment==null&&url.toString()==origin){"계정 서버를 확인해 주세요"}
 }
}
@Serializable internal data class RecordSet(val a:Int=0,val b:Int=0) {
 fun validate(){require(a in 0..99&&b in 0..99){"게임 점수는 0~99로 입력해 주세요"}}
 fun complete()=(a==6&&b in 0..4)||(b==6&&a in 0..4)||(a==7&&b in 5..6)||(b==7&&a in 5..6)
}
/** Empty guestId means this record's owner, resolved only by an explicit account upload. */
@Serializable internal data class RecordSeat(val team:String,val guestId:String="")
@Serializable internal data class LocalRecordGuest(val id:String,val owner:RecordOwner,val alias:String)
@Serializable internal data class LocalMatchRecord(
 val id:String,val owner:RecordOwner,val revision:Long,val playedOn:String,val mode:String,
 val participants:List<RecordSeat>,val sets:List<RecordSet> = listOf(RecordSet()),
 val region:String="",val court:String="",val memo:String="",val serverRevision:Long=0,val dirty:Boolean=true,
) {
 fun validate(){
  recordUuid(id);owner.validate();require(revision>=0&&serverRevision>=0)
  require(LocalDate.parse(playedOn).toString()==playedOn)
  val capacity=when(mode){"singles"->2;"doubles"->4;else->error("단식 또는 복식을 선택해 주세요")}
  require(participants.size==capacity&&participants.count{it.team=="a"}==capacity/2&&participants.count{it.team=="b"}==capacity/2)
  require(participants.count{it.guestId.isEmpty()}==1&&participants.map{it.guestId}.distinct().size==capacity){"나와 서로 다른 동반자를 선택해 주세요"}
  participants.filter{it.guestId.isNotEmpty()}.forEach{recordUuid(it.guestId)}
  require(sets.size in 1..5);sets.forEach{it.validate()}
  require(region.isEmpty()||region in com.upphysical.app.matchplay.playRegions)
  require(court.codePointCount(0,court.length)<=100&&memo.codePointCount(0,memo.length)<=500)
 }
}
internal class RecordRevisionConflict:IllegalStateException("다른 편집에서 기록이 변경됐습니다. 다시 열어 주세요")
