package com.upphysical.app.matchrecords

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable private data class LocalRecordState(val schema:Int=1,val records:List<LocalMatchRecord> = emptyList(),val guests:List<LocalRecordGuest> = emptyList())

/** Separate app-private directory. Every mutation reads, validates and atomically replaces one file. */
internal class LocalRecordRepository(private val root:File,private val writer:(File,ByteArray)->Unit=::writeRecordAtomically) {
 private val file=File(root,"records-v1.json")
 private val lock=locks.getOrPut(file.canonicalPath){Any()}
 private val json=Json{encodeDefaults=true;ignoreUnknownKeys=false}
 fun records(owner:RecordOwner):List<LocalMatchRecord> = synchronized(lock){owner.validate();load().records.filter{it.owner==owner}.sortedByDescending{it.playedOn}}
 fun guests(owner:RecordOwner):List<LocalRecordGuest> = synchronized(lock){owner.validate();load().guests.filter{it.owner==owner}}
 fun create(owner:RecordOwner,mode:String,playedOn:String):LocalMatchRecord = synchronized(lock){
  owner.validate();val state=load();val count=when(mode){"singles"->2;"doubles"->4;else->error("경기 종류를 확인해 주세요")}
  val guests=(1 until count).map{LocalRecordGuest(UUID.randomUUID().toString(),owner,"게스트 $it")}
  val seats=(0 until count).map{RecordSeat(if(it<count/2)"a" else "b",if(it==0)"" else guests[it-1].id)}
  val record=LocalMatchRecord(UUID.randomUUID().toString(),owner,1,playedOn,mode,seats)
  commit(state.copy(records=state.records+record,guests=state.guests+guests));record
 }
 fun save(record:LocalMatchRecord,expectedRevision:Long):LocalMatchRecord = synchronized(lock){
  record.validate();val state=load();val old=state.records.singleOrNull{it.id==record.id} ?: error("기록을 다시 열어 주세요")
  require(old.owner==record.owner){"기록의 계정은 편집으로 변경할 수 없습니다"}
  if(old.revision!=expectedRevision)throw RecordRevisionConflict()
  val updated=record.copy(revision=old.revision+1,serverRevision=old.serverRevision,dirty=true)
  commit(state.copy(records=state.records.map{if(it.id==old.id)updated else it}));updated
 }
 fun renameGuest(owner:RecordOwner,id:String,alias:String)=synchronized(lock){
  require(alias.isNotBlank()&&alias.codePointCount(0,alias.length)<=40)
  val state=load();require(state.guests.any{it.owner==owner&&it.id==id})
  commit(state.copy(guests=state.guests.map{if(it.owner==owner&&it.id==id)it.copy(alias=alias)else it}))
 }
 fun addGuest(owner:RecordOwner,alias:String):LocalRecordGuest=synchronized(lock){
  require(alias.isNotBlank()&&alias.codePointCount(0,alias.length)<=40);owner.validate()
  val state=load();val guest=LocalRecordGuest(UUID.randomUUID().toString(),owner,alias)
  commit(state.copy(guests=state.guests+guest));guest
 }
 /** Ownership intent is committed before sending; a failed/cancelled upload stays owned by A. */
 fun reserveUpload(id:String,expectedRevision:Long,target:RecordOwner):LocalMatchRecord=synchronized(lock){
  target.validate();require(!target.anonymous)
  val state=load();val old=state.records.singleOrNull{it.id==id} ?: error("기록을 다시 열어 주세요")
  require(old.owner.anonymous||old.owner==target){"이 기록은 다른 계정에 연결돼 있습니다"}
  if(old.revision!=expectedRevision)throw RecordRevisionConflict()
  if(old.owner==target)return@synchronized old
  val refs=old.participants.map{it.guestId}.filter{it.isNotEmpty()}
  // Server guest IDs are global. Keep anonymous source identities separate from each
  // account, while deterministically grouping the same guest's separately uploaded games.
  val mapped=refs.associateWith{source->UUID.nameUUIDFromBytes("up-physical:personal-guest:v1|${target.origin}|${target.userId}|$source".toByteArray(Charsets.UTF_8)).toString()}
  val copied=state.guests.filter{it.owner==old.owner&&it.id in refs}.filterNot{g->state.guests.any{it.owner==target&&it.id==mapped[g.id]}}.map{it.copy(id=checkNotNull(mapped[it.id]),owner=target)}
  val updated=old.copy(owner=target,revision=old.revision+1,dirty=true,participants=old.participants.map{it.copy(guestId=if(it.guestId.isEmpty())""else checkNotNull(mapped[it.guestId]))})
  commit(state.copy(records=state.records.map{if(it.id==id)updated else it},guests=state.guests+copied));updated
 }
 fun markSynced(owner:RecordOwner,id:String,sentLocalRevision:Long,serverRevision:Long):LocalMatchRecord=synchronized(lock){
  require(serverRevision>0);val state=load();val old=state.records.singleOrNull{it.owner==owner&&it.id==id} ?: error("기록을 다시 열어 주세요")
  val updated=old.copy(revision=old.revision+1,serverRevision=serverRevision,dirty=old.revision!=sentLocalRevision)
  commit(state.copy(records=state.records.map{if(it.id==id)updated else it}));updated
 }
 fun remove(owner:RecordOwner,id:String,expectedRevision:Long)=synchronized(lock){
  val state=load();val old=state.records.singleOrNull{it.owner==owner&&it.id==id} ?: error("기록을 다시 열어 주세요")
  if(old.revision!=expectedRevision)throw RecordRevisionConflict()
  commit(state.copy(records=state.records.filterNot{it.id==id}))
 }
 private fun validate(state:LocalRecordState){
  require(state.schema==1&&state.records.size<=1000&&state.guests.size<=4000)
  require(state.records.distinctBy{it.id}.size==state.records.size&&state.guests.distinctBy{it.owner to it.id}.size==state.guests.size)
  state.guests.forEach{recordUuid(it.id);it.owner.validate();require(it.alias.isNotBlank()&&it.alias.codePointCount(0,it.alias.length)<=40)}
  state.records.forEach{r->r.validate();r.participants.filter{it.guestId.isNotEmpty()}.forEach{seat->require(state.guests.any{it.owner==r.owner&&it.id==seat.guestId})}}
 }
 private fun load():LocalRecordState {
  if(!file.exists())return LocalRecordState()
  try{
   require(file.isFile&&file.length() in 1..MAX_BYTES.toLong())
   val bytes=file.inputStream().use{input->val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192);while(true){val n=input.read(buffer);if(n<0)break;require(out.size()+n<=MAX_BYTES);out.write(buffer,0,n)};out.toByteArray()}
   val text=Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
   return json.decodeFromString<LocalRecordState>(text).also(::validate)
  }catch(_:Exception){throw IOException("저장된 개인 기록을 읽지 못했습니다. 원본 파일은 유지됩니다")}
 }
 private fun commit(state:LocalRecordState){
  validate(state);val bytes=json.encodeToString(state).toByteArray();require(bytes.size<=MAX_BYTES){"기기 개인 기록 저장 한도를 넘었습니다"}
  check(root.isDirectory||root.mkdirs()){ "개인 기록 폴더를 만들지 못했습니다" };writer(file,bytes)
 }
 companion object {const val MAX_BYTES=8*1024*1024;private val locks=ConcurrentHashMap<String,Any>()}
}
private fun writeRecordAtomically(target:File,bytes:ByteArray){
 val temp=File.createTempFile("record-",".part",target.parentFile)
 try{FileOutputStream(temp).use{it.write(bytes);it.fd.sync()};Files.move(temp.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)}finally{temp.delete()}
}
