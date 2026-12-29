package dev.jdtech.jellyfin.utils

import android.app.DownloadManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.StatFs
import android.text.format.Formatter
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.models.JellyxEpisode
import dev.jdtech.jellyfin.models.JellyxItem
import dev.jdtech.jellyfin.models.JellyxMovie
import dev.jdtech.jellyfin.models.JellyxSource
import dev.jdtech.jellyfin.models.JellyxSources
import dev.jdtech.jellyfin.models.JellyxTrickplayInfo
import dev.jdtech.jellyfin.models.UiText
import dev.jdtech.jellyfin.models.toJellyxEpisode
import dev.jdtech.jellyfin.models.toJellyxEpisodeDto
import dev.jdtech.jellyfin.models.toJellyxMediaStreamDto
import dev.jdtech.jellyfin.models.toJellyxMovie
import dev.jdtech.jellyfin.models.toJellyxMovieDto
import dev.jdtech.jellyfin.models.toJellyxSeasonDto
import dev.jdtech.jellyfin.models.toJellyxSegmentsDto
import dev.jdtech.jellyfin.models.toJellyxShowDto
import dev.jdtech.jellyfin.models.toJellyxSource
import dev.jdtech.jellyfin.models.toJellyxSourceDto
import dev.jdtech.jellyfin.models.toJellyxTrickplayInfoDto
import dev.jdtech.jellyfin.models.toJellyxUserDataDto
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.work.ImagesDownloaderWorker
import dev.jdtech.jellyfin.work.MediaDownloadWorker
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import timber.log.Timber

class DownloaderImpl(
    private val context: Context,
    private val database: ServerDatabaseDao,
    private val jellyfinRepository: JellyfinRepository,
    private val appPreferences: AppPreferences,
    private val workManager: WorkManager,
    private val transferRegistry: DownloadTransferRegistry,
) : Downloader {
    private val downloadIdGenerator = AtomicLong(System.currentTimeMillis())

    override suspend fun downloadItem(
        item: JellyxItem,
        sourceId: String,
        storageIndex: Int,
        forceWifiOnly: Boolean,
        isAutoDownload: Boolean,
    ): Pair<Long, UiText?> = coroutineScope {
        var insertedDownloadId: Long? = null
        var insertedSourceId: String? = null
        try {
            val itemPolicy = DownloadPolicyValidator.validateItem(item)
            if (itemPolicy is DownloadPolicyResult.Denied) {
                return@coroutineScope Pair(-1, UiText.DynamicString(itemPolicy.reason))
            }

            checkNetworkDownloadPolicy(forceWifiOnly = forceWifiOnly)?.let { deniedReason ->
                return@coroutineScope Pair(-1, UiText.DynamicString(deniedReason))
            }

            val storageDir =
                File(context.noBackupFilesDir, OFFLINE_CACHE_DIR_NAME).apply { mkdirs() }
            val policyResult = DownloadPolicyValidator.validateDeviceAndStorage(context, storageDir)
            if (policyResult is DownloadPolicyResult.Denied) {
                return@coroutineScope Pair(-1, UiText.DynamicString(policyResult.reason))
            }

            val uniqueWorkName = uniqueWorkNameFor(item.id)
            // Idempotency guard: do not delete/overwrite completed local downloads or active jobs.
            val existingSources = database.getSources(item.id)
            val existingCompleted =
                existingSources.firstOrNull { existing ->
                    !existing.path.endsWith(".download") &&
                        File(existing.path).let { it.exists() && it.length() > 0L }
                }
            if (existingCompleted != null) {
                val existingId = existingCompleted.downloadId
                return@coroutineScope if (existingId != null) {
                    Pair(existingId, null)
                } else {
                    Pair(-1, UiText.DynamicString("Este elemento ya está descargado."))
                }
            }
            val existingPending = existingSources.firstOrNull { it.path.endsWith(".download") }
            if (
                existingPending != null &&
                    (isUniqueWorkActive(uniqueWorkName) ||
                        existingPending.downloadId?.let { transferRegistry.contains(it) } == true)
            ) {
                val existingId = existingPending.downloadId
                return@coroutineScope if (existingId != null) {
                    Pair(existingId, null)
                } else {
                    Pair(-1, UiText.DynamicString("Ya hay una descarga activa para este elemento."))
                }
            }

            val allSources = jellyfinRepository.getMediaSources(item.id, true)
            val source =
                if (item is JellyxEpisode || item is JellyxMovie) {
                    DownloadPolicyValidator.select1080pSdrSourceForDownload(allSources)
                        ?: allSources.firstOrNull { it.id == sourceId }
                        ?: allSources.firstOrNull()
                } else {
                    allSources.firstOrNull { it.id == sourceId }
                        ?: DownloadPolicyValidator.select1080pSdrSourceForDownload(allSources)
                        ?: allSources.firstOrNull()
                } ?: throw IllegalStateException("No playable media source found")

            if (source.path.isBlank()) {
                return@coroutineScope Pair(-1, UiText.StringResource(CoreR.string.unknown_error))
            }

            val stats = StatFs(storageDir.path)
            val requiredBytes = DownloadPolicyValidator.requiredStorageBytes(source.size)
            if (!DownloadPolicyValidator.hasRequiredFreeStorage(stats.availableBytes, source.size)) {
                return@coroutineScope Pair(
                    -1,
                    UiText.StringResource(
                        CoreR.string.not_enough_storage,
                        Formatter.formatFileSize(context, requiredBytes),
                        Formatter.formatFileSize(context, stats.availableBytes),
                    ),
                )
            }

            val segments = jellyfinRepository.getSegments(item.id)
            val trickplayInfo =
                if (item is JellyxSources) {
                    item.trickplayInfo?.get(source.id) ?: item.trickplayInfo?.get(sourceId)
                } else {
                    null
                }

            val finalFile = File(storageDir, "${item.id}.${source.id}.jellyx")
            val pendingFile = File(storageDir, "${item.id}.${source.id}.jellyx.download")
            if (finalFile.exists() && finalFile.length() > 0L) {
                return@coroutineScope Pair(
                    existingCompleted?.downloadId ?: -1L,
                    if (existingCompleted?.downloadId != null) null
                    else UiText.DynamicString("Este elemento ya está descargado."),
                )
            }
            if (pendingFile.exists()) {
                pendingFile.delete()
            }

            val downloadId = downloadIdGenerator.incrementAndGet()
            val accessToken = jellyfinRepository.getAccessToken()?.takeIf { it.isNotBlank() }

            when (item) {
                is JellyxMovie -> {
                    database.insertMovie(
                        item.toJellyxMovieDto(
                            appPreferences.getValue(appPreferences.currentServer)
                        )
                    )
                }
                is JellyxEpisode -> {
                    val show = jellyfinRepository.getShow(item.seriesId)
                    database.insertShow(
                        show.toJellyxShowDto(
                            appPreferences.getValue(appPreferences.currentServer)
                        )
                    )
                    val season = jellyfinRepository.getSeason(item.seasonId)
                    database.insertSeason(season.toJellyxSeasonDto())
                    database.insertEpisode(
                        item.toJellyxEpisodeDto(
                            appPreferences.getValue(appPreferences.currentServer)
                        )
                    )

                    startImagesDownloader(show)
                    startImagesDownloader(season)
                }
            }

            val sourceDto =
                source.toJellyxSourceDto(
                    itemId = item.id,
                    path = pendingFile.path,
                    isAutoDownloaded = isAutoDownload,
                )
            database.insertSource(sourceDto.copy(downloadId = downloadId))
            insertedDownloadId = downloadId
            insertedSourceId = source.id

            val userId = jellyfinRepository.getUserId()
            val existingUserData = database.getUserData(item.id, userId)
            if (existingUserData == null) {
                database.insertUserData(item.toJellyxUserDataDto(userId))
            } else if (!existingUserData.toBeSynced) {
                val playedAt =
                    if (item.played) {
                        existingUserData.playedAtEpochMs ?: System.currentTimeMillis()
                    } else {
                        null
                    }
                database.insertUserData(
                    item.toJellyxUserDataDto(userId, playedAtEpochMs = playedAt)
                )
            }

            for (embeddedStream in source.mediaStreams.filter { !it.isExternal }) {
                database.insertMediaStream(
                    embeddedStream
                        .toJellyxMediaStreamDto(UUID.randomUUID(), source.id, "")
                        .copy(downloadId = null)
                )
            }

            val subIds = mutableListOf<String>()
            val subUrls = mutableListOf<String>()
            val subPendingPaths = mutableListOf<String>()
            for (mediaStream in source.mediaStreams.filter { it.isExternal }) {
                val streamUrl = mediaStream.path?.takeIf { it.isNotBlank() } ?: continue
                val subId = UUID.randomUUID()
                val ext =
                    when (mediaStream.codec.lowercase()) {
                        "subrip", "srt" -> "srt"
                        "webvtt", "vtt" -> "vtt"
                        "ass" -> "ass"
                        "ssa" -> "ssa"
                        else -> "jellyx"
                    }
                val subPendingFile =
                    File(storageDir, "${item.id}.${source.id}.$subId.$ext.download")
                database.insertMediaStream(
                    mediaStream
                        .toJellyxMediaStreamDto(subId, source.id, subPendingFile.path)
                        .copy(downloadId = downloadId)
                )
                subIds.add(subId.toString())
                subUrls.add(streamUrl)
                subPendingPaths.add(subPendingFile.path)
            }

            segments.forEach { database.insertSegment(it.toJellyxSegmentsDto(item.id)) }
            if (trickplayInfo != null) {
                downloadTrickplayData(item.id, source.id, trickplayInfo)
            }
            startImagesDownloader(item)

            transferRegistry.put(
                downloadId = downloadId,
                uniqueWorkName = uniqueWorkName,
                status = DownloadManager.STATUS_PENDING,
                progress = 0,
            )

            val allowMetered = appPreferences.getValue(appPreferences.downloadOverMobileData)
            val allowRoaming = appPreferences.getValue(appPreferences.downloadWhenRoaming)
            val networkType =
                DownloadPolicyValidator.resolveNetworkType(
                    allowMetered = allowMetered,
                    allowRoaming = allowRoaming,
                    forceWifiOnly = forceWifiOnly,
                )
            val constraints = Constraints.Builder().setRequiredNetworkType(networkType).build()

            val request =
                OneTimeWorkRequestBuilder<MediaDownloadWorker>()
                    .setConstraints(constraints)
                    .setInputData(
                        workDataOf(
                            MediaDownloadWorker.KEY_ITEM_ID to item.id.toString(),
                            MediaDownloadWorker.KEY_ITEM_TITLE to item.name,
                            MediaDownloadWorker.KEY_SOURCE_ID to source.id,
                            MediaDownloadWorker.KEY_SOURCE_URL to source.path,
                            MediaDownloadWorker.KEY_EXPECTED_BYTES to source.size,
                            MediaDownloadWorker.KEY_PENDING_PATH to pendingFile.path,
                            MediaDownloadWorker.KEY_FINAL_PATH to finalFile.path,
                            MediaDownloadWorker.KEY_DOWNLOAD_ID to downloadId,
                            MediaDownloadWorker.KEY_ACCESS_TOKEN to accessToken,
                            MediaDownloadWorker.KEY_UNIQUE_WORK_NAME to uniqueWorkName,
                            MediaDownloadWorker.KEY_SUB_IDS to subIds.toTypedArray(),
                            MediaDownloadWorker.KEY_SUB_URLS to subUrls.toTypedArray(),
                            MediaDownloadWorker.KEY_SUB_PENDING_PATHS to subPendingPaths.toTypedArray(),
                        )
                    )
                    .build()

            workManager.enqueueUniqueWork(uniqueWorkName, ExistingWorkPolicy.REPLACE, request)

            return@coroutineScope Pair(downloadId, null)
        } catch (e: Exception) {
            if (insertedDownloadId != null && insertedSourceId != null) {
                try {
                    transferRegistry.remove(insertedDownloadId)
                    database.deleteMediaStreamsBySourceId(insertedSourceId)
                    database.deleteSource(insertedSourceId)
                } catch (_: Exception) {}
            }
            Timber.e(e)
            return@coroutineScope Pair(
                -1,
                if (e.message != null) UiText.DynamicString(e.message!!)
                else UiText.StringResource(CoreR.string.unknown_error),
            )
        }
    }

    override suspend fun cancelDownload(item: JellyxItem, downloadId: Long) {
        val transfer = transferRegistry.remove(downloadId)
        workManager.cancelUniqueWork(transfer?.uniqueWorkName ?: uniqueWorkNameFor(item.id))
        val source =
            database.getSourceByDownloadId(downloadId)?.toJellyxSource(database) ?: return
        deleteItem(item, source)
    }

    override suspend fun deleteItem(item: JellyxItem, source: JellyxSource) {
        source.downloadId?.let { id ->
            val transfer = transferRegistry.remove(id)
            workManager.cancelUniqueWork(transfer?.uniqueWorkName ?: uniqueWorkNameFor(item.id))
        }
        when (item) {
            is JellyxMovie -> {
                database.deleteMovie(item.id)
            }
            is JellyxEpisode -> {
                database.deleteEpisode(item.id)
                val remainingEpisodes = database.getEpisodesBySeasonId(item.seasonId)
                if (remainingEpisodes.isEmpty()) {
                    database.deleteSeason(item.seasonId)
                    deleteUserDataIfSynced(item.seasonId)
                    File(context.filesDir, "trickplay/${item.seasonId}").deleteRecursively()
                    File(context.filesDir, "images/${item.seasonId}").deleteRecursively()
                    val remainingSeasons = database.getSeasonsByShowId(item.seriesId)
                    if (remainingSeasons.isEmpty()) {
                        database.deleteShow(item.seriesId)
                        deleteUserDataIfSynced(item.seriesId)
                        File(context.filesDir, "trickplay/${item.seriesId}").deleteRecursively()
                        File(context.filesDir, "images/${item.seriesId}").deleteRecursively()
                    }
                }
            }
        }

        database.deleteSource(source.id)
        File(source.path).delete()
        if (source.path.endsWith(".download")) {
            File(source.path.removeSuffix(".download")).delete()
        }

        val mediaStreams = database.getMediaStreamsBySourceId(source.id)
        for (mediaStream in mediaStreams) {
            if (mediaStream.isExternal && mediaStream.path.isNotBlank()) {
                File(mediaStream.path).delete()
            }
        }
        database.deleteMediaStreamsBySourceId(source.id)

        deleteUserDataIfSynced(item.id)

        File(context.filesDir, "trickplay/${item.id}").deleteRecursively()
        File(context.filesDir, "images/${item.id}").deleteRecursively()
    }

    private suspend fun deleteUserDataIfSynced(itemId: UUID) {
        val userId =
            runCatching { jellyfinRepository.getUserId() }.getOrNull()
                ?: appPreferences.getValue(appPreferences.currentServer)?.let { serverId ->
                    database.getServerCurrentUser(serverId)?.id
                }
        if (userId == null) {
            return
        }
        if (database.getUserData(itemId, userId)?.toBeSynced == true) {
            return
        }
        database.deleteUserData(itemId)
    }

    override suspend fun getProgress(downloadId: Long?): Pair<Int, Int> {
        if (downloadId == null) {
            return Pair(-1, -1)
        }
        transferRegistry.get(downloadId)?.let { transfer ->
            return Pair(transfer.status, transfer.progress)
        }
        val source = database.getSourceByDownloadId(downloadId)
        if (
            source != null &&
                !source.path.endsWith(".download") &&
                File(source.path).let { it.exists() && it.length() > 0L }
        ) {
            return Pair(DownloadManager.STATUS_SUCCESSFUL, 100)
        }
        if (source != null) {
            val isWorkActive = isUniqueWorkActive(uniqueWorkNameFor(source.itemId))
            if (isWorkActive) {
                return Pair(DownloadManager.STATUS_RUNNING, 0)
            }
        }
        return Pair(DownloadManager.STATUS_FAILED, 0)
    }

    override suspend fun reconcileCompletedDownloads() =
        withContext(Dispatchers.IO) {
            for (source in database.getPendingDownloadSources()) {
                if (source.downloadId != null && transferRegistry.contains(source.downloadId!!)) {
                    continue
                }
                if (isUniqueWorkActive(uniqueWorkNameFor(source.itemId))) {
                    continue
                }
                runCatching {
                    val pendingFile = File(source.path)
                    val finalPath = source.path.removeSuffix(".download")
                    val finalFile = File(finalPath)
                    if (finalFile.exists() && finalFile.length() > 0L) {
                        pendingFile.delete()
                        database.setSourcePath(source.id, finalPath)
                        if (source.downloadedAtEpochMs == null) {
                            database.setSourceDownloadedAt(
                                source.id,
                                finalFile.lastModified().takeIf { it > 0L }
                                    ?: System.currentTimeMillis(),
                            )
                        }
                    } else {
                        pendingFile.delete()
                        val userId = jellyfinRepository.getUserId()
                        val movie =
                            database.getMovieOrNull(source.itemId)?.toJellyxMovie(database, userId)
                        val episode =
                            if (movie == null) {
                                database
                                    .getEpisodeOrNull(source.itemId)
                                    ?.toJellyxEpisode(database, userId)
                            } else {
                                null
                            }
                        val item = movie ?: episode
                        if (item != null) {
                            deleteItem(item, source.toJellyxSource(database))
                        } else {
                            database.deleteSource(source.id)
                            database.deleteMediaStreamsBySourceId(source.id)
                        }
                    }
                }
            }
            for (mediaStream in database.getPendingDownloadMediaStreams()) {
                if (
                    mediaStream.downloadId != null &&
                        transferRegistry.contains(mediaStream.downloadId!!)
                ) {
                    continue
                }
                val ownerSource =
                    mediaStream.downloadId?.let { database.getSourceByDownloadId(it) }
                        ?: database.getPendingDownloadSources().firstOrNull {
                            it.id == mediaStream.sourceId
                        }
                if (ownerSource != null && isUniqueWorkActive(uniqueWorkNameFor(ownerSource.itemId))) {
                    continue
                }
                runCatching {
                    val pendingFile = File(mediaStream.path)
                    val finalPath = mediaStream.path.removeSuffix(".download")
                    val finalFile = File(finalPath)
                    if (finalFile.exists() && finalFile.length() > 0L) {
                        pendingFile.delete()
                        database.setMediaStreamPath(mediaStream.id, finalPath)
                    } else {
                        pendingFile.delete()
                        database.deleteMediaStream(mediaStream.id)
                    }
                }
            }
            sweepOrphanOfflineCacheFiles()
        }

    private suspend fun sweepOrphanOfflineCacheFiles() {
        runCatching {
            val storageDir = File(context.noBackupFilesDir, OFFLINE_CACHE_DIR_NAME)
            if (!storageDir.exists() || !storageDir.isDirectory) return
            val trackedPaths = mutableSetOf<String>()
            val allSources =
                database.getAllCompletedLocalSources() + database.getPendingDownloadSources()
            for (src in allSources) {
                if (src.path.isNotBlank()) {
                    trackedPaths.add(File(src.path).absolutePath)
                    if (src.path.endsWith(".download")) {
                        trackedPaths.add(File(src.path.removeSuffix(".download")).absolutePath)
                    }
                }
                for (ms in database.getMediaStreamsBySourceId(src.id)) {
                    if (ms.path.isNotBlank()) {
                        trackedPaths.add(File(ms.path).absolutePath)
                        if (ms.path.endsWith(".download")) {
                            trackedPaths.add(File(ms.path.removeSuffix(".download")).absolutePath)
                        }
                    }
                }
            }
            for (ms in database.getPendingDownloadMediaStreams()) {
                if (ms.path.isNotBlank()) {
                    trackedPaths.add(File(ms.path).absolutePath)
                    if (ms.path.endsWith(".download")) {
                        trackedPaths.add(File(ms.path.removeSuffix(".download")).absolutePath)
                    }
                }
            }
            val nowMs = System.currentTimeMillis()
            storageDir.listFiles().orEmpty().forEach { file ->
                if (
                    file.isFile &&
                        file.absolutePath !in trackedPaths &&
                        nowMs - file.lastModified() > ORPHAN_FILE_MIN_AGE_MS
                ) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    private fun isUniqueWorkActive(uniqueWorkName: String): Boolean {
        return runCatching {
                val infos = workManager.getWorkInfosForUniqueWork(uniqueWorkName).get()
                infos.any {
                    it.state == WorkInfo.State.ENQUEUED ||
                        it.state == WorkInfo.State.RUNNING ||
                        it.state == WorkInfo.State.BLOCKED
                }
            }
            .getOrDefault(false)
    }

    private fun checkNetworkDownloadPolicy(forceWifiOnly: Boolean = false): String? {
        val allowMetered = appPreferences.getValue(appPreferences.downloadOverMobileData)
        val allowRoaming = appPreferences.getValue(appPreferences.downloadWhenRoaming)
        if (!forceWifiOnly && allowMetered && allowRoaming) return null

        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = cm.activeNetwork ?: return "Sin conexión de red disponible."
        val caps = cm.getNetworkCapabilities(network)

        if (forceWifiOnly && cm.isActiveNetworkMetered) {
            return "La autodescarga requiere conexión Wi-Fi."
        }
        if (!allowMetered && cm.isActiveNetworkMetered) {
            return "La descarga por datos móviles está desactivada en ajustes."
        }
        if (
            !allowRoaming &&
                caps != null &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
        ) {
            return "La descarga en roaming está desactivada en ajustes."
        }
        return null
    }

    private suspend fun downloadTrickplayData(
        itemId: UUID,
        sourceId: String,
        trickplayInfo: JellyxTrickplayInfo,
    ) {
        val maxIndex =
            ceil(
                    trickplayInfo.thumbnailCount
                        .toDouble()
                        .div(trickplayInfo.tileWidth * trickplayInfo.tileHeight)
                )
                .toInt()
        val byteArrays = mutableListOf<ByteArray>()
        for (i in 0..maxIndex) {
            jellyfinRepository.getTrickplayData(itemId, trickplayInfo.width, i)?.let { byteArray ->
                byteArrays.add(byteArray)
            }
        }
        saveTrickplayData(itemId, sourceId, trickplayInfo, byteArrays)
    }

    private suspend fun saveTrickplayData(
        itemId: UUID,
        sourceId: String,
        trickplayInfo: JellyxTrickplayInfo,
        byteArrays: List<ByteArray>,
    ) {
        val basePath = "trickplay/$itemId/$sourceId"
        database.insertTrickplayInfo(trickplayInfo.toJellyxTrickplayInfoDto(sourceId))
        File(context.filesDir, basePath).mkdirs()
        for ((i, byteArray) in byteArrays.withIndex()) {
            val file = File(context.filesDir, "$basePath/$i")
            file.writeBytes(byteArray)
        }
    }

    private fun startImagesDownloader(item: JellyxItem) {
        val downloadImagesRequest =
            OneTimeWorkRequestBuilder<ImagesDownloaderWorker>()
                .setInputData(workDataOf(ImagesDownloaderWorker.KEY_ITEM_ID to item.id.toString()))
                .build()

        workManager.enqueue(downloadImagesRequest)
    }

    private fun uniqueWorkNameFor(itemId: UUID): String = "jellyx_dl_$itemId"

    companion object {
        private const val OFFLINE_CACHE_DIR_NAME = "offline_cache"
        private const val ORPHAN_FILE_MIN_AGE_MS = 60_000L
    }
}
