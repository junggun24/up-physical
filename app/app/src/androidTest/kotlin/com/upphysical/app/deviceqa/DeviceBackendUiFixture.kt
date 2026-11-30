package com.upphysical.app.deviceqa

import android.app.Instrumentation
import android.app.KeyguardManager
import android.content.Intent
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import com.upphysical.app.MainActivity
import com.upphysical.app.account.AccountViewModel
import com.upphysical.app.capture.CaptureViewModel
import com.upphysical.app.matchplay.PlayViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Production Activity and accessibility clicks. Does not replace its Compose tree or inject tokens. */
internal suspend fun verifyDeviceBackendUi(test: Instrumentation, url: String, account: DeviceBackendAccount,
    expectedPostTitle: String, phase: (String) -> Unit): String {
    phase("UI_KEYGUARD_CHECK")
    requireUnlocked(test)
    phase("UI_START_REAL_ACTIVITY")
    val activity = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
    var identity: AccountViewModel? = null
    try {
        phase("UI_SHARED_VIEWMODEL_HTTPS_LOGIN")
        withContext(Dispatchers.Main) {
            // Temporary foreground-test flag only; never dismisses or bypasses a keyguard.
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            identity = ViewModelProvider(activity)[AccountViewModel::class.java]
            // Match AccountSignIn's normal order without changing the user's saved server preference:
            // observe the screen's configured address first, then explicitly log in to the selected QA origin.
            checkNotNull(identity).observeServer(ViewModelProvider(activity)[CaptureViewModel::class.java].serverUrl)
            checkNotNull(identity).login(url, account.email, account.password, false)
        }
        withTimeout(45_000) {
            while (!withContext(Dispatchers.Main) {
                checkNotNull(identity).session?.let { check(it.origin == url && it.userId == account.userId); true } ?: false
            }) delay(50)
        }
        phase("UI_COMMUNITY_CLICK")
        tapOwnText(test, "커뮤니티")
        phase("UI_COMMUNITY_SEED_TITLE")
        awaitOwnText(test, expectedPostTitle, exact = false)
        phase("UI_COMMUNITY_CLOSE")
        tapOwnText(test, "닫기")
        phase("UI_GAMES_TAB_CLICK")
        tapOwnText(test, "경기")
        phase("UI_PLAY_OPEN")
        tapOwnText(test, "지역 경기 · 전적")
        phase("UI_PLAY_REGION_MENU")
        tapOwnText(test, "시·도 선택")
        phase("UI_PLAY_REGION_SEOUL")
        tapOwnText(test, "서울")
        val play = withContext(Dispatchers.Main) { ViewModelProvider(activity)[PlayViewModel::class.java] }
        withTimeout(30_000) { while (!withContext(Dispatchers.Main) { play.region == "seoul" && play.mode == "singles" && !play.busy && play.meetings.isNotEmpty() }) delay(50) }
        phase("UI_SINGLE_RANKING_CLICK")
        tapOwnText(test, "지역 랭킹")
        phase("UI_SINGLE_RANKING_PLUS_VALUE")
        awaitOwnText(test, "게임 차 +2", exact = false)
        phase("UI_SINGLE_RANKING_MINUS_VALUE")
        awaitOwnText(test, "게임 차 -2", exact = false)
        phase("UI_DOUBLES_MODE_CLICK")
        tapOwnText(test, "복식")
        withTimeout(30_000) { while (!withContext(Dispatchers.Main) { play.mode == "doubles" && !play.busy }) delay(50) }
        phase("UI_DOUBLES_RANKING_CLICK")
        tapOwnText(test, "지역 랭킹")
        phase("UI_DOUBLES_RANKING_PLUS_VALUE")
        awaitOwnText(test, "게임 차 +4", exact = false)
        phase("UI_DOUBLES_RANKING_MINUS_VALUE")
        awaitOwnText(test, "게임 차 -4", exact = false)
        withContext(Dispatchers.Main) { check(checkNotNull(identity).session?.userId == account.userId) }
        return "PASS_realMainActivity_sharedAccountVMLogin_CommunitySeedTitle_SeoulSinglesPlus2Minus2_DoublesPlus4Minus4_loginKeyboardFormNotTested"
    } finally {
        withContext(NonCancellable + Dispatchers.Main) {
            identity?.logout()
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity.finish()
        }
    }
}

internal suspend fun tapOwnText(test: Instrumentation, text: String) = withTimeout(20_000) {
    while (true) {
        requireUnlocked(test)
        val nodes = ownTree(test)
        if (nodes.isNotEmpty()) {
            val matches = nodes.filter { nodeText(it) == text }
            val clickable = matches.mapNotNull { node ->
                var current: AccessibilityNodeInfo? = node
                var result: AccessibilityNodeInfo? = null
                repeat(6) {
                    val candidate = current
                    if (result == null && candidate != null && visibleOwn(candidate, test) && candidate.isClickable && candidate.isEnabled) result = candidate
                    current = candidate?.parent
                }
                result
            }.distinct()
            check(clickable.size <= 1) { "Own-package selector is ambiguous" }
            if (clickable.size == 1 && clickable.single().performAction(AccessibilityNodeInfo.ACTION_CLICK)) break
        }
        delay(100)
    }
}
private suspend fun awaitOwnText(test: Instrumentation, text: String, exact: Boolean = true) = withTimeout(30_000) {
    while (true) {
        requireUnlocked(test)
        val nodes = ownTree(test)
        if (nodes.isNotEmpty()) {
            val found = nodes.any {
                visibleOwn(it, test) && (if (exact) nodeText(it) == text else nodeText(it)?.contains(text) == true)
            }
            if (found) break
        }
        delay(100)
    }
}
internal fun nodeText(node: AccessibilityNodeInfo) = node.text?.toString() ?: node.contentDescription?.toString()
private fun visibleOwn(node: AccessibilityNodeInfo, test: Instrumentation) = node.isVisibleToUser && node.packageName?.toString() == test.targetContext.packageName

/** Compose 1.9.1's virtual provider does not implement findAccessibilityNodeInfosByText.
 * Traverse its actual SDK children instead; never inspect another app's notification/window text.
 */
internal fun ownTree(test: Instrumentation): List<AccessibilityNodeInfo> {
    val root = test.uiAutomation.rootInActiveWindow ?: return emptyList()
    if (root.packageName?.toString() != test.targetContext.packageName) return emptyList()
    val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
    val seen = mutableSetOf<AccessibilityNodeInfo>()
    val result = mutableListOf<AccessibilityNodeInfo>()
    queue.add(root to 0)
    while (queue.isNotEmpty()) {
        val (node, depth) = queue.removeFirst()
        if (!seen.add(node)) continue
        check(seen.size <= 512 && depth <= 40 && node.childCount <= 128) { "Own-package accessibility tree exceeds the bounded fixture" }
        if (visibleOwn(node, test)) result += node
        for (index in 0 until node.childCount) node.getChild(index)?.let { queue.add(it to depth + 1) }
    }
    return result
}
private class DeviceUiLockedException : IllegalStateException()
internal fun requireUnlocked(test: Instrumentation) {
    if (test.targetContext.getSystemService(KeyguardManager::class.java).isKeyguardLocked) throw DeviceUiLockedException()
}
