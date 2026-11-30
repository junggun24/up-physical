package com.upphysical.app.motionviewer

import android.net.Uri
import android.os.SystemClock
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.upphysical.app.tennis.SavedTennisReview
import com.upphysical.app.tennis.SavedTennisScene
import com.upphysical.app.tennis.automaticTennisReview
import com.upphysical.app.tennis.RacketPlayback
import com.upphysical.app.tennis.RacketPlaybackMode
import com.upphysical.app.tennis.RacketTrack
import com.upphysical.app.tennis.cachedRacketTrack
import com.upphysical.app.tennis.automaticRacketTrack
import com.upphysical.app.tennis.cachedTennisReview
import com.upphysical.app.tennis.isTennisActivity
import com.upphysical.app.tennis.TennisScenePanel
import com.upphysical.app.tennis.TennisSceneFrame
import com.upphysical.app.pose.OpenedMotionArtifact
import com.upphysical.app.pose.TrackingCoverage
import com.upphysical.app.pose.localMediaDataSource
import com.upphysical.motion.AvatarGeometry
import com.upphysical.motion.AvatarPose
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.PlaybackRun
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

internal enum class PoseStatus { Loading, Missing, Held, Partial, Ready }

internal data class DisplayStatus(
    val pose: PoseStatus = PoseStatus.Loading,
    val inferred: Boolean = false,
    val recoveredJoints: Boolean = false,
    val estimatedLimbs: Boolean = false,
    val neutralLimbs: Boolean = false,
    val referenceUs: Long? = null,
    val rotationAdjusted: Boolean = false,
) {
    fun label(positionUs: Long, offsetUs: Long, playing: Boolean, scrubbing: Boolean): String {
        if (playing) return "일시정지하면 이 장면의 관측 정보를 볼 수 있어요."
        if (scrubbing) return "손을 떼면 선택한 장면의 관측 정보를 볼 수 있어요."
        referenceUs?.let { t ->
            val which = if (t > positionUs) "첫 관측" else "마지막 관측"
            val timestamp = String.format(Locale.ROOT, "%.3f", (offsetUs + t) / 1_000_000.0)
            return "추적 공백 · ${which} 자세(${timestamp}초)를 정지 화면으로 표시 중" + if(rotationAdjusted)" · 보정 재생" else ""
        }
        if (pose == PoseStatus.Loading) return "동작을 불러오는 중"
        if (pose == PoseStatus.Missing) return "이 시점에 표시할 관절 데이터가 없어요."
        val details = buildList {
            if (rotationAdjusted) add("보정 재생을 적용한 장면이에요.")
            if (inferred) add("앞뒤 관측 자세로 이 시점을 보간했어요.")
            if (recoveredJoints) add("일부 관절은 앞뒤 장면에서 위치를 추정했어요.")
            if (estimatedLimbs) add("황토색은 위치를 추정한 부분이에요.")
            if (neutralLimbs) add("줄무늬는 관측이 어려워 기본 자세로 표시한 부분이에요.")
        }
        return if (details.isNotEmpty()) details.joinToString(" ")
            else if (pose == PoseStatus.Partial) "확인된 관절만 표시했어요."
            else "드래그로 회전 · 두 손가락으로 확대"
    }
}

private data class AthletePlaybackFrame(
    val display: ViewerPose, val status: DisplayStatus, val measured: com.upphysical.motion.MotionFrame?,
    val racket: DisplayedRacket?, val stable: StableRigSample?,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MotionPreviewViewer(preview: MotionFrameSource, original: Uri?, offsetUs: Long, coverage: TrackingCoverage?, sport: String?, sourceSha256: String?, onImprove: (() -> Unit)?, onClose: () -> Unit) {
    val durationUs = preview.durationUs
    if (durationUs <= 0) {
        Column(Modifier.padding(16.dp)) {
            Text("3D 결과의 재생 시간을 확인할 수 없습니다")
            OutlinedButton(onClick = onClose) { Text("돌아가기") }
        }
        return
    }
    val context = LocalContext.current
    val outfitPreferences = remember(context) { context.getSharedPreferences("avatar-style", android.content.Context.MODE_PRIVATE) }
    var outfit by remember(context) { mutableStateOf(AthleteOutfit.fromKey(outfitPreferences.getString("outfit-v1", null))) }
    var outfitSaving by remember { mutableStateOf(false) }
    var outfitError by remember { mutableStateOf<String?>(null) }
    val outfitScope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    var cursorUs by rememberSaveable(preview) { mutableLongStateOf(0L) }
    var renderedUs by remember(preview) { mutableLongStateOf(cursorUs) }
    var playing by remember(preview) { mutableStateOf(false) }
    var scrubbing by remember(preview) { mutableStateOf(false) }
    val automatic = sport != null && isTennisActivity(sport)
    val canTrack = preview is OpenedMotionArtifact
    var review by remember(preview) { mutableStateOf<SavedTennisReview?>(null) }
    var cacheChecked by remember(preview, offsetUs) { mutableStateOf(false) }
    var checkingScene by remember(preview) { mutableStateOf(false) }
    var racketTrack by remember(preview, offsetUs) { mutableStateOf<RacketTrack?>(null) }
    var racketBusy by remember(preview) { mutableStateOf(false) }
    var racketFailed by remember(preview, offsetUs) { mutableStateOf(false) }
    val preparedRacket = remember(racketTrack, preview) { racketTrack?.let { RacketPlayback(it, preview) } }
    var racketPlayback by remember(preview, offsetUs) { mutableStateOf<RacketPlayback?>(null) }
    LaunchedEffect(preparedRacket, playing) {
        // Detection can finish during an in-flight replay. Adopt the new grip only while paused.
        if (!playing) racketPlayback = preparedRacket
    }
    val showRacket = shouldDisplayRacket(sport, racketPlayback?.hasObservations == true)
    var racketMode by remember(preview) { mutableStateOf<RacketPlaybackMode?>(null) }
    var savedScene by remember(preview) { mutableStateOf<SavedTennisScene?>(null) }
    var comparisonRequested by remember(preview) { mutableStateOf(false) }
    var sourceUri by remember(original, sourceSha256) { mutableStateOf<Uri?>(null) }
    var sourceFailed by remember(original, sourceSha256) { mutableStateOf(false) }
    LaunchedEffect(preview, automatic, offsetUs) {
        if (canTrack) {
            val (savedReview, savedTrack) = withContext(Dispatchers.IO) {
                val highlight = if (automatic) cachedTennisReview(preview)?.takeIf { it.offsetUs == offsetUs } else null
                highlight to cachedRacketTrack(preview, offsetUs)
            }
            review = savedReview
            racketTrack = savedTrack
        }
        cacheChecked = true
    }
    val needsRacket = racketTrack?.usesCurrentDetector != true && !racketFailed
    val needsOriginal = comparisonRequested || canTrack && cacheChecked && (needsRacket || automatic && review == null)
    LaunchedEffect(original, sourceSha256, needsOriginal) {
        if (needsOriginal && original != null && sourceSha256 != null && sourceUri == null) {
            try {
                if (verifiedOriginal(context, original, sourceSha256)) sourceUri = original else sourceFailed = true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { sourceFailed = true }
        }
    }
    LaunchedEffect(preview, sourceUri, cacheChecked, automatic, offsetUs) {
        val uri = sourceUri ?: return@LaunchedEffect
        if (canTrack && cacheChecked && needsRacket) {
            racketBusy = true
            try {
                val updated = automaticRacketTrack(context, uri, preview, offsetUs)
                if (updated != null) racketTrack = updated else racketFailed = true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { racketFailed = true }
            finally { racketBusy = false }
        }
    }
    LaunchedEffect(preview, sourceUri, cacheChecked) {
        val uri = sourceUri ?: return@LaunchedEffect
        if (canTrack && automatic && cacheChecked && review == null) {
            checkingScene = true
            try { review = automaticTennisReview(context, uri, preview, offsetUs) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Manual inspection remains available. */ }
            finally { checkingScene = false }
        }
    }
    var selectedTennisFrame by remember(sourceUri, preview) { mutableStateOf<TennisSceneFrame?>(null) }
    var tennisCenter by remember(sourceUri, preview) { mutableStateOf<Long?>(null) }
    var compare by rememberSaveable(preview) { mutableStateOf(false) }
    var showJointLines by remember(preview) { mutableStateOf(false) }
    var jointReviewRequestUs by remember(preview) { mutableLongStateOf(cursorUs) }
    var status by remember(preview) { mutableStateOf(DisplayStatus()) }
    var searchFromUs by remember(preview) { mutableStateOf<Long?>(null) }
    var searchMessage by remember(preview) { mutableStateOf<String?>(null) }
    var observedOnly by rememberSaveable(preview) { mutableStateOf(false) }
    var renderError by remember(preview) { mutableStateOf<String?>(null) }
    var readError by remember(preview) { mutableStateOf<String?>(null) }
    var compareModels by rememberSaveable(preview) { mutableStateOf(false) }
    var athleteError by remember(preview) { mutableStateOf<String?>(null) }
    val useAthlete = !observedOnly && athleteError == null
    val useLegacy = !useAthlete || compareModels
    val surface = remember(context, preview, useLegacy) {
        if (useLegacy) MotionSurfaceView(context) { renderError = it } else null
    }
    val athlete = remember(context, preview, useAthlete, outfit) {
        if (useAthlete) AthleteSurfaceView(context, outfit) { athleteError = it } else null
    }
    var landingPlanner by remember(preview) { mutableStateOf<AthleteLandingPlanner?>(null) }
    LaunchedEffect(preview) {
        landingPlanner = withContext(Dispatchers.IO) {
            try { AthleteLandingPlanner.fromGlb(context.assets.open("athlete.glb").use { it.readBytes() }, preview) }
            catch (_: java.io.IOException) { null }
            catch (_: IllegalArgumentException) { null }
        }
    }
    val orbit = remember(context, preview) { AvatarOrbit(context, 4f) }
    DisposableEffect(athlete, surface, orbit, tennisCenter != null) {
        orbit.onChange = {
            surface?.showCamera(orbit.yaw, orbit.pitch, orbit.distance)
            athlete?.showCamera(orbit.yaw, orbit.pitch, orbit.distance + if (tennisCenter != null) 1f else 0f)
        }
        orbit.onChange()
        surface?.setOnTouchListener(orbit::touch)
        athlete?.setOnTouchListener(orbit::touch)
        onDispose {
            surface?.setOnTouchListener(null)
            athlete?.setOnTouchListener(null)
            orbit.onChange = {}
        }
    }
    DisposableEffect(athlete, owner) {
        if (athlete == null) return@DisposableEffect onDispose {}
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> athlete.onResume()
                Lifecycle.Event.ON_PAUSE -> athlete.onPause()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) athlete.onResume()
        onDispose { owner.lifecycle.removeObserver(observer); athlete.close() }
    }
    val player = remember(sourceUri, compare) {
        if (sourceUri == null || !compare) null else ExoPlayer.Builder(context.applicationContext,
            DefaultRenderersFactory(context.applicationContext).setEnableDecoderFallback(true)).build()
    }
    var videoError by remember(player) { mutableStateOf(false) }
    var prepared by remember(player) { mutableStateOf(false) }
    var aspect by remember(player) { mutableFloatStateOf(16f / 9f) }
    val videoClock = player != null && !videoError
    val jointReviewActive = compare && showJointLines && !playing && !scrubbing && tennisCenter == null
    val jointReviewTarget = jointReviewRequestUs.takeIf { jointReviewActive }
    var jointReview by remember(sourceUri, preview, jointReviewTarget) { mutableStateOf<SourcePoseReview?>(null) }
    var jointReviewMessage by remember(sourceUri, preview, jointReviewTarget) { mutableStateOf<String?>(null) }

    LaunchedEffect(sourceUri, preview, offsetUs, jointReviewTarget) {
        val requested = jointReviewTarget ?: return@LaunchedEffect
        val uri = sourceUri ?: return@LaunchedEffect
        try {
            val review = withContext(Dispatchers.IO) {
                preview.poseReviewSample(requested)?.let { readSourcePoseReview(context, uri, it, offsetUs) }
            }
            if (review == null) {
                jointReviewMessage = "이 구간에서 분석 시점과 일치하는 원본 프레임을 열 수 없어요."
            } else {
                // Both panes use the saved sample's exact time, including explicit tracking misses.
                cursorUs = review.positionUs
                jointReview = review
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            jointReviewMessage = "원본에서 관절선을 열 수 없어요."
        }
    }

    fun closeInspection() {
        savedScene = null
        tennisCenter = null
        selectedTennisFrame = null
    }

    fun pause() {
        if (playing) {
            cursorUs = renderedUs
            jointReviewRequestUs = cursorUs
        }
        playing = false
        player?.pause()
    }
    fun seekSource(positionUs: Long) {
        jointReviewRequestUs = positionUs
        if (videoClock) player?.seekTo((offsetUs + positionUs) / 1000L)
    }

    fun setComparison(enabled: Boolean) {
        if (compare == enabled) return
        pause()
        closeInspection()
        comparisonRequested = true
        jointReviewRequestUs = cursorUs
        compare = enabled
    }

    fun openScene(scene: SavedTennisScene) {
        pause()
        showJointLines = false
        savedScene = scene
        tennisCenter = scene.centerUs
        cursorUs = scene.impact?.throughUs ?: scene.centerUs
        compare = true
        seekSource(cursorUs)
    }
    val playableUri = sourceUri
    if (player != null && playableUri != null) DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                prepared = state == Player.STATE_READY || state == Player.STATE_ENDED
                if (state == Player.STATE_ENDED && playing) {
                    playing = false
                    cursorUs = durationUs
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                pause()
                videoError = true
                prepared = false
            }
            override fun onVideoSizeChanged(size: VideoSize) {
                if (size.width > 0 && size.height > 0) aspect = size.width * size.pixelWidthHeightRatio / size.height
            }
        }
        player.volume = 0f
        player.setSeekParameters(SeekParameters.EXACT)
        player.addListener(listener)
        val source = ProgressiveMediaSource.Factory(localMediaDataSource(context, playableUri)).createMediaSource(MediaItem.fromUri(playableUri))
        player.setMediaSource(source, (offsetUs + cursorUs) / 1_000L)
        player.prepare()
        onDispose { player.removeListener(listener); player.release() }
    }
    DisposableEffect(owner, surface, player) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> surface?.onResume()
                Lifecycle.Event.ON_PAUSE -> { pause(); surface?.onPause() }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) surface?.onResume()
        onDispose { owner.lifecycle.removeObserver(observer); surface?.onPause() }
    }

    // A jump is explicit. The original timeline, restored position and source clock are retained
    // when users browse somewhere else before this bounded, indexed disk lookup returns.
    LaunchedEffect(preview, searchFromUs, playing, scrubbing, if (playing) null else cursorUs, compare) {
        val from = searchFromUs ?: return@LaunchedEffect
        if (playing || scrubbing || cursorUs != from) {
            searchFromUs = null
            return@LaunchedEffect
        }
        val through = from + minOf(10_000_000L, durationUs - from)
        try {
            val next = withContext(Dispatchers.IO) { preview.nextObservedUs(from, through) }
            if (!playing && !scrubbing && cursorUs == from) {
                if (next == null) searchMessage = "이어지는 10초 안에 표시할 관측 자세가 없어요."
                else {
                    searchMessage = null
                    closeInspection()
                    cursorUs = next
                    seekSource(next)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            searchMessage = "다음 관측 시점을 읽을 수 없어요."
        } finally {
            if (searchFromUs == from) searchFromUs = null
        }
    }

    // Motion is prepared on IO. In the standalone athlete view the display callback
    // interpolates ready poses without waiting for the next disk read or rig solve.
    LaunchedEffect(preview, surface, player, playing, videoClock, observedOnly, athlete, landingPlanner, racketPlayback, showRacket) {
        val running = playing
        val strict = observedOnly
        val planner = landingPlanner
        fun prepare(requested: Long, tennis: TennisSceneFrame? = null): AthletePlaybackFrame {
            val display = preview.viewerPoseAt(requested, observedOnly = strict)
            val pose = display.avatar
            val sample = display.sample
            val state = when {
                display.referenceUs != null -> PoseStatus.Held
                !pose.hasBody -> PoseStatus.Missing
                pose.joints.size < AvatarGeometry.bodyJointCount -> PoseStatus.Partial
                else -> PoseStatus.Ready
            }
            val measured = tennis?.pose?.takeIf { display.referenceUs == null && sample?.inferred != true && it.timestampUs == requested }
            val racket = if (athlete != null) display.displayedRacket(requested, racketPlayback, strict, showRacket) else null
            val stable = if (!strict && athlete != null) planner?.renderedAt(requested, display) else null
            return AthletePlaybackFrame(display, DisplayStatus(state, sample?.inferred == true, !sample?.recoveredJoints.isNullOrEmpty(),
                pose.hasEstimatedLimbs, pose.hasNeutralLimbs, display.referenceUs,
                stable?.let { it.correctionDegrees.isNotEmpty() || it.lowerReferenceWeight > 0 || it.anatomyAdjusted } == true), measured, racket, stable)
        }
        suspend fun render(requested: Long, tennis: TennisSceneFrame? = null) {
            val frame = withContext(Dispatchers.IO) { prepare(requested, tennis) }
            val avatar = frame.display.avatar
            val nextStatus = frame.status
            if (playing != running || observedOnly != strict || (!running && !scrubbing && requested != cursorUs)) return
            // Leave a held measurement in place as the original video clock advances.
            val sameStill = nextStatus.pose == PoseStatus.Held && nextStatus.referenceUs == status.referenceUs
            val stillEmpty = nextStatus.pose == PoseStatus.Missing && status.pose == PoseStatus.Missing
            if (!sameStill && !stillEmpty) surface?.showPose(avatar, nextStatus.referenceUs ?: requested)
            if (frame.stable != null) athlete?.showRigPose(avatar, frame.stable.result, racket = frame.racket?.direction)
            else athlete?.showPose(avatar, racket = frame.racket?.direction)
            surface?.showTennisRacket(tennis, frame.measured)
            racketMode = frame.racket?.mode
            renderedUs = requested
            status = nextStatus
            readError = null
        }
        suspend fun playPrepared(target: AthleteSurfaceView) = coroutineScope {
            val start = maxOf(cursorUs, renderedUs).coerceAtMost(durationUs)
            val segments = Channel<AvatarPoseSegment>(8)
            val producer = launch(Dispatchers.IO) {
                try {
                    fun key(us: Long): AvatarPoseKey {
                        val frame = prepare(us)
                        ensureActive()
                        val rig = checkNotNull(frame.stable).result
                        target.notePreparedSample()
                        return AvatarPoseKey(us, frame.display, frame.status, rig, frame.racket)
                    }
                    var left = key(start)
                    while (isActive && left.us < durationUs) {
                        val right = key(AvatarPoseGrid.next(left.us, durationUs))
                        segments.send(AvatarPoseSegment.prepare(left, right, preview))
                        left = right
                    }
                } finally {
                    segments.close()
                }
            }
            var callback: (() -> Unit)? = null
            try {
                // Prepare a small bounded lead before starting the clock. Pause cancels
                // this wait, including while the first landing/rotation window is loading.
                val lead = ArrayDeque<AvatarPoseSegment>()
                repeat(4) { segments.receiveCatching().getOrNull()?.let(lead::addLast) }
                val first = lead.removeFirstOrNull()
                if (first == null || !playing) {
                    if (playing) pause()
                    return@coroutineScope
                }
                var segment: AvatarPoseSegment = first
                val finished = CompletableDeferred<Unit>()
                var timer = PlaybackRun(start, durationUs, SystemClock.elapsedRealtimeNanos())
                var previousClock = -1L
                var previousPose: AvatarPresentation? = null
                val onFrame: () -> Unit = frame@{
                    if (!playing || observedOnly != strict) {
                        finished.complete(Unit)
                        return@frame
                    }
                    val now = SystemClock.elapsedRealtimeNanos()
                    val requested = timer.positionAt(now)
                    while (requested > segment.right.us) {
                        val next = lead.removeFirstOrNull() ?: segments.tryReceive().getOrNull() ?: break
                        segment = next
                    }
                    val bracket = segment
                    val readyUs = minOf(requested, bracket.right.us)
                    if (readyUs < requested) {
                        target.noteBufferMiss()
                        // This view owns its clock. Wait for more prepared poses without
                        // skipping motion or letting the playhead run past the avatar.
                        timer = PlaybackRun(readyUs, durationUs, now)
                    }
                    if (!shouldPresentAvatarFrame(previousClock, readyUs, durationUs)) return@frame
                    val frame = bracket.sample(readyUs)
                    val before = previousPose
                    val sameHeld = frame.key.status.referenceUs != null && frame.key.status.referenceUs == before?.key?.status?.referenceUs
                    val sameMissing = frame.key.status.pose == PoseStatus.Missing && before?.key?.status?.pose == PoseStatus.Missing
                    if (frame.poseUs != before?.poseUs && !sameHeld && !sameMissing) target.showPlaybackPose(frame)
                    previousPose = frame
                    renderedUs = readyUs
                    status = frame.key.status
                    racketMode = frame.key.racket?.mode
                    readError = null
                    if (readyUs - cursorUs >= 100_000L) cursorUs = readyUs
                    previousClock = readyUs
                    if (readyUs == durationUs) {
                        pause()
                        finished.complete(Unit)
                    }
                }
                callback = onFrame
                target.setPlaybackFrame(onFrame)
                finished.await()
            } finally {
                callback?.let(target::clearPlaybackFrame)
                segments.cancel()
                producer.cancel()
            }
        }
        fun failedSample() {
            surface?.showTennisRacket(null, null)
            surface?.showPose(AvatarPose())
            athlete?.showPose(AvatarPose())
            racketMode = null
            readError = "3D 데이터를 읽을 수 없습니다."
            status = DisplayStatus(PoseStatus.Missing)
            pause()
        }
        try {
            if (!running) {
                // A fast drag replaces only the queued seek. Do not cancel an in-flight chunk read
                // or clear the GL view between two positions while the user's finger is moving.
                snapshotFlow { cursorUs to selectedTennisFrame?.takeIf { tennisCenter != null && it.positionUs == cursorUs } }
                    .conflate().collect { (requested, tennis) ->
                        try {
                            render(requested, tennis)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            // A damaged chunk must not prevent seeking to another part of the recording.
                            failedSample()
                        }
                    }
                return@LaunchedEffect
            }
            if (!strict && athlete != null && planner != null && surface == null && !videoClock) {
                playPrepared(athlete)
                return@LaunchedEffect
            }
            if (videoClock) player?.play()
            val timer = PlaybackRun(maxOf(cursorUs, renderedUs), durationUs, SystemClock.elapsedRealtimeNanos())
            var lastTickUs = -1L
            while (isActive) {
                withFrameNanos { }
                val requested = if (videoClock && player != null) {
                    (player.currentPosition * 1_000L - offsetUs).coerceIn(0, durationUs)
                } else timer.positionAt(SystemClock.elapsedRealtimeNanos())
                if (lastTickUs >= 0 && requested < durationUs && requested / 16_667 == lastTickUs / 16_667) continue
                render(requested)
                if (!playing || observedOnly != strict) return@LaunchedEffect
                lastTickUs = requested
                if (requested - cursorUs >= 100_000L || requested == durationUs) cursorUs = requested
                if (requested == durationUs) {
                    pause()
                    return@LaunchedEffect
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failedSample()
        }
    }

    val trackMessage by remember(preview, offsetUs) {
        derivedStateOf { status.label(renderedUs, offsetUs, playing, scrubbing) }
    }
    val showOriginal = compare && original != null && !sourceFailed && tennisCenter == null
    val modelsPaired = athlete != null && surface != null
    val pairOriginal = showOriginal && !modelsPaired
    val inspected = jointReview?.takeIf { it.positionUs == cursorUs && it.positionUs == renderedUs }
    val originalMessage = when {
        inspected != null -> null
        jointReviewActive && sourceUri != null -> jointReviewMessage ?: "원본 프레임에서 관절선 불러오는 중"
        videoError -> "원본을 재생할 수 없어요."
        scrubbing -> "손을 떼면 원본도 이 시점으로 이동해요."
        !prepared -> "원본 영상 준비 중"
        else -> null
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState())
        .padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TextButton(onClick = onClose) { Text("← 뒤로") }
        Text("3D 분석 결과", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        if (original != null && !sourceFailed) {
            val viewColors = SegmentedButtonDefaults.colors(activeContainerColor = MaterialTheme.colorScheme.primaryContainer,
                activeContentColor = MaterialTheme.colorScheme.onPrimaryContainer)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(selected = !compare, onClick = { setComparison(false) }, colors = viewColors,
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2)) { Text("3D 아바타") }
                SegmentedButton(selected = compare, onClick = { setComparison(true) }, colors = viewColors,
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2)) { Text("원본과 비교") }
            }
        }
        if (preview is OpenedMotionArtifact && preview.index.modelId == "synthetic-device-feature-v1") {
            Text("[테스트] 합성 동작 · 영상 분석·실측 결과가 아닙니다", color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelLarge)
        }
        Row(Modifier.fillMaxWidth().height(if (compare && !sourceFailed) 225.dp else 320.dp)
            .clip(MaterialTheme.shapes.large), horizontalArrangement = Arrangement.spacedBy(1.dp)) {
            if (pairOriginal) {
                OriginalPlaybackPane(player.takeUnless { videoError }, aspect, originalMessage, Modifier.weight(1f).fillMaxHeight(), inspected)
            }
            Box(Modifier.weight(1f).fillMaxHeight()) {
                Row(Modifier.fillMaxSize()) {
                    if (surface != null) key(surface) { AndroidView(factory = { surface }, modifier = Modifier.weight(1f).fillMaxHeight()) }
                    if (athlete != null) key(athlete) { AndroidView(factory = { athlete }, modifier = Modifier.weight(1f).fillMaxHeight()) }
                }
                if (pairOriginal) PlaybackPaneLabel("3D 아바타", Modifier.align(Alignment.BottomStart))
            }
        }
        if (modelsPaired) Row(Modifier.fillMaxWidth()) {
            Text("기존 모델", Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Text("운동선수", Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
        if (showOriginal && modelsPaired) {
            OriginalPlaybackPane(player.takeUnless { videoError }, aspect, originalMessage,
                Modifier.fillMaxWidth().height(155.dp).clip(MaterialTheme.shapes.large), inspected)
        }
        if (showOriginal && sourceUri != null) {
            FilterChip(selected = showJointLines, onClick = {
                pause()
                if (!showJointLines) jointReviewRequestUs = cursorUs
                else seekSource(cursorUs)
                showJointLines = !showJointLines
            }, label = { Text("원본 관절선") })
            inspected?.evidence?.let { evidence ->
                val unavailable = evidence.uncertainExtremities
                val note = when {
                    evidence.points.isEmpty() -> "이 장면에는 표시할 2D 관절이 없어요."
                    unavailable.isNotEmpty() -> "${unavailable.joinToString("·")}의 위치는 원본에서도 확인하기 어려워요."
                    else -> "민트색 선은 원본에서 검출한 2D 관절이에요."
                }
                Text("$note 3D 깊이는 영상에서 추정한 값이에요.", style = MaterialTheme.typography.bodySmall)
            }
        }
        Text("${playbackLabel(cursorUs, playing)} / ${playbackLabel(durationUs, playing)}",
            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"), maxLines = 1, softWrap = false)
        Slider(value = (cursorUs.toDouble() / durationUs).toFloat().coerceIn(0f, 1f), modifier = Modifier.semantics { contentDescription = "아바타 재생 위치" },
            onValueChange = { value ->
                if (!scrubbing) {
                    pause()
                    closeInspection()
                    scrubbing = true
                    searchMessage = null
                }
                cursorUs = (value.toDouble() * durationUs).toLong().coerceIn(0L, durationUs)
            }, onValueChangeFinished = { scrubbing = false; seekSource(cursorUs) })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(modifier = Modifier.weight(1f), enabled = playing || !videoClock || prepared,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer), onClick = {
                    searchMessage = null
                    if (playing) pause() else {
                        closeInspection()
                        if (cursorUs >= durationUs) cursorUs = 0
                        renderedUs = cursorUs
                        seekSource(cursorUs)
                        playing = true
                    }
                }) { Text(if (playing) "일시정지" else "재생") }
            OutlinedButton(modifier = Modifier.weight(1f), onClick = orbit::reset) { Text("시점 초기화") }
        }
        if (player != null && tennisCenter != null && playableUri != null) {
            TennisScenePanel(context, playableUri, preview, offsetUs, tennisCenter!!, savedScene,
                onFrame = { frame -> selectedTennisFrame = frame; cursorUs = frame.positionUs; seekSource(frame.positionUs) }, onDismiss = { closeInspection() })
        }
        if (sourceFailed) Text("분석 당시의 원본을 열 수 없어 저장된 아바타를 표시해요.", style = MaterialTheme.typography.bodySmall)
        else if (checkingScene) Text("스윙에서 라켓과 공을 찾는 중이에요.", style = MaterialTheme.typography.bodySmall)
        if (videoError && showOriginal) Text("아바타는 계속 재생할 수 있어요.", style = MaterialTheme.typography.bodySmall)
        val highlight = review?.scene
        if (highlight != null && original != null && !sourceFailed && tennisCenter == null) {
            OutlinedButton(onClick = { comparisonRequested = true; openScene(highlight) }) {
                Text(if (highlight.impact != null) "임팩트 후보 다시 보기" else "라켓 장면 다시 보기")
            }
        }
        if (useAthlete && showRacket) {
            val equipmentLabel = when {
                scrubbing -> "손을 떼면 이 시점의 라켓 근거를 볼 수 있어요."
                racketMode == RacketPlaybackMode.HandCoupled -> "손동작으로 라켓 방향 추정 · 깊이와 면 회전 미측정"
                racketMode == RacketPlaybackMode.Interpolated -> "앞뒤 라켓 방향 보간 · 깊이와 면 회전 미측정"
                racketMode == RacketPlaybackMode.Observed -> "영상에서 라켓 검출 · 깊이와 면 회전 미측정"
                racketMode == null -> "이 시점의 손 자세를 표시할 수 없어요."
                racketBusy -> "표시용 라켓 · 영상에서 방향을 찾고 있어요."
                else -> "표시용 라켓 · 영상에서 확인되지 않은 방향이에요."
            }
            val legend = if (playing && racketPlayback?.hasObservations == true) {
                val active = MaterialTheme.colorScheme.primary
                val inactive = MaterialTheme.colorScheme.onSurfaceVariant
                buildAnnotatedString {
                    val modes = listOf(RacketPlaybackMode.Observed to "영상 검출", RacketPlaybackMode.Interpolated to "앞뒤 보간",
                        RacketPlaybackMode.HandCoupled to "손동작 추정", RacketPlaybackMode.Estimated to "표시용 라켓")
                    modes.forEachIndexed { i, (mode, label) ->
                        if (i > 0) append("  ·  ")
                        withStyle(SpanStyle(color = if (mode == racketMode) active else inactive)) { append(label) }
                    }
                }
            } else AnnotatedString(equipmentLabel)
            Text(legend, Modifier.semantics { stateDescription = equipmentLabel }, style = MaterialTheme.typography.bodySmall,
                minLines = 2, maxLines = 2)
        }
        Text(renderError ?: readError ?: trackMessage, style = MaterialTheme.typography.bodySmall)
        if (!playing && !scrubbing && (status.pose == PoseStatus.Missing || status.pose == PoseStatus.Held) && readError == null && cursorUs < durationUs) {
            OutlinedButton(enabled = searchFromUs == null, onClick = { searchMessage = null; searchFromUs = cursorUs }) {
                Text(if (searchFromUs == null) "다음 관측 장면으로" else "관측 장면 찾는 중")
            }
            searchMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        if (compare && sourceUri != null && tennisCenter == null) {
            OutlinedButton(onClick = { pause(); showJointLines = false; closeInspection(); tennisCenter = cursorUs }) {
                Text("이 장면 라켓·공 확인")
            }
        }
        if (useAthlete) {
            HorizontalDivider()
            Text("상의 색상", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AthleteOutfit.entries.forEach { preset ->
                    FilterChip(selected = outfit == preset, enabled = !outfitSaving, onClick = {
                        pause()
                        outfitSaving = true
                        outfitScope.launch {
                            try {
                                val saved = withContext(Dispatchers.IO) { outfitPreferences.edit().putString("outfit-v1", preset.key).commit() }
                                if (saved) { outfit = preset; outfitError = null }
                                else outfitError = "색상 설정을 저장하지 못했어요. 다시 선택해 주세요."
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { outfitError = "색상 설정을 저장하지 못했어요. 다시 선택해 주세요." }
                            finally { outfitSaving = false }
                        }
                    }, label = { Text(preset.label) })
                }
            }
            outfitError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            TextButton(onClick = { pause(); compareModels = !compareModels }) {
                Text(if (compareModels) "모델 비교 닫기" else "기존 모델과 비교")
            }
        }
        athleteError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        FilterChip(selected = observedOnly, onClick = { pause(); observedOnly = !observedOnly },
            label = { Text("관측한 관절만 보기") })
        AvatarCoveragePanel(preview, onImprove?.takeUnless { sourceFailed })
        coverage?.takeIf { it.total > 0 }?.let {
            Text("사람을 찾은 프레임 ${it.observed} / ${it.total} (${(100.0 * it.observed / it.total).toInt()}%)",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

    }
}

@Composable
private fun OriginalPlaybackPane(player: ExoPlayer?, aspect: Float, message: String?, modifier: Modifier,
    inspection: SourcePoseReview?) {
    BoxWithConstraints(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        if (inspection != null) {
            val imageAspect = inspection.image.width.toFloat() / inspection.image.height
            val height = minOf(maxWidth / imageAspect, maxHeight)
            SourcePoseReviewImage(inspection, Modifier.size(height * imageAspect, height))
        } else if (player != null) {
            val height = minOf(maxWidth / aspect, maxHeight)
            key(player) {
                AndroidView(factory = { TextureView(it).apply { player.setVideoTextureView(this) } },
                    modifier = Modifier.size(height * aspect, height),
                    onReset = null,
                    onRelease = { player.clearVideoTextureView(it) },
                    update = {},
                )
            }
        }
        if (message != null) Text(message, Modifier.background(Color.Black.copy(alpha = .8f)).padding(8.dp),
            color = Color.White, style = MaterialTheme.typography.bodySmall)
        PlaybackPaneLabel("원본", Modifier.align(Alignment.BottomStart))
    }
}

@Composable
private fun PlaybackPaneLabel(label: String, modifier: Modifier = Modifier) {
    Surface(modifier.padding(8.dp), shape = MaterialTheme.shapes.small, color = Color.Black.copy(alpha = .8f),
        contentColor = Color.White) {
        Text(label, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall)
    }
}

internal fun playbackLabel(us: Long, playing: Boolean): String {
    val tenths = us / 100_000L
    val minutesAndSeconds = String.format(Locale.ROOT, "%d:%02d", tenths / 600L, tenths / 10L % 60L)
    return if (playing) minutesAndSeconds else "$minutesAndSeconds.${tenths % 10L}"
}
