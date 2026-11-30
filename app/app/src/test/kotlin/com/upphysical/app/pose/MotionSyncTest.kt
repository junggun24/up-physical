package com.upphysical.app.pose

import com.upphysical.motion.*
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

class MotionSyncTest {
    private val id = "11111111-1111-4111-8111-111111111111"
    private val points = List(33) { MotionLandmark(0.2, 0.3, 0.4, 0.99) }
    private val legacy = MotionPreview(captureId = id, sourceSha256 = "a".repeat(64),
        modelId = LEGACY_POSE_MODEL_ID, modelSha256 = "b".repeat(64), durationUs = 70_000_000L,
        frames = List(601) { MotionFrame(it * 100_000L, points, points.map { p -> p.copy(x = 98765.0) }) })

    @Test fun worldOnlyChunksRestoreWithoutOriginal() {
        val track = TransferTrack.fromLegacy(legacy)
        assertEquals(listOf(600, 1), track.index.chunks.map { it.frameCount })
        val store = MotionArtifactStore(Files.createTempDirectory("avatar-only").toFile())
        val writer = store.writer(id)
        track.index.chunks.indices.forEach { n ->
            val chunk = track.chunk(n)
            val payload = MotionJson.encodeToString(MotionPreview.serializer(), chunk)
            assertFalse(payload.contains("98765"))
            assertTrue(chunk.frames.all { it.imageLandmarks == null })
            writer.append(chunk)
        }
        val ready = writer.finish(track.index.durationUs)
        assertEquals(track.index, ready.index)
        store.publish(ready)
        assertEquals(points, store.open(id)!!.frameAt(60_000_000L)?.landmarks)
    }

    @Test fun syncUsesAuthenticatedTypedJsonOnlyAndRestoresFromServer() = runBlocking {
        val bodies = linkedMapOf<String, String>()
        val paths = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("Bearer example", request.header("Authorization"))
            val path = request.url.encodedPath
            assertTrue(path.startsWith("/v1/motions"))
            paths += request.method + " " + path
            val value = when (request.method) {
                "PUT" -> {
                    val buffer = Buffer()
                    val body = request.body!!
                    assertEquals("application/json", body.contentType().toString().substringBefore(';'))
                    body.writeTo(buffer)
                    bodies[path] = buffer.readUtf8()
                    "{}"
                }
                "POST" -> """{"capture_id":"$id","status":"ready"}"""
                else -> if (path == "/v1/motions")
                    """{"motions":[{"capture_id":"$id","duration_us":70000000}]}""" else bodies.getValue(path)
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(value.toResponseBody()).build()
        }.build()
        val client = MotionSyncClient("https://motion.test", "example", http)
        try {
            val track = TransferTrack.fromLegacy(legacy)
            client.upload(track)
            assertEquals(listOf("PUT /v1/motions/$id/index", "PUT /v1/motions/$id/chunks/0",
                "PUT /v1/motions/$id/chunks/1", "POST /v1/motions/$id/complete"), paths)
            assertEquals(id, client.list().single().captureId)
            val index = client.index(id)
            assertEquals(track.index, index)
            for (i in index.chunks.indices) {
                val frames = Json.parseToJsonElement(bodies.getValue("/v1/motions/$id/chunks/$i")).jsonObject.getValue("frames").jsonArray
                assertTrue(frames.all { f -> f.jsonObject.keys == setOf("timestamp_us","landmarks","image_landmarks") &&
                    f.jsonObject["image_landmarks"] == JsonNull })
                assertEquals(track.chunk(i), client.chunk(index, i))
            }
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    @Test fun syncRequiresHttpsAndAnAccountToken() {
        assertFailsWith<IllegalArgumentException> { MotionSyncClient("http://127.0.0.1", "token") }
        assertFailsWith<IllegalArgumentException> { MotionSyncClient("https://motion.test", "") }
    }

    @Test fun mismatchedChunkRejected() {
        val base = TransferTrack.fromLegacy(legacy)
        val wrong = TransferTrack(base.index) { base.chunk(it).copy(captureId = "22222222-2222-4222-8222-222222222222") }
        assertFailsWith<IllegalArgumentException> { wrong.chunk(0) }
    }
}
