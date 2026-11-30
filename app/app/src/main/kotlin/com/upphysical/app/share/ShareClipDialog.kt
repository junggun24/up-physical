package com.upphysical.app.share

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.upphysical.app.pose.localMediaDataSource
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Explicit local export; opening the editor never publishes or uploads an original. */
@Composable
internal fun ShareClipDialog(sourceUri: Uri, sourceSha256: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var source by remember(sourceUri) { mutableStateOf<ClipSourceInfo?>(null) }
    var start by remember(sourceUri) { mutableStateOf("0.000") }
    var end by remember(sourceUri) { mutableStateOf("") }
    var includeAudio by remember(sourceUri) { mutableStateOf(false) }
    var clip by remember(sourceUri) { mutableStateOf<ExportedClip?>(null) }
    var retainShared by remember(sourceUri) { mutableStateOf(false) }
    var exportJob by remember(sourceUri) { mutableStateOf<Job?>(null) }
    var busy by remember(sourceUri) { mutableStateOf(false) }
    var progress by remember(sourceUri) { mutableStateOf<Int?>(null) }
    var saving by remember(sourceUri) { mutableStateOf(false) }
    var previewRendered by remember(sourceUri) { mutableStateOf(false) }
    var previewRange by remember(sourceUri) { mutableStateOf<ClipRange?>(null) }
    var message by remember(sourceUri) { mutableStateOf<String?>(null) }
    val range = runCatching { clipRangeFromSeconds(start, end).also { it.validateFor(source?.durationMs ?: 0L) } }.getOrNull()
    fun discardClip() {
        if (!retainShared) clip?.file?.delete()
        clip = null
        retainShared = false
        previewRendered = false
    }
    LaunchedEffect(sourceUri) {
        try {
            val actual = withContext(Dispatchers.IO) { readClipSource(context, sourceUri) }
            source = actual
            val initial = ClipRange.initial(actual.durationMs)
            end = seconds(initial.endMs)
            previewRange = initial
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { message = "원본 영상을 읽을 수 없어요. 파일 위치와 읽기 권한을 확인해 주세요." }
    }
    DisposableEffect(sourceUri) {
        onDispose {
            exportJob?.cancel()
            if (!retainShared) clip?.file?.delete()
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { destination ->
        val current = clip
        if (destination != null && current != null) scope.launch {
            saving = true
            message = null
            try {
                saveClip(context, current.file, sourceUri, destination)
                message = "선택한 위치에 MP4를 저장했어요. 원본은 그대로예요."
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "저장하지 못했어요. 저장 위치와 여유 공간을 확인해 주세요." }
            finally { saving = false }
        }
    }
    Dialog(onDismissRequest = { exportJob?.cancel(); onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("SNS 짧은 영상", style = MaterialTheme.typography.headlineSmall)
                    TextButton(onClick = { exportJob?.cancel(); onDismiss() }, enabled = !saving) { Text("닫기") }
                }
                Text("원본에서 구간을 고르면 이 휴대폰에서 MP4를 만들어요. 서버에 보내지 않아요.")
                Text("최대 60초 · 원본 화면 비율 · 최대 세로 720px · H.264 MP4",
                    style = MaterialTheme.typography.bodySmall)
                val current = clip
                if (source != null) {
                    val previewUri = current?.let { Uri.fromFile(it.file) } ?: sourceUri
                    ClipVideoPreview(previewUri, if (current == null) previewRange else null,
                        onRendered = { previewRendered = current != null },
                        onError = { previewRendered = false; message = "미리보기를 재생하지 못했어요. 다시 만들거나 다른 구간을 선택해 주세요." })
                    Text(if (current == null) "원본 구간 미리보기" else "완성된 MP4 미리보기 · ${seconds(current.durationMs)}초 · ${if (current.hasAudio) "원본 소리 포함" else "무음"}",
                        style = MaterialTheme.typography.labelLarge)
                } else if (message == null) CircularProgressIndicator()
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(start, onValueChange = { discardClip(); start = it }, label = { Text("시작 (초)") },
                        enabled = !busy && !saving && source != null, modifier = Modifier.weight(1f), singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                    OutlinedTextField(end, onValueChange = { discardClip(); end = it }, label = { Text("종료 (초)") },
                        enabled = !busy && !saving && source != null, modifier = Modifier.weight(1f), singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                }
                source?.let { Text("원본 ${seconds(it.durationMs)}초 · 0.001초 단위로 입력", style = MaterialTheme.typography.bodySmall) }
                if (source != null && range == null) Text("원본 안에서 시작 < 종료, 길이 60초 이하로 입력해 주세요.", color = MaterialTheme.colorScheme.error)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = includeAudio, onCheckedChange = { discardClip(); includeAudio = it },
                        enabled = !busy && !saving && source?.hasAudio == true)
                    Text(if (source?.hasAudio == true) "원본 소리 포함" else "원본에 소리가 없어요")
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { discardClip(); previewRange = range }, enabled = range != null && !busy && !saving) { Text("구간 미리보기") }
                    Button(enabled = range != null && !busy && !saving, onClick = {
                        val selected = range ?: return@Button
                        discardClip()
                        busy = true
                        message = null
                        progress = null
                        exportJob = scope.launch {
                            try {
                                clip = LocalClipExporter(context.applicationContext).export(sourceUri, selected, includeAudio, sourceSha256) { progress = it }
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { message = "영상을 만들지 못했어요. 더 짧은 구간이나 다른 원본으로 시도해 주세요." }
                            finally { busy = false }
                        }
                    }) { Text(if (current == null) "MP4 만들기" else "다시 만들기") }
                }
                if (busy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text("휴대폰에서 만드는 중${progress?.let { " $it%" }.orEmpty()}")
                    TextButton(onClick = { exportJob?.cancel(); message = "만들기를 취소했어요. 원본은 그대로예요." }) { Text("만들기 취소") }
                }
                if (current != null) {
                    Text("공유 전에 다른 사람의 얼굴·위치·소리가 포함됐는지 확인하세요. 공개 범위는 공유할 앱에서 선택해요.",
                        style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = previewRendered && !saving, onClick = { save.launch("up-physical-clip.mp4") }) { Text(if (saving) "저장 중…" else "MP4 저장") }
                        OutlinedButton(enabled = previewRendered && !saving, onClick = {
                            try {
                                val uri = FileProvider.getUriForFile(context, "${context.packageName}.share-clips", current.file)
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = "video/mp4"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    clipData = ClipData.newUri(context.contentResolver, "짧은 운동 영상", uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(send, "짧은 영상 공유"))
                                retainShared = true
                            } catch (_: Exception) { message = "공유할 앱을 열지 못했어요. MP4 저장을 이용해 주세요." }
                        }) { Text("다른 앱으로 공유") }
                    }
                    if (!previewRendered) Text("완성된 MP4 미리보기가 나타나면 저장·공유할 수 있어요.", style = MaterialTheme.typography.bodySmall)
                }
                message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}

@Composable
internal fun ClipVideoPreview(uri: Uri, range: ClipRange?, onRendered: () -> Unit, onError: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    val rendered by rememberUpdatedState(onRendered)
    val error by rememberUpdatedState(onError)
    val player = remember(uri, range) {
        ExoPlayer.Builder(context, DefaultRenderersFactory(context).setEnableDecoderFallback(true)).build()
    }
    var playing by remember(player) { mutableStateOf(false) }
    var ready by remember(player) { mutableStateOf(false) }
    var aspect by remember(player) { mutableFloatStateOf(16f / 9f) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() { rendered(); ready = true }
            override fun onPlayerError(failure: PlaybackException) { ready = false; error() }
            override fun onIsPlayingChanged(value: Boolean) { playing = value }
            override fun onVideoSizeChanged(size: VideoSize) {
                if (size.width > 0 && size.height > 0) aspect = size.width * size.pixelWidthHeightRatio / size.height
            }
        }
        player.addListener(listener)
        val item = MediaItem.Builder().setUri(uri).apply {
            if (range != null) setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(range.startMs).setEndPositionMs(range.endMs).build())
        }.build()
        player.setMediaSource(DefaultMediaSourceFactory(localMediaDataSource(context, uri)).createMediaSource(item))
        player.prepare()
        onDispose { player.removeListener(listener); player.release() }
    }
    DisposableEffect(owner, player) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) player.pause() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
            val h = minOf(maxWidth / aspect, 260.dp)
            key(player) {
                AndroidView(factory = { TextureView(it).apply { player.setVideoTextureView(this) } }, modifier = Modifier.size(h * aspect, h))
            }
        }
        OutlinedButton(enabled = ready, onClick = {
            if (playing) player.pause() else {
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                player.play()
            }
        }) { Text(if (playing) "일시정지" else "미리보기 재생") }
    }
}

private fun seconds(ms: Long) = String.format(Locale.ROOT, "%.3f", ms / 1000.0)

private suspend fun saveClip(context: Context, source: File, original: Uri, destination: Uri) = withContext(Dispatchers.IO) {
    require(destination.scheme == "content" && destination != original) { "원본과 다른 저장 위치를 선택해 주세요." }
    try {
        val output = context.contentResolver.openOutputStream(destination, "w") ?: throw IOException("저장 위치를 열 수 없어요.")
        output.use { target ->
            source.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                var copied = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    target.write(buffer, 0, count)
                    copied += count
                }
                check(copied == source.length() && copied > 0) { "영상 파일을 끝까지 저장하지 못했어요." }
            }
        }
    } catch (failure: Exception) {
        // Only the newly chosen CreateDocument result; never delete the original.
        if (DocumentsContract.isDocumentUri(context, destination)) runCatching { DocumentsContract.deleteDocument(context.contentResolver, destination) }
        throw failure
    }
}
