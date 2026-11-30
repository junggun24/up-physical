package com.upphysical.app.matchrecords

import kotlin.test.*

class RecordDateTest {
 @Test fun koreanMidnightRoundTripKeepsTheRecordedDay(){
  val wire=recordDateToInstant("2026-11-18")
  assertEquals("2026-11-17T15:00:00Z",wire)
  assertEquals("2026-11-18",recordDateFromInstant(wire))
 }
 @Test fun historyDateUsesKoreaRatherThanTheUtcCalendarDay(){
  assertEquals("2024-02-29",recordDateFromInstant("2024-02-28T15:00:00Z"))
  assertFailsWith<java.time.DateTimeException>{recordDateToInstant("2026-02-30")};Unit
 }
}
