package com.upphysical.app.motionviewer

import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import com.upphysical.app.capture.CaptureRepository
import com.upphysical.app.tennis.RacketPlayback
import com.upphysical.app.tennis.cachedRacketTrack
import com.upphysical.app.pose.LocalMotionRepository
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Production renderers, one pose/time/camera. Private display keeps the phone usable. */
internal fun renderAthleteComparison(
    context: Context, capture: String, corrected: Boolean = false, stabilized: Boolean = true,
    continuousEquipment: Boolean = false, startMs: Long = 0L, endMs: Long? = null,
    expectHeld: Boolean = false,
): String {
    val repository = LocalMotionRepository(context)
    val manifest = CaptureRepository(context).store.read(capture)
    val source = checkNotNull(repository.openSaved(manifest))
    val planner = if (corrected || stabilized) AthleteLandingPlanner.fromGlb(context.assets.open("athlete.glb").use { it.readBytes() },source) else null
    val track = when {
        corrected -> checkNotNull(cachedRacketTrack(source, repository.completedRange(capture).startUs))
        continuousEquipment -> runCatching { cachedRacketTrack(source, repository.completedRange(capture).startUs) }.getOrNull()
        else -> null
    }
    val playback = track?.let { RacketPlayback(it, source) }
    val showRacket = (corrected || continuousEquipment) && shouldDisplayRacket(manifest.activity.sport, (track?.count ?: 0) > 0)
    val evidence = StringBuilder("frame,pts_us,mode,visible,wrist,axis_x,axis_y,held,inferred,landing\n")
    val rigEvidence=StringBuilder("frame,pts_us,lower_reference,correction_degrees,isolated_repairs,protected_bones\n")
    var racketFrames = 0
    var landingFrames = 0
    var bodyFrames = 0
    var heldFrames = 0
    val heldReferences = mutableSetOf<Long>()
    val size = 448
    val fps = 30
    val startUs = Math.multiplyExact(startMs, 1_000L)
    val endUs = endMs?.let { Math.multiplyExact(it, 1_000L) } ?: minOf(source.durationUs, startUs + 10_000_000L)
    require(startUs >= 0 && endUs <= source.durationUs && endUs - startUs in 1..10_000_000L)
    val frames = (((endUs - startUs) * fps + 999_999) / 1_000_000).toInt()
    val reader = ImageReader.newInstance(size, size, PixelFormat.RGBA_8888, 3)
    reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(Looper.getMainLooper()))
    val manager = context.getSystemService(DisplayManager::class.java)
    val display = checkNotNull(manager.createVirtualDisplay("up-athlete-compare", size, size, 160,
        reader.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY))
    var presentation: Presentation? = null
    var athlete: AthleteSurfaceView? = null
    var failure: String? = null
    val archive = File(context.cacheDir, "athlete-comparison.zip")
    try {
        val right = runBlocking(Dispatchers.Main) {
            val dialog = Presentation(context, display.display)
            presentation = dialog
            dialog.window!!.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            AthleteSurfaceView(dialog.context) { failure = it }.also {
                athlete = it
                dialog.setContentView(it)
                dialog.show()
                dialog.window!!.setLayout(size, size)
                it.onResume()
                it.showCamera(0f, 8f, if (corrected) 4f else 3.2f)
                withTimeout(8000) { while (!it.isAvailable || it.width <= 0 || it.presentedFrames == 0L) { check(failure == null) { failure.orEmpty() }; delay(8) } }
            }
        }
        val bytes = ByteBuffer.allocateDirect(size * size * 4)
        val leftBitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val rightBitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val combined = Bitmap.createBitmap(size * 2, size + 42, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(combined)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 21f }
        var changes = 0
        var previous = 0
        try {
            withFixtureGl(size) { left ->
                ZipOutputStream(archive.outputStream().buffered()).use { zip ->
                    zip.setLevel(0)
                    for (i in 0 until frames) {
                        val us = startUs + i * 1_000_000L / fps
                        val displayPose = source.viewerPoseAt(us)
                        displayPose.referenceUs?.let { heldFrames++; heldReferences += it }
                        val pose = displayPose.avatar
                        val live = displayPose.referenceUs == null && pose.hasBody
                        val racket = displayPose.displayedRacket(us, playback, showEstimated = showRacket)
                        val direction = racket?.direction
                        val stable=if(stabilized)planner?.stable?.sampleAt(displayPose.referenceUs ?: us,if(displayPose.referenceUs==null)displayPose else null)else null
                        if (stable?.result?.transforms?.isNotEmpty() ?: pose.hasBody) bodyFrames++
                        val landing = if (live) planner?.correctionAt(us) else null
                        if(stable!=null)rigEvidence.appendLine("$i,$us,${stable.lowerReferenceWeight},${stable.correctionDegrees.entries.joinToString("|"){it.key+":"+it.value}},${stable.isolatedRepairs.joinToString("|")},${stable.protectedBones.joinToString("|")}")
                        if (landing != null) landingFrames++
                        left.pose = pose
                        left.onDrawFrame(null)
                        bytes.clear()
                        GLES20.glReadPixels(0, 0, size, size, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bytes)
                        check(GLES20.glGetError() == GLES20.GL_NO_ERROR)
                        bytes.rewind()
                        leftBitmap.copyPixelsFromBuffer(bytes)
                        runBlocking(Dispatchers.Main) {
                            // Fence both an already in-flight texture update and the requested
                            // pose. Existing showPose API remains compatible with the baseline APK.
                            repeat(2) {
                                val before = right.presentedFrames
                                if(stable!=null)right.showRigPose(pose,stable.result,landing,direction)else right.showPose(pose,landing,direction)
                                withTimeout(8000) { while (right.presentedFrames <= before) {
                                    check(failure == null) { failure.orEmpty() }
                                    delay(8)
                                } }
                            }
                            if (right.racketVisible) racketFrames++
                            if (corrected || continuousEquipment) evidence.appendLine(listOf(
                                i, us, racket?.mode?.name ?: "Unknown", right.racketVisible,
                                direction?.wristIndex ?: "", direction?.x ?: "", direction?.y ?: "",
                                displayPose.referenceUs != null, displayPose.sample?.inferred == true, landing != null,
                            ).joinToString(","))
                            checkNotNull(right.getBitmap(rightBitmap))
                        }
                        var signature = 1
                        for (y in 32 until size - 32 step 8) for (x in 32 until size - 32 step 8)
                            signature = 31 * signature + rightBitmap.getPixel(x, y)
                        if (i > 0 && signature != previous) changes++
                        previous = signature
                        canvas.drawColor(Color.rgb(22, 30, 37))
                        canvas.save()
                        canvas.translate(0f, size.toFloat())
                        canvas.scale(1f, -1f)
                        canvas.drawBitmap(leftBitmap, 0f, 0f, null)
                        canvas.restore()
                        canvas.drawBitmap(rightBitmap, size.toFloat(), 0f, null)
                        canvas.drawText("기존 모델", 16f, size + 29f, ink)
                        canvas.drawText("운동선수", size + 16f, size + 29f, ink)
                        canvas.drawText(java.lang.String.format(java.util.Locale.ROOT, "%.2f s", us / 1e6),
                            size * 2 - 85f, size + 29f, ink)
                        // Small review exports reduce wireless transfer overhead. Geometry counts come from the scene.
                        val extension = if (continuousEquipment) "jpg" else "png"
                        val format = if (continuousEquipment) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG
                        zip.putNextEntry(ZipEntry("%04d.$extension".format(java.util.Locale.ROOT, i)))
                        check(combined.compress(format, if (continuousEquipment) 94 else 100, zip))
                        zip.closeEntry()
                    }
                    if(stabilized) {
                        zip.putNextEntry(ZipEntry("rig-stability.csv"));zip.write(rigEvidence.toString().toByteArray(Charsets.UTF_8));zip.closeEntry()
                    }
                    if (corrected || continuousEquipment) {
                        zip.putNextEntry(ZipEntry("racket-playback.csv"))
                        zip.write(evidence.toString().toByteArray(Charsets.UTF_8))
                        zip.closeEntry()
                    }
                }
            }
            if (expectHeld) check(heldFrames == frames && heldReferences.size == 1) {
                "Expected one held reference, found $heldFrames held frames and ${heldReferences.size} references"
            }
            else check(changes > frames / 3) { "Athlete image changed only $changes times in $frames frames" }
            val expectedRacketFrames = if (showRacket) bodyFrames else 0
            if (continuousEquipment) check(bodyFrames > 0 && racketFrames == expectedRacketFrames) {
                "Racket in scene for $racketFrames of $bodyFrames body frames, eligible=$showRacket"
            }
            return "capture=$capture frames=$frames fps=$fps changed=$changes size=$size racket=$racketFrames body=$bodyFrames held=$heldFrames heldReferences=${heldReferences.size} observedRows=${track?.count ?: 0} landing=$landingFrames"
        } finally { combined.recycle(); rightBitmap.recycle(); leftBitmap.recycle() }
    } finally {
        runBlocking(Dispatchers.Main) { athlete?.close(); presentation?.dismiss() }
        display.release()
        reader.close()
    }
}
