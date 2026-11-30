package com.upphysical.app.pose

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.upphysical.app.tennis.automaticRacketTrack
import com.upphysical.app.tennis.automaticTennisReview
import com.upphysical.app.tennis.isTennisActivity
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.capture.requireUuid
import com.upphysical.motion.MotionJson
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
private data class AnalysisRequest(
    val runId: String, val captureId: String, val range: MotionRange, val target: PersonTarget?,
)

class MotionAnalysisService : Service() {
    companion object {
        private const val START = "start-analysis"
        private const val PAUSE = "pause-analysis"
        private const val REQUEST = "analysis-request"
        private const val RUN_ID = "run-id"
        private const val ACTIVE_CHANNEL = "motion-analysis"
        private const val RESULT_CHANNEL = "motion-results"
        private const val ACTIVE_NOTICE = 705
        private const val RESULT_NOTICE = 706

        private val runs = AnalysisRuns()
        val state = runs.state

        fun start(context: Context, captureId: String, range: MotionRange, target: PersonTarget?) {
            requireUuid(captureId)
            val id = UUID.randomUUID().toString()
            val request = AnalysisRequest(id, captureId, range, target)
            val intent = Intent(context, MotionAnalysisService::class.java).setAction(START)
                .putExtra(REQUEST, MotionJson.encodeToString(request))
            check(runs.begin(id, captureId)) { "다른 3D 분석이 진행 중입니다" }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: RuntimeException) {
                Log.e("UpPhysicalAnalysis", "Foreground service request failed on SDK ${Build.VERSION.SDK_INT}", e)
                runs.finish(id, AnalysisPhase.Failed, "앱을 열고 분석을 다시 시작해 주세요")
                throw e
            }
        }

        internal fun stageRemoval(context: Context, id: String, stage: () -> Unit) {
            synchronized(runs) {
                val status = state.value
                check(status.captureId != id || status.phase != AnalysisPhase.Running) { "분석을 일시 중지한 뒤 삭제해 주세요" }
                stage()
                AnalysisResultRoute.invalidate(context, id)
                context.getSystemService(NotificationManager::class.java).cancel(id, RESULT_NOTICE)
            }
        }

        fun pause(context: Context) {
            val status = state.value
            if (status.phase == AnalysisPhase.Running) {
                context.startService(pauseIntent(context, checkNotNull(status.runId)))
            }
        }

        private fun pauseIntent(context: Context, runId: String): Intent =
            Intent(context, MotionAnalysisService::class.java).setAction(PAUSE).putExtra(RUN_ID, runId)
                .setData(Uri.fromParts("motion-run", runId, null))
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notices by lazy { getSystemService(NotificationManager::class.java) }
    private var job: Job? = null
    private var owner: String? = null
    private var latestStart = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private var pauseReason = "분석을 멈췄습니다. 내 영상에서 이어서 만들 수 있어요."

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notices.createNotificationChannels(listOf(
            NotificationChannel(ACTIVE_CHANNEL, "3D 분석 진행", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(RESULT_CHANNEL, "3D 분석 결과", NotificationManager.IMPORTANCE_DEFAULT),
        ))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStart = startId
        if (intent?.action == PAUSE) {
            if (owner != null && owner == intent.getStringExtra(RUN_ID)) job?.cancel()
            if (owner == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (job != null) return START_REDELIVER_INTENT
        val request = intent?.takeIf { it.action == START }?.getStringExtra(REQUEST)?.let {
            runCatching { MotionJson.decodeFromString<AnalysisRequest>(it) }.getOrNull()
        }
        if (request == null) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        // After a process kill Android may deliver the original intent to a new instance.
        if (runs.state.value.runId != request.runId && !runs.begin(request.runId, request.captureId)) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        owner = request.runId
        var startupStep = "foreground promotion"
        try {
            promoteAnalysis(progressNotice(request, "3D 분석 준비 중", 0f))
            startupStep = "previous notification cleanup"
            notices.cancel(request.captureId, RESULT_NOTICE)
            AnalysisResultRoute.invalidate(this, request.captureId)
        } catch (e: RuntimeException) {
            Log.e("UpPhysicalAnalysis", "Analysis startup failed during $startupStep on SDK ${Build.VERSION.SDK_INT}", e)
            runs.finish(request.runId, AnalysisPhase.Failed, "기기에서 백그라운드 분석을 시작할 수 없습니다. 앱을 열고 다시 시도해 주세요.")
            owner = null
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val worker = scope.launch(start = CoroutineStart.LAZY) { analyze(request, flags and START_FLAG_REDELIVERY != 0) }
        job = worker
        worker.start()
        return START_REDELIVER_INTENT
    }

    @SuppressLint("NewApi") // startAnalysisForeground invokes the native callback only on API 35+.
    private fun promoteAnalysis(notice: Notification) {
        startAnalysisForeground(Build.VERSION.SDK_INT,
            platform = { type -> startForeground(ACTIVE_NOTICE, notice, type) },
            compat = { type -> ServiceCompat.startForeground(this, ACTIVE_NOTICE, notice, type) })
    }

    private suspend fun analyze(request: AnalysisRequest, redelivered: Boolean) {
        val motions = LocalMotionRepository(this)
        var prepared: PreparedMotionArtifact? = null
        var renewal: Job? = null
        var phase = AnalysisPhase.Failed
        var message = "3D 분석을 완료하지 못했습니다"
        try {
            // Foreground importance alone doesn't keep the CPU running with the display off.
            val lock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UpPhysical:motion-analysis")
            lock.setReferenceCounted(false)
            wakeLock = lock
            lock.acquire(10 * 60_000L)
            renewal = scope.launch {
                while (true) {
                    delay(8 * 60_000L)
                    lock.acquire(10 * 60_000L)
                }
            }
            val captures = CaptureRepository(applicationContext)
            val (manifest, source) = withContext(Dispatchers.IO) {
                LocalVideoConversion.cleanInterrupted(applicationContext)
                captures.store.read(request.captureId) to captures.sourceUri(request.captureId)
            }
            val alreadySaved = redelivered && withContext(Dispatchers.IO) {
                motions.cached(manifest, source, request.range, request.target, currentModelOnly = true) != null
            }
            if (!alreadySaved) {
                var lastPercent = -1
                withContext(Dispatchers.Default) {
                    prepared = motions.prepare(manifest, source, request.range, request.target, onStage = { stage ->
                        withContext(Dispatchers.Main.immediate) { report(request, stage, runs.state.value.progress) }
                    }) { progress ->
                        val percent = (100 * progress).toInt().coerceIn(0, 100)
                        if (percent != lastPercent) {
                            lastPercent = percent
                            withContext(Dispatchers.Main.immediate) { report(request, "3D 자세 추정 중 ${percent}%", progress) }
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                // Same main-thread critical section as cancellation. Publish the pointer before notifying.
                motions.publish(checkNotNull(prepared))
                prepared = null
            }
            try {
                val preview = withContext(Dispatchers.IO) { motions.openSaved(manifest) }
                if (preview != null) automaticRacketTrack(this, source, preview, request.range.startUs) { progress ->
                    withContext(Dispatchers.Main.immediate) {
                        report(request, "영상에서 라켓을 확인하는 중 ${(progress * 100).toInt()}%", progress)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w("UpPhysicalAnalysis", "Whole-clip racket inspection unavailable", failure)
            }
            if (isTennisActivity(manifest.activity.sport)) {
                report(request, "스윙 장면을 확인하는 중", 0f)
                try {
                    val preview = withContext(Dispatchers.IO) { motions.openSaved(manifest) }
                    if (preview != null) automaticTennisReview(this, source, preview, request.range.startUs)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    // Pose publication succeeded. A later local open can retry equipment inspection.
                    Log.w("UpPhysicalAnalysis", "Automatic equipment inspection unavailable", failure)
                }
            }
            currentCoroutineContext().ensureActive()
            phase = AnalysisPhase.Complete
            message = "3D 아바타가 완성됐어요"
            withContext(NonCancellable + Dispatchers.IO) { runCatching { motions.prune(request.captureId) } }
        } catch (e: CancellationException) {
            if (phase != AnalysisPhase.Complete) {
                phase = AnalysisPhase.Paused
                message = pauseReason
            }
        } catch (e: Exception) {
            message = "3D 만들기 실패: ${e.message ?: "분석을 완료하지 못했습니다"}"
        } finally {
            try {
                prepared?.let { artifact -> withContext(NonCancellable + Dispatchers.IO) { motions.discard(artifact) } }
            } finally {
                renewal?.cancel()
                releaseWakeLock()
                if (owner == request.runId && phase != AnalysisPhase.Paused) runCatching { postResult(request, phase) }
                runs.finish(request.runId, phase, message)
                if (owner == request.runId) {
                    owner = null
                    job = null
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelfResult(latestStart)
                }
            }
        }
    }

    private fun report(request: AnalysisRequest, stage: String, progress: Float) {
        runs.update(request.runId, stage, progress)
        notices.notify(ACTIVE_NOTICE, progressNotice(request, stage, progress))
    }

    private fun activityIntent(request: AnalysisRequest? = null): PendingIntent {
        val open = if (request == null) AnalysisResultRoute.launch(this)
            else AnalysisResultRoute.issue(this, request.captureId, request.runId)
        return PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun progressNotice(request: AnalysisRequest, stage: String, progress: Float): Notification {
        val pause = PendingIntent.getService(this, 0, pauseIntent(this, request.runId), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, ACTIVE_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("3D 아바타 만드는 중")
            .setContentText(stage).setContentIntent(activityIntent())
            .setOngoing(true).setOnlyAlertOnce(true)
            .setProgress(100, (100 * progress).toInt(), progress <= 0f)
            .addAction(Notification.Action.Builder(null, "멈추기", pause).build()).build()
    }

    private fun postResult(request: AnalysisRequest, phase: AnalysisPhase) {
        if (!notices.areNotificationsEnabled()) return
        val complete = phase == AnalysisPhase.Complete
        val notice = Notification.Builder(this, RESULT_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(if (complete) "3D 아바타 완성" else "3D 분석 중단")
            .setContentText(if (complete) "눌러서 아바타를 재생하세요." else "내 영상에서 분석 상태를 확인하세요.")
            .setContentIntent(activityIntent(request.takeIf { complete }))
            .setAutoCancel(true).build()
        notices.notify(request.captureId, RESULT_NOTICE, notice)
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        pauseReason = "기기의 백그라운드 시간 제한에 도달했습니다. 내 영상에서 이어서 만들 수 있어요."
        job?.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        owner = null
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }
}

internal inline fun startAnalysisForeground(sdk: Int, platform: (Int) -> Unit, compat: (Int) -> Unit) {
    // Core 1.17.0 masks types using its API 34 allowlist, dropping the mediaProcessing bit.
    if (sdk >= 35) platform(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
    else compat(if (sdk >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
}
