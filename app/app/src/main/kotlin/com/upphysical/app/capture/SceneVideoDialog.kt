package com.upphysical.app.capture

import android.net.Uri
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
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
import com.upphysical.app.pose.localMediaDataSource
import kotlinx.coroutines.delay

@Composable
internal fun SceneVideoDialog(uri: Uri, onDismiss: () -> Unit, onWholeVideo: () -> Unit, onScene: (Long) -> Unit) {
    val context = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    val player = remember(uri) {
        ExoPlayer.Builder(context, DefaultRenderersFactory(context).setEnableDecoderFallback(true)).build()
    }
    var positionMs by rememberSaveable(uri) { mutableLongStateOf(0L) }
    var durationMs by remember(uri) { mutableLongStateOf(0L) }
    var playing by remember(uri) { mutableStateOf(false) }
    var ready by remember(uri) { mutableStateOf(false) }
    var rendered by remember(uri) { mutableStateOf(false) }
    var error by remember(uri) { mutableStateOf(false) }
    var ratio by remember(uri) { mutableFloatStateOf(16f / 9f) }
    var scrubbingMs by remember(uri) { mutableStateOf<Long?>(null) }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(errorReason: PlaybackException) { error = true; ready = false }
            override fun onRenderedFirstFrame() { rendered = true }
            override fun onPlaybackStateChanged(state: Int) {
                ready = state == Player.STATE_READY || state == Player.STATE_ENDED
                durationMs = player.duration.coerceAtLeast(0L)
                positionMs = player.currentPosition
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    ratio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                }
            }
        }
        val startMs = positionMs
        player.addListener(listener)
        player.setSeekParameters(SeekParameters.EXACT)
        val source = ProgressiveMediaSource.Factory(localMediaDataSource(context, uri)).createMediaSource(MediaItem.fromUri(uri))
        player.setMediaSource(source, startMs)
        player.prepare()
        player.play()
        onDispose { player.removeListener(listener); player.release() }
    }
    DisposableEffect(owner, player) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) player.pause() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(playing) {
        while (playing) { positionMs = player.currentPosition; delay(120) }
        positionMs = player.currentPosition
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("영상 재생 · 장면 선택") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (error) {
                    Text("원본을 재생할 수 없어요. 전체 영상에서 장면을 넘기며 사람을 선택할 수 있어요.")
                    OutlinedButton(onClick = onWholeVideo) { Text("전체 영상에서 사람 선택") }
                } else {
                    BoxWithConstraints(Modifier.fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
                        val height = minOf(maxWidth / ratio, 240.dp)
                        AndroidView(factory = { TextureView(it).apply { player.setVideoTextureView(this) } },
                            modifier = Modifier.size(height * ratio, height))
                    }
                    val shownMs = scrubbingMs ?: positionMs
                    Text("${secondsLabel(shownMs)}초 / ${secondsLabel(durationMs)}초", style = MaterialTheme.typography.labelMedium)
                    Slider(value = if (durationMs > 0) (shownMs.toDouble() / durationMs).toFloat().coerceIn(0f, 1f) else 0f,
                        enabled = durationMs > 1 && player.isCurrentMediaItemSeekable,
                        onValueChange = {
                            player.pause()
                            scrubbingMs = (it.toDouble() * durationMs).toLong().coerceIn(0, durationMs - 1)
                        }, onValueChangeFinished = {
                            scrubbingMs?.let { player.seekTo(it); positionMs = it }
                            scrubbingMs = null
                        })
                    OutlinedButton(enabled = ready, onClick = {
                        if (playing) player.pause() else {
                            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                            player.play()
                        }
                    }) { Text(if (playing) "일시정지" else "재생") }
                    Text("분석할 장면에서 아래 버튼을 누르세요. 앞뒤 최대 5초를 함께 분석해요.", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(enabled = rendered && ready && !error && scrubbingMs == null, onClick = {
                player.pause()
                onScene(player.currentPosition)
            }) { Text("이 장면 분석") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("닫기") } })
}
