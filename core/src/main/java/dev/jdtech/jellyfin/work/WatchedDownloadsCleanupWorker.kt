package dev.jdtech.jellyfin.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.models.toJellyxEpisode
import dev.jdtech.jellyfin.models.toJellyxMovie
import dev.jdtech.jellyfin.models.toJellyxSource
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.utils.DownloadPolicyValidator
import dev.jdtech.jellyfin.utils.Downloader
import java.io.File
import java.util.concurrent.TimeUnit
import timber.log.Timber

@HiltWorker
class WatchedDownloadsCleanupWorker
@AssistedInject
constructor(
    @Assisted private val appContext: Context,
    @Assisted params: WorkerParameters,
    private val database: ServerDatabaseDao,
    private val downloader: Downloader,
    private val appPreferences: AppPreferences,
    private val workManager: WorkManager,
) : CoroutineWorker(appContext, params) {

    data class CleanupSummary(
        val deletedCount: Int = 0,
        val backfilledCount: Int = 0,
        val skippedUnsyncedCount: Int = 0,
        val orphanSourcesDeleted: Int = 0,
    )

    override suspend fun doWork(): Result {
        if (DownloadPolicyValidator.isTelevisionDevice(appContext)) {
            return Result.success()
        }
        if (!appPreferences.getValue(appPreferences.autoDeleteWatchedDownloads)) {
            return Result.success()
        }
        return runCatching {
                val summary = cleanupWatchedDownloads(System.currentTimeMillis())
                Timber.d(
                    "WatchedDownloadsCleanupWorker finished: deleted=%d backfilled=%d unsynced=%d orphans=%d",
                    summary.deletedCount,
                    summary.backfilledCount,
                    summary.skippedUnsyncedCount,
                    summary.orphanSourcesDeleted,
                )
                Result.success()
            }
            .getOrElse { error ->
                Timber.w(error, "WatchedDownloadsCleanupWorker failed")
                Result.retry()
            }
    }

    internal suspend fun cleanupWatchedDownloads(nowMs: Long): CleanupSummary {
        runCatching { downloader.reconcileCompletedDownloads() }

        var deletedCount = 0
        var backfilledCount = 0
        var skippedUnsyncedCount = 0
        var orphanSourcesDeleted = 0
        var enqueuedSync = false

        val completedSources = database.getAllCompletedLocalSources()
        for (source in completedSources) {
            val movie = database.getMovieOrNull(source.itemId)
            val episode = if (movie == null) database.getEpisodeOrNull(source.itemId) else null
            if (movie == null && episode == null) {
                runCatching {
                    File(source.path).delete()
                    database.getMediaStreamsBySourceId(source.id).forEach { ms ->
                        if (ms.isExternal && ms.path.isNotBlank()) {
                            File(ms.path).delete()
                        }
                    }
                    database.deleteMediaStreamsBySourceId(source.id)
                    database.deleteSource(source.id)
                }
                orphanSourcesDeleted++
                continue
            }

            val serverId = movie?.serverId ?: episode?.serverId
            val userId = serverId?.let { database.getServerCurrentUser(it)?.id } ?: continue
            val userData = database.getUserData(source.itemId, userId) ?: continue

            if (userData.toBeSynced) {
                if (!enqueuedSync) {
                    enqueuedSync = true
                    SyncWorker.enqueue(workManager)
                }
                skippedUnsyncedCount++
                continue
            }

            if (!userData.played) {
                continue
            }

            val playedAt = userData.playedAtEpochMs
            if (playedAt == null) {
                database.backfillPlayedAtIfMissing(userId, source.itemId, nowMs)
                backfilledCount++
                continue
            }

            if (nowMs - playedAt >= RETENTION_MS) {
                val item =
                    movie?.toJellyxMovie(database, userId)
                        ?: episode?.toJellyxEpisode(database, userId)
                        ?: continue
                downloader.deleteItem(item, source.toJellyxSource(database))
                deletedCount++
            }
        }

        return CleanupSummary(
            deletedCount = deletedCount,
            backfilledCount = backfilledCount,
            skippedUnsyncedCount = skippedUnsyncedCount,
            orphanSourcesDeleted = orphanSourcesDeleted,
        )
    }

    companion object {
        const val UNIQUE_WORK_NAME = "jellyx_watched_downloads_cleanup_12h"
        const val RETENTION_DAYS = 7L
        const val RETENTION_MS = RETENTION_DAYS * 24L * 60L * 60L * 1000L

        fun schedulePeriodicCleanup(workManager: WorkManager) {
            val request =
                PeriodicWorkRequestBuilder<WatchedDownloadsCleanupWorker>(12, TimeUnit.HOURS)
                    .build()

            workManager.enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
