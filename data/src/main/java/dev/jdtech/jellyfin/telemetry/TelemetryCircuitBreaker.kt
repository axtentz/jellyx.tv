package dev.jdtech.jellyfin.telemetry

/**
 * Persistent-capable circuit breaker for 401/403 responses from the telemetry endpoint.
 * Prevents Fail2ban IP bans on the server by halting all telemetry requests for 30 minutes.
 */
class TelemetryCircuitBreaker(
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val loadBlockedUntilMs: () -> Long = { 0L },
    private val saveBlockedUntilMs: (Long) -> Unit = {},
) {
    @Volatile
    private var blockedUntilMs: Long = loadBlockedUntilMs()

    fun isOpen(nowMs: Long = System.currentTimeMillis()): Boolean {
        return nowMs < blockedUntilMs
    }

    fun remainingCooldownMs(nowMs: Long = System.currentTimeMillis()): Long {
        return (blockedUntilMs - nowMs).coerceAtLeast(0L)
    }

    fun tripOnAuthFailure(nowMs: Long = System.currentTimeMillis()) {
        val until = nowMs + cooldownMs
        blockedUntilMs = until
        saveBlockedUntilMs(until)
    }

    fun reset() {
        blockedUntilMs = 0L
        saveBlockedUntilMs(0L)
    }

    companion object {
        const val DEFAULT_COOLDOWN_MS: Long = 30L * 60L * 1000L
    }
}

