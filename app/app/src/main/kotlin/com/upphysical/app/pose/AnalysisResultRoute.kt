package com.upphysical.app.pose

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.upphysical.app.MainActivity
import com.upphysical.capture.requireUuid

/** A public launcher activity accepts only a current completion tap issued privately by the service. */
internal object AnalysisResultRoute {
    private const val OPEN_RESULT = "com.upphysical.app.OPEN_RESULT"
    private const val RECEIPTS = "completed-analysis-notices"
    private const val CAPTURE_ID = "capture_id"
    private const val RUN_ID = "run-id"

    fun launch(context: Context): Intent = Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    fun issue(context: Context, captureId: String, runId: String): Intent {
        requireUuid(captureId)
        requireUuid(runId)
        val receipts = context.getSharedPreferences(RECEIPTS, Context.MODE_PRIVATE)
        check(receipts.edit().putString(captureId, runId).commit()) { "완료 알림을 저장하지 못했습니다" }
        return launch(context).setAction(OPEN_RESULT).setData(Uri.fromParts("motion-result", runId, null))
            .putExtra(CAPTURE_ID, captureId).putExtra(RUN_ID, runId)
    }

    fun consume(context: Context, intent: Intent?): String? {
        if (intent?.action != OPEN_RESULT) return null
        val captureId = intent.getStringExtra(CAPTURE_ID) ?: return null
        val runId = intent.getStringExtra(RUN_ID) ?: return null
        if (runCatching { requireUuid(captureId); requireUuid(runId) }.isFailure) return null
        val receipts = context.getSharedPreferences(RECEIPTS, Context.MODE_PRIVATE)
        if (receipts.getString(captureId, null) != runId) return null
        return captureId.takeIf { receipts.edit().remove(captureId).commit() }
    }

    fun invalidate(context: Context, captureId: String) {
        val receipts = context.getSharedPreferences(RECEIPTS, Context.MODE_PRIVATE)
        check(receipts.edit().remove(captureId).commit()) { "지난 완료 알림을 정리하지 못했습니다" }
    }
}
