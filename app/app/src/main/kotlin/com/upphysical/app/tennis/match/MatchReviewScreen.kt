package com.upphysical.app.tennis.match

import android.app.Application
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.Locale

@Composable
internal fun MatchReviewScreen(captureId: String,sourceUri: Uri,sourceSha256: String,durationMs: Long,onClose: ()->Unit) {
    val app=LocalContext.current.applicationContext as Application
    val vm: MatchReviewViewModel=viewModel(key="match-$captureId-$sourceSha256",factory=object: ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T: ViewModel> create(modelClass: Class<T>): T =
            MatchReviewViewModel(app,captureId,sourceUri,sourceSha256,durationMs) as T
    })
    var confirmClose by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val close:()->Unit={ if(!vm.busy) { if(vm.dirty) confirmClose=true else onClose() } }
    BackHandler(onBack=close)
    LaunchedEffect(vm,sourceUri) { vm.open() }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        TextButton(onClick=close,enabled=!vm.busy) { Text("내 영상으로") }
        Text("경기 수동 기록",style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold)
        Text("고정된 카메라로 전체 코트가 보이는 영상에 사용하세요. 직접 표시한 위치만 기록하며 자동 추적·전술 평가는 제공하지 않아요.",style=MaterialTheme.typography.bodySmall)
        vm.message?.let { Text(it,color=if(vm.verified) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error) }
        if(vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if(!vm.verified) {
            Text("원본 확인과 저장 기록 불러오기를 마쳐야 편집할 수 있어요.")
            OutlinedButton(enabled=!vm.busy,onClick=vm::open) { Text("다시 확인") }
        }
        if(vm.verified) vm.review?.let { review ->
            MatchReviewEditor(review,sourceUri,!vm.busy,vm::change)
            Button(enabled=!vm.busy && vm.dirty,onClick=vm::save,modifier=Modifier.fillMaxWidth()) { Text("경기 기록 저장") }
            Text(if(vm.dirty) "아직 저장하지 않은 변경이 있어요." else "이 기기에만 보관하며 경기 전적·랭킹에는 반영하지 않아요.",style=MaterialTheme.typography.bodySmall)
        }
        OutlinedButton(enabled=!vm.busy,onClick={ confirmDelete=true }) { Text("이 영상의 경기 기록 삭제") }
    }
    if(confirmClose) AlertDialog(onDismissRequest={ if(!vm.busy) confirmClose=false },title={ Text("저장하지 않고 나갈까요?") },
        text={ Text("저장하지 않은 변경은 사라집니다.") },confirmButton={ TextButton(enabled=!vm.busy,onClick={ if(!vm.busy) { vm.discardUnsaved(); confirmClose=false; onClose() } }) { Text("변경 버리고 나가기") } },
        dismissButton={ TextButton(enabled=!vm.busy,onClick={ if(!vm.busy) confirmClose=false }) { Text("계속 편집") } })
    if(confirmDelete) AlertDialog(onDismissRequest={ if(!vm.busy) confirmDelete=false },title={ Text("경기 기록을 삭제할까요?") },
        text={ Text("이 영상의 코트 보정과 수동 기록만 삭제합니다. 원본과 3D 분석은 유지됩니다.") },
        confirmButton={ TextButton(enabled=!vm.busy,onClick={ if(!vm.busy) { confirmDelete=false; vm.deleteSaved() } }) { Text("경기 기록 삭제") } },
        dismissButton={ TextButton(enabled=!vm.busy,onClick={ if(!vm.busy) confirmDelete=false }) { Text("취소") } })
}

@Composable
private fun MatchReviewEditor(review: MatchReview,uri: Uri,enabled: Boolean,change: ((MatchReview)->MatchReview)->Unit) {
    val state=rememberMatchPlayer(uri)
    var tool by rememberSaveable { mutableStateOf("A1") }
    var sliderMs by remember { mutableStateOf<Long?>(null) }
    val calibrationLabels=listOf("가까운 왼쪽","가까운 오른쪽","먼 오른쪽","먼 왼쪽")
    val calibrating=review.courtCorners.size<4
    val canEdit=enabled && state.ready && state.rendered && !state.playing && state.error==null && sliderMs==null
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        MatchMode.entries.forEach { mode ->
            FilterChip(selected=review.mode==mode,enabled=enabled && review.players.isEmpty(),onClick={
                tool="A1"; change { it.copy(mode=mode) }
            },label={ Text(if(mode==MatchMode.SINGLES) "단식 · 2명" else "복식 · 4명") })
        }
    }
    if(review.players.isNotEmpty()) Text("경기 형식은 선수 위치를 모두 지운 뒤 바꿀 수 있어요.",style=MaterialTheme.typography.bodySmall)
    Text(if(calibrating) "복식 코트 바깥 네 모서리: ${calibrationLabels[review.courtCorners.size]}을 눌러주세요. 단식도 바깥 복식선을 기준으로 맞춥니다." else "코트 보정 완료 · 선택한 기록을 영상에 눌러 추가하세요.")
    MatchVideoCanvas(state,review,canEdit) { point ->
        val ms=state.player.currentPosition.coerceIn(0,review.durationMs-1)
        change { r ->
            if(r.courtCorners.size<4) r.copy(courtCorners=r.courtCorners+point)
            else if(tool in r.playerIds) r.withPlayer(PlayerMark(ms,tool,point))
            else r.withEvent(MatchEvent(ms,EventKind.valueOf(tool),point))
        }
    }
    state.error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
    val position=sliderMs ?: state.positionMs
    Text("${time(position)}초 / ${time(state.durationMs)}초 · 일시정지 후 위치를 표시하세요",style=MaterialTheme.typography.labelMedium)
    Slider(value=if(state.durationMs>0) (position.toDouble()/state.durationMs).toFloat().coerceIn(0f,1f) else 0f,
        enabled=enabled && state.durationMs>1 && state.player.isCurrentMediaItemSeekable,
        onValueChange={ state.player.pause(); sliderMs=(it*state.durationMs).toLong().coerceIn(0,state.durationMs-1) },
        onValueChangeFinished={ sliderMs?.let(state::seek); sliderMs=null })
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled=state.ready && enabled,onClick={
            if(state.playing) state.player.pause() else {
                if(state.positionMs>=state.durationMs-1) state.seek(0)
                state.player.play()
            }
        }) { Text(if(state.playing) "일시정지" else "재생") }
        OutlinedButton(enabled=enabled && state.durationMs>0,onClick={ state.seek((state.positionMs-100).coerceAtLeast(0)) }) { Text("−0.1초") }
        OutlinedButton(enabled=enabled && state.durationMs>0,onClick={ state.seek((state.positionMs+100).coerceAtMost(state.durationMs-1)) }) { Text("+0.1초") }
    }
    Text("기록 시각은 플레이어 재생 위치입니다. 프레임 단위의 정확한 접촉 시점을 보장하지 않아요.",style=MaterialTheme.typography.bodySmall)
    if(calibrating) {
        OutlinedButton(enabled=enabled && review.courtCorners.isNotEmpty(),onClick={ change { it.copy(courtCorners=it.courtCorners.dropLast(1)) } }) { Text("마지막 코트 점 취소") }
    } else {
        review.playerIds.chunked(2).forEach { ids -> Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            ids.forEach { id -> FilterChip(selected=tool==id,enabled=enabled,onClick={ tool=id },label={ Text("$id 발 위치") }) }
        } }
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            EventKind.entries.forEach { kind -> FilterChip(selected=tool==kind.name,enabled=enabled,onClick={ tool=kind.name },label={ Text(kind.label()) }) }
        }
        Text("A/B는 직접 구분한 팀입니다. 공은 화면 위치만 기록하고, 발·바운드만 코트 평면에 표시해요. 같은 선수/이벤트의 같은 시각은 새 위치로 교체합니다.",style=MaterialTheme.typography.bodySmall)
        OutlinedButton(enabled=enabled,onClick={ change { it.copy(courtCorners=emptyList()) } }) { Text("코트 다시 맞추기") }
    }
    val stats=remember(review) { review.statistics() }
    Text("수동 관측 통계",fontWeight=FontWeight.Bold)
    stats.players.forEach { p ->
        Text("${p.playerId}: 위치 ${p.samples}개 · 관측 구간 거리 ${p.observedDistanceM?.let(::metres) ?: "코트 보정 필요"} · 연결 ${time(p.observedDurationMs)}초 · 누락 연결 ${p.unconnectedPairs}개",style=MaterialTheme.typography.bodySmall)
    }
    Text("최대 2초 간격의 같은 선수 위치만 연결한 직선 거리입니다. 전체 이동 거리·속도·실력 점수가 아니에요.",style=MaterialTheme.typography.bodySmall)
    if(review.mode==MatchMode.DOUBLES) {
        val grouped=stats.partnerDistances.groupBy { it.team }
        listOf("A","B").forEach { team ->
            val samples=grouped[team].orEmpty()
            Text("$team 팀 같은 시각 파트너 간격: ${if(samples.isEmpty()) "기록 없음" else metres(samples.map { it.metres }.average())+" · ${samples.size}회"}",style=MaterialTheme.typography.bodySmall)
        }
        Text("파트너 두 명을 같은 일시정지 시각에 표시해야 집계됩니다. 적절한 전술 배치인지 판단하지 않아요.",style=MaterialTheme.typography.bodySmall)
    }
    Text("샷 ${stats.shots}개 · 바운드 ${stats.bounces}개 · 전체 기록 ${review.players.size+review.events.size}/${MatchReview.MAX_MARKS}",style=MaterialTheme.typography.bodySmall)
    Text("최근 기록 · 눌러 시점 이동 / 개별 삭제",fontWeight=FontWeight.Bold)
    val entries=(review.players.map { Triple(it.positionMs,"${it.playerId} 발",it) }+review.events.map { Triple(it.positionMs,it.kind.label(),it) }).sortedByDescending { it.first }.take(12)
    entries.forEach { (ms,label,mark) -> Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        TextButton(enabled=enabled,onClick={ state.seek(ms) },modifier=Modifier.weight(1f)) { Text("${time(ms)}초 · $label") }
        TextButton(enabled=enabled,onClick={ change { r ->
            if(mark is PlayerMark) r.copy(players=r.players.filterNot { it==mark }) else r.copy(events=r.events.filterNot { it==mark })
        } }) { Text("삭제") }
    } }
    if(review.players.isNotEmpty()) OutlinedButton(enabled=enabled,onClick={ change { it.copy(players=emptyList()) } }) { Text("선수 위치 모두 지우기") }
}

private fun time(ms: Long)=String.format(Locale.KOREA,"%.1f",ms/1000.0)
private fun metres(value: Double)=String.format(Locale.KOREA,"%.2f m",value)
private fun EventKind.label()=when(this) { EventKind.BALL->"공(화면)"; EventKind.BOUNCE->"바운드"; EventKind.SHOT->"샷" }
