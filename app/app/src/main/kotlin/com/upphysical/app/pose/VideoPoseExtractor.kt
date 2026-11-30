package com.upphysical.app.pose

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.net.Uri
import android.media.MediaFormat
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarkerResult
import com.upphysical.capture.CaptureManifest
import com.upphysical.capture.sha256
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionPreview
import com.upphysical.motion.MAX_MOTION_CHUNK_FRAMES
import com.upphysical.motion.MAX_POSE_ANALYSIS_FPS
import com.upphysical.motion.validate
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val POSE_MODEL_ASSET = "models/pose_landmarker_full.task"
internal const val HEAVY_POSE_ASSET = "models/pose_landmarker_heavy.task"
private const val HEAVY_POSE_SHA256 = "64437af838a65d18e5ba7a0d39b465540069bc8aae8308de3e318aad31fcbc7b"
internal const val POSE_MODEL_SHA256 = "5134a3aad27a58b93da0088d431f366da362b44e3ccfbe3462b3827a839011b1"
internal const val LEGACY_POSE_MODEL_ID = "mediapipe_full_v1_tasks1.2.2_yuv8-rgb640-pts60-v1"
internal const val PREVIOUS_POSE_MODEL_ID = "mediapipe_full_v1_tasks1.2.2_yuv8-rgb640-pts60-chunked-v2"
internal const val FIRST_SELECTED_POSE_MODEL_ID = "mediapipe_full_v1_tasks1.2.2_yuv-sdr640-pts60-selected-v1"
internal const val PREVIOUS_SELECTED_POSE_MODEL_ID = "mediapipe_full_v1_tasks1.2.2_yuv-sdr640-pts60-selected-v2"
internal const val TORSO_SELECTED_POSE_MODEL_ID = "mediapipe_full_v1_tasks1.2.2_yuv-sdr640-pts60-selected-v3"
internal const val RECOVERY_SELECTED_POSE_MODEL_ID = "mediapipe_full_v1_tasks1.2.2_yuv-sdr640-pts60-selected-v4"
internal const val FOCUSED_SELECTED_POSE_MODEL_ID = "mediapipe_full_v1_tasks1.2.2_yuv-sdr640-pts60-selected-v5"
internal const val ARM_REFINED_SELECTED_POSE_MODEL_ID = "mediapipe_full-heavy1_tasks1.2.2_yuv-sdr640-pts60-selected-v6"
internal const val NESTED_SELECTED_POSE_MODEL_ID = "mediapipe_full-heavy1_tasks1.2.2_yuv-sdr640-pts60-selected-v7"
internal const val CONTINUITY_SELECTED_POSE_MODEL_ID = "mediapipe_full-heavy1_tasks1.2.2_yuv-sdr640-pts60-selected-v8"
internal const val BRACKETED_SELECTED_POSE_MODEL_ID = "mediapipe_full-heavy1_tasks1.2.2_yuv-sdr640-pts60-selected-v9"
internal const val DISTANT_SELECTED_POSE_MODEL_ID = "mediapipe_full-heavy1_tasks1.2.2_yuv-sdr640-pts60-selected-v10"
internal const val UPRIGHT_SELECTED_POSE_MODEL_ID = "mediapipe_full-heavy1_tasks1.2.2_yuv-sdr640-pts60-selected-v11"
internal const val PREVIOUS_SELECTED_TRACKER_ID = "mediapipe_full-heavy1_tasks1.2.2_yuv-sdr640-pts60-selected-v12"
internal const val REENTRY_SELECTED_TRACKER_ID = "mediapipe_full-heavy1_tasks1.2.2_yuv-sdr640-pts60-selected-v13"
internal const val OCCLUDED_SELECTED_TRACKER_ID = "mediapipe_full-heavy1_tasks1.2.2_yuv-sdr640-pts60-selected-v14"
internal const val UPPER_BODY_SELECTED_TRACKER_ID = "mediapipe_full-heavy1_tasks1.2.2_yuv-sdr640-pts60-selected-v15"
internal const val PREVIOUS_SELECTED_POSE_PIPELINE_ID = "mediapipe_full-heavy1_tasks1.2.2_yuv-sdr640-pts60-selected-v16"
internal const val PREVIOUS_AUTO_POSE_PIPELINE_ID = "mediapipe_full_v1_tasks1.2.2_yuv-sdr640-pts60-chunked-v3"
internal const val SELECTED_POSE_MODEL_ID = "mediapipe_full-heavy1_tasks1.2.2_yuv-adaptive-pts240-selected-v17"
internal const val POSE_MODEL_ID = "mediapipe_full_v1_tasks1.2.2_yuv-adaptive-pts240-chunked-v4"

// Android replaces the process when the APK changes; the bundled model is immutable within one run.
private var poseModelVerified = false

@Synchronized
internal fun verifyBundledPoseModel(context: Context) {
    if (poseModelVerified) return
    require(sha256(context.assets.open(POSE_MODEL_ASSET)) == POSE_MODEL_SHA256) { "내장 자세 모델의 체크섬이 일치하지 않습니다" }
    require(sha256(context.assets.open(HEAVY_POSE_ASSET)) == HEAVY_POSE_SHA256) { "내장 관절 정밀 모델의 체크섬이 일치하지 않습니다" }
    poseModelVerified = true
}

/** CPU-only local extraction. Original bytes and original collection manifests are never changed. */
internal class VideoPoseExtractor(private val context: Context, private val trace: MatchTrace? = null, private val profile: PoseTiming? = null) {
    // Kept for local test fixtures. Production URI integrity is verified by LocalMotionRepository.
    suspend fun extract(source: File, manifest: CaptureManifest, onChunk: suspend (MotionPreview) -> Unit,
        onProgress: suspend (Float) -> Unit): Long =
        extract(Uri.fromFile(source), manifest, MotionRange(), null, onChunk, onProgress = onProgress)

    suspend fun extract(source: Uri, manifest: CaptureManifest, range: MotionRange, resumeAfterUs: Long?,
        onChunk: suspend (MotionPreview) -> Unit, onStage: suspend (String) -> Unit = {},
        onProgress: suspend (Float) -> Unit): Long {
        return extract(source, manifest, range, resumeAfterUs, null, null,
            onChunk = { chunk, _ -> onChunk(chunk) }, onStage = onStage, onProgress = onProgress)
    }

    suspend fun extract(source: Uri, manifest: CaptureManifest, range: MotionRange, resumeAfterUs: Long?,
        target: PersonTarget?, resumeState: TrackerCheckpoint?, reversePrefix: ReversePrefix? = null, onChunk: suspend (MotionPreview, TrackerCheckpoint?) -> Unit,
        onStage: suspend (String) -> Unit, onProgress: suspend (Float) -> Unit): Long {
        val sourceDuration = checkedDurationUs(manifest.video.durationMs)
        range.validateFor(sourceDuration)
        require(target == null || target.anchorUs in range.startUs until (range.endUs ?: sourceDuration))
        require(target == null || target.anchorUs == range.startUs || reversePrefix != null)
        require(target == null || resumeAfterUs == null || resumeState != null)
        require(source.scheme == "file" || source.scheme == "content") { "기기에 있는 영상을 선택해 주세요" }
        verifyBundledPoseModel(context)
        var checkpoint = resumeAfterUs
        var trackerCheckpoint = resumeState
        suspend fun attempt(uri: Uri, converted: Boolean): Long {
            currentCoroutineContext().ensureActive()
            onStage("폰에서 3D 아바타 만드는 중")
            val probe = MediaExtractor()
            val options = try {
                openSource(probe, uri)
                decoderOptions(probe.getTrackFormat(videoTrack(probe)))
            } finally { probe.release() }
            var failure: Exception? = null
            val stoppedDecoders = mutableSetOf<String>()
            for (option in options) {
                if (option.name in stoppedDecoders) continue
                currentCoroutineContext().ensureActive()
                try {
                    return decode(option, uri, manifest, range, checkpoint, target, trackerCheckpoint, converted, reversePrefix, { chunk, state ->
                        onChunk(chunk, state)
                        trackerCheckpoint = state
                        checkpoint = chunk.frames.last().timestampUs
                    }, onStage, onProgress)
                } catch (error: ContainerAccessException) {
                    throw error
                } catch (error: DecoderStateException) {
                    android.util.Log.w("UpPhysicalDecode", "${option.name} stopped in ${error.operation}")
                    // Once the original raw-output codec dies, let Surface-based conversion
                    // handle it. For converted input still try a different installed decoder.
                    if (!converted) throw error
                    stoppedDecoders += option.name
                    failure = error
                } catch (error: FrameAccessException) {
                    failure = error
                } catch (error: MediaCodec.CodecException) {
                    failure = error
                }
            }
            throw FrameAccessException("이 기기의 디코더에서 영상 프레임을 열 수 없습니다", failure)
        }
        val converter = LocalVideoConversion(context)
        try {
            return attempt(source, converted = false)
        } catch (error: ContainerAccessException) {
            // Different demuxer: preserve compressed samples when codec/container permit it.
            try {
                return converter.withConvertedVideo(source, false, manifest.video.height, manifest.video.rotationDegrees, onStage) { attempt(it, true) }
            } catch (_: FrameAccessException) {
                // The next attempt changes codec/output format as well as the container.
            }
        } catch (_: FrameAccessException) {
            // Samples parsed correctly. Repackaging alone would yield the same opaque frames.
        }
        return try {
            android.util.Log.i("UpPhysicalDecode", "Starting on-device SDR compatibility conversion")
            converter.withConvertedVideo(source, true, manifest.video.height, manifest.video.rotationDegrees, onStage) { attempt(it, true) }
        } catch (error: FrameAccessException) {
            throw IllegalArgumentException("기기에서 이 영상 형식을 변환할 수 없습니다. 다른 원본 또는 SDR MP4 복사본을 선택해 주세요", error)
        }
    }

    private fun openSource(extractor: MediaExtractor, source: Uri) {
        try {
            extractor.setDataSource(context, source, null)
        } catch (e: java.io.IOException) {
            throw ContainerAccessException(e)
        } catch (e: IllegalArgumentException) {
            throw ContainerAccessException(e)
        }
    }

    private fun videoTrack(extractor: MediaExtractor) = (0 until extractor.trackCount).firstOrNull {
        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
    } ?: throw ContainerAccessException()

    private suspend fun decode(option: DecoderOption, source: Uri, manifest: CaptureManifest,
        range: MotionRange, resumeAfterUs: Long?, target: PersonTarget?, resumeState: TrackerCheckpoint?,
        converted: Boolean, reversePrefix: ReversePrefix?, onChunk: suspend (MotionPreview, TrackerCheckpoint?) -> Unit,
        onStage: suspend (String) -> Unit, onProgress: suspend (Float) -> Unit): Long {
        val duration = (range.endUs ?: checkedDurationUs(manifest.video.durationMs)) - range.startUs
        val anchor = target?.anchorUs ?: range.startUs
        val offset = anchor - range.startUs
        var latest = resumeAfterUs
        var detected = false
        suspend fun publish(frames: List<MotionFrame>, state: TrackerCheckpoint?, clipDuration: Long) {
            currentCoroutineContext().ensureActive()
            val chunk = MotionPreview(captureId = manifest.captureId, sourceSha256 = manifest.video.sha256,
                modelId = if (target == null) POSE_MODEL_ID else SELECTED_POSE_MODEL_ID, modelSha256 = POSE_MODEL_SHA256,
                durationUs = maxOf(clipDuration, Math.addExact(frames.last().timestampUs, 1)), frames = frames,
                maxAnalysisFps = MAX_POSE_ANALYSIS_FPS)
            chunk.validate(requireDetectedPose = false)
            profile.time(PoseStage.CHUNK) { onChunk(chunk, state) }
            latest = frames.last().timestampUs
        }
        if (target != null && offset > 0 && (resumeAfterUs ?: -1L) < offset) {
            val prefix = checkNotNull(reversePrefix)
            onStage("선택 시점 이전 동작 추적 중")
            prefix.collect(range.startUs, target, scan = { window ->
                val observations = mutableListOf<CandidateFrame>()
                FocusedPoseDetector(context, profile).use { focused ->
                    scan(option, source, manifest, window, null, true, converted) { sourceUs, bitmap, result, _, detail ->
                        val local = if (target.needsDistantCrop() && target.anchorUs-sourceUs in 0..1_200_000L)
                            focused.observeSelectedDistant(detail(),target,sourceUs,sourceUs,torsoOnly=target.needsTorsoOnlyCrop())?.takeIf {
                                matchesDistantCrop(target,target,it.target)
                            } else null
                        if (local != null && !target.needsTorsoOnlyCrop()) {
                            observations += CandidateFrame(sourceUs,listOf(local),result.landmarks().size)
                            return@scan
                        }
                        val people = indexedPersonTargets(result, bitmap, sourceUs).map { (index, description) ->
                            val raw = motionFrame(result, index, sourceUs)
                            val improved = if (result.landmarks().size == 1) focused.refineMeasuredArms(detail, description, raw) else raw
                            PoseObservation(description, raw, improved.takeUnless { it === raw })
                        }
                        val rawCount = result.landmarks().size
                        // Reverse matching happens after decoding the window. Collect the independent
                        // observation while these pixels are available, then verify it during matching.
                        val nested = if (rawCount == 2) nestedPosePair(people.map { it.target }, minimumContainment = .85f)
                            else null
                        val duplicateView = nested?.let { (larger, _) -> focused.observe(bitmap, larger, sourceUs, sourceUs) }
                        observations += CandidateFrame(sourceUs, people, rawCount, duplicateView,focusedTorso=local)
                    }
                }
                observations
            }, onProgress = { processed -> onProgress((processed.toDouble() / duration).toFloat().coerceIn(0f, 1f)) })
            prefix.emit(range.startUs, anchor, resumeAfterUs) { frames ->
                detected = detected || frames.any { it.landmarks != null }
                publish(frames, TrackerCheckpoint(target), duration)
            }
            onStage("선택 시점 이후 동작 추적 중")
        }
        val forward = MotionRange(anchor, range.endUs)
        // The last reverse sample also constrains spacing across the selection boundary.
        // Its timestamp relative to the forward range may be negative.
        val after = latest?.minus(offset)
        val tracker = target?.let { PersonTracker(it, resumeState.takeIf { after != null && after >= 0L }) }
        val torsoOnly = target?.needsTorsoOnlyCrop() == true
        val frames = ArrayList<MotionFrame>(MAX_MOTION_CHUNK_FRAMES)
        var lastUpright: PoseObservation? = null
        var lastUpsideDownUs: Long? = null
        var frameCheckpoint: TrackerCheckpoint? = null
        val bracket = tracker?.let {
            BracketedPoseRecovery(it.state,occludedTorso=torsoOnly) { sourceUs -> trace?.bracketedRecovery(sourceUs) }
        }
        suspend fun collect(ready: List<PoseBracketFrame>, clipDuration: Long) {
            for (sample in ready) {
                frames += sample.frame
                frameCheckpoint = sample.checkpoint
                detected = detected || sample.frame.landmarks != null
                if (frames.size == MAX_MOTION_CHUNK_FRAMES) {
                    publish(frames.toList(), frameCheckpoint, clipDuration)
                    frames.clear()
                }
            }
        }
        val focused = FocusedPoseDetector(context, profile)
        val forwardDuration = focused.use {
            scan(option, source, manifest, forward, after, target != null, converted) { sourceUs, bitmap, result, sectionDuration, detail ->
                val clipUs = sourceUs - range.startUs
                var accepted: PoseObservation? = null
                var held: PoseObservation? = null
                var heldDistant: PoseObservation? = null
                val frame = if (tracker == null) {
                    require(result.landmarks().size <= 1 && result.worldLandmarks().size <= 1) {
                        "여러 사람이 감지되었습니다. 분석할 사람을 선택해 주세요"
                    }
                    motionFrame(result, 0, clipUs)
                } else {
                    val beforeFocus = tracker.state
                    val local = tracker.distantCropAnchor(sourceUs)?.takeUnless { torsoOnly }?.let { prior ->
                        focused.observeSelectedDistant(detail(),prior,sourceUs,clipUs)?.takeIf {
                            tracker.confirmDistantCrop(sourceUs,it)
                        }
                    }
                    if (local != null) {
                        accepted = local
                        trace?.focusedRecovery(sourceUs,result.landmarks().size)
                        trace?.frame(false,sourceUs,result.landmarks().size,listOf(local.target),0,beforeFocus)
                        local.pose
                    } else {
                        val candidates = indexedPersonTargets(result, bitmap, sourceUs)
                        val descriptions = candidates.map { it.value }
                        val poses = candidates.map { motionFrame(result, it.index, clipUs) }
                        val before = tracker.state
                        val selected = tracker.choose(sourceUs, descriptions, poses.map { it.imageLandmarks })
                        val elapsed = sourceUs - before.lastSeen.anchorUs
                        val pairAnchor = if (result.landmarks().size == 2) tracker.focusedPairAnchor(sourceUs, descriptions) else null
                        val duplicate = result.landmarks().size == 2 && tracker.state.ambiguous &&
                            (pairAnchor != null ||
                                !before.ambiguous && elapsed in 1..50_000 && coincidentBoxes(descriptions))
                        val nestedMiss = before.nestedDuplicateUs != null && tracker.state.nestedDuplicateUs != null &&
                            tracker.state.recoveryCandidate?.anchorUs != sourceUs
                        val soloMiss = !before.ambiguous && !tracker.state.ambiguous && result.landmarks().size <= 1 &&
                            elapsed in 1..120_000
                        val refinement = if (selected != null && result.landmarks().size == 2)
                            tracker.focusedRefinementAnchor(sourceUs) else null
                        val reference = lastUpright
                        val estimate = selected?.let(poses::getOrNull) ?: poses.singleOrNull()
                        val inverted = estimate?.let(::upsideDownEstimate) == true
                        if (inverted) lastUpsideDownUs = sourceUs
                        val inversionGap = selected == null && lastUpsideDownUs?.let { sourceUs-it in 1..145_000L } == true
                        val suspicious = inverted || result.landmarks().size <= 1 && inversionGap
                        val upright = if (suspicious && reference != null && !before.ambiguous && !tracker.state.ambiguous &&
                            sourceUs-reference.target.anchorUs in 1..360_000L) {
                            focused.observeUpright(detail(),reference,sourceUs,clipUs)?.takeIf {
                                tracker.confirmUprightContinuation(before,reference,it)
                            }
                        } else null
                        val cropAnchor = pairAnchor ?: refinement ?: before.lastSeen.takeIf {
                            selected == null && (soloMiss || duplicate || nestedMiss)
                        }
                        val retry = if (upright == null) cropAnchor?.let { focused.observe(bitmap, it, sourceUs, clipUs) } else null
                        val recovered = upright ?: retry?.takeIf {
                            when {
                                duplicate -> tracker.confirmFocusedDuplicate(before, sourceUs, descriptions,
                                    poses.map { pose -> pose.imageLandmarks }, it)
                                nestedMiss -> tracker.confirmFocusedRecovery(before, sourceUs, it)
                                refinement != null -> tracker.confirmFocusedRefinement(sourceUs, it)
                                else -> tracker.choose(sourceUs, listOf(it.target), listOf(it.pose.imageLandmarks)) == 0
                            }
                        } ?: if (selected == null && !before.ambiguous && !tracker.state.ambiguous && result.landmarks().size <= 1 &&
                            elapsed in 1..260_000L && before.lastSeen.height <= .48f && (before.lastSeen.torso?.spanY ?: 1f) <= .15f) {
                            focused.observeDistantAthlete(bitmap, before.lastSeen, sourceUs, clipUs)?.takeIf {
                                val kept = tracker.confirmDistantContinuation(sourceUs,it,poses.singleOrNull()?.imageLandmarks)
                                if (!kept) heldDistant = it
                                kept
                            }
                        } else null
                        val supplemental = if (recovered == null && selected == null && torsoOnly) {
                            tracker.distantCropAnchor(sourceUs)?.let { prior ->
                                focused.observeSelectedDistant(detail(),prior,sourceUs,clipUs,torsoOnly=true)?.takeIf {
                                    tracker.corroboratesTorsoOnlyObservation(sourceUs,it)
                                }
                            } ?: descriptions.singleOrNull()?.let { description ->
                                PoseObservation(description,poses.single()).takeIf {
                                    result.landmarks().size==1 && tracker.corroboratesTorsoOnlyObservation(sourceUs,it)
                                }
                            }
                        } else null
                        val matched = recovered ?: supplemental
                        if (matched != null) {
                            accepted = matched
                            trace?.focusedRecovery(sourceUs, result.landmarks().size)
                            // Raw count describes the primary pass; the selected descriptor comes from the retry.
                            trace?.frame(false, sourceUs, result.landmarks().size, listOf(matched.target), 0, before)
                            matched.pose
                        } else {
                            trace?.frame(false, sourceUs, result.landmarks().size, descriptions, selected, before)
                            if (selected == null) {
                                if (!before.ambiguous && !tracker.state.ambiguous) {
                                    held = when (result.landmarks().size) {
                                        0 -> retry
                                        1 -> descriptions.singleOrNull()?.let { PoseObservation(it, poses.single()) }
                                        else -> null
                                    }
                                }
                                MotionFrame(clipUs, null)
                            } else {
                                val raw = poses[selected]
                                accepted = PoseObservation(descriptions[selected], raw)
                                if (result.landmarks().size == 1) focused.refineMeasuredArms(detail, descriptions[selected], raw) else raw
                            }
                        }
                    }
                }
                accepted?.takeIf { hasUprightSupport(it.pose) }?.let { lastUpright = it }
                val item = PoseBracketFrame(sourceUs, frame, accepted, held, tracker?.state, heldDistant)
                collect(bracket?.offer(item) ?: listOf(item), sectionDuration + offset)
                onProgress((clipUs.toDouble() / (sectionDuration + offset)).toFloat().coerceIn(0f, 1f))
            }
        }
        val clipDuration = Math.addExact(offset, forwardDuration)
        collect(bracket?.finish().orEmpty(), clipDuration)
        require(resumeAfterUs != null || detected) {
            if (target == null) "영상에서 한 사람의 자세를 확인하지 못했습니다"
            else "선택한 인물을 추적할 수 없습니다. 인물이 잘 보이는 다른 시점에서 다시 선택해 주세요"
        }
        if (frames.isNotEmpty()) publish(frames.toList(), frameCheckpoint, clipDuration)
        onProgress(1f)
        return clipDuration
    }

    // Each reverse window seeks to its preceding keyframe. Codec and MediaPipe both see ascending
    // timestamps. Recreate the detector at seeks so its internal temporal state cannot cross windows.
    private suspend fun scan(option: DecoderOption, source: Uri, manifest: CaptureManifest,
        range: MotionRange, resumeAfterUs: Long?, multiple: Boolean, converted: Boolean,
        onFrame: suspend (Long, Bitmap, PoseLandmarkerResult, Long, () -> Bitmap) -> Unit): Long {
        val options = PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(POSE_MODEL_ASSET).setDelegate(Delegate.CPU).build())
            .setRunningMode(RunningMode.VIDEO).setNumPoses(if (multiple) MAX_TRACKED_PEOPLE else 2)
            .setMinPoseDetectionConfidence(0.5f).setMinPosePresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f).setOutputSegmentationMasks(false).build()
        val pose = PoseLandmarker.createFromOptions(context, options)
        pose.use {
            return scanImages(option, source, range, resumeAfterUs, converted, manifest.video.rotationDegrees,
                checkedDurationUs(manifest.video.durationMs), primarySide = null, wanted = { true },
                maxAnalysisFps = MAX_POSE_ANALYSIS_FPS) { sourceUs, bitmap, clipDuration, detail, _ ->
                val mpImage = BitmapImageBuilder(bitmap).build()
                try {
                    val result = profile.time(PoseStage.PRIMARY) { pose.detectForVideo(mpImage, (sourceUs - range.startUs) / 1000) }
                    onFrame(sourceUs, bitmap, result, clipDuration, detail)
                } finally { mpImage.close() }
            }
        }
    }

    /** Traverse the source in decoder presentation order using the same origin, rotation and SDR conversion as pose. */
    suspend fun scanReviewImages(source: Uri, range: MotionRange, rotationHint: Int, durationHintUs: Long,
        primarySide: Int = 384, wanted: (Long) -> Boolean, selectCrop: (Long, Int, Int) -> CropBox?,
        onFrame: suspend (Long, Bitmap, (CropBox) -> Bitmap) -> Unit) {
        val probe = MediaExtractor()
        val options = try {
            openSource(probe, source)
            decoderOptions(probe.getTrackFormat(videoTrack(probe)))
        } finally { probe.release() }
        val option = options.firstOrNull() ?: throw FrameAccessException("분석 가능한 영상 디코더를 찾지 못했습니다")
        scanImages(option, source, range, null, false, rotationHint, durationHintUs, primarySide, wanted, selectCrop) { us, image, _, _, readCrop ->
            onFrame(us, image, readCrop)
        }
    }

    private suspend fun scanImages(option: DecoderOption, source: Uri, range: MotionRange, resumeAfterUs: Long?,
        converted: Boolean, rotationHint: Int, durationHintUs: Long, primarySide: Int?, wanted: (Long) -> Boolean,
        selectCrop: ((Long, Int, Int) -> CropBox?)? = null, maxAnalysisFps: Int = 60,
        onFrame: suspend (Long, Bitmap, Long, () -> Bitmap, (CropBox) -> Bitmap) -> Unit): Long {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var failure: Throwable? = null
        try {
            openSource(extractor, source)
            val track = videoTrack(extractor)
            val format = extractor.getTrackFormat(track)
            val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else if (converted) 0 else rotationHint
            require(rotation in setOf(0, 90, 180, 270)) { "지원하지 않는 영상 회전입니다" }
            val formatDuration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else durationHintUs
            require(formatDuration > 0) { "영상 재생 시간을 올바르게 읽을 수 없습니다" }
            val clipDuration = (range.endUs ?: formatDuration) - range.startUs
            require(clipDuration > 0) { "선택한 구간에 영상이 없습니다" }
            // Byte-buffer decoding + explicit conversion/rotation. Do not let a Surface rotate twice.
            format.setInteger(MediaFormat.KEY_ROTATION, 0)
            val decoder = option.open(format)
            codec = decoder
            extractor.selectTrack(track)
            var lastTimestampUs = resumeAfterUs ?: 0L
            var timing: ClipPtsSampler? = null
            val seekPositionUs = Math.addExact(range.startUs, (resumeAfterUs ?: 0L).coerceAtLeast(0L))
            var inputEnded = false
            var outputEnded = false
            val bufferInfo = MediaCodec.BufferInfo()
            var outputFormat = format
            var detailAvailable = true
            var stalledLoops = 0
            while (!outputEnded) {
                currentCoroutineContext().ensureActive()
                var progressed = false
                if (!inputEnded) {
                    val inputIndex = profile.time(PoseStage.INPUT_WAIT) { codecBufferCall("dequeueInputBuffer") { decoder.dequeueInputBuffer(10_000) } }
                    if (inputIndex >= 0) {
                        val buffer = codecBufferCall("getInputBuffer") { checkNotNull(decoder.getInputBuffer(inputIndex)) }
                        buffer.clear()
                        val size = try {
                            extractor.readSampleData(buffer, 0)
                        } catch (e: IllegalArgumentException) {
                            throw ContainerAccessException(e)
                        } catch (e: IllegalStateException) {
                            throw ContainerAccessException(e)
                        }
                        if (size < 0) {
                            codecBufferCall("queueInputBuffer") {
                                decoder.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            }
                            inputEnded = true
                        } else {
                            val sampleTime = extractor.sampleTime
                            codecBufferCall("queueInputBuffer") { decoder.queueInputBuffer(inputIndex, 0, size, sampleTime, 0) }
                            extractor.advance()
                        }
                        progressed = true
                    }
                }
                when (val index = profile.time(PoseStage.OUTPUT_WAIT) { codecBufferCall("dequeueOutputBuffer") { decoder.dequeueOutputBuffer(bufferInfo, 10_000) } }) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        outputFormat = codecBufferCall("getOutputFormat") { decoder.outputFormat }
                        progressed = true
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    else -> if (index >= 0) {
                        progressed = true
                        var seekToUs: Long? = null
                        withOutputBuffer(release = {
                            codecBufferCall("releaseOutputBuffer") { decoder.releaseOutputBuffer(index, false) }
                        }) {
                            if (bufferInfo.size > 0 && bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                val pts = bufferInfo.presentationTimeUs
                                val timeline = timing ?: ClipPtsSampler(maxAnalysisFps, pts, range.startUs, range.endUs, resumeAfterUs).also {
                                    timing = it
                                    if (seekPositionUs > 0L) seekToUs = Math.addExact(pts, seekPositionUs)
                                }
                                val timestampUs = if (seekToUs == null) timeline.sample(pts) else null
                                if (timestampUs != null && wanted(Math.addExact(range.startUs, timestampUs))) {
                                    require(timestampUs < Long.MAX_VALUE) { "영상 프레임 시각이 지원 범위를 초과했습니다" }
                                    lastTimestampUs = timestampUs
                                    val image = try {
                                        decoder.getOutputImage(index) ?: throw FrameAccessException("디코더에서 프레임을 읽을 수 없습니다")
                                    } catch (e: UnsupportedOperationException) {
                                        throw FrameAccessException("디코더가 분석용 프레임을 제공하지 않습니다", e)
                                    } catch (e: IllegalStateException) {
                                        throw FrameAccessException("디코더의 출력 프레임에 접근할 수 없습니다", e)
                                    }
                                    image.use {
                                        val sourceUs = Math.addExact(range.startUs, timestampUs)
                                        val rect = image.cropRect
                                        val width = if (rotation % 180 == 0) rect.width() else rect.height()
                                        val height = if (rotation % 180 == 0) rect.height() else rect.width()
                                        val crop = selectCrop?.invoke(sourceUs, width, height)
                                        val sourceLongSide = maxOf(width, height)
                                        val primary = primarySide ?: primaryPoseSide(sourceLongSide)
                                        fun bitmapAt(maxSide: Int, region: CropBox? = crop): Bitmap {
                                            val rgb = try {
                                                option.toAnalysisRgb(image, outputFormat, format, rotation, maxSide, region)
                                            } catch (e: IllegalArgumentException) {
                                                throw FrameAccessException("디코더의 프레임 배열을 읽을 수 없습니다", e)
                                            } catch (e: IllegalStateException) {
                                                throw FrameAccessException("디코더의 출력 프레임에 접근할 수 없습니다", e)
                                            } catch (e: UnsupportedOperationException) {
                                                throw FrameAccessException("디코더가 분석용 프레임을 제공하지 않습니다", e)
                                            }
                                            return Bitmap.createBitmap(rgb.pixels, rgb.width, rgb.height, Bitmap.Config.ARGB_8888)
                                        }
                                        currentCoroutineContext().ensureActive()
                                        val bitmap = profile.time(PoseStage.RGB) { bitmapAt(primary) }
                                        var detail: Bitmap? = null
                                        try {
                                            onFrame(Math.addExact(range.startUs, timestampUs), bitmap, clipDuration, {
                                                if (!detailAvailable || sourceLongSide <= primary) bitmap
                                                else try {
                                                    detail ?: profile.time(PoseStage.RGB) { bitmapAt(detailPoseSide(sourceLongSide)) }.also { detail = it }
                                                } catch (failure: FrameAccessException) {
                                                    detailAvailable = false
                                                    android.util.Log.w("UpPhysicalAnalysis", "High-resolution arm pass unavailable", failure)
                                                    bitmap
                                                }
                                            }, { region -> profile.time(PoseStage.RGB) { bitmapAt(primary, region) } })
                                        } finally {
                                            detail?.recycle()
                                            bitmap.recycle()
                                        }
                                    }
                                }
                            }
                            outputEnded = timing?.pastEnd == true || bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        }
                        seekToUs?.let { time ->
                            // Establish origin using the first decoded PTS, then seek to an earlier
                            // keyframe. Pre-roll is discarded by ClipPtsSampler after decode.
                            codecBufferCall("flush") { decoder.flush() }
                            extractor.seekTo(time, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                            inputEnded = false
                            outputEnded = false
                        }
                    }
                }
                stalledLoops = if (progressed) 0 else stalledLoops + 1
                if (stalledLoops >= 500) throw FrameAccessException("영상 디코더가 응답하지 않습니다")
            }
            currentCoroutineContext().ensureActive()
            return maxOf(clipDuration, Math.addExact(lastTimestampUs, 1))
        } catch (error: Throwable) { failure = error; throw error }
        finally {
            val cleanupErrors = mutableListOf<Throwable>()
            // stop can be illegal after configure/start failure; release is still mandatory.
            runCatching { codec?.stop() }
            runCatching { codec?.release() }.exceptionOrNull()?.let(cleanupErrors::add)
            runCatching { extractor.release() }.exceptionOrNull()?.let(cleanupErrors::add)
            if (failure != null) cleanupErrors.forEach { failure?.addSuppressed(it) }
            else cleanupErrors.firstOrNull()?.let { throw it }
        }
    }

}
