package com.upphysical.app.motionviewer

import android.content.Context
import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.GLES20
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.pose.LocalMotionRepository
import com.upphysical.motion.AvatarGeometry
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionLandmark
import com.upphysical.app.tennis.TennisSceneFrame
import com.upphysical.app.pose.TransferTrack
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Render a three-second comparison from saved joints only; no camera or gallery URI is opened. */
internal fun renderPlaybackFixture(context: Context, id: String, startMs: Long): String {
    val manifest = CaptureRepository(context).store.read(id)
    val source = checkNotNull(LocalMotionRepository(context).openSaved(manifest))
    require(startMs >= 0 && startMs <= (source.durationUs / 1000) - 3000)
    val size = 480
    return withFixtureGl(size) { renderer ->
        val pixels = ByteBuffer.allocateDirect(size * size * 4).order(ByteOrder.nativeOrder())
        val bitmap = Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
        val archive = File(context.cacheDir, "qa-avatar-frames.zip")
        try {
            ZipOutputStream(archive.outputStream().buffered()).use { zip ->
                zip.setLevel(0)
                repeat(180) { n ->
                    val t = startMs * 1000 + n * 1_000_000L / 60
                    renderer.pose = source.viewerPoseAt(t).avatar
                    renderer.onDrawFrame(null)
                    pixels.clear()
                    GLES20.glReadPixels(0,0,size,size,GLES20.GL_RGBA,GLES20.GL_UNSIGNED_BYTE,pixels)
                    check(GLES20.glGetError() == GLES20.GL_NO_ERROR)
                    pixels.rewind()
                    bitmap.copyPixelsFromBuffer(pixels)
                    zip.putNextEntry(ZipEntry("%03d.png".format(java.util.Locale.ROOT,n)))
                    check(bitmap.compress(Bitmap.CompressFormat.PNG,100,zip))
                    zip.closeEntry()
                }
            }
        } finally { bitmap.recycle() }
        "PASS frames=180 fps=60 size=$size startMs=$startMs " +
            playbackMetrics(source, LocalMotionRepository(context).transfer(manifest)) + " " + legContinuityMetrics(source)
    }
}

/** Count non-background pixels with the production renderer at every recorded PTS. No images are persisted. */
internal fun visibleAvatarFrames(source: MotionFrameSource): String = withFixtureGl(192) { renderer ->
    val pixelCount = 192 * 192
    val rgba = ByteBuffer.allocateDirect(pixelCount * 4).order(ByteOrder.nativeOrder()).asIntBuffer()
    fun draw() {
        renderer.onDrawFrame(null)
        rgba.rewind()
        GLES20.glReadPixels(0, 0, 192, 192, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, rgba)
        check(GLES20.glGetError() == GLES20.GL_NO_ERROR)
    }
    draw()
    val background = IntArray(pixelCount)
    rgba.rewind()
    rgba.get(background)
    var pts = -1L
    var total = 0
    var nonblank = 0
    var fewest = pixelCount
    while (true) {
        val next = source.nextRecordedUs(pts, source.durationUs) ?: break
        check(next > pts)
        pts = next
        val state = source.viewerPoseAt(pts)
        renderer.setTimedPose(state.avatar, state.referenceUs ?: pts)
        draw()
        var changed = 0
        for (i in background.indices) if (rgba.get(i) != background[i]) changed++
        if (changed > 0) nonblank++
        fewest = minOf(fewest, changed)
        total++
    }
    "visiblePixelsFrames=$nonblank/$total minChangedPixels=$fewest"
}

internal inline fun <T> withFixtureGl(size: Int, draw: (AvatarRenderer) -> T): T {
    val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    check(EGL14.eglInitialize(display, IntArray(1), 0, IntArray(1), 0))
    val config = arrayOfNulls<android.opengl.EGLConfig>(1)
    val count = IntArray(1)
    val attrs = intArrayOf(EGL14.EGL_SURFACE_TYPE,EGL14.EGL_PBUFFER_BIT,EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,
        EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_DEPTH_SIZE,16,EGL14.EGL_NONE)
    check(EGL14.eglChooseConfig(display, attrs, 0, config, 0, 1, count, 0) && count[0] > 0)
    val gl = EGL14.eglCreateContext(display, config[0], EGL14.EGL_NO_CONTEXT,
        intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE),0)
    val surface = EGL14.eglCreatePbufferSurface(display,config[0],intArrayOf(EGL14.EGL_WIDTH,size,EGL14.EGL_HEIGHT,size,EGL14.EGL_NONE),0)
    try {
        check(EGL14.eglMakeCurrent(display,surface,surface,gl))
        val renderer = AvatarRenderer { error(it) }
        renderer.onSurfaceCreated(null,null)
        renderer.onSurfaceChanged(null,size,size)
        return draw(renderer)
    } finally {
        EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display,surface)
        EGL14.eglDestroyContext(display,gl)
        EGL14.eglTerminate(display)
    }
}

/** Compare identical poses with and without equipment at the same projection, on the device GPU. */
internal fun renderTennisFixture(
    context: Context, source: MotionFrameSource, frames: List<TennisSceneFrame>,
): String {
    val size = 480
    return withFixtureGl(size) { renderer ->
        renderer.inspectingRacket = true
        val pixels = ByteBuffer.allocateDirect(size * size * 4).order(ByteOrder.nativeOrder())
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val counts = mutableListOf<Int>()
        fun read(): ByteArray {
            renderer.onDrawFrame(null)
            pixels.clear()
            GLES20.glReadPixels(0, 0, size, size, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
            check(GLES20.glGetError() == GLES20.GL_NO_ERROR)
            pixels.rewind()
            return ByteArray(pixels.capacity()).also { pixels.get(it); pixels.rewind() }
        }
        val archive = File(context.cacheDir, "qa-tennis-avatar.zip")
        try {
            ZipOutputStream(archive.outputStream().buffered()).use { zip ->
                for (frame in frames) {
                    val sample = source.displaySampleAt(frame.positionUs)
                    val pose = AvatarGeometry.build(sample?.frame, recoveredJoints = sample?.recoveredJoints.orEmpty())
                    val direction = racketDirection(frame, source.frameAt(frame.positionUs))
                    renderer.setTimedPose(pose, frame.positionUs)
                    renderer.racketDirection = null
                    val before = read()
                    renderer.racketDirection = direction
                    val after = read()
                    val changed = (before.indices step 4).count { i ->
                        before[i] != after[i] || before[i + 1] != after[i + 1] || before[i + 2] != after[i + 2]
                    }
                    counts += changed
                    check(direction != null || changed == 0)
                    bitmap.copyPixelsFromBuffer(pixels)
                    zip.putNextEntry(ZipEntry("${frame.positionUs}.png"))
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, zip))
                    zip.closeEntry()
                }
            }
        } finally {
            bitmap.recycle()
        }
        val visible = counts.count { it >= 12 }
        check(visible > 0) { "Racket geometry changed no visible pixels at the served ball" }
        "visible=$visible/${frames.size} changedPixels=$counts"
    }
}

// Pair at identical measured timestamps; midpoint residual also contains real acceleration.
private fun playbackMetrics(source: MotionFrameSource, track: TransferTrack): String {
    val before = mutableListOf<Double>()
    val after = mutableListOf<Double>()
    val oldLengthChanges = mutableListOf<Double>()
    val newLengthChanges = mutableListOf<Double>()
    val times = track.index.chunks.indices.asSequence().flatMap { track.chunk(it).frames.asSequence() }
        .take(4000).map { it.timestampUs }
    val joints = listOf(11,12,13,14,15,16,23,24,25,26,27,28)
    fun residual(a: MotionLandmark, b: MotionLandmark, c: MotionLandmark, t: Double): Double {
        val dx = b.x - (a.x + t * (c.x-a.x))
        val dy = b.y - (a.y + t * (c.y-a.y))
        val dz = b.z - (a.z + t * (c.z-a.z))
        return 1000 * kotlin.math.sqrt(dx*dx + dy*dy + dz*dz)
    }
    for ((a,b,c) in times.windowed(3)) {
        if (maxOf(b-a,c-b)>70_000L) continue
        val raw = listOf(a,b,c).map { source.frameAt(it)?.landmarks }
        val smooth = listOf(a,b,c).map { source.displaySampleAt(it)?.frame?.landmarks }
        val old = listOf(a,b).map { source.playbackFrameAt(it)?.landmarks }
        for (child in listOf(13,14,15,16,25,26,27,28)) {
            val parent = child - 2
            fun length(points: List<MotionLandmark>?): Double? {
                if (points == null || minOf(points[child].visibility, points[parent].visibility) < .6) return null
                val p = points[child]
                val q = points[parent]
                return 1000 * kotlin.math.hypot(kotlin.math.hypot(p.x-q.x, p.y-q.y), p.z-q.z)
            }
            val oldA = length(old[0]) ?: continue
            val oldB = length(old[1]) ?: continue
            val newA = length(smooth[0]) ?: continue
            val newB = length(smooth[1]) ?: continue
            oldLengthChanges += kotlin.math.abs(oldA-oldB)
            newLengthChanges += kotlin.math.abs(newA-newB)
        }
        val t = (b-a).toDouble()/(c-a)
        for (j in joints) {
            if ((raw + smooth).any { (it?.get(j)?.visibility ?: 0.0) < .6 }) continue
            before += residual(raw[0]!![j],raw[1]!![j],raw[2]!![j],t)
            after += residual(smooth[0]!![j],smooth[1]!![j],smooth[2]!![j],t)
        }
    }
    if (before.isEmpty()) return "no paired joints"
    fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        return (sorted[(sorted.size-1)/2] + sorted[sorted.size/2])/2
    }
    fun p95(values: List<Double>) = values.sorted().getOrNull((kotlin.math.ceil(values.size * .95).toInt() - 1))
    return "jointTriples=${before.size} rawMedianMm=${median(before)} displayMedianMm=${median(after)} " +
        "bonePairs=${oldLengthChanges.size} oldLengthChangeP95Mm=${p95(oldLengthChanges)} newLengthChangeP95Mm=${p95(newLengthChanges)}"
}

// Count coverage on a common 60 Hz display clock, including the long blank leading/trailing spans.
private fun legContinuityMetrics(source: MotionFrameSource): String {
    val ticks = minOf(source.durationUs * 60 / 1_000_000 + 1, 3600L)
    var originalVisible = 0
    var viewerPoses = 0
    var referencePoses = 0
    var displayVisible = 0
    var bridged = 0
    var recoveredTicks = 0
    var recoveredWithGuide = 0
    var estimated = 0
    var neutral = 0
    var originalBothCalves = 0
    var firstBridge: Long? = null
    for (n in 0 until ticks) {
        val t = n * 1_000_000 / 60
        val old = AvatarGeometry.build(source.playbackFrameAt(t), includeLegGuides = false)
        val viewer = source.viewerPoseAt(t)
        if (viewer.avatar.joints.isNotEmpty() || viewer.avatar.head != null) viewerPoses++
        if (viewer.referenceUs != null) referencePoses++
        val sample = source.displaySampleAt(t)
        val pose = AvatarGeometry.build(sample?.frame, recoveredJoints = sample?.recoveredJoints.orEmpty())
        if (!sample?.recoveredJoints.isNullOrEmpty()) {
            recoveredTicks++
            val ids = sample!!.recoveredJoints
            if ((pose.estimatedArms + pose.estimatedLegs).any { it.fromId in ids || it.toId in ids }) recoveredWithGuide++
        }
        if (old.joints.isNotEmpty() || old.head != null) originalVisible++
        if (pose.joints.isNotEmpty() || pose.head != null) displayVisible++
        if (sample?.inferred == true) {
            bridged++
            if (firstBridge == null) firstBridge = t
        }
        if (old.segments.count { it.fromId == 25 || it.fromId == 26 } == 2) originalBothCalves++
        if (pose.estimatedLegs.isNotEmpty()) estimated++
        if (pose.neutralLegs.isNotEmpty()) neutral++
    }
    return "ticks=$ticks viewerVisible=$viewerPoses referenceTicks=$referencePoses strictVisible=$originalVisible displayVisible=$displayVisible bridged=$bridged " +
        "recoveredJointTicks=$recoveredTicks recoveredGuideTicks=$recoveredWithGuide firstBridgeUs=$firstBridge strictBothCalves=$originalBothCalves estimatedLegTicks=$estimated neutralLegTicks=$neutral"
}
