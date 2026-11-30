package com.upphysical.app.deviceqa

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Rect
import android.accessibilityservice.AccessibilityServiceInfo
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.lifecycle.ViewModelProvider
import com.upphysical.app.MainActivity
import com.upphysical.app.account.*
import com.upphysical.app.capture.CaptureViewModel
import com.upphysical.app.matchplay.PlayClient
import com.upphysical.app.matchplay.PlayViewModel
import com.upphysical.app.matchrecords.*
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable internal data class RecordsTestAccount(val label:String,val email:String,val password:String,val user_id:String="",val synthetic_kakao_identity:Boolean=false){override fun toString()="RecordsTestAccount(<redacted>)"}
@Serializable private data class RecordsTestInput(val schema_version:String,val synthetic_only:Boolean,val mode:String,val server_url:String,val accounts:List<RecordsTestAccount>,val record_ids:List<String>,val guest_ids:List<String>,val legacy_meeting_id:String)

/** Real production clients and Activity. Input/credentials/code/tokens never enter status output. */
internal suspend fun verifyPersonalRecordsDevice(test:Instrumentation):String {
 var phase="READ_PRIVATE_INPUT";var screen:RecordsTestUi?=null
 fun mark(value:String){phase=value;test.sendStatus(0,Bundle().apply{putString("personalRecordsPhase",value)})}
 try{
  val file=File(test.targetContext.cacheDir,"personal-records-qa-input.json")
  val bytes=try{check(file.isFile&&file.length() in 1..32768);file.readBytes().also{check(it.size<=32768)}}finally{check(!file.exists()||file.delete())}
  val input=Json{ignoreUnknownKeys=false}.decodeFromString<RecordsTestInput>(bytes.decodeToString(throwOnInvalidSequence=true))
  check(input.schema_version=="up-physical-personal-records-device-v1"&&input.synthetic_only)
  val official=input.mode=="official-synthetic";check(official||input.mode=="personal-email")
  check(input.server_url==if(official)"https://localhost:18444/"else "https://localhost:18443/")
  val labels=if(official)setOf("a","b","c","d","legacy-a","legacy-b")else setOf("a","b")
  check(input.accounts.map{it.label}.toSet()==labels&&input.accounts.size==labels.size)
  input.accounts.forEach{a->
   val expected=if(official)"personal-records-qa-${a.label}@up-physical.invalid"else "personal-records-qa-email-${a.label}@up-physical.invalid"
   check(a.email==expected&&a.password.codePointCount(0,a.password.length)>=6&&a.password.toByteArray().size<=72)
   check(a.synthetic_kakao_identity==(official&&a.label in setOf("a","b","c","d")))
   if(official||a.user_id.isNotEmpty())recordUuid(a.user_id)
  }
  if(official){check(input.record_ids.size==2&&input.guest_ids.size==3);(input.record_ids+input.guest_ids+input.legacy_meeting_id).forEach(::recordUuid)}else check(input.record_ids.isEmpty()&&input.guest_ids.isEmpty()&&input.legacy_meeting_id.isEmpty())
  mark("INPUT_VALIDATED_NO_REQUEST_BEFORE_VALIDATION")
  val ui=RecordsTestUi(test,input.server_url,input.accounts.associateBy{it.label});screen=ui
  ui.start()
  if(official)verifyOfficialRecords(ui,input,::mark)else verifyEmailRecords(ui,::mark)
  mark("PASS_CORE_RECORD_SCENARIOS")
  return "PASS mode=${input.mode} privateInputDeleted=true actualProductionClients=true realMainActivity=true originalCapturesSelected=false realKakaoOAuth=false rawCredentialsLogged=false"
 }catch(e:Exception){
  // Observe the still-open real UI before finally closes it. Diagnostic failures never
  // replace the original test failure, and no raw text/field/credential is emitted.
  runCatching{screen?.diagnostic()}.onFailure{test.sendStatus(0,Bundle().apply{putString("personalRecordsDiag","snapshotFailure=${it.javaClass.simpleName}")})}
  return "FAIL phase=$phase type=${e.javaClass.simpleName} lastAction=${screen?.lastAction?:"NONE"} rawCredentialsLogged=false"
 }
 finally{withContext(NonCancellable){screen?.close()}}
}

internal enum class RecordsLabelProbe{KNOWN,HOLD_BANNER,LATEST_SCORE}

internal class RecordsTestUi(val test:Instrumentation,val origin:String,val accounts:Map<String,RecordsTestAccount>){
 lateinit var activity:MainActivity;lateinit var account:AccountViewModel;lateinit var vm:RecordViewModel
 val sessions=mutableMapOf<String,AccountSession>()
 var createdAccounts=0;var reusedAccounts=0
 var lastAction="NONE";private set
 private var lastMatches=0;private var lastTargets=0;private var lastScrollAttempts=0
 private fun action(kind:String){lastAction=kind;lastMatches=0;lastTargets=0;lastScrollAttempts=0}
 suspend fun diagnostic(){
  val nodes=ownTree(test)
  fun known(value:String)=nodes.any{it.text?.toString()==value||it.contentDescription?.toString()==value}
  val flags=test.uiAutomation.serviceInfo.flags
  test.sendStatus(0,Bundle().apply{putString("personalRecordsDiag","lastAction=$lastAction ownRootVisible=${nodes.isNotEmpty()} ownNodes=${nodes.size} lastMatches=$lastMatches lastTargets=$lastTargets scrollAttempts=$lastScrollAttempts interactiveWindows=${flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS!=0} localTab=${known("기기 개인 기록")} sharedTab=${known("참가·공유 기록")} createSingles=${known("단식 기록 만들기")} createDoubles=${known("복식 기록 만들기")} singlesEditor=${known("단식 개인 기록")}")})
  if(this::vm.isInitialized)withContext(Dispatchers.Main){
   val notice=when(vm.notice){null->"NONE";"기기에 기록을 저장하지 못했습니다. 저장 공간을 확인해 주세요"->"STORAGE_WRITE";"기기 개인 기록을 읽지 못했습니다. 기존 파일은 유지됩니다"->"STORAGE_READ";else->"OTHER"}
   test.sendStatus(0,Bundle().apply{putString("personalRecordsDiag","selectedLocal=${vm.selectedLocal!=null} localCount=${vm.local.size} anonymous=${vm.scope.anonymous} modelSession=${vm.session!=null} accountSession=${account.session!=null} bound=${vm.session==account.session} busy=${vm.busy} saving=${vm.saving} unsaved=${vm.unsaved} noticeKind=$notice stateFileExists=${File(test.targetContext.filesDir,"personal-match-records-v1/records-v1.json").isFile}")})
  }
 }
 suspend fun start(){
  withContext(Dispatchers.Main){Unit} // finish Application.onCreate before observing SDK/UI state
  requireUnlocked(test)
  activity=test.startActivitySync(Intent(test.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))as MainActivity
  withContext(Dispatchers.Main){activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);account=ViewModelProvider(activity)[AccountViewModel::class.java];account.logout();vm=ViewModelProvider(activity)[RecordViewModel::class.java]}
  tap("경기")
  tap("개인 경기 기록")
 }
 suspend fun authenticate(label:String,signup:Boolean=false):AccountSession{
  val a=checkNotNull(accounts[label]);val client=AccountClient(origin)
  var reused=false
  val signed=try{client.authenticate(a.email,a.password,signup)}catch(e:ApiHttpException){if(signup&&e.status==409){reused=true;client.authenticate(a.email,a.password,false)}else throw e}
  if(signup){if(reused)reusedAccounts++else createdAccounts++}
  if(a.user_id.isNotEmpty())check(signed.userId==a.user_id)
  sessions[label]=signed;return signed
 }
 suspend fun login(label:String){
  val a=checkNotNull(accounts[label]);val signed=sessions[label]?:authenticate(label)
  withContext(Dispatchers.Main){account.observeServer(ViewModelProvider(activity)[CaptureViewModel::class.java].serverUrl);account.login(origin,a.email,a.password,false)}
  waitMain{account.session?.let{it.userId==signed.userId&&it.origin==origin}==true&&vm.session==account.session}
 }
 suspend fun waitMain(condition:()->Boolean)=withTimeout(30_000){action("WAIT_MODEL");while(!withContext(Dispatchers.Main){condition()}){requireUnlocked(test);delay(60)}}
 private class Scan{var attempts=0;var forward=true}
 private fun viewportSignature(nodes:List<AccessibilityNodeInfo>,viewport:Rect):List<List<Int>> = nodes.mapNotNull{n->
  val clipped=Rect();n.getBoundsInScreen(clipped)
  if(!clipped.intersect(viewport))null else listOf(n.hashCode(),clipped.left,clipped.top,clipped.right,clipped.bottom)
 }.sortedWith(compareBy<List<Int>>{it[0]}.thenBy{it[1]}.thenBy{it[2]})
 private fun providerFreshTree():List<AccessibilityNodeInfo>{
  requireUnlocked(test)
  val root=test.uiAutomation.rootInActiveWindow?:return emptyList()
  if(root.packageName?.toString()!=test.targetContext.packageName||!root.refresh())return emptyList()
  val queue=ArrayDeque<Pair<AccessibilityNodeInfo,Int>>();val seen=mutableSetOf<AccessibilityNodeInfo>();val result=mutableListOf<AccessibilityNodeInfo>()
  queue.add(root to 0)
  while(queue.isNotEmpty()){
   val(n,depth)=queue.removeFirst();if(!seen.add(n))continue
   check(seen.size<=512&&depth<=40&&n.childCount<=128)
   if(n.packageName?.toString()!=test.targetContext.packageName||!n.refresh())continue
   if(n.isVisibleToUser)result+=n
   check(n.childCount<=128)
   for(i in 0 until n.childCount)n.getChild(i)?.let{queue.add(it to depth+1)}
  }
  return result
 }
 private suspend fun scrollMissing(scan:Scan,providerFresh:Boolean=false){
  requireUnlocked(test)
  if(scan.attempts<10){
   val root=test.uiAutomation.rootInActiveWindow
   if(root?.packageName?.toString()!=test.targetContext.packageName){delay(120);return}
   if(providerFresh&&!root.refresh()){delay(120);return}
   val rootBounds=Rect();root.getBoundsInScreen(rootBounds)
   val before=if(providerFresh)providerFreshTree()else ownTree(test)
   val viewports=before.filter{it.isScrollable&&it.isEnabled}.mapNotNull{n->
    val r=Rect();n.getBoundsInScreen(r)
    if(r.intersect(rootBounds)&&r.width()>24&&r.height()>80)r else null
   }.distinct()
   if(viewports.isNotEmpty()){
    val maxArea=viewports.maxOf{it.width().toLong()*it.height()}
    val largest=viewports.filter{it.width().toLong()*it.height()==maxArea}
    check(largest.size==1)
    val viewport=largest.single();val signature=viewportSignature(before,viewport)
    swipeOwnViewport(viewport,scan.forward);scan.attempts++;delay(250)
    val progressed=viewportSignature(if(providerFresh)providerFreshTree()else ownTree(test),viewport)!=signature
    // Accepted AX scroll actions can be no-ops at an edge. Actual viewport geometry,
    // never raw text or action acceptance, determines when this search reverses.
    if(!progressed)scan.forward=!scan.forward
    test.sendStatus(0,Bundle().apply{putString("personalRecordsScrollDiag","ownViewport=true attempt=${scan.attempts} progressed=$progressed nextForward=${scan.forward}")})
   }
  }
  lastScrollAttempts=scan.attempts
  delay(120)
 }
 suspend fun label(text:String,probe:RecordsLabelProbe=RecordsLabelProbe.KNOWN,providerFresh:Boolean=false)=withTimeout(20_000){
  action("WAIT_${probe.name}_LABEL");val scan=Scan()
  fun found(nodes:List<AccessibilityNodeInfo>)=nodes.any{it.text?.toString()?.contains(text)==true||it.contentDescription?.toString()?.contains(text)==true}
  while(true){
   val cached=ownTree(test);val cachedFound=found(cached);val cachedScrollers=cached.count{it.isScrollable}
   fun bounds(nodes:List<AccessibilityNodeInfo>)=nodes.filter{it.isScrollable}.take(4).joinToString(";"){n->Rect().also(n::getBoundsInScreen).toShortString()}
   val cachedBounds=bounds(cached);val fresh=if(providerFresh)providerFreshTree()else cached
   if(providerFresh)test.sendStatus(0,Bundle().apply{putString("personalRecordsTreeProbe","probe=${probe.name} cachedNodes=${cached.size} freshNodes=${fresh.size} cachedFound=$cachedFound freshFound=${found(fresh)} cachedScrollers=$cachedScrollers freshScrollers=${fresh.count{it.isScrollable}} cachedViewportBounds=$cachedBounds freshViewportBounds=${bounds(fresh)}")})
   if(found(fresh))break
   scrollMissing(scan,providerFresh)
  }
 }
 suspend fun tap(text:String){
  withTimeout(20_000){
   action(when{text=="단식 기록 만들기"->"TAP_CREATE_SINGLES";text=="개인 경기 기록"->"TAP_RECORDS_NAV";text.startsWith("1세트 ")->"TAP_SCORE_PICKER";text.toIntOrNull()!=null->"TAP_SCORE_NUMBER";text.startsWith("지역:")->"TAP_REGION_PICKER";text=="서울"->"TAP_REGION_SEOUL";else->"TAP_KNOWN_CONTROL"})
   val scan=Scan();while(true){
   requireUnlocked(test)
   val labels=ownTree(test).filter{it.text?.toString()==text||it.contentDescription?.toString()==text}
   lastMatches=labels.size
   val targets=labels.mapNotNull{label->var n:AccessibilityNodeInfo?=label;var found:AccessibilityNodeInfo?=null;repeat(6){val c=n;if(found==null&&c!=null&&c.packageName?.toString()==test.targetContext.packageName&&c.isVisibleToUser&&c.isClickable&&c.isEnabled)found=c;n=c?.parent};found}.distinct()
   check(targets.size<=1)
   lastTargets=targets.size
   if(targets.size==1&&targets.single().performAction(AccessibilityNodeInfo.ACTION_CLICK))break
   scrollMissing(scan)
  }}
 }
 suspend fun field(label:String,value:String){
  withTimeout(20_000){action("SET_KNOWN_FIELD");val scan=Scan();while(true){
   requireUnlocked(test)
   fun named(n:AccessibilityNodeInfo)=listOf(n.text,n.hintText,n.contentDescription).any{it?.toString()==label}
   val matches=ownTree(test).filter{n->n.isEditable&&(named(n)||(0 until n.childCount.coerceAtMost(128)).any{n.getChild(it)?.let(::named)==true})}
   check(matches.size<=1)
   if(matches.size==1){check(matches.single().performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply{putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value)}));break}
   scrollMissing(scan)
  }}
 }
 private fun toggleLabels(nodes:List<AccessibilityNodeInfo>,label:String)=nodes.filter{n->
  (n.text?.toString()==label||n.contentDescription?.toString()==label)&&n.refresh()
 }.filter{n->
  var current:AccessibilityNodeInfo?=n;var editable=false
  repeat(4){val a=current;if(a!=null&&a.packageName?.toString()==test.targetContext.packageName){editable=editable||a.isEditable||a.isPassword;current=a.parent}else current=null}
  !editable&&(n.text?.toString()==label||n.contentDescription?.toString()==label)
 }
 private fun labelRowChecks(labels:List<AccessibilityNodeInfo>,nodes:List<AccessibilityNodeInfo>,expectedClass:String):List<AccessibilityNodeInfo> {
  val candidates=nodes.filter{it.packageName?.toString()==test.targetContext.packageName&&it.className?.toString()==expectedClass}.filter{it.refresh()&&it.packageName?.toString()==test.targetContext.packageName&&it.className?.toString()==expectedClass}
  return labels.flatMap{label->
  val labelBounds=Rect();label.getBoundsInScreen(labelBounds)
  val container=label.parent?.takeIf{it.packageName?.toString()==test.targetContext.packageName}
  candidates.filter{n->
   val r=Rect();n.getBoundsInScreen(r)
   var current:AccessibilityNodeInfo?=n;var associated=n==label
   repeat(4){val a=current;if(a!=null&&a.packageName?.toString()==test.targetContext.packageName){if(container!=null&&a==container)associated=true;current=a.parent}else current=null}
   associated&&n.packageName?.toString()==test.targetContext.packageName&&n.isCheckable&&n.isClickable&&n.isVisibleToUser&&n.isEnabled&&r.width()>0&&r.height()>0&&r.top<labelBounds.bottom&&r.bottom>labelBounds.top
  }
 }.distinct()
 }
 suspend fun check(label:String)=selectToggle(label,"android.widget.CheckBox")
 suspend fun radio(label:String)=selectToggle(label,"android.widget.RadioButton")
 private suspend fun selectToggle(label:String,expectedClass:String){
  withTimeout(20_000){action("CHECK_SNAPSHOT_ACK");val scan=Scan();while(true){
   requireUnlocked(test);val nodes=ownTree(test);val labels=toggleLabels(nodes,label)
   val boxes=labelRowChecks(labels,nodes,expectedClass)
   lastMatches=labels.size;lastTargets=boxes.size
   val anchor=labels.singleOrNull()?.let{Rect().also(it::getBoundsInScreen)}
   test.sendStatus(0,Bundle().apply{putString("personalRecordsCheckDiag","expectedRole=${expectedClass.substringAfterLast('.')} labelCount=${labels.size} sameRowCandidates=${boxes.size} candidateMeta=${boxes.take(16).joinToString(";"){b->val r=Rect();b.getBoundsInScreen(r);"class=${b.className?.toString()?.substringAfterLast('.')} checked=${b.isChecked} clickable=${b.isClickable} enabled=${b.isEnabled} sameLabelY=${anchor?.let{r.top<it.bottom&&r.bottom>it.top}} deltaY=${anchor?.let{r.centerY()-it.centerY()}}"}}")})
   check(boxes.size<=1)
   if(boxes.size==1){
    val clickedTarget=boxes.single();val clickedClass=clickedTarget.className?.toString();val clickedWindow=clickedTarget.windowId
    if(!boxes.single().isChecked){val clicked=boxes.single().performAction(AccessibilityNodeInfo.ACTION_CLICK);test.sendStatus(0,Bundle().apply{putString("personalRecordsCheckDiag","expectedRole=${expectedClass.substringAfterLast('.')} labelCount=${labels.size} sameRowCandidates=1 clickAccepted=$clicked")});check(clicked)}
    withTimeout(2_000){while(true){
     requireUnlocked(test)
     val freshNodes=ownTree(test);val freshLabels=toggleLabels(freshNodes,label)
     val freshBoxes=labelRowChecks(freshLabels,freshNodes,expectedClass)
     val radios=freshNodes.filter{it.className?.toString()=="android.widget.RadioButton"}
     val selectedSummary=freshNodes.any{listOf(it.text,it.contentDescription).any{t->t?.toString()?.startsWith("선택한 회원: ")==true}}
     test.sendStatus(0,Bundle().apply{putString("personalRecordsPostCheckDiag","staticLabelCount=${freshLabels.size} candidates=${freshBoxes.size} candidateChecked=${freshBoxes.count{it.isChecked}} candidateSelected=${freshBoxes.count{it.isSelected}} radioVisible=${radios.size} radioChecked=${radios.count{it.isChecked}} radioSelected=${radios.count{it.isSelected}} knownSelectedSummaryPresent=$selectedSummary")})
     check(freshBoxes.size<=1)
     val original=clickedTarget;val originalRefreshed=original.refresh();val originalBounds=Rect();original.getBoundsInScreen(originalBounds)
     val freshTarget=freshBoxes.singleOrNull();val matchedRefreshed=freshTarget?.refresh();val matchedBounds=Rect();freshTarget?.getBoundsInScreen(matchedBounds)
     val freshAnchor=freshLabels.singleOrNull()?.let{Rect().also(it::getBoundsInScreen)}
     test.sendStatus(0,Bundle().apply{putString("personalRecordsNodeRefreshDiag","originalRefresh=$originalRefreshed originalChecked=${original.isChecked} originalSelected=${original.isSelected} originalVisible=${original.isVisibleToUser} originalOwn=${original.packageName?.toString()==test.targetContext.packageName} originalSameY=${freshAnchor?.let{originalBounds.top<it.bottom&&originalBounds.bottom>it.top}} originalDeltaY=${freshAnchor?.let{originalBounds.centerY()-it.centerY()}} matchedRefresh=$matchedRefreshed matchedChecked=${freshTarget?.isChecked} matchedSelected=${freshTarget?.isSelected} matchedVisible=${freshTarget?.isVisibleToUser} matchedSameY=${freshAnchor?.let{matchedBounds.top<it.bottom&&matchedBounds.bottom>it.top}} matchedDeltaY=${freshAnchor?.let{matchedBounds.centerY()-it.centerY()}}")})
     val activeRoot=test.uiAutomation.rootInActiveWindow
     fun activeChecked(n:AccessibilityNodeInfo,kind:String):Boolean {
      val rootOwn=activeRoot?.packageName?.toString()==test.targetContext.packageName
      val own=n.packageName?.toString()==test.targetContext.packageName
      val activeWindowMatches=n.windowId==activeRoot?.windowId;val originalWindowMatches=n.windowId==clickedWindow;val classMatches=n.className?.toString()==clickedClass
      // Compose1.9.1 intentionally makes a selected RadioButton non-clickable.
      // Initial unique targeting still requires clickable; completion requires checked.
      val postClickable=n.isClickable||(clickedClass=="android.widget.RadioButton"&&n.isChecked)
      test.sendStatus(0,Bundle().apply{putString("personalRecordsPredicateDiag","kind=$kind rootOwn=$rootOwn nodeOwn=$own initialClass=$clickedClass nodeClass=${n.className} classMatches=$classMatches initialWindow=$clickedWindow activeWindow=${activeRoot?.windowId} nodeWindow=${n.windowId} activeWindowMatches=$activeWindowMatches originalWindowMatches=$originalWindowMatches checkable=${n.isCheckable} clickable=${n.isClickable} postClickableValid=$postClickable enabled=${n.isEnabled} visible=${n.isVisibleToUser} checked=${n.isChecked}")})
      return rootOwn&&own&&activeWindowMatches&&originalWindowMatches&&classMatches&&n.isCheckable&&postClickable&&n.isEnabled&&n.isVisibleToUser&&n.isChecked
     }
     // Selecting a member inserts summary content and reflows the same RadioButton.
     // Its original semantic identity remains authoritative after cache-bypass refresh;
     // reusing the old label-row geometry would reject a successful real selection.
     val originalConfirmed=originalRefreshed&&activeChecked(original,"original")
     val replacementConfirmed=!originalRefreshed&&matchedRefreshed==true&&freshTarget!=null&&activeChecked(freshTarget,"qualifiedReplacement")
     if(originalConfirmed||replacementConfirmed){test.sendStatus(0,Bundle().apply{putString("personalRecordsCheckDiag","recheckedUnique=true recheckedChecked=true clickedIdentityVerified=$originalConfirmed qualifiedReplacement=$replacementConfirmed")});break};delay(60)
    }}
    break
   }
   scrollMissing(scan)
  }}
 }
 suspend fun score(team:String,old:Int,new:Int){
  tap("1세트 $team: $old")
  selectPopupNumber(new)
  // A menu click is insufficient: the production editor must show the chosen value.
  label("1세트 $team: $new")
 }
 private suspend fun selectPopupNumber(value:Int)=withTimeout(20_000){
  require(value in 0..99);action("SELECT_VISIBLE_POPUP_NUMBER")
  var gestures=0
  while(true){
   requireUnlocked(test)
   val nodes=ownTree(test)
   fun number(node:AccessibilityNodeInfo):Int?=listOf(node.text,node.contentDescription).firstNotNullOfOrNull{it?.toString()?.takeIf{t->t.matches(Regex("[0-9]{1,2}"))}?.toIntOrNull()?.takeIf{n->n in 0..99}}
   val choices=nodes.mapNotNull{n->number(n)?.let{it to n}}
   val exact=choices.filter{it.first==value}.map{it.second}
   val targets=exact.mapNotNull{label->var n:AccessibilityNodeInfo?=label;var target:AccessibilityNodeInfo?=null;repeat(6){val c=n;if(target==null&&c!=null&&c.packageName?.toString()==test.targetContext.packageName&&c.isVisibleToUser&&c.isClickable&&c.isEnabled)target=c;n=c?.parent};target}.distinct()
   lastMatches=exact.size;lastTargets=targets.size
   check(targets.size<=1)
   if(targets.size==1){
    // Fresh visible own-package node only. Never click an offscreen virtual ID.
    check(targets.single().refresh()&&targets.single().isVisibleToUser&&targets.single().isEnabled)
    check(targets.single().performAction(AccessibilityNodeInfo.ACTION_CLICK));break
   }
   val values=choices.map{it.first}.distinct()
   if(values.size<3){delay(120);continue} // Wait for the actual numeric popup, not the editor.
   val choiceBounds=choices.map{val r=Rect();it.second.getBoundsInScreen(r);r}
   val containers=nodes.filter{it.isScrollable&&it.isEnabled}.map{n->val r=Rect();n.getBoundsInScreen(r);r}
    .filter{r->r.width()>24&&r.height()>80&&choiceBounds.all{r.contains(it.centerX(),it.centerY())}}.distinct()
   check(containers.size==1)
   check(gestures<8)
   test.sendStatus(0,Bundle().apply{putString("personalRecordsPopupDiag","visibleChoices=${values.size} minChoice=${values.min()} maxChoice=${values.max()} targetVisible=false gesture=$gestures ownPopupBounds=true")})
   val upward=value>values.max()
   swipeOwnViewport(containers.single(),upward)
   gestures++;lastScrollAttempts=gestures
   delay(250)
  }
 }
 private suspend fun swipeOwnViewport(bounds:Rect,upward:Boolean){
  requireUnlocked(test)
  check(test.uiAutomation.rootInActiveWindow?.packageName?.toString()==test.targetContext.packageName)
  val x=bounds.exactCenterX();val startY=bounds.top+bounds.height()*(if(upward).80f else .30f);val endY=bounds.top+bounds.height()*(if(upward).30f else .80f)
  check(bounds.contains(x.toInt(),startY.toInt())&&bounds.contains(x.toInt(),endY.toInt()))
  val downTime=SystemClock.uptimeMillis();var released=false
  fun inject(action:Int,y:Float){val event=MotionEvent.obtain(downTime,SystemClock.uptimeMillis(),action,x,y,0);try{event.source=InputDevice.SOURCE_TOUCHSCREEN;check(test.uiAutomation.injectInputEvent(event,true))}finally{event.recycle()}}
  try{
   inject(MotionEvent.ACTION_DOWN,startY)
   for(step in 1..10){delay(50);inject(MotionEvent.ACTION_MOVE,startY+(endY-startY)*step/10f)}
   delay(100) // release at rest instead of adding a fling to the observed half viewport
   inject(MotionEvent.ACTION_UP,endY);released=true
  }finally{if(!released)runCatching{inject(MotionEvent.ACTION_CANCEL,startY)}}
 }
 suspend fun recreatePendingEditor(id:String,note:String){
  val monitor=test.addMonitor(MainActivity::class.java.name,null,false)
  try{
   withContext(Dispatchers.Main){val r=checkNotNull(vm.selectedLocal);check(r.id==id);vm.editLocal(r.copy(memo=note));check(vm.unsaved);activity.recreate()}
   val next=test.waitForMonitorWithTimeout(monitor,15_000)as? MainActivity?:error("Activity recreation did not complete")
   activity=next
   withContext(Dispatchers.Main){activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);account=ViewModelProvider(activity)[AccountViewModel::class.java];vm=ViewModelProvider(activity)[RecordViewModel::class.java];check(vm.selectedLocal?.id==id&&vm.selectedLocal?.memo==note)}
   label("단식 개인 기록")
   waitMain{vm.selectedLocal?.id==id&&!vm.unsaved&&!vm.saving}
  }finally{test.removeMonitor(monitor)}
 }
 suspend fun localList(device:Boolean){waitMain{!vm.unsaved&&!vm.saving};withContext(Dispatchers.Main){vm.closeLocal();vm.closeRemote();vm.chooseDevice(device)};tap("기기 개인 기록")}
 suspend fun openLocal(r:LocalMatchRecord,device:Boolean){localList(device);waitMain{vm.local.any{it.id==r.id}};tap("기기 기록 열기 · ${r.id.takeLast(6)}");waitMain{vm.selectedLocal?.id==r.id}}
 suspend fun shared(id:String){withContext(Dispatchers.Main){vm.closeLocal();vm.closeRemote()};tap("참가·공유 기록");waitMain{!vm.busy&&vm.remote.any{it.id==id}};tap("참가 기록 열기 · ${id.takeLast(6)}");waitMain{!vm.busy&&vm.selectedRemote?.id==id}}
 suspend fun voteOnScreen(id:String,version:Long){shared(id);label("참가자 확인 · 버전 $version");check("버전 ${version}의 참가자·팀·전체 세트를 확인했습니다");tap("버전 $version 점수에 동의");waitMain{!vm.busy}}
 suspend fun close(){if(!this::activity.isInitialized)return;withContext(Dispatchers.Main){if(this@RecordsTestUi::account.isInitialized)account.logout();if(this@RecordsTestUi::vm.isInitialized)vm.detach();activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);activity.finish()};sessions.clear()}
}

private suspend fun verifyEmailRecords(ui:RecordsTestUi,mark:(String)->Unit){
 mark("A_OFFLINE_UI_CREATE_AND_AUTOSAVE")
 mark("A_CREATE_BUTTON_CLICK");ui.tap("단식 기록 만들기")
 mark("A_CREATE_SELECTED_LOCAL");ui.waitMain{ui.vm.selectedLocal!=null}
 var first=withContext(Dispatchers.Main){checkNotNull(ui.vm.selectedLocal)}
 mark("A_SCORE_A_OPEN_AND_SELECT");ui.score("A팀(내 팀)",0,6)
 ui.waitMain{ui.vm.selectedLocal?.sets?.firstOrNull()?.a==6}
 mark("A_SCORE_B_OPEN_AND_SELECT");ui.score("B팀(상대 팀)",0,2)
 ui.waitMain{ui.vm.selectedLocal?.sets==listOf(RecordSet(6,2))}
 mark("A_REGION_PICKER_OPEN");ui.tap("지역: 선택 안 함")
 mark("A_REGION_SEOUL_SELECT");ui.tap("서울")
 mark("A_PRIVATE_MEMO_INPUT")
 ui.field("개인 메모 · 기기에만 저장","[테스트] PRIVATE_NOTE_NOT_SHARED")
 mark("A_ACTIVITY_RECREATION_RETAINS_PENDING_EDITOR")
 ui.recreatePendingEditor(first.id,"[테스트] PRIVATE_NOTE_NOT_SHARED")
 ui.waitMain{!ui.vm.unsaved&&!ui.vm.saving&&ui.vm.selectedLocal?.sets==listOf(RecordSet(6,2))}
 first=withContext(Dispatchers.Main){checkNotNull(ui.vm.selectedLocal)}
 val sourceGuest=first.participants.single{it.guestId.isNotEmpty()}.guestId
 mark("A_PRIVATE_ALIAS_UI_EDIT")
 ui.tap("별칭 수정");ui.field("별칭","[테스트] PRIVATE_ALIAS_NOT_SHARED");ui.tap("저장")
 ui.waitMain{ui.vm.guests.any{it.id==sourceGuest&&it.alias=="[테스트] PRIVATE_ALIAS_NOT_SHARED"}}
 ui.openLocal(first,true);ui.label("${first.playedOn}");ui.label("1세트 A팀(내 팀): 6")
 ui.localList(true);ui.tap("단식 기록 만들기");ui.waitMain{ui.vm.selectedLocal!=null&&ui.vm.selectedLocal?.id!=first.id}
 withContext(Dispatchers.Main){ui.vm.replaceGuest(1,sourceGuest);val r=checkNotNull(ui.vm.selectedLocal);ui.vm.editLocal(r.copy(playedOn=LocalDate.now().minusDays(1).toString(),sets=listOf(RecordSet(6,4))))}
 ui.waitMain{!ui.vm.unsaved&&!ui.vm.saving}
 val second=withContext(Dispatchers.Main){checkNotNull(ui.vm.selectedLocal)}
 check(first.id!=second.id&&second.participants.any{it.guestId==sourceGuest})
 mark("A_REAL_NEW_EMAIL_SIGNUP_AND_EXPLICIT_UPLOAD")
 val a=ui.authenticate("a",true)
 mark("A_EMAIL_SIGNUP_CREATED_${ui.createdAccounts}_REUSED_WITH_REAL_LOGIN_${ui.reusedAccounts}")
 ui.login("a")
 for(r in listOf(first,second)){
  ui.openLocal(r,true);ui.tap("현재 계정에 연결·전송");ui.tap("이 계정에 연결·전송")
  ui.waitMain{!ui.vm.busy&&ui.vm.selectedLocal?.id==r.id&&checkNotNull(ui.vm.selectedLocal).serverRevision>0}
 }
 val c=RecordClient(ui.origin);val ar1=c.record(a,first.id);val ar2=c.record(a,second.id)
 val guest=ar1.participants.single{it.guestId.isNotEmpty()}.guestId;check(ar2.participants.any{it.guestId==guest})
 check(ar1.note.isEmpty()&&ar2.note.isEmpty()&&ar1.participants.none{it.alias.contains("PRIVATE")})
 mark("A_INVITE_SIGNUP_CLAIM_OWNER_APPROVAL")
 withContext(Dispatchers.Main){ui.vm.closeLocal();ui.vm.closeRemote()};ui.tap("게스트 가입 연결")
 ui.waitMain{!ui.vm.busy&&ui.vm.serverGuests.any{it.id==guest&&it.recordCount==2}}
 ui.tap("연결 코드 만들기 · ${guest.takeLast(6)}");ui.waitMain{ui.vm.invite!=null&&!ui.vm.busy}
 val code=withContext(Dispatchers.Main){checkNotNull(ui.vm.invite).code};ui.tap("닫기")
 mark("A_INVITATION_RECEIVED_BEFORE_NEW_GUEST_SIGNUP")
 val b=ui.authenticate("b",true)
 mark("A_EMAIL_ACCOUNTS_CREATED_${ui.createdAccounts}_REUSED_WITH_REAL_LOGIN_${ui.reusedAccounts}")
 ui.login("b");ui.tap("게스트 가입 연결");ui.field("받은 게스트 연결 코드",code);ui.field("작성자에게 알려줄 이름 · 선택","[테스트] 참가자")
 ui.tap("과거 참가 기록 연결 신청");ui.waitMain{!ui.vm.busy&&ui.vm.notice?.startsWith("연결을 신청했습니다")==true}
 check(c.records(b).records.none{it.id==first.id||it.id==second.id})
 ui.login("a");ui.tap("게스트 가입 연결");ui.waitMain{!ui.vm.busy&&ui.vm.serverGuests.any{g->g.id==guest&&g.claims.any{it.claimantUserId==b.userId&&it.status=="pending"}}}
 val pending=withContext(Dispatchers.Main){ui.vm.serverGuests.single{it.id==guest}.claims.single{it.claimantUserId==b.userId&&it.status=="pending"}}
 ui.tap("연결 승인 확인 · ${pending.id.takeLast(6)}");ui.tap("본인 확인 후 연결 승인")
 ui.waitMain{!ui.vm.busy&&ui.vm.serverGuests.any{it.id==guest&&it.linkedUserId==b.userId}}
 mark("A_RECEIVED_HISTORY_DATE_PRIVACY_AND_PERSONAL_OVERLAY")
 ui.login("b");ui.shared(first.id)
 val received=c.record(b,first.id);val received2=c.record(b,second.id)
 check(recordDateFromInstant(received.playedAt)==first.playedOn&&recordDateFromInstant(received2.playedAt)==second.playedOn)
 check(received.sets==first.sets&&received2.sets==second.sets&&received.note.isEmpty()&&received.ownerId.isEmpty()&&received.participants.all{it.alias.isEmpty()&&it.guestId.isEmpty()})
 ui.label(first.playedOn);ui.label("6:2")
 check(ownTree(ui.test).none{it.text?.toString()?.let{v->v.contains("PRIVATE_NOTE_NOT_SHARED")||v.contains("PRIVATE_ALIAS_NOT_SHARED")}==true})
 ui.tap("내 개인 점수·메모 수정");ui.score("B팀(내 팀)",2,1);ui.field("나만 보는 메모 · 서버 저장","[테스트] B_ONLY_OVERLAY");ui.tap("내 개인 기록 저장")
 ui.waitMain{!ui.vm.busy&&ui.vm.selectedRemote?.personalOverlay?.note=="[테스트] B_ONLY_OVERLAY"&&ui.vm.selectedRemote?.personalOverlay?.sets==listOf(RecordSet(6,1))}
 check(c.record(a,first.id).personalOverlay==null);check(c.record(b,first.id).confirmedVersion==0L)
 mark("A_EMAIL_OFFICIAL_ELIGIBILITY_REJECTED")
 val eligibleShape=c.record(a,first.id)
 check(eligibleShape.region=="seoul"&&eligibleShape.sets==listOf(RecordSet(6,2))&&eligibleShape.participants.all{it.userId.isNotEmpty()}&&eligibleShape.participants.map{it.userId}.distinct().size==2&&c.history(a,first.id,"singles").isEmpty())
 val rejected=try{c.propose(a,eligibleShape,first.sets);false}catch(e:ApiHttpException){e.status==400}
 check(rejected&&c.record(a,first.id).confirmedVersion==0L)
 mark("A_PASS_UI_OFFLINE_SAVED_TWO_LINKED_HISTORY_PRIVATE_OVERLAY_NO_RANK")
}

private suspend fun verifyOfficialRecords(ui:RecordsTestUi,input:RecordsTestInput,mark:(String)->Unit){
 mark("B_TRUSTED_SYNTHETIC_IDENTITIES_REAL_EMAIL_JWT_LOGIN")
 input.accounts.forEach{ui.authenticate(it.label)}
 val a=checkNotNull(ui.sessions["a"]);val b=checkNotNull(ui.sessions["b"]);val cSession=checkNotNull(ui.sessions["c"]);val d=checkNotNull(ui.sessions["d"])
 val client=RecordClient(ui.origin);val play=PlayClient(ui.origin)
 val singles=LocalMatchRecord(input.record_ids[0],RecordOwner(a.origin,a.userId),1,LocalDate.now().minusDays(2).toString(),"singles",listOf(RecordSeat("a"),RecordSeat("b",input.guest_ids[0])),listOf(RecordSet(6,2)),region="seoul")
 val doubles=LocalMatchRecord(input.record_ids[1],RecordOwner(a.origin,a.userId),1,LocalDate.now().minusDays(1).toString(),"doubles",listOf(RecordSeat("a"),RecordSeat("a",input.guest_ids[0]),RecordSeat("b",input.guest_ids[1]),RecordSeat("b",input.guest_ids[2])),listOf(RecordSet(6,1)),region="seoul")
 input.guest_ids.forEach{client.ensureGuest(a,it)};client.save(a,singles);client.save(a,doubles)
 for((index,member)in listOf(b,cSession,d).withIndex()){
  val guest=input.guest_ids[index];val invite=client.invite(a,guest);val claim=client.claim(member,invite.code,"[테스트] 참가자")
  val current=client.guests(a).single{it.id==guest};client.decideClaim(a,current,current.claims.single{it.id==claim.id},true)
 }
 suspend fun rank(mode:String,s:AccountSession,expected:Int){val row=play.rankings(s,"seoul",mode).single{it.userId==s.userId};check(row.points==expected&&row.matches==1)}
 mark("B_SINGLES_FULL_SNAPSHOT_UI_CONFIRM_AND_CORRECTION")
 var r=client.propose(a,client.record(a,singles.id),singles.sets);var p=checkNotNull(r.proposal);check(p.confirmations.isEmpty())
 ui.login("a");ui.voteOnScreen(r.id,p.version);r=client.vote(b,r.id,p.id,"confirm");check(r.confirmedVersion==p.version);rank("singles",a,4);rank("singles",b,-4)
 r=client.propose(b,r,listOf(RecordSet(6,4)));p=checkNotNull(r.proposal)
 ui.voteOnScreen(r.id,p.version);rank("singles",a,4)
 r=client.vote(b,r.id,p.id,"confirm");client.vote(b,r.id,p.id,"confirm");check(r.confirmed?.sets==listOf(RecordSet(6,4)));rank("singles",a,2);rank("singles",b,-2)
 val overlay=client.personal(b,r,listOf(RecordSet(1,0)),"[테스트] PRIVATE_OVERLAY")
 check(overlay.effectiveSets()==listOf(RecordSet(1,0))&&overlay.confirmed?.sets==listOf(RecordSet(6,4)));check(client.record(a,r.id).personalOverlay==null);rank("singles",a,2)
 mark("B_DOUBLES_FOUR_VOTES_OLD_RANK_UNTIL_ALL_CORRECTION_VOTES")
 r=client.propose(a,client.record(a,doubles.id),doubles.sets);p=checkNotNull(r.proposal)
 for(member in listOf(a,b,cSession))client.vote(member,r.id,p.id,"confirm")
 check(client.record(a,r.id).confirmedVersion==0L)
 ui.login("d");ui.voteOnScreen(r.id,p.version);r=client.record(a,r.id);check(r.confirmedVersion==p.version)
 for((member,points)in listOf(a to 5,b to 5,cSession to -5,d to -5))rank("doubles",member,points)
 r=client.propose(cSession,r,listOf(RecordSet(6,3)));p=checkNotNull(r.proposal)
 for(member in listOf(a,b,cSession))client.vote(member,r.id,p.id,"confirm")
 rank("doubles",a,5);ui.voteOnScreen(r.id,p.version);client.vote(d,r.id,p.id,"confirm")
 for((member,points)in listOf(a to 3,b to 3,cSession to -3,d to -3))rank("doubles",member,points)
 mark("B_LEGACY_IMPORT_ACTUAL_NAVIGATION_AND_CORRECTION")
 val legacyA=checkNotNull(ui.sessions["legacy-a"]);val legacyB=checkNotNull(ui.sessions["legacy-b"])
 val original=play.meeting(legacyA,input.legacy_meeting_id);val originalResult=checkNotNull(original.result)
 val imported=client.importLegacy(legacyA,input.legacy_meeting_id);check(client.importLegacy(legacyA,input.legacy_meeting_id).id==imported.id)
 ui.login("legacy-a");withContext(Dispatchers.Main){ui.vm.closeRemote();ui.vm.closeLocal()};ui.tap("닫기");ui.tap("지역 경기 · 전적")
 val playVm=withContext(Dispatchers.Main){ViewModelProvider(ui.activity)[PlayViewModel::class.java]}
 ui.waitMain{playVm.session?.userId==legacyA.userId}
 withContext(Dispatchers.Main){playVm.open(input.legacy_meeting_id)};ui.waitMain{!playVm.busy&&playVm.selected?.id==input.legacy_meeting_id}
 ui.tap("개인 기록·점수 정정");ui.tap("선택한 모집 경기의 개인 기록·정정 열기");ui.waitMain{!ui.vm.busy&&ui.vm.selectedRemote?.id==imported.id}
 ui.tap("랭킹 점수 정정 요청");ui.score("B팀(상대 팀)",2,4);ui.check("이 점수로 참가자 확인 요청을 보냅니다");ui.tap("새 버전 확인 요청")
 ui.waitMain{!ui.vm.busy&&ui.vm.selectedRemote?.proposal?.status=="pending"};val lp=withContext(Dispatchers.Main){checkNotNull(ui.vm.selectedRemote?.proposal)}
 ui.check("버전 ${lp.version}의 참가자·팀·전체 세트를 확인했습니다");ui.tap("버전 ${lp.version} 점수에 동의");ui.waitMain{!ui.vm.busy};client.vote(legacyB,imported.id,lp.id,"confirm")
 val corrected=play.meeting(legacyA,input.legacy_meeting_id)
 check(corrected.result?.id==originalResult.id&&corrected.result?.sets==originalResult.sets&&corrected.officialCorrection?.sets==listOf(com.upphysical.app.matchplay.PlaySet(6,4)))
 mark("B_PASS_SYNTHETIC_ONLY_TWO_FOUR_VOTES_CORRECTION_EXACT_ONCE_PRIVATE_OVERLAY_LEGACY")
}
