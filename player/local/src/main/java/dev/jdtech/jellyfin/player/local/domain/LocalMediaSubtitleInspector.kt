package dev.jdtech.jellyfin.player.local.domain

import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

/**
 * Inspects local downloaded media files for embedded ASS/SSA subtitle tracks.
 * Used as a fallback for downloads created before embedded stream metadata was persisted in Room.
 */
object LocalMediaSubtitleInspector {
    private const val HEAD_SCAN_BYTES = 512 * 1024
    private const val TAIL_SCAN_BYTES = 128 * 1024
    private val EBML_MAGIC = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())
    private val ASS_CODEC_ID = "S_TEXT/ASS".toByteArray(Charsets.US_ASCII)
    private val SSA_CODEC_ID = "S_TEXT/SSA".toByteArray(Charsets.US_ASCII)

    fun hasEmbeddedAssOrSsaSubtitles(rawPath: String): Boolean {
        val file = resolveLocalFile(rawPath) ?: return false
        if (!file.exists() || !file.isFile || file.length() <= 0L) return false

        if (hasMatroskaAssSsaCodecId(file)) {
            return true
        }

        return hasAssOrSsaViaMediaExtractor(file)
    }

    internal fun resolveLocalFile(rawPath: String): File? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return null
        val path =
            when {
                trimmed.startsWith("file://", ignoreCase = true) ->
                    runCatching { Uri.parse(trimmed).path }.getOrNull()?.takeIf { it.isNotBlank() }
                        ?: trimmed.removePrefix("file://")
                trimmed.startsWith("/") -> trimmed
                else -> return null
            }
        return File(path)
    }

    internal fun hasMatroskaAssSsaCodecId(file: File): Boolean {
        return runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val fileLength = raf.length()
                    if (fileLength < EBML_MAGIC.size) return@use false

                    val magic = ByteArray(EBML_MAGIC.size)
                    raf.readFully(magic)
                    if (!magic.contentEquals(EBML_MAGIC)) return@use false

                    val headLen = minOf(fileLength, HEAD_SCAN_BYTES.toLong()).toInt()
                    val headBuf = ByteArray(headLen)
                    raf.seek(0L)
                    raf.readFully(headBuf)
                    if (containsAssOrSsaCodecBytes(headBuf)) return@use true

                    if (fileLength > HEAD_SCAN_BYTES) {
                        val tailLen = minOf(fileLength - HEAD_SCAN_BYTES, TAIL_SCAN_BYTES.toLong()).toInt()
                        val tailBuf = ByteArray(tailLen)
                        raf.seek(fileLength - tailLen)
                        raf.readFully(tailBuf)
                        if (containsAssOrSsaCodecBytes(tailBuf)) return@use true
                    }
                    false
                }
            }
            .getOrDefault(false)
    }

    private fun containsAssOrSsaCodecBytes(bytes: ByteArray): Boolean {
        return indexOfAsciiIgnoreCase(bytes, ASS_CODEC_ID) >= 0 ||
            indexOfAsciiIgnoreCase(bytes, SSA_CODEC_ID) >= 0
    }

    private fun indexOfAsciiIgnoreCase(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        val limit = haystack.size - needle.size
        for (i in 0..limit) {
            var matched = true
            for (j in needle.indices) {
                val a = toUpperAscii(haystack[i + j])
                val b = toUpperAscii(needle[j])
                if (a != b) {
                    matched = false
                    break
                }
            }
            if (matched) return i
        }
        return -1
    }

    private fun toUpperAscii(b: Byte): Byte {
        val c = b.toInt() and 0xFF
        return if (c in 'a'.code..'z'.code) (c - 32).toByte() else b
    }

    private fun hasAssOrSsaViaMediaExtractor(file: File): Boolean {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val count = extractor.trackCount
            for (i in 0 until count) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.US) ?: continue
                if (
                    mime == "text/x-ssa" ||
                        mime == "text/ssa" ||
                        mime == "text/x-ass" ||
                        mime == "application/x-ssa" ||
                        (mime.startsWith("text/") && (mime.contains("ass") || mime.contains("ssa")))
                ) {
                    return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { extractor.release() }
        }
    }
}

