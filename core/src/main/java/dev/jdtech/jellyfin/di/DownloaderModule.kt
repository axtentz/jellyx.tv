package dev.jdtech.jellyfin.di

import android.app.Application
import androidx.work.WorkManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.download.NextEpisodeAutoDownloader
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.utils.DownloadTransferRegistry
import dev.jdtech.jellyfin.utils.Downloader
import dev.jdtech.jellyfin.utils.DownloaderImpl
import dev.jdtech.jellyfin.utils.NextEpisodeAutoDownloaderImpl
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DownloaderModule {
    @Singleton
    @Provides
    fun provideDownloader(
        application: Application,
        serverDatabase: ServerDatabaseDao,
        jellyfinRepository: JellyfinRepository,
        appPreferences: AppPreferences,
        workManager: WorkManager,
        transferRegistry: DownloadTransferRegistry,
    ): Downloader {
        return DownloaderImpl(
            application,
            serverDatabase,
            jellyfinRepository,
            appPreferences,
            workManager,
            transferRegistry,
        )
    }

    @Singleton
    @Provides
    fun provideNextEpisodeAutoDownloader(
        application: Application,
        jellyfinRepository: JellyfinRepository,
        serverDatabase: ServerDatabaseDao,
        downloader: Downloader,
        appPreferences: AppPreferences,
    ): NextEpisodeAutoDownloader {
        return NextEpisodeAutoDownloaderImpl(
            context = application,
            repository = jellyfinRepository,
            database = serverDatabase,
            downloader = downloader,
            appPreferences = appPreferences,
        )
    }
}
