package dev.jdtech.jellyfin.player.local.presentation

import android.app.Application
import android.content.SharedPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.media3.common.Player
import dev.jdtech.jellyfin.download.NextEpisodeAutoDownloader
import dev.jdtech.jellyfin.models.JellyxEpisode
import dev.jdtech.jellyfin.player.local.domain.DeviceCapabilityInspector
import dev.jdtech.jellyfin.player.local.domain.PlaylistManager
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.session.SessionAlertEvent
import dev.jdtech.jellyfin.session.SessionEventManager
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModelAutoDownloadTest {

    private lateinit var testDispatcher: kotlinx.coroutines.test.TestDispatcher
    private lateinit var mockPlayer: Player
    private lateinit var sharedPreferences: SharedPreferences
    private lateinit var appPreferences: AppPreferences
    private lateinit var autoDownloader: NextEpisodeAutoDownloader
    private lateinit var viewModel: PlayerViewModel

    @Before
    fun setup() {
        testDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(testDispatcher)
        mockPlayer = mockk(relaxed = true)
        every { mockPlayer.isPlaying } returns true
        every { mockPlayer.currentTracks } returns androidx.media3.common.Tracks.EMPTY

        val app = mockk<Application>(relaxed = true)
        val playlistManager = mockk<PlaylistManager>(relaxed = true)
        val repository = mockk<JellyfinRepository>(relaxed = true)
        val capabilityInspector = mockk<DeviceCapabilityInspector>(relaxed = true)
        val eventsFlow = MutableSharedFlow<SessionAlertEvent>(extraBufferCapacity = 4)
        val sessionEventManager =
            mockk<SessionEventManager>(relaxed = true) {
                every { events } returns eventsFlow
                every { syncPlayEvents } returns MutableSharedFlow(extraBufferCapacity = 4)
            }
        autoDownloader = mockk(relaxed = true)

        sharedPreferences =
            mockk(relaxed = true) {
                every { getBoolean("pref_player_media_segments_skip_button", true) } returns false
                every {
                    getStringSet(
                        "pref_player_media_segments_skip_button_type",
                        setOf("INTRO", "OUTRO"),
                    )
                } returns emptySet()
                every { getLong("pref_player_media_segments_skip_button_duration", 5L) } returns 0L
                every { getBoolean("pref_player_media_segments_auto_skip", false) } returns false
                every {
                    getStringSet(
                        "pref_player_media_segments_auto_skip_type",
                        setOf("INTRO", "OUTRO"),
                    )
                } returns emptySet()
                every { getString("pref_player_media_segments_auto_skip_mode", "always") } returns
                    "always"
                every { getString("pref_player_backend", "exoplayer") } returns "exoplayer"
                every { getBoolean("pref_player_smart_mpv_live_tv", true) } returns true
                every { getBoolean("pref_player_smart_mpv_ass_subs", true) } returns true
                every { getString("pref_downloads_auto_next_trigger_minutes", "5") } returns "5"
            }
        appPreferences = AppPreferences(sharedPreferences)

        viewModel =
            PlayerViewModel(
                application = app,
                playlistManager = playlistManager,
                repository = repository,
                appPreferences = appPreferences,
                capabilityInspector = capabilityInspector,
                sessionEventManager = sessionEventManager,
                savedStateHandle = SavedStateHandle(),
                testPlayer = mockPlayer,
                nextEpisodeAutoDownloader = autoDownloader,
            )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Suppress("UNCHECKED_CAST")
    private fun setUiState(
        episodeId: UUID,
        seriesId: UUID,
        seasonId: UUID,
        seasonNumber: Int = 1,
        episodeNumber: Int = 2,
        isLiveTv: Boolean = false,
    ) {
        val episode =
            mockk<JellyxEpisode>(relaxed = true) {
                every { id } returns episodeId
                every { parentIndexNumber } returns seasonNumber
                every { indexNumber } returns episodeNumber
            }
        val field = PlayerViewModel::class.java.getDeclaredField("_uiState")
        field.isAccessible = true
        val stateFlow = field.get(viewModel) as MutableStateFlow<PlayerViewModel.UiState>
        stateFlow.value =
            stateFlow.value.copy(
                isLiveTv = isLiveTv,
                currentItemId = episodeId,
                currentSeriesId = seriesId,
                currentSeasonId = seasonId,
                seasonEpisodes = listOf(episode),
            )
    }

    @Test
    fun `triggers auto downloader only once per episode within trigger window`() = runTest {
        val episodeId = UUID.randomUUID()
        val seriesId = UUID.randomUUID()
        val seasonId = UUID.randomUUID()
        setUiState(episodeId = episodeId, seriesId = seriesId, seasonId = seasonId)

        val durationMs = 40L * 60_000L
        val positionInWindowMs = 36L * 60_000L // 4 min remaining <= 5 min trigger

        viewModel.checkAndTriggerNextEpisodeAutoDownload(
            episodeId = episodeId,
            positionMs = positionInWindowMs,
            durationMs = durationMs,
            inOutroSegment = false,
        )
        viewModel.checkAndTriggerNextEpisodeAutoDownload(
            episodeId = episodeId,
            positionMs = positionInWindowMs + 10_000L,
            durationMs = durationMs,
            inOutroSegment = false,
        )
        viewModel.checkAndTriggerNextEpisodeAutoDownload(
            episodeId = episodeId,
            positionMs = positionInWindowMs + 20_000L,
            durationMs = durationMs,
            inOutroSegment = true,
        )

        coVerify(exactly = 1) {
            autoDownloader.onEpisodePlaybackProgress(
                episodeId = episodeId,
                seriesId = seriesId,
                seasonId = seasonId,
                currentSeasonNumber = 1,
                currentEpisodeNumber = 2,
                positionMs = positionInWindowMs,
                durationMs = durationMs,
            )
        }
    }

    @Test
    fun `triggers auto downloader on outro segment even before trigger window`() = runTest {
        val episodeId = UUID.randomUUID()
        val seriesId = UUID.randomUUID()
        val seasonId = UUID.randomUUID()
        setUiState(episodeId = episodeId, seriesId = seriesId, seasonId = seasonId)

        val durationMs = 40L * 60_000L
        val positionMs = 30L * 60_000L // 10 min remaining > 5 min trigger, but in OUTRO

        viewModel.checkAndTriggerNextEpisodeAutoDownload(
            episodeId = episodeId,
            positionMs = positionMs,
            durationMs = durationMs,
            inOutroSegment = true,
        )

        coVerify(exactly = 1) {
            autoDownloader.onEpisodePlaybackProgress(
                episodeId = episodeId,
                seriesId = seriesId,
                seasonId = seasonId,
                currentSeasonNumber = 1,
                currentEpisodeNumber = 2,
                positionMs = positionMs,
                durationMs = durationMs,
            )
        }
    }

    @Test
    fun `does not trigger when paused, live tv, or below watch threshold`() = runTest {
        val episodeId = UUID.randomUUID()
        val seriesId = UUID.randomUUID()
        val seasonId = UUID.randomUUID()
        setUiState(episodeId = episodeId, seriesId = seriesId, seasonId = seasonId)

        // Paused
        every { mockPlayer.isPlaying } returns false
        viewModel.checkAndTriggerNextEpisodeAutoDownload(
            episodeId = episodeId,
            positionMs = 36L * 60_000L,
            durationMs = 40L * 60_000L,
        )

        // Live TV
        every { mockPlayer.isPlaying } returns true
        setUiState(episodeId = episodeId, seriesId = seriesId, seasonId = seasonId, isLiveTv = true)
        viewModel.checkAndTriggerNextEpisodeAutoDownload(
            episodeId = episodeId,
            positionMs = 36L * 60_000L,
            durationMs = 40L * 60_000L,
        )

        // Short position and < 25% watched
        setUiState(episodeId = episodeId, seriesId = seriesId, seasonId = seasonId, isLiveTv = false)
        viewModel.checkAndTriggerNextEpisodeAutoDownload(
            episodeId = episodeId,
            positionMs = 10_000L,
            durationMs = 100_000L,
            inOutroSegment = true,
        )

        coVerify(exactly = 0) {
            autoDownloader.onEpisodePlaybackProgress(any(), any(), any(), any(), any(), any(), any())
        }
    }
}
