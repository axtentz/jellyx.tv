package dev.jdtech.jellyfin.telemetry

import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class SignedTelemetryHeaders(
    val timestampSec: Long,
    val nonce: String,
    val signatureHex: String,
    val bodySha256Hex: String,
)

object DebugTelemetrySigner {
    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.toLowerHex()
    }

    fun buildCanonical(
        method: String,
        path: String,
        timestampSec: Long,
        nonce: String,
        bodySha256Hex: String,
    ): String {
        return "$method\n$path\n$timestampSec\n$nonce\n$bodySha256Hex"
    }

    fun hmacSha256Hex(secret: String, canonical: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(canonical.toByteArray(Charsets.UTF_8)).toLowerHex()
    }

    fun sign(
        method: String,
        path: String,
        bodyBytes: ByteArray,
        secret: String,
        timestampSec: Long = System.currentTimeMillis() / 1000L,
        nonce: String = UUID.randomUUID().toString(),
    ): SignedTelemetryHeaders {
        val bodySha = sha256Hex(bodyBytes)
        val canonical = buildCanonical(method, path, timestampSec, nonce, bodySha)
        val signature = hmacSha256Hex(secret, canonical)
        return SignedTelemetryHeaders(
            timestampSec = timestampSec,
            nonce = nonce,
            signatureHex = signature,
            bodySha256Hex = bodySha,
        )
    }

    private fun ByteArray.toLowerHex(): String = buildString(size * 2) {
        for (b in this@toLowerHex) {
            val v = b.toInt() and 0xFF
            append(HEX_CHARS[v ushr 4])
            append(HEX_CHARS[v and 0x0F])
        }
    }

    private const val HEX_CHARS = "0123456789abcdef"
}

