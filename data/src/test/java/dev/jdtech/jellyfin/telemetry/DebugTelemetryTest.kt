package dev.jdtech.jellyfin.telemetry

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DebugTelemetryTest {
    @Rule @JvmField val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        DebugTelemetry.config = null
        DebugTelemetry.httpClient = null
        DebugTelemetry.circuitBreaker = TelemetryCircuitBreaker()
        DebugTelemetry.usernameProvider = null
        DebugTelemetry.lastKnownUsername = null
        DebugTelemetry.authenticatedSessionPingSent.set(false)
        DebugTelemetry.lastSeekAnomalyTimesMs.clear()
        DebugTelemetry.clockNowMs = { System.currentTimeMillis() }
    }

    private fun testConfig() =
        DebugTelemetryConfig(
            enabled = true,
            baseUrl = "https://telemetry.jellyxtv.duckdns.org",
            keyId = "key-1",
            secret = "sec-1",
            platform = "android-mobile",
            isTv = false,
            appVersion = "1.0.0-debug",
        )

    private fun mockClientReturning(code: Int, bodyJson: String): OkHttpClient {
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        val client = mockk<OkHttpClient>()
        every { client.newCall(any()) } answers {
            val req = firstArg<Request>()
            val call = mockk<Call>()
            every { call.execute() } answers {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("HTTP $code")
                    .body(bodyJson.toResponseBody(jsonMedia))
                    .build()
            }
            call
        }
        return client
    }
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

    @Test
    fun `buildEventPayloadJson bounds itemName error message and httpStatus`() {
        val cfg = testConfig()
        val longName = "A".repeat(400)
        val longMessage = "B".repeat(3000)

        val outOfRangeLow =
            Json.parseToJsonElement(
                    DebugTelemetry.buildEventPayloadJson(
                        config = cfg,
                        deviceId = "dev1",
                        username = "axel",
                        severity = "ERROR",
                        eventType = "playback_error",
                        playback = TelemetryPlaybackContext(itemName = longName),
                        error =
                            TelemetryErrorContext(
                                code = "ERR",
                                message = longMessage,
                                domain = "exoplayer",
                                httpStatus = 99,
                            ),
                        clientLogs = emptyList(),
                        stacktrace = null,
                    )
                )
                .jsonObject

        assertEquals(256, outOfRangeLow["playback"]!!.jsonObject["item_name"]!!.jsonPrimitive.content.length)
        assertEquals(2048, outOfRangeLow["error"]!!.jsonObject["message"]!!.jsonPrimitive.content.length)
        assertNull(outOfRangeLow["error"]!!.jsonObject["http_status"])

        val outOfRangeHigh =
            Json.parseToJsonElement(
                    DebugTelemetry.buildEventPayloadJson(
                        config = cfg,
                        deviceId = "dev1",
                        username = "axel",
                        severity = "ERROR",
                        eventType = "playback_error",
                        playback = null,
                        error =
                            TelemetryErrorContext(
                                code = "ERR",
                                message = "msg",
                                domain = "exoplayer",
                                httpStatus = 600,
                            ),
                        clientLogs = emptyList(),
                        stacktrace = null,
                    )
                )
                .jsonObject
        assertNull(outOfRangeHigh["error"]!!.jsonObject["http_status"])

        val boundaryOk =
            Json.parseToJsonElement(
                    DebugTelemetry.buildEventPayloadJson(
                        config = cfg,
                        deviceId = "dev1",
                        username = "axel",
                        severity = "ERROR",
                        eventType = "playback_error",
                        playback = null,
                        error =
                            TelemetryErrorContext(
                                code = "ERR",
                                message = "msg",
                                domain = "exoplayer",
                                httpStatus = 100,
                            ),
                        clientLogs = emptyList(),
                        stacktrace = null,
                    )
                )
                .jsonObject
        assertEquals(100, boundaryOk["error"]!!.jsonObject["http_status"]!!.jsonPrimitive.int)
    }

    @Test
    fun `postEvent classifies HTTP 202 accepted as Sent and ignored as IgnoredByAllowlist`() {
        val cfg = testConfig()
        DebugTelemetry.circuitBreaker = TelemetryCircuitBreaker()

        DebugTelemetry.httpClient = mockClientReturning(202, """{"status":"accepted"}""")
        assertEquals(ManualReportResult.Sent, DebugTelemetry.postEvent(cfg, "{}"))

        DebugTelemetry.httpClient = mockClientReturning(202, """{"status":"ignored"}""")
        assertEquals(ManualReportResult.IgnoredByAllowlist, DebugTelemetry.postEvent(cfg, "{}"))

        DebugTelemetry.httpClient = mockClientReturning(202, """{"status":"IGNORED"}""")
        assertEquals(ManualReportResult.IgnoredByAllowlist, DebugTelemetry.postEvent(cfg, "{}"))

        DebugTelemetry.httpClient = mockClientReturning(202, "")
        assertEquals(ManualReportResult.Sent, DebugTelemetry.postEvent(cfg, "{}"))

        DebugTelemetry.httpClient = mockClientReturning(200, """{"status":"ignored"}""")
        assertEquals(ManualReportResult.IgnoredByAllowlist, DebugTelemetry.postEvent(cfg, "{}"))

        DebugTelemetry.httpClient = mockClientReturning(201, """{"status":"accepted"}""")
        assertEquals(ManualReportResult.Sent, DebugTelemetry.postEvent(cfg, "{}"))
    }

    @Test
    fun `flushPendingCrashIfAny deletes file only on Sent or IgnoredByAllowlist`() {
        val cfg = testConfig()
        DebugTelemetry.config = cfg
        DebugTelemetry.circuitBreaker = TelemetryCircuitBreaker()

        val ctx = mockk<Context>(relaxed = true)
        every { ctx.filesDir } returns tempFolder.root
        val crashFile = File(tempFolder.root, "telemetry/pending-crash.json").apply {
            parentFile?.mkdirs()
            writeText("""{"event_type":"app_crash"}""", Charsets.UTF_8)
        }

        DebugTelemetry.httpClient = mockClientReturning(500, """{"error":"server"}""")
        DebugTelemetry.flushPendingCrashIfAny(ctx)
        assertTrue(crashFile.exists())

        DebugTelemetry.httpClient = mockClientReturning(202, """{"status":"accepted"}""")
        DebugTelemetry.flushPendingCrashIfAny(ctx)
        assertFalse(crashFile.exists())

        crashFile.writeText("""{"event_type":"app_crash"}""", Charsets.UTF_8)
        DebugTelemetry.httpClient = mockClientReturning(202, """{"status":"ignored"}""")
        DebugTelemetry.flushPendingCrashIfAny(ctx)
        assertFalse(crashFile.exists())
    }

    @Test
    fun `sendSessionStartPing sends INFO debug_session_start event and warms lastKnownUsername`() = runTest {
        val cfg = testConfig()
        DebugTelemetry.config = cfg
        DebugTelemetry.circuitBreaker = TelemetryCircuitBreaker()
        DebugTelemetry.usernameProvider = { "axel" }
        DebugTelemetry.lastKnownUsername = null

        val capturedRequests = mutableListOf<Request>()
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        val client = mockk<OkHttpClient>()
        every { client.newCall(any()) } answers {
            val req = firstArg<Request>()
            capturedRequests.add(req)
            val call = mockk<Call>()
            every { call.execute() } answers {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(202)
                    .message("HTTP 202")
                    .body("""{"status":"accepted"}""".toResponseBody(jsonMedia))
                    .build()
            }
            call
        }
        DebugTelemetry.httpClient = client

        DebugTelemetry.sendSessionStartPing(cfg)

        assertEquals(1, capturedRequests.size)
        val req = capturedRequests.single()
        assertEquals("POST", req.method)
        assertEquals("https://telemetry.jellyxtv.duckdns.org/v1/events", req.url.toString())

        val buffer = Buffer()
        req.body!!.writeTo(buffer)
        val payload = Json.parseToJsonElement(buffer.readUtf8()).jsonObject

        assertEquals("1.0", payload["schema_version"]!!.jsonPrimitive.content)
        assertTrue(payload["event_id"]!!.jsonPrimitive.content.isNotBlank())
        assertTrue(payload["timestamp_utc"]!!.jsonPrimitive.content.isNotBlank())
        assertEquals("INFO", payload["severity"]!!.jsonPrimitive.content)
        assertEquals("debug_session_start", payload["event_type"]!!.jsonPrimitive.content)

        val app = payload["app"]!!.jsonObject
        assertEquals("JellyXTV", app["name"]!!.jsonPrimitive.content)
        assertEquals("1.0.0-debug", app["version"]!!.jsonPrimitive.content)
        assertEquals("android-mobile", app["platform"]!!.jsonPrimitive.content)
        assertTrue(app["debug_build"]!!.jsonPrimitive.boolean)
        assertEquals("debug", app["channel"]!!.jsonPrimitive.content)

        val device = payload["device"]!!.jsonObject
        assertTrue(device["device_id"]!!.jsonPrimitive.content.isNotBlank())
        assertEquals("Android", device["os"]!!.jsonPrimitive.content)
        assertFalse(device["is_tv"]!!.jsonPrimitive.boolean)

        assertEquals("axel", payload["user"]!!.jsonObject["username"]!!.jsonPrimitive.content)
        assertNull(payload["playback"])
        assertNull(payload["error"])
        assertNull(payload["stacktrace"])

        val logs = payload["client_logs"]!!.jsonArray
        assertEquals(1, logs.size)
        assertEquals(
            "debug_session_start platform=android-mobile version=1.0.0-debug isTv=false",
            logs[0].jsonPrimitive.content,
        )
        assertEquals("axel", DebugTelemetry.lastKnownUsername)
    }

    @Test
    fun `sendSessionStartPing ignores network errors without throwing`() = runTest {
        val cfg = testConfig()
        DebugTelemetry.config = cfg
        DebugTelemetry.circuitBreaker = TelemetryCircuitBreaker()
        DebugTelemetry.usernameProvider = { "axel" }

        val client = mockk<OkHttpClient>()
        every { client.newCall(any()) } answers {
            val call = mockk<Call>()
            every { call.execute() } throws IOException("offline")
            call
        }
        DebugTelemetry.httpClient = client

        DebugTelemetry.sendSessionStartPing(cfg)
        assertEquals("axel", DebugTelemetry.lastKnownUsername)
        assertFalse(DebugTelemetry.authenticatedSessionPingSent.get())
    }

    @Test
    fun `sendAuthenticatedSessionStartIfNeeded skips unknown and sends once after real login`() = runTest {
        val cfg = testConfig()
        DebugTelemetry.config = cfg
        DebugTelemetry.circuitBreaker = TelemetryCircuitBreaker()
        var currentUser: String? = null
        DebugTelemetry.usernameProvider = { currentUser }

        val capturedRequests = mutableListOf<Request>()
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        val client = mockk<OkHttpClient>()
        every { client.newCall(any()) } answers {
            val req = firstArg<Request>()
            capturedRequests.add(req)
            val call = mockk<Call>()
            every { call.execute() } answers {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(202)
                    .message("HTTP 202")
                    .body("""{"status":"accepted"}""".toResponseBody(jsonMedia))
                    .build()
            }
            call
        }
        DebugTelemetry.httpClient = client

        // null / blank / "unknown" must not send
        assertNull(DebugTelemetry.sendAuthenticatedSessionStartIfNeeded(cfg))
        currentUser = "   "
        assertNull(DebugTelemetry.sendAuthenticatedSessionStartIfNeeded(cfg))
        currentUser = "unknown"
        assertNull(DebugTelemetry.sendAuthenticatedSessionStartIfNeeded(cfg))
        assertEquals(0, capturedRequests.size)
        assertFalse(DebugTelemetry.authenticatedSessionPingSent.get())

        // Real username sends once
        currentUser = "axel"
        assertEquals(ManualReportResult.Sent, DebugTelemetry.sendAuthenticatedSessionStartIfNeeded(cfg))
        assertEquals(1, capturedRequests.size)
        assertTrue(DebugTelemetry.authenticatedSessionPingSent.get())

        val buffer = Buffer()
        capturedRequests.single().body!!.writeTo(buffer)
        val payload = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
        assertEquals("debug_session_start", payload["event_type"]!!.jsonPrimitive.content)
        assertEquals("axel", payload["user"]!!.jsonObject["username"]!!.jsonPrimitive.content)

        // Subsequent call must be a no-op
        assertNull(DebugTelemetry.sendAuthenticatedSessionStartIfNeeded(cfg))
        assertEquals(1, capturedRequests.size)
    }

    @Test
    fun `shouldEmitSeekAnomaly throttles per key within 60s and sendSeekAnomalyEvent sends WARN payload`() = runTest {
        val cfg = testConfig()
        DebugTelemetry.config = cfg
        DebugTelemetry.circuitBreaker = TelemetryCircuitBreaker()
        DebugTelemetry.usernameProvider = { "axel" }

        var now = 100_000L
        DebugTelemetry.clockNowMs = { now }
        assertTrue(DebugTelemetry.shouldEmitSeekAnomaly("item-1|libmpv|RESET_TO_ZERO"))
        now += 30_000L
        assertFalse(DebugTelemetry.shouldEmitSeekAnomaly("item-1|libmpv|RESET_TO_ZERO"))
        assertTrue(DebugTelemetry.shouldEmitSeekAnomaly("item-1|exoplayer|OUT_OF_RANGE"))
        now += 30_000L
        assertTrue(DebugTelemetry.shouldEmitSeekAnomaly("item-1|libmpv|RESET_TO_ZERO"))

        val capturedRequests = mutableListOf<Request>()
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        val client = mockk<OkHttpClient>()
        every { client.newCall(any()) } answers {
            val req = firstArg<Request>()
            capturedRequests.add(req)
            val call = mockk<Call>()
            every { call.execute() } answers {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(202)
                    .message("HTTP 202")
                    .body("""{"status":"accepted"}""".toResponseBody(jsonMedia))
                    .build()
            }
            call
        }
        DebugTelemetry.httpClient = client

        val result =
            DebugTelemetry.sendSeekAnomalyEvent(
                cfg = cfg,
                playback = TelemetryPlaybackContext(itemId = "item-1", itemName = "Movie"),
                domain = "libmpv",
                requestedMs = 120_000L,
                actualMs = 0L,
                isSeekable = false,
                reason = "UNSEEKABLE",
            )
        assertEquals(ManualReportResult.Sent, result)
        assertEquals(1, capturedRequests.size)
        val buffer = Buffer()
        capturedRequests.single().body!!.writeTo(buffer)
        val payload = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
        assertEquals("WARN", payload["severity"]!!.jsonPrimitive.content)
        assertEquals("seek_anomaly", payload["event_type"]!!.jsonPrimitive.content)
        assertEquals("SEEK_ANOMALY", payload["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        assertEquals("libmpv", payload["error"]!!.jsonObject["domain"]!!.jsonPrimitive.content)
        assertTrue(
            payload["error"]!!.jsonObject["message"]!!.jsonPrimitive.content.contains(
                "requested=120000ms actual=0ms seekable=false"
            )
        )
    }
}

