package com.upphysical.app.pose

import android.content.Context
import android.content.Intent
import android.os.Process
import java.util.UUID

/** Two independent instrumentation invocations exercise the real receipt store and intent parser. */
internal fun checkAnalysisReceipt(context: Context, step: String) {
    val control = context.getSharedPreferences("test-analysis-receipt", Context.MODE_PRIVATE)
    fun randomId() = UUID.randomUUID().toString()
    when (step) {
        "issue" -> {
            // Isolated IDs: never overwrite the route for a real capture.
            control.getString("capture", null)?.let { AnalysisResultRoute.invalidate(context, it) }
            val capture = randomId()
            val run = randomId()
            val tap = AnalysisResultRoute.issue(context, capture, run)
            check(control.edit().putString("capture", capture).putString("intent", tap.toUri(Intent.URI_INTENT_SCHEME))
                .putInt("pid", Process.myPid()).commit())
        }
        "verify" -> {
            check(control.getInt("pid", Process.myPid()) != Process.myPid()) { "Run issue and verify in separate processes" }
            val capture = checkNotNull(control.getString("capture", null))
            val tap = Intent.parseUri(checkNotNull(control.getString("intent", null)), Intent.URI_INTENT_SCHEME)
            try {
                check(AnalysisResultRoute.consume(context, Intent(tap).putExtra("capture_id", "../unsafe")) == null)
                check(AnalysisResultRoute.consume(context, Intent(tap).putExtra("run-id", randomId())) == null)
                check(AnalysisResultRoute.consume(context, Intent(tap).setAction(Intent.ACTION_MAIN)) == null)
                check(AnalysisResultRoute.consume(context, tap) == capture)
                check(AnalysisResultRoute.consume(context, tap) == null) { "Result receipt was replayed" }

                val stale = AnalysisResultRoute.issue(context, capture, randomId())
                val next = AnalysisResultRoute.issue(context, capture, randomId())
                check(AnalysisResultRoute.consume(context, stale) == null)
                AnalysisResultRoute.invalidate(context, capture)
                check(AnalysisResultRoute.consume(context, next) == null)
            } finally {
                AnalysisResultRoute.invalidate(context, capture)
                control.edit().clear().commit()
            }
        }
        else -> error("Expected issue or verify")
    }
}
