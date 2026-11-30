package com.upphysical.app.share

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import com.upphysical.app.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private fun View.clipDescendants(): Sequence<View> = sequence {
    yield(this@clipDescendants)
    if (this@clipDescendants is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).clipDescendants())
}

/** Real production ExoPlayer preview, not a second implementation of AndroidView lifecycle. */
internal suspend fun verifyShareClipPreviewReplacement(test: Instrumentation, source: Uri, exported: Uri): String {
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
    return withContext(Dispatchers.Main) {
        val view = ComposeView(activity)
        activity.setContentView(view)
        var uri by mutableStateOf(source)
        var range by mutableStateOf<ClipRange?>(ClipRange(1_000, 2_000))
        var rendered = 0
        var error = false
        fun texture() = view.clipDescendants().filterIsInstance<TextureView>().singleOrNull()
        suspend fun awaitFrame(before: Int, previous: TextureView?, expectGreen: Boolean) = withTimeout(10_000) {
            while (true) {
                check(!error) { "Production clip preview failed to decode" }
                val current = texture()
                if (current != null && current !== previous && current.isAvailable && current.width > 0 && rendered > before) {
                    val bitmap = current.bitmap
                    if (bitmap != null) {
                        val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                        bitmap.recycle()
                        val correct = if (expectGreen) Color.green(pixel) > Color.red(pixel) + 50 && Color.green(pixel) > Color.blue(pixel) + 50
                            else Color.red(pixel) > Color.green(pixel) + 50 && Color.red(pixel) > Color.blue(pixel) + 50
                        if (correct) {
                            check(previous == null || previous.parent == null) { "Released player kept the old TextureView attached" }
                            return@withTimeout current
                        }
                    }
                }
                delay(32)
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
        try {
            view.setContent { MaterialTheme { ClipVideoPreview(uri, range, onRendered = { rendered++ }, onError = { error = true }) } }
            var previous = awaitFrame(0, null, true)
            repeat(2) {
                var before = rendered
                uri = exported; range = null
                previous = awaitFrame(before, previous, true)
                before = rendered
                uri = source; range = ClipRange(0, 1_000)
                previous = awaitFrame(before, previous, false)
            }
            "PASS source-export-sourceCycles=2 nativeTextureReplacement=4 actualFirstFrames=$rendered greenAndRedSourcePixels=verified"
        } finally { activity.finish() }
    }
}
