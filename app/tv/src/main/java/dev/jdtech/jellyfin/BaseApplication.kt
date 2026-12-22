package dev.jdtech.jellyfin

import android.app.Application
import android.content.ComponentCallbacks2
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.WorkManager
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.cachecontrol.CacheControlCacheStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.crossfade
import coil3.svg.SvgDecoder
import dagger.hilt.android.HiltAndroidApp
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.logging.JellyxDiagnosticLogger
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.telemetry.DebugTelemetry
import dev.jdtech.jellyfin.telemetry.DebugTelemetryConfig
import dev.jdtech.jellyfin.work.SyncWorker
import dev.jdtech.jellyfin.work.UpdateCheckWorker
import javax.inject.Inject
import kotlin.time.ExperimentalTime
import okio.Path.Companion.toOkioPath
import timber.log.Timber

@HiltAndroidApp
class BaseApplication : Application(), Configuration.Provider, SingletonImageLoader.Factory {
    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var database: ServerDatabaseDao
    @Inject lateinit var workerFactory: HiltWorkerFactory

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
            JellyxDiagnosticLogger.install(this, BuildConfig.DEBUG, "tv")
        }
        if (BuildConfig.TELEMETRY_ENABLED) {
            DebugTelemetry.install(
                context = this,
                config =
                    DebugTelemetryConfig(
                        enabled = true,
                        baseUrl = BuildConfig.TELEMETRY_URL,
                        keyId = BuildConfig.TELEMETRY_KEY_ID,
                        secret = BuildConfig.TELEMETRY_SECRET,
                        platform = "android-tv",
                        isTv = true,
                        appVersion = "${BuildConfig.VERSION_NAME}-debug",
                    ),
                usernameProvider = {
                    val serverId = appPreferences.getValue(appPreferences.currentServer)
                    if (serverId.isNullOrBlank()) null
                    else database.getServerCurrentUser(serverId)?.name
                },
            )
        }
        runCatching {
            val workManager = WorkManager.getInstance(applicationContext)
            SyncWorker.enqueue(workManager)
            UpdateCheckWorker.schedulePeriodicCheck(workManager)
        }
    }

    @OptIn(ExperimentalCoilApi::class, ExperimentalTime::class)
    override fun newImageLoader(context: PlatformContext): ImageLoader {
        return ImageLoader.Builder(this)
            .components {
                add(OkHttpNetworkFetcherFactory(cacheStrategy = { CacheControlCacheStrategy() }))
                add(SvgDecoder.Factory())
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.15)
                    .build()
            }
            .diskCachePolicy(
                if (appPreferences.getValue(appPreferences.imageCache)) CachePolicy.ENABLED
                else CachePolicy.DISABLED
            )
            .diskCache {
                runCatching {
                        DiskCache.Builder()
                            .directory(context.cacheDir.resolve("image_cache").toOkioPath())
                            .maxSizeBytes(
                                appPreferences
                                    .getValue(appPreferences.imageCacheSize)
                                    .coerceIn(10, 64) * 1024L * 1024L
                            )
                            .build()
                    }
                    .getOrNull()
            }
            .crossfade(false)
            .build()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            runCatching { SingletonImageLoader.get(this).memoryCache?.clear() }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        runCatching { SingletonImageLoader.get(this).memoryCache?.clear() }
    }
}
