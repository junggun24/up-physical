package com.upphysical.app.capture

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.upphysical.app.pose.PersonTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PersonPickerDialog(
    request: PersonPickerRequest,
    session: PersonPreviewSession,
    onDismiss: () -> Unit,
    onStart: (PersonTarget) -> Unit,
    onPlay: () -> Unit,
) {
    val firstUs = request.range.startUs
    val endUs = request.range.endUs ?: Math.multiplyExact(request.durationMs, 1000L)
    val lastUs = maxOf(firstUs, endUs - 1_000)
    var chosenUs by rememberSaveable(request.captureId, firstUs, endUs, request.sceneUs) { mutableStateOf<Long?>(null) }
    val times = remember(firstUs, lastUs, request.sceneUs ?: request.firstChoiceUs, chosenUs) {
        pickerSceneTimes(firstUs, lastUs, request.sceneUs ?: request.firstChoiceUs, chosenUs)
    }
    var displayedUs by remember(request, times) { mutableLongStateOf(times.first()) }
    var sliderUs by remember(request, times) { mutableStateOf<Long?>(null) }
    var preview by remember(request, times) { mutableStateOf<PersonPreview?>(null) }
    var stage by remember(request, times) { mutableStateOf("영상 장면을 여는 중") }
    var failure by remember(request, times) { mutableStateOf<String?>(null) }
    var selected by remember(request, times) { mutableStateOf<Int?>(null) }

    LaunchedEffect(session, times) {
        try {
            for ((index, sampleUs) in times.withIndex()) {
                displayedUs = sampleUs
                val frame = session.load(sampleUs) { message ->
                    withContext(Dispatchers.Main.immediate) {
                        stage = if (times.size > 1) "$message (${index + 1}/${times.size})" else message
                    }
                }
                if (frame.people.isNotEmpty() || index == times.lastIndex) {
                    preview = frame
                    break
                }
                frame.bitmap.recycle()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = if (error is SecurityException) "원본 영상의 읽기 권한이 만료됐어요. 갤러리에서 다시 선택하세요."
            else "이 장면을 읽을 수 없어요. 다른 장면을 선택해 주세요."
        }
    }

    var otherScenes by rememberSaveable(request.captureId) { mutableStateOf(false) }
    val current = preview
    val dragging = sliderUs != null
    val referenceUs = sliderUs ?: displayedUs
    val target = if (dragging) null else selected?.let { current?.people?.getOrNull(it) }

    val choose: (Int?) -> Unit = { index ->
        selected = index
        if (request.startOnTap && index != null) current?.people?.getOrNull(index)?.let(onStart)
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(onClick = onDismiss) { Text("← 뒤로") }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("분석할 사람 선택", Modifier.semantics { heading() },
                        style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(if (request.startOnTap) "영상 속 사람을 누르면 바로 분석해요." else "영상에서 분석할 사람을 눌러주세요.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (current != null && !dragging) {
                    PersonFrame(current, selected, onSelect = choose)
                    if (current.people.isEmpty()) {
                        Text("사람을 찾지 못했어요. 전신이 보이는 시점으로 이동하세요.")
                    } else {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            current.people.indices.forEach { index ->
                                FilterChip(selected = selected == index, onClick = { choose(index) },
                                    label = { Text("${index + 1}번 사람") })
                            }
                        }
                    }
                } else {
                    Surface(Modifier.fillMaxWidth().heightIn(min = 180.dp), shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surfaceVariant) {
                        Box(Modifier.padding(16.dp), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (failure == null && !dragging) CircularProgressIndicator(Modifier.size(24.dp))
                                Text(if (dragging) "손을 떼면 장면이 바뀌어요." else failure ?: stage)
                            }
                        }
                    }
                }
                val rangeLabel = if (firstUs == 0L && request.range.endUs == null && request.sceneUs == null) {
                    "전체 영상 · ${secondsLabel(request.durationMs)}초"
                } else "${secondsLabel(firstUs / 1000)}초 – ${secondsLabel(endUs / 1000)}초"
                Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("분석 범위", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(rangeLabel, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (request.startOnTap && !otherScenes && current?.people?.isNotEmpty() == true) {
                    TextButton(onClick = { otherScenes = true }) { Text("다른 장면에서 고르기") }
                }
                val showSceneControls = !request.startOnTap || otherScenes || current?.people?.isEmpty() == true || failure != null
                if (showSceneControls && lastUs > firstUs) {
                    Text("사람을 고를 장면  ${secondsLabel(referenceUs / 1000)}초", style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = ((referenceUs - firstUs).toDouble() / (lastUs - firstUs)).toFloat(),
                        onValueChange = { fraction -> sliderUs = (firstUs + ((lastUs - firstUs) * fraction.toDouble()).toLong()).coerceIn(firstUs, lastUs) },
                        onValueChangeFinished = { sliderUs?.let { chosenUs = it }; sliderUs = null },
                    )
                }
                if (showSceneControls && request.sceneUs == null) {
                    TextButton(onClick = onPlay) { Text("영상 재생 · 장면 선택") }
                }
                if (!request.startOnTap) {
                    Button(onClick = { target?.let(onStart) }, enabled = target != null,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("이 사람으로 3D 만들기") }
                }
            }
        }
    }
}

@Composable
private fun PersonFrame(frame: PersonPreview, selected: Int?, onSelect: (Int?) -> Unit) {
    val ratio = frame.bitmap.width.toFloat() / frame.bitmap.height
    val boxes = remember(frame) { frame.people.map { PickerBox(it.left, it.top, it.right, it.bottom) } }
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val imageHeight = minOf(maxWidth / ratio, 320.dp)
        val imageWidth = imageHeight * ratio
        Box(Modifier.size(imageWidth, imageHeight).clip(MaterialTheme.shapes.large).pointerInput(frame, onSelect) {
            detectTapGestures { point -> onSelect(personAt(point.x / size.width, point.y / size.height, boxes)) }
        }) {
            Image(bitmap = frame.bitmap.asImageBitmap(), contentDescription = "분석할 사람 선택 장면",
                modifier = Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
            boxes.forEachIndexed { index, box ->
                val color = if (index == selected) MaterialTheme.colorScheme.primaryContainer else Color.White
                Box(Modifier.offset(imageWidth * box.left, imageHeight * box.top)
                    .size(imageWidth * (box.right - box.left), imageHeight * (box.bottom - box.top))
                    .border(if (index == selected) 3.dp else 1.dp, color)) {
                    Text("${index + 1}", color = color, style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.background(Color.Black.copy(alpha = .80f)).padding(horizontal = 3.dp))
                }
            }
        }
    }
}
