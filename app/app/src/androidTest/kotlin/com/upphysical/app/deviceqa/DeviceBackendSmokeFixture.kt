package com.upphysical.app.deviceqa

import android.app.Instrumentation
import com.upphysical.app.account.AccountClient
import com.upphysical.app.account.AccountSession
import com.upphysical.app.account.ApiHttpException
import com.upphysical.app.community.CommunityClient
import com.upphysical.app.matchplay.PlayClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable internal data class DeviceBackendAccount(val label: String, val email: String, val password: String,
    @SerialName("user_id") val userId: String)
@Serializable private data class BackendInput(@SerialName("schema_version") val schema: String,
    @SerialName("synthetic_only") val syntheticOnly: Boolean, @SerialName("server_url") val serverUrl: String,
    val accounts: List<DeviceBackendAccount>, @SerialName("post_ids") val postIds: Map<String, String>,
    @SerialName("meeting_ids") val meetingIds: Map<String, String>)

private const val LOCAL_QA_ORIGIN = "https://localhost:18443/"
private val POST_KEYS = setOf("post-a", "post-b", "post-c", "post-d", "post-f")
private val MEETING_KEYS = setOf("open-singles-seoul", "open-doubles-gyeonggi", "confirmed-singles-seoul", "confirmed-doubles-seoul", "pending-result-busan")

/** Real HTTPS clients on the phone. No token/password/HTTP response or exception message is logged. */
internal suspend fun verifyDeviceBackendSmoke(test: Instrumentation): String {
    var phase = "INPUT"
    var wire = "NOT_RUN"
    var ui = "NOT_RUN"
    var failureType: String? = null
    var tempPost: String? = null
    var cleanupClient: CommunityClient? = null
    var cleanupSession: AccountSession? = null
    var cleanupFailed = false
    try {
        val input = readInput(test)
        withTimeout(150_000L) {
            phase = "LOGIN_SYNTHETIC_FOUR"
            val accounts = input.accounts.associateBy { it.label }
            val sessions = input.accounts.associate { account ->
                account.label to AccountClient(input.serverUrl).authenticate(account.email, account.password, false).also {
                    check(it.origin == LOCAL_QA_ORIGIN && it.userId == account.userId)
                }
            }
            val a = sessions.getValue("a")
            val b = sessions.getValue("b")
            val c = sessions.getValue("c")
            val community = CommunityClient(input.serverUrl)
            val play = PlayClient(input.serverUrl)
            cleanupClient = community
            cleanupSession = a
            phase = "READ_ORIGINAL_SYNTHETIC_SEED"
            val postsBefore = community.posts(b).posts.associateBy { it.id }
            check(postsBefore.keys == input.postIds.values.toSet() && postsBefore.size == 5)
            check(postsBefore.values.all { it.title.startsWith("[합성 QA]") })
            val meetingsBefore = input.meetingIds.values.associateWith { play.meeting(a, it) }
            check(meetingsBefore.size == 5 && meetingsBefore.values.all { it.title.startsWith("[합성 QA]") })
            val ownPost = community.post(a, input.postIds.getValue("post-a"))
            check(ownPost.own && ownPost.authorId == a.userId)
            check(play.meetings(a, "seoul", "singles", false).meetings.any { it.id == input.meetingIds.getValue("open-singles-seoul") })
            check(play.meetings(a, "gyeonggi", "doubles", false).meetings.any { it.id == input.meetingIds.getValue("open-doubles-gyeonggi") })
            phase = "READ_CONFIRMED_GAME_DIFFERENCE"
            val singles = play.rankings(a, "seoul", "singles")
            check(singles.associate { it.userId to it.points } == mapOf(a.userId to 2, b.userId to -2) && singles.all { it.matches == 1 })
            val doubles = play.rankings(a, "seoul", "doubles")
            check(doubles.associate { it.userId to it.points } == mapOf(a.userId to 4, b.userId to 4, c.userId to -4, sessions.getValue("d").userId to -4) && doubles.all { it.matches == 1 })
            phase = "AUTHORIZATION_NEGATIVES"
            expectStatus(401) { community.posts(a.copy(token = "device-qa-invalid-token")) }
            var originRejected = false
            try { community.posts(a.copy(origin = "https://example.invalid/")) }
            catch (_: IllegalArgumentException) { originRejected = true }
            check(originRejected)
            val confirmed = checkNotNull(play.meeting(a, input.meetingIds.getValue("confirmed-singles-seoul")).result)
            check(confirmed.status == "confirmed" && play.meeting(c, confirmed.meetingId).result == null)
            expectStatus(404) { play.confirm(c, confirmed.meetingId, confirmed.id, true) }
            phase = "TEMPORARY_OWN_POST_PERMISSION"
            val temp = UUID.randomUUID().toString()
            tempPost = temp // Cleanup even if the response is lost after the server committed.
            val created = community.create(a, temp, "[합성 QA] 실기기 통신 회귀 · 임시", "테스트가 만든 임시 글입니다. 원래 합성 예시와 실제 사용자 자료는 수정하지 않습니다.", "practice", "[합성 QA] 통신 검증")
            check(created.id == temp && created.own && created.authorId == a.userId)
            expectStatus(404) { community.remove(b, temp) }
            check(community.post(a, temp).body == created.body)
            community.remove(a, temp)
            tempPost = null
            expectStatus(404) { community.post(a, temp) }
            phase = "PRESERVE_BASELINE"
            check(community.posts(b).posts.associateBy { it.id } == postsBefore)
            check(input.meetingIds.values.associateWith { play.meeting(a, it) } == meetingsBefore)
            wire = "PASS_accounts4_posts5_meetings5_singlesPlus2Minus2_doublesPlus4Minus4_HTTP401_HTTP404_originRejected_baselinePreserved"
            ui = "RUNNING"
            ui = verifyDeviceBackendUi(test, input.serverUrl, accounts.getValue("a"), ownPost.title) { phase = it }
        }
    } catch (failure: Exception) {
        failureType = failure.javaClass.simpleName
        if (ui == "RUNNING") ui = "FAIL"
    } finally {
        val pending = tempPost
        if (pending != null && cleanupClient != null && cleanupSession != null) withContext(NonCancellable) {
            try { withTimeout(8_000) { checkNotNull(cleanupClient).remove(checkNotNull(cleanupSession), pending) } }
            catch (failure: Exception) { if (failure !is ApiHttpException || failure.status != 404) cleanupFailed = true }
        }
    }
    return if (failureType == null && !cleanupFailed && wire.startsWith("PASS") && ui.startsWith("PASS")) {
        "PASS apiWire=[$wire] actualUI=[$ui] phoneInputDeleted=true originalSeedActivePosts=5 originalSeedMeetings=5 originalPhoneCapturesSelected=0 credentialsLogged=false"
    } else {
        "FAIL phase=$phase type=${failureType ?: "CleanupFailure"} apiWire=[$wire] actualUI=[$ui] tempCleanupFailed=$cleanupFailed credentialsLogged=false"
    }
}

private suspend fun readInput(test: Instrumentation): BackendInput = withContext(Dispatchers.IO) {
    val file = File(test.targetContext.cacheDir, "device-backend-qa-input.json")
    val raw = try {
        require(file.isFile && file.canonicalFile.parentFile == test.targetContext.cacheDir.canonicalFile && file.length() in 1..32_768)
        file.inputStream().use { stream ->
            val bytes = ByteArrayOutputStream()
            val block = ByteArray(4_096)
            while (true) {
                val n = stream.read(block)
                if (n < 0) break
                require(bytes.size() + n <= 32_768)
                bytes.write(block, 0, n)
            }
            bytes.toByteArray().toString(Charsets.UTF_8)
        }
    } finally { check(!file.exists() || file.delete()) }
    val input = Json.decodeFromString<BackendInput>(raw)
    require(input.schema == "up-physical-device-backend-input-v1" && input.syntheticOnly && input.serverUrl == LOCAL_QA_ORIGIN)
    require(input.accounts.size == 4 && input.accounts.map { it.label }.toSet() == setOf("a", "b", "c", "d"))
    input.accounts.forEach {
        require(it.email == "device-qa-${it.label}@up-physical.invalid" && it.password.toByteArray(Charsets.UTF_8).size in 6..72)
        qaUuid(it.userId)
    }
    require(input.accounts.map { it.userId }.distinct().size == 4)
    require(input.postIds.keys == POST_KEYS && input.postIds.values.distinct().size == 5)
    require(input.meetingIds.keys == MEETING_KEYS && input.meetingIds.values.distinct().size == 5)
    (input.postIds.values + input.meetingIds.values).forEach(::qaUuid)
    input
}

private fun qaUuid(value: String) {
    require(value.length == 36 && UUID.fromString(value).toString() == value && value != "00000000-0000-0000-0000-000000000000")
}
private suspend fun expectStatus(expected: Int, operation: suspend () -> Unit) {
    var observed: Int? = null
    try { operation() } catch (failure: ApiHttpException) { observed = failure.status }
    check(observed == expected)
}
