package com.upphysical.app.matchplay

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.upphysical.app.account.AccountSignIn
import com.upphysical.app.account.AccountViewModel
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private class PlayDrafts {
    var title by mutableStateOf("")
    var court by mutableStateOf("")
    var starts by mutableStateOf("")
    var publicConfirmed by mutableStateOf(false)
    fun clear() { title = ""; court = ""; starts = ""; publicConfirmed = false }
}
private data class PlayConfirmation(val title: String, val message: String, val action: () -> Unit)

@Composable
internal fun PlayScreen(serverUrl: String, onClose: () -> Unit, vm: PlayViewModel = viewModel(),
    account: AccountViewModel = viewModel(),onOpenRecord:((String)->Unit)?=null) {
    val identity = account.session
    val drafts = remember(identity) { PlayDrafts() }
    var writing by remember(identity) { mutableStateOf(false) }
    var rankings by remember(identity, vm.region, vm.mode) { mutableStateOf(false) }
    var confirmation by remember(identity, vm.selected?.id) { mutableStateOf<PlayConfirmation?>(null) }
    fun leaveScreen() { drafts.clear(); vm.bindSession(null); onClose() }
    BackHandler {
        when {
            confirmation != null -> confirmation = null
            writing -> { drafts.clear(); writing = false }
            vm.selected != null -> vm.closeDetails()
            rankings -> rankings = false
            else -> leaveScreen()
        }
    }
    LaunchedEffect(serverUrl) { account.observeServer(serverUrl) }
    LaunchedEffect(identity) { vm.bindSession(identity) }
    LaunchedEffect(vm.authenticationExpired) { if (vm.authenticationExpired) account.expire() }
    DisposableEffect(drafts) { onDispose { drafts.clear(); vm.bindSession(null) } }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = ::leaveScreen) { Text("닫기") }
            Text("지역 경기 · 전적", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            if (identity != null) TextButton(onClick = {
                drafts.clear(); vm.bindSession(null); account.logout(); writing = false
            }) { Text("로그아웃") }
        }
        if (vm.busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        vm.notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
        when {
            identity == null -> AccountSignIn(serverUrl, account)
            writing -> NewPlayMeetingForm(vm, drafts, onCancel = { drafts.clear(); writing = false }) {
                val instant = runCatching { parsePlayStart(drafts.starts) }.getOrNull() ?: return@NewPlayMeetingForm
                vm.create(drafts.title, drafts.court, instant) { drafts.clear(); writing = false }
            }
            vm.selected != null -> PlayMeetingDetails(checkNotNull(vm.selected), vm, identity.userId,
                onBack = { vm.closeDetails() }, confirm = { confirmation = it },onOpenRecord=onOpenRecord)
            else -> {
                PlayFilters(vm)
                if (vm.region !in playRegions) {
                    Text("시·도를 직접 선택해 주세요. 위치 권한과 GPS를 사용하지 않아요.")
                } else {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        FilterChip(selected = !rankings, enabled = !vm.busy, onClick = { rankings = false; vm.refresh() }, label = { Text("모집·내 기록") })
                        FilterChip(selected = rankings, enabled = !vm.busy, onClick = { rankings = true; vm.loadRankings() }, label = { Text("지역 랭킹") })
                    }
                    if (rankings) RankingList(vm)
                    else {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Button(enabled = !vm.busy, onClick = { drafts.clear(); vm.newDraft(); writing = true }) { Text("모집 글 쓰기") }
                            FilterChip(selected = vm.mine, enabled = !vm.busy, onClick = { vm.filter(onlyMine = !vm.mine) }, label = { Text("내 신청·참여") })
                        }
                        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (vm.meetings.isEmpty() && !vm.busy) item { Text(if (vm.mine) "이 지역·형식의 신청·참여 기록이 없어요" else "이 지역·형식의 모집 글이 없어요") }
                            items(vm.meetings, key = { it.id }) { meeting ->
                                Card(onClick = { if (!vm.busy) vm.open(meeting.id) }, modifier = Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(meeting.title, style = MaterialTheme.typography.titleMedium)
                                        Text("${meeting.court} · ${koreanPlayTime(meeting.startsAt)}")
                                        Text("${meeting.accepted}/${meeting.capacity}명 · ${meetingStatus(meeting.status)} · ${memberStatus(meeting.ownState)}")
                                    }
                                }
                            }
                            if (vm.nextCursor.isNotEmpty()) item { OutlinedButton(onClick = vm::more, enabled = !vm.busy) { Text("더 보기") } }
                        }
                    }
                }
            }
        }
    }
    confirmation?.let { choice ->
        AlertDialog(onDismissRequest = { if (!vm.busy) confirmation = null }, title = { Text(choice.title) },
            text = { Text(choice.message) }, confirmButton = {
                TextButton(enabled = !vm.busy, onClick = { confirmation = null; choice.action() }) { Text("확인") }
            }, dismissButton = { TextButton(enabled = !vm.busy, onClick = { confirmation = null }) { Text("취소") } })
    }
}

@Composable
private fun PlayFilters(vm: PlayViewModel) {
    var regionsOpen by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box {
            OutlinedButton(enabled = !vm.busy, onClick = { regionsOpen = true }) { Text(playRegions[vm.region] ?: "시·도 선택") }
            DropdownMenu(expanded = regionsOpen, onDismissRequest = { regionsOpen = false }) {
                playRegions.forEach { (key, label) -> DropdownMenuItem(text = { Text(label) }, onClick = { regionsOpen = false; vm.filter(selectedRegion = key) }) }
            }
        }
        FilterChip(selected = vm.mode == "singles", enabled = !vm.busy, onClick = { vm.filter(selectedMode = "singles") }, label = { Text("단식") })
        FilterChip(selected = vm.mode == "doubles", enabled = !vm.busy, onClick = { vm.filter(selectedMode = "doubles") }, label = { Text("복식") })
    }
}

@Composable
private fun ColumnScope.NewPlayMeetingForm(vm: PlayViewModel, draft: PlayDrafts, onCancel: () -> Unit, onSubmit: () -> Unit) {
    val validTime = runCatching { parsePlayStart(draft.starts) }.isSuccess
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("${playRegions[vm.region]} · ${if (vm.mode == "singles") "단식 2명" else "복식 4명"} 모집", style = MaterialTheme.typography.titleMedium)
        PlayNameField(vm)
        OutlinedTextField(draft.title, onValueChange = { if (it.codePointCount(0, it.length) <= 80) draft.title = it }, label = { Text("모집 제목 · 80자 이내") }, modifier = Modifier.fillMaxWidth(), enabled = !vm.busy)
        OutlinedTextField(draft.court, onValueChange = { if (it.codePointCount(0, it.length) <= 100) draft.court = it }, label = { Text("공개할 코트명 · 100자 이내") }, modifier = Modifier.fillMaxWidth(), enabled = !vm.busy)
        OutlinedTextField(draft.starts, onValueChange = { if (it.length <= 16) draft.starts = it }, label = { Text("한국 시각 · 예: 2026-11-19 19:00") }, modifier = Modifier.fillMaxWidth(), enabled = !vm.busy, singleLine = true)
        if (draft.starts.isNotEmpty() && !validTime) Text("날짜와 시간을 YYYY-MM-DD HH:mm 형식으로 입력해 주세요", color = MaterialTheme.colorScheme.error)
        Text("코트 예약을 대신하지 않아요. 전화번호·개인 상세 주소는 필요하지 않아요. 입력한 코트명·시각·표시 이름은 로그인한 회원에게 공개돼요.", style = MaterialTheme.typography.bodySmall)
        Row { Checkbox(draft.publicConfirmed, onCheckedChange = { draft.publicConfirmed = it }, enabled = !vm.busy); Text("위 정보의 공개 범위를 확인했어요", Modifier.weight(1f)) }
        Button(enabled = !vm.busy && draft.title.isNotBlank() && draft.court.isNotBlank() && validTime && draft.publicConfirmed, onClick = onSubmit) { Text("모집 글 등록") }
        TextButton(enabled = !vm.busy, onClick = onCancel) { Text("작성 취소") }
    }
}

@Composable
private fun PlayNameField(vm: PlayViewModel) {
    OutlinedTextField(vm.displayName, onValueChange = { if (it.codePointCount(0, it.length) <= 40) vm.displayName = it },
        label = { Text("공개 표시 이름 · 선택") }, supportingText = { Text("본명·이메일 없이도 참여할 수 있어요") }, singleLine = true,
        modifier = Modifier.fillMaxWidth(), enabled = !vm.busy)
}

@Composable
private fun ColumnScope.PlayMeetingDetails(meeting: PlayMeeting, vm: PlayViewModel, self: String, onBack: () -> Unit,
    confirm: (PlayConfirmation) -> Unit,onOpenRecord:((String)->Unit)?) {
    val result = meeting.result
    val frozen = result?.status in listOf("pending", "confirmed")
    val accepted = meeting.members.filter { it.state == "accepted" }
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onBack) { Text("목록으로") }
            OutlinedButton(enabled = !vm.busy, onClick = { vm.open(meeting.id) }) { Text("상태 새로고침") }
        }
        Text(meeting.title, style = MaterialTheme.typography.headlineSmall)
        Text("${playRegions[meeting.region]} · ${if (meeting.mode == "singles") "단식" else "복식"} · ${meetingStatus(meeting.status)}")
        Text("${meeting.court} · ${koreanPlayTime(meeting.startsAt)}")
        Text("수락 ${meeting.accepted}/${meeting.capacity}명 · 내 상태 ${memberStatus(meeting.ownState)}")
        if (meeting.wasParticipant) Text("차단해도 본인의 참여 기록과 확인할 결과는 유지돼요.", style = MaterialTheme.typography.bodySmall)
        if (!meeting.own && meeting.ownState !in listOf("pending", "accepted") && meeting.status == "open" && meeting.accepted < meeting.capacity && !frozen) {
            PlayNameField(vm)
            Button(onClick = { confirm(PlayConfirmation("참가 신청할까요?", "표시 이름을 호스트에게 전달해요. 호스트가 수락해야 참가가 확정돼요.", vm::apply)) }, enabled = !vm.busy) { Text("참가 신청") }
        }
        if (!meeting.own && meeting.ownState in listOf("pending", "accepted") && !frozen) {
            OutlinedButton(enabled = !vm.busy, onClick = { confirm(PlayConfirmation("신청·참가를 취소할까요?", "이 모집 글의 참가 상태를 취소해요.", vm::leave)) }) { Text("신청·참가 취소") }
        }
        Text("참가자", style = MaterialTheme.typography.titleMedium)
        meeting.members.forEach { member ->
            Column {
                Text("${member.displayName} · ${member.userId.takeLast(6)} · ${memberStatus(member.state)}")
                if (meeting.own && member.userId != self && !frozen && meeting.status == "open") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (member.state == "pending") Button(enabled = !vm.busy && meeting.accepted < meeting.capacity, onClick = { vm.decide(member.userId, true) }) { Text("수락") }
                        if (member.state in listOf("pending", "accepted")) TextButton(enabled = !vm.busy, onClick = {
                            confirm(PlayConfirmation("참가자를 제외할까요?", "${member.displayName}님의 신청·수락 상태를 해제해요.") { vm.decide(member.userId, false) })
                        }) { Text(if (member.state == "accepted") "수락 취소" else "신청 거절") }
                    }
                }
            }
        }
        if (meeting.own && !frozen && meeting.status != "cancelled") FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (meeting.status == "open") OutlinedButton(enabled = !vm.busy && meeting.accepted == meeting.capacity, onClick = {
                confirm(PlayConfirmation("모집을 마감할까요?", "새 신청과 수락은 종료해요. 경기 후 참가자들이 결과를 등록할 수 있어요.") { vm.close(false) })
            }) { Text("모집 마감") }
            TextButton(enabled = !vm.busy, onClick = { confirm(PlayConfirmation("모집을 취소할까요?", "취소한 모집은 결과를 등록할 수 없어요.") { vm.close(true) }) }) { Text("모집 취소") }
        }
        if (result != null) {
            HorizontalDivider()
            Text("경기 결과 · ${resultStatus(result.status)}", style = MaterialTheme.typography.titleMedium)
            Text("A팀: ${teamNames(meeting, result.teamA)}\nB팀: ${teamNames(meeting, result.teamB)}")
            val correction=meeting.officialCorrection
            if(correction!=null){
                Text("현재 공식 확정 · 버전 ${correction.version}")
                Text(correction.sets.joinToString("  /  "){"${it.a}:${it.b}"})
                Text("A팀 게임 차 ${signed(correction.delta)} · B팀 ${signed(-correction.delta)}")
                Text("최초 기록: ${result.sets.joinToString(" / "){"${it.a}:${it.b}"}}")
                if(correction.pending)Text("새 정정은 참가자 확인 중입니다. 현재 확정 점수와 랭킹은 유지됩니다.")
            }else{
                Text(result.sets.joinToString("  /  ") { "${it.a}:${it.b}" })
                Text("A팀 게임 차 ${signed(result.delta)} · B팀 ${signed(-result.delta)}")
            }
            val approvalRule=com.upphysical.app.matchrecords.RecordApprovalRule(result.policyVersion,result.teamA.size+result.teamB.size,result.requiredVotes)
            Text("정책 v${result.policyVersion} · ${approvalRule.requirement()} 필요 · 직접 확인 ${result.approvalCount}명")
            if(result.onHold)Text("점수 수정 요청 중 · 랭킹 반영 보류")
            if(result.myHoldActive)OutlinedButton(enabled=!vm.busy,onClick={confirm(PlayConfirmation("내 보류를 철회할까요?","점수에 동의하거나 자동 확정하지 않습니다.",vm::withdrawHold))}){Text("내 보류 철회 · 점수 동의 아님")}
            if (result.status == "pending" && self in result.teamA + result.teamB) {
                Text("새 공식 반영은 등록 앱의 카카오 계정 자격과 위 정책에 따른 직접 동의가 필요합니다. 작성자도 자동 동의하지 않으며, 확정 후 정정은 개인 기록에서 요청할 수 있어요.", style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Button(enabled = !vm.busy && self !in result.confirmedBy && (!result.onHold||result.myHoldActive), onClick = {
                        confirm(PlayConfirmation("이 결과를 확인할까요?", "위 팀 구성과 모든 세트 점수가 실제 경기와 같은지 확인해 주세요. 화면의 필요 인원 동의와 수정 요청 해결 후 서버가 확정해요.") { vm.confirm(true) })
                    }) { Text(if (self in result.confirmedBy) "내 확인 완료" else "결과 확인") }
                    OutlinedButton(enabled = !vm.busy, onClick = {
                        confirm(PlayConfirmation("결과를 반려할까요?", "확인한 뒤에도 최종 확정 전에는 반려할 수 있어요. 반려된 제안은 랭킹에 반영하지 않아요.") { vm.confirm(false) })
                    }) { Text("결과 반려") }
                }
            }
            if(result.status=="confirmed"&&self in result.teamA+result.teamB&&onOpenRecord!=null)OutlinedButton(enabled=!vm.busy,onClick={onOpenRecord(meeting.id)}){Text("개인 기록·점수 정정")}
        }
        if (meeting.ownState == "accepted" && meeting.status != "cancelled" && !frozen && accepted.size == meeting.capacity) ResultProposalForm(meeting, vm)
        Text("전체 무료 · 영상은 서버에 올리지 않아요. 결과는 참가자 확인 기록이며 실제 경기의 독립 인증이나 실력 평가가 아니에요.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ResultProposalForm(meeting: PlayMeeting, vm: PlayViewModel) {
    val roster = meeting.members.filter { it.state == "accepted" }
    val ids = roster.map { it.userId }
    var chosen by remember(vm.session, meeting.id, ids) { mutableStateOf<Set<String>>(emptySet()) }
    var scores by remember(vm.session, meeting.id, meeting.result?.id) { mutableStateOf("") }
    var review by remember(vm.session, meeting.id, ids, scores, chosen) { mutableStateOf(false) }
    val teams = runCatching { selectedPlayTeams(ids, meeting.capacity, chosen) }.getOrNull()
    val sets = runCatching { parsePlaySets(scores) }.getOrNull()
    HorizontalDivider()
    Text("경기 결과 제안", style = MaterialTheme.typography.titleMedium)
    Text("A팀 ${meeting.capacity / 2}명을 선택하면 나머지가 B팀이에요. 팀과 점수는 자동으로 정하지 않아요.")
    roster.forEach { member ->
        Row {
            Checkbox(member.userId in chosen, onCheckedChange = { checked -> chosen = if (checked) chosen + member.userId else chosen - member.userId }, enabled = !vm.busy)
            Text("${member.displayName} · ${member.userId.takeLast(6)}")
        }
    }
    if (teams != null) Text("A팀: ${teamNames(meeting, teams.first)}\nB팀: ${teamNames(meeting, teams.second)}")
    OutlinedTextField(scores, onValueChange = { if (it.length <= 100) scores = it }, label = { Text("완료 세트 · 예: 6:2,4:6,7:5") }, modifier = Modifier.fillMaxWidth(), enabled = !vm.busy)
    Text("1~5개 완료 세트만 지원해요. 6:0~6:4, 7:5, 7:6과 반대 점수만 입력할 수 있어요. 10점 매치 타이브레이크·중단 경기는 아직 지원하지 않아요.", style = MaterialTheme.typography.bodySmall)
    if (sets != null) Text("A팀 게임 차 ${signed(sets.sumOf { it.a - it.b })} · B팀 ${signed(sets.sumOf { it.b - it.a })}")
    Row { Checkbox(review, onCheckedChange = { review = it }, enabled = !vm.busy); Text("실제 팀 구성과 모든 세트 점수를 확인했어요", Modifier.weight(1f)) }
    Button(enabled = !vm.busy && teams != null && sets != null && review, onClick = {
        vm.propose(checkNotNull(teams).first, checkNotNull(sets))
    }) { Text("참가자에게 결과 제안") }
}

@Composable
private fun ColumnScope.RankingList(vm: PlayViewModel) {
    Text("모집 글의 시·도 기준 · ${if (vm.mode == "singles") "단식" else "복식"}", style = MaterialTheme.typography.titleMedium)
    Text("참가자 확인이 확정된 모든 세트의 이긴 게임 − 진 게임을 누적해요. 단식·복식은 별도이며 같은 결과를 중복 반영하지 않아요. 동점은 같은 순위, 상위 100명까지 표시해요.", style = MaterialTheme.typography.bodySmall)
    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (vm.rankings.isEmpty() && !vm.busy) item { Text("이 지역·형식에서 참가자 확인이 확정된 경기 기록이 없어요") }
        items(vm.rankings, key = { it.userId }) { row ->
            Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                Text("${row.rank}위 · ${row.displayName}")
                Text("게임 차 ${signed(row.points)} · 확정 경기 ${row.matches}회")
            } }
        }
    }
}

private fun koreanPlayTime(value: String): String = runCatching {
    OffsetDateTime.parse(value).atZoneSameInstant(ZoneId.of("Asia/Seoul")).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) + " (한국)"
}.getOrDefault("시각을 확인할 수 없어요")
private fun memberStatus(value: String) = when (value) { "pending" -> "신청 대기"; "accepted" -> "참가 수락"; "rejected" -> "신청 거절"; "left" -> "신청·참가 취소"; else -> "미신청" }
private fun meetingStatus(value: String) = when (value) { "open" -> "모집 중"; "closed" -> "마감"; else -> "취소됨" }
private fun resultStatus(value: String) = when (value) { "pending" -> "참가자 확인 중"; "confirmed" -> "참가자 확인·확정"; else -> "반려됨" }
private fun signed(value: Int) = if (value > 0) "+$value" else value.toString()
private fun teamNames(meeting: PlayMeeting, ids: List<String>) = ids.joinToString(", ") { id ->
    meeting.members.firstOrNull { it.userId == id }?.displayName?.let { "$it · ${id.takeLast(6)}" } ?: "회원 ${id.takeLast(6)}"
}
