package com.upphysical.app.capture

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.upphysical.capture.CaptureEntry

@Composable
internal fun captureActionColors(): ButtonColors = ButtonDefaults.buttonColors(
    containerColor = MaterialTheme.colorScheme.primaryContainer,
    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
)

@Composable
internal fun CaptureHome(vm: CaptureViewModel, onChooseVideo: () -> Unit, onCamera: () -> Unit, onLibrary: () -> Unit) {
    val busy = vm.operation != null
    val recent = vm.entries.filterIsInstance<CaptureEntry.Ready>()
        .filter { it.id in vm.motionCachedIds }
        .maxByOrNull { it.manifest.createdAt }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Box(Modifier.fillMaxWidth().heightIn(min = 204.dp).clip(MaterialTheme.shapes.large)) {
            AnalysisArtwork(Modifier.matchParentSize())
            Column(
                Modifier.align(Alignment.BottomStart).padding(horizontal = 20.dp, vertical = 23.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("테니스 동작 분석", color = MaterialTheme.colorScheme.primaryContainer, style = MaterialTheme.typography.labelLarge)
                Text("내 스윙을\n3D로 다시 보기", color = Color.White, style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onChooseVideo, enabled = !busy, colors = captureActionColors(), shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) {
                CaptureIcon(CaptureGlyph.Motion, size = 19.dp, color = LocalContentColor.current)
                Spacer(Modifier.width(8.dp))
                Text("영상으로 3D 만들기")
            }
            FilledTonalButton(
                onClick = onCamera, enabled = !busy, shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh, contentColor = MaterialTheme.colorScheme.onSurface,
                ),
            ) {
                CaptureIcon(CaptureGlyph.Camera, size = 18.dp, color = LocalContentColor.current)
                Spacer(Modifier.width(8.dp))
                Text("직접 촬영")
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("최근 분석", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                TextButton(onClick = onLibrary, enabled = !busy) {
                    Text("내 영상 전체")
                    CaptureIcon(CaptureGlyph.Forward, size = 16.dp)
                }
            }
            if (recent != null) {
                val item = recent.manifest
                CaptureDestination(item.activity.movement, item.activity.sport, CaptureGlyph.Motion, enabled = !busy) {
                    vm.openCompletedMotion(recent.id)
                }
            } else {
                Text("분석을 마친 영상이 여기에 표시돼요.", color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
internal fun GamesLanding(onPlay: () -> Unit, onRecords: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CaptureDestination("지역 경기 · 전적", "함께 칠 상대와 지역 랭킹을 찾아보세요.", CaptureGlyph.Games, onClick = onPlay)
        CaptureDestination("개인 경기 기록", "단식과 복식의 스코어를 기록하세요.", CaptureGlyph.Library, onClick = onRecords)
    }
}

@Composable
private fun CaptureDestination(title: String, summary: String, glyph: CaptureGlyph, enabled: Boolean = true, onClick: () -> Unit) {
    Surface(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.secondaryContainer) {
                CaptureIcon(glyph, Modifier.padding(9.dp), color = MaterialTheme.colorScheme.onSecondaryContainer)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(summary, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            CaptureIcon(CaptureGlyph.Forward, color = MaterialTheme.colorScheme.onSurfaceVariant, size = 18.dp)
        }
    }
}

@Composable
internal fun AnalysisArtwork(modifier: Modifier = Modifier) {
    val lime = MaterialTheme.colorScheme.primaryContainer
    Canvas(modifier.clip(MaterialTheme.shapes.large)) {
        fun point(x: Float, y: Float) = Offset(size.width * x, size.height * y)
        drawRect(Brush.linearGradient(listOf(Color(0xFF15281C), Color(0xFF31552E))))
        val court = Path().apply {
            moveTo(size.width * .72f, 0f)
            lineTo(size.width, size.height * .08f)
            lineTo(size.width, size.height)
            lineTo(size.width * .46f, size.height)
            close()
        }
        drawPath(court, Color(0xFF527844))
        val line = Color(0xFFE7F6C7).copy(alpha = .62f)
        val stroke = 1.5.dp.toPx()
        drawLine(line, point(.72f, 0f), point(.46f, 1f), stroke)
        drawLine(line, point(.82f, 0f), point(.60f, 1f), stroke)
        drawLine(line, point(.63f, .35f), point(1f, .59f), stroke)
        drawLine(line, point(.55f, .66f), point(1f, .89f), stroke)
        val center = point(.81f, .31f)
        val radius = size.minDimension * .18f
        drawCircle(Color(0xFF15281C).copy(alpha = .37f), radius * 1.02f, center + Offset(3.dp.toPx(), 6.dp.toPx()))
        drawCircle(Brush.radialGradient(listOf(Color(0xFFF4FFA8), lime, Color(0xFF80AB2B)),
            center = center - Offset(radius * .25f, radius * .3f), radius = radius * 1.5f), radius, center)
        val seamHeight = radius * 1.7f
        rotate(28f, center) {
            drawArc(Color(0xFFF9FFE7), -90f, 180f, false,
                topLeft = center - Offset(radius * 1.26f, seamHeight / 2), size = Size(radius * 1.46f, seamHeight),
                style = Stroke(radius * .05f))
            drawArc(Color(0xFFF9FFE7), 90f, 180f, false,
                topLeft = center - Offset(radius * .15f, seamHeight / 2), size = Size(radius * 1.46f, seamHeight),
                style = Stroke(radius * .05f))
        }
        drawRect(Brush.horizontalGradient(
            colors = listOf(Color(0xFF14251B), Color(0xFF14251B).copy(alpha = .85f), Color.Transparent),
            endX = size.width * .72f,
        ))
    }
}
