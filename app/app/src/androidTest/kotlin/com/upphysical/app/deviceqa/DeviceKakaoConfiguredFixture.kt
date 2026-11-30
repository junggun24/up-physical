package com.upphysical.app.deviceqa

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import com.kakao.sdk.auth.TokenManagerProvider
import com.kakao.sdk.common.KakaoSdk
import com.upphysical.app.MainActivity
import com.upphysical.app.UpPhysicalApplication
import com.upphysical.app.account.AccountViewModel
import com.upphysical.app.account.KakaoLoginSdk
import com.upphysical.app.account.MemoryKakaoTokenManager
import com.upphysical.app.capture.CaptureViewModel
import java.security.MessageDigest
import java.io.File
import java.util.UUID
import com.upphysical.app.community.CommunityClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** No Kakao click, OAuth request, token injection or production settings write. */
internal suspend fun verifyKakaoConfiguredSmoke(test:Instrumentation,authorize:Boolean=false,expectDefaultOrigin:Boolean=false):String {
 var phase="SDK_BOOTSTRAP";var bootstrap=false;var clicked=false
 fun mark(value:String){
  phase=value
  if(authorize){
   File(test.targetContext.cacheDir,"kakao-configured-authorize-phase.txt").writeText(value+"\n")
  }
  test.sendStatus(0,Bundle().apply{putString("kakaoPhase",value)})
 }
 mark("SDK_BOOTSTRAP")
 try {
  mark("SDK_INITIAL_OBSERVATION app=${test.targetContext.applicationContext is UpPhysicalApplication} config=${KakaoLoginSdk.config.configured} ready=${KakaoLoginSdk.ready} initialized=${KakaoSdk.isInitialized}")
  mark("SDK_MAIN_THREAD_APPLICATION_COMPLETION")
  // ActivityThread calls target Application.onCreate on Main after Instrumentation.onCreate.
  // Crossing Main guarantees that synchronous initialization has completed; never initialize it here.
  withContext(Dispatchers.Main){
   mark("SDK_MAIN_OBSERVATION app=${test.targetContext.applicationContext is UpPhysicalApplication} config=${KakaoLoginSdk.config.configured} ready=${KakaoLoginSdk.ready} initialized=${KakaoSdk.isInitialized}")
   mark("SDK_APPLICATION_TYPE");check(test.targetContext.applicationContext is UpPhysicalApplication)
   mark("SDK_CONFIG_VALID");check(KakaoLoginSdk.config.configured)
   mark("SDK_READY");check(KakaoLoginSdk.ready)
   mark("SDK_INITIALIZED");check(KakaoSdk.isInitialized)
   mark("SDK_REGISTERED_KEY_DIGEST")
   val keyDigest=MessageDigest.getInstance("SHA-256").digest(KakaoSdk.appKey.toByteArray()).joinToString(""){"%02x".format(it)}
   // Test-only console identity pin; the native client key itself remains build configuration.
   check(keyDigest=="8b0bcee923ebcfb11befec6282c3b93e8fcbd4493333d3b75188f3f58dda0bf5")
   mark("SDK_PINNED_ORIGIN");check(KakaoLoginSdk.config.apiOrigin=="https://localhost:18443/")
   mark("SDK_LOGGING_OFF");check(!KakaoSdk.loggingEnabled)
   mark("SDK_MEMORY_MANAGER");check(TokenManagerProvider.instance.manager is MemoryKakaoTokenManager)
   mark("SDK_MEMORY_TOKEN_ABSENT");check(TokenManagerProvider.instance.manager.getToken()==null)
   mark("SDK_PREFS_TOKEN_ABSENT");check(!KakaoSdk.applicationContextInfo.sharedPreferences.contains("com.kakao.sdk.oauth_token"))
  }
  bootstrap=true;mark("UI_KEYGUARD_CHECK");requireUnlocked(test)
  mark("UI_START_REAL_ACTIVITY")
  val activity=test.startActivitySync(Intent(test.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
  var identity:AccountViewModel?=null
  try {
   val capture=withContext(Dispatchers.Main){
    activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    identity=ViewModelProvider(activity)[AccountViewModel::class.java]
    checkNotNull(identity).logout()
    ViewModelProvider(activity)[CaptureViewModel::class.java]
   }
   val originalServer=withContext(Dispatchers.Main){capture.serverUrl}
   if(expectDefaultOrigin)withContext(Dispatchers.Main){check(originalServer.isBlank()&&checkNotNull(identity).lastUrl.isBlank())}
   mark("UI_COMMUNITY_CLICK");tapOwnText(test,"커뮤니티")
   mark("UI_LOGIN_SERVER_FIELD")
   val visibleNodes=withTimeout(20_000){
    var nodes=ownTree(test)
    while(nodes.none{it.isEditable}){requireUnlocked(test);delay(100);nodes=ownTree(test)}
    nodes
   }
   val editableNodes=visibleNodes.filter{it.isEditable}
   fun serverLabel(node:AccessibilityNodeInfo)=listOf(node.text,node.hintText,node.contentDescription).any{it?.toString()?.contains("서버 주소")==true}
   test.sendStatus(0,Bundle().apply{putString("kakaoFieldDiag","editableCount=${editableNodes.size} knownServerLabelNodes=${visibleNodes.count(::serverLabel)} originalServerNonblank=${originalServer.isNotBlank()}")})
   editableNodes.forEachIndexed{index,node->
    val childLabel=(0 until node.childCount.coerceAtMost(128)).any{node.getChild(it)?.let(::serverLabel)==true}
    val parent=node.parent?.takeIf{it.packageName?.toString()==test.targetContext.packageName}
    test.sendStatus(0,Bundle().apply{putString("kakaoFieldDiag","editable=$index class=${node.className} isPassword=${node.isPassword} textHasLabel=${node.text?.toString()?.contains("서버 주소")==true} hintHasLabel=${node.hintText?.toString()?.contains("서버 주소")==true} descriptionHasLabel=${node.contentDescription?.toString()?.contains("서버 주소")==true} childHasLabel=$childLabel parentHasLabel=${parent?.let(::serverLabel)==true} textMatchesOriginalServer=${originalServer.isNotBlank()&&node.text?.toString()==originalServer}")})
   }
   fun associatedServerLabel(node:AccessibilityNodeInfo):Boolean {
    if(serverLabel(node))return true
    if((0 until node.childCount.coerceAtMost(128)).any{index->node.getChild(index)?.takeIf{it.packageName?.toString()==test.targetContext.packageName&&it.isVisibleToUser}?.let(::serverLabel)==true})return true
    // Only another editable node in this same field; never an encompassing form/Column.
    return node.parent?.takeIf{it.isEditable&&!it.isPassword&&it.packageName?.toString()==test.targetContext.packageName&&it.isVisibleToUser}?.let(::serverLabel)==true
   }
   mark("UI_LOGIN_SERVER_FIELD")
   val sourceField=withTimeout(20_000){
    var found:AccessibilityNodeInfo?=null
    while(found==null){
     requireUnlocked(test)
     val editable=ownTree(test).filter{it.isEditable&&!it.isPassword}
     val labelled=editable.filter(::associatedServerLabel)
     check(labelled.size<=1)
     val fields=if(labelled.isNotEmpty())labelled else if(originalServer.isNotBlank())editable.filter{it.text?.toString()==originalServer} else emptyList()
     check(fields.size<=1)
     if(fields.size==1)found=fields.single() else delay(100)
    }
    checkNotNull(found)
   }
   if(expectDefaultOrigin){
    mark("UI_LOGIN_DEFAULT_ORIGIN_VISIBLE")
    check(sourceField.text?.toString()=="https://localhost:18443/")
   }else{
    check(sourceField.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply{putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,"https://localhost:18443/")}))
    mark("UI_LOGIN_SERVER_FIELD_UPDATED")
   }
   withTimeout(20_000){
    while(true){
     requireUnlocked(test)
     if(ownTree(test).any{it==sourceField&&it.isEditable&&!it.isPassword&&it.text?.toString()=="https://localhost:18443/"})break
     delay(100)
    }
   }
   mark("UI_KAKAO_BUTTON_ENABLED")
   val kakaoButton=withTimeout(20_000){
    var found:AccessibilityNodeInfo?=null
    var logged=false;var rootLogged=false
    while(found==null){
     requireUnlocked(test)
     val nodes=ownTree(test)
     val labels=nodes.filter{it.text?.toString()=="카카오 로그인"||it.contentDescription?.toString()=="카카오 로그인"}
     if(!rootLogged){
      test.sendStatus(0,Bundle().apply{putString("kakaoButtonDiag","ownRootVisible=${nodes.isNotEmpty()} knownLabelCount=${labels.size}")})
      rootLogged=true
     }
     if(!logged&&labels.isNotEmpty()){
      val warning=nodes.any{listOf(it.text,it.contentDescription).any{v->v?.toString() in listOf("카카오 로그인은 앱 설정 후 사용할 수 있습니다","카카오 로그인에 등록된 HTTPS 서버 주소를 입력해 주세요")}}
      test.sendStatus(0,Bundle().apply{putString("kakaoButtonDiag","labelNodes=${labels.size} setupWarningPresent=$warning")})
      labels.forEach{node->test.sendStatus(0,Bundle().apply{putString("kakaoButtonDiag","class=${node.className} visible=${node.isVisibleToUser} enabled=${node.isEnabled} clickable=${node.isClickable} textLabel=${node.text?.toString()=="카카오 로그인"} descriptionLabel=${node.contentDescription?.toString()=="카카오 로그인"}")})}
      logged=true
     }
     val candidates=labels.mapNotNull{label->
      var node:AccessibilityNodeInfo?=label;var target:AccessibilityNodeInfo?=null
      repeat(6){
       val candidate=node
       if(target==null&&candidate!=null&&candidate.packageName?.toString()==test.targetContext.packageName&&candidate.isVisibleToUser&&candidate.isClickable)target=candidate
       node=candidate?.parent
      }
      target
     }.distinct()
     check(candidates.size<=1)
     if(candidates.size==1&&candidates.single().isEnabled)found=candidates.single() else delay(100)
    }
    checkNotNull(found)
   }
   mark("UI_SETTINGS_AND_TOKEN_UNCHANGED")
   withContext(Dispatchers.Main){check(capture.serverUrl==originalServer);check(checkNotNull(identity).session==null)}
   check(TokenManagerProvider.instance.manager.getToken()==null)
   check(!KakaoSdk.applicationContextInfo.sharedPreferences.contains("com.kakao.sdk.oauth_token"))
   if(!authorize)return "PASS bootstrap=memoryManager_loggingOff_noStoredToken actualUI=MainActivity_Community_ServerFieldPinnedOrigin_KakaoButtonEnabled automaticDefault=$expectDefaultOrigin defaultServerUnchanged=true kakaoClicked=false consent=false"
   mark("CLICK_KAKAO_BUTTON")
   requireUnlocked(test)
   check(kakaoButton.refresh()&&kakaoButton.packageName?.toString()==test.targetContext.packageName&&kakaoButton.isVisibleToUser&&kakaoButton.isEnabled&&kakaoButton.isClickable)
   check(kakaoButton.performAction(AccessibilityNodeInfo.ACTION_CLICK));clicked=true
   mark("WAITING_FOR_USER_KAKAO_CONSENT")
   // Never inspect, click, enter text into, or take snapshots of the external Kakao UI.
   var observedBusy=false
   val signed=withTimeout(180_000){
    while(true){
     requireUnlocked(test)
     val state=withContext(Dispatchers.Main){Triple(checkNotNull(identity).session,checkNotNull(identity).busy,checkNotNull(identity).notice)}
     if(state.first!=null)break
     if(state.second)observedBusy=true
     if(!state.second&&(observedBusy||state.third!=null)){
      if(state.third=="카카오 로그인을 취소했습니다")throw DeviceKakaoUserCancelledException()
      throw DeviceKakaoAuthorizationFailedException()
     }
     delay(100)
    }
    withContext(Dispatchers.Main){checkNotNull(checkNotNull(identity).session)}
   }
   mark("VERIFY_REAL_SHARED_SESSION")
   check(signed.origin=="https://localhost:18443/"&&signed.token.isNotBlank())
   check(UUID.fromString(signed.userId).toString()==signed.userId&&signed.userId!="00000000-0000-0000-0000-000000000000")
   mark("COMMUNITY_AUTHENTICATED_GET")
   CommunityClient(signed.origin).posts(signed)
   mark("VERIFY_NO_STORED_SDK_TOKEN")
   check(TokenManagerProvider.instance.manager.getToken()==null)
   check(!KakaoSdk.applicationContextInfo.sharedPreferences.contains("com.kakao.sdk.oauth_token"))
   withContext(Dispatchers.Main){check(capture.serverUrl==originalServer)}
   mark("PASS_REAL_AUTHORIZATION_AND_COMMUNITY_GET")
   return "PASS bootstrap=memoryManager_loggingOff_noStoredToken actualUI=KakaoButtonClickedOnce actualOAuth=sharedSessionOriginAndUUIDVerified communityAuthenticatedGet=true defaultServerUnchanged=true sdkStoredToken=false consentAutomated=false"
  }finally{
   withContext(NonCancellable+Dispatchers.Main){identity?.logout();KakaoLoginSdk.clear();activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);activity.finish()}
  }
 }catch(e:Exception){
  val failedPhase=phase
  if(authorize)mark(if(e is DeviceKakaoUserCancelledException)"CANCELLED_BY_USER" else "FAIL_$failedPhase")
  return "FAIL phase=$failedPhase type=${e.javaClass.simpleName} bootstrap=$bootstrap kakaoClicked=$clicked consentAutomated=false"
 }
}
private class DeviceKakaoUserCancelledException:IllegalStateException()
private class DeviceKakaoAuthorizationFailedException:IllegalStateException()
