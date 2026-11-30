package com.upphysical.app.motionviewer

import android.app.Instrumentation
import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplayConfig
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.Display
import android.view.WindowManager
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import com.upphysical.app.MainActivity
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.pose.LocalMotionRepository
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionLandmark
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import org.json.JSONArray
import org.json.JSONObject

private fun View.descendants(): Sequence<View> = sequence {
    yield(this@descendants)
    if (this@descendants is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).descendants())
}

private fun SemanticsNode.descendants(): Sequence<SemanticsNode> = sequence {
    yield(this@descendants)
    for (child in children) yieldAll(child.descendants())
}

private val SemanticsNode.text: String?
    get() = config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text

private class PresentationOwner : SavedStateRegistryOwner {
    override val lifecycle = LifecycleRegistry(this)
    private val controller = SavedStateRegistryController.create(this)
    override val savedStateRegistry get() = controller.savedStateRegistry
    init { controller.performRestore(null) }
}

/** No Activity or input event can be redirected to the primary display in private-display mode. */
private suspend fun onPrivatePlaybackDisplay(
    context: Context, requestedRate: Float? = null, exercise: suspend (ComposeView) -> String,
): String {
    val reader = ImageReader.newInstance(320, 960, PixelFormat.RGBA_8888, 3)
    try {
        reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(Looper.getMainLooper()))
        val manager = context.getSystemService(DisplayManager::class.java)
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        val display = checkNotNull(if (requestedRate != null && Build.VERSION.SDK_INT >= 34) {
            manager.createVirtualDisplay(VirtualDisplayConfig.Builder("up-physical-playback-layout", 320, 960, 160)
                .setSurface(reader.surface).setFlags(flags).setRequestedRefreshRate(requestedRate).build())
        } else {
            manager.createVirtualDisplay("up-physical-playback-layout", 320, 960, 160, reader.surface, flags)
        })
        try {
            check(display.display.displayId != Display.DEFAULT_DISPLAY)
            val dialog = Presentation(context, display.display)
            val owner = PresentationOwner()
            val window = checkNotNull(dialog.window)
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            window.decorView.setViewTreeLifecycleOwner(owner)
            window.decorView.setViewTreeSavedStateRegistryOwner(owner)
            val view = ComposeView(dialog.context)
            dialog.setContentView(view)
            try {
                owner.lifecycle.currentState = Lifecycle.State.CREATED
                dialog.show()
                withTimeout(8_000L) { while (!view.isAttachedToWindow) delay(20) }
                check(view.display?.displayId == display.display.displayId)
                owner.lifecycle.currentState = Lifecycle.State.RESUMED
                return exercise(view)
            } finally {
                owner.lifecycle.currentState = Lifecycle.State.DESTROYED
                dialog.dismiss()
            }
        } finally { display.release() }
    } finally { reader.close() }
}

internal suspend fun verifySourcePoseReviewViewer(context: Context, uri: Uri, sha: String, points: List<MotionLandmark>): String =
    withContext(Dispatchers.Main) {
        onPrivatePlaybackDisplay(context) { view ->
            val source = object : MotionFrameSource {
                override val durationUs = 1_000_000L
                override fun frameAt(positionUs: Long): MotionFrame? =
                    MotionFrame(0, points, points).takeIf { positionUs == 0L }
            }
            fun nodes() = view.descendants().filterIsInstance<RootForTest>().firstOrNull()
                ?.semanticsOwner?.rootSemanticsNode?.descendants()?.toList().orEmpty()
            suspend fun tap(label: String) = withTimeout(8_000L) {
                while (true) {
                    val node = nodes().firstOrNull { it.text == label }
                    if (node?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true) break
                    delay(25)
                }
            }
            fun hasOverlay() = nodes().any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("원본 영상에서 확인된 관절 위치") == true
            }
            view.setContent { MaterialTheme { MotionPreviewViewer(source, uri, 2_080_000L, null, null, sha, null, {}) } }
            tap("원본과 비교")
            tap("원본 관절선")
            withTimeout(10_000L) {
                while (!hasOverlay() || nodes().none { it.text?.startsWith("왼쪽 손목의 위치는") == true }) delay(25)
            }
            tap("원본 관절선")
            withTimeout(5_000L) { while (hasOverlay()) delay(25) }
            "viewer_overlay_toggled=true low_visibility_notice=true"
        }
    }

internal suspend fun verifyPlaybackLayout(test: Instrumentation, virtual: Boolean, estimatedRacket: Boolean = false): String {
    val context = test.targetContext
    if (virtual) return withContext(Dispatchers.Main) {
        onPrivatePlaybackDisplay(context) { view ->
            exerciseViewer(view, estimatedRacket) + " privateDisplayId=" + view.display.displayId
        }
    }
    val activity = test.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
    return withContext(Dispatchers.Main) {
        val view = ComposeView(activity)
        activity.setContentView(view)
        try { exerciseViewer(view, estimatedRacket) } finally { activity.finish() }
    }
}

/** Measure the normal viewer, including GPU delivery, from an existing saved analysis. */
internal suspend fun verifyPlaybackCadence(test: Instrumentation, captureId: String, virtual: Boolean): String {
    val context = test.targetContext
    val source = withContext(Dispatchers.IO) {
        val manifest = CaptureRepository(context).store.read(captureId)
        checkNotNull(LocalMotionRepository(context).openSaved(manifest))
    }
    if (virtual) return withContext(Dispatchers.Main) {
        onPrivatePlaybackDisplay(context, 120f) { view -> exerciseCadence(view, source, virtual) }
    }
    val activity = test.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
    return withContext(Dispatchers.Main) {
        val view = ComposeView(activity)
        activity.setContentView(view)
        try { exerciseCadence(view, source, virtual) } finally { activity.finish() }
    }
}

private suspend fun exerciseCadence(view: ComposeView, source: MotionFrameSource, virtual: Boolean): String {
    fun nodes() = view.descendants().filterIsInstance<RootForTest>().firstOrNull()
        ?.semanticsOwner?.rootSemanticsNode?.descendants()?.toList().orEmpty()
    fun tap(label: String) = check(nodes().single { it.text == label }.config[SemanticsActions.OnClick].action?.invoke() == true)
    view.keepScreenOn = true
    view.setContent { MaterialTheme { MotionPreviewViewer(source, null, 0, null, null, null, null, {}) } }
    val athlete = withTimeout(12_000L) {
        var ready: AthleteSurfaceView? = null
        while (ready == null) {
            val child = view.descendants().filterIsInstance<AthleteSurfaceView>().singleOrNull()
            if (child != null && child.presentedFrames >= 2L && nodes().any { it.text == "재생" }) ready = child else delay(30)
        }
        ready
    }
    val display = checkNotNull(athlete.display)
    val diagnostics = athlete.javaClass.methods.firstOrNull { it.name.startsWith("highRefreshStats") && it.parameterCount == 0 }
    fun stats(): JSONObject {
        val value = diagnostics?.invoke(athlete) ?: return JSONObject()
        return JSONObject().apply {
            for (field in value.javaClass.declaredFields) {
                field.isAccessible = true
                (field.get(value) as? Number)?.let { put(field.name, it) }
            }
        }
    }
    withTimeout(2_500L) {
        var frames = athlete.presentedFrames
        do {
            val previous = frames
            delay(220)
            frames = athlete.presentedFrames
        } while (frames != previous)
    }
    val atClick = SystemClock.elapsedRealtimeNanos()
    val atClickFrames = athlete.presentedFrames
    tap("재생")
    withTimeout(5_000L) { while (athlete.presentedFrames <= atClickFrames) delay(8) }
    val startupMs = (SystemClock.elapsedRealtimeNanos() - atClick) / 1e6
    delay(800)
    val before = stats()
    val beforeFrames = athlete.presentedFrames
    val vsyncTimes = ArrayList<Long>()
    val updateTimes = ArrayList<Long>()
    val activeModes = linkedSetOf<Float>()
    val reportedRates = linkedSetOf<Float>()
    val choreographer = Choreographer.getInstance()
    var lastSeen = beforeFrames
    var lastDisplayPoll = Long.MIN_VALUE
    val sampledUntil = SystemClock.elapsedRealtimeNanos() + 2_300_000_000L
    withTimeout(7_000L) {
        suspendCancellableCoroutine { continuation ->
            val callback = object : Choreographer.FrameCallback {
                override fun doFrame(timeNanos: Long) {
                    if (!continuation.isActive) return
                    vsyncTimes.add(timeNanos)
                    if (lastDisplayPoll == Long.MIN_VALUE || timeNanos - lastDisplayPoll >= 250_000_000L) {
                        activeModes.add(display.mode.refreshRate)
                        reportedRates.add(display.refreshRate)
                        lastDisplayPoll = timeNanos
                    }
                    if (athlete.presentedFrames != lastSeen) {
                        updateTimes.add(timeNanos)
                        lastSeen = athlete.presentedFrames
                    }
                    if (SystemClock.elapsedRealtimeNanos() >= sampledUntil) continuation.resume(Unit)
                    else choreographer.postFrameCallback(this)
                }
            }
            choreographer.postFrameCallback(callback)
            continuation.invokeOnCancellation { choreographer.removeFrameCallback(callback) }
        }
    }
    val seconds = (vsyncTimes.last() - vsyncTimes.first()) / 1e9
    val afterFrames = athlete.presentedFrames
    val after = stats()
    val pauseWasAvailable = nodes().any { it.text == "일시정지" }
    val clock = nodes().firstOrNull { it.text?.matches(Regex("""\d+:\d\d(?:\.\d)? / \d+:\d\d(?:\.\d)?""")) == true }?.text
    if (pauseWasAvailable) tap("일시정지")
    delay(160)
    val paused = stats()
    delay(200)
    val pausedAgain = stats()
    check(nodes().any { it.text == "재생" } && paused.toString() == pausedAgain.toString())
    fun gaps(times: List<Long>): JSONObject {
        val ms = times.zipWithNext { a, b -> (b - a) / 1e6 }.sorted()
        if (ms.isEmpty()) return JSONObject()
        return JSONObject().apply {
            put("p50", ms[(ms.lastIndex * .5).toInt()]); put("p95", ms[(ms.lastIndex * .95).toInt()]); put("max", ms.last())
        }
    }
    return JSONObject().apply {
        put("virtualDisplay", virtual)
        put("displayId", display.displayId)
        put("supportedMaxHz", display.supportedModes.maxOf { it.refreshRate }.toDouble())
        put("activeModeHz", JSONArray(activeModes.map { it.toDouble() }))
        put("reportedDisplayHz", JSONArray(reportedRates.map { it.toDouble() }))
        put("playedThroughoutWindow", pauseWasAvailable)
        put("playheadWhenMeasured", clock)
        put("measurementSeconds", seconds)
        put("clickToFirstTextureUpdateMs", startupMs)
        put("vsyncCallbackHz", (vsyncTimes.size - 1) / seconds)
        put("textureUpdatesPerSecond", (afterFrames - beforeFrames) / seconds)
        put("vsyncGapMs", gaps(vsyncTimes)); put("sampledTextureGapMs", gaps(updateTimes))
        put("motionStatsBefore", before); put("motionStatsAfter", after)
        put("pausedStatsStable", true)
    }.toString()
}

/** Exercise the production viewer at a narrow width while source samples alternate measured / held. */
private suspend fun exerciseViewer(view: ComposeView, estimatedRacket: Boolean): String {
    val observed = AtomicInteger()
    val held = AtomicInteger()
    val points = List(33) { id ->
        val y = when (id) { 11, 12 -> -.45; 13, 14 -> -.2; 25, 26 -> .4; 27, 28 -> .8; else -> .0 }
        MotionLandmark(if (id % 2 == 0) -.15 else .15, y, 0.0, .95)
    }
    val source = object : MotionFrameSource {
        override val durationUs = 12_000_000L
        override fun frameAt(positionUs: Long): MotionFrame? {
            if (positionUs / 200_000 % 2 == 0L) {
                observed.incrementAndGet()
                return MotionFrame(positionUs, points)
            }
            held.incrementAndGet()
            return null
        }
        override fun referenceFrameAt(positionUs: Long) = MotionFrame(positionUs / 400_000 * 400_000, points)
    }
    fun nodes() = view.descendants().filterIsInstance<RootForTest>().firstOrNull()?.semanticsOwner?.rootSemanticsNode?.descendants().orEmpty().toList()
    fun sliderBounds(tree: List<SemanticsNode>) = tree.single {
        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("아바타 재생 위치") == true
    }.boundsInRoot
    fun avatarBounds(): android.graphics.Rect {
        val surface = view.descendants().filterIsInstance<AthleteSurfaceView>().single()
        val xy = IntArray(2)
        surface.getLocationInWindow(xy)
        return android.graphics.Rect(xy[0], xy[1], xy[0] + surface.width, xy[1] + surface.height)
    }
    fun tap(node: SemanticsNode) = check(node.config[SemanticsActions.OnClick].action?.invoke() == true)
    var expectedAvatarWidthPx = 0
    view.setContent {
        MaterialTheme {
            Box(Modifier.fillMaxSize()) {
                // Children of the outer Box have zero minWidth, unlike the Activity content root.
                Box(Modifier.width(300.dp)) {
                    expectedAvatarWidthPx = with(LocalDensity.current) { 300.dp.roundToPx() - 2 * 20.dp.roundToPx() }
                    MotionPreviewViewer(source, null, 0, null, if (estimatedRacket) "테니스" else null, null, null, {})
                }
            }
        }
    }
    // Composition publishes semantics before AndroidView has its first nonzero native layout.
    // Do not use those transient zero bounds (or the opening window animation) as the baseline.
    var lastSlider = Rect.Zero
    var lastAvatar = android.graphics.Rect()
    var stableLayouts = 0
    repeat(80) {
        if (stableLayouts < 4) {
            delay(100)
            val tree = nodes()
            if (tree.any { it.text == "재생" }) {
                val slider = sliderBounds(tree)
                val avatar = avatarBounds()
                stableLayouts = if (slider.width > 0 && slider.height > 0 && !avatar.isEmpty &&
                    slider == lastSlider && avatar == lastAvatar) stableLayouts + 1 else 0
                lastSlider = slider
                lastAvatar = avatar
            }
        }
    }
    check(stableLayouts >= 4) { "Window did not lay out the viewer: slider=$lastSlider avatar=$lastAvatar view=${view.width}x${view.height}" }
    val baseline = lastSlider
    val baselineAvatar = lastAvatar
    check(baselineAvatar.width() == expectedAvatarWidthPx) {
        "Viewer was not constrained to 300dp: expected avatar width $expectedAvatarWidthPx, got $baselineAvatar"
    }
    tap(nodes().single { it.text == "재생" })
    val offsets = mutableSetOf<Rect>()
    val clocks = mutableSetOf<String>()
    withTimeout(8_000L) { while (nodes().none { it.text == "일시정지" }) delay(50) }
    repeat(20) {
        delay(100)
        val tree = nodes()
        offsets += sliderBounds(tree)
        check(avatarBounds() == baselineAvatar) { "Avatar moved: $baselineAvatar -> ${avatarBounds()}" }
        if (estimatedRacket) check(view.descendants().filterIsInstance<AthleteSurfaceView>().single().racketVisible) {
            "Explicit tennis lost the estimated racket while playing without a track"
        }
        check(tree.any { it.text == "일시정지하면 이 장면의 관측 정보를 볼 수 있어요." }) {
            "Running status missing. Text=${tree.mapNotNull { it.text }}"
        }
        check(tree.none { it.text?.contains("관측 자세(") == true }) { "Frame-specific status appeared during playback" }
        clocks += checkNotNull(tree.singleOrNull { it.text?.matches(Regex("""\d+:\d\d / \d+:\d\d""")) == true }?.text)
    }
    check(offsets == setOf(baseline) && clocks.size >= 2 && observed.get() > 0 && held.get() > 0) {
        "Expected steady slider $baseline across moving/held poses: bounds=$offsets clocks=$clocks observed=$observed held=$held"
    }
    tap(nodes().single { it.text == "일시정지" })
    withTimeout(8_000L) { while (nodes().none { it.text == "재생" }) delay(50) }
    check(avatarBounds() == baselineAvatar && sliderBounds(nodes()) == baseline && nodes().none { it.text?.startsWith("일시정지하면") == true }) {
        "Pause changed bounds or kept running status: avatar=${avatarBounds()} slider=${sliderBounds(nodes())}"
    }
    // Exercise the production selector: a remembered new view must replace AndroidView's native child.
    // Comparing only recoloured GLB bytes would not detect a stale factory/view identity.
    val preferences = view.context.getSharedPreferences("avatar-style", Context.MODE_PRIVATE)
    val previousKey = preferences.getString("outfit-v1", null)
    val previous = AthleteOutfit.fromKey(previousKey)
    val alternate = if (previous == AthleteOutfit.Navy) AthleteOutfit.Coral else AthleteOutfit.Navy
    suspend fun chooseOutfit(preset: AthleteOutfit) {
        val old = view.descendants().filterIsInstance<AthleteSurfaceView>().single()
        tap(nodes().first { it.text == preset.label && it.config.getOrNull(SemanticsActions.OnClick) != null })
        withTimeout(8_000) {
            while (true) {
                val current = view.descendants().filterIsInstance<AthleteSurfaceView>().singleOrNull()
                if (current != null && current !== old && current.parent != null && current.presentedFrames > 0) {
                    check(old.parent == null) { "Closed old athlete remained the AndroidView child" }
                    break
                }
                delay(32)
            }
        }
        check(preferences.getString("outfit-v1", null) == preset.key)
    }
    try { chooseOutfit(alternate); chooseOutfit(previous) }
    finally {
        check(withContext(Dispatchers.IO) {
            preferences.edit().apply { if (previousKey == null) remove("outfit-v1") else putString("outfit-v1", previousKey) }.commit()
        })
    }
    repeat(2) {
        tap(nodes().single { it.text == "기존 모델과 비교" })
        withTimeout(8_000) {
            while (view.descendants().filterIsInstance<MotionSurfaceView>().singleOrNull()?.width?.let { it > 0 } != true) delay(32)
        }
        val rightWidth = view.descendants().filterIsInstance<MotionSurfaceView>().single().width
        check(kotlin.math.abs(avatarBounds().width() - rightWidth) <= 1 && rightWidth > 0)
        tap(nodes().single { it.text == "모델 비교 닫기" })
        withTimeout(5_000) { while (view.descendants().any { it is MotionSurfaceView } || avatarBounds() != baselineAvatar) delay(32) }
    }
    return "PASS widthDp=300 estimatedRacket=$estimatedRacket outfitNativeReplacementCycles=2 pairedViewportCycles=2 avatarBounds=$baselineAvatar sliderBounds=$baseline runningBounds=${offsets.size} distinctClocks=${clocks.size} measured=${observed.get()} held=${held.get()}"
}
