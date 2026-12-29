package dev.jdtech.jellyfin.player.local.presentation

import android.app.Application
import android.content.SharedPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import dev.jdtech.jellyfin.player.local.domain.DeviceCapabilityInspector
import dev.jdtech.jellyfin.player.local.domain.PlaylistManager
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.session.SessionAlertEvent
import dev.jdtech.jellyfin.session.SessionEventManager
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import io.mockk.every
import io.mockk.mockk
import java.lang.reflect.Field
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModelLiveTvReconnectTest {

    private lateinit var testDispatcher: kotlinx.coroutines.test.TestDispatcher
    private lateinit var mockPlayer: Player
    private lateinit var playlistManager: PlaylistManager
    private lateinit var repository: JellyfinRepository
    private lateinit var appPreferences: AppPreferences
    private lateinit var capabilityInspector: DeviceCapabilityInspector
    private lateinit var sessionEventManager: SessionEventManager
    private lateinit var viewModel: PlayerViewModel

    @Before
    fun setup() {
        testDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(testDispatcher)
        mockPlayer = mockk(relaxed = true)
        playlistManager = mockk(relaxed = true)
        repository = mockk(relaxed = true)
        val sharedPreferences =
            mockk<SharedPreferences>(relaxed = true) {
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
            }
        appPreferences = AppPreferences(sharedPreferences)
        capabilityInspector = mockk(relaxed = true)
        sessionEventManager = mockk(relaxed = true)
        every { sessionEventManager.events } returns MutableSharedFlow<SessionAlertEvent>()
        every { sessionEventManager.syncPlayEvents } returns MutableSharedFlow()

        viewModel =
            PlayerViewModel(
                application = mockk<Application>(relaxed = true),
                playlistManager = playlistManager,
                repository = repository,
                appPreferences = appPreferences,
                capabilityInspector = capabilityInspector,
                sessionEventManager = sessionEventManager,
                savedStateHandle = SavedStateHandle(),
                testPlayer = mockPlayer,
                cacheManager = null,
            )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Suppress("UNCHECKED_CAST")
    private fun setLiveTvUiState(channelId: UUID) {
        val field: Field = PlayerViewModel::class.java.getDeclaredField("_uiState")
        field.isAccessible = true
        val stateFlow = field.get(viewModel) as MutableStateFlow<PlayerViewModel.UiState>
        stateFlow.value =
            stateFlow.value.copy(
                isLiveTv = true,
                currentItemId = channelId,
                fileLoaded = true,
            )
    }

    @Test
    fun `live reconnect constants define 3 attempts with exponential backoff`() {
        assertEquals(3, PlayerViewModel.LIVE_RECONNECT_MAX_ATTEMPTS)
        assertArrayEquals(
            longArrayOf(1_000L, 2_500L, 5_000L),
            PlayerViewModel.LIVE_RECONNECT_BACKOFF_MS,
        )
        assertEquals(15_000L, PlayerViewModel.LIVE_BUFFERING_WATCHDOG_MS)
        assertEquals(300_000L, PlayerViewModel.LIVE_EPG_EMPTY_REFRESH_INTERVAL_MS)
    }

    @Test
    fun `STATE_ENDED retries up to 3 times on Live TV then stops reconnecting`() = runTest {
        val channelId = UUID.randomUUID()
        setLiveTvUiState(channelId)

        viewModel.onPlaybackStateChanged(ExoPlayer.STATE_ENDED)
        assertEquals(1, viewModel.liveReconnectAttempts)
        assertTrue(viewModel.uiState.value.isReconnectingLive)

        viewModel.onPlaybackStateChanged(ExoPlayer.STATE_ENDED)
        assertEquals(2, viewModel.liveReconnectAttempts)
        assertTrue(viewModel.uiState.value.isReconnectingLive)

        viewModel.onPlaybackStateChanged(ExoPlayer.STATE_ENDED)
        assertEquals(3, viewModel.liveReconnectAttempts)
        assertTrue(viewModel.uiState.value.isReconnectingLive)

        viewModel.onPlaybackStateChanged(ExoPlayer.STATE_ENDED)
        assertEquals(3, viewModel.liveReconnectAttempts)
        assertFalse(viewModel.uiState.value.isReconnectingLive)
    }

    @Test
    fun `STATE_READY with isPlaying resets liveReconnectAttempts to zero`() = runTest {
        val channelId = UUID.randomUUID()
        setLiveTvUiState(channelId)

        viewModel.onPlaybackStateChanged(ExoPlayer.STATE_ENDED)
        viewModel.onPlaybackStateChanged(ExoPlayer.STATE_ENDED)
        assertEquals(2, viewModel.liveReconnectAttempts)

        // Not yet playing: should keep attempt count until playback actually starts
        every { mockPlayer.isPlaying } returns false
        every { mockPlayer.playbackState } returns ExoPlayer.STATE_READY
        viewModel.onPlaybackStateChanged(ExoPlayer.STATE_READY)
        assertEquals(2, viewModel.liveReconnectAttempts)

        // Once playing in STATE_READY, attempts reset
        every { mockPlayer.isPlaying } returns true
        viewModel.onIsPlayingChanged(true)
        assertEquals(0, viewModel.liveReconnectAttempts)
        assertFalse(viewModel.uiState.value.isReconnectingLive)

        // Direct STATE_READY when already playing also resets attempts
        viewModel.onPlaybackStateChanged(ExoPlayer.STATE_ENDED)
        assertEquals(1, viewModel.liveReconnectAttempts)
        every { mockPlayer.isPlaying } returns true
        viewModel.onPlaybackStateChanged(ExoPlayer.STATE_READY)
        assertEquals(0, viewModel.liveReconnectAttempts)
    }

    @Test
    fun `onPlayerError retries up to 3 times on Live TV`() = runTest {
        io.mockk.mockkStatic(android.widget.Toast::class)
        every { android.widget.Toast.makeText(any(), any<CharSequence>(), any()) } returns mockk(relaxed = true)
        val channelId = UUID.randomUUID()
        setLiveTvUiState(channelId)
        val error =
            PlaybackException(
                "Network error",
                null,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            )

        repeat(3) { index ->
            viewModel.onPlayerError(error)
            assertEquals(index + 1, viewModel.liveReconnectAttempts)
            assertTrue(viewModel.uiState.value.isReconnectingLive)
        }

        // 4th error exceeds limit and does not increment past 3
        viewModel.onPlayerError(error)
        assertEquals(3, viewModel.liveReconnectAttempts)
        assertFalse(viewModel.uiState.value.isReconnectingLive)
    }

    @Test
    fun `buffering watchdog triggers reconnect after 15s and cancels on STATE_READY`() = runTest {
        val channelId = UUID.randomUUID()
        setLiveTvUiState(channelId)
        every { mockPlayer.playWhenReady } returns true
        every { mockPlayer.playbackState } returns ExoPlayer.STATE_BUFFERING

        viewModel.onPlaybackStateChanged(ExoPlayer.STATE_BUFFERING)
        advanceTimeBy(14_999L)
        runCurrent()
        assertEquals(0, viewModel.liveReconnectAttempts)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, viewModel.liveReconnectAttempts)
        assertTrue(viewModel.uiState.value.isReconnectingLive)

        // Leaving STATE_BUFFERING cancels watchdog
        every { mockPlayer.isPlaying } returns true
        every { mockPlayer.playbackState } returns ExoPlayer.STATE_READY
        viewModel.onPlaybackStateChanged(ExoPlayer.STATE_READY)
        assertEquals(0, viewModel.liveReconnectAttempts)

        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(0, viewModel.liveReconnectAttempts)
    }
}
