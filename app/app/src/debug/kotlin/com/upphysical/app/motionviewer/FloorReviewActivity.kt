package com.upphysical.app.motionviewer

import android.net.Uri
import android.os.Bundle
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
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
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import com.upphysical.motion.AvatarGeometry
import com.upphysical.motion.AvatarPose
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionLandmark
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val REVIEW_DIR = "floor-3d-review-v1"
private val CASE_IDS = listOf("01-floor-seated", "02-floor-outdoor", "03-capoeira", "04-floor-long")
private val caseLabels = listOf("앉은 자세", "야외 바닥", "카포에이라", "15.2초 바닥")
private val skeletonMap = mapOf(
    11 to 11, 12 to 14, 13 to 12, 14 to 15, 15 to 13, 16 to 16,
    23 to 4, 24 to 1, 25 to 5, 26 to 2, 27 to 6, 28 to 3,
)
private val hidden = MotionLandmark(0.0, 0.0, 0.0, 0.0)

internal fun floorReviewFrame(timestamps: LongArray, positionUs: Long): Int {
    val result = timestamps.binarySearch(positionUs)
    return if (result >= 0) result else (-result - 2).coerceIn(0, timestamps.lastIndex)
}

internal fun floorReviewTimestamps(frameCount: Int, fps: Int, durationUs: Long): LongArray {
    require(fps == 25 || fps == 30 || fps == 60)
    require(frameCount in 2..600 && durationUs == frameCount * 1_000_000L / fps)
    return LongArray(frameCount) { it * 1_000_000L / fps }
}

private data class ComparisonFrame(val source: Int, val before: AvatarPose?, val improved: AvatarPose?)

private data class FloorReview(
    val video: File,
    val timestamps: LongArray,
    val frames: List<ComparisonFrame>,
    val durationUs: Long,
    val startUs: Long,
)

private fun JSONObject.pose(key: String, us: Long): AvatarPose? {
    if (isNull(key)) return null
    val xyz = getJSONArray(key)
    require(xyz.length() == 17)
    val landmarks = List(33) { id ->
        val joint = skeletonMap[id] ?: return@List hidden
        val point = xyz.getJSONArray(joint)
        require(point.length() == 3)
        val coordinates = List(3, point::getDouble)
        require(coordinates.all { it.isFinite() && kotlin.math.abs(it) <= 4.0 })
        MotionLandmark(coordinates[0], -coordinates[1], -coordinates[2], 1.0)
    }
    return AvatarGeometry.build(MotionFrame(us, landmarks), includeLegGuides = false)
}

private fun loadReviews(root: File): List<FloorReview> {
    fun file(name: String) = File(root, name).also {
        require(it.isFile && it.canonicalFile.parentFile == root.canonicalFile)
    }
    val manifest = file("reviews.json")
    require(manifest.length() in 1..2_000_000)
    val body = JSONObject(manifest.readText())
    require(body.getInt("version") == 1 && body.getString("coordinate_space") == "calibrated_hip_relative_graphics_m")
    val cases = body.getJSONArray("cases")
    require(cases.length() in 3..CASE_IDS.size)
    return CASE_IDS.take(cases.length()).mapIndexed { index, key ->
        val item = cases.getJSONObject(index)
        require(item.getString("id") == key)
        val video = file("$key.mp4")
        require(video.length() in 1..20_000_000)
        val duration = item.getLong("duration_us")
        val start = item.getLong("initial_us")
        val fps = item.getInt("fps")
        val samples = item.getJSONArray("frames")
        val timestamps = floorReviewTimestamps(samples.length(), fps, duration)
        require(start in timestamps)
        val frames = List(samples.length()) { position ->
            val row = samples.getJSONObject(position)
            val us = timestamps[position]
            require(row.getLong("time_us") == us)
            ComparisonFrame(row.getInt("source_frame"), row.pose("before", us), row.pose("improved", us))
        }
        FloorReview(video, timestamps, frames, duration, start)
    }
}

/** One local debug activity for comparing two predictions against the same original. */
class FloorReviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            MaterialTheme {
                val result by produceState<Result<List<FloorReview>>?>(null) {
                    value = withContext(Dispatchers.IO) { runCatching { loadReviews(File(filesDir, REVIEW_DIR)) } }
                }
                val reviews = result?.getOrNull()
                if (reviews != null) FloorReviewScreen(reviews, ::finish)
                else Box(Modifier.fillMaxSize().systemBarsPadding(), contentAlignment = Alignment.Center) {
                    if (result == null) CircularProgressIndicator()
                    else Text("비교 자료를 열 수 없습니다")
                }
            }
        }
    }
}

@Composable
private fun FloorReviewScreen(reviews: List<FloorReview>, close: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var selected by rememberSaveable(reviews.size) { mutableIntStateOf(reviews.lastIndex) }
    var improved by rememberSaveable { mutableStateOf(true) }
    val clip = reviews[selected]
    val player = remember(clip) {
        ExoPlayer.Builder(context).build().apply {
            volume = 0f
            setSeekParameters(SeekParameters.EXACT)
            setMediaItem(MediaItem.fromUri(Uri.fromFile(clip.video)))
            seekTo((clip.startUs + 999) / 1000)
            prepare()
        }
    }
    var cursor by remember(clip) { mutableLongStateOf(clip.startUs) }
    var running by remember(clip) { mutableStateOf(false) }
    var renderError by remember { mutableStateOf<String?>(null) }
    var sourceError by remember(clip) { mutableStateOf<String?>(null) }
    val orbit = remember(context) { AvatarOrbit(context, 3.0f) }
    val surface = remember(context) { MotionSurfaceView(context) { renderError = it } }
    val frameIndex = floorReviewFrame(clip.timestamps, cursor)
    val frame = clip.frames[frameIndex]
    val avatar = if (improved) frame.improved else frame.before

    fun seek(target: Long) {
        player.pause()
        cursor = target.coerceIn(0, clip.timestamps.last())
        player.seekTo((cursor + 999) / 1000)
    }
    fun chooseModel(after: Boolean) {
        if (improved == after) return
        if (running) seek(player.currentPosition * 1000)
        improved = after
    }

    DisposableEffect(surface, orbit, lifecycle) {
        orbit.onChange = {
            surface.showCamera(orbit.yaw, orbit.pitch, orbit.distance)
            surface.contentDescription = "3D 회전 화면 · 좌우 ${orbit.yaw.toInt()}도 · 상하 ${orbit.pitch.toInt()}도"
        }
        orbit.onChange()
        surface.setOnTouchListener(orbit::touch)
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> surface.onResume()
                Lifecycle.Event.ON_PAUSE -> surface.onPause()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            surface.setOnTouchListener(null)
            orbit.onChange = {}
            surface.onPause()
        }
    }
    DisposableEffect(player, lifecycle) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) { running = isPlaying }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) cursor = clip.timestamps.last()
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                sourceError = "원본 영상을 재생할 수 없습니다"
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) player.pause()
        }
        player.addListener(listener)
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            player.removeListener(listener)
            player.release()
        }
    }
    LaunchedEffect(player, running) {
        if (!running) return@LaunchedEffect
        while (isActive) {
            withFrameNanos {
                cursor = (player.currentPosition * 1000).coerceIn(0, clip.timestamps.last())
            }
        }
    }
    LaunchedEffect(clip, frameIndex, improved, surface) {
        surface.showPose(avatar ?: AvatarPose(), clip.timestamps[frameIndex])
    }

    Surface {
        Column(
            Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 14.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("바닥 동작 3D 비교", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = close) { Text("닫기") }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                val order = if (reviews.size == 4) listOf(3, 0, 1, 2) else reviews.indices.toList()
                order.forEach { index ->
                    FilterChip(selected == index, { selected = index }, { Text(caseLabels[index]) })
                }
            }
            val durationLabel = String.format(Locale.ROOT, "%.1f", clip.durationUs / 1_000_000.0)
            Text("원본 영상 · ${durationLabel}초", style = MaterialTheme.typography.labelMedium)
            Box(Modifier.fillMaxWidth().height(136.dp).background(Color.Black), contentAlignment = Alignment.Center) {
                val aspect = when (selected) { 1 -> 16f / 9; 2 -> 9f / 16; else -> 1f }
                key(player) {
                    AndroidView(
                        factory = { TextureView(it).also(player::setVideoTextureView) },
                        modifier = Modifier.fillMaxHeight().aspectRatio(aspect),
                        onReset = null,
                        onRelease = { player.clearVideoTextureView(it) },
                        update = {},
                    )
                }
                sourceError?.let { Text(it, color = Color.White) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(!improved, { chooseModel(false) }, { Text("기존 모델") })
                FilterChip(improved, { chooseModel(true) }, { Text("개선 모델") })
                TextButton(onClick = orbit::reset) { Text("시점 초기화") }
            }
            AndroidView(factory = { surface }, modifier = Modifier.weight(1f).fillMaxWidth())
            val timestamp = String.format(Locale.ROOT, "%.3f", clip.timestamps[frameIndex] / 1_000_000.0)
            val tracking = if (avatar == null) "이 프레임 검출 없음" else "드래그로 회전 · 두 손가락으로 확대"
            Text("원본 #${frame.source} · ${timestamp}초 · $tracking", style = MaterialTheme.typography.bodySmall)
            renderError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Slider(
                cursor.toFloat(), { seek(it.toLong()) },
                valueRange = 0f..clip.timestamps.last().toFloat(),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                OutlinedButton(onClick = { seek(clip.timestamps[(frameIndex - 1).coerceAtLeast(0)]) }) { Text("이전 프레임") }
                Button(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (running) seek(player.currentPosition * 1000)
                        else {
                            if (cursor >= clip.timestamps.last()) seek(0)
                            player.play()
                        }
                    },
                ) { Text(if (running) "일시정지" else "재생") }
                OutlinedButton(onClick = { seek(clip.timestamps[(frameIndex + 1).coerceAtMost(clip.frames.lastIndex)]) }) { Text("다음 프레임") }
            }
        }
    }
}
