package com.upphysical.app.capture

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.upphysical.app.pose.MotionSyncClient
import com.upphysical.app.pose.RemoteMotion
import com.upphysical.capture.CaptureDraft
import com.upphysical.capture.CaptureEntry
import com.upphysical.capture.CaptureHandle
import com.upphysical.capture.captureInputErrors
import java.io.IOException
import java.util.UUID
import com.upphysical.app.pose.LocalVideoConversion
import com.upphysical.app.pose.MotionRange
import android.os.SystemClock
import com.upphysical.app.pose.LocalMotionRepository
import com.upphysical.motion.MotionFrameSource
import com.upphysical.app.pose.AnalysisPhase
import com.upphysical.app.pose.AnalysisStatus
import com.upphysical.app.pose.MotionAnalysisService
import com.upphysical.app.pose.TrackingCoverage
import com.upphysical.app.pose.OpenedMotionArtifact
import com.upphysical.app.pose.SELECTED_POSE_MODEL_ID
import com.upphysical.app.pose.PersonTarget
import com.upphysical.capture.requireUuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class MotionPreviewTarget(
    val preview: MotionFrameSource, val sourceUri: Uri?, val offsetUs: Long = 0, val coverage: TrackingCoverage? = null,
    val sport: String? = null, val sourceSha256: String? = null, val upgradeCaptureId: String? = null,
)

data class PersonPickerRequest(val captureId: String, val sourceUri: Uri, val durationMs: Long, val range: MotionRange,
    val sourceHeight: Int, val rotationDegrees: Int, val sceneUs: Long? = null,
    val firstChoiceUs: Long? = null, val startOnTap: Boolean = false,
)

class CaptureViewModel(application: Application) : AndroidViewModel(application) {
    val repository = CaptureRepository(application)
    var form by mutableStateOf(repository.savedForm()); private set
    var darkMode by mutableStateOf(repository.savedDarkMode()); private set
    var entries by mutableStateOf<List<CaptureEntry>>(emptyList()); private set
    var operation by mutableStateOf<String?>(null); private set
    var notice by mutableStateOf<String?>(null); private set
    var recording by mutableStateOf(false); private set
    var sessionLocked by mutableStateOf(false); private set
    var serverUrl by mutableStateOf(""); private set
    var remoteMotions by mutableStateOf<List<RemoteMotion>>(emptyList()); private set
    var restoredIds by mutableStateOf<List<String>>(emptyList()); private set
    var syncWorking by mutableStateOf(false); private set
    private var syncJob: Job? = null
    fun editServerUrl(value: String) { serverUrl = value; remoteMotions = emptyList() }
    fun editToken(value: String) { bearerToken = value; remoteMotions = emptyList() }
    // Token is intentionally memory-only; not written to preferences, logs or exports.
    var bearerToken by mutableStateOf(""); private set
    private var refreshGeneration = 0L
    private val motionRepository = LocalMotionRepository(application)
    private var foreground = false
    private var waitingSelection: Pair<PersonPickerRequest, PersonTarget>? = null
    private var observedRun: String? = null
    private var viewerJob: Job? = null
    private var workingPreview: Pair<PersonPickerRequest, PersonPreviewSession>? = null
    var personPicker by mutableStateOf<PersonPickerRequest?>(null); private set
    var motionWorking by mutableStateOf(false); private set
    var motionProgress by mutableStateOf(0f); private set
    var motionTarget by mutableStateOf<MotionPreviewTarget?>(null); private set
    var motionCachedIds by mutableStateOf<Set<String>>(emptySet()); private set
    var pendingRanges by mutableStateOf<Map<String, MotionRange>>(emptyMap()); private set
    var importWorking by mutableStateOf(false); private set
    private var importJob: Job? = null
    var captureQuality by mutableStateOf("UHD"); private set
    var showInputErrors by mutableStateOf(false); private set
    val inputErrors get() = form.forGallery().let {
        captureInputErrors(it.sport, it.movement, it.cameraView, it.sessionId)
    }

    init {
        viewModelScope.launch(Dispatchers.IO) { LocalVideoConversion.cleanInterrupted(application) }
        viewModelScope.launch { MotionAnalysisService.state.collect(::onAnalysisStatus) }
        refresh()
    }

    fun selectDarkMode(enabled: Boolean) {
        if (darkMode == enabled) return
        repository.saveDarkMode(enabled)
        darkMode = enabled
    }

    fun updateForm(next: CaptureForm) {
        if (operation != null) return
        form = next
        repository.saveForm(next)
        refresh()
    }

    fun newSession() = updateForm(form.copy(sessionId = UUID.randomUUID().toString()))

    fun dismissNotice() { notice = null }

    fun validateInputs(): Boolean {
        if (operation != null) return false
        val errors = inputErrors
        if (!errors.isValid) {
            showInputErrors = true
            notice = "${errors.firstError}. 촬영 정보를 확인해 주세요."
        }
        return errors.isValid
    }

    fun refresh() {
        val generation = ++refreshGeneration
        val sessionId = form.sessionId
        viewModelScope.launch {
            val (latest, activity, restored) = withContext(Dispatchers.IO) {
                repository.recoverLibrary()
                Triple(repository.store.list(), repository.sessionActivity(sessionId), motionRepository.restoredIds())
            }
            if (generation != refreshGeneration || form.sessionId != sessionId) return@launch
            val (completed, pending) = withContext(Dispatchers.IO) {
                val ids = latest.filterIsInstance<CaptureEntry.Ready>().map { it.id }
                ids.filter(motionRepository::hasFile).toSet() to ids.mapNotNull { id ->
                    motionRepository.pendingRange(id)?.let { id to it }
                }.toMap()
            }
            if (generation != refreshGeneration || form.sessionId != sessionId) return@launch
            pendingRanges = pending
            restoredIds = restored
            entries = latest
            motionCachedIds = completed
            sessionLocked = activity != null
            if (activity != null) form = form.copy(sport = activity.sport, movement = activity.movement)
        }
    }

    private fun onAnalysisStatus(status: AnalysisStatus) {
        when (status.phase) {
            AnalysisPhase.Idle -> Unit
            AnalysisPhase.Running -> {
                observedRun = status.runId
                motionWorking = true
                motionProgress = status.progress
                operation = status.stage
            }
            AnalysisPhase.Complete, AnalysisPhase.Failed, AnalysisPhase.Paused -> {
                val wasRunning = motionWorking || (observedRun != null && observedRun == status.runId)
                if (wasRunning) {
                    operation = null
                    motionWorking = false
                    observedRun = null
                }
                notice = status.stage
                refresh()
                val id = status.captureId
                if (wasRunning && foreground && status.phase == AnalysisPhase.Complete && id != null && motionTarget == null) {
                    showCompleted(id)
                }
            }
        }
    }

    /** Normal library button resumes the saved selection, or opens the published result. */
    fun createMotion(id: String) {
        if (operation != null || personPicker != null) return
        prepareAction { resumeViewOrSelect(id) }
    }

    fun openBuiltInSample() {
        if (operation != null || personPicker != null) return
        prepareAction {
            val sample = withContext(Dispatchers.IO) { repository.ensureBuiltInSample() }
            refresh()
            resumeViewOrSelect(sample.captureId)
        }
    }

    private suspend fun resumeViewOrSelect(id: String) {
        val pending = withContext(Dispatchers.IO) { motionRepository.pendingRange(id) }
        if (pending != null) {
            val target = withContext(Dispatchers.IO) { motionRepository.pendingTarget(id) }
            if (target != null) launchAnalysis(id, pending, target) else requestPicker(id, pending)
        } else if (withContext(Dispatchers.IO) { motionRepository.hasFile(id) }) {
            showCompleted(id)
        } else requestPicker(id, MotionRange(), automatic = true)
    }

    fun openCompletedMotion(id: String) {
        if (operation == null && personPicker == null) showCompleted(id)
    }

    fun selectPerson(id: String) {
        if (operation == null && personPicker == null) prepareAction { requestPicker(id, MotionRange()) }
    }

    fun analyzeScene(id: String, positionMs: Long) {
        if (operation == null && personPicker == null) prepareAction {
            requestPicker(id, MotionRange(), scenePositionMs = positionMs)
        }
    }

    private suspend fun requestPicker(id: String, range: MotionRange, scenePositionMs: Long? = null, automatic: Boolean = false) {
        val request = withContext(Dispatchers.IO) {
            val video = repository.store.read(id).video
            val scene = scenePositionMs?.let { sceneWindow(it, video.durationMs) }
            PersonPickerRequest(id, repository.sourceUri(id), video.durationMs, scene?.range ?: range,
                video.height, video.rotationDegrees, scene?.anchorUs)
        }
        val current = workingPreview?.first
        if (current?.captureId != request.captureId || current.sourceUri != request.sourceUri) {
            workingPreview?.second?.close()
            workingPreview = request to PersonPreviewSession(getApplication(), request)
        }
        if (!automatic) {
            personPicker = request
            return
        }
        val endUs = request.range.endUs ?: Math.multiplyExact(request.durationMs, 1000L)
        val times = pickerSceneTimes(range.startUs, maxOf(range.startUs, endUs - 1_000L), null, null)
        try {
            val session = previewSessionFor(request)
            val (target, samples) = sampleAutomaticPerson(times) { time ->
                val frame = session.load(time) { }
                frame.bitmap.recycle()
                frame.people
            }
            if (target != null) {
                dismissPersonPicker()
                if (foreground) launchAnalysis(id, range, target) else waitingSelection = request to target
            } else {
                val firstChoice = samples.entries.firstOrNull { it.value.size > 1 }
                    ?: samples.entries.firstOrNull { it.value.isNotEmpty() }
                personPicker = request.copy(firstChoiceUs = firstChoice?.key, startOnTap = true)
            }
        } catch (failure: Exception) {
            dismissPersonPicker()
            throw failure
        }
    }

    internal fun previewSessionFor(request: PersonPickerRequest): PersonPreviewSession {
        val (source, session) = checkNotNull(workingPreview)
        check(source.captureId == request.captureId && source.sourceUri == request.sourceUri)
        return session
    }

    private fun prepareAction(action: suspend () -> Unit) {
        operation = "영상 준비 중"
        notice = null
        viewModelScope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { notice = "영상을 열 수 없습니다: ${e.message}" }
            finally { if (operation == "영상 준비 중") operation = null }
        }
    }

    fun switchPickerToPlayback() { personPicker = null }

    fun dismissPersonPicker() {
        personPicker = null
        workingPreview?.second?.close()
        workingPreview = null
    }

    override fun onCleared() {
        dismissPersonPicker()
        super.onCleared()
    }

    fun startSelectedMotion(target: PersonTarget) {
        val request = personPicker ?: return
        if (motionWorking) return
        try {
            val end = request.range.endUs ?: Math.multiplyExact(request.durationMs, 1000L)
            require(target.anchorUs >= request.range.startUs && target.anchorUs < end) { "선택 시각이 구간을 벗어났습니다" }
            launchAnalysis(request.captureId, request.range, target)
            dismissPersonPicker()
        } catch (e: Exception) { notice = "분석을 시작할 수 없습니다: ${e.message}" }
    }

    private fun launchAnalysis(id: String, range: MotionRange, target: PersonTarget) {
        MotionAnalysisService.start(getApplication(), id, range, target)
        motionWorking = true
        motionProgress = 0f
        operation = "선택한 사람의 3D 분석 준비 중"
        notice = null
    }

    fun cancelMotion() {
        if (motionWorking) MotionAnalysisService.pause(getApplication())
    }

    fun openNotificationResult(id: String) {
        if (runCatching { requireUuid(id) }.isFailure) return
        dismissPersonPicker()
        showCompleted(id)
    }

    private fun showCompleted(id: String) {
        viewerJob?.cancel()
        viewerJob = viewModelScope.launch {
            try {
                motionTarget = withContext(Dispatchers.IO) {
                    val manifest = repository.store.read(id)
                    val range = motionRepository.completedRange(id)
                    val preview = checkNotNull(motionRepository.openSaved(manifest)) { "완료한 결과를 읽을 수 없습니다" }
                    // Original validation belongs to comparison. A saved avatar opens even for a moved, large or offline original.
                    val uri = runCatching { repository.sourceUri(id) }.getOrNull()
                    val coverage = motionRepository.completedCoverage(id)
                    val canUpgrade = uri != null && preview is OpenedMotionArtifact && preview.index.modelId != SELECTED_POSE_MODEL_ID &&
                        motionRepository.completedTarget(id) != null &&
                        motionRepository.pendingRange(id) == null
                    MotionPreviewTarget(preview, uri, range.startUs, coverage,
                        manifest.activity.sport, manifest.video.sha256, id.takeIf { canUpgrade })
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { notice = "완료한 아바타를 열 수 없습니다: ${e.message}" }
        }
    }

    fun improveSavedTracking() {
        val id = motionTarget?.upgradeCaptureId ?: return
        if (operation != null) return
        closeMotion()
        prepareAction {
            val (range, person) = withContext(Dispatchers.IO) {
                check(motionRepository.pendingRange(id) == null) { "진행 중인 분석을 먼저 완료해 주세요" }
                motionRepository.completedRange(id) to checkNotNull(motionRepository.completedTarget(id))
            }
            launchAnalysis(id, range, person)
        }
    }

    fun closeMotion() { viewerJob?.cancel(); motionTarget = null }

    fun selectCaptureQuality(quality: String) {
        if (operation == null && quality in setOf("UHD", "FHD", "HD")) captureQuality = quality
    }

    fun preview(id: String, onReady: (Uri) -> Unit) {
        viewModelScope.launch {
            runCatching { withContext(Dispatchers.IO) { repository.sourceUri(id) } }
                .onSuccess(onReady).onFailure { notice = "원본 영상을 열 수 없습니다: ${it.message}" }
        }
    }

    fun prepareRecording(onPrepared: (CaptureHandle) -> Unit) {
        if (!validateInputs()) return
        val snapshot = form.forGallery()
        operation = "촬영 준비 중"
        notice = null
        viewModelScope.launch {
            runCatching { withContext(Dispatchers.IO) { repository.begin(snapshot, "camera") } }
                .onSuccess { handle ->
                    recording = true
                    operation = "촬영 중"
                    try { onPrepared(handle) } catch (e: Exception) { finishRecording(handle.draft, e.message ?: "촬영을 시작하지 못했습니다") }
                }
                .onFailure { operation = null; notice = it.message }
        }
    }

    fun finishRecording(draft: CaptureDraft, error: String?, limitReached: Boolean = false) {
        recording = false
        operation = "영상 확인·저장 중"
        viewModelScope.launch {
            val saved = runCatching {
                withContext(Dispatchers.IO) {
                    if (error != null) {
                        repository.store.markInterrupted(draft.captureId, "$error. 원본은 미완료 상태로 보관됩니다.")
                        throw IOException(error)
                    }
                    repository.store.updateDraft(draft)
                    repository.store.markSourceComplete(draft.captureId)
                    repository.finish(draft)
                }
            }.onSuccess { notice = if (limitReached) "남은 저장 공간에 맞춰 촬영을 종료하고 영상을 저장했습니다" else "원본 영상과 촬영 정보를 기기에 저장했습니다" }
                .onFailure { notice = "저장 완료를 확인하지 못했습니다: ${it.message}. 원본은 보존됩니다." }
            operation = null
            refresh()
            saved.getOrNull()?.let { avatarImport.onPublished(it.captureId)?.let(::createMotion) }
        }
    }

    private val avatarImport = AvatarImportRequest()
    fun setForeground(active: Boolean) {
        foreground = active
        avatarImport.onForeground(active)?.let(::createMotion)
        if (active) waitingSelection?.let { (request, target) ->
            waitingSelection = null
            runCatching { launchAnalysis(request.captureId, request.range, target) }
                .onFailure { notice = "분석을 시작할 수 없습니다: ${it.message}" }
        }
    }

    fun importVideo(uri: Uri, createAvatar: Boolean) {
        if (!validateInputs()) return
        val snapshot = form.forGallery()
        operation = "선택한 영상 확인 중"
        importWorking = true
        notice = null
        importJob = viewModelScope.launch {
            val saved = try {
                withContext(Dispatchers.IO) {
                    var lastUpdate = 0L
                    repository.importVideo(snapshot, uri, reuseAnalyzed = createAvatar) { bytes, total ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastUpdate >= 400) {
                            lastUpdate = now
                            launch(Dispatchers.Main) {
                                operation = if (total != null && total > 0) {
                                    "원본 확인 중 ${(bytes.toDouble() / total * 100).toInt().coerceIn(0, 100)}%"
                                } else "원본 확인 중 ${bytes / 1_048_576} MiB"
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                notice = "가져오기를 취소했습니다"
                throw cancelled
            } catch (failure: Exception) {
                notice = "영상 가져오기 실패: ${failure.message}"
                null
            } finally {
                importWorking = false
                importJob = null
                operation = null
                refresh()
            }
            if (saved != null) {
                notice = "내 영상에 추가했습니다"
                if (createAvatar) avatarImport.onPublished(saved.captureId)?.let(::createMotion)
            }
        }
    }

    fun cancelImport() { importJob?.cancel() }

    fun deleteLibraryItem(id: String, restored: Boolean) {
        if (operation != null || recording || motionTarget != null || personPicker != null) return
        viewerJob?.cancel()
        if (!restored && workingPreview?.first?.captureId == id) dismissPersonPicker()
        if (!restored && waitingSelection?.first?.captureId == id) waitingSelection = null
        operation = "기기에서 삭제 중"
        notice = null
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (restored) motionRepository.deleteRestored(id) else repository.deleteCapture(id)
                }
                notice = "내 영상에서 삭제했습니다"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { notice = "삭제를 완료하지 못했습니다. ${e.message.orEmpty()}" }
            finally { operation = null; refresh() }
        }
    }

    fun recover(id: String) = perform("원본·촬영 정보 확인 중") { repository.recover(id); "저장 정보를 복구했습니다" }

    fun export(id: String, uri: Uri) = perform("원본 ZIP 내보내는 중") {
        getApplication<Application>().contentResolver.openOutputStream(uri, "w").use { output ->
            checkNotNull(output) { "내보낼 파일을 열 수 없습니다" }
            repository.store.export(id, output)
        }
        "원본 영상과 manifest.json을 ZIP으로 내보냈습니다"
    }

    fun upload(id: String) = sync("아바타 동작 데이터 전송 중") {
        val client = MotionSyncClient(serverUrl, bearerToken)
        withContext(Dispatchers.IO) { client.upload(motionRepository.transfer(repository.store.read(id))) }
        notice = "서버에 아바타 동작을 저장했습니다"
    }

    fun listRemote() = sync("서버 아바타 확인 중") {
        val client = MotionSyncClient(serverUrl, bearerToken)
        remoteMotions = withContext(Dispatchers.IO) { client.list() }
        notice = "서버 아바타 ${remoteMotions.size}개"
    }

    fun download(id: String) = sync("아바타 동작 데이터 복원 중") {
        val client = MotionSyncClient(serverUrl, bearerToken)
        val source = withContext(Dispatchers.IO) { motionRepository.download(client, id) }
        motionTarget = MotionPreviewTarget(source, null)
    }

    fun showRestored(id: String) = sync("아바타 여는 중") {
        motionTarget = MotionPreviewTarget(withContext(Dispatchers.IO) { motionRepository.openRestored(id) }, null)
    }

    fun cancelSync() { syncJob?.cancel() }

    private fun sync(label: String, block: suspend () -> Unit) {
        if (operation != null) return
        syncWorking = true
        operation = label
        notice = null
        syncJob = viewModelScope.launch {
            try { block() }
            catch (e: CancellationException) { notice = "동기화를 취소했습니다"; throw e }
            catch (e: Exception) { notice = "동기화 실패: ${e.message}" }
            finally {
                syncWorking = false
                operation = null
                syncJob = null
                refresh()
            }
        }
    }

    private fun perform(status: String, block: () -> String) {
        if (operation != null) return
        operation = status
        notice = null
        viewModelScope.launch {
            runCatching { withContext(Dispatchers.IO) { block() } }
                .onSuccess { notice = it }
                .onFailure { notice = "실패: ${it.message}. 기기의 원본은 보존됩니다." }
            operation = null
            refresh()
        }
    }
}
