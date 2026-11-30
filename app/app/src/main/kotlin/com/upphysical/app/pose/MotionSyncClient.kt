package com.upphysical.app.pose

import com.upphysical.capture.requireUuid
import com.upphysical.motion.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Serializable data class RemoteMotion(@SerialName("capture_id") val captureId: String, @SerialName("duration_us") val durationUs: Long)
@Serializable private data class MotionList(val motions: List<RemoteMotion>)
@Serializable private data class Receipt(@SerialName("capture_id") val captureId: String, val status: String)

internal class MotionSyncClient(url: String, token: String,
    private val http: OkHttpClient = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).callTimeout(3, TimeUnit.MINUTES).build()) {
    private val base = url.trim().toHttpUrl()
    private val bearer = token.trim()
    init {
        require(base.isHttps && base.username.isEmpty() && base.password.isEmpty() && base.query == null &&
            base.fragment == null && base.encodedPath == "/") { "HTTPS 서버 주소를 입력해 주세요" }
        require(bearer.isNotEmpty()) { "서버 인증 토큰을 입력해 주세요" }
    }
    suspend fun list(): List<RemoteMotion> {
        val result = MotionJson.decodeFromString<MotionList>(exchange("GET", "", null, 1024 * 1024L)).motions
        require(result.size <= 100)
        result.forEach { requireUuid(it.captureId); require(it.durationUs > 0) }
        return result
    }
    suspend fun upload(track: TransferTrack) {
        val id = track.index.captureId
        put("$id/index", MotionJson.encodeToString(track.index), INDEX_LIMIT)
        for (ordinal in track.index.chunks.indices) {
            currentCoroutineContext().ensureActive()
            put("$id/chunks/$ordinal", MotionJson.encodeToString(track.chunk(ordinal)), CHUNK_LIMIT)
        }
        val receipt = MotionJson.decodeFromString<Receipt>(exchange("POST", "$id/complete", ByteArray(0), 4096))
        require(receipt.captureId == id && receipt.status == "ready") { "서버 저장 확인 응답이 일치하지 않습니다" }
    }
    suspend fun index(id: String): MotionRecordingIndex {
        requireUuid(id)
        return MotionJson.decodeFromString<MotionRecordingIndex>(exchange("GET", "$id/index", null, INDEX_LIMIT)).also {
            it.validate()
            require(it.captureId == id)
        }
    }
    suspend fun chunk(index: MotionRecordingIndex, ordinal: Int): MotionPreview =
        MotionJson.decodeFromString<MotionPreview>(exchange("GET", "${index.captureId}/chunks/$ordinal", null, CHUNK_LIMIT)).also {
            checkChunk(index, ordinal, it)
            require(it.frames.all { frame -> frame.imageLandmarks == null })
        }
    private suspend fun put(path: String, json: String, limit: Long) {
        val bytes = json.toByteArray()
        require(bytes.size.toLong() <= limit) { "동작 데이터 조각이 전송 상한을 초과합니다" }
        exchange("PUT", path, bytes, 4096)
    }
    private suspend fun exchange(method: String, path: String, bytes: ByteArray?, limit: Long): String {
        val uri = base.newBuilder().addPathSegments("v1/motions").apply { if (path.isNotEmpty()) addPathSegments(path) }.build()
        val request = Request.Builder().url(uri).header("Authorization", "Bearer $bearer")
            .method(method, bytes?.toRequestBody("application/json".toMediaType())).build()
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val text = response.use {
                            if (!it.isSuccessful) throw IOException("서버 요청 실패 (HTTP ${it.code})")
                            val stream = it.body.source()
                            require(it.body.contentLength() <= limit && !stream.request(limit + 1)) { "서버 응답 크기가 올바르지 않습니다" }
                            stream.readUtf8()
                        }
                        continuation.resume(text)
                    } catch (e: Exception) { continuation.resumeWithException(e) }
                }
            })
        }
    }
    companion object {
        private const val INDEX_LIMIT = 4L * 1024 * 1024
        private const val CHUNK_LIMIT = 16L * 1024 * 1024
    }
}
