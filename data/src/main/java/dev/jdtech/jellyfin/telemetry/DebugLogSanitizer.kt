package dev.jdtech.jellyfin.telemetry

import java.util.ArrayDeque

object DebugLogSanitizer {
    private val HEADER_SECRET_REGEX =
        Regex(
            """(?i)\b(X-Emby-Token|Authorization|X-JellyXTV-Signature|X-JellyXTV-Secret|X-MediaBrowser-Token)\b(\s*[:=]\s*)("[^"]*"|'[^']*'|(?:Bearer|Basic|Token)\s+[^\s,;]+|[^\s,;]+)""",
        )

    private val QUERY_SECRET_REGEX =
        Regex(
            """(?i)([?&](?:api_key|ApiKey|X-Emby-Token|token|password)=)([^&\s]+)""",
        )

    private val JSON_SECRET_REGEX =
        Regex(
            """(?i)("(?:api_key|ApiKey|token|password|secret|X-Emby-Token|Authorization|X-JellyXTV-Signature)"\s*:\s*")([^"]*)(")""",
        )

    fun sanitize(input: String): String {
        if (input.isEmpty()) return input
        var out = HEADER_SECRET_REGEX.replace(input) { m -> "${m.groupValues[1]}${m.groupValues[2]}[REDACTED]" }
        out = QUERY_SECRET_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        out = JSON_SECRET_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" }
        return out
    }
}

class SanitizedRingLogBuffer(private val capacity: Int = 150) {
    private val lock = Any()
    private val deque = ArrayDeque<String>(capacity)

    fun append(entry: String) {
        if (entry.isBlank()) return
        val lines = entry.split('\n')
        synchronized(lock) {
            for (rawLine in lines) {
                val trimmed = rawLine.trimEnd()
                if (trimmed.isEmpty()) continue
                val bounded = if (trimmed.length > 2000) trimmed.take(2000) + "..." else trimmed
                val sanitized = DebugLogSanitizer.sanitize(bounded)
                if (deque.size >= capacity) {
                    deque.removeFirst()
                }
                deque.addLast(sanitized)
            }
        }
    }

    fun snapshot(): List<String> = synchronized(lock) { deque.toList() }

    fun clear() {
        synchronized(lock) { deque.clear() }
    }
}

