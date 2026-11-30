package com.upphysical.app.capture

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val captureLightColors = lightColorScheme(
    primary = Color(0xFF456718), onPrimary = Color.White,
    primaryContainer = Color(0xFFD3FA4B), onPrimaryContainer = Color(0xFF162016),
    secondary = Color(0xFF4D6043), onSecondary = Color.White,
    secondaryContainer = Color(0xFFF0F8DC), onSecondaryContainer = Color(0xFF263414),
    background = Color.White, onBackground = Color(0xFF162016),
    surface = Color.White, onSurface = Color(0xFF162016),
    surfaceVariant = Color(0xFFF3F6F0), onSurfaceVariant = Color(0xFF535E50),
    surfaceContainer = Color(0xFFF7F9F6), surfaceContainerHigh = Color(0xFFF3F6F0),
    surfaceContainerHighest = Color(0xFFE9EEE7),
    outline = Color(0xFF697464), outlineVariant = Color(0xFFE5EAE2),
)

private val captureDarkColors = darkColorScheme(
    primary = Color(0xFFD3FA4B), onPrimary = Color(0xFF202C13),
    primaryContainer = Color(0xFFD3FA4B), onPrimaryContainer = Color(0xFF202C13),
    secondary = Color(0xFFC1CDAD), onSecondary = Color(0xFF25311D),
    secondaryContainer = Color(0xFF323F29), onSecondaryContainer = Color(0xFFDEE7D3),
    background = Color(0xFF151B14), onBackground = Color(0xFFE6EDE0),
    surface = Color(0xFF151B14), onSurface = Color(0xFFE6EDE0),
    surfaceVariant = Color(0xFF2B3528), onSurfaceVariant = Color(0xFFC3CEBB),
    surfaceContainer = Color(0xFF20271E), surfaceContainerHigh = Color(0xFF2A3427),
    surfaceContainerHighest = Color(0xFF313B2D),
    outline = Color(0xFF8B9784), outlineVariant = Color(0xFF3C4738),
)

internal fun captureColors(darkMode: Boolean) = if (darkMode) captureDarkColors else captureLightColors

@Composable
internal fun CaptureTheme(darkMode: Boolean, content: @Composable () -> Unit) {
    val colors = captureColors(darkMode)
    MaterialTheme(colorScheme = colors, shapes = Shapes(
        small = RoundedCornerShape(12.dp), medium = RoundedCornerShape(18.dp), large = RoundedCornerShape(26.dp),
    )) { Surface(Modifier.fillMaxSize(), color = colors.background) { content() } }
}

internal enum class CaptureGlyph { Add, Home, Library, Games, Community, Profile, Back, Forward, Play, Motion, Camera, Import, More, Close }

/** Small native vector drawings. Decorative; the enclosing controls supply accessible labels. */
@Composable
internal fun CaptureIcon(glyph: CaptureGlyph, modifier: Modifier = Modifier, size: Dp = 24.dp, color: Color = MaterialTheme.colorScheme.primary) {
    Canvas(modifier.size(size)) {
        val unit = this.size.width / 24f
        val stroke = 1.8f * unit
        fun point(x: Float, y: Float) = Offset(x * unit, y * unit)
        fun line(x: Float, y: Float, x2: Float, y2: Float) = drawLine(color, point(x, y), point(x2, y2), stroke, StrokeCap.Round)
        when (glyph) {
            CaptureGlyph.Add -> { line(12f, 5f, 12f, 19f); line(5f, 12f, 19f, 12f) }
            CaptureGlyph.Back -> { line(19f, 12f, 5f, 12f); line(5f, 12f, 11f, 6f); line(5f, 12f, 11f, 18f) }
            CaptureGlyph.Forward -> { line(9f, 6f, 15f, 12f); line(15f, 12f, 9f, 18f) }
            CaptureGlyph.Close -> { line(6f, 6f, 18f, 18f); line(6f, 18f, 18f, 6f) }
            CaptureGlyph.More -> listOf(5f, 12f, 19f).forEach { drawCircle(color, 1.5f * unit, point(it, 12f)) }
            CaptureGlyph.Home -> {
                val house = Path().apply {
                    moveTo(3 * unit, 11 * unit); lineTo(12 * unit, 3.5f * unit); lineTo(21 * unit, 11 * unit)
                    lineTo(20 * unit, 11 * unit); lineTo(20 * unit, 21 * unit); lineTo(4 * unit, 21 * unit)
                    lineTo(4 * unit, 11 * unit); close()
                }
                drawPath(house, color, style = Stroke(stroke))
                line(10f, 21f, 10f, 15f); line(10f, 15f, 14f, 15f); line(14f, 15f, 14f, 21f)
            }
            CaptureGlyph.Library -> {
                drawRoundRect(color, point(4f, 6f), Size(16 * unit, 15 * unit), CornerRadius(2 * unit), style = Stroke(stroke))
                line(7f, 2.5f, 17f, 2.5f); line(8f, 13f, 16f, 13f); line(8f, 17f, 13f, 17f)
            }
            CaptureGlyph.Play -> {
                val path = Path().apply { moveTo(8 * unit, 5 * unit); lineTo(19 * unit, 12 * unit); lineTo(8 * unit, 19 * unit); close() }
                drawPath(path, color, style = Stroke(stroke))
            }
            CaptureGlyph.Import -> {
                line(12f, 3f, 12f, 15f); line(7f, 10f, 12f, 15f); line(17f, 10f, 12f, 15f)
                line(4f, 15f, 4f, 21f); line(4f, 21f, 20f, 21f); line(20f, 21f, 20f, 15f)
            }
            CaptureGlyph.Camera -> {
                drawRoundRect(color, point(2f, 7f), Size(20 * unit, 14 * unit), CornerRadius(3 * unit), style = Stroke(stroke))
                drawCircle(color, 4 * unit, point(12f, 14f), style = Stroke(stroke))
                line(7f, 7f, 9f, 3f); line(9f, 3f, 15f, 3f); line(15f, 3f, 17f, 7f)
            }
            CaptureGlyph.Games -> {
                drawRoundRect(color, point(4f, 4f), Size(16 * unit, 16 * unit), CornerRadius(2 * unit), style = Stroke(stroke))
                line(12f, 4f, 12f, 20f); line(4f, 8f, 20f, 8f); line(4f, 16f, 20f, 16f)
            }
            CaptureGlyph.Community -> {
                drawRoundRect(color, point(3f, 4f), Size(18 * unit, 13 * unit), CornerRadius(4 * unit), style = Stroke(stroke))
                line(8f, 17f, 8f, 21f); line(8f, 21f, 13f, 17f)
                listOf(8f, 12f, 16f).forEach { drawCircle(color, unit, point(it, 10.5f)) }
            }
            CaptureGlyph.Profile -> {
                drawCircle(color, 4 * unit, point(12f, 7f), style = Stroke(stroke))
                drawArc(color, 180f, 180f, false, topLeft = point(4.5f, 14f),
                    size = Size(15 * unit, 12 * unit), style = Stroke(stroke, cap = StrokeCap.Round))
            }
            CaptureGlyph.Motion -> {
                drawCircle(color, 2.1f * unit, point(14.5f, 3.5f), style = Stroke(stroke))
                line(13f, 8f, 10f, 13f); line(13f, 8f, 18f, 10f); line(18f, 10f, 21f, 7f)
                line(13f, 8f, 8f, 8f); line(8f, 8f, 5f, 11f)
                line(10f, 13f, 16f, 15f); line(16f, 15f, 18f, 21f)
                line(10f, 13f, 7f, 19f); line(7f, 19f, 2f, 20f)
            }
        }
    }
}
