package com.upphysical.app.matchplay

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

private val courtClock = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)

internal fun parsePlayStart(value: String): String {
    require(value.trim().length == 16) { "한국 시각을 2026-11-19 19:00처럼 입력해 주세요" }
    return try { LocalDateTime.parse(value.trim(), courtClock).atZone(ZoneId.of("Asia/Seoul")).toInstant().toString() }
    catch (_: java.time.DateTimeException) { throw IllegalArgumentException("올바른 날짜와 한국 시각을 입력해 주세요") }
}

/** Team membership is chosen only from this response's complete accepted roster. */
internal fun selectedPlayTeams(roster: List<String>, capacity: Int, selectedA: Set<String>): Pair<List<String>, List<String>> {
    require(capacity in listOf(2, 4) && roster.size == capacity && roster.distinct().size == capacity)
    require(selectedA.size == capacity / 2 && selectedA.all { it in roster }) { "수락된 참가자 중 A팀을 선택해 주세요" }
    return roster.filter { it in selectedA } to roster.filterNot { it in selectedA }
}
