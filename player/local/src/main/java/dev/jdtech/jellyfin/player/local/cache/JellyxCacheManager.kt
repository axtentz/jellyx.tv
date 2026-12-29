package dev.jdtech.jellyfin.player.local.cache

import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.AesCipherDataSink
import androidx.media3.datasource.AesCipherDataSource
import androidx.media3.datasource.DataSink
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.jdtech.jellyfin.cache.MediaCacheEvictionBus
import dev.jdtech.jellyfin.cache.MediaCacheEvictionListener
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

@UnstableApi
@Singleton
class JellyxCacheManager
@Inject
constructor(
    @ApplicationContext private val context: Context,
    cacheEvictionBus: MediaCacheEvictionBus,
) {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheLock = Any()
    private val secretKey: ByteArray by lazy { loadOrCreateSecretKey(context) }

    val isTelevisionDevice: Boolean by lazy {
        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val isTvMode = uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        val hasLeanback =
            context.packageManager?.hasSystemFeature(PackageManager.FEATURE_LEANBACK) == true
        isTvMode || hasLeanback
    }

    private val activityManager: ActivityManager? by lazy {
        context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    }

    private val isLowRamDevice: Boolean by lazy {
        activityManager?.isLowRamDevice == true
    }

    private val totalRamMb: Long by lazy {
        val am = activityManager ?: return@lazy 0L
        val memoryInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memoryInfo)
        if (memoryInfo.totalMem > 0L) memoryInfo.totalMem / (1024L * 1024L) else 0L
    }

    private val maxCacheBytes: Long by lazy {
        if (isTelevisionDevice) TV_MAX_CACHE_BYTES else MOBILE_MAX_CACHE_BYTES
    }

    private val lastItemMarkerFile: File
        get() = File(context.cacheDir, LAST_ITEM_MARKER_FILE)

    @Volatile private var simpleCacheInstance: SimpleCache? = null

    internal var simpleCacheFactory: (File) -> SimpleCache = { cacheDir ->
        val evictor = LeastRecentlyUsedCacheEvictor(maxCacheBytes)
        val dbProvider = StandaloneDatabaseProvider(context)
        SimpleCache(cacheDir, evictor, dbProvider, secretKey, true, true)
    }

    val simpleCache: SimpleCache
        get() =
            simpleCacheInstance
                ?: synchronized(cacheLock) {
                    simpleCacheInstance ?: createSimpleCacheLocked()
                }

    private fun createSimpleCacheLocked(): SimpleCache {
        val cacheDir = File(context.cacheDir, SESSION_CACHE_DIR_NAME).apply { mkdirs() }
        return simpleCacheFactory(cacheDir).also {
            simpleCacheInstance = it
        }
    }

    private fun getOrCreateSimpleCacheSafely(): SimpleCache? {
        simpleCacheInstance?.let { return it }
        return synchronized(cacheLock) {
            simpleCacheInstance?.let { return it }
            runCatching { createSimpleCacheLocked() }
                .recoverCatching { firstError ->
                    Timber.w(firstError, "Failed to open SimpleCache; purging and retrying once")
                    File(context.cacheDir, SESSION_CACHE_DIR_NAME).deleteRecursively()
                    createSimpleCacheLocked()
                }
                .onFailure { secondError ->
                    Timber.e(secondError, "SimpleCache unavailable; falling back to direct streaming")
                }
                .getOrNull()
        }
    }

    fun shouldUseDiskCache(): Boolean {
        val isLowRamTv =
            isTelevisionDevice && (isLowRamDevice || (totalRamMb > 0L && totalRamMb <= LOW_RAM_THRESHOLD_MB))
        if (isLowRamTv) return false
        val usableSpace = runCatching { context.cacheDir.usableSpace }.getOrDefault(0L)
        if (usableSpace in 1L until MIN_FREE_SPACE_BYTES) return false
        return true
    }

    private val evictionListener = MediaCacheEvictionListener { itemId -> evictItem(itemId) }

    init {
        cacheEvictionBus.registerListener(evictionListener)
        ioScope.launch { deleteLegacyCacheDir() }
    }

    fun buildCacheDataSourceFactory(upstreamFactory: DataSource.Factory): DataSource.Factory {
        val rangeBypassedUrls = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        return DataSource.Factory {
            LiveTvBypassDataSource(
                directSource = upstreamFactory.createDataSource(),
                rangeBypassedUrls = rangeBypassedUrls,
                cachedSourceFactory = {
                    val activeCache =
                        if (shouldUseDiskCache()) getOrCreateSimpleCacheSafely() else null
                    if (activeCache == null) {
                        null
                    } else {
                        val cacheReadFactory = DataSource.Factory {
                            AesCipherDataSource(secretKey, FileDataSource())
                        }
                        val cacheWriteFactory = DataSink.Factory {
                            AesCipherDataSink(
                                secretKey,
                                CacheDataSink(activeCache, CacheDataSink.DEFAULT_FRAGMENT_SIZE),
                                ByteArray(SCRATCH_BUFFER_SIZE_BYTES),
                            )
                        }
                        CacheDataSource.Factory()
                            .setCache(activeCache)
                            .setUpstreamDataSourceFactory(upstreamFactory)
                            .setCacheReadDataSourceFactory(cacheReadFactory)
                            .setCacheWriteDataSinkFactory(cacheWriteFactory)
                            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                            .createDataSource()
                    }
                },
            )
        }
    }

    fun evictItem(itemId: UUID) {
        ioScope.launch { evictItemSync(itemId) }
    }

    private fun matchesItemId(key: String, itemId: UUID): Boolean {
        val hyphenated = itemId.toString()
        val compact = hyphenated.replace("-", "")
        return key.contains(hyphenated, ignoreCase = true) ||
            key.contains(compact, ignoreCase = true)
    }

    suspend fun evictItemSync(itemId: UUID) =
        withContext(Dispatchers.IO) {
            synchronized(cacheLock) {
                try {
                    val activeCache = simpleCacheInstance ?: return@withContext
                    val matchingKeys =
                        activeCache.keys.filter { key -> matchesItemId(key, itemId) }
                    matchingKeys.forEach { key -> activeCache.removeResource(key) }
                    if (matchingKeys.isNotEmpty()) {
                        Timber.d("Evicted %d cached keys for item %s", matchingKeys.size, itemId)
                    }
                } catch (e: Exception) {
                    Timber.w(e, "Failed to evict cached media for %s", itemId)
                }
            }
        }

    suspend fun prepareForPlayback(
        itemId: UUID?,
        @Suppress("UNUSED_PARAMETER") clearMpvCache: Boolean = true,
    ) =
        withContext(Dispatchers.IO) {
            synchronized(cacheLock) {
                val previousItemId = readLastCachedItemId()
                if (itemId != null && itemId == previousItemId) {
                    Timber.d("Reusing existing playback cache for item %s", itemId)
                    return@withContext
                }

                runCatching {
                    val activeCache = simpleCacheInstance
                    if (activeCache != null) {
                        val keysToRemove =
                            activeCache.keys.filter { key ->
                                itemId == null || !matchesItemId(key, itemId)
                            }
                        keysToRemove.forEach { key -> runCatching { activeCache.removeResource(key) } }
                        if (keysToRemove.isNotEmpty()) {
                            Timber.d(
                                "Purged %d stale cache entries (previous=%s, current=%s)",
                                keysToRemove.size,
                                previousItemId,
                                itemId,
                            )
                        }
                    } else {
                        File(context.cacheDir, SESSION_CACHE_DIR_NAME).deleteRecursively()
                    }
                }.onFailure { Timber.w(it, "Failed to purge stale playback cache") }

                writeLastCachedItemId(itemId)
                deleteLegacyCacheDir()
            }
        }

    fun clearSessionCache(includeMpvCache: Boolean = true) {
        ioScope.launch {
            synchronized(cacheLock) {
                runCatching {
                    val activeCache = simpleCacheInstance
                    if (activeCache != null) {
                        val keys = activeCache.keys.toList()
                        keys.forEach { key -> runCatching { activeCache.removeResource(key) } }
                        if (keys.isNotEmpty()) {
                            Timber.d("Cleared %d session media cache entries", keys.size)
                        }
                    } else {
                        File(context.cacheDir, SESSION_CACHE_DIR_NAME).deleteRecursively()
                    }
                }.onFailure { Timber.w(it, "Failed to clear session media cache") }

                if (includeMpvCache) {
                    runCatching { File(context.cacheDir, MPV_CACHE_DIR_NAME).deleteRecursively() }
                }
                writeLastCachedItemId(null)
                deleteLegacyCacheDir()
            }
        }
    }

    private fun readLastCachedItemId(): UUID? {
        return runCatching {
            val file = lastItemMarkerFile
            if (!file.exists()) return null
            val raw = file.readText().trim()
            if (raw.isEmpty()) null else UUID.fromString(raw)
        }.getOrNull()
    }

    private fun writeLastCachedItemId(itemId: UUID?) {
        runCatching {
            val file = lastItemMarkerFile
            if (itemId == null) {
                file.delete()
            } else {
                file.parentFile?.mkdirs()
                file.writeText(itemId.toString())
            }
        }.onFailure { Timber.w(it, "Failed to persist last cached item marker") }
    }

    private fun deleteLegacyCacheDir() {
        runCatching {
            val legacyDir = File(context.noBackupFilesDir, LEGACY_CACHE_DIR_NAME)
            if (legacyDir.exists()) {
                legacyDir.deleteRecursively()
                Timber.d("Removed legacy media cache directory: %s", legacyDir.absolutePath)
            }
        }.onFailure { Timber.w(it, "Failed to remove legacy media cache directory") }
    }

    private fun loadOrCreateSecretKey(context: Context): ByteArray {
        val keyFile = File(context.noBackupFilesDir, KEY_FILE_NAME)
        if (keyFile.exists()) {
            val bytes = keyFile.readBytes()
            if (bytes.size == AES_KEY_BYTES) return bytes
        }
        val key = ByteArray(AES_KEY_BYTES)
        SecureRandom().nextBytes(key)
        keyFile.parentFile?.mkdirs()
        keyFile.writeBytes(key)
        return key
    }

    private class LiveTvBypassDataSource(
        private val directSource: DataSource,
        private val rangeBypassedUrls: MutableSet<String> = mutableSetOf(),
        private val cachedSourceFactory: () -> DataSource?,
    ) : DataSource {
        private var activeSource: DataSource? = null
        private var cachedSource: DataSource? = null
        private var cachedSourceResolved: Boolean = false
        private val transferListeners = mutableListOf<TransferListener>()

        override fun addTransferListener(transferListener: TransferListener) {
            transferListeners.add(transferListener)
            directSource.addTransferListener(transferListener)
            cachedSource?.addTransferListener(transferListener)
        }

        private fun getOrCreateCachedSource(): DataSource? {
            if (!cachedSourceResolved) {
                cachedSourceResolved = true
                cachedSource =
                    cachedSourceFactory()?.also { created ->
                        transferListeners.forEach { listener ->
                            created.addTransferListener(listener)
                        }
                    }
            }
            return cachedSource
        }

        override fun open(dataSpec: DataSpec): Long {
            val rawUrl = dataSpec.uri.toString()
            val url = rawUrl.lowercase()
            val isLiveStream =
                url.contains(".m3u8") ||
                    url.contains(".ts") ||
                    url.contains("/livetv/") ||
                    url.contains("livestreamid=") ||
                    url.contains(":34400") ||
                    url.contains(":8888") ||
                    url.contains(":9002") ||
                    url.contains(":9999")
            val scheme = dataSpec.uri.scheme?.lowercase()
            val isLocalFile =
                scheme == null || scheme == "file" || scheme == "content" || url.startsWith("/")
            val bypassForRangeError = rawUrl in rangeBypassedUrls
            val chosen =
                if (isLiveStream || isLocalFile || bypassForRangeError) {
                    directSource
                } else {
                    getOrCreateCachedSource() ?: directSource
                }
            activeSource = chosen
            return try {
                chosen.open(dataSpec)
            } catch (e: IOException) {
                if (chosen !== directSource && isReadPositionOutOfRange(e)) {
                    Timber.w(
                        e,
                        "CacheDataSource returned ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE at pos=%d; bypassing cache to directSource",
                        dataSpec.position,
                    )
                    rangeBypassedUrls.add(rawUrl)
                    runCatching { chosen.close() }
                    activeSource = directSource
                    directSource.open(dataSpec)
                } else {
                    throw e
                }
            }
        }

        private fun isReadPositionOutOfRange(error: Throwable?): Boolean {
            var current: Throwable? = error
            var depth = 0
            while (current != null && depth < 8) {
                if (
                    current is DataSourceException &&
                        current.reason == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
                ) {
                    return true
                }
                current = current.cause
                depth++
            }
            return false
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            return activeSource?.read(buffer, offset, length) ?: -1
        }

        override fun getUri(): Uri? = activeSource?.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            activeSource?.responseHeaders ?: emptyMap()

        override fun close() {
            try {
                activeSource?.close()
            } finally {
                activeSource = null
            }
        }
    }

    companion object {
        private const val SESSION_CACHE_DIR_NAME = "jellyx_session_cache_v1"
        private const val LAST_ITEM_MARKER_FILE = "jellyx_last_cached_item.id"
        private const val LEGACY_CACHE_DIR_NAME = "jellyx_media_cache_v2"
        private const val MPV_CACHE_DIR_NAME = "mpv"
        private const val KEY_FILE_NAME = "jellyx_cache.key"
        private const val AES_KEY_BYTES = 16
        private const val SCRATCH_BUFFER_SIZE_BYTES = 64 * 1024
        private const val MIN_FREE_SPACE_BYTES = 512L * 1024L * 1024L
        private const val LOW_RAM_THRESHOLD_MB = 2500L
        private const val TV_MAX_CACHE_BYTES = 150L * 1024L * 1024L // 150 MB cap on TV
        private const val MOBILE_MAX_CACHE_BYTES = 300L * 1024L * 1024L // 300 MB cap on Mobile
    }
}
