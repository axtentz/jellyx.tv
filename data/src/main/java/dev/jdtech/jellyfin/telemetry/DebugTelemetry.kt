package dev.jdtech.jellyfin.telemetry

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import timber.log.Timber

data class DebugTelemetryConfig(
    val enabled: Boolean,
    val baseUrl: String,
    val keyId: String,
    val secret: String,
    val platform: String,
    val isTv: Boolean,
    val appVersion: String,
)

data class TelemetryPlaybackContext(
    val itemId: String? = null,
    val itemName: String? = null,
    val playMethod: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val isDolbyVision: Boolean = false,
)

data class TelemetryErrorContext(
    val code: String,
    val message: String,
    val domain: String,
    val httpStatus: Int? = null,
    val isFatal: Boolean = false,
)

sealed interface ManualReportResult {
    data object Sent : ManualReportResult

    data object IgnoredByAllowlist : ManualReportResult

    data object Disabled : ManualReportResult

    data object MissingCredentials : ManualReportResult

    data class CircuitBreakerOpen(val remainingMinutes: Long) : ManualReportResult

    data class Failed(val reason: String) : ManualReportResult
}

object DebugTelemetry {
    private const val TAG = "DebugTelemetry"
    private const val EVENTS_PATH = "/v1/events"
    private const val PREFS_NAME = "jellyx_debug_telemetry"
    private const val KEY_BLOCKED_UNTIL = "blocked_until_ms"
    private const val KEY_FALLBACK_DEVICE_ID = "fallback_device_id"
    private const val PENDING_CRASH_REL_PATH = "telemetry/pending-crash.json"
    private const val CRASH_SEND_TIMEOUT_MS = 2_500L
    internal const val SEEK_ANOMALY_THROTTLE_MS = 60_000L

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val installed = AtomicBoolean(false)
    internal val authenticatedSessionPingSent = AtomicBoolean(false)
    internal val lastSeekAnomalyTimesMs = ConcurrentHashMap<String, Long>()
    @Volatile internal var clockNowMs: () -> Long = { System.currentTimeMillis() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ringBuffer = SanitizedRingLogBuffer(capacity = 150)

    private val utcTimestampFormat =
        ThreadLocal.withInitial {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
        }

    private val lineTimestampFormat =
        ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US) }

    @Volatile internal var config: DebugTelemetryConfig? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var deviceId: String = "unknown"
    @Volatile internal var usernameProvider: (suspend () -> String?)? = null
    @Volatile internal var lastKnownUsername: String? = null
    @Volatile internal var circuitBreaker: TelemetryCircuitBreaker = TelemetryCircuitBreaker()
    @Volatile internal var httpClient: OkHttpClient? = null

    fun install(
        context: Context,
        config: DebugTelemetryConfig,
        usernameProvider: suspend () -> String?,
    ) {
        if (!config.enabled) return
        if (!installed.compareAndSet(false, true)) return

        val ctx = context.applicationContext ?: context
        this.appContext = ctx
        this.config = config
        this.usernameProvider = usernameProvider
        this.deviceId = resolveHashedDeviceId(ctx)

        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        this.circuitBreaker =
            TelemetryCircuitBreaker(
                loadBlockedUntilMs = { prefs.getLong(KEY_BLOCKED_UNTIL, 0L) },
                saveBlockedUntilMs = { until -> prefs.edit().putLong(KEY_BLOCKED_UNTIL, until).apply() },
            )
        this.httpClient =
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .writeTimeout(8, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build()

        Timber.plant(RingBufferTimberTree())

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                handleUncaughtCrash(ctx, thread, throwable)
            } catch (_: Throwable) {
                // Never mask the original crash.
            } finally {
                previousHandler?.uncaughtException(thread, throwable)
            }
        }

        scope.launch {
            flushPendingCrashIfAny(ctx)
            runCatching { sendSessionStartPing(config) }
        }
    }

    fun notifyUserAuthenticated() {
        val cfg = config ?: return
        if (!cfg.enabled) return
        if (authenticatedSessionPingSent.get()) return
        scope.launch {
            sendAuthenticatedSessionStartIfNeeded(cfg)
        }
    }

    internal suspend fun sendAuthenticatedSessionStartIfNeeded(
        cfg: DebugTelemetryConfig
    ): ManualReportResult? {
        if (!cfg.enabled) return null
        if (authenticatedSessionPingSent.get()) return null
        val username = resolveUsernameSafe()
        if (username.isNullOrBlank() || username.equals("unknown", ignoreCase = true)) {
            return null
        }
        if (!authenticatedSessionPingSent.compareAndSet(false, true)) {
            return null
        }
        val result = sendSessionStartPing(cfg, resolvedUsername = username)
        if (result !is ManualReportResult.Sent && result !is ManualReportResult.IgnoredByAllowlist) {
            authenticatedSessionPingSent.set(false)
        }
        return result
    }

    internal suspend fun sendSessionStartPing(
        cfg: DebugTelemetryConfig,
        resolvedUsername: String? = null,
    ): ManualReportResult? {
        if (!cfg.enabled) return null
        return runCatching {
            val username = resolvedUsername ?: resolveUsernameSafe()
            val payload =
                buildEventPayloadJson(
                    config = cfg,
                    deviceId = deviceId,
                    username = username,
                    severity = "INFO",
                    eventType = "debug_session_start",
                    playback = null,
                    error = null,
                    clientLogs =
                        listOf(
                            "debug_session_start platform=${cfg.platform} version=${cfg.appVersion} isTv=${cfg.isTv}",
                        ),
                    stacktrace = null,
                )
            postEvent(cfg, payload).also { result ->
                if (
                    !username.isNullOrBlank() &&
                        !username.equals("unknown", ignoreCase = true) &&
                        (result is ManualReportResult.Sent ||
                            result is ManualReportResult.IgnoredByAllowlist)
                ) {
                    authenticatedSessionPingSent.set(true)
                }
            }
        }.getOrNull()
    }

    fun reportPlaybackError(
        playback: TelemetryPlaybackContext?,
        error: TelemetryErrorContext,
        throwable: Throwable? = null,
    ) {
        val cfg = config ?: return
        if (!cfg.enabled) return
        scope.launch {
            val username = resolveUsernameSafe()
            val payload =
                buildEventPayloadJson(
                    config = cfg,
                    deviceId = deviceId,
                    username = username,
                    severity = if (error.isFatal) "FATAL" else "ERROR",
                    eventType = "playback_error",
                    playback = playback,
                    error = error,
                    clientLogs = ringBuffer.snapshot(),
                    stacktrace = throwable?.let { DebugLogSanitizer.sanitize(Log.getStackTraceString(it)) },
                )
            postEvent(cfg, payload)
        }
    }

    fun reportPlayerFailover(
        playback: TelemetryPlaybackContext?,
        reason: String,
        fromDomain: String = "exoplayer",
        toDomain: String = "libmpv",
    ) {
        val cfg = config ?: return
        if (!cfg.enabled) return
        scope.launch {
            val username = resolveUsernameSafe()
            val payload =
                buildEventPayloadJson(
                    config = cfg,
                    deviceId = deviceId,
                    username = username,
                    severity = "WARN",
                    eventType = "player_failover",
                    playback = playback,
                    error =
                        TelemetryErrorContext(
                            code = "PLAYER_FAILOVER",
                            message = "Switched $fromDomain -> $toDomain ($reason)",
                            domain = fromDomain,
                            isFatal = false,
                        ),
                    clientLogs = ringBuffer.snapshot(),
                    stacktrace = null,
                )
            postEvent(cfg, payload)
        }
    }

    fun reportSeekAnomaly(
        playback: TelemetryPlaybackContext?,
        domain: String,
        requestedMs: Long,
        actualMs: Long,
        isSeekable: Boolean,
        reason: String,
    ) {
        val cfg = config ?: return
        if (!cfg.enabled) return
        val throttleKey = "${playback?.itemId.orEmpty()}|$domain|$reason"
        if (!shouldEmitSeekAnomaly(throttleKey)) return
        scope.launch {
            sendSeekAnomalyEvent(
                cfg = cfg,
                playback = playback,
                domain = domain,
                requestedMs = requestedMs,
                actualMs = actualMs,
                isSeekable = isSeekable,
                reason = reason,
            )
        }
    }

    internal fun shouldEmitSeekAnomaly(key: String, nowMs: Long = clockNowMs()): Boolean {
        val last = lastSeekAnomalyTimesMs[key]
        if (last != null && nowMs - last < SEEK_ANOMALY_THROTTLE_MS) {
            return false
        }
        lastSeekAnomalyTimesMs[key] = nowMs
        return true
    }

    internal suspend fun sendSeekAnomalyEvent(
        cfg: DebugTelemetryConfig,
        playback: TelemetryPlaybackContext?,
        domain: String,
        requestedMs: Long,
        actualMs: Long,
        isSeekable: Boolean,
        reason: String,
    ): ManualReportResult? {
        if (!cfg.enabled) return null
        return runCatching {
            val username = resolveUsernameSafe()
            val payload =
                buildEventPayloadJson(
                    config = cfg,
                    deviceId = deviceId,
                    username = username,
                    severity = "WARN",
                    eventType = "seek_anomaly",
                    playback = playback,
                    error =
                        TelemetryErrorContext(
                            code = "SEEK_ANOMALY",
                            message =
                                "Seek anomaly ($reason): requested=${requestedMs}ms actual=${actualMs}ms seekable=$isSeekable",
                            domain = domain,
                            isFatal = false,
                        ),
                    clientLogs = ringBuffer.snapshot(),
                    stacktrace = null,
                )
            postEvent(cfg, payload)
        }.getOrNull()
    }

    fun reportPlaybackTimeout(
        playback: TelemetryPlaybackContext?,
        domain: String,
        timeoutMs: Long,
    ) {
        val cfg = config ?: return
        if (!cfg.enabled) return
        scope.launch {
            val username = resolveUsernameSafe()
            val payload =
                buildEventPayloadJson(
                    config = cfg,
                    deviceId = deviceId,
                    username = username,
                    severity = "ERROR",
                    eventType = "playback_timeout",
                    playback = playback,
                    error =
                        TelemetryErrorContext(
                            code = "BUFFERING_TIMEOUT",
                            message = "Playback stalled in buffering for ${timeoutMs}ms",
                            domain = domain,
                            isFatal = false,
                        ),
                    clientLogs = ringBuffer.snapshot(),
                    stacktrace = null,
                )
            postEvent(cfg, payload)
        }
    }

    suspend fun sendManualReport(note: String? = null): ManualReportResult {
        val cfg = config ?: return ManualReportResult.Disabled
        if (!cfg.enabled) return ManualReportResult.Disabled
        if (cfg.baseUrl.isBlank() || cfg.keyId.isBlank() || cfg.secret.isBlank()) {
            Log.w(
                TAG,
                "Manual telemetry report skipped: missing credentials (baseUrlPresent=${cfg.baseUrl.isNotBlank()}, keyIdPresent=${cfg.keyId.isNotBlank()}, secretPresent=${cfg.secret.isNotBlank()})",
            )
            return ManualReportResult.MissingCredentials
        }
        if (circuitBreaker.isOpen()) {
            val mins = ((circuitBreaker.remainingCooldownMs() + 59_999L) / 60_000L).coerceAtLeast(1L)
            Log.w(TAG, "Manual telemetry report skipped: circuit breaker open (${mins}m remaining)")
            return ManualReportResult.CircuitBreakerOpen(mins)
        }
        return withContext(Dispatchers.IO) {
            val username = resolveUsernameSafe()
            val payload =
                buildEventPayloadJson(
                    config = cfg,
                    deviceId = deviceId,
                    username = username,
                    severity = "INFO",
                    eventType = "manual_debug_report",
                    playback = null,
                    error =
                        note?.takeIf { it.isNotBlank() }?.let {
                            TelemetryErrorContext(
                                code = "MANUAL_REPORT",
                                message = it,
                                domain = "app",
                                isFatal = false,
                            )
                        },
                    clientLogs = ringBuffer.snapshot(),
                    stacktrace = null,
                )
            postEvent(cfg, payload)
        }
    }

    internal fun buildEventPayloadJson(
        config: DebugTelemetryConfig,
        deviceId: String,
        username: String?,
        severity: String,
        eventType: String,
        playback: TelemetryPlaybackContext?,
        error: TelemetryErrorContext?,
        clientLogs: List<String>,
        stacktrace: String?,
        eventId: String = UUID.randomUUID().toString(),
        timestampUtc: String = utcTimestampFormat.get()!!.format(Date()),
        deviceName: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
        deviceModel: String = Build.MODEL.orEmpty(),
        osVersion: String = Build.VERSION.RELEASE.orEmpty(),
    ): String {
        val root = buildJsonObject {
            put("schema_version", "1.0")
            put("event_id", eventId)
            put("timestamp_utc", timestampUtc)
            put("severity", severity)
            put("event_type", eventType)
            putJsonObject("app") {
                put("name", "JellyXTV")
                put("version", config.appVersion)
                put("platform", config.platform)
                put("debug_build", true)
                put("channel", "debug")
            }
            putJsonObject("device") {
                put("device_id", deviceId)
                put("device_name", deviceName)
                put("model", deviceModel)
                put("os", "Android")
                put("os_version", osVersion)
                put("is_tv", config.isTv)
            }
            putJsonObject("user") {
                put("username", username?.takeIf { it.isNotBlank() } ?: "unknown")
            }
            if (playback != null) {
                putJsonObject("playback") {
                    playback.itemId?.let { put("item_id", it) }
                    playback.itemName?.let { put("item_name", it.take(256)) }
                    playback.playMethod?.let { put("play_method", it) }
                    playback.videoCodec?.let { put("video_codec", it) }
                    playback.audioCodec?.let { put("audio_codec", it) }
                    put("is_dolby_vision", playback.isDolbyVision)
                }
            }
            if (error != null) {
                putJsonObject("error") {
                    put("code", error.code)
                    put("message", DebugLogSanitizer.sanitize(error.message).take(2048))
                    put("domain", error.domain)
                    error.httpStatus?.takeIf { it in 100..599 }?.let { put("http_status", it) }
                    put("is_fatal", error.isFatal)
                }
            }
            put(
                "client_logs",
                JsonArray(clientLogs.takeLast(150).map { JsonPrimitive(DebugLogSanitizer.sanitize(it)) }),
            )
            if (!stacktrace.isNullOrBlank()) {
                put("stacktrace", DebugLogSanitizer.sanitize(stacktrace))
            }
        }
        return root.toString()
    }

    internal fun postEvent(cfg: DebugTelemetryConfig, payloadJson: String): ManualReportResult {
        if (!cfg.enabled) return ManualReportResult.Disabled
        if (cfg.baseUrl.isBlank() || cfg.keyId.isBlank() || cfg.secret.isBlank()) {
            Log.w(
                TAG,
                "Telemetry skipped: missing credentials (baseUrlPresent=${cfg.baseUrl.isNotBlank()}, keyIdPresent=${cfg.keyId.isNotBlank()}, secretPresent=${cfg.secret.isNotBlank()})",
            )
            return ManualReportResult.MissingCredentials
        }
        if (circuitBreaker.isOpen()) {
            val mins = ((circuitBreaker.remainingCooldownMs() + 59_999L) / 60_000L).coerceAtLeast(1L)
            Log.w(TAG, "Telemetry skipped: circuit breaker open (${mins}m remaining)")
            return ManualReportResult.CircuitBreakerOpen(mins)
        }
        val client = httpClient ?: return ManualReportResult.Disabled
        val bodyBytes = payloadJson.toByteArray(Charsets.UTF_8)
        val signed =
            DebugTelemetrySigner.sign(
                method = "POST",
                path = EVENTS_PATH,
                bodyBytes = bodyBytes,
                secret = cfg.secret,
            )
        val url = "${cfg.baseUrl.trimEnd('/')}$EVENTS_PATH"
        val request =
            Request.Builder()
                .url(url)
                .post(bodyBytes.toRequestBody(JSON_MEDIA_TYPE))
                .header("Content-Type", "application/json; charset=utf-8")
                .header("X-JellyXTV-Key-Id", cfg.keyId)
                .header("X-JellyXTV-Timestamp", signed.timestampSec.toString())
                .header("X-JellyXTV-Nonce", signed.nonce)
                .header("X-JellyXTV-Signature", signed.signatureHex)
                .build()

        return try {
            client.newCall(request).execute().use { response ->
                when (response.code) {
                    200, 201, 202 -> {
                        val body = response.body.string()
                        val status =
                            runCatching {
                                    Json.parseToJsonElement(body)
                                        .jsonObject["status"]
                                        ?.jsonPrimitive
                                        ?.contentOrNull
                                }
                                .getOrNull()
                        if (status.equals("ignored", ignoreCase = true)) {
                            ManualReportResult.IgnoredByAllowlist
                        } else {
                            ManualReportResult.Sent
                        }
                    }
                    401, 403 -> {
                        circuitBreaker.tripOnAuthFailure()
                        Log.w(
                            TAG,
                            "Telemetry auth failed with HTTP ${response.code}; tripping circuit breaker for 30m",
                        )
                        ManualReportResult.CircuitBreakerOpen(30L)
                    }
                    else -> {
                        Log.w(TAG, "Telemetry upload failed with HTTP ${response.code}")
                        ManualReportResult.Failed("HTTP ${response.code}")
                    }
                }
            }
        } catch (t: Throwable) {
            val reason = t.message ?: t.javaClass.simpleName
            Log.w(
                TAG,
                "Telemetry upload error: ${t.javaClass.simpleName}: ${DebugLogSanitizer.sanitize(reason)}",
            )
            ManualReportResult.Failed(reason)
        }
    }

    private fun handleUncaughtCrash(ctx: Context, thread: Thread, throwable: Throwable) {
        val cfg = config ?: return
        if (!cfg.enabled) return
        val stack = DebugLogSanitizer.sanitize(Log.getStackTraceString(throwable))
        val payload =
            buildEventPayloadJson(
                config = cfg,
                deviceId = deviceId,
                username = lastKnownUsername,
                severity = "FATAL",
                eventType = "app_crash",
                playback = null,
                error =
                    TelemetryErrorContext(
                        code = throwable.javaClass.simpleName,
                        message = "FATAL EXCEPTION on thread ${thread.name}: ${throwable.message.orEmpty()}",
                        domain = "app",
                        isFatal = true,
                    ),
                clientLogs = ringBuffer.snapshot(),
                stacktrace = stack,
            )

        if (cfg.baseUrl.isBlank() || cfg.keyId.isBlank() || cfg.secret.isBlank() || circuitBreaker.isOpen()) {
            persistPendingCrash(ctx, payload)
            return
        }

        val latch = CountDownLatch(1)
        var sent = false
        val worker =
            Thread(
                {
                    try {
                        val result = postEvent(cfg, payload)
                        sent = result is ManualReportResult.Sent ||
                            result is ManualReportResult.IgnoredByAllowlist ||
                            result is ManualReportResult.CircuitBreakerOpen
                    } finally {
                        latch.countDown()
                    }
                },
                "jellyx-crash-telemetry",
            )
        worker.isDaemon = true
        worker.start()
        val completed = latch.await(CRASH_SEND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (!completed || !sent) {
            persistPendingCrash(ctx, payload)
        }
    }

    private fun persistPendingCrash(ctx: Context, payloadJson: String) {
        runCatching {
            val file = File(ctx.filesDir, PENDING_CRASH_REL_PATH)
            file.parentFile?.mkdirs()
            file.writeText(payloadJson, Charsets.UTF_8)
        }
    }

    internal fun flushPendingCrashIfAny(ctx: Context) {
        val cfg = config ?: return
        val file = File(ctx.filesDir, PENDING_CRASH_REL_PATH)
        if (!file.exists() || !file.isFile) return
        val payload = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        if (payload.isNullOrBlank()) {
            runCatching { file.delete() }
            return
        }
        val result = postEvent(cfg, payload)
        if (result is ManualReportResult.Sent || result is ManualReportResult.IgnoredByAllowlist) {
            runCatching { file.delete() }
        }
    }

    private suspend fun resolveUsernameSafe(): String? {
        val resolved = runCatching { usernameProvider?.invoke() }.getOrNull()
        if (!resolved.isNullOrBlank()) {
            lastKnownUsername = resolved
        }
        return resolved
    }

    @SuppressLint("HardwareIds")
    private fun resolveHashedDeviceId(ctx: Context): String {
        val androidId =
            runCatching {
                    Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID)
                }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
        val rawId =
            androidId ?: run {
                val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.getString(KEY_FALLBACK_DEVICE_ID, null)
                    ?: UUID.randomUUID().toString().also { generated ->
                        prefs.edit().putString(KEY_FALLBACK_DEVICE_ID, generated).apply()
                    }
            }
        return DebugTelemetrySigner.sha256Hex(rawId.toByteArray(Charsets.UTF_8)).take(24)
    }

    private class RingBufferTimberTree : Timber.DebugTree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            val level =
                when (priority) {
                    Log.VERBOSE -> "V"
                    Log.DEBUG -> "D"
                    Log.INFO -> "I"
                    Log.WARN -> "W"
                    Log.ERROR -> "E"
                    Log.ASSERT -> "A"
                    else -> priority.toString()
                }
            val ts = lineTimestampFormat.get()!!.format(Date())
            val safeTag = tag?.takeIf { it.isNotBlank() } ?: "Jellyx"
            val fullMsg =
                if (t != null) {
                    "$message\n${Log.getStackTraceString(t)}"
                } else {
                    message
                }
            ringBuffer.append("$ts $level/$safeTag: $fullMsg")
        }
    }
}

