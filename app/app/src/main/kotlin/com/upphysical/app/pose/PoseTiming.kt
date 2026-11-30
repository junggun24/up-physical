package com.upphysical.app.pose

/** Optional timings for the on-device benchmark. Ordinary extraction passes no observer. */
internal enum class PoseStage { INPUT_WAIT, OUTPUT_WAIT, RGB, PRIMARY, FOCUSED_FULL, FOCUSED_HEAVY, CHUNK }

internal fun interface PoseTiming {
    fun record(stage: PoseStage, nanoseconds: Long)
}

internal inline fun <T> PoseTiming?.time(stage: PoseStage, action: () -> T): T {
    if (this == null) return action()
    val start = System.nanoTime()
    return try { action() } finally { record(stage, System.nanoTime() - start) }
}
