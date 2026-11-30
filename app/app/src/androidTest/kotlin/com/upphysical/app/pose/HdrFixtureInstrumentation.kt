package com.upphysical.app.pose

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.datasource.DataSpec
import com.upphysical.capture.Activity as CapturedActivity
import com.upphysical.capture.CaptureDevice
import com.upphysical.capture.CaptureManifest
import com.upphysical.capture.CaptureTiming
import com.upphysical.capture.VideoInfo
import com.upphysical.capture.sha256
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.math.abs

/** Test-only runner: exercises the real codec, frame conversion, and local pose model. */
class HdrFixtureInstrumentation : Instrumentation() {
    private var sourcePoseReview = false
    private var playbackLayout: String? = null
    private var maskedRacket: String? = null
    private var publicTennisSample: String? = null
    private var samplePick: String? = null
    private var exportSampleJoints = false
    private var wristPair: String? = null
    private var wristCrossingProbeUs: Long? = null
    private var publishWristPair = false
    private var repairWristPair = false
    private var wristProbe: String? = null
    private var verifyPixels = false
    private var avatarCoverage: String? = null
    private var landingCapture: String? = null
    private var racketTrackCapture: String? = null
    private var autoTennisCapture: String? = null
    private var tennisCapture: String? = null
    private var intakeServe: String? = null
    private var directIntake = false
    private var tennisGolden = false
    private var tennisPositionMs: Long = 0
    private var legProbe: String? = null
    private var renderCapture: String? = null
    private var gridFloorCapture: String? = null
    private var rigStabilityCapture: String? = null
    private var cadenceCapture: String? = null
    private var sampleIssueFrames: String? = null
    private var sampleIssueBitstream: String? = null
    private var sampleSelectionTrace: String? = null
    private var sampleSelectionEndUs = 18_500_000L
    private var sampleRacketRecovery: String? = null
    private var sampleIssueApply: String? = null
    private var samplePublishedRacket: String? = null
    private var racketDetectorDiagnostic = false
    private var racketRecognitionCapture: String? = null
    private var racketRecognitionStartUs = 0L
    private var racketRecognitionEndUs: Long? = null
    private var racketRecognitionRefresh: String? = null
    private var racketRecognitionPublish = false
    private var cadenceVirtual = false
    private var athleteComparison: String? = null
    private var correctedEquipment = false
    private var continuousEquipment = false
    private var renderStartMs: Long = 0
    private var comparisonEndMs: Long? = null
    private var comparisonExpectHeld = false
    private var spotCapture: String? = null
    private var personIntakeAudit: String? = null
    private var personIntakeProbeUs = emptyList<Long>()
    private var personContinuityRepair: String? = null
    private var sensitiveSpot = false
    private var applyCapture: String? = null
    private var auditCapture: String? = null
    private var sceneCapture: String? = null
    private var scenePositionMs: String? = null
    private var deleteProbe: String? = null
    private var receiptStep: String? = null
    private var shareClip = false
    private var deviceFeatureSeed = false
    private var backendSmoke = false
    private var kakaoConfiguredSmoke = false
    private var kakaoConfiguredAuthorize = false
    private var kakaoExpectDefaultOrigin = false
    private var personalRecordsDevice = false
    private var nicknameRecordsDevice = false
    private var nicknameProfileDiagnostic = false
    private var nicknameRadioDiagnostic = false
    private var nicknameHoldDiagnostic = false
    private var localReviewKey: String? = null
    private var analyzeLocalReview = false
    private var reviewedAnchorUs: Long? = null

    override fun onCreate(arguments: Bundle?) {
        sourcePoseReview = arguments?.getString("sourcePoseReview") == "true"
        playbackLayout = arguments?.getString("playbackLayout")
        maskedRacket = arguments?.getString("maskedRacket")
        publicTennisSample = arguments?.getString("publicTennisSample")
        samplePick = arguments?.getString("samplePick")
        exportSampleJoints = arguments?.getString("exportSampleJoints") == "true"
        wristPair = arguments?.getString("wristPair")
        wristCrossingProbeUs = arguments?.getString("wristCrossingProbeUs")?.toLong()
        repairWristPair = arguments?.getString("repairWristPair") == "true"
        publishWristPair = arguments?.getString("publishWristPair") == "true"
        wristProbe = arguments?.getString("wristProbe")
        verifyPixels = arguments?.getString("verifyPixels") == "true"
        avatarCoverage = arguments?.getString("avatarCoverage")
        landingCapture = arguments?.getString("landingCapture")
        racketTrackCapture = arguments?.getString("racketTrackCapture")
        autoTennisCapture = arguments?.getString("autoTennisCapture")
        intakeServe = arguments?.getString("intakeServe")
        directIntake = arguments?.getString("directIntake") == "true"
        tennisCapture = arguments?.getString("tennisCapture")
        tennisGolden = arguments?.getString("tennisGolden") == "true"
        tennisPositionMs = arguments?.getString("tennisPositionMs")?.toLong() ?: 0
        legProbe = arguments?.getString("legProbe")
        renderCapture = arguments?.getString("renderCapture")
        gridFloorCapture = arguments?.getString("gridFloorCapture")
        rigStabilityCapture = arguments?.getString("rigStabilityCapture")
        cadenceCapture = arguments?.getString("cadenceCapture")
        sampleIssueFrames = arguments?.getString("sampleIssueFrames")
        sampleIssueBitstream = arguments?.getString("sampleIssueBitstream")
        sampleSelectionTrace = arguments?.getString("sampleSelectionTrace")
        sampleSelectionEndUs = arguments?.getString("sampleSelectionEndUs")?.toLongOrNull() ?: 18_500_000L
        sampleRacketRecovery = arguments?.getString("sampleRacketRecovery")
        sampleIssueApply = arguments?.getString("sampleIssueApply")
        samplePublishedRacket = arguments?.getString("samplePublishedRacket")
        racketDetectorDiagnostic = arguments?.getString("racketDetectorDiagnostic") == "true"
        racketRecognitionCapture = arguments?.getString("racketRecognitionCapture")
        racketRecognitionStartUs = arguments?.getString("racketRecognitionStartUs")?.toLong() ?: 0L
        racketRecognitionEndUs = arguments?.getString("racketRecognitionEndUs")?.toLong()
        racketRecognitionRefresh = arguments?.getString("racketRecognitionRefresh")
        racketRecognitionPublish = arguments?.getString("racketRecognitionPublish") == "true"
        cadenceVirtual = arguments?.getString("cadenceVirtual") == "true"
        correctedEquipment = arguments?.getString("correctedEquipment") == "true"
        continuousEquipment = arguments?.getString("continuousEquipment") == "true"
        athleteComparison = arguments?.getString("athleteComparison")
        renderStartMs = arguments?.getString("renderStartMs")?.toLong() ?: 0
        comparisonEndMs = arguments?.getString("comparisonEndMs")?.toLong()
        comparisonExpectHeld = arguments?.getString("comparisonExpectHeld") == "true"
        spotCapture = arguments?.getString("spotCapture")
        personIntakeAudit = arguments?.getString("personIntakeAudit")
        personIntakeProbeUs = arguments?.getString("personIntakeProbeUs")?.split(',')?.mapNotNull { it.toLongOrNull() }.orEmpty()
        personContinuityRepair = arguments?.getString("personContinuityRepair")
        sensitiveSpot = arguments?.getString("spotProbe") == "sensitive"
        applyCapture = arguments?.getString("applyImprovementCapture")
        auditCapture = arguments?.getString("auditCapture")
        sceneCapture = arguments?.getString("sceneCapture")
        scenePositionMs = arguments?.getString("scenePositionMs")
        deleteProbe = arguments?.getString("libraryDeleteProbe")
        receiptStep = arguments?.getString("receipt")
        shareClip = arguments?.getString("shareClip") == "true"
        deviceFeatureSeed = arguments?.getString("deviceFeatureSeed") == "true"
        backendSmoke = arguments?.getString("backendSmoke") == "true"
        kakaoConfiguredSmoke = arguments?.getString("kakaoConfiguredSmoke") == "true"
        kakaoConfiguredAuthorize = arguments?.getString("kakaoConfiguredAuthorize") == "true"
        kakaoExpectDefaultOrigin = arguments?.getString("kakaoExpectDefaultOrigin") == "true"
        personalRecordsDevice = arguments?.getString("personalRecordsDevice") == "true"
        nicknameRecordsDevice = arguments?.getString("nicknameRecordsDevice") == "true"
        nicknameProfileDiagnostic = arguments?.getString("nicknameProfileDiagnostic") == "true"
        nicknameRadioDiagnostic = arguments?.getString("nicknameRadioDiagnostic") == "true"
        nicknameHoldDiagnostic = arguments?.getString("nicknameHoldDiagnostic") == "true"
        localReviewKey = arguments?.getString("localReviewSample")
        analyzeLocalReview = arguments?.getString("analyzeLocalReview") == "true"
        reviewedAnchorUs = arguments?.getString("reviewedAnchorUs")?.toLong()
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        localReviewKey?.let { key ->
            val result = runCatching { runBlocking {
                withSampleAnalysisWakeLock(targetContext) {
                    localReviewSample(targetContext, key, analyzeLocalReview, reviewedAnchorUs)
                }
            } }
            finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("localReviewSample", result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        if (sourcePoseReview) {
            val result = runCatching { runBlocking { com.upphysical.app.motionviewer.verifySourcePoseReview(targetContext) } }
            finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("sourcePoseReview", result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        if (nicknameRecordsDevice || nicknameProfileDiagnostic || nicknameRadioDiagnostic || nicknameHoldDiagnostic) {
            val result = try { runBlocking { com.upphysical.app.deviceqa.verifyNicknameRecordsDevice(this@HdrFixtureInstrumentation,nicknameProfileDiagnostic,nicknameRadioDiagnostic,nicknameHoldDiagnostic) } }
                catch (e: Exception) { "FAIL nicknameRecordsDevice type=${e.javaClass.simpleName}" }
            finish(if (result.startsWith("PASS ")) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply { putString("summary", result) })
            return
        }
        if (personalRecordsDevice) {
            val summary = runCatching { runBlocking { com.upphysical.app.deviceqa.verifyPersonalRecordsDevice(this@HdrFixtureInstrumentation) } }
                .getOrElse { "FAIL phase=RUNNER type=${it.javaClass.simpleName}" }
            finish(if(summary.startsWith("PASS "))Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply{putString("personalRecordsDevice",summary)})
            return
        }
        if (kakaoConfiguredSmoke || kakaoConfiguredAuthorize) {
            val summary = runCatching { runBlocking { com.upphysical.app.deviceqa.verifyKakaoConfiguredSmoke(this@HdrFixtureInstrumentation,kakaoConfiguredAuthorize,kakaoExpectDefaultOrigin) } }
                .getOrElse { "FAIL phase=RUNNER type=${it.javaClass.simpleName}" }
            finish(if (summary.startsWith("PASS ")) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString(if(kakaoConfiguredAuthorize)"kakaoConfiguredAuthorize" else "kakaoConfiguredSmoke", summary) })
            return
        }
        if (backendSmoke) {
            val summary = runCatching { runBlocking { com.upphysical.app.deviceqa.verifyDeviceBackendSmoke(this@HdrFixtureInstrumentation) } }
                .getOrElse { "FAIL backendSmoke ${it.javaClass.simpleName}" }
            finish(if (summary.startsWith("PASS ")) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("backendSmoke", summary) })
            return
        }
        if (deviceFeatureSeed) {
            val outcome = runCatching { runBlocking { seedDeviceFeatures(context, targetContext) } }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("deviceFeatureSeed", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        if (shareClip) {
            val outcome = runCatching { runBlocking { com.upphysical.app.share.verifyShareClipFixture(this@HdrFixtureInstrumentation) } }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("shareClip", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        rigStabilityCapture?.let { id ->
            val result=runCatching { com.upphysical.app.motionviewer.profileRigStability(targetContext,id) }
            finish(if(result.isSuccess)Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("rigStabilityCapture",result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        racketRecognitionRefresh?.let { id ->
            val result = runCatching { runBlocking {
                withSampleAnalysisWakeLock(targetContext) { refreshSampleRacketRecognition(targetContext, id, racketRecognitionPublish) }
            } }
            finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("racketRecognitionRefresh", result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        racketRecognitionCapture?.let { id ->
            val result = runCatching { runBlocking {
                withSampleAnalysisWakeLock(targetContext) {
                    evaluateRacketRecognition(targetContext, id, racketRecognitionStartUs, racketRecognitionEndUs)
                }
            } }
            finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("racketRecognition", result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        if (racketDetectorDiagnostic) {
            val result = runCatching { runBlocking {
                withSampleAnalysisWakeLock(targetContext) { diagnoseRacketDetector(targetContext) }
            } }
            finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("racketDetectorDiagnostic", result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        samplePublishedRacket?.let { id ->
            val result = runCatching { runBlocking {
                withSampleAnalysisWakeLock(targetContext) { measurePublishedSampleRacket(targetContext, id) }
            } }
            finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("samplePublishedRacket", result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        sampleIssueApply?.let { id ->
            val result = runCatching { runBlocking {
                withSampleAnalysisWakeLock(targetContext) { applySampleIssueRepair(targetContext, id) }
            } }
            finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("sampleIssueApply", result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        sampleRacketRecovery?.let { id ->
            val result = runCatching { runBlocking {
                withSampleAnalysisWakeLock(targetContext) { extractSampleRacketRecovery(targetContext, id) }
            } }
            finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("sampleRacketRecovery", result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        sampleSelectionTrace?.let { id ->
            val result = runCatching { runBlocking {
                withSampleAnalysisWakeLock(targetContext) { traceSampleSelection(targetContext, id, sampleSelectionEndUs) }
            } }
            finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("sampleSelectionTrace", result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        sampleIssueBitstream?.let { id ->
            val result = runCatching { runBlocking { exportSampleBitstream(targetContext, id) } }
            finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("sampleIssueBitstream", result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        sampleIssueFrames?.let { id ->
            val result = runCatching { runBlocking { exportSampleIssueFrames(targetContext, id) } }
            finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("sampleIssueFrames", result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        cadenceCapture?.let { id ->
            val result = runCatching { runBlocking {
                com.upphysical.app.motionviewer.verifyPlaybackCadence(this@HdrFixtureInstrumentation, id, cadenceVirtual)
            } }
            finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("playbackCadence", result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        gridFloorCapture?.let { id ->
            val result=runCatching { com.upphysical.app.motionviewer.renderGridFloorFixture(targetContext,id) }
            finish(if(result.isSuccess)Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("gridFloorCapture",result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        athleteComparison?.let { id ->
            val result = runCatching {
                com.upphysical.app.motionviewer.renderAthleteComparison(
                    targetContext, id, correctedEquipment, continuousEquipment = continuousEquipment,
                    startMs = renderStartMs, endMs = comparisonEndMs, expectHeld = comparisonExpectHeld,
                )
            }
            finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("athleteComparison", result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        if (playbackLayout in setOf("true", "virtual", "virtual-tennis")) {
            val outcome = runCatching { runBlocking {
                com.upphysical.app.motionviewer.verifyPlaybackLayout(
                    this@HdrFixtureInstrumentation, virtual = playbackLayout != "true",
                    estimatedRacket = playbackLayout == "virtual-tennis",
                )
            } }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("playbackLayout", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        maskedRacket?.let { sha ->
            val result = runCatching { runBlocking { measureMaskedRacket(targetContext, sha) } }
            finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("maskedRacket", result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        publicTennisSample?.let { sha ->
            val outcome = runCatching { runBlocking {
                withSampleAnalysisWakeLock(targetContext) { measurePublicTennisSample(targetContext, sha, samplePick, exportSampleJoints) }
            } }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("publicTennisSample", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        wristPair?.let { id ->
            val outcome = runCatching { runBlocking {
                compareWristTracking(targetContext, id, publishWristPair, repairWristPair, wristCrossingProbeUs)
            } }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("wristPair", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        wristProbe?.let { id ->
            val outcome = runCatching { runBlocking { probeWristVisibility(targetContext, id) } }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("wristProbe", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        avatarCoverage?.let { id ->
            val outcome = runCatching {
                val manifest = com.upphysical.app.capture.CaptureRepository(targetContext).store.read(id)
                val source = checkNotNull(LocalMotionRepository(targetContext).openSaved(manifest))
                val counts = com.upphysical.app.motionviewer.measureAvatarCoverage(source)
                check(counts.total > 0) { "저장된 프레임이 없습니다" }
                val json = com.upphysical.motion.MotionJson.encodeToString(
                    com.upphysical.app.motionviewer.AvatarCoverage.serializer(), counts)
                if (verifyPixels) "$json ${com.upphysical.app.motionviewer.visibleAvatarFrames(source)}" else json
            }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("avatarCoverage", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        if (directIntake || intakeServe != null) {
            val outcome = runCatching { runBlocking { verifyDirectIntake(this@HdrFixtureInstrumentation, intakeServe) } }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("directIntake", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        landingCapture?.let { id ->
            val outcome = runCatching { runBlocking { com.upphysical.app.motionviewer.verifyAthleteLanding(targetContext, id) } }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("landing", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        racketTrackCapture?.let { id ->
            val result = runCatching { runBlocking { probeAutomaticRacketTrack(targetContext, id) } }
            finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("racketTrack", result.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        autoTennisCapture?.let { id ->
            val outcome = runCatching { runBlocking { probeAutomaticTennis(targetContext, id, tennisGolden) } }
            val report = Bundle().apply { putString("automaticTennis", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
            return
        }
        deleteProbe?.let { mode ->
            val outcome = runCatching { runBlocking { verifyLibraryDeletion(context, targetContext, seedOnly = mode == "seed") } }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("libraryDeleteProbe", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        tennisCapture?.let { id ->
            val outcome = runCatching { runBlocking { probeTennisEquipment(targetContext, id, tennisPositionMs, tennisGolden) } }
            val report = Bundle().apply { putString("tennis", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
            return
        }
        legProbe?.let { id ->
            val outcome = runCatching { runBlocking { probeLegVisibility(targetContext, id) } }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("legProbe", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        renderCapture?.let { id ->
            val outcome = runCatching { com.upphysical.app.motionviewer.renderPlaybackFixture(targetContext, id, renderStartMs) }
            val report = Bundle().apply { putString("avatarRendering", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
            return
        }
        personIntakeAudit?.let { id ->
            val outcome = runCatching { runBlocking {
                withSampleAnalysisWakeLock(targetContext) { auditPersonIntake(targetContext, id, personIntakeProbeUs) }
            } }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("personIntakeAudit", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        personContinuityRepair?.let { id ->
            val outcome = runCatching { runBlocking {
                withSampleAnalysisWakeLock(targetContext) { repairPersonContinuity(targetContext, id) }
            } }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("personContinuityRepair", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) })
            return
        }
        spotCapture?.let { id ->
            val outcome = runCatching { runBlocking { spotCheckPickerFrames(targetContext, id, sensitiveSpot) } }
            val report = Bundle().apply { putString("pickerSpotCheck", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
            return
        }
        applyCapture?.let { id ->
            val outcome = runCatching { runBlocking { applyVerifiedImprovement(targetContext, id) } }
            val report = Bundle().apply { putString("pairedResult", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
            return
        }
        auditCapture?.let { id ->
            val outcome = runCatching { runBlocking { auditPublishedSelection(targetContext, id) } }
            val report = Bundle().apply { putString("selectionAudit", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
            return
        }
        sceneCapture?.let { captureId ->
            val outcome = runCatching {
                runBlocking { verifySceneSelection(targetContext, captureId, requireNotNull(scenePositionMs).toLong()) }
            }
            val result = Bundle().apply { putString("sceneSelection", outcome.getOrElse { "FAIL: ${it.stackTraceToString()}" }) }
            finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
            return
        }
        val step = receiptStep
        val outcome = runCatching {
            if (step == null) runBlocking { decodeBars() } else checkAnalysisReceipt(targetContext, step)
        }
        val result = Bundle().apply {
            putString(if (step == null) "hdrFixture" else "analysisReceipt", outcome.fold({ "PASS" }, { "FAIL: ${it.stackTraceToString()}" }))
        }
        finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
    }

    private suspend fun decodeBars() {
        val source = File.createTempFile("hdr-fixture-", ".mp4", targetContext.cacheDir)
        try {
            context.assets.open("hevc-main10-pq.mp4").use { input ->
                source.outputStream().use { output -> input.copyTo(output) }
            }
            val hash = sha256(source.inputStream())
            val manifest = CaptureManifest(
                captureId = UUID.randomUUID().toString(),
                sessionId = UUID.randomUUID().toString(),
                activity = CapturedActivity("test", "bars"),
                cameraView = "front",
                source = "import",
                device = CaptureDevice(UUID.randomUUID().toString(), "fixture", "fixture"),
                createdAt = Instant.EPOCH.toString(),
                timing = CaptureTiming(),
                video = VideoInfo("video.mp4", "video/mp4", source.length(), hash, 1000, 160, 96, 0, 12.0),
            )
            checkConversionModes(source, manifest)
            val ticks = mutableListOf<Float>()
            val failure = runCatching {
                VideoPoseExtractor(targetContext).extract(source, manifest,
                    onChunk = { error("A color pattern must not yield a completed avatar") },
                    onProgress = { ticks += it })
            }.exceptionOrNull()
            check(failure is IllegalArgumentException && failure.message == "영상에서 한 사람의 자세를 확인하지 못했습니다") {
                "Expected the no-person result after decoding every frame; received ${failure?.stackTraceToString()}"
            }
            // A decoder can be retried before its first chunk is published. Every attempt starts at zero.
            val finalAttempt = ticks.drop(ticks.indexOfLast { it == 0f }.coerceAtLeast(0))
            check(finalAttempt.size == 12 && finalAttempt.indices.all { abs(finalAttempt[it] - it / 12f) < 0.001f }) {
                "Expected all 12 source PTS in presentation order, received $ticks"
            }
            check(sha256(source.inputStream()) == hash) { "Source bytes changed during processing" }
        } finally {
            source.delete()
        }
    }

    private suspend fun checkConversionModes(source: File, manifest: CaptureManifest) {
        val converter = LocalVideoConversion(targetContext)
        val selected = Uri.fromFile(source)
        val bounded = localMediaDataSource(targetContext, selected).createDataSource()
        try {
            listOf(Uri.parse("https://example.invalid/stream"), Uri.fromFile(source.parentFile!!)).forEach { other ->
                val denied = runCatching { bounded.open(DataSpec(other)) }.exceptionOrNull()
                check(denied is java.io.IOException && denied.message == "선택한 영상 외부의 데이터는 읽을 수 없습니다")
            }
        } finally { bounded.close() }
        for (transcode in listOf(false, true)) {
            val stages = mutableListOf<String>()
            val temporary = converter.withConvertedVideo(selected, transcode, manifest.video.height, onStage = stages::add) { converted ->
                check(converted != selected)
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(targetContext, converted, null)
                    check(extractor.trackCount == 1)
                    val format = extractor.getTrackFormat(0)
                    check(format.getString(MediaFormat.KEY_MIME) == if (transcode) "video/avc" else "video/hevc")
                    if (transcode) check(format.integerOrNull(MediaFormat.KEY_COLOR_TRANSFER) !in
                        listOf(MediaFormat.COLOR_TRANSFER_ST2084, MediaFormat.COLOR_TRANSFER_HLG))
                } finally { extractor.release() }
                // Actual decoded output (the fixture contains reordered B frames).
                val frames = mutableListOf<Long>()
                VideoPoseExtractor(targetContext).extract(converted, manifest, MotionRange(150_000, 600_000),
                    resumeAfterUs = 20_000, onChunk = { frames += it.frames.map { frame -> frame.timestampUs } },
                    onProgress = {})
                val expected = listOf(100_000L, 183_333L, 266_667L, 350_000L, 433_333L)
                check(frames.size == expected.size && expected.indices.all { abs(expected[it] - frames[it]) <= 100 }) {
                    "Clip or resume shifted frame times: $frames"
                }
                File(checkNotNull(converted.path))
            }
            check(stages.isNotEmpty() && !temporary.exists()) { "Temporary conversion file survived success" }
        }
        // Ensure a suspended consumer releases the converted video when analysis is cancelled.
        coroutineScope {
            val reading = CompletableDeferred<File>()
            val job = launch {
                converter.withConvertedVideo(selected, false, manifest.video.height, onStage = {}) { converted ->
                    reading.complete(File(checkNotNull(converted.path)))
                    awaitCancellation()
                }
            }
            val temporary = reading.await()
            check(temporary.isFile)
            job.cancelAndJoin()
            check(!temporary.exists()) { "Temporary conversion file survived cancellation" }
        }
    }
}
