package com.upphysical.app.capture

import java.math.BigDecimal

/** Unknown labels are stored explicitly. Existing session labels stay attached to the capture. */
internal fun CaptureForm.forGallery() = copy(
    sport = sport.ifBlank { "미지정" },
    movement = movement.ifBlank { "미지정" },
    cameraView = cameraView.ifBlank { "미지정" },
)

internal fun secondsLabel(ms: Long): String = BigDecimal.valueOf(ms, 3).stripTrailingZeros().toPlainString()
