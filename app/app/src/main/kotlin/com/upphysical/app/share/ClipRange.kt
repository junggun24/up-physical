package com.upphysical.app.share

/** Source-video milliseconds; end is exclusive. This is an encoder bound, not a paid entitlement. */
internal data class ClipRange(val startMs: Long, val endMs: Long) {
    init {
        require(startMs >= 0 && endMs > startMs && endMs - startMs <= MAX_DURATION_MS) {
            "시작·종료를 확인해 주세요. 한 번에 최대 60초까지 만들 수 있어요."
        }
    }
    val durationMs: Long get() = endMs - startMs
    fun validateFor(sourceDurationMs: Long) {
        require(sourceDurationMs > 0 && startMs < sourceDurationMs && endMs <= sourceDurationMs) {
            "선택 구간이 원본 영상의 길이를 벗어났어요."
        }
    }
    companion object {
        const val MAX_DURATION_MS = 60_000L
        fun initial(sourceDurationMs: Long): ClipRange {
            require(sourceDurationMs > 0) { "영상 길이를 확인할 수 없어요." }
            return ClipRange(0, minOf(sourceDurationMs, 10_000))
        }
    }
}

/** User-entered decimal seconds; accepting at most three decimals avoids hidden frame-range rounding. */
internal fun clipRangeFromSeconds(start: String, end: String): ClipRange {
    fun milliseconds(text: String): Long {
        val value = text.trim()
        require(value.length <= 24 && value.matches(Regex("[0-9]+(?:\\.[0-9]{1,3})?"))) { "초를 소수점 세 자리 이내로 입력해 주세요." }
        return try { value.toBigDecimal().movePointRight(3).longValueExact() }
        catch (_: ArithmeticException) { throw IllegalArgumentException("시각이 너무 커요.") }
    }
    return ClipRange(milliseconds(start), milliseconds(end))
}
