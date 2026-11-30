package com.upphysical.app.motionviewer

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import com.upphysical.app.BuildConfig
import com.upphysical.app.pose.OpenedMotionArtifact
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionJson
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal fun coveragePercent(count: Int, total: Int): String {
    if (total <= 0) return "—"
    if (count == total) return "100%"
    if (count == 0) return "0%"
    val percent = 100.0 * count / total
    if (percent > 99.9) return ">99.9%"
    if (percent < 0.1) return "<0.1%"
    return String.format(Locale.ROOT, "%.1f%%", percent)
}

/** Keep the counters next to this generation; a new APK can change how geometry is drawn. */
internal suspend fun loadAvatarCoverage(source: MotionFrameSource): AvatarCoverage = withContext(Dispatchers.IO) {
    val job = currentCoroutineContext()
    val artifact = source as? OpenedMotionArtifact
    val file = artifact?.let { File(it.generationDirectory, "avatar-coverage-${BuildConfig.VERSION_CODE}.json") }
    if (file != null && file.length() in 1..8192 && file.canonicalFile == File(artifact.generationDirectory.canonicalFile, file.name)) {
        val cached = runCatching { MotionJson.decodeFromString<AvatarCoverage>(file.readText()) }.getOrNull()
        if (cached != null && cached.total.toLong() == artifact.index.chunks.sumOf { it.frameCount.toLong() }) return@withContext cached
    }
    val measured = measureAvatarCoverage(source) { job.ensureActive() }
    job.ensureActive()
    if (file != null) {
        try {
            val temporary = File.createTempFile("coverage-", ".tmp", artifact.generationDirectory)
            try {
                temporary.writeText(MotionJson.encodeToString(AvatarCoverage.serializer(), measured))
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally { temporary.delete() }
        } catch (_: IOException) { /* An unavailable cache must not hide a successful measurement. */ }
    }
    measured
}

@Composable
internal fun AvatarCoveragePanel(source: MotionFrameSource, onImprove: (() -> Unit)?) {
    var expanded by remember(source) { mutableStateOf(false) }
    var measured by remember(source) { mutableStateOf<AvatarCoverage?>(null) }
    var failed by remember(source) { mutableStateOf(false) }
    LaunchedEffect(source, expanded) {
        if (!expanded || measured != null) return@LaunchedEffect
        failed = false
        try { measured = loadAvatarCoverage(source) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true }
    }
    Column {
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "재현율 접기" else "3D 재현율 보기") }
        if (!expanded) return@Column
        val result = measured
        if (result == null) {
            Text(if (failed) "재현율을 읽지 못했어요. 접었다가 다시 열어 주세요." else "저장된 분석 프레임을 확인하고 있어요.")
        } else if (result.total == 0) {
            Text("측정할 분석 프레임이 없어요.")
        } else {
            fun metric(label: String, count: Int) = "$label  ${coveragePercent(count, result.total)} · $count/${result.total}"
            Text(metric("전신 아바타 표시", result.completeAvatarDrawn), style = MaterialTheme.typography.titleMedium)
            Text(metric("선수 추적", result.observed))
            Text(if (result.imageTracked > 0) metric("주요 12관절 동시 관측", result.majorJointsVisible)
                 else "주요 12관절 동시 관측 · 영상 좌표 없음")
            if (result.imageTracked > 0) {
                Text("양쪽 어깨·팔꿈치·손목·골반·무릎·발목이 한 프레임에서 모두 화면 안에 있고 신뢰도 0.60 이상일 때 집계해요.",
                    style = MaterialTheme.typography.bodySmall)
                Text("왼손목 ${coveragePercent(result.leftWristVisible, result.total)} · 오른손목 ${coveragePercent(result.rightWristVisible, result.total)}")
                Text("왼팔 ${coveragePercent(result.leftArmVisible, result.total)} · 오른팔 ${coveragePercent(result.rightArmVisible, result.total)} · 왼다리 ${coveragePercent(result.leftLegVisible, result.total)} · 오른다리 ${coveragePercent(result.rightLegVisible, result.total)}",
                    style = MaterialTheme.typography.bodySmall)
            }
            Text("전신 표시는 머리부터 양손·양발까지 모두 그려진 비율이에요. 전체 프레임 중 동작 보간 ${result.interpolated}개, 정지 자세 표시 ${result.held}개예요.",
                style = MaterialTheme.typography.bodySmall)
        }
        if (onImprove != null) TextButton(onClick = onImprove) { Text("같은 선수로 다시 분석") }
    }
}
