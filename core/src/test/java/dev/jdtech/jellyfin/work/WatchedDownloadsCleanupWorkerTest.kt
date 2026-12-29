package dev.jdtech.jellyfin.work

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.models.JellyxMovieDto
import dev.jdtech.jellyfin.models.JellyxSourceDto
import dev.jdtech.jellyfin.models.JellyxSourceType
import dev.jdtech.jellyfin.models.JellyxUserDataDto
import dev.jdtech.jellyfin.models.toLocalJellyxImages
import dev.jdtech.jellyfin.models.JellyxImages
import dev.jdtech.jellyfin.models.User
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.utils.Downloader
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.verify
import java.io.File
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class WatchedDownloadsCleanupWorkerTest {

    private val userId = UUID.randomUUID()
    private val serverId = "server-1"
    private val user = User(id = userId, name = "Alice", serverId = serverId, accessToken = "tok")

    private fun buildMobileContext(): Context {
        val context = mockk<Context>(relaxed = true)
        val uiModeManager = mockk<UiModeManager>(relaxed = true)
        val pm = mockk<PackageManager>(relaxed = true)
        every { context.getSystemService(Context.UI_MODE_SERVICE) } returns uiModeManager
        every { uiModeManager.currentModeType } returns Configuration.UI_MODE_TYPE_NORMAL
        every { context.packageManager } returns pm
        every { pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) } returns false
        return context
    }

    private fun buildTvContext(): Context {
        val context = mockk<Context>(relaxed = true)
        val uiModeManager = mockk<UiModeManager>(relaxed = true)
        val pm = mockk<PackageManager>(relaxed = true)
        every { context.getSystemService(Context.UI_MODE_SERVICE) } returns uiModeManager
        every { uiModeManager.currentModeType } returns Configuration.UI_MODE_TYPE_TELEVISION
        every { context.packageManager } returns pm
        return context
    }

    private fun movieDto(id: UUID) =
        JellyxMovieDto(
            id = id,
            serverId = serverId,
            name = "Movie",
            originalTitle = null,
            overview = "",
            runtimeTicks = 0L,
            premiereDate = null,
            communityRating = null,
            officialRating = null,
            status = "Released",
            productionYear = 2024,
            endDate = null,
            chapters = null,
        )

    private fun sourceDto(itemId: UUID, sourceId: String, path: String = "/tmp/fake.jellyx") =
        JellyxSourceDto(
            id = sourceId,
            itemId = itemId,
            name = "1080p",
            type = JellyxSourceType.LOCAL,
            path = path,
            downloadId = 123L,
            downloadedAtEpochMs = 1_000L,
        )

    private fun mockPrefs(autoDeleteEnabled: Boolean): AppPreferences {
        val prefs = mockk<AppPreferences>(relaxed = true)
        val sp = mockk<android.content.SharedPreferences>(relaxed = true)
        every { prefs.sharedPreferences } returns sp
        every { prefs.autoDeleteWatchedDownloads } returns
            dev.jdtech.jellyfin.settings.domain.models.Preference(
                "pref_downloads_auto_delete_watched",
                true,
            )
        every { sp.getBoolean("pref_downloads_auto_delete_watched", true) } returns autoDeleteEnabled
        return prefs
    }

    @Test
    fun `skips execution on Android TV`() = runTest {
        val db = mockk<ServerDatabaseDao>(relaxed = true)
        val downloader = mockk<Downloader>(relaxed = true)
        val workManager = mockk<WorkManager>(relaxed = true)
        val worker =
            WatchedDownloadsCleanupWorker(
                appContext = buildTvContext(),
                params = mockk<WorkerParameters>(relaxed = true),
                database = db,
                downloader = downloader,
                appPreferences = mockPrefs(true),
                workManager = workManager,
            )

        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { downloader.reconcileCompletedDownloads() }
        coVerify(exactly = 0) { db.getAllCompletedLocalSources() }
    }

    @Test
    fun `skips execution when preference is disabled`() = runTest {
        val db = mockk<ServerDatabaseDao>(relaxed = true)
        val downloader = mockk<Downloader>(relaxed = true)
        val workManager = mockk<WorkManager>(relaxed = true)
        val worker =
            WatchedDownloadsCleanupWorker(
                appContext = buildMobileContext(),
                params = mockk<WorkerParameters>(relaxed = true),
                database = db,
                downloader = downloader,
                appPreferences = mockPrefs(false),
                workManager = workManager,
            )

        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { db.getAllCompletedLocalSources() }
    }

    @Test
    fun `deletes watched download older than 7 days and keeps newer one`() = runTest {
        val db = mockk<ServerDatabaseDao>(relaxed = true)
        val downloader = mockk<Downloader>(relaxed = true)
        val workManager = mockk<WorkManager>(relaxed = true)
        val nowMs = 1_000_000_000_000L

        val oldId = UUID.randomUUID()
        val recentId = UUID.randomUUID()
        val oldSrc = sourceDto(oldId, "old-src")
        val recentSrc = sourceDto(recentId, "recent-src")

        coEvery { db.getAllCompletedLocalSources() } returns listOf(oldSrc, recentSrc)
        mockkStatic("dev.jdtech.jellyfin.models.JellyxImagesKt")
        every { any<JellyxMovieDto>().toLocalJellyxImages(any()) } returns JellyxImages()
        coEvery { db.getMovieOrNull(oldId) } returns movieDto(oldId)
        coEvery { db.getMovieOrNull(recentId) } returns movieDto(recentId)
        coEvery { db.getServerCurrentUser(serverId) } returns user
        coEvery { db.getUserData(oldId, userId) } returns
            JellyxUserDataDto(
                userId = userId,
                itemId = oldId,
                played = true,
                favorite = false,
                playbackPositionTicks = 0L,
                toBeSynced = false,
                playedAtEpochMs = nowMs - WatchedDownloadsCleanupWorker.RETENTION_MS - 1_000L,
            )
        coEvery { db.getUserDataOrCreateNew(oldId, userId) } returns
            JellyxUserDataDto(
                userId = userId,
                itemId = oldId,
                played = true,
                favorite = false,
                playbackPositionTicks = 0L,
                toBeSynced = false,
                playedAtEpochMs = nowMs - WatchedDownloadsCleanupWorker.RETENTION_MS - 1_000L,
            )
        coEvery { db.getSources(oldId) } returns listOf(oldSrc)
        coEvery { db.getUserData(recentId, userId) } returns
            JellyxUserDataDto(
                userId = userId,
                itemId = recentId,
                played = true,
                favorite = false,
                playbackPositionTicks = 0L,
                toBeSynced = false,
                playedAtEpochMs = nowMs - (6L * 24L * 60L * 60L * 1000L),
            )

        val worker =
            WatchedDownloadsCleanupWorker(
                appContext = buildMobileContext(),
                params = mockk<WorkerParameters>(relaxed = true),
                database = db,
                downloader = downloader,
                appPreferences = mockPrefs(true),
                workManager = workManager,
            )

        val summary = worker.cleanupWatchedDownloads(nowMs)
        assertEquals(1, summary.deletedCount)
        coVerify(exactly = 1) { downloader.deleteItem(match { it.id == oldId }, match { it.id == "old-src" }) }
        coVerify(exactly = 0) { downloader.deleteItem(match { it.id == recentId }, any()) }
    }

    @Test
    fun `skips unsynced items and enqueues SyncWorker`() = runTest {
        val db = mockk<ServerDatabaseDao>(relaxed = true)
        val downloader = mockk<Downloader>(relaxed = true)
        val workManager = mockk<WorkManager>(relaxed = true)
        val nowMs = 1_000_000_000_000L
        val id = UUID.randomUUID()
        val src = sourceDto(id, "unsynced-src")

        coEvery { db.getAllCompletedLocalSources() } returns listOf(src)
        coEvery { db.getMovieOrNull(id) } returns movieDto(id)
        coEvery { db.getServerCurrentUser(serverId) } returns user
        coEvery { db.getUserData(id, userId) } returns
            JellyxUserDataDto(
                userId = userId,
                itemId = id,
                played = true,
                favorite = false,
                playbackPositionTicks = 0L,
                toBeSynced = true,
                playedAtEpochMs = nowMs - WatchedDownloadsCleanupWorker.RETENTION_MS - 10_000L,
            )

        val worker =
            WatchedDownloadsCleanupWorker(
                appContext = buildMobileContext(),
                params = mockk<WorkerParameters>(relaxed = true),
                database = db,
                downloader = downloader,
                appPreferences = mockPrefs(true),
                workManager = workManager,
            )

        val summary = worker.cleanupWatchedDownloads(nowMs)
        assertEquals(0, summary.deletedCount)
        assertEquals(1, summary.skippedUnsyncedCount)
        coVerify(exactly = 0) { downloader.deleteItem(any(), any()) }
        verify(exactly = 1) {
            workManager.enqueueUniqueWork(
                SyncWorker.UNIQUE_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                any<OneTimeWorkRequest>(),
            )
        }
    }

    @Test
    fun `backfills playedAtEpochMs for legacy watched downloads without deleting immediately`() = runTest {
        val db = mockk<ServerDatabaseDao>(relaxed = true)
        val downloader = mockk<Downloader>(relaxed = true)
        val workManager = mockk<WorkManager>(relaxed = true)
        val nowMs = 1_000_000_000_000L
        val id = UUID.randomUUID()
        val src = sourceDto(id, "legacy-src")

        coEvery { db.getAllCompletedLocalSources() } returns listOf(src)
        coEvery { db.getMovieOrNull(id) } returns movieDto(id)
        coEvery { db.getServerCurrentUser(serverId) } returns user
        coEvery { db.getUserData(id, userId) } returns
            JellyxUserDataDto(
                userId = userId,
                itemId = id,
                played = true,
                favorite = false,
                playbackPositionTicks = 0L,
                toBeSynced = false,
                playedAtEpochMs = null,
            )

        val worker =
            WatchedDownloadsCleanupWorker(
                appContext = buildMobileContext(),
                params = mockk<WorkerParameters>(relaxed = true),
                database = db,
                downloader = downloader,
                appPreferences = mockPrefs(true),
                workManager = workManager,
            )

        val summary = worker.cleanupWatchedDownloads(nowMs)
        assertEquals(0, summary.deletedCount)
        assertEquals(1, summary.backfilledCount)
        coVerify(exactly = 1) { db.backfillPlayedAtIfMissing(userId, id, nowMs) }
        coVerify(exactly = 0) { downloader.deleteItem(any(), any()) }
    }

    @Test
    fun `cleans up orphan completed local source rows`() = runTest {
        val db = mockk<ServerDatabaseDao>(relaxed = true)
        val downloader = mockk<Downloader>(relaxed = true)
        val workManager = mockk<WorkManager>(relaxed = true)
        val orphanId = UUID.randomUUID()
        val tempFile = File.createTempFile("orphan_test", ".jellyx")
        val src = sourceDto(orphanId, "orphan-src", path = tempFile.absolutePath)

        coEvery { db.getAllCompletedLocalSources() } returns listOf(src)
        coEvery { db.getMovieOrNull(orphanId) } returns null
        coEvery { db.getEpisodeOrNull(orphanId) } returns null

        val worker =
            WatchedDownloadsCleanupWorker(
                appContext = buildMobileContext(),
                params = mockk<WorkerParameters>(relaxed = true),
                database = db,
                downloader = downloader,
                appPreferences = mockPrefs(true),
                workManager = workManager,
            )

        val summary = worker.cleanupWatchedDownloads(System.currentTimeMillis())
        assertEquals(1, summary.orphanSourcesDeleted)
        coVerify(exactly = 1) { db.deleteMediaStreamsBySourceId("orphan-src") }
        coVerify(exactly = 1) { db.deleteSource("orphan-src") }
        assertEquals(false, tempFile.exists())
    }
}
