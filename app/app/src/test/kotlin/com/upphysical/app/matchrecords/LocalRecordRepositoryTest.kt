package com.upphysical.app.matchrecords

import java.io.IOException
import java.nio.file.Files
import kotlin.test.*

class LocalRecordRepositoryTest {
 private val a=RecordOwner("https://a.example/","24b85375-71f5-4e5e-a3bc-a124da6345fd")
 private val b=RecordOwner("https://a.example/","38fe52cd-3fdb-4745-9799-eeb3778a391d")
 private fun root()=Files.createTempDirectory("personal-records-test-").toFile()
 @Test fun offlineCreateReopenAndEditIncompleteScores(){
  val dir=root();val store=LocalRecordRepository(dir);val first=store.create(RecordOwner(),"singles","2026-11-18")
  assertEquals(2,first.participants.size);assertEquals(1,first.participants.count{it.guestId.isEmpty()})
  val saved=store.save(first.copy(sets=listOf(RecordSet(3,2),RecordSet(0,0)),memo="기기에만 남는 메모"),first.revision)
  assertEquals(saved,LocalRecordRepository(dir).records(RecordOwner()).single());assertTrue(saved.dirty)
 }
 @Test fun sameGuestCanBeExplicitlyReusedAcrossRecords(){
  val store=LocalRecordRepository(root());val one=store.create(a,"singles","2026-11-18")
  val guest=one.participants.single{it.guestId.isNotEmpty()}.guestId
  store.renameGuest(a,guest,"동반자")
  val two=store.create(a,"singles","2026-11-19")
  store.save(two.copy(participants=listOf(RecordSeat("a"),RecordSeat("b",guest))),two.revision)
  assertEquals(2,store.records(a).count{r->r.participants.any{it.guestId==guest}})
  assertEquals("동반자",store.guests(a).single{it.id==guest}.alias)
 }
 @Test fun staleEditorNeverOverwritesNewerSavedRecord(){
  val store=LocalRecordRepository(root());val first=store.create(a,"doubles","2026-11-18")
  val latest=store.save(first.copy(court="코트 A"),first.revision)
  assertFailsWith<RecordRevisionConflict>{store.save(first.copy(court="오래된 편집"),first.revision)}
  assertEquals(latest,store.records(a).single());assertEquals(4,latest.participants.size)
 }
 @Test fun failedAtomicWritePreservesExistingFileAndVisibleRecord(){
  val dir=root();val store=LocalRecordRepository(dir);val first=store.create(a,"singles","2026-11-18")
  val broken=LocalRecordRepository(dir){_,_->throw IOException("simulated disk full")}
  assertFailsWith<IOException>{broken.save(first.copy(court="저장 실패"),first.revision)}
  assertEquals(first,LocalRecordRepository(dir).records(a).single())
 }
 @Test fun accountReservationPreventsCrossAccountUploadAndAliasLeak(){
  val dir=root();val store=LocalRecordRepository(dir);val device=store.create(RecordOwner(),"singles","2026-11-18")
  val assigned=store.reserveUpload(device.id,device.revision,a)
  assertEquals(a,assigned.owner);assertTrue(assigned.dirty);assertEquals(0,assigned.serverRevision)
  assertTrue(store.records(RecordOwner()).isEmpty());assertTrue(store.records(b).isEmpty());assertTrue(store.guests(b).isEmpty())
  val restarted=LocalRecordRepository(dir) // lost server reply + logout/restart must not unbind A
  assertFailsWith<IllegalArgumentException>{restarted.reserveUpload(assigned.id,assigned.revision,b)}
  assertEquals(assigned,restarted.records(a).single());assertTrue(restarted.records(b).isEmpty())
 }
 @Test fun sameUserAtAnotherOriginHasNoRecordAccess(){
  val store=LocalRecordRepository(root());store.create(a,"singles","2026-11-18")
  assertTrue(store.records(a.copy(origin="https://other.example/")).isEmpty())
 }
 @Test fun corruptFileIsNeverReplacedByEmptyState(){
  val dir=root();val store=LocalRecordRepository(dir);store.create(a,"singles","2026-11-18")
  val file=dir.resolve("records-v1.json");file.writeText("{corrupt")
  assertFailsWith<IOException>{store.create(a,"singles","2026-11-18")};assertEquals("{corrupt",file.readText())
 }
 @Test fun invalidRosterAndScoresNeverPersist(){
  val store=LocalRecordRepository(root());val r=store.create(a,"singles","2026-11-18")
  assertFailsWith<IllegalArgumentException>{store.save(r.copy(participants=listOf(RecordSeat("a"),RecordSeat("a"))),r.revision)}
  assertFailsWith<IllegalArgumentException>{store.save(r.copy(sets=listOf(RecordSet(100,1))),r.revision)}
  assertEquals(r,store.records(a).single())
 }
 @Test fun interruptedPartialFileNeverReplacesCommittedRecord(){
  val dir=root();val r=LocalRecordRepository(dir).create(a,"singles","2026-11-18")
  dir.resolve("record-interrupted.part").writeText("{partial")
  assertEquals(r,LocalRecordRepository(dir).records(a).single())
 }
 @Test fun sameAnonymousGuestReservedByDifferentAccountsGetsDifferentServerIdentity(){
  val store=LocalRecordRepository(root());val first=store.create(RecordOwner(),"singles","2026-11-18")
  val originalGuest=first.participants.single{it.guestId.isNotEmpty()}.guestId
  val second=store.create(RecordOwner(),"singles","2026-11-19")
  val reused=store.save(second.copy(participants=listOf(RecordSeat("a"),RecordSeat("b",originalGuest))),second.revision)
  val ownedA=store.reserveUpload(first.id,first.revision,a)
  assertEquals(originalGuest,store.records(RecordOwner()).single().participants.single{it.guestId.isNotEmpty()}.guestId)
  val ownedB=store.reserveUpload(reused.id,reused.revision,b)
  val guestA=ownedA.participants.single{it.guestId.isNotEmpty()}.guestId;val guestB=ownedB.participants.single{it.guestId.isNotEmpty()}.guestId
  assertNotEquals(originalGuest,guestA);assertNotEquals(originalGuest,guestB);assertNotEquals(guestA,guestB)
  assertEquals(first.id,ownedA.id);assertEquals(first.playedOn,ownedA.playedOn);assertEquals(first.sets,ownedA.sets)
 }
 @Test fun sameAnonymousGuestKeepsOneIdentityAcrossSeparateReservationsToSameAccount(){
  val dir=root();val store=LocalRecordRepository(dir);val one=store.create(RecordOwner(),"singles","2026-11-18")
  val originalGuest=one.participants.single{it.guestId.isNotEmpty()}.guestId
  val two=store.create(RecordOwner(),"singles","2026-11-19")
  val reused=store.save(two.copy(participants=listOf(RecordSeat("a"),RecordSeat("b",originalGuest))),two.revision)
  val assignedOne=store.reserveUpload(one.id,one.revision,a)
  val assignedTwo=LocalRecordRepository(dir).reserveUpload(reused.id,reused.revision,a)
  assertEquals(assignedOne.participants.single{it.guestId.isNotEmpty()}.guestId,assignedTwo.participants.single{it.guestId.isNotEmpty()}.guestId)
  assertNotEquals(originalGuest,assignedOne.participants.single{it.guestId.isNotEmpty()}.guestId)
  assertEquals(assignedOne,store.reserveUpload(assignedOne.id,assignedOne.revision,a))
 }
}
