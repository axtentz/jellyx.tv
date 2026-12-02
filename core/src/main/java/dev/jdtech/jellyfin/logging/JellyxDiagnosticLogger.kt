package dev.jdtech.jellyfin.logging

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaCodecList
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import dev.jdtech.jellyfin.data.BuildConfig as DataBuildConfig
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import timber.log.Timber

/**
 * Debug-only internal file logger with log rotation, device/codec session headers,
 * crash stacktrace capture, and export/share helpers.
 */
object JellyxDiagnosticLogger {
    private const val CURRENT_LOG_FILE = "jellyx-diag-current.log"
    private const val PREV_LOG_FILE = "jellyx-diag-prev.log"
    private const val SHARE_LOG_FILE = "jellyx-diag-share.log"
    private const val MAX_LOG_BYTES = 4L * 1024L * 1024L
    private const val CRASH_FLUSH_TIMEOUT_MS = 1_500L

    private val VIDEO_MIME_TYPES =
        setOf(
            "video/avc",
            "video/hevc",
            "video/av01",
            "video/x-vnd.on2.vp9",
            "video/x-vnd.on2.vp8",
        )

    private val installed = AtomicBoolean(false)
    private val fileLock = Any()

    private val executor: ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "jellyx-diag-logger").apply { isDaemon = true }
        }

    private val lineTimestampFormat =
        ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US) }

    private val exportTimestampFormat =
        ThreadLocal.withInitial { SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US) }

    fun install(context: Context, isDebugBuild: Boolean, platformLabel: String) {
        if (!isDebugBuild) return
        if (!installed.compareAndSet(false, true)) return

        val appContext = context.applicationContext ?: context
        val logsDir = resolveLogsDir(appContext)

        runCatching {
            executor.execute {
                val header = buildSessionHeader(appContext, platformLabel)
                appendLineLocked(logsDir, header)
            }
        }

        Timber.plant(DiagnosticTimberTree(logsDir))

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val stackTrace = Log.getStackTraceString(throwable)
                val crashLine =
                    formatLogLine(
                        priority = Log.ASSERT,
                        tag = "UncaughtException",
                        message = "FATAL EXCEPTION on thread ${thread.name}:\n$stackTrace",
                        threadName = thread.name,
                    )
                flushCrashLineSynchronously(logsDir, crashLine)
            } catch (_: Throwable) {
                // Avoid masking the original crash if diagnostic logging fails.
            } finally {
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    fun readTail(context: Context, maxLines: Int = 180): String {
        return readTailFromFile(getCurrentLogFile(context), maxLines)
    }

    fun getCurrentLogFile(context: Context): File {
        return File(resolveLogsDir(context), CURRENT_LOG_FILE)
    }

    fun exportToDownloads(context: Context, platformLabel: String): Result<String> = runCatching {
        val dir = resolveLogsDir(context)
        val sanitizedPlatform =
            platformLabel
                .trim()
                .lowercase(Locale.US)
                .replace(Regex("[^a-z0-9_-]"), "-")
                .ifBlank { "app" }
        val stamp = exportTimestampFormat.get()!!.format(Date())
        val fileName = "jellyx-$sanitizedPlatform-diag-$stamp.log"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values =
                ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
            val uri =
                resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: error("No se pudo crear el archivo en Descargas")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    synchronized(fileLock) { copyCombinedLogsLocked(dir, out) }
                } ?: error("No se pudo abrir el flujo de salida en Descargas")
                val doneValues =
                    ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                resolver.update(uri, doneValues, null, null)
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
            "Downloads/$fileName ($uri)"
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir =
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    .apply { mkdirs() }
            val destFile = File(downloadsDir, fileName)
            FileOutputStream(destFile).use { out ->
                synchronized(fileLock) { copyCombinedLogsLocked(dir, out) }
            }
            destFile.absolutePath
        }
    }

    fun createShareIntent(context: Context): Intent? {
        return runCatching {
                val dir = resolveLogsDir(context)
                val shareFile = File(dir, SHARE_LOG_FILE)
                val totalBytes =
                    synchronized(fileLock) {
                        FileOutputStream(shareFile).use { out -> copyCombinedLogsLocked(dir, out) }
                    }
                if (totalBytes <= 0L) return null

                val uri =
                    FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        shareFile,
                    )
                val sendIntent =
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, "Jellyx Diagnostic Logs")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                Intent.createChooser(sendIntent, "Compartir logs de diagnóstico").apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            .getOrNull()
    }

    fun clearLogs(context: Context) {
        synchronized(fileLock) {
            val dir = resolveLogsDir(context)
            File(dir, PREV_LOG_FILE).delete()
            File(dir, CURRENT_LOG_FILE).delete()
            File(dir, SHARE_LOG_FILE).delete()
        }
    }

    internal fun resolveLogsDir(context: Context): File {
        val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
        return File(baseDir, "logs").apply { mkdirs() }
    }

    internal fun formatLogLine(
        priority: Int,
        tag: String?,
        message: String,
        threadName: String = Thread.currentThread().name,
        timestampMs: Long = System.currentTimeMillis(),
    ): String {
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
        val formattedTime = lineTimestampFormat.get()!!.format(Date(timestampMs))
        val safeTag = tag?.takeIf { it.isNotBlank() } ?: "Jellyx"
        return "$formattedTime $level/$safeTag [$threadName]: $message"
    }

    internal fun appendLineLocked(
        logsDir: File,
        content: String,
        maxLogBytes: Long = MAX_LOG_BYTES,
    ) {
        synchronized(fileLock) {
            if (!logsDir.exists()) {
                logsDir.mkdirs()
            }
            val currentFile = File(logsDir, CURRENT_LOG_FILE)
            rotateIfNeededLocked(logsDir, currentFile, maxLogBytes)
            val line = if (content.endsWith('\n')) content else "$content\n"
            currentFile.appendText(line, Charsets.UTF_8)
        }
    }

    internal fun readTailFromFile(file: File, maxLines: Int = 180): String {
        if (maxLines <= 0 || !file.exists()) return ""
        return synchronized(fileLock) {
            if (!file.exists()) return@synchronized ""
            val ring = ArrayDeque<String>(maxLines)
            runCatching {
                    file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            if (ring.size == maxLines) {
                                ring.removeFirst()
                            }
                            ring.addLast(line)
                        }
                    }
                }
                .getOrElse {
                    return@synchronized ""
                }
            ring.joinToString("\n")
        }
    }

    private fun rotateIfNeededLocked(logsDir: File, currentFile: File, maxLogBytes: Long) {
        if (currentFile.exists() && currentFile.length() >= maxLogBytes) {
            val prevFile = File(logsDir, PREV_LOG_FILE)
            if (prevFile.exists()) {
                prevFile.delete()
            }
            if (!currentFile.renameTo(prevFile)) {
                currentFile.copyTo(prevFile, overwrite = true)
                currentFile.delete()
            }
        }
    }

    private fun copyCombinedLogsLocked(logsDir: File, out: OutputStream): Long {
        var totalBytes = 0L
        val prevFile = File(logsDir, PREV_LOG_FILE)
        val currentFile = File(logsDir, CURRENT_LOG_FILE)
        val buffer = ByteArray(8192)
        listOf(prevFile, currentFile).forEach { source ->
            if (source.exists() && source.isFile) {
                FileInputStream(source).use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        totalBytes += read
                    }
                }
            }
        }
        out.flush()
        return totalBytes
    }

    private fun flushCrashLineSynchronously(logsDir: File, crashLine: String) {
        val latch = CountDownLatch(1)
        val writtenByExecutor = AtomicBoolean(false)
        try {
            executor.execute {
                try {
                    appendLineLocked(logsDir, crashLine)
                    writtenByExecutor.set(true)
                } finally {
                    latch.countDown()
                }
            }
            val completed = latch.await(CRASH_FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!completed || !writtenByExecutor.get()) {
                appendLineLocked(logsDir, crashLine)
            }
        } catch (_: Throwable) {
            appendLineLocked(logsDir, crashLine)
        }
    }

    private fun buildSessionHeader(context: Context, platformLabel: String): String {
        val sb = StringBuilder()
        sb.appendLine("============================================================")
        sb.appendLine(
            "Jellyx Diagnostic Session | ${lineTimestampFormat.get()!!.format(Date())}"
        )
        sb.appendLine(
            "App: v${DataBuildConfig.VERSION_NAME} (code=${DataBuildConfig.VERSION_CODE}) | Platform: $platformLabel"
        )
        sb.appendLine(
            "Device: ${Build.MANUFACTURER} ${Build.MODEL} (device=${Build.DEVICE}, hardware=${Build.HARDWARE})"
        )
        sb.appendLine(
            "OS: Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) | ABIs: ${Build.SUPPORTED_ABIS.joinToString()}"
        )
        appendMemoryInfo(context, sb)
        appendVideoCodecs(sb)
        sb.append("============================================================")
        return sb.toString()
    }

    private fun appendMemoryInfo(context: Context, sb: StringBuilder) {
        runCatching {
            val activityManager =
                context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (activityManager != null) {
                val memInfo = ActivityManager.MemoryInfo()
                activityManager.getMemoryInfo(memInfo)
                val totalMb = memInfo.totalMem / (1024L * 1024L)
                val availMb = memInfo.availMem / (1024L * 1024L)
                sb.appendLine(
                    "RAM: total=${totalMb}MB, available=${availMb}MB, isLowRamDevice=${activityManager.isLowRamDevice}"
                )
            }
        }
    }

    private fun appendVideoCodecs(sb: StringBuilder) {
        val codecs =
            runCatching {
                    MediaCodecList(MediaCodecList.ALL_CODECS)
                        .codecInfos
                        .asSequence()
                        .filter { !it.isEncoder }
                        .mapNotNull { info ->
                            val matchedTypes =
                                info.supportedTypes.filter { mime ->
                                    mime.lowercase(Locale.US) in VIDEO_MIME_TYPES
                                }
                            if (matchedTypes.isEmpty()) {
                                null
                            } else {
                                val kind =
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                        if (info.isHardwareAccelerated) "HW" else "SW"
                                    } else {
                                        val lowerName = info.name.lowercase(Locale.US)
                                        if (
                                            lowerName.startsWith("omx.google.") ||
                                                lowerName.startsWith("c2.android.")
                                        ) {
                                            "SW"
                                        } else {
                                            "HW"
                                        }
                                    }
                                "${info.name}[$kind](${matchedTypes.joinToString(",")})"
                            }
                        }
                        .toList()
                }
                .getOrDefault(emptyList())

        sb.appendLine(
            if (codecs.isEmpty()) {
                "VideoCodecs: none detected"
            } else {
                "VideoCodecs: ${codecs.joinToString("; ")}"
            }
        )
    }

    private class DiagnosticTimberTree(private val logsDir: File) : Timber.DebugTree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            val fullMessage =
                if (t != null) {
                    val trace = runCatching { Log.getStackTraceString(t) }.getOrDefault(t.toString())
                    if (trace.isBlank()) message else "$message\n$trace"
                } else {
                    message
                }
            val threadName = Thread.currentThread().name
            val nowMs = System.currentTimeMillis()
            val formattedLine =
                formatLogLine(
                    priority = priority,
                    tag = tag,
                    message = fullMessage,
                    threadName = threadName,
                    timestampMs = nowMs,
                )
            runCatching { executor.execute { appendLineLocked(logsDir, formattedLine) } }
        }
    }
}
