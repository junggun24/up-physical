package com.upphysical.capture

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class CaptureInputValidationTest {
    private val valid = CaptureManifest(
        sessionId = "11111111-1111-4111-8111-111111111111",
        captureId = "22222222-2222-4222-8222-222222222222",
        activity = Activity("테니스", "포핸드"), cameraView = "측면", source = "import",
        device = CaptureDevice("33333333-3333-4333-8333-333333333333", "Samsung", "SM-S938N"),
        createdAt = "2026-11-05T00:00:00Z", timing = CaptureTiming(),
        video = VideoInfo("video.mp4", "video/mp4", 1, "a".repeat(64), 1000, 1920, 1080, 0),
    )

    @Test fun `large local originals round trip without integer overflow`() {
        listOf(1L, (512L shl 20) + 1, 1L shl 30, (2L shl 30) - 1, 2L shl 30, 3L shl 30).forEach { size ->
            val manifest = valid.copy(video = valid.video.copy(sizeBytes = size))
            manifest.validate()
            val encoded = CaptureJson.encodeToString(CaptureManifest.serializer(), manifest)
            assertEquals(size, CaptureJson.decodeFromString<CaptureManifest>(encoded).video.sizeBytes)
        }
    }

    @Test fun `empty or negative originals are rejected`() {
        listOf(-1L, 0L).forEach { size ->
            assertFailsWith<IllegalArgumentException> { valid.copy(video = valid.video.copy(sizeBytes = size)).validate() }
        }
    }

    @Test fun `missing required labels identify the exact input field`() {
        listOf(
            "운동" to valid.copy(activity = valid.activity.copy(sport = "")),
            "동작" to valid.copy(activity = valid.activity.copy(movement = " ")),
            "촬영 방향" to valid.copy(cameraView = ""),
        ).forEach { (field, manifest) ->
            val message = assertFailsWith<IllegalArgumentException> { manifest.validate() }.message.orEmpty()
            assertTrue(message.startsWith("$field:"), "expected '$field:' in '$message'")
        }
    }

    @Test fun `invalid device labels identify device metadata rather than user input`() {
        listOf(
            "기기 제조사" to valid.copy(device = valid.device.copy(manufacturer = "")),
            "기기 모델" to valid.copy(device = valid.device.copy(model = "bad\nmodel")),
        ).forEach { (field, manifest) ->
            val message = assertFailsWith<IllegalArgumentException> { manifest.validate() }.message.orEmpty()
            assertTrue(message.startsWith("$field:"), "expected '$field:' in '$message'")
        }
    }

    @Test fun `preflight rejects missing fields before acquisition and permits generic exercise labels`() {
        val session = valid.sessionId
        val initial = captureInputErrors("", "", "side", session)
        assertFalse(initial.isValid)
        assertEquals("운동: 입력해 주세요", initial.sport)
        assertEquals("동작: 입력해 주세요", initial.movement)
        assertEquals(null, initial.cameraView)
        assertEquals(initial.sport, initial.firstError)
        val generic = captureInputErrors(" 일반운동 ", " 동작테스트 ", " 정면 ", session)
        assertTrue(generic.isValid)
        assertEquals(null, generic.firstError)
        assertEquals("촬영 방향: 입력해 주세요", captureInputErrors("운동", "동작", " ", session).cameraView)
    }

    @Test fun `preflight preserves strict byte control and session validation`() {
        val session = valid.sessionId
        assertTrue(captureInputErrors("a".repeat(256), "가".repeat(85), "front", session).isValid)
        assertFalse(captureInputErrors("a".repeat(257), "동작", "front", session).isValid)
        assertTrue(captureInputErrors("가".repeat(86), "동작", "front", session).sport.orEmpty().contains("256바이트"))
        listOf("bad\nname", "bad\tname", "bad\u0085name").forEach { text ->
            assertTrue(captureInputErrors("운동", text, "front", session).movement.orEmpty().contains("한 줄"))
        }
        assertFalse(captureInputErrors("운동", "동작", "front", "not-a-uuid").isValid)
        assertFalse(captureInputErrors("운동", "동작", "front", "00000000-0000-0000-0000-000000000000").isValid)
    }
}
