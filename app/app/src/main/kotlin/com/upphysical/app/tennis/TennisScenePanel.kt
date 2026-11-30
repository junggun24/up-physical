package com.upphysical.app.tennis

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.upphysical.motion.MotionFrameSource
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun TennisScenePanel(context: Context, uri: Uri, preview: MotionFrameSource, offsetUs: Long, centerUs: Long,
    savedScene: SavedTennisScene?, onFrame: (TennisSceneFrame) -> Unit, onDismiss: () -> Unit) {
    var frames by remember(centerUs, uri, preview, savedScene) { mutableStateOf<List<TennisSceneFrame>?>(null) }
    var impact by remember(centerUs, uri, preview, savedScene) { mutableStateOf<TennisImpact?>(null) }
    var error by remember(centerUs, uri, preview, savedScene) { mutableStateOf<String?>(null) }
    var index by remember(centerUs, uri, preview, savedScene) { mutableIntStateOf(0) }
    var zoom by remember { mutableStateOf(true) }
    var replay by remember(centerUs, uri, preview, savedScene) { mutableStateOf(false) }
    val select by rememberUpdatedState(onFrame)
    LaunchedEffect(replay, frames) {
        val sequence = frames ?: return@LaunchedEffect
        if (!replay || sequence.size < 2) return@LaunchedEffect
        index = 0
        select(sequence[0])
        for (i in 1 until sequence.size) {
            delay(((sequence[i].positionUs - sequence[i-1].positionUs) / 250L).coerceAtLeast(1))
            index = i
            select(sequence[i])
        }
        replay = false
    }
    LaunchedEffect(centerUs, uri, preview, savedScene) {
        try {
            if (savedScene != null) {
                impact = savedScene.impact
                val initialUs = savedScene.impact?.throughUs ?: savedScene.centerUs
                val first = readTennisScene(context, uri, preview, offsetUs, savedScene, setOf(initialUs))
                frames = first
                first.firstOrNull()?.let(select)
                val remaining = savedScene.frames.map { it.positionUs }.toSet() - initialUs
                if (remaining.isNotEmpty()) {
                    val rest = readTennisScene(context, uri, preview, offsetUs, savedScene, remaining)
                    val all = (first + rest).sortedBy { it.positionUs }
                    index = reviewFrameIndex(all.map { it.positionUs }, centerUs, initialUs) ?: 0
                    frames = all
                    if (first.isEmpty()) all.getOrNull(index)?.let(select)
                }
            } else {
                val inspected = inspectTennisScene(context, uri, preview, offsetUs, centerUs)
                impact = withContext(Dispatchers.Default) { estimateTennisImpact(inspected) }
                index = reviewFrameIndex(inspected.map { it.positionUs }, centerUs, null) ?: 0
                frames = inspected
                inspected.getOrNull(index)?.let(select)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = "이 원본에서 장면을 읽거나 라켓을 분석하지 못했어요."
        }
    }
    val found = frames
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text("라켓·공 확인", style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = onDismiss) { Text("닫기") }
        }
        val frame = found?.getOrNull(index)
        if (frame == null) {
            Text(error ?: if (found == null) "폰에서 앞뒤 0.1초를 확인하는 중…" else "이 구간에 저장된 분석 프레임이 없어요.")
        } else {
            val estimate = impact
            val showImpact = estimate?.takeIf { frame.positionUs == it.fromUs || frame.positionUs == it.throughUs }
            val movingBall = estimate?.flight?.get(frame.positionUs)
            EquipmentImage(frame, showImpact, movingBall, zoom)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                TextButton(enabled = index > 0, onClick = { replay = false; index--; select(found[index]) }) { Text("이전") }
                Text("원본 ${seconds(offsetUs + frame.positionUs)}초")
                TextButton(enabled = index < found.lastIndex, onClick = { replay = false; index++; select(found[index]) }) { Text("다음") }
            }
            if (movingBall != null) Text("노란 원 · 연속 영상에서 찾은 공 후보", style = MaterialTheme.typography.bodySmall)
            if (frame.equipment.racket != null || frame.equipment.ball != null) {
                Text(listOfNotNull(frame.equipment.racket?.let { "민트 테두리 · 라켓" },
                    frame.equipment.ball?.let { "노란 테두리 · 공 후보" }).joinToString("     "),
                    style = MaterialTheme.typography.bodySmall)
            } else if (movingBall == null) Text("이 프레임에서 확인된 라켓과 공이 없어요.", style = MaterialTheme.typography.bodySmall)
            if (estimate == null) {
                Text("이 구간에서는 임팩트 위치를 추정할 근거가 부족해요.", style = MaterialTheme.typography.bodySmall)
            } else {
                TextButton(onClick = {
                    val hit = found.indexOfFirst { it.positionUs == estimate.throughUs }
                    if (hit >= 0) { replay = false; index = hit; select(found[hit]) }
                }) { Text("임팩트 후보 보기 · ${seconds(offsetUs + estimate.fromUs)}–${seconds(offsetUs + estimate.throughUs)}초") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (found.size > 1) OutlinedButton(onClick = { replay = !replay }) { Text(if (replay) "정지" else "0.25배 재생") }
                if (frame.equipment.racket != null) FilterChip(selected = zoom, onClick = { zoom = !zoom }, label = { Text("라켓 확대") })
            }
            if (frame.equipment.wristIndex != null) Text("흰 점은 손목, 민트 점선은 추정한 헤드 방향이에요.", style = MaterialTheme.typography.bodySmall)
            if (frame.equipment.racket != null) Text("3D 라켓은 손목과 영상 속 방향을 기준으로 그려요. 크기·깊이·라켓 면의 각도는 예시예요.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun seconds(us: Long): String = String.format(Locale.ROOT, "%.3f", us / 1_000_000.0)

@Composable
private fun EquipmentImage(frame: TennisSceneFrame, impact: TennisImpact?, movingBall: FlightPoint?, zoom: Boolean) {
    val bitmap = remember(frame.image) { frame.image.asImageBitmap() }
    val racket = frame.equipment.racket
    val scale = if (zoom && racket != null) {
        maxOf(.33f, 2.5f * (racket.right-racket.left), 2.5f * (racket.bottom-racket.top)).coerceAtMost(1f)
    } else 1f
    val width = (bitmap.width * scale).roundToInt().coerceIn(1, bitmap.width)
    val height = (bitmap.height * scale).roundToInt().coerceIn(1, bitmap.height)
    val x = (((racket?.let { (it.left + it.right) / 2 } ?: .5f) * bitmap.width) - width / 2f)
        .roundToInt().coerceIn(0, bitmap.width - width)
    val y = (((racket?.let { (it.top + it.bottom) / 2 } ?: .5f) * bitmap.height) - height / 2f)
        .roundToInt().coerceIn(0, bitmap.height - height)
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val aspect = width.toFloat() / height
        val imageHeight = minOf(maxWidth / aspect, 240.dp)
        Canvas(Modifier.size(imageHeight * aspect, imageHeight).clipToBounds()
            .semantics { contentDescription = "원본 프레임의 라켓·공 검출 위치" }) {
            drawImage(bitmap, srcOffset = IntOffset(x,y), srcSize = IntSize(width, height),
                dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()))
            fun screen(px: Float, py: Float) = Offset((px * bitmap.width - x) / width * size.width,
                (py * bitmap.height - y) / height * size.height)
            fun outline(box: EquipmentBox, color: Color) {
                val a = screen(box.left, box.top)
                val b = screen(box.right, box.bottom)
                drawRect(color, a, Size(b.x-a.x, b.y-a.y), style = Stroke(2.dp.toPx()))
            }
            racket?.let { outline(it, Color(0xFF00FFE0)) }
            frame.equipment.wristIndex?.let { id ->
                frame.pose?.imageLandmarks?.getOrNull(id)?.let { grip ->
                    val wrist = screen(grip.x.toFloat(), grip.y.toFloat())
                    val head = frame.equipment.estimatedHead(frame.pose.imageLandmarks, bitmap.width, bitmap.height)
                    head?.let {
                        drawLine(Color(0xFF00FFE0), wrist, screen(it.x, it.y), 2.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 4.dp.toPx())))
                    }
                    drawCircle(Color.Black, 3.5.dp.toPx(), wrist)
                    drawCircle(Color.White, 2.dp.toPx(), wrist)
                }
            }
            frame.equipment.ball?.let { outline(it, Color.Yellow) }
            movingBall?.let { drawCircle(Color.Yellow, 5.dp.toPx(), screen(it.x, it.y), style = Stroke(1.5.dp.toPx())) }
            impact?.let {
                val center = screen(it.x, it.y)
                drawCircle(Color.Black, 7.dp.toPx(), center, style = Stroke(4.dp.toPx()))
                drawCircle(Color(0xFFFF665C), 7.dp.toPx(), center, style = Stroke(2.dp.toPx()))
            }
        }
    }
}
