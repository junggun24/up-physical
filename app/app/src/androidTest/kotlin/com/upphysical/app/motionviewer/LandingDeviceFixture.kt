package com.upphysical.app.motionviewer

import android.content.Context
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.pose.LocalMotionRepository

internal fun verifyAthleteLanding(context: Context, capture: String): String {
    val source = checkNotNull(LocalMotionRepository(context).openSaved(CaptureRepository(context).store.read(capture)))
    return measureServeLanding(source, context.assets.open("athlete.glb").use { it.readBytes() })
}
