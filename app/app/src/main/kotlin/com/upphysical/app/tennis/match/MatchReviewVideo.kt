package com.upphysical.app.tennis.match

import android.net.Uri
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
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
import kotlin.math.abs

internal class MatchPlayer(val player: ExoPlayer) {
    var positionMs by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)
    var ratio by mutableFloatStateOf(16f/9f)
    var playing by mutableStateOf(false)
    var frameGate by mutableStateOf(ManualFrameGate())
    val ready get()=frameGate.ready
    val rendered get()=frameGate.rendered
    var error by mutableStateOf<String?>(null)
    fun seek(ms: Long) {
        player.pause()
        if(ms==player.currentPosition && frameGate.canMark) return
        frameGate=frameGate.onSeek(); player.seekTo(ms); positionMs=ms
    }
}

@Composable
internal fun rememberMatchPlayer(uri: Uri): MatchPlayer {
    val context=LocalContext.current.applicationContext
    val owner=LocalLifecycleOwner.current
    val state=remember(uri) { MatchPlayer(ExoPlayer.Builder(context,DefaultRenderersFactory(context).setEnableDecoderFallback(true)).build()) }
    DisposableEffect(state) {
        val player=state.player
        val listener=object: Player.Listener {
            override fun onPlayerError(error: PlaybackException) { state.error="영상을 재생할 수 없습니다. 원본 읽기 권한과 형식을 확인해 주세요"; state.frameGate=state.frameGate.onError() }
            override fun onRenderedFirstFrame() { state.frameGate=state.frameGate.onFrameRendered() }
            override fun onPlaybackStateChanged(playbackState: Int) {
                state.frameGate=state.frameGate.onReady(playbackState==Player.STATE_READY || playbackState==Player.STATE_ENDED)
                state.durationMs=player.duration.coerceAtLeast(0); state.positionMs=player.currentPosition
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) { state.playing=isPlaying }
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                val ratio=videoSize.width*videoSize.pixelWidthHeightRatio/videoSize.height
                if(ratio.isFinite() && ratio in .01f..100f && videoSize.width>0 && videoSize.height>0) state.ratio=ratio
                else { state.error="영상의 표시 비율을 확인할 수 없습니다"; state.frameGate=state.frameGate.onError() }
            }
        }
        player.addListener(listener); player.setSeekParameters(SeekParameters.EXACT)
        val source=ProgressiveMediaSource.Factory(localMediaDataSource(context,uri)).createMediaSource(MediaItem.fromUri(uri))
        player.setMediaSource(source); player.prepare()
        onDispose { player.removeListener(listener); player.release() }
    }
    DisposableEffect(owner,state) {
        val observer=LifecycleEventObserver { _,event -> if(event==Lifecycle.Event.ON_STOP) state.player.pause() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(state.playing) {
        while(state.playing) { state.positionMs=state.player.currentPosition; delay(100) }
        state.positionMs=state.player.currentPosition
    }
    return state
}

@Composable
internal fun MatchVideoCanvas(state: MatchPlayer,review: MatchReview,enabled: Boolean,onTap: (ImagePoint)->Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().background(Color.Black),contentAlignment=Alignment.Center) {
        val height=minOf(maxWidth/state.ratio,280.dp)
        // Pointer coordinates belong to the exact displayed video rectangle, not its black letterbox.
        Box(Modifier.size(height*state.ratio,height)) {
            AndroidView(factory={ TextureView(it).apply { state.player.setVideoTextureView(this) } },modifier=Modifier.fillMaxSize())
            Canvas(Modifier.fillMaxSize().pointerInput(enabled,review,state.positionMs) {
                if(enabled) detectTapGestures { p ->
                    if(size.width>0 && size.height>0) onTap(ImagePoint(p.x.toDouble()/size.width,p.y.toDouble()/size.height))
                }
            }) {
                fun location(p: ImagePoint)=Offset((p.x*size.width).toFloat(),(p.y*size.height).toFloat())
                val points=review.courtCorners
                points.zipWithNext().forEach { (a,b) -> drawLine(Color.Yellow,location(a),location(b),3f) }
                if(points.size==4) drawLine(Color.Yellow,location(points.last()),location(points.first()),3f)
                points.forEach { drawCircle(Color.Yellow,7f,location(it)) }
                review.players.filter { abs(it.positionMs-state.positionMs)<=100 }.forEach {
                    drawCircle(if(it.playerId.startsWith("A")) Color.Cyan else Color.Magenta,8f,location(it.point))
                }
                review.events.filter { abs(it.positionMs-state.positionMs)<=100 }.forEach {
                    drawCircle(if(it.kind==EventKind.BOUNCE) Color.Green else Color.Red,6f,location(it.point))
                }
            }
        }
    }
}
