package dev.jdtech.jellyfin.utils

import android.content.Context
import android.net.ConnectivityManager
import android.os.StatFs
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.download.NextEpisodeAutoDownloader
import dev.jdtech.jellyfin.models.JellyxEpisode
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import timber.log.Timber

class NextEpisodeAutoDownloaderImpl(
    private val context: Context,
    private val repository: JellyfinRepository,
    private val database: ServerDatabaseDao,
    private val downloader: Downloader,
    private val appPreferences: AppPreferences,
    private val storageDirProvider: () -> File = {
        File(context.noBackupFilesDir, OFFLINE_CACHE_DIR_NAME)
    },
    private val availableBytesProvider: ((File) -> Long)? = null,
    private val isNetworkAvailableProvider: ((wifiOnly: Boolean) -> Boolean)? = null,
) : NextEpisodeAutoDownloader {

    private val triggeredForEpisodes = ConcurrentHashMap.newKeySet<UUID>()
    private val triggeredNextEpisodeIds = ConcurrentHashMap.newKeySet<UUID>()
    private val inFlightEpisodes = ConcurrentHashMap.newKeySet<UUID>()

    override suspend fun onEpisodePlaybackProgress(
        episodeId: UUID,
        seriesId: UUID,
        seasonId: UUID,
        currentSeasonNumber: Int,
        currentEpisodeNumber: Int,
        positionMs: Long,
        durationMs: Long,
    ) {
        if (DownloadPolicyValidator.isTelevisionDevice(context)) return
        if (!appPreferences.getValue(appPreferences.autoDownloadNextEpisode)) return
        if (appPreferences.getValue(appPreferences.offlineMode)) return
        if (durationMs <= 0L) return

        val triggerMinutes =
            appPreferences
                .getValue(appPreferences.autoDownloadTriggerMinutes)
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
                ?: DEFAULT_TRIGGER_MINUTES
        val remainingMs = durationMs - positionMs
        if (remainingMs > triggerMinutes * 60_000L) return

        if (episodeId in triggeredForEpisodes) return

        val wifiOnly = appPreferences.getValue(appPreferences.autoDownloadWifiOnly)
        if (!isNetworkAllowed(wifiOnly)) return

        if (!inFlightEpisodes.add(episodeId)) return
        try {
            val nextEpisode =
                resolveNextEpisode(
                    seriesId = seriesId,
                    seasonId = seasonId,
                    currentSeasonNumber = currentSeasonNumber,
                    currentEpisodeNumber = currentEpisodeNumber,
                )
            if (nextEpisode == null) {
                triggeredForEpisodes.add(episodeId)
                return
            }

            if (nextEpisode.id in triggeredNextEpisodeIds) {
                triggeredForEpisodes.add(episodeId)
                return
            }

            val existingSources = database.getSources(nextEpisode.id)
            val alreadyDownloadedOrPending =
                existingSources.any { source ->
                    source.path.endsWith(".download") ||
                        File(source.path).let { it.exists() && it.length() > 0L }
                }
            if (alreadyDownloadedOrPending) {
                triggeredForEpisodes.add(episodeId)
                return
            }

            if (DownloadPolicyValidator.validateItem(nextEpisode) is DownloadPolicyResult.Denied) {
                triggeredForEpisodes.add(episodeId)
                return
            }

            val allSources = repository.getMediaSources(nextEpisode.id, true)
            val selectedSource =
                DownloadPolicyValidator.select1080pSdrSourceForDownload(allSources) ?: return

            val storageDir = storageDirProvider().apply { mkdirs() }
            val availableBytesOverride = availableBytesProvider?.invoke(storageDir)
            if (
                DownloadPolicyValidator.validateDeviceAndStorage(
                    context = context,
                    storageDir = storageDir,
                    availableBytesOverride = availableBytesOverride,
                ) is DownloadPolicyResult.Denied
            ) {
                return
            }

            val availableBytes = availableBytesOverride ?: StatFs(storageDir.path).availableBytes
            if (!DownloadPolicyValidator.hasRequiredFreeStorage(availableBytes, selectedSource.size)) {
                return
            }

            triggeredForEpisodes.add(episodeId)
            triggeredNextEpisodeIds.add(nextEpisode.id)
            val (downloadId, _) =
                downloader.downloadItem(
                    item = nextEpisode,
                    sourceId = selectedSource.id,
                    forceWifiOnly = wifiOnly,
                    isAutoDownload = true,
                )
            if (downloadId == -1L) {
                triggeredNextEpisodeIds.remove(nextEpisode.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "NextEpisodeAutoDownloader failed for episode %s", episodeId)
        } finally {
            inFlightEpisodes.remove(episodeId)
        }
    }

    private suspend fun resolveNextEpisode(
        seriesId: UUID,
        seasonId: UUID,
        currentSeasonNumber: Int,
        currentEpisodeNumber: Int,
    ): JellyxEpisode? {
        val seasonEpisodes =
            repository
                .getEpisodes(seriesId = seriesId, seasonId = seasonId)
                .filter { !it.missing }
                .sortedBy { it.indexNumber }
        val sameSeasonNext = seasonEpisodes.firstOrNull { it.indexNumber > currentEpisodeNumber }
        if (sameSeasonNext != null) {
            return sameSeasonNext
        }

        // Ignore Specials (S0) when rolling over between seasons.
        if (currentSeasonNumber <= 0) return null

        val nextSeasons =
            repository
                .getSeasons(seriesId = seriesId)
                .filter { season -> season.indexNumber > 0 && season.indexNumber > currentSeasonNumber }
                .sortedBy { it.indexNumber }

        for (season in nextSeasons) {
            val candidates =
                repository
                    .getEpisodes(seriesId = seriesId, seasonId = season.id)
                    .filter { !it.missing }
                    .sortedBy { it.indexNumber }
            if (candidates.isNotEmpty()) {
                return candidates.first()
            }
        }

        return null
    }

    private fun isNetworkAllowed(wifiOnly: Boolean): Boolean {
        isNetworkAvailableProvider?.let { return it(wifiOnly) }
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        if (cm.activeNetwork == null) return false
        if (wifiOnly && cm.isActiveNetworkMetered) return false
        return true
    }

    companion object {
        private const val OFFLINE_CACHE_DIR_NAME = "offline_cache"
        private const val DEFAULT_TRIGGER_MINUTES = 5L
    }
}
