package dev.jdtech.jellyfin.logging

import android.content.Context
import android.util.Log
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import timber.log.Timber

class JellyxDiagnosticLoggerTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("jellyx-diag-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun `install is a complete no-op when isDebugBuild is false`() {
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        every { context.getExternalFilesDir(null) } returns tempDir
        every { context.filesDir } returns tempDir

        val treeCountBefore = Timber.treeCount
        val handlerBefore = Thread.getDefaultUncaughtExceptionHandler()

        JellyxDiagnosticLogger.install(
            context = context,
            isDebugBuild = false,
            platformLabel = "phone",
        )

        assertEquals(treeCountBefore, Timber.treeCount)
        assertEquals(handlerBefore, Thread.getDefaultUncaughtExceptionHandler())
        assertFalse(File(tempDir, "logs").exists())
    }

    @Test
    fun `formatLogLine produces expected level, tag, thread, and message`() {
        val formatted =
            JellyxDiagnosticLogger.formatLogLine(
                priority = Log.WARN,
                tag = "PlayerVM",
                message = "Decoder fallback triggered",
                threadName = "main",
                timestampMs = 1_700_000_000_123L,
            )

        assertTrue(
            Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} W/PlayerVM \[main]: Decoder fallback triggered$""")
                .matches(formatted)
        )

        val defaultTag =
            JellyxDiagnosticLogger.formatLogLine(
                priority = Log.ERROR,
                tag = null,
                message = "Boom",
                threadName = "worker-1",
                timestampMs = 1_700_000_000_000L,
            )
        assertTrue(defaultTag.contains(" E/Jellyx [worker-1]: Boom"))
    }

    @Test
    fun `appendLineLocked rotates current log to prev when size exceeds limit and readTailFromFile returns last lines`() {
        val logsDir = File(tempDir, "logs")
        val smallLimit = 80L

        JellyxDiagnosticLogger.appendLineLocked(logsDir, "line-1-aaaaaaaaaa", maxLogBytes = smallLimit)
        JellyxDiagnosticLogger.appendLineLocked(logsDir, "line-2-bbbbbbbbbb", maxLogBytes = smallLimit)
        JellyxDiagnosticLogger.appendLineLocked(logsDir, "line-3-cccccccccc", maxLogBytes = smallLimit)
        JellyxDiagnosticLogger.appendLineLocked(logsDir, "line-4-dddddddddd", maxLogBytes = smallLimit)
        JellyxDiagnosticLogger.appendLineLocked(logsDir, "line-5-eeeeeeeeee", maxLogBytes = smallLimit)
        JellyxDiagnosticLogger.appendLineLocked(logsDir, "line-6-ffffffffff", maxLogBytes = smallLimit)

        val prevFile = File(logsDir, "jellyx-diag-prev.log")
        val currentFile = File(logsDir, "jellyx-diag-current.log")

        assertTrue(prevFile.exists())
        assertTrue(currentFile.exists())
        assertTrue(prevFile.readText().contains("line-1-aaaaaaaaaa"))

        val tail = JellyxDiagnosticLogger.readTailFromFile(currentFile, maxLines = 1)
        assertEquals("line-6-ffffffffff", tail)
    }

    @Test
    fun `readTail and clearLogs handle missing and existing files cleanly`() {
        val context = mockk<Context>(relaxed = true)
        every { context.getExternalFilesDir(null) } returns tempDir
        every { context.filesDir } returns tempDir

        val logsDir = JellyxDiagnosticLogger.resolveLogsDir(context)
        assertEquals("", JellyxDiagnosticLogger.readTail(context, maxLines = 50))

        JellyxDiagnosticLogger.appendLineLocked(logsDir, "alpha")
        JellyxDiagnosticLogger.appendLineLocked(logsDir, "beta")
        JellyxDiagnosticLogger.appendLineLocked(logsDir, "gamma")
        File(logsDir, "jellyx-diag-prev.log").writeText("old-line\n")
        File(logsDir, "jellyx-diag-share.log").writeText("share-line\n")

        assertEquals("beta\ngamma", JellyxDiagnosticLogger.readTail(context, maxLines = 2))

        JellyxDiagnosticLogger.clearLogs(context)

        assertFalse(JellyxDiagnosticLogger.getCurrentLogFile(context).exists())
        assertFalse(File(logsDir, "jellyx-diag-prev.log").exists())
        assertFalse(File(logsDir, "jellyx-diag-share.log").exists())
        assertEquals("", JellyxDiagnosticLogger.readTail(context, maxLines = 10))
    }
}
