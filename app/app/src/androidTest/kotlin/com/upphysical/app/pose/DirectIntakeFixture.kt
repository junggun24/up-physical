package com.upphysical.app.pose

import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.view.WindowManager
import android.view.View
import android.view.ViewGroup
import com.upphysical.app.motionviewer.AthleteSurfaceView
import androidx.lifecycle.ViewModelProvider
import com.upphysical.app.MainActivity
import com.upphysical.app.capture.CaptureViewModel
import com.upphysical.capture.CaptureEntry
import com.upphysical.capture.sha256
import java.io.DataOutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private fun View.findAthlete(): AthleteSurfaceView? {
    if (this is AthleteSurfaceView) return this
    if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).findAthlete()?.let { return it }
    return null
}

/** Open the actual activity and deliver the same content URI callback as Android's photo picker. */
internal suspend fun verifyDirectIntake(test: Instrumentation, serveCapture: String? = null): String {
    require(Build.VERSION.SDK_INT >= 29)
    val context = test.targetContext
    val resolver = context.contentResolver
    val unique = UUID.randomUUID()
    val external = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    val fixtureUri = checkNotNull(resolver.insert(external, ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, "up-physical-fixture-$unique.mp4")
        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        put(MediaStore.Video.Media.IS_PENDING, 1)
    }))
    val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val activity = try { test.startActivitySync(intent) as MainActivity } catch (error: Throwable) {
        resolver.delete(fixtureUri, null, null)
        throw error
    }
    val vm = withContext(Dispatchers.Main) {
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ViewModelProvider(activity)[CaptureViewModel::class.java]
    }
    val previousForm = vm.repository.savedForm()
    var fixtureSha: String? = null
    try {
        DataOutputStream(checkNotNull(resolver.openOutputStream(fixtureUri))).use { output ->
            val input = if (serveCapture == null) context.assets.open("samples/full-body-motion.mp4") else {
                val source = vm.repository.store.read(serveCapture)
                check(source.video.sha256 == "19f7a84b09d95b75ac877a4e16781ccc8ddc6f26abdf09f53900016c1b4b28e9")
                checkNotNull(resolver.openInputStream(vm.repository.sourceUri(serveCapture)))
            }
            input.use { it.copyTo(output) }
            // A valid ISO BMFF free box makes this capture unique even if the sample is already analyzed.
            output.writeInt(24)
            output.writeBytes("free")
            output.writeLong(unique.mostSignificantBits)
            output.writeLong(unique.leastSignificantBits)
        }
        check(resolver.update(fixtureUri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null) == 1)
        fixtureSha = sha256(checkNotNull(resolver.openInputStream(fixtureUri)))
        suspend fun selectAndWait() {
            withContext(Dispatchers.Main) { vm.importVideo(fixtureUri, createAvatar = true) }
            withTimeout(720_000L) {
                while (true) {
                    val opened = withContext(Dispatchers.Main) {
                        check(vm.personPicker == null) { "Single-person sample prompted for a selection" }
                        check(vm.notice?.contains("실패") != true) { vm.notice.orEmpty() }
                        vm.motionTarget?.sourceSha256 == fixtureSha
                    }
                    if (opened) break
                    delay(100)
                }
            }
        }
        selectAndWait()
        withTimeout(20_000L) {
            while (!withContext(Dispatchers.Main) { (activity.window.decorView.findAthlete()?.presentedFrames ?: 0L) > 0L }) delay(50)
        }
        val status = MotionAnalysisService.state.value
        check(status.phase == AnalysisPhase.Complete)
        val manifest = vm.repository.store.read(checkNotNull(status.captureId))
        check(manifest.video.sha256 == fixtureSha)
        val motions = LocalMotionRepository(context)
        check(motions.completedRange(manifest.captureId) == MotionRange() && motions.completedTarget(manifest.captureId) != null)
        val firstTrack = checkNotNull(com.upphysical.app.tennis.cachedRacketTrack(
            checkNotNull(motions.openSaved(manifest)), 0L)) { "Direct intake did not publish a racket scan" }
        if (serveCapture == null) check(firstTrack.count == 0) { "False racket on the equipment-free squat" }
        else check(firstTrack.count > 0) { "No racket on the tennis serve" }
        withContext(Dispatchers.Main) { vm.closeMotion() }
        val start = SystemClock.elapsedRealtime()
        selectAndWait()
        val reopenMs = SystemClock.elapsedRealtime() - start
        check(MotionAnalysisService.state.value.runId == status.runId)
        val copies = vm.repository.store.list().filterIsInstance<CaptureEntry.Ready>().count { it.manifest.video.sha256 == fixtureSha }
        check(copies == 1)
        return "PASS autoSelected=true defaultAthleteRendered=true fullDurationMs=${manifest.video.durationMs} captures=$copies racketObservations=${firstTrack.count} sameRun=true reselectMs=$reopenMs"
    } finally {
        withContext(Dispatchers.Main) { vm.closeMotion(); activity.finish() }
        // Identify this fixture solely by its freshly generated bytes, never a pre-existing user ID.
        vm.repository.store.list().filterIsInstance<CaptureEntry.Ready>().filter { it.manifest.video.sha256 == fixtureSha }
            .forEach { vm.repository.deleteCapture(it.id) }
        vm.repository.saveForm(previousForm)
        resolver.delete(fixtureUri, null, null)
    }
}
