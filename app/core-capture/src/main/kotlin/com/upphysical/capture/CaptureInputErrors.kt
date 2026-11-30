package com.upphysical.capture

/** Shared UI/preflight validation. Required metadata is never invented for imported videos. */
data class CaptureInputErrors(
    val sport: String?, val movement: String?, val cameraView: String?, val sessionId: String?,
) {
    val firstError: String? get() = sport ?: movement ?: cameraView ?: sessionId
    val isValid: Boolean get() = firstError == null
}

fun captureInputErrors(sport: String, movement: String, cameraView: String, sessionId: String) = CaptureInputErrors(
    sport = labelError(sport.trim(), "운동"),
    movement = labelError(movement.trim(), "동작"),
    cameraView = labelError(cameraView.trim(), "촬영 방향"),
    sessionId = runCatching { requireUuid(sessionId) }.exceptionOrNull()?.message,
)
