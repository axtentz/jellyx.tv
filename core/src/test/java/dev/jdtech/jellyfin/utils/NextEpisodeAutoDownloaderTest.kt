package dev.jdtech.jellyfin.utils

import android.app.UiModeManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.models.JellyxEpisode
import dev.jdtech.jellyfin.models.JellyxImages
import dev.jdtech.jellyfin.models.JellyxMediaStream
import dev.jdtech.jellyfin.models.JellyxSeason
import dev.jdtech.jellyfin.models.JellyxSource
import dev.jdtech.jellyfin.models.JellyxSourceType
import dev.jdtech.jellyfin.models.UiText
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.models.Preference
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.VideoRangeType
import org.junit.Test

class NextEpisodeAutoDownloaderTest {

    private val seriesId = UUID.randomUUID()
    private val season0Id = UUID.randomUUID()
    private val season1Id = UUID.randomUUID()
    private val season2Id = UUID.randomUUID()

    private fun buildContext(isTv: Boolean = false): Context {
        val context = mockk<Context>(relaxed = true)
        val uiModeManager = mockk<UiModeManager>(relaxed = true)
        val pm = mockk<PackageManager>(relaxed = true)
        every { context.getSystemService(Context.UI_MODE_SERVICE) } returns uiModeManager
        every { uiModeManager.currentModeType } returns
            if (isTv) Configuration.UI_MODE_TYPE_TELEVISION else Configuration.UI_MODE_TYPE_NORMAL
        every { context.packageManager } returns pm
        every { pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) } returns isTv
        return context
    }

    private fun buildPrefs(
        autoDownload: Boolean = true,
        offlineMode: Boolean = false,
        triggerMinutes: String = "5",
        wifiOnly: Boolean = true,
    ): AppPreferences {
        val prefs = mockk<AppPreferences>(relaxed = true)
        val sp = mockk<SharedPreferences>(relaxed = true)
        every { prefs.sharedPreferences } returns sp
        every { prefs.autoDownloadNextEpisode } returns
            Preference("pref_downloads_auto_next_episode", false)
        every { prefs.offlineMode } returns Preference("pref_offline_mode", false)
        every { prefs.autoDownloadTriggerMinutes } returns
            Preference<String?>("pref_downloads_auto_next_trigger_minutes", "5")
        every { prefs.autoDownloadWifiOnly } returns
            Preference("pref_downloads_auto_next_wifi_only", true)

        every { sp.getBoolean("pref_downloads_auto_next_episode", false) } returns autoDownload
        every { sp.getBoolean("pref_offline_mode", false) } returns offlineMode
        every { sp.getString("pref_downloads_auto_next_trigger_minutes", "5") } returns
            triggerMinutes
        every { sp.getBoolean("pref_downloads_auto_next_wifi_only", true) } returns wifiOnly
        return prefs
    }

    private fun episode(
        seasonId: UUID,
        seasonNumber: Int,
        episodeNumber: Int,
        canDownload: Boolean = true,
        missing: Boolean = false,
    ) =
        JellyxEpisode(
            id = UUID.randomUUID(),
            name = "S${seasonNumber}E$episodeNumber",
            originalTitle = null,
            overview = "",
            indexNumber = episodeNumber,
            indexNumberEnd = null,
            parentIndexNumber = seasonNumber,
            sources = emptyList(),
            played = false,
            favorite = false,
            canPlay = true,
            canDownload = canDownload,
            runtimeTicks = 0L,
            playbackPositionTicks = 0L,
            premiereDate = null,
            seriesId = seriesId,
            seriesName = "Test Show",
            seasonId = seasonId,
            seasonName = "Season $seasonNumber",
            communityRating = null,
            people = emptyList(),
            missing = missing,
            images = JellyxImages(),
            chapters = emptyList(),
            trickplayInfo = null,
        )

    private fun season(id: UUID, indexNumber: Int) =
        JellyxSeason(
            id = id,
            name = "Season $indexNumber",
            seriesId = seriesId,
            seriesName = "Test Show",
            originalTitle = null,
            overview = "",
            sources = emptyList(),
            indexNumber = indexNumber,
            episodes = emptyList(),
            played = false,
            favorite = false,
            canPlay = true,
            canDownload = true,
            unplayedItemCount = 1,
            images = JellyxImages(),
        )

    private fun remoteSource(id: String, height: Int, width: Int, rangeType: VideoRangeType, size: Long) =
        JellyxSource(
            id = id,
            name = id,
            type = JellyxSourceType.REMOTE,
            path = "https://example/$id.mkv",
            size = size,
            mediaStreams =
                listOf(
                    JellyxMediaStream(
                        title = "Video",
                        displayTitle = "$height ${rangeType.name}",
                        language = "eng",
                        type = MediaStreamType.VIDEO,
                        codec = "h264",
                        isExternal = false,
                        path = null,
                        channelLayout = null,
                        videoRangeType = rangeType,
                        height = height,
                        width = width,
                        videoDoViTitle = null,
                    )
                ),
        )

    @Test
    fun `downloads next episode in same season using 1080p SDR and wifiOnly`() = runTest {
        val ep1 = episode(season1Id, 1, 1)
        val ep2 = episode(season1Id, 1, 2)
        val source4k = remoteSource("4k-hdr", 2160, 3840, VideoRangeType.HDR10, 10_000_000_000L)
        val source1080 = remoteSource("1080p-sdr", 1080, 1920, VideoRangeType.SDR, 500_000_000L)

        val repo = mockk<JellyfinRepository>()
        val db = mockk<ServerDatabaseDao>(relaxed = true)
        val downloader = mockk<Downloader>()
        coEvery { repo.getEpisodes(seriesId = seriesId, seasonId = season1Id) } returns listOf(ep1, ep2)
        coEvery { repo.getMediaSources(ep2.id, true) } returns listOf(source4k, source1080)
        coEvery { db.getSources(ep2.id) } returns emptyList()
        coEvery {
            downloader.downloadItem(ep2, "1080p-sdr", 0, forceWifiOnly = true, isAutoDownload = true)
        } returns Pair(42L, null as UiText?)

        val tempDir = File.createTempFile("auto_dl_test", "").apply { delete(); mkdirs() }
        val autoDownloader =
            NextEpisodeAutoDownloaderImpl(
                context = buildContext(isTv = false),
                repository = repo,
                database = db,
                downloader = downloader,
                appPreferences = buildPrefs(wifiOnly = true),
                storageDirProvider = { tempDir },
                availableBytesProvider = { 5L * 1024L * 1024L * 1024L },
                isNetworkAvailableProvider = { true },
            )

        // 4 minutes left (threshold is 5m)
        autoDownloader.onEpisodePlaybackProgress(
            episodeId = ep1.id,
            seriesId = seriesId,
            seasonId = season1Id,
            currentSeasonNumber = 1,
            currentEpisodeNumber = 1,
            positionMs = 46L * 60_000L,
            durationMs = 50L * 60_000L,
        )
        // Repeat call must be deduplicated
        autoDownloader.onEpisodePlaybackProgress(
            episodeId = ep1.id,
            seriesId = seriesId,
            seasonId = season1Id,
            currentSeasonNumber = 1,
            currentEpisodeNumber = 1,
            positionMs = 47L * 60_000L,
            durationMs = 50L * 60_000L,
        )

        coVerify(exactly = 1) {
            downloader.downloadItem(ep2, "1080p-sdr", 0, forceWifiOnly = true, isAutoDownload = true)
        }
        tempDir.deleteRecursively()
    }

    @Test
    fun `rolls over from season 1 finale to season 2 episode 1 ignoring specials S0`() = runTest {
        val s1Finale = episode(season1Id, 1, 10)
        val s2Ep1 = episode(season2Id, 2, 1)
        val source1080 = remoteSource("s2e1-1080p", 1080, 1920, VideoRangeType.SDR, 500_000_000L)

        val repo = mockk<JellyfinRepository>()
        val db = mockk<ServerDatabaseDao>(relaxed = true)
        val downloader = mockk<Downloader>()
        coEvery { repo.getEpisodes(seriesId = seriesId, seasonId = season1Id) } returns listOf(s1Finale)
        coEvery { repo.getSeasons(seriesId = seriesId) } returns
            listOf(season(season0Id, 0), season(season1Id, 1), season(season2Id, 2))
        coEvery { repo.getEpisodes(seriesId = seriesId, seasonId = season2Id) } returns listOf(s2Ep1)
        coEvery { repo.getMediaSources(s2Ep1.id, true) } returns listOf(source1080)
        coEvery { db.getSources(s2Ep1.id) } returns emptyList()
        coEvery {
            downloader.downloadItem(s2Ep1, "s2e1-1080p", 0, forceWifiOnly = true, isAutoDownload = true)
        } returns Pair(99L, null as UiText?)

        val tempDir = File.createTempFile("auto_dl_rollover", "").apply { delete(); mkdirs() }
        val autoDownloader =
            NextEpisodeAutoDownloaderImpl(
                context = buildContext(isTv = false),
                repository = repo,
                database = db,
                downloader = downloader,
                appPreferences = buildPrefs(),
                storageDirProvider = { tempDir },
                availableBytesProvider = { 5L * 1024L * 1024L * 1024L },
                isNetworkAvailableProvider = { true },
            )

        autoDownloader.onEpisodePlaybackProgress(
            episodeId = s1Finale.id,
            seriesId = seriesId,
            seasonId = season1Id,
            currentSeasonNumber = 1,
            currentEpisodeNumber = 10,
            positionMs = 48L * 60_000L,
            durationMs = 50L * 60_000L,
        )

        coVerify(exactly = 0) { repo.getEpisodes(seriesId = seriesId, seasonId = season0Id) }
        coVerify(exactly = 1) {
            downloader.downloadItem(s2Ep1, "s2e1-1080p", 0, forceWifiOnly = true, isAutoDownload = true)
        }
        tempDir.deleteRecursively()
    }

    @Test
    fun `skips auto download when free storage lacks source size plus 2GB margin`() = runTest {
        val ep1 = episode(season1Id, 1, 1)
        val ep2 = episode(season1Id, 1, 2)
        val oneGb = 1L * 1024L * 1024L * 1024L
        val source1080 = remoteSource("1080p-sdr", 1080, 1920, VideoRangeType.SDR, oneGb)

        val repo = mockk<JellyfinRepository>()
        val db = mockk<ServerDatabaseDao>(relaxed = true)
        val downloader = mockk<Downloader>(relaxed = true)
        coEvery { repo.getEpisodes(seriesId = seriesId, seasonId = season1Id) } returns listOf(ep1, ep2)
        coEvery { repo.getMediaSources(ep2.id, true) } returns listOf(source1080)
        coEvery { db.getSources(ep2.id) } returns emptyList()

        val tempDir = File.createTempFile("auto_dl_storage", "").apply { delete(); mkdirs() }
        val autoDownloader =
            NextEpisodeAutoDownloaderImpl(
                context = buildContext(isTv = false),
                repository = repo,
                database = db,
                downloader = downloader,
                appPreferences = buildPrefs(),
                storageDirProvider = { tempDir },
                // Only 2.5 GB free for a 1 GB file (needs 3 GB)
                availableBytesProvider = { (2.5 * oneGb).toLong() },
                isNetworkAvailableProvider = { true },
            )

        autoDownloader.onEpisodePlaybackProgress(
            episodeId = ep1.id,
            seriesId = seriesId,
            seasonId = season1Id,
            currentSeasonNumber = 1,
            currentEpisodeNumber = 1,
            positionMs = 47L * 60_000L,
            durationMs = 50L * 60_000L,
        )

        coVerify(exactly = 0) { downloader.downloadItem(any(), any(), any(), any(), any()) }
        tempDir.deleteRecursively()
    }

    @Test
    fun `skips auto download on TV, before threshold, offline, and when metered with wifiOnly`() = runTest {
        val ep1 = episode(season1Id, 1, 1)
        val repo = mockk<JellyfinRepository>(relaxed = true)
        val db = mockk<ServerDatabaseDao>(relaxed = true)
        val downloader = mockk<Downloader>(relaxed = true)

        // TV
        NextEpisodeAutoDownloaderImpl(
                context = buildContext(isTv = true),
                repository = repo,
                database = db,
                downloader = downloader,
                appPreferences = buildPrefs(),
                isNetworkAvailableProvider = { true },
            )
            .onEpisodePlaybackProgress(ep1.id, seriesId, season1Id, 1, 1, 49L * 60_000L, 50L * 60_000L)

        // Before trigger threshold (10 min left, threshold 5 min)
        NextEpisodeAutoDownloaderImpl(
                context = buildContext(isTv = false),
                repository = repo,
                database = db,
                downloader = downloader,
                appPreferences = buildPrefs(triggerMinutes = "5"),
                isNetworkAvailableProvider = { true },
            )
            .onEpisodePlaybackProgress(ep1.id, seriesId, season1Id, 1, 1, 40L * 60_000L, 50L * 60_000L)

        // Offline mode
        NextEpisodeAutoDownloaderImpl(
                context = buildContext(isTv = false),
                repository = repo,
                database = db,
                downloader = downloader,
                appPreferences = buildPrefs(offlineMode = true),
                isNetworkAvailableProvider = { true },
            )
            .onEpisodePlaybackProgress(ep1.id, seriesId, season1Id, 1, 1, 49L * 60_000L, 50L * 60_000L)

        // Network blocked (e.g. metered with wifiOnly = true)
        NextEpisodeAutoDownloaderImpl(
                context = buildContext(isTv = false),
                repository = repo,
                database = db,
                downloader = downloader,
                appPreferences = buildPrefs(wifiOnly = true),
                isNetworkAvailableProvider = { false },
            )
            .onEpisodePlaybackProgress(ep1.id, seriesId, season1Id, 1, 1, 49L * 60_000L, 50L * 60_000L)

        coVerify(exactly = 0) { repo.getEpisodes(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { downloader.downloadItem(any(), any(), any(), any(), any()) }
    }
}
