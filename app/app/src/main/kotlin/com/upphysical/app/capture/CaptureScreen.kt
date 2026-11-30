package com.upphysical.app.capture

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.upphysical.app.account.AccountSignIn
import com.upphysical.app.account.AccountViewModel
import com.upphysical.app.motionviewer.MotionPreviewViewer
import com.upphysical.app.share.ShareClipDialog
import com.upphysical.app.community.CommunityScreen
import com.upphysical.app.matchplay.PlayScreen
import com.upphysical.app.matchrecords.RecordScreen
import com.upphysical.app.tennis.match.MatchReviewScreen
import com.upphysical.capture.CaptureEntry
import com.upphysical.app.pose.MotionRange
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class CapturePage(val label: String, val glyph: CaptureGlyph, val isTab: Boolean = false) {
    Home("홈", CaptureGlyph.Home, true),
    Library("내 영상", CaptureGlyph.Library, true),
    Games("경기", CaptureGlyph.Games, true),
    Community("커뮤니티", CaptureGlyph.Community, true),
    Add("영상 추가", CaptureGlyph.Add),
    Settings("계정 및 설정", CaptureGlyph.Profile),
    Play("지역 경기 · 전적", CaptureGlyph.Games),
    Records("개인 경기 기록", CaptureGlyph.Library),
}
private data class CaptureSourceTarget(val entry: CaptureEntry.Ready, val uri: Uri)

@Composable
fun CaptureScreen(vm: CaptureViewModel = viewModel()) = CaptureTheme(vm.darkMode) {
    CaptureWorkspace(vm)
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun CaptureWorkspace(vm: CaptureViewModel) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var page by rememberSaveable { mutableStateOf(CapturePage.Home) }
    var returnPage by rememberSaveable { mutableStateOf(CapturePage.Home) }
    var sourceMode by rememberSaveable { mutableStateOf("import") }
    var chooseSource by rememberSaveable { mutableStateOf(false) }
    var legacyRecordMeeting by rememberSaveable { mutableStateOf<String?>(null) }
    var matchTarget by remember { mutableStateOf<CaptureSourceTarget?>(null) }
    var cameraController by remember { mutableStateOf<VideoRecorderController?>(null) }
    var playbackId by rememberSaveable { mutableStateOf<String?>(null) }
    var playbackUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var details by remember { mutableStateOf<CaptureEntry.Ready?>(null) }
    var exportId by rememberSaveable { mutableStateOf<String?>(null) }
    var shareTarget by remember { mutableStateOf<CaptureSourceTarget?>(null) }
    val busy = vm.operation != null
    RequestMotionNotifications(vm.motionWorking)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.importVideo(it, createAvatar = false) } }
    val filesPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.importVideo(it, createAvatar = true) } }
    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let { vm.importVideo(it, createAvatar = true) } }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val id = exportId; exportId = null
        if (uri != null && id != null) vm.export(id, uri)
    }

    fun openAdd(mode: String) {
        if (page != CapturePage.Add) returnPage = page
        sourceMode = mode
        chooseSource = false
        page = CapturePage.Add
    }

    fun openGallery() {
        if (vm.validateInputs()) {
            avatarPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        } else if (page != CapturePage.Add) openAdd("import")
    }

    fun backToTab() {
        page = if (page == CapturePage.Add || page == CapturePage.Settings) returnPage else CapturePage.Home
    }

    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) { cameraController?.stop(); vm.setForeground(false) }
            if (event == Lifecycle.Event.ON_RESUME) { vm.setForeground(true); vm.refresh() }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(vm.recording) {
        val activity = context as? Activity
        val previousOrientation = activity?.requestedOrientation
        val lockedForRecording = vm.recording
        if (vm.recording) activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (vm.recording) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (previousOrientation != null && lockedForRecording) activity.requestedOrientation = previousOrientation
        }
    }
    BackHandler(enabled = vm.recording) { cameraController?.stop() }
    BackHandler(enabled = busy && !vm.recording && !vm.motionWorking) { /* Wait for source saving/upload completion. */ }
    BackHandler(enabled = !busy && page != CapturePage.Home) { backToTab() }

    vm.motionTarget?.let { target ->
        val closeResult = {
            if (page == CapturePage.Add) page = returnPage
            vm.closeMotion()
        }
        BackHandler(onBack = closeResult)
        MotionPreviewViewer(target.preview, target.sourceUri, target.offsetUs, target.coverage, target.sport, target.sourceSha256,
            vm::improveSavedTracking.takeIf { target.upgradeCaptureId != null }, closeResult)
        return
    }
    matchTarget?.let { target ->
        MatchReviewScreen(target.entry.id, target.uri, target.entry.manifest.video.sha256,
            target.entry.manifest.video.durationMs) { matchTarget = null }
        return
    }

    if (page == CapturePage.Play) {
        PlayScreen(serverUrl = vm.serverUrl, onClose = { page = CapturePage.Games }, onOpenRecord = { id ->
            legacyRecordMeeting = id
            page = CapturePage.Records
        })
        return
    }
    if (page == CapturePage.Records) {
        RecordScreen(serverUrl = vm.serverUrl, initialLegacyMeetingId = legacyRecordMeeting, onClose = {
            legacyRecordMeeting = null
            page = CapturePage.Games
        })
        return
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (page.isTab && !vm.motionWorking) {
                Column {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                        CapturePage.entries.filter { it.isTab }.forEach { destination ->
                            NavigationBarItem(selected = page == destination, enabled = !busy,
                                onClick = { page = destination },
                                icon = {
                                    CaptureIcon(destination.glyph, color = if (page == destination) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else MaterialTheme.colorScheme.onSurfaceVariant)
                                },
                                label = { Text(destination.label) },
                                colors = NavigationBarItemDefaults.colors(
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                ),
                            )
                        }
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            if (vm.motionWorking) {
                AnalysisProgressPage(vm)
                return@Column
            }
            if (page != CapturePage.Community) {
                AppHeader(page, busy, onBack = ::backToTab, onSettings = {
                    returnPage = page
                    page = CapturePage.Settings
                })
                OperationStatus(vm) { cameraController?.stop() }
            }
            when (page) {
                CapturePage.Home -> CaptureHome(
                    vm, onChooseVideo = { chooseSource = true }, onCamera = { openAdd("camera") },
                    onLibrary = { page = CapturePage.Library },
                )
                CapturePage.Games -> GamesLanding(
                    onPlay = { page = CapturePage.Play },
                    onRecords = { legacyRecordMeeting = null; page = CapturePage.Records },
                )
                CapturePage.Community -> CommunityScreen(serverUrl = vm.serverUrl, onClose = { page = CapturePage.Home })
                CapturePage.Add -> AddVideoPage(vm, sourceMode, { sourceMode = it },
                    onImport = { makeAvatar ->
                        if (makeAvatar) openGallery()
                        else if (vm.validateInputs()) picker.launch(arrayOf("*/*"))
                    },
                    onFiles = { if (vm.validateInputs()) filesPicker.launch(arrayOf("*/*")) },
                    onLibrary = { page = CapturePage.Library },
                    onController = { cameraController = it },
                )
                CapturePage.Library -> LibraryPage(vm,
                    onAdd = { chooseSource = true },
                    onPreview = { id -> vm.preview(id) { playbackId = id; playbackUri = it } },
                    onDetails = { details = it },
                    onExport = { id -> exportId = id; export.launch("capture-$id.zip") },
                    onShare = { entry -> vm.preview(entry.id) { shareTarget = CaptureSourceTarget(entry, it) } },
                    onMatch = { entry -> vm.preview(entry.id) { matchTarget = CaptureSourceTarget(entry, it) } },
                    onUpload = vm::upload,
                )
                CapturePage.Settings -> SettingsPage(vm)
                CapturePage.Play, CapturePage.Records -> Unit
            }
        }
    }
    if (chooseSource && !busy) {
        ModalBottomSheet(onDismissRequest = { chooseSource = false }, containerColor = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("분석할 영상 선택", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Button(onClick = { chooseSource = false; openGallery() }, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    colors = captureActionColors()) { Text("갤러리에서 영상 선택") }
                OutlinedButton(onClick = {
                    chooseSource = false
                    if (vm.validateInputs()) filesPicker.launch(arrayOf("*/*")) else openAdd("import")
                }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("파일에서 영상 선택") }
                SampleAction(vm, onOpen = { chooseSource = false; vm.openBuiltInSample() })
                OutlinedButton(onClick = { openAdd("camera") }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("직접 촬영")
                }
                TextButton(onClick = { openAdd("import") }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("촬영 정보 · 영상 추가 옵션")
                }
            }
        }
    }
    vm.personPicker?.let { request ->
        PersonPickerDialog(request, vm.previewSessionFor(request), vm::dismissPersonPicker, vm::startSelectedMotion, onPlay = {
            vm.switchPickerToPlayback()
            playbackId = request.captureId
            playbackUri = request.sourceUri
        })
    }
    playbackUri?.let { uri ->
        val id = playbackId ?: return@let
        SceneVideoDialog(uri, onDismiss = { playbackUri = null; vm.dismissPersonPicker() },
            onWholeVideo = { playbackUri = null; vm.selectPerson(id) },
            onScene = { positionMs -> playbackUri = null; vm.analyzeScene(id, positionMs) })
    }
    details?.let { entry -> CaptureDetails(entry, entry.id == vm.repository.builtInSampleId) { details = null } }
    shareTarget?.let { target ->
        ShareClipDialog(target.uri, target.entry.manifest.video.sha256) { shareTarget = null }
    }
}

@Composable
private fun AppHeader(page: CapturePage, busy: Boolean, onBack: () -> Unit, onSettings: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!page.isTab) {
            IconButton(onClick = onBack, enabled = !busy, modifier = Modifier.semantics { contentDescription = "이전 화면" }) {
                CaptureIcon(CaptureGlyph.Back)
            }
        } else if (page == CapturePage.Home) {
            Surface(shape = RoundedCornerShape(9.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                CaptureIcon(CaptureGlyph.Motion, Modifier.padding(7.dp), size = 22.dp, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        }
        AnimatedContent(targetState = page, modifier = Modifier.weight(1f), label = "화면 제목",
            transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(90)) }) { destination ->
            val text = when (destination) {
                CapturePage.Home -> "UP PHYSICAL"
                CapturePage.Library -> "내 영상 보관함"
                else -> destination.label
            }
            Text(text, style = if (destination == CapturePage.Home) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold)
        }
        if (page.isTab) {
            IconButton(onClick = onSettings, enabled = !busy, modifier = Modifier.semantics { contentDescription = "계정 및 설정" }) {
                CaptureIcon(CaptureGlyph.Profile)
            }
        }
    }
}

@Composable
private fun AnalysisProgressPage(vm: CaptureViewModel) {
    val progress = vm.motionProgress.coerceIn(0f, 1f)
    val animatedProgress by animateFloatAsState(progress, tween(240), label = "분석 진행률")
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)) {
        AnalysisArtwork(Modifier.fillMaxWidth().height(194.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("3D 아바타를 만들고 있어요", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text("영상은 이 기기에서 처리돼요.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(vm.operation ?: "영상 준비 중", Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyMedium)
                Text("${(progress * 100).toInt()}%", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            }
            LinearProgressIndicator(progress = { animatedProgress }, modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary, trackColor = MaterialTheme.colorScheme.surfaceContainerHigh)
        }
        OutlinedButton(onClick = vm::cancelMotion, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text("분석 멈추기")
        }
    }
}

@Composable
private fun OperationStatus(vm: CaptureViewModel, onStopRecording: () -> Unit) {
    val message = vm.operation ?: vm.notice ?: return
    Surface(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 12.dp),
        shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.primaryContainer) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (vm.operation != null && !vm.recording) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                if (vm.operation == null) IconButton(onClick = vm::dismissNotice, modifier = Modifier.size(48.dp).semantics { contentDescription = "알림 닫기" }) {
                    CaptureIcon(CaptureGlyph.Close, size = 18.dp)
                }
            }
            if (vm.importWorking) TextButton(onClick = vm::cancelImport) { Text("가져오기 취소") }
            if (vm.syncWorking) TextButton(onClick = vm::cancelSync) { Text("전송 취소") }
            if (vm.recording) Button(onClick = onStopRecording, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("촬영 종료 · 3D 분석") }
        }
    }
}

@Composable
private fun AddVideoPage(vm: CaptureViewModel, mode: String, onMode: (String) -> Unit, onImport: (Boolean) -> Unit, onFiles: () -> Unit, onLibrary: () -> Unit, onController: (VideoRecorderController?) -> Unit) {
    val busy = vm.operation != null
    val errors = vm.inputErrors
    var labelsExpanded by rememberSaveable { mutableStateOf(false) }
    var sessionExpanded by rememberSaveable { mutableStateOf(false) }
    val showSession = sessionExpanded || (vm.showInputErrors && errors.sessionId != null)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState(), enabled = !vm.recording).padding(horizontal = 20.dp).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SourceChoice("가져오기", CaptureGlyph.Import, mode == "import", !busy, Modifier.weight(1f)) { onMode("import") }
            SourceChoice("직접 촬영", CaptureGlyph.Camera, mode == "camera", !busy, Modifier.weight(1f)) { onMode("camera") }
        }
        if (mode == "import") {
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CaptureIcon(CaptureGlyph.Import, size = 30.dp)
                    Column(Modifier.weight(1f)) {
                        Text("휴대폰 속 영상으로 시작", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text("3D 아바타는 이 휴대폰에서 만들어요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Button(onClick = { onImport(true) }, enabled = !busy, colors = captureActionColors(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("영상 선택 후 3D 만들기") }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onFiles, enabled = !busy) { Text("파일에서 3D 만들기") }
                    TextButton(onClick = { onImport(false) }, enabled = !busy) { Text("영상만 가져오기") }
                }
                SampleAction(vm)
                Text("영상 전체를 자동으로 분석해요. 사람을 구분하기 어려울 때만 분석할 사람을 물어봐요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else CameraCapture(vm, onController)
        SectionCard {
            TextButton(onClick = { labelsExpanded = !labelsExpanded }, enabled = !busy) {
                Text(if (labelsExpanded) "촬영 정보 접기" else "촬영 정보 추가 (선택)")
            }
            if (labelsExpanded || vm.showInputErrors && !errors.isValid) {
                CaptureField(false, vm.form.sport, { vm.updateForm(vm.form.copy(sport = it)) }, "운동", "테니스, 일반운동", errors.sport, vm.showInputErrors, !busy && !vm.sessionLocked)
                CaptureField(false, vm.form.movement, { vm.updateForm(vm.form.copy(movement = it)) }, "동작", "포핸드, 동작테스트", errors.movement, vm.showInputErrors, !busy && !vm.sessionLocked)
                CaptureField(false, vm.form.cameraView, { vm.updateForm(vm.form.copy(cameraView = it)) }, "촬영 방향", "정면, 측면", errors.cameraView, vm.showInputErrors, !busy)
                if (vm.sessionLocked) {
                    Text("이 기록 묶음의 운동·동작은 고정되어 있어요.", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = vm::newSession, enabled = !busy) { Text("새 기록으로 시작") }
                }
            }
        }
        TextButton(onClick = onLibrary, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("내 영상에서 3D 만들기 →") }
        SectionCard {
            TextButton(onClick = { sessionExpanded = !sessionExpanded }, enabled = !busy, contentPadding = PaddingValues(0.dp), modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (showSession) "기록 묶음 설정 접기 −" else "기록 묶음 설정 +")
            }
            AnimatedVisibility(showSession) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("여러 방향의 영상을 같은 세션으로 묶을 때 사용해요.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(vm.form.sessionId, { vm.updateForm(vm.form.copy(sessionId = it.trim())) },
                        label = { Text("세션 ID") }, isError = vm.showInputErrors && errors.sessionId != null,
                        supportingText = { if (vm.showInputErrors) errors.sessionId?.let { Text(it) } },
                        modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true)
                    OutlinedButton(onClick = vm::newSession, enabled = !busy) { Text("새 기록 묶음") }
                    Text("같은 세션 ID도 카메라 시간을 동기화하지는 않아요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun SourceChoice(label: String, glyph: CaptureGlyph, selected: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled, modifier = modifier.heightIn(min = 64.dp), shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.outlinedButtonColors(containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface),
        border = androidx.compose.foundation.BorderStroke(if (selected) 2.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
            CaptureIcon(glyph, size = 22.dp)
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun CaptureField(required: Boolean, value: String, onChange: (String) -> Unit, label: String, example: String, error: String?, showError: Boolean, enabled: Boolean) {
    OutlinedTextField(value, onChange, modifier = Modifier.fillMaxWidth(), label = { Text(if (required) "$label *" else label) }, placeholder = { Text("예: $example") },
        enabled = enabled, singleLine = true, isError = showError && error != null,
        supportingText = if (showError && error != null) ({ Text(error) }) else null,
    )
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun CameraCapture(vm: CaptureViewModel, onController: (VideoRecorderController?) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var permission by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val controller = remember(context, permission, vm.captureQuality) { VideoRecorderController(context, vm.captureQuality) }
    var ready by remember(controller) { mutableStateOf(false) }
    var error by remember(controller) { mutableStateOf<String?>(null) }
    var qualities by remember(controller) { mutableStateOf<List<String>>(emptyList()) }
    val preview = remember(controller) { PreviewView(context).also { it.scaleType = PreviewView.ScaleType.FIT_CENTER } }
    val requestPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        permission = it
        if (!it) error = "촬영하려면 카메라 권한을 허용해 주세요. 영상 가져오기도 사용할 수 있어요."
    }
    val busy = vm.operation != null
    DisposableEffect(controller) {
        onController(controller)
        onDispose { controller.close(); onController(null) }
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) permission = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    SectionCard {
        Text("움직일 공간까지 넉넉하게", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text("카메라를 고정하고 전신을 담아 주세요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (permission) key(controller) {
            AndroidView(factory = { preview.also { controller.bind(owner, it) { message, supported -> error = message; ready = message == null; qualities = supported } } },
                modifier = Modifier.fillMaxWidth().height(240.dp).clip(MaterialTheme.shapes.medium).background(androidx.compose.ui.graphics.Color.Black))
        } else OutlinedButton(onClick = { requestPermission.launch(Manifest.permission.CAMERA) }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("카메라 권한 허용") }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            qualities.forEach { quality -> FilterChip(selected = vm.captureQuality == quality, onClick = { vm.selectCaptureQuality(quality) }, enabled = !busy, label = { Text(quality) }) }
        }
        Text("후면 카메라 · 무음 · 미지원 화질은 자동 대체", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = {
            if (vm.recording) controller.stop()
            else vm.prepareRecording { handle -> controller.start(handle) { draft, failure, limit -> vm.finishRecording(draft, failure, limit) } }
        }, enabled = vm.recording || (!busy && permission && ready), modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
            colors = if (vm.recording) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error) else ButtonDefaults.buttonColors()) {
            Text(if (vm.recording) "촬영 종료 · 3D 분석" else "촬영 시작")
        }
        Text("저장 공간이 부족해지면 촬영을 종료해요. 고속 촬영은 기본 카메라로 찍은 원본을 가져오세요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private data class LibraryDeletion(val id: String, val title: String, val message: String, val restored: Boolean = false)

@Composable
private fun LibraryPage(vm: CaptureViewModel, onAdd: () -> Unit, onPreview: (String) -> Unit, onDetails: (CaptureEntry.Ready) -> Unit, onExport: (String) -> Unit, onShare: (CaptureEntry.Ready) -> Unit,
    onMatch: (CaptureEntry.Ready) -> Unit, onUpload: (String) -> Unit) {
    val busy = vm.operation != null
    val count = vm.entries.count { it is CaptureEntry.Ready }
    val emptyLibrary = vm.entries.isEmpty() && vm.restoredIds.isEmpty()
    var deletion by remember { mutableStateOf<LibraryDeletion?>(null) }
    deletion?.let { item ->
        AlertDialog(
            onDismissRequest = { deletion = null },
            title = { Text("‘${item.title}’ 삭제할까요?") },
            text = { Text(item.message) },
            confirmButton = { TextButton(onClick = {
                deletion = null
                vm.deleteLibraryItem(item.id, item.restored)
            }, enabled = !busy) { Text("삭제", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { deletion = null }) { Text("취소") } },
        )
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (emptyLibrary) item {
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.primaryContainer) {
                Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    CaptureIcon(CaptureGlyph.Motion, size = 40.dp)
                    Text("첫 영상을 추가하세요", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    Text("영상 한 편으로 3D 아바타를 만들어 보세요.", style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = onAdd, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                        CaptureIcon(CaptureGlyph.Add, color = MaterialTheme.colorScheme.onPrimary, size = 18.dp)
                        Spacer(Modifier.width(8.dp)); Text("영상 추가")
                    }
                }
            }
        }
        else item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("원본 영상 ${count}개", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text("복원한 아바타 ${vm.restoredIds.size}개", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                FilledTonalButton(onClick = onAdd, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("영상 선택 · 분석") }
            }
        }
        if (vm.entries.isEmpty()) item { SampleAction(vm) }
        if (vm.entries.isNotEmpty()) item { Text("내 영상 목록", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
        items(vm.entries.sortedByDescending { it.id in vm.motionCachedIds }, key = { it.id }) { entry ->
            when (entry) {
                is CaptureEntry.Ready -> VideoCard(entry, entry.id in vm.motionCachedIds, vm.pendingRanges[entry.id], busy,
                    { vm.selectPerson(entry.id) }, { vm.openCompletedMotion(entry.id) },
                    { vm.createMotion(entry.id) }, { onPreview(entry.id) }, { onDetails(entry) }, { onExport(entry.id) }, { onShare(entry) }, { onMatch(entry) }, { onUpload(entry.id) }) {
                        val message = when {
                            entry.manifest.source == "camera" -> "이 앱으로 촬영한 원본 영상과 분석 결과를 이 기기에서 지웁니다. 삭제한 원본은 복구할 수 없어요."
                            entry.id == vm.repository.builtInSampleId -> "이 기기의 샘플 사본과 분석 결과를 지웁니다. 샘플은 다시 분석할 수 있어요."
                            else -> "이 기기에 저장된 분석 결과와 앱에 보관한 사본을 지웁니다. 갤러리의 원본 영상은 유지됩니다."
                        }
                        deletion = LibraryDeletion(entry.id, entry.manifest.activity.movement, message)
                    }
                is CaptureEntry.Pending -> SectionCard {
                    Text("저장이 완료되지 않은 영상", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(entry.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (entry.recoverable) OutlinedButton(onClick = { vm.recover(entry.id) }, enabled = !busy) { Text("저장 정보 복구") }
                    else Text("원본은 보관 중이에요. 확인 전에는 분석·업로드하지 않아요.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (vm.restoredIds.isNotEmpty()) {
            item { Text("복원한 아바타", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
            items(vm.restoredIds, key = { "restored-$it" }) { id ->
                SectionCard {
                    Text("아바타 ${id.take(8)}", style = MaterialTheme.typography.titleMedium)
                    Button(onClick = { vm.showRestored(id) }, enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("3D 재생") }
                    TextButton(onClick = {
                        deletion = LibraryDeletion(id, "아바타 ${id.take(8)}", "이 기기에 복원한 아바타를 지웁니다. 서버에 보관된 결과는 유지됩니다.", restored = true)
                    }, enabled = !busy) { Text("기기에서 삭제", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
        if (vm.entries.isNotEmpty()) item { SampleAction(vm) }
        if (vm.entries.isNotEmpty()) item { Text("갤러리 원본을 이동하거나 삭제하면 앱에서 다시 읽기 어려울 수 있어요. 더보기에서 ZIP으로 내보낼 수 있어요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun SampleAction(vm: CaptureViewModel, onOpen: () -> Unit = vm::openBuiltInSample) {
    val id = vm.repository.builtInSampleId
    OutlinedButton(onClick = onOpen, enabled = vm.operation == null,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(when {
            id in vm.pendingRanges -> "샘플 분석 이어서"
            id in vm.motionCachedIds -> "샘플 아바타 보기"
            else -> "샘플로 3D 만들기"
        })
    }
}

@Composable
private fun VideoCard(entry: CaptureEntry.Ready, hasMotion: Boolean, pending: MotionRange?, busy: Boolean, onSelectPerson: () -> Unit, onCompleted: () -> Unit, onMotion: () -> Unit, onPreview: () -> Unit, onDetails: () -> Unit, onExport: () -> Unit, onShare: () -> Unit, onMatch: () -> Unit, onUpload: () -> Unit, onDelete: () -> Unit) {
    val m = entry.manifest
    var more by remember { mutableStateOf(false) }
    SectionCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                CaptureIcon(CaptureGlyph.Motion, Modifier.padding(12.dp), size = 26.dp)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(m.activity.movement, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${m.activity.sport} · ${m.cameraView}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Box {
                IconButton(onClick = { more = true }, enabled = !busy, modifier = Modifier.semantics { contentDescription = "영상 더보기" }) { CaptureIcon(CaptureGlyph.More, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                    if (hasMotion || pending != null) DropdownMenuItem(text = { Text("전체 영상에서 사람 선택") }, onClick = { more = false; onSelectPerson() })
                    if (hasMotion && pending != null) DropdownMenuItem(text = { Text("중단된 분석 이어서") }, onClick = { more = false; onMotion() })
                    DropdownMenuItem(text = { Text("원본 재생 · 장면 선택") }, onClick = { more = false; onPreview() })
                    DropdownMenuItem(text = { Text("SNS 짧은 영상 만들기") }, onClick = { more = false; onShare() }, enabled = !busy)
                    DropdownMenuItem(text = { Text("경기 수동 기록") }, onClick = { more = false; onMatch() }, enabled = !busy)
                    DropdownMenuItem(text = { Text("영상 정보") }, onClick = { more = false; onDetails() }, enabled = !busy)
                    DropdownMenuItem(text = { Text("내 영상에서 삭제", color = MaterialTheme.colorScheme.error) }, onClick = { more = false; onDelete() }, enabled = !busy)
                    DropdownMenuItem(text = { Text("ZIP 내보내기") }, onClick = { more = false; onExport() }, enabled = !busy)
                    DropdownMenuItem(text = { Text("아바타 동작만 서버에 저장") }, onClick = { more = false; onUpload() }, enabled = !busy && hasMotion)
                }
            }
        }
        Text("${dateLabel(m.createdAt)} · ${String.format(Locale.ROOT, "%.1f", m.video.durationMs / 1000.0)}초", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = if (hasMotion) onCompleted else onMotion, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
            CaptureIcon(CaptureGlyph.Motion, size = 20.dp, color = MaterialTheme.colorScheme.onPrimary)
            Spacer(Modifier.width(8.dp)); Text(if (hasMotion) "분석 결과 보기" else if (pending != null) "분석 이어서" else "바로 분석")
        }

    }
}

@Composable
private fun SettingsPage(vm: CaptureViewModel) {
    val busy = vm.operation != null
    val account: AccountViewModel = viewModel()
    LaunchedEffect(vm.serverUrl) { account.observeServer(vm.serverUrl) }
    var showSignIn by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        SectionCard {
            Text("화면 테마", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Column(Modifier.fillMaxWidth().selectableGroup()) {
                ThemeOption("화이트 모드", selected = !vm.darkMode) { vm.selectDarkMode(false) }
                ThemeOption("다크 모드", selected = vm.darkMode) { vm.selectDarkMode(true) }
            }
        }
        SectionCard {
            Text("계정", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            if (account.session != null) {
                Text("로그인됨")
                OutlinedButton(onClick = { showSignIn = false; account.logout() }) { Text("로그아웃") }
            } else if (showSignIn) {
                AccountSignIn(vm.serverUrl, account, scrollable = false)
            } else {
                OutlinedButton(onClick = { showSignIn = true }) { Text("로그인 · 회원가입") }
            }
        }
        NotificationSettings()
        SectionCard {
            Text("서버 보관 · 선택 사항", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("내 영상에서 3D를 만든 뒤 더보기를 눌러 관절 좌표와 재생 시간을 저장하세요. 영상은 이 기기에 보관됩니다.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(vm.serverUrl, vm::editServerUrl, label = { Text("서버 주소") }, placeholder = { Text("https://서버주소") }, enabled = !busy,
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(vm.bearerToken, vm::editToken, label = { Text("인증 토큰") }, enabled = !busy,
                modifier = Modifier.fillMaxWidth(), singleLine = true, visualTransformation = PasswordVisualTransformation())
            Text("토큰은 HTTPS에만 전송하며 앱에 저장하지 않아요. 개발 서버는 별도로 실행해야 해요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        SectionCard {
            Text("서버 아바타", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            OutlinedButton(onClick = vm::listRemote, enabled = !busy) { Text("내 아바타 목록 불러오기") }
            vm.remoteMotions.forEach { item ->
                TextButton(onClick = { vm.download(item.captureId) }, enabled = !busy) {
                    Text("아바타 ${item.captureId.take(8)} · ${item.durationUs / 1_000_000}초 · 복원")
                }
            }
        }
        SectionCard {
            Text("3D 미리보기 안내", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("영상 속에서 선택한 사람을 추적해 골반 기준 3D 아바타로 보여줘요. 선택한 사람을 식별하기 어려운 장면은 비워 둬요.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ThemeOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SectionCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

private fun dateLabel(value: String): String = runCatching {
    DateTimeFormatter.ofPattern("M월 d일 HH:mm").withZone(ZoneId.systemDefault()).format(Instant.parse(value))
}.getOrDefault(value)

@Composable
private fun CaptureDetails(entry: CaptureEntry.Ready, sample: Boolean, onDismiss: () -> Unit) {
    val m = entry.manifest
    AlertDialog(onDismissRequest = onDismiss, title = { Text("영상 정보") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("${m.activity.sport} · ${m.activity.movement}\n${m.cameraView} · ${if (m.source == "import") "가져온 영상" else "앱 촬영"}")
            Text("${m.video.width} × ${m.video.height}\n${String.format(Locale.ROOT, "%.1f", m.video.durationMs / 1000.0)}초 · ${String.format(Locale.ROOT, "%.1f", m.video.sizeBytes / 1048576.0)} MiB" + (m.video.nominalFps?.let { "\n파일 FPS $it" } ?: ""))
            if (sample) Text("샘플 원본 · Lateral Squat Wave\n미 해병대 훈련교육사령부 / Matthew Holfinger (DVIDS)", style = MaterialTheme.typography.bodySmall)
            Text("세션 ID\n${m.sessionId}", style = MaterialTheme.typography.bodySmall)
            Text("촬영 ID\n${m.captureId}", style = MaterialTheme.typography.bodySmall)
            Text("파일 FPS는 실제 촬영 간격을 보장하지 않아요.", style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("닫기") } })
}

@Composable
private fun RequestMotionNotifications(working: Boolean) {
    if (Build.VERSION.SDK_INT < 33) return
    val context = LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences("motion-notifications", Context.MODE_PRIVATE) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { /* Analysis also runs with notifications off. */ }
    LaunchedEffect(working) {
        if (working && !preferences.getBoolean("requested", false) &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            preferences.edit().putBoolean("requested", true).apply()
            ask.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
private fun NotificationSettings() {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var enabled by remember { mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled()) }
    DisposableEffect(owner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) enabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    if (!enabled) SectionCard {
        Text("분석 완료 알림이 꺼져 있어요", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text("완료된 아바타는 내 영상에서도 열 수 있어요.", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }) { Text("알림 설정 열기") }
    }
}
