package dev.jdtech.jellyfin.telemetry

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugTelemetryTest {
    @Test
    fun `signer builds exact canonical string and HMAC-SHA256 hex`() {
        val body = """{"hello":"world"}""".toByteArray(Charsets.UTF_8)
        val signed =
            DebugTelemetrySigner.sign(
                method = "POST",
                path = "/v1/events",
                bodyBytes = body,
                secret = "test-secret",
                timestampSec = 1700000000L,
                nonce = "nonce-123",
            )

        assertEquals(64, signed.bodySha256Hex.length)
        assertEquals(64, signed.signatureHex.length)
        val expectedCanonical = "POST\n/v1/events\n1700000000\nnonce-123\n${signed.bodySha256Hex}"
        assertEquals(
            DebugTelemetrySigner.hmacSha256Hex("test-secret", expectedCanonical),
            signed.signatureHex,
        )
    }

    @Test
    fun `ring buffer keeps at most 150 lines and redacts secrets`() {
        val buffer = SanitizedRingLogBuffer(capacity = 150)
        for (i in 1..200) {
            buffer.append("line-$i X-Emby-Token=secret_$i Authorization: Bearer tok_$i")
        }
        val snapshot = buffer.snapshot()
        assertEquals(150, snapshot.size)
        assertTrue(snapshot.first().startsWith("line-51 "))
        assertTrue(snapshot.last().startsWith("line-200 "))
        assertFalse(snapshot.any { it.contains("secret_") || it.contains("tok_") })
        assertTrue(snapshot.all { it.contains("[REDACTED]") })
    }

    @Test
    fun `circuit breaker trips on auth failure and respects cooldown`() {
        var persisted = 0L
        val breaker =
            TelemetryCircuitBreaker(
                cooldownMs = 30L * 60L * 1000L,
                loadBlockedUntilMs = { persisted },
                saveBlockedUntilMs = { persisted = it },
            )
        assertFalse(breaker.isOpen(nowMs = 1_000L))
        breaker.tripOnAuthFailure(nowMs = 1_000L)
        assertTrue(breaker.isOpen(nowMs = 1_000L + 60_000L))
        assertFalse(breaker.isOpen(nowMs = 1_000L + 30L * 60L * 1000L + 1L))
    }

    @Test
    fun `buildEventPayloadJson produces valid contract JSON`() {
        val cfg =
            DebugTelemetryConfig(
                enabled = true,
                baseUrl = "https://telemetry.jellyxtv.duckdns.org",
                keyId = "key-1",
                secret = "sec-1",
                platform = "android-mobile",
                isTv = false,
                appVersion = "1.0.0-debug",
            )
        val jsonStr =
            DebugTelemetry.buildEventPayloadJson(
                config = cfg,
                deviceId = "devhash123",
                username = "axel",
                severity = "ERROR",
                eventType = "playback_error",
                playback =
                    TelemetryPlaybackContext(
                        itemId = "item-1",
                        itemName = "Anime Ep 1",
                        playMethod = "LocalDownload",
                        videoCodec = "hevc",
                        audioCodec = "aac",
                        isDolbyVision = false,
                    ),
                error =
                    TelemetryErrorContext(
                        code = "ERROR_CODE_IO_UNSPECIFIED",
                        message = "Failed with X-Emby-Token=mysecret",
                        domain = "libmpv",
                        httpStatus = 502,
                        isFatal = true,
                    ),
                clientLogs = listOf("log1", "log2"),
                stacktrace = "java.lang.RuntimeException: boom",
                eventId = "evt-1",
                timestampUtc = "2026-12-10T01:20:00Z",
                deviceName = "Xiaomi Redmi 12",
                deviceModel = "23053RN02A",
                osVersion = "14",
            )
        val obj = Json.parseToJsonElement(jsonStr).jsonObject
        assertEquals("1.0", obj["schema_version"]!!.jsonPrimitive.content)
        assertTrue(obj["app"]!!.jsonObject["debug_build"]!!.jsonPrimitive.boolean)
        assertEquals("axel", obj["user"]!!.jsonObject["username"]!!.jsonPrimitive.content)
        assertEquals(502, obj["error"]!!.jsonObject["http_status"]!!.jsonPrimitive.int)
        assertFalse(obj["error"]!!.jsonObject["message"]!!.jsonPrimitive.content.contains("mysecret"))
        assertEquals(2, obj["client_logs"]!!.jsonArray.size)
    }
}

