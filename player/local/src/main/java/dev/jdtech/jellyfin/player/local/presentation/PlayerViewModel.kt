package dev.jdtech.jellyfin.player.local.presentation

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import java.io.File
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.download.NextEpisodeAutoDownloader
import dev.jdtech.jellyfin.models.JellyxChannel
import dev.jdtech.jellyfin.models.JellyxEpisode
import dev.jdtech.jellyfin.models.JellyxItem
import dev.jdtech.jellyfin.models.JellyxSegment
import dev.jdtech.jellyfin.models.JellyxSegmentType
import dev.jdtech.jellyfin.models.PlaybackBlockedException
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.core.domain.models.Trickplay
import dev.jdtech.jellyfin.player.local.R
import dev.jdtech.jellyfin.player.local.cache.JellyxCacheManager
import dev.jdtech.jellyfin.player.local.domain.DeviceCapabilityInspector
import dev.jdtech.jellyfin.player.local.domain.PlayerEngineDecision
import dev.jdtech.jellyfin.player.local.domain.PlayerEngineSelector
import dev.jdtech.jellyfin.player.local.domain.PlaylistManager
import dev.jdtech.jellyfin.player.local.mpv.MPVPlayer
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.repository.SyncPlayGroupInfo
import dev.jdtech.jellyfin.session.SessionAlertEvent
import dev.jdtech.jellyfin.session.SessionEventManager
import dev.jdtech.jellyfin.session.SyncPlayEvent
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.Constants
import java.util.UUID
import javax.inject.Inject
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.SendCommandType
import org.jellyfin.sdk.model.api.SubtitlePlaybackMode
import org.jellyfin.sdk.model.api.UserConfiguration
import dev.jdtech.jellyfin.telemetry.DebugTelemetry
import dev.jdtech.jellyfin.telemetry.TelemetryErrorContext
import dev.jdtech.jellyfin.telemetry.TelemetryPlaybackContext
import timber.log.Timber

@androidx.annotation.OptIn(UnstableApi::class)
@HiltViewModel
class PlayerViewModel
internal constructor(
    private val application: Application,
    private val playlistManager: PlaylistManager,
    private val repository: JellyfinRepository,
    private val appPreferences: AppPreferences,
    private val capabilityInspector: DeviceCapabilityInspector,
    private val sessionEventManager: SessionEventManager,
    private val savedStateHandle: SavedStateHandle,
    testPlayer: Player?,
    private val cacheManager: JellyxCacheManager? = null,
    private val nextEpisodeAutoDownloader: NextEpisodeAutoDownloader? = null,
) : ViewModel(), Player.Listener {
    @Inject
    constructor(
        application: Application,
        playlistManager: PlaylistManager,
        repository: JellyfinRepository,
        appPreferences: AppPreferences,
        capabilityInspector: DeviceCapabilityInspector,
        sessionEventManager: SessionEventManager,
        cacheManager: JellyxCacheManager,
        nextEpisodeAutoDownloader: NextEpisodeAutoDownloader,
        savedStateHandle: SavedStateHandle,
    ) : this(
        application = application,
        playlistManager = playlistManager,
        repository = repository,
        appPreferences = appPreferences,
        capabilityInspector = capabilityInspector,
        sessionEventManager = sessionEventManager,
        savedStateHandle = savedStateHandle,
        testPlayer = null,
        cacheManager = cacheManager,
        nextEpisodeAutoDownloader = nextEpisodeAutoDownloader,
    )

    var player: Player
        private set

    private val isUsingTestPlayer: Boolean = testPlayer != null
    private var hasFailedOverToMpv: Boolean = false
    private var isBlockedByConcurrentLimit: Boolean = false
    private var mpvDirectReason: String? = null
    private var mpvFallbackReason: String? = null
    private var bufferingWatchdogJob: Job? = null
    private var initializeJob: Job? = null
    private var transitionJob: Job? = null
    private var errorRecoveryJob: Job? = null
    private var neighborsLoadedForItemId: UUID? = null
    private val retriedSourceRefreshItemIds = mutableSetOf<UUID>()
    private val reportedMpvAoFailureItemKeys = mutableSetOf<String>()
    private val autoDownloadTriggeredEpisodeIds = mutableSetOf<UUID>()
    private var liveReconnectJob: Job? = null
    private var liveBufferingWatchdogJob: Job? = null
    internal var liveReconnectAttempts: Int = 0
    private var lastLiveEpgRefreshMs: Long = 0L
    private var isApplyingRemoteSyncCommand: Boolean = false
    private var isPlaceholderConcurrentAlert: Boolean = false
    @Volatile private var lastStopReportedItemId: UUID? = null
    private var serverUserConfig: UserConfiguration? = null
    private var sessionSubtitlePref: SessionTrackPreference? = null
    private var sessionAudioPref: SessionTrackPreference? = null
    private var appliedSessionTrackKey: String? = null
    private var appliedAutoTrackKey: String? = null

    internal data class SessionTrackPreference(
        val disabled: Boolean = false,
        val language: String? = null,
        val label: String? = null,
        val fallbackIndex: Int? = null,
    )

    private val _uiState =
        MutableStateFlow(
            UiState(
                currentItemTitle = "",
                currentSegment = null,
                currentSkipButtonStringRes = R.string.player_controls_skip_intro,
                currentTrickplay = null,
                currentChapters = emptyList(),
                fileLoaded = false,
            )
        )
    val uiState = _uiState.asStateFlow()

    private var adjacentEpisodesJob: Job? = null
    private val supersededPlayersPendingRelease: MutableSet<Player> =
        java.util.Collections.newSetFromMap(java.util.IdentityHashMap())

    private val eventsChannel = Channel<PlayerEvents>(Channel.BUFFERED)
    val eventsChannelFlow = eventsChannel.receiveAsFlow()

    data class UiState(
        val currentItemTitle: String,
        val currentSegment: JellyxSegment?,
        val currentSkipButtonStringRes: Int,
        val currentTrickplay: Trickplay?,
        val currentChapters: List<PlayerChapter>,
        val fileLoaded: Boolean,
        val concurrentSessionAlert: SessionAlertEvent.DisplayMessage? = null,
        val currentItemId: UUID? = null,
        val isCurrentItemFavorite: Boolean = false,
        val playbackEnded: Boolean = false,
        val similarItems: List<JellyxItem> = emptyList(),
        val syncPlayGroups: List<SyncPlayGroupInfo> = emptyList(),
        val activeSyncPlayGroupName: String? = null,
        val isLiveTv: Boolean = false,
        val liveChannels: List<JellyxChannel> = emptyList(),
        val currentChannel: JellyxChannel? = null,
        val isReconnectingLive: Boolean = false,
        val epgNowEpochSec: Long = System.currentTimeMillis() / 1000L,
        val currentSeasonId: UUID? = null,
        val currentSeriesId: UUID? = null,
        val seasonEpisodes: List<JellyxEpisode> = emptyList(),
        val isPlaybackBlockedByLimit: Boolean = false,
        val hasNextEpisode: Boolean = false,
        val playbackSpeed: Float = 1f,
    )

    private var items: MutableList<PlayerItem> = mutableListOf()

    private val trackSelector by lazy { DefaultTrackSelector(application) }
    var playWhenReady = true
    private var currentMediaItemIndex = savedStateHandle["mediaItemIndex"] ?: 0
    private var playbackPosition: Long = savedStateHandle["position"] ?: 0
    private var lastKnownPlaybackPositionMs: Long =
        savedStateHandle.get<Long>("position")?.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L
    private var currentMediaItemSegments: List<JellyxSegment> = emptyList()

    // Segments preferences
    var segmentsSkipButton: Boolean = false
    private var segmentsSkipButtonTypes: Set<String> = emptySet()
    var segmentsSkipButtonDuration: Long = 0L
    var segmentsAutoSkip: Boolean = false
    private var segmentsAutoSkipTypes: Set<String> = emptySet()
    private var segmentsAutoSkipMode: String = "always"

    var playbackSpeed: Float = 1f
    private var activePlaybackSpeed: Float = 1f

    var isInPictureInPictureMode: Boolean = false

    init {
        segmentsSkipButton = appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButton)
        segmentsSkipButtonTypes =
            appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButtonType)
        segmentsSkipButtonDuration =
            appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButtonDuration)
        segmentsAutoSkip = appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkip)
        segmentsAutoSkipTypes =
            appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkipType)
        segmentsAutoSkipMode =
            appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkipMode)

        if (testPlayer != null) {
            player = testPlayer
        } else {
            val audioAttributes =
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .setUsage(C.USAGE_MEDIA)
                    .build()

            val localAudioPref =
                appPreferences.getValue(appPreferences.preferredAudioLanguage)?.takeIf {
                    it.isNotBlank()
                }
            val localSubtitlePref =
                appPreferences.getValue(appPreferences.preferredSubtitleLanguage)?.takeIf {
                    it.isNotBlank()
                }
            val paramsBuilder =
                trackSelector
                    .buildUponParameters()
                    .setTunnelingEnabled(false)
            expandLanguagePreferences(localAudioPref)?.let {
                paramsBuilder.setPreferredAudioLanguages(*it)
            }
            expandLanguagePreferences(localSubtitlePref)?.let {
                paramsBuilder.setPreferredTextLanguages(*it)
            }
            trackSelector.setParameters(paramsBuilder)

            val playerBackend = appPreferences.getValue(appPreferences.playerBackend)
            player =
                when (playerBackend) {
                    "mpv" ->
                        runCatching { buildMpvPlayer(audioAttributes) }
                            .getOrElse { error ->
                                Timber.e(error, "Failed to initialize MPVPlayer; falling back to ExoPlayer")
                                buildExoPlayer(audioAttributes)
                            }
                    else -> buildExoPlayer(audioAttributes)
                }
        }

        sessionEventManager.setPlayerForeground(true)
        sessionEventManager.startListening()
        viewModelScope.launch {
            runCatching { repository.postCapabilities() }
                .onFailure {
                    if (sessionEventManager.isUnauthorizedError(it)) {
                        sessionEventManager.handleUnauthorizedError(it)
                    }
                }
        }
        viewModelScope.launch {
            val userConfig = runCatching { repository.getUserConfiguration() }.getOrNull()
            if (userConfig != null) {
                serverUserConfig = userConfig
                applyUserConfigurationToTrackSelector(userConfig)
                if (!isUsingTestPlayer && player.currentTracks.groups.isNotEmpty()) {
                    appliedAutoTrackKey = null
                    applyAutoTrackPreferences(player.currentTracks)
                }
            }
        }
        viewModelScope.launch {
            sessionEventManager.events.collect { event -> handleSessionAlertEvent(event) }
        }
        viewModelScope.launch {
            sessionEventManager.syncPlayEvents.collect { event -> handleSyncPlayEvent(event) }
        }
    }

    private fun buildExoPlayer(
        audioAttributes: AudioAttributes =
            AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .setUsage(C.USAGE_MEDIA)
                .build()
    ): ExoPlayer {
        val renderersFactory =
            DefaultRenderersFactory(application)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                .setEnableDecoderFallback(true)
        val httpDataSourceFactory =
            DefaultHttpDataSource.Factory()
                .setUserAgent("VLC/3.0.20 LibVLC/3.0.20")
                .setAllowCrossProtocolRedirects(true)
                .setKeepPostFor302Redirects(true)
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(25_000)
        val upstreamFactory = DefaultDataSource.Factory(application, httpDataSourceFactory)
        val extractorsFactory =
            DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
        val mediaSourceFactory =
            cacheManager?.let {
                DefaultMediaSourceFactory(
                    it.buildCacheDataSourceFactory(upstreamFactory),
                    extractorsFactory,
                )
            } ?: DefaultMediaSourceFactory(upstreamFactory, extractorsFactory)
        val capabilities = capabilityInspector.inspect()
        val loadControlBuilder = androidx.media3.exoplayer.DefaultLoadControl.Builder()
        when {
            capabilities.isLowRamDevice || capabilities.totalRamMb <= 2500L -> {
                loadControlBuilder
                    .setBufferDurationsMs(25_000, 50_000, 2_500, 5_000)
                    .setBackBuffer(10_000, false)
                    .setTargetBufferBytes(64 * 1024 * 1024)
            }
            capabilities.totalRamMb in 2501L..3500L -> {
                loadControlBuilder
                    .setBufferDurationsMs(30_000, 60_000, 3_000, 6_000)
                    .setBackBuffer(20_000, false)
                    .setTargetBufferBytes(96 * 1024 * 1024)
            }
            else -> {
                loadControlBuilder
                    .setBufferDurationsMs(35_000, 120_000, 3_500, 6_000)
                    .setBackBuffer(30_000, true)
            }
        }
        val loadControl = loadControlBuilder.build()
        return ExoPlayer.Builder(application, renderersFactory)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(audioAttributes, true)
            .setTrackSelector(trackSelector)
            .setSeekBackIncrementMs(appPreferences.getValue(appPreferences.playerSeekBackInc))
            .setSeekForwardIncrementMs(
                appPreferences.getValue(appPreferences.playerSeekForwardInc)
            )
            .setPauseAtEndOfMediaItems(true)
            .build()
    }

    private fun buildMpvPlayer(
        audioAttributes: AudioAttributes =
            AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .setUsage(C.USAGE_MEDIA)
                .build(),
        isLiveTvMode: Boolean = false,
    ): MPVPlayer {
        val capabilities = capabilityInspector.inspect()
        val mpvTrackParamsBuilder = trackSelector.parameters.buildUpon()
        sessionAudioPref?.let { pref ->
            if (pref.disabled) {
                mpvTrackParamsBuilder.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            } else {
                mpvTrackParamsBuilder.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                pref.language?.takeIf { it.isNotBlank() }?.let {
                    mpvTrackParamsBuilder.setPreferredAudioLanguage(it)
                }
            }
        }
        sessionSubtitlePref?.let { pref ->
            if (pref.disabled) {
                mpvTrackParamsBuilder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            } else {
                mpvTrackParamsBuilder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                pref.language?.takeIf { it.isNotBlank() }?.let {
                    mpvTrackParamsBuilder.setPreferredTextLanguage(it)
                }
            }
        }
        return MPVPlayer.Builder(application)
            .setAudioAttributes(audioAttributes, true)
            .setTrackSelectionParameters(mpvTrackParamsBuilder.build())
            .setSeekBackIncrementMs(appPreferences.getValue(appPreferences.playerSeekBackInc))
            .setSeekForwardIncrementMs(appPreferences.getValue(appPreferences.playerSeekForwardInc))
            .setPauseAtEndOfMediaItems(true)
            .setVideoOutput(appPreferences.getValue(appPreferences.playerMpvVo))
            .setAudioOutput(appPreferences.getValue(appPreferences.playerMpvAo))
            .setHwDec(appPreferences.getValue(appPreferences.playerMpvHwdec))
            .setDeviceMemoryProfile(
                isLowRamDevice = capabilities.isLowRamDevice,
                totalRamMb = capabilities.totalRamMb,
            )
            .setLiveTvMode(isLiveTvMode)
            .build()
    }

    fun releaseSupersededPlayer(oldPlayer: Player?) {
        if (oldPlayer == null) return
        val shouldRelease =
            synchronized(supersededPlayersPendingRelease) {
                supersededPlayersPendingRelease.remove(oldPlayer)
            }
        if (shouldRelease) {
            runCatching {
                oldPlayer.stop()
                oldPlayer.release()
            }
        }
    }

    private fun handOffSupersededPlayer(oldPlayer: Player, newPlayer: Player) {
        runCatching {
            oldPlayer.removeListener(this)
            oldPlayer.playWhenReady = false
        }
        synchronized(supersededPlayersPendingRelease) {
            supersededPlayersPendingRelease.add(oldPlayer)
        }
        eventsChannel.trySend(PlayerEvents.PlayerSwitched(newPlayer, oldPlayer))
        viewModelScope.launch {
            delay(1_000L)
            releaseSupersededPlayer(oldPlayer)
        }
    }

    private fun selectEngineDecision(startItem: PlayerItem): PlayerEngineDecision {
        return PlayerEngineSelector.selectEngine(
            configuredBackend = appPreferences.getValue(appPreferences.playerBackend),
            smartMpvForLiveTv = appPreferences.getValue(appPreferences.playerSmartMpvLiveTv),
            smartMpvForAssSubtitles = appPreferences.getValue(appPreferences.playerSmartMpvAssSubs),
            isLiveTv = startItem.isLiveTv,
            hasAssSubtitles = startItem.hasAssSubtitles,
        )
    }

    private fun applyDirectEngineSelection(
        startItem: PlayerItem,
        decision: PlayerEngineDecision = selectEngineDecision(startItem),
    ) {
        if (isUsingTestPlayer) return
        if (startItem.isLiveTv) {
            playbackSpeed = 1f
            activePlaybackSpeed = 1f
            _uiState.update { it.copy(playbackSpeed = 1f) }
        } else {
            activePlaybackSpeed = playbackSpeed
        }
        if (
            decision == PlayerEngineDecision.MPV_LIVE_TV ||
                decision == PlayerEngineDecision.MPV_ASS_SUBTITLES
        ) {
            val desiredLiveTvMode = decision == PlayerEngineDecision.MPV_LIVE_TV
            mpvDirectReason = decision.directLabel
            mpvFallbackReason = null
            hasFailedOverToMpv = false
            val currentMpv = player as? MPVPlayer
            if (currentMpv == null || currentMpv.liveTvMode != desiredLiveTvMode) {
                val previousPlayer = player
                val nextMpv =
                    runCatching { buildMpvPlayer(isLiveTvMode = desiredLiveTvMode) }
                        .onFailure { Timber.e(it, "Failed to switch to MPVPlayer; keeping current player") }
                        .getOrNull()
                if (nextMpv != null) {
                    player = nextMpv
                    appliedSessionTrackKey = null
                    appliedAutoTrackKey = null
                    player.addListener(this)
                    handOffSupersededPlayer(previousPlayer, nextMpv)
                }
            }
        } else if (decision == PlayerEngineDecision.EXOPLAYER) {
            if (player is MPVPlayer && !hasFailedOverToMpv && mpvDirectReason != null) {
                val previousPlayer = player
                val nextExo = buildExoPlayer()
                player = nextExo
                mpvDirectReason = null
                mpvFallbackReason = null
                appliedSessionTrackKey = null
                appliedAutoTrackKey = null
                player.addListener(this)
                handOffSupersededPlayer(previousPlayer, nextExo)
            } else if (player is ExoPlayer) {
                mpvDirectReason = null
            }
        }
        syncExoTunnelingForSpeedAndPip(activePlaybackSpeed, isInPictureInPictureMode)
        if (activePlaybackSpeed != 1f) {
            player.setPlaybackSpeed(activePlaybackSpeed)
        } else if (startItem.isLiveTv && player.playbackParameters.speed != 1f) {
            player.setPlaybackSpeed(1f)
        }
    }

    internal fun handleSessionAlertEvent(event: SessionAlertEvent) {
        when (event) {
            is SessionAlertEvent.ForceStopPlayback -> {
                enforceConcurrentBlock(
                    header = "Límite de pantallas alcanzado",
                    text =
                        "Tu cuenta excedió el límite de pantallas simultáneas permitidas. Se detuvo esta reproducción.",
                    isPlaceholder = true,
                )
            }
            is SessionAlertEvent.DisplayMessage -> {
                if (event.isConcurrentStreamBlock) {
                    enforceConcurrentBlock(
                        header = event.header,
                        text = event.text,
                        isPlaceholder = false,
                    )
                } else {
                    _uiState.update { it.copy(concurrentSessionAlert = event) }
                }
            }
            is SessionAlertEvent.SessionRevoked -> {
                enforceConcurrentBlock(
                    header = "Acceso restringido",
                    text = event.reason,
                    isPlaceholder = false,
                )
            }
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun enforceConcurrentBlock(
        header: String,
        text: String,
        isPlaceholder: Boolean = false,
    ) {
        Timber.w("Enforcing concurrent/session block: header=%s", header)
        val mediaId = runCatching { player.currentMediaItem?.mediaId }.getOrNull()
        val itemUuid = mediaId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val position =
            runCatching { player.currentPosition }
                .getOrNull()
                ?.takeIf { it != C.TIME_UNSET && it >= 0L }
                ?: lastKnownPlaybackPositionMs.takeIf { it > 0L }
                ?: 0L
        val duration = runCatching { player.duration }.getOrNull() ?: C.TIME_UNSET
        val isLive = _uiState.value.isLiveTv
        val liveStreamIds = items.mapNotNull { it.liveStreamId }.distinct()
        val currentItem =
            items.firstOrNull { it.itemId == itemUuid } ?: items.getOrNull(currentMediaItemIndex)
        val mediaSourceId = currentItem?.mediaSourceId?.takeIf { it.isNotBlank() }
        val liveStreamId = currentItem?.liveStreamId
        val shouldSendStop = itemUuid != null && lastStopReportedItemId != itemUuid
        if (shouldSendStop) {
            lastStopReportedItemId = itemUuid
        }

        isBlockedByConcurrentLimit = true
        playWhenReady = false
        initializeJob?.cancel()
        bufferingWatchdogJob?.cancel()
        transitionJob?.cancel()
        adjacentEpisodesJob?.cancel()
        errorRecoveryJob?.cancel()
        liveReconnectJob?.cancel()
        cancelLiveBufferingWatchdog()
        runCatching { player.pause() }
        runCatching { player.stop() }
        runCatching { player.clearMediaItems() }

        if (liveStreamIds.isNotEmpty() || shouldSendStop) {
            GlobalScope.launch(Dispatchers.IO) {
                try {
                    liveStreamIds.forEach { repository.closeLiveStream(it) }
                    if (shouldSendStop && itemUuid != null) {
                        val pct =
                            if (!isLive && duration != C.TIME_UNSET && duration > 0L) {
                                ((position.toDouble() / duration.toDouble()) * 100.0)
                                    .toInt()
                                    .coerceIn(0, 100)
                            } else {
                                0
                            }
                        repository.postPlaybackStop(
                            itemId = itemUuid,
                            positionTicks = position * 10_000L,
                            playedPercentage = pct,
                            playSessionId = null,
                            mediaSourceId = mediaSourceId,
                            liveStreamId = liveStreamId,
                        )
                    }
                } catch (e: Throwable) {
                    Timber.e(e)
                }
            }
        }

        _uiState.update { current ->
            val shouldReplaceAlert =
                current.concurrentSessionAlert == null ||
                    !current.concurrentSessionAlert.isConcurrentStreamBlock ||
                    (isPlaceholderConcurrentAlert && !isPlaceholder)
            val nextAlert =
                if (shouldReplaceAlert) {
                    isPlaceholderConcurrentAlert = isPlaceholder
                    SessionAlertEvent.DisplayMessage(
                        header = header,
                        text = text,
                        isConcurrentStreamBlock = true,
                    )
                } else {
                    current.concurrentSessionAlert
                }
            current.copy(
                isPlaybackBlockedByLimit = true,
                concurrentSessionAlert = nextAlert,
            )
        }
    }

    fun dismissConcurrentSessionAlert() {
        val shouldExit =
            _uiState.value.concurrentSessionAlert?.isConcurrentStreamBlock == true ||
                isBlockedByConcurrentLimit
        isPlaceholderConcurrentAlert = false
        _uiState.update { it.copy(concurrentSessionAlert = null) }
        if (shouldExit) {
            eventsChannel.trySend(PlayerEvents.NavigateBack)
        }
    }

    internal fun isLocalPlaybackUri(uri: String): Boolean {
        return uri.startsWith("/") ||
            uri.startsWith("file://", ignoreCase = true) ||
            uri.startsWith("content://", ignoreCase = true)
    }

    private fun redactStreamUri(uriStr: String): String {
        if (uriStr.isBlank()) return "empty"
        if (isLocalPlaybackUri(uriStr)) {
            return "local:${uriStr.substringAfterLast('/')}"
        }
        return runCatching {
            val parsed = java.net.URI(uriStr)
            val scheme = parsed.scheme ?: "unknown"
            val host = parsed.host ?: "unknown"
            val ext =
                parsed.path
                    ?.substringAfterLast('/', "")
                    ?.substringAfterLast('.', "")
                    ?.takeIf { it.isNotBlank() }
                    ?: "none"
            "$scheme://$host/...ext=$ext"
        }.getOrElse { "remote:invalid_uri" }
    }

    private fun findInvalidResponseCodeException(
        error: Throwable?
    ): HttpDataSource.InvalidResponseCodeException? {
        var current: Throwable? = error
        val visited = mutableSetOf<Throwable>()
        while (current != null && visited.add(current)) {
            if (current is HttpDataSource.InvalidResponseCodeException) {
                return current
            }
            current = current.cause
        }
        return null
    }

    fun initializePlayer(itemId: UUID, itemKind: String, startFromBeginning: Boolean) {
        if (isBlockedByConcurrentLimit) return
        Timber.i(
            "initializePlayer start: itemId=%s, kind=%s, startFromBeginning=%b, backendPref=%s",
            itemId,
            itemKind,
            startFromBeginning,
            appPreferences.getValue(appPreferences.playerBackend),
        )
        lastLiveEpgRefreshMs = 0L
        initializeJob?.cancel()
        transitionJob?.cancel()
        adjacentEpisodesJob?.cancel()
        bufferingWatchdogJob?.cancel()
        errorRecoveryJob?.cancel()
        neighborsLoadedForItemId = null
        retriedSourceRefreshItemIds.clear()
        reportedMpvAoFailureItemKeys.clear()
        lastKnownPlaybackPositionMs = 0L
        lastStopReportedItemId = null
        appliedAutoTrackKey = null
        player.removeListener(this)
        player.addListener(this)

        initializeJob =
            viewModelScope.launch {
            if (isBlockedByConcurrentLimit) return@launch
            val startItem =
                try {
                    playlistManager.getInitialItem(
                        itemId = itemId,
                        itemKind = BaseItemKind.fromName(itemKind),
                        mediaSourceIndex = null,
                        startFromBeginning = startFromBeginning,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    when {
                        e is PlaybackBlockedException -> {
                            Timber.w(e, "Playback blocked by server (%s)", e.errorCode)
                            enforceConcurrentBlock("Límite de pantallas alcanzado", e.userMessage)
                            return@launch
                        }
                        sessionEventManager.isUnauthorizedError(e) -> {
                            Timber.w(e, "Unauthorized error during initializePlayer")
                            sessionEventManager.handleUnauthorizedError(e)
                            return@launch
                        }
                        else -> {
                            Timber.e(e)
                            Toast.makeText(application, e.localizedMessage, Toast.LENGTH_LONG).show()
                            null
                        }
                    }
                }

            if (isBlockedByConcurrentLimit) return@launch

            if (startItem == null) {
                Timber.e("No start item, stopping player initialization")
                eventsChannel.trySend(PlayerEvents.NavigateBack)
                return@launch
            }

            items = mutableListOf(startItem)
            currentMediaItemIndex = 0
            val decision = selectEngineDecision(startItem)
            val isLocalStartItem = isLocalPlaybackUri(startItem.mediaSourceUri)
            Timber.i(
                "Resolved startItem: id=%s, local=%b, liveTv=%b, source=%s, bitrate=%s, range=%s, assSubs=%b, engine=%s, uri=%s",
                startItem.itemId,
                isLocalStartItem,
                startItem.isLiveTv,
                startItem.sourceName.ifBlank { "default" },
                startItem.sourceBitrate?.toString() ?: "unknown",
                startItem.videoRangeLabel ?: "SDR",
                startItem.hasAssSubtitles,
                decision.name,
                redactStreamUri(startItem.mediaSourceUri),
            )
            if (!isLocalStartItem) {
                cacheManager?.prepareForPlayback(
                    itemId = if (startItem.isLiveTv) null else startItem.itemId,
                    clearMpvCache = decision == PlayerEngineDecision.EXOPLAYER,
                )
            }
            if (isBlockedByConcurrentLimit) return@launch
            applyDirectEngineSelection(startItem, decision)

            val mediaItems = mutableListOf<MediaItem>()
            try {
                for (item in items) {
                    mediaItems.add(item.toMediaItem())
                }
            } catch (e: Exception) {
                Timber.e(e)
            }

            val startPosition =
                if (playbackPosition == 0L) {
                    items.getOrNull(currentMediaItemIndex)?.playbackPosition ?: C.TIME_UNSET
                } else {
                    playbackPosition
                }
            playbackPosition = 0L

            if (isBlockedByConcurrentLimit) return@launch
            player.setMediaItems(mediaItems, 0, startPosition)
            player.prepare()
            player.play()
            startBufferingWatchdogIfNeeded()
        }
    }

    private fun startBufferingWatchdogIfNeeded() {
        bufferingWatchdogJob?.cancel()
        if (isBlockedByConcurrentLimit || player !is ExoPlayer || hasFailedOverToMpv) return
        bufferingWatchdogJob =
            viewModelScope.launch {
                val isLive =
                    items.getOrNull(currentMediaItemIndex)?.isLiveTv == true ||
                        _uiState.value.isLiveTv
                val baseTimeoutMs = if (isLive) 10_000L else 18_000L
                val graceMs = 8_000L
                delay(baseTimeoutMs)
                if (
                    !isBlockedByConcurrentLimit &&
                        player is ExoPlayer &&
                        !_uiState.value.fileLoaded &&
                        !hasFailedOverToMpv
                ) {
                    val bufferedAheadMs =
                        (player.bufferedPosition - player.currentPosition.coerceAtLeast(0L))
                            .coerceAtLeast(0L)
                    if (bufferedAheadMs > 500L) {
                        delay(graceMs)
                        if (
                            !isBlockedByConcurrentLimit &&
                                player is ExoPlayer &&
                                !_uiState.value.fileLoaded &&
                                !hasFailedOverToMpv
                        ) {
                            val reason = if (isLive) "LIVE_TIMEOUT_18S" else "VOD_TIMEOUT_26S"
                            Timber.w("ExoPlayer startup timed out (%s); failing over to libmpv", reason)
                            DebugTelemetry.reportPlaybackTimeout(
                                playback = buildTelemetryPlaybackContext(items.getOrNull(currentMediaItemIndex)),
                                domain = "exoplayer",
                                timeoutMs = baseTimeoutMs + graceMs,
                            )
                            failoverToMpv(reason)
                        }
                    } else {
                        val reason = if (isLive) "LIVE_TIMEOUT_10S" else "VOD_TIMEOUT_18S"
                        Timber.w("ExoPlayer startup stalled (%s); failing over to libmpv", reason)
                        DebugTelemetry.reportPlaybackTimeout(
                            playback = buildTelemetryPlaybackContext(items.getOrNull(currentMediaItemIndex)),
                            domain = "exoplayer",
                            timeoutMs = baseTimeoutMs,
                        )
                        failoverToMpv(reason)
                    }
                }
            }
    }

    private fun buildTelemetryPlaybackContext(item: PlayerItem?): TelemetryPlaybackContext? {
        val target = item ?: items.getOrNull(currentMediaItemIndex) ?: return null
        val playMethod =
            when {
                isLocalPlaybackUri(target.mediaSourceUri) -> "LocalDownload"
                target.isLiveTv -> "LiveTv"
                else -> "DirectPlay"
            }
        return TelemetryPlaybackContext(
            itemId = target.itemId.toString(),
            itemName = target.name,
            playMethod = playMethod,
            videoCodec = target.videoCodec,
            audioCodec = target.audioCodec,
            isDolbyVision = target.isDolbyVision,
        )
    }

    private fun extractHttpStatusCode(error: PlaybackException): Int? {
        var cause: Throwable? = error.cause
        var depth = 0
        while (cause != null && depth < 6) {
            if (cause is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                return cause.responseCode
            }
            cause = cause.cause
            depth++
        }
        return null
    }

    private fun failoverToMpv(reason: String) {
        if (isBlockedByConcurrentLimit || hasFailedOverToMpv || player !is ExoPlayer) return
        hasFailedOverToMpv = true
        mpvFallbackReason = reason
        bufferingWatchdogJob?.cancel()
        transitionJob?.cancel()
        adjacentEpisodesJob?.cancel()

        val oldPlayer = player
        val currentMediaId = oldPlayer.currentMediaItem?.mediaId
        val targetItem =
            items.firstOrNull { it.itemId.toString() == currentMediaId }
                ?: items.getOrNull(oldPlayer.currentMediaItemIndex)
                ?: items.firstOrNull { it.itemId == _uiState.value.currentItemId }
                ?: items.firstOrNull()
        val resumePos = resolveResumePositionMs(oldPlayer, targetItem)
        Timber.w(
            "failoverToMpv: reason=%s, itemId=%s, liveTv=%b, resumePosMs=%d",
            reason,
            targetItem?.itemId?.toString() ?: "unknown",
            targetItem?.isLiveTv == true,
            resumePos,
        )
        DebugTelemetry.reportPlayerFailover(
            playback = buildTelemetryPlaybackContext(targetItem),
            reason = reason,
            fromDomain = "exoplayer",
            toDomain = "libmpv",
        )

        val mpvPlayer =
            runCatching { buildMpvPlayer(isLiveTvMode = targetItem?.isLiveTv == true) }
                .getOrElse { error ->
                    Timber.e(error, "MPV failover failed during buildMpvPlayer")
                    Toast.makeText(
                            application,
                            "Error al iniciar libmpv",
                            Toast.LENGTH_LONG,
                        )
                        .show()
                    return
                }
        player = mpvPlayer
        appliedSessionTrackKey = null
        appliedAutoTrackKey = null
        neighborsLoadedForItemId = null
        player.addListener(this)
        handOffSupersededPlayer(oldPlayer, mpvPlayer)

        if (targetItem?.isLiveTv == true) {
            playbackSpeed = 1f
            activePlaybackSpeed = 1f
            _uiState.update { it.copy(playbackSpeed = 1f) }
        } else {
            activePlaybackSpeed = playbackSpeed
            if (activePlaybackSpeed != 1f) {
                mpvPlayer.setPlaybackSpeed(activePlaybackSpeed)
            }
        }

        if (targetItem != null) {
            items = mutableListOf(targetItem)
            currentMediaItemIndex = 0
            playlistManager.resetLoadedNeighbors(targetItem.itemId)
            player.setMediaItems(mutableListOf(targetItem.toMediaItem()), 0, resumePos)
            player.prepare()
            player.play()
        }

        Toast.makeText(
                application,
                "Reproductor conmutado",
                Toast.LENGTH_SHORT,
            )
            .show()
    }

    private fun PlayerItem.toMediaItem(): MediaItem {
        val streamUrl = mediaSourceUri
        val mediaSubtitles = externalSubtitles.map { externalSubtitle ->
            MediaItem.SubtitleConfiguration.Builder(externalSubtitle.uri)
                .setLabel(
                    externalSubtitle.title.ifBlank { application.getString(R.string.external) }
                )
                .setMimeType(externalSubtitle.mimeType)
                .setLanguage(externalSubtitle.language)
                .build()
        }

        Timber.d("Stream uri: %s", redactStreamUri(streamUrl))
        val isHlsLive = isLiveTv
        val mediaItemBuilder =
            MediaItem.Builder()
                .setMediaId(itemId.toString())
                .apply {
                    if (streamUrl.startsWith("/")) {
                        setUri(Uri.fromFile(File(streamUrl)))
                    } else {
                        setUri(streamUrl)
                    }
                }
                .setMediaMetadata(MediaMetadata.Builder().setTitle(name).build())
                .setSubtitleConfigurations(mediaSubtitles)
        if (streamUrl.contains(".m3u8", ignoreCase = true)) {
            mediaItemBuilder.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
        }
        if (isHlsLive) {
            mediaItemBuilder.setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(30_000L)
                    .setMinOffsetMs(15_000L)
                    .setMaxOffsetMs(60_000L)
                    .setMinPlaybackSpeed(0.97f)
                    .setMaxPlaybackSpeed(1.03f)
                    .build()
            )
        }
        val mediaItem = mediaItemBuilder.build()

        return mediaItem
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun releasePlayer() {
        val mediaId = player.currentMediaItem?.mediaId
        val itemUuid = mediaId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val position =
            player.currentPosition.takeIf { it != C.TIME_UNSET && it >= 0L }
                ?: lastKnownPlaybackPositionMs.takeIf { it > 0L }
                ?: 0L
        val duration = player.duration
        val liveStreamIds = items.mapNotNull { it.liveStreamId }.distinct()
        val isLive = _uiState.value.isLiveTv
        val currentItem =
            items.firstOrNull { it.itemId == itemUuid } ?: items.getOrNull(currentMediaItemIndex)
        val mediaSourceId = currentItem?.mediaSourceId?.takeIf { it.isNotBlank() }
        val liveStreamId = currentItem?.liveStreamId
        val shouldSendStop = itemUuid != null && lastStopReportedItemId != itemUuid
        if (shouldSendStop) {
            lastStopReportedItemId = itemUuid
        }
        if (liveStreamIds.isNotEmpty() || shouldSendStop) {
            GlobalScope.launch(Dispatchers.IO) {
                try {
                    liveStreamIds.forEach { repository.closeLiveStream(it) }
                    if (shouldSendStop && itemUuid != null) {
                        Timber.d("Sending playback stop")
                        val pct =
                            if (!isLive && duration != C.TIME_UNSET && duration > 0L) {
                                ((position.toDouble() / duration.toDouble()) * 100.0)
                                    .toInt()
                                    .coerceIn(0, 100)
                            } else {
                                0
                            }
                        repository.postPlaybackStop(
                            itemId = itemUuid,
                            positionTicks = position.times(10000),
                            playedPercentage = pct,
                            playSessionId = null,
                            mediaSourceId = mediaSourceId,
                            liveStreamId = liveStreamId,
                        )
                    }
                } catch (e: Throwable) {
                    Timber.e(e)
                }
            }
        }

        initializeJob?.cancel()
        transitionJob?.cancel()
        adjacentEpisodesJob?.cancel()
        bufferingWatchdogJob?.cancel()
        errorRecoveryJob?.cancel()
        liveReconnectJob?.cancel()
        cancelLiveBufferingWatchdog()
        _uiState.update { it.copy(currentTrickplay = null) }
        playWhenReady = false
        playbackPosition = 0L
        currentMediaItemIndex = 0
        player.removeListener(this)
        player.release()
    }

    fun updatePlaybackProgress() {
        if (isBlockedByConcurrentLimit) return
        Timber.d("Updating playback progress")
        viewModelScope.launch(Dispatchers.Main) {
            if (isBlockedByConcurrentLimit) return@launch
            val pos = player.currentPosition
            if (pos != C.TIME_UNSET && pos >= 0L) {
                savedStateHandle["position"] = pos
                if (pos > 0L) {
                    lastKnownPlaybackPositionMs = pos
                }
            }
            if (_uiState.value.isLiveTv) {
                val nowMs = System.currentTimeMillis()
                _uiState.update { it.copy(epgNowEpochSec = nowMs / 1000L) }
                val state = _uiState.value
                val channel = state.currentChannel
                val channelId = channel?.id ?: state.currentItemId
                val nowDateTime = java.time.LocalDateTime.now()
                val hasChannel = channel != null
                val hasCurrentProgram = channel?.currentProgram != null
                val needsStandardEpgRefresh =
                    (nowMs - lastLiveEpgRefreshMs >= LIVE_EPG_REFRESH_INTERVAL_MS) &&
                        (!hasChannel ||
                            channel?.currentProgram?.endDate?.let { !nowDateTime.isBefore(it) } ==
                                true ||
                            (hasCurrentProgram && channel?.nextProgram == null))
                val needsEmptyProgramEpgRefresh =
                    hasChannel &&
                        !hasCurrentProgram &&
                        (nowMs - lastLiveEpgRefreshMs >= LIVE_EPG_EMPTY_REFRESH_INTERVAL_MS)
                val needsEpgRefresh =
                    channelId != null && (needsStandardEpgRefresh || needsEmptyProgramEpgRefresh)
                if (needsEpgRefresh) {
                    lastLiveEpgRefreshMs = nowMs
                    val refreshed =
                        runCatching { repository.getLiveTvChannel(channelId) }.getOrNull()
                    if (refreshed != null) {
                        _uiState.update { current ->
                            val updatedChannel =
                                if (current.currentChannel?.id == refreshed.id) {
                                    refreshed.copy(
                                        favorite =
                                            current.isCurrentItemFavorite || refreshed.favorite
                                    )
                                } else {
                                    refreshed
                                }
                            val isStillCurrentChannel =
                                current.currentChannel?.id == refreshed.id ||
                                    current.currentItemId == refreshed.id
                            current.copy(
                                currentChannel =
                                    if (isStillCurrentChannel) updatedChannel
                                    else current.currentChannel,
                                liveChannels =
                                    current.liveChannels.map { ch ->
                                        if (ch.id == refreshed.id) updatedChannel else ch
                                    },
                            )
                        }
                    }
                }
            }
            if (
                !isBlockedByConcurrentLimit &&
                    player.currentMediaItem != null &&
                    player.currentMediaItem!!.mediaId.isNotEmpty()
            ) {
                val itemId = UUID.fromString(player.currentMediaItem!!.mediaId)
                val currentItem =
                    items.firstOrNull { it.itemId == itemId }
                        ?: items.getOrNull(currentMediaItemIndex)
                val safePos =
                    player.currentPosition.takeIf { it != C.TIME_UNSET && it >= 0L } ?: 0L
                val safeDuration =
                    player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
                checkAndTriggerNextEpisodeAutoDownload(
                    episodeId = itemId,
                    positionMs = safePos,
                    durationMs = safeDuration,
                    inOutroSegment = false,
                )
                try {
                    repository.postPlaybackProgress(
                        itemId = itemId,
                        positionTicks =
                            if (_uiState.value.isLiveTv) 0L else safePos.times(10000),
                        isPaused = !player.isPlaying,
                        playSessionId = null,
                        mediaSourceId = currentItem?.mediaSourceId?.takeIf { it.isNotBlank() },
                        liveStreamId = currentItem?.liveStreamId,
                    )
                } catch (e: Exception) {
                    Timber.e(e)
                }
            }
        }
    }

    fun updateCurrentSegment() {
        if (currentMediaItemSegments.isEmpty()) {
            return
        }
        Timber.d("Updating current segment")
        viewModelScope.launch(Dispatchers.Main) {
            if (currentMediaItemSegments.isEmpty()) {
                return@launch
            }

            val milliSeconds = player.currentPosition

            // Get current segment, - 100 milliseconds to avoid showing button after segment ends
            val currentSegment = currentMediaItemSegments.find { segment ->
                milliSeconds in segment.startTicks..<(segment.endTicks - 100L)
            }

            if (currentSegment == null) {
                // Remove button if not pressed and there is no current segment
                if (_uiState.value.currentSegment != null) {
                    _uiState.update { it.copy(currentSegment = null) }
                }
                return@launch
            }

            Timber.tag("SegmentInfo").d("currentSegment: %s", currentSegment)

            if (currentSegment.type == JellyxSegmentType.OUTRO) {
                val mediaId = runCatching { player.currentMediaItem?.mediaId }.getOrNull()
                val episodeId =
                    mediaId?.takeIf { it.isNotEmpty() }?.let {
                        runCatching { UUID.fromString(it) }.getOrNull()
                    }
                val safeDuration =
                    player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
                if (episodeId != null && milliSeconds != C.TIME_UNSET && milliSeconds >= 0L) {
                    checkAndTriggerNextEpisodeAutoDownload(
                        episodeId = episodeId,
                        positionMs = milliSeconds,
                        durationMs = safeDuration,
                        inOutroSegment = true,
                    )
                }
            }

            if (
                segmentsAutoSkip &&
                    segmentsAutoSkipTypes.contains(currentSegment.type.toString()) &&
                    (segmentsAutoSkipMode == Constants.PlayerMediaSegmentsAutoSkip.ALWAYS ||
                        (segmentsAutoSkipMode == Constants.PlayerMediaSegmentsAutoSkip.PIP &&
                            isInPictureInPictureMode))
            ) {
                // Auto Skip segment
                skipSegment(currentSegment)
            } else if (segmentsSkipButtonTypes.contains(currentSegment.type.toString())) {
                // Skip Button segment
                _uiState.update {
                    it.copy(
                        currentSegment = currentSegment,
                        currentSkipButtonStringRes = getSkipButtonTextStringId(currentSegment),
                    )
                }
            } else {
                _uiState.update { it.copy(currentSegment = null) }
            }
        }
    }

    internal fun checkAndTriggerNextEpisodeAutoDownload(
        episodeId: UUID,
        positionMs: Long,
        durationMs: Long,
        inOutroSegment: Boolean = false,
    ) {
        val autoDownloader = nextEpisodeAutoDownloader ?: return
        if (!player.isPlaying) return
        val state = _uiState.value
        if (state.isLiveTv) return
        val seriesId = state.currentSeriesId ?: return
        val seasonId = state.currentSeasonId ?: return
        if (durationMs <= 0L || positionMs < 0L) return
        if (episodeId in autoDownloadTriggeredEpisodeIds) return

        val watchedEnough =
            positionMs >= 30_000L || (positionMs * 100L / durationMs) >= 25L
        if (!watchedEnough) return

        val triggerMinutes =
            appPreferences
                .getValue(appPreferences.autoDownloadTriggerMinutes)
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
                ?: 5L
        val triggerWindowMs = triggerMinutes * 60_000L
        val remainingMs = durationMs - positionMs
        val shouldTrigger = remainingMs in 0L..triggerWindowMs || inOutroSegment
        if (!shouldTrigger) return

        val currentItem = items.firstOrNull { it.itemId == episodeId }
        val seasonNumber =
            currentItem?.parentIndexNumber
                ?: state.seasonEpisodes.firstOrNull { it.id == episodeId }?.parentIndexNumber
                ?: return
        val episodeNumber =
            currentItem?.indexNumber
                ?: state.seasonEpisodes.firstOrNull { it.id == episodeId }?.indexNumber
                ?: return

        autoDownloadTriggeredEpisodeIds.add(episodeId)
        viewModelScope.launch {
            autoDownloader.onEpisodePlaybackProgress(
                episodeId = episodeId,
                seriesId = seriesId,
                seasonId = seasonId,
                currentSeasonNumber = seasonNumber,
                currentEpisodeNumber = episodeNumber,
                positionMs = positionMs,
                durationMs = durationMs,
            )
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (isBlockedByConcurrentLimit) return
        Timber.d("Playing MediaItem: ${mediaItem?.mediaId}")
        currentMediaItemSegments = emptyList()
        appliedSessionTrackKey = null
        appliedAutoTrackKey = null
        lastStopReportedItemId = null
        neighborsLoadedForItemId = null
        clearStaleTrackOverrides()
        savedStateHandle["mediaItemIndex"] = player.currentMediaItemIndex
        transitionJob?.cancel()
        adjacentEpisodesJob?.cancel()
        transitionJob =
            viewModelScope.launch {
                try {
                    val targetMediaId = mediaItem?.mediaId ?: player.currentMediaItem?.mediaId
                    val item =
                        items.firstOrNull { it.itemId.toString() == targetMediaId }
                            ?: items.getOrNull(player.currentMediaItemIndex)
                            ?: return@launch

                    currentMediaItemIndex = items.indexOf(item).coerceAtLeast(0)
                    if (
                        player is ExoPlayer &&
                            !hasFailedOverToMpv &&
                            selectEngineDecision(item) == PlayerEngineDecision.MPV_ASS_SUBTITLES
                    ) {
                        applyDirectEngineSelection(item, PlayerEngineDecision.MPV_ASS_SUBTITLES)
                        if (player is MPVPlayer) {
                            items = mutableListOf(item)
                            currentMediaItemIndex = 0
                            playlistManager.resetLoadedNeighbors(item.itemId)
                            player.setMediaItems(
                                mutableListOf(item.toMediaItem()),
                                0,
                                item.playbackPosition,
                            )
                            player.prepare()
                            player.play()
                            return@launch
                        }
                    }
                    lastKnownPlaybackPositionMs =
                        item.playbackPosition.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L
                    savedStateHandle["position"] = lastKnownPlaybackPositionMs
                    val itemTitle =
                        if (item.parentIndexNumber != null && item.indexNumber != null) {
                            if (item.indexNumberEnd == null) {
                                "S${item.parentIndexNumber}:E${item.indexNumber} - ${item.name}"
                            } else {
                                "S${item.parentIndexNumber}:E${item.indexNumber}-${item.indexNumberEnd} - ${item.name}"
                            }
                        } else {
                            item.name
                        }
                    playlistManager.setCurrentMediaItemIndex(item.itemId)
                    val activeChannel =
                        if (item.isLiveTv) playlistManager.getCurrentChannel() else null
                    val allLiveChannels =
                        if (item.isLiveTv) playlistManager.getLiveChannels() else emptyList()
                    val seasonAndSeries =
                        if (!item.isLiveTv) playlistManager.getCurrentEpisodeSeasonAndSeries()
                        else null
                    val seasonEpisodes =
                        if (!item.isLiveTv) playlistManager.getSeasonEpisodes() else emptyList()

                    _uiState.update {
                        it.copy(
                            currentItemTitle = itemTitle,
                            currentSegment = null,
                            currentChapters = item.chapters,
                            fileLoaded = false,
                            currentItemId = item.itemId,
                            playbackEnded = false,
                            similarItems = emptyList(),
                            isLiveTv = item.isLiveTv,
                            liveChannels = allLiveChannels,
                            currentChannel = activeChannel,
                            isCurrentItemFavorite = activeChannel?.favorite ?: false,
                            isReconnectingLive = false,
                            currentSeasonId = seasonAndSeries?.first,
                            currentSeriesId = seasonAndSeries?.second,
                            seasonEpisodes = seasonEpisodes,
                            hasNextEpisode =
                                player.hasNextMediaItem() ||
                                    currentMediaItemIndex < items.lastIndex,
                        )
                    }
                    startBufferingWatchdogIfNeeded()
                    val isLocalPlayback = isLocalPlaybackUri(item.mediaSourceUri)
                    if (!isLocalPlayback) {
                        cacheManager?.prepareForPlayback(
                            itemId = if (item.isLiveTv) null else item.itemId,
                            clearMpvCache = player !is MPVPlayer,
                        )
                    }

                    if (!item.isLiveTv && !isLocalPlayback) {
                        launch {
                            val currentItem =
                                runCatching { repository.getItem(item.itemId) }.getOrNull()
                            val similar =
                                runCatching {
                                        repository.getSimilarItems(item.itemId, limit = 4)
                                    }
                                    .getOrDefault(emptyList())
                            _uiState.update {
                                it.copy(
                                    isCurrentItemFavorite = currentItem?.favorite ?: false,
                                    similarItems = similar,
                                )
                            }
                        }
                    } else if (!item.isLiveTv) {
                        launch {
                            val localItem =
                                runCatching {
                                        repository.getLocalMovie(item.itemId)
                                            ?: repository.getLocalEpisode(item.itemId)
                                    }
                                    .getOrNull()
                            if (localItem != null) {
                                _uiState.update {
                                    it.copy(isCurrentItemFavorite = localItem.favorite)
                                }
                            }
                        }
                    }

                    launch {
                        runCatching {
                            repository.postPlaybackStart(
                                itemId = item.itemId,
                                playSessionId = null,
                                mediaSourceId = item.mediaSourceId.takeIf { it.isNotBlank() },
                                liveStreamId = item.liveStreamId,
                            )
                        }
                    }

                    if (!item.isLiveTv && (segmentsSkipButton || segmentsAutoSkip)) {
                        getSegments(item.itemId, isLocalPlayback = isLocalPlayback)
                    }

                    if (!item.isLiveTv && appPreferences.getValue(appPreferences.playerTrickplay)) {
                        launch { runCatching { getTrickplay(item) } }
                    }

                    Timber.tag("PlayerItems").d(items.map { it.indexNumber }.toString())
                } catch (e: Exception) {
                    Timber.e(e)
                }
            }
    }

    private fun loadAdjacentEpisodesIfNeeded() {
        if (_uiState.value.isLiveTv) return
        val activeMediaId = player.currentMediaItem?.mediaId ?: return
        val activeItemId = runCatching { UUID.fromString(activeMediaId) }.getOrNull() ?: return
        val isActiveMatched =
            items.getOrNull(currentMediaItemIndex)?.itemId == activeItemId ||
                player.currentMediaItem?.mediaId == activeMediaId
        if (!isActiveMatched) return
        if (neighborsLoadedForItemId == activeItemId) return
        neighborsLoadedForItemId = activeItemId

        adjacentEpisodesJob?.cancel()
        adjacentEpisodesJob =
            viewModelScope.launch {
            if (!isActive || isBlockedByConcurrentLimit) return@launch
            var insertedNext = false
            val nextItem = playlistManager.getNextPlayerItem()
            if (!isActive || isBlockedByConcurrentLimit) return@launch
            if (
                nextItem != null &&
                    (items.getOrNull(currentMediaItemIndex)?.itemId == activeItemId ||
                        player.currentMediaItem?.mediaId == activeMediaId) &&
                    items.none { it.itemId == nextItem.itemId }
            ) {
                val currentIdx = items.indexOfFirst { it.itemId == activeItemId }
                if (currentIdx >= 0) {
                    items.add(currentIdx + 1, nextItem)
                    player.addMediaItem(currentIdx + 1, nextItem.toMediaItem())
                    insertedNext = true
                    _uiState.update { it.copy(hasNextEpisode = true) }
                }
            }

            val previousItem = playlistManager.getPreviousPlayerItem()
            if (!isActive || isBlockedByConcurrentLimit) return@launch
            if (
                previousItem != null &&
                    (items.getOrNull(currentMediaItemIndex)?.itemId == activeItemId ||
                        player.currentMediaItem?.mediaId == activeMediaId) &&
                    items.none { it.itemId == previousItem.itemId }
            ) {
                val currentIdx = items.indexOfFirst { it.itemId == activeItemId }
                if (currentIdx >= 0) {
                    items.add(currentIdx, previousItem)
                    player.addMediaItem(currentIdx, previousItem.toMediaItem())
                    currentMediaItemIndex =
                        items.indexOfFirst { it.itemId == activeItemId }.coerceAtLeast(0)
                }
            }

            if (!insertedNext) {
                val hasNext =
                    player.hasNextMediaItem() ||
                        items.indexOfFirst { it.itemId == activeItemId }.let { idx ->
                            idx >= 0 && idx < items.lastIndex
                        }
                _uiState.update { it.copy(hasNextEpisode = hasNext) }
            }
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (isBlockedByConcurrentLimit) return
        if (!playWhenReady) {
            cancelLiveBufferingWatchdog()
        } else if (
            _uiState.value.isLiveTv && player.playbackState == ExoPlayer.STATE_BUFFERING
        ) {
            startLiveBufferingWatchdog()
        }
        // Report playback stopped for current item and transition to the next one
        if (
            !playWhenReady &&
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM &&
                player.playbackState == ExoPlayer.STATE_READY
        ) {
            viewModelScope.launch {
                val mediaId = player.currentMediaItem?.mediaId
                val itemUuid = mediaId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                val position =
                    player.currentPosition.takeIf { it != C.TIME_UNSET && it >= 0L } ?: 0L
                val duration = player.duration
                if (itemUuid != null && lastStopReportedItemId != itemUuid) {
                    lastStopReportedItemId = itemUuid
                    val currentItem =
                        items.firstOrNull { it.itemId == itemUuid }
                            ?: items.getOrNull(currentMediaItemIndex)
                    val pct =
                        if (duration != C.TIME_UNSET && duration > 0L) {
                            ((position.toDouble() / duration.toDouble()) * 100.0)
                                .toInt()
                                .coerceIn(0, 100)
                        } else {
                            100
                        }
                    try {
                        repository.postPlaybackStop(
                            itemId = itemUuid,
                            positionTicks = position.times(10000),
                            playedPercentage = pct,
                            playSessionId = null,
                            mediaSourceId = currentItem?.mediaSourceId?.takeIf { it.isNotBlank() },
                            liveStreamId = currentItem?.liveStreamId,
                        )
                    } catch (e: Exception) {
                        Timber.e(e)
                    }
                }
                player.seekToNextMediaItem()
                player.play()
            }
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    override fun onPlaybackStateChanged(state: Int) {
        var stateString = "UNKNOWN_STATE             -"
        when (state) {
            ExoPlayer.STATE_IDLE -> {
                stateString = "ExoPlayer.STATE_IDLE      -"
                cancelLiveBufferingWatchdog()
            }
            ExoPlayer.STATE_BUFFERING -> {
                stateString = "ExoPlayer.STATE_BUFFERING -"
                if (_uiState.value.isLiveTv && player.playWhenReady && !isBlockedByConcurrentLimit) {
                    startLiveBufferingWatchdog()
                } else {
                    cancelLiveBufferingWatchdog()
                }
            }
            ExoPlayer.STATE_READY -> {
                stateString = "ExoPlayer.STATE_READY     -"
                if (isBlockedByConcurrentLimit) return
                val isInitialReady = !_uiState.value.fileLoaded
                bufferingWatchdogJob?.cancel()
                cancelLiveBufferingWatchdog()
                liveReconnectJob?.cancel()
                if (player.isPlaying) {
                    liveReconnectAttempts = 0
                }
                _uiState.update { it.copy(fileLoaded = true, isReconnectingLive = false) }
                if (isInitialReady) {
                    Timber.i(
                        "Playback STATE_READY: engine=%s, itemId=%s, liveTv=%b, posMs=%d, durationMs=%d",
                        player::class.java.simpleName,
                        _uiState.value.currentItemId?.toString() ?: "unknown",
                        _uiState.value.isLiveTv,
                        player.currentPosition,
                        player.duration,
                    )
                }
                reportMpvAudioInitFailureIfNeeded()
                loadAdjacentEpisodesIfNeeded()
            }
            ExoPlayer.STATE_ENDED -> {
                stateString = "ExoPlayer.STATE_ENDED     -"
                if (isBlockedByConcurrentLimit) return
                cancelLiveBufferingWatchdog()
                if (_uiState.value.isLiveTv) {
                    attemptLiveAutoReconnect("stream reported STATE_ENDED")
                } else {
                    val mediaId = player.currentMediaItem?.mediaId
                    val itemUuid =
                        mediaId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                            ?: _uiState.value.currentItemId
                    if (itemUuid != null && lastStopReportedItemId != itemUuid) {
                        lastStopReportedItemId = itemUuid
                        val durationMs =
                            player.duration.takeIf { it != C.TIME_UNSET && it > 0L }
                                ?: player.currentPosition.takeIf { it != C.TIME_UNSET && it >= 0L }
                                ?: lastKnownPlaybackPositionMs.takeIf { it > 0L }
                                ?: 0L
                        val durationTicks = durationMs * 10_000L
                        val currentItem =
                            items.firstOrNull { it.itemId == itemUuid }
                                ?: items.getOrNull(currentMediaItemIndex)
                        val mediaSourceId = currentItem?.mediaSourceId?.takeIf { it.isNotBlank() }
                        val liveStreamId = currentItem?.liveStreamId
                        GlobalScope.launch(Dispatchers.IO) {
                            runCatching {
                                repository.postPlaybackStop(
                                    itemId = itemUuid,
                                    positionTicks = durationTicks,
                                    playedPercentage = 100,
                                    playSessionId = null,
                                    mediaSourceId = mediaSourceId,
                                    liveStreamId = liveStreamId,
                                )
                            }.onFailure { Timber.e(it, "Failed to report playback stop on STATE_ENDED") }
                        }
                    }
                    if (_uiState.value.similarItems.isNotEmpty()) {
                        _uiState.update { it.copy(playbackEnded = true) }
                    } else {
                        eventsChannel.trySend(PlayerEvents.NavigateBack)
                    }
                }
            }
        }
        Timber.d("Changed player state to $stateString")
    }

    private fun reportMpvAudioInitFailureIfNeeded() {
        if (isUsingTestPlayer) return
        val mpvPlayer = player as? MPVPlayer ?: return
        val hasAudioTrack =
            player.currentTracks.groups.any { it.type == C.TRACK_TYPE_AUDIO }
        val itemKey =
            player.currentMediaItem?.mediaId
                ?: _uiState.value.currentItemId?.toString()
                ?: "unknown"
        if (
            hasAudioTrack &&
                mpvPlayer.getPlaybackStats()?.audioOutput.isNullOrBlank() &&
                reportedMpvAoFailureItemKeys.add(itemKey)
        ) {
            Timber.w(
                "MPV audio output failed to initialize (current-ao=null) despite audio tracks present"
            )
            val currentItem =
                items.firstOrNull { it.itemId.toString() == itemKey }
                    ?: items.getOrNull(currentMediaItemIndex)
            DebugTelemetry.reportPlaybackError(
                playback = buildTelemetryPlaybackContext(currentItem),
                error =
                    TelemetryErrorContext(
                        code = "MPV_AO_INIT_FAILED",
                        message =
                            "MPV audio output failed to initialize (current-ao=null) despite audio tracks present",
                        domain = "libmpv",
                        isFatal = false,
                    ),
            )
        }
    }

    internal fun resolveResumePositionMs(currentPlayer: Player, targetItem: PlayerItem?): Long {
        val rawPosition = currentPlayer.currentPosition
        val savedPosition = savedStateHandle.get<Long>("position")
        return when {
            rawPosition > 0L && rawPosition != C.TIME_UNSET -> rawPosition
            lastKnownPlaybackPositionMs > 0L -> lastKnownPlaybackPositionMs
            savedPosition != null && savedPosition > 0L && savedPosition != C.TIME_UNSET ->
                savedPosition
            targetItem != null &&
                targetItem.playbackPosition > 0L &&
                targetItem.playbackPosition != C.TIME_UNSET -> targetItem.playbackPosition
            else -> 0L
        }
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        if (
            reason == Player.DISCONTINUITY_REASON_SEEK &&
                newPosition.positionMs >= 0L &&
                newPosition.positionMs != C.TIME_UNSET
        ) {
            lastKnownPlaybackPositionMs = newPosition.positionMs
            savedStateHandle["position"] = newPosition.positionMs
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        super.onPlayerError(error)
        if (isBlockedByConcurrentLimit) return
        val httpError = findInvalidResponseCodeException(error.cause)
        Timber.e(
            error,
            "Playback error in engine=%s, code=%s (%d), httpStatus=%s, itemId=%s, liveTv=%b",
            player::class.java.simpleName,
            error.errorCodeName,
            error.errorCode,
            httpError?.responseCode?.toString() ?: "none",
            _uiState.value.currentItemId?.toString() ?: "unknown",
            _uiState.value.isLiveTv,
        )
        if (httpError != null) {
            when (httpError.responseCode) {
                401 -> {
                    Timber.w("HTTP 401 during playback; revoking session without failover")
                    sessionEventManager.handleUnauthorizedError(error)
                    return
                }
                403 -> {
                    Timber.w("HTTP 403 during playback; enforcing block without failover")
                    enforceConcurrentBlock(
                        header = "Reproducción restringida",
                        text =
                            "El servidor rechazó la reproducción (HTTP 403). Verifica tu límite de pantallas simultáneas o tu sesión.",
                    )
                    return
                }
            }
        }
        cancelLiveBufferingWatchdog()
        if (_uiState.value.isLiveTv && !isBlockedByConcurrentLimit) {
            if (attemptLiveAutoReconnect("playback error (${error.errorCodeName})")) {
                return
            }
        }

        val currentMediaId =
            player.currentMediaItem?.mediaId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?: _uiState.value.currentItemId
                ?: items.getOrNull(currentMediaItemIndex)?.itemId

        val errorDomain = if (player is MPVPlayer) "libmpv" else "exoplayer"
        val errorItem =
            items.firstOrNull { it.itemId == currentMediaId }
                ?: items.getOrNull(currentMediaItemIndex)
        DebugTelemetry.reportPlaybackError(
            playback = buildTelemetryPlaybackContext(errorItem),
            error =
                TelemetryErrorContext(
                    code = error.errorCodeName,
                    message = error.localizedMessage ?: error.message ?: error.errorCodeName,
                    domain = errorDomain,
                    httpStatus = extractHttpStatusCode(error),
                    isFatal = player is MPVPlayer || hasFailedOverToMpv,
                ),
            throwable = error,
        )

        if (error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE) {
            val targetItem = items.firstOrNull { it.itemId == currentMediaId }
            val resumePos = resolveResumePositionMs(player, targetItem)
            DebugTelemetry.reportSeekAnomaly(
                playback = buildTelemetryPlaybackContext(errorItem),
                domain = errorDomain,
                requestedMs = resumePos,
                actualMs = player.currentPosition.coerceAtLeast(0L),
                isSeekable = player.isCurrentMediaItemSeekable,
                reason = error.errorCodeName,
            )
        }

        val isRecoverableHttpOrNetworkError =
            error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED

        if (
            !_uiState.value.isLiveTv &&
                currentMediaId != null &&
                isRecoverableHttpOrNetworkError &&
                currentMediaId !in retriedSourceRefreshItemIds
        ) {
            retriedSourceRefreshItemIds.add(currentMediaId)
            val targetItem = items.firstOrNull { it.itemId == currentMediaId }
            val resumePos = resolveResumePositionMs(player, targetItem)
            bufferingWatchdogJob?.cancel()
            adjacentEpisodesJob?.cancel()
            errorRecoveryJob?.cancel()
            errorRecoveryJob =
                viewModelScope.launch {
                    val refreshedItem =
                        try {
                            playlistManager.refreshItemSource(currentMediaId, resumePos)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.w(e, "Source refresh failed")
                            null
                        }
                    if (!isActive) return@launch
                    if (refreshedItem != null) {
                        cacheManager?.evictItemSync(currentMediaId)
                        items = mutableListOf(refreshedItem)
                        currentMediaItemIndex = 0
                        neighborsLoadedForItemId = null
                        playlistManager.resetLoadedNeighbors(currentMediaId)
                        player.setMediaItems(mutableListOf(refreshedItem.toMediaItem()), 0, resumePos)
                        player.prepare()
                        player.play()
                        startBufferingWatchdogIfNeeded()
                        return@launch
                    }
                    if (player is ExoPlayer && !hasFailedOverToMpv) {
                        failoverToMpv(error.errorCodeName)
                    }
                }
            return
        }

        if (player is ExoPlayer && !hasFailedOverToMpv) {
            failoverToMpv(error.errorCodeName)
        } else {
            Toast.makeText(
                    application,
                    error.localizedMessage ?: "Error de reproducción (${error.errorCodeName})",
                    Toast.LENGTH_LONG,
                )
                .show()
        }
    }

    fun toggleCurrentItemFavorite() {
        val itemId = _uiState.value.currentItemId ?: return
        val newFavorite = !_uiState.value.isCurrentItemFavorite
        val isLive = _uiState.value.isLiveTv
        if (isLive) {
            val updatedChannels = playlistManager.updateChannelFavorite(itemId, newFavorite)
            _uiState.update {
                it.copy(
                    isCurrentItemFavorite = newFavorite,
                    liveChannels = updatedChannels,
                    currentChannel =
                        updatedChannels.firstOrNull { ch -> ch.id == itemId } ?: it.currentChannel,
                )
            }
        } else {
            _uiState.update { it.copy(isCurrentItemFavorite = newFavorite) }
        }
        viewModelScope.launch {
            runCatching {
                    if (newFavorite) {
                        repository.markAsFavorite(itemId)
                    } else {
                        repository.unmarkAsFavorite(itemId)
                    }
                }
                .onFailure {
                    Timber.e(it, "Failed to toggle favorite for %s", itemId)
                    if (isLive) {
                        val revertedChannels =
                            playlistManager.updateChannelFavorite(itemId, !newFavorite)
                        _uiState.update { state ->
                            state.copy(
                                isCurrentItemFavorite = !newFavorite,
                                liveChannels = revertedChannels,
                                currentChannel =
                                    revertedChannels.firstOrNull { ch -> ch.id == itemId }
                                        ?: state.currentChannel,
                            )
                        }
                    } else {
                        _uiState.update { state -> state.copy(isCurrentItemFavorite = !newFavorite) }
                    }
                }
        }
    }

    fun toggleChannelFavorite(channelId: UUID) {
        val currentChannels = _uiState.value.liveChannels
        val target = currentChannels.firstOrNull { it.id == channelId } ?: return
        val newFavorite = !target.favorite
        val updatedChannels = playlistManager.updateChannelFavorite(channelId, newFavorite)
        _uiState.update { state ->
            state.copy(
                liveChannels = updatedChannels,
                currentChannel =
                    if (state.currentChannel?.id == channelId) {
                        updatedChannels.firstOrNull { it.id == channelId }
                    } else {
                        state.currentChannel
                    },
                isCurrentItemFavorite =
                    if (state.currentItemId == channelId) newFavorite else state.isCurrentItemFavorite,
            )
        }
        viewModelScope.launch {
            runCatching {
                    if (newFavorite) {
                        repository.markAsFavorite(channelId)
                    } else {
                        repository.unmarkAsFavorite(channelId)
                    }
                }
                .onFailure { error ->
                    Timber.e(error, "Failed to toggle favorite for channel %s", channelId)
                    val revertedChannels =
                        playlistManager.updateChannelFavorite(channelId, !newFavorite)
                    _uiState.update { state ->
                        state.copy(
                            liveChannels = revertedChannels,
                            currentChannel =
                                if (state.currentChannel?.id == channelId) {
                                    revertedChannels.firstOrNull { it.id == channelId }
                                } else {
                                    state.currentChannel
                                },
                            isCurrentItemFavorite =
                                if (state.currentItemId == channelId) !newFavorite
                                else state.isCurrentItemFavorite,
                        )
                    }
                }
        }
    }

    fun dismissPlaybackEnded() {
        _uiState.update { it.copy(playbackEnded = false) }
        eventsChannel.trySend(PlayerEvents.NavigateBack)
    }

    fun refreshSyncPlayGroups() {
        viewModelScope.launch {
            val groups = repository.getSyncPlayGroups()
            _uiState.update { it.copy(syncPlayGroups = groups) }
        }
    }

    fun createSyncPlayGroup(groupName: String) {
        val cleanName = groupName.trim().ifBlank { "Watch Party" }
        viewModelScope.launch {
            if (repository.createSyncPlayGroup(cleanName)) {
                _uiState.update { it.copy(activeSyncPlayGroupName = cleanName) }
                refreshSyncPlayGroups()
            }
        }
    }

    fun joinSyncPlayGroup(group: SyncPlayGroupInfo) {
        viewModelScope.launch {
            if (repository.joinSyncPlayGroup(group.groupId)) {
                _uiState.update { it.copy(activeSyncPlayGroupName = group.groupName) }
                refreshSyncPlayGroups()
            }
        }
    }

    fun leaveSyncPlayGroup() {
        viewModelScope.launch {
            repository.leaveSyncPlayGroup()
            _uiState.update { it.copy(activeSyncPlayGroupName = null) }
            refreshSyncPlayGroups()
        }
    }

    fun notifySyncPlayPlayPause(shouldPlay: Boolean) {
        if (_uiState.value.activeSyncPlayGroupName == null || isApplyingRemoteSyncCommand) return
        viewModelScope.launch {
            if (shouldPlay) {
                repository.sendSyncPlayUnpause()
            } else {
                repository.sendSyncPlayPause()
            }
        }
    }

    fun notifySyncPlaySeek(positionMs: Long) {
        if (_uiState.value.activeSyncPlayGroupName == null || isApplyingRemoteSyncCommand) return
        viewModelScope.launch { repository.sendSyncPlaySeek(positionMs) }
    }

    private suspend fun handleSyncPlayEvent(event: SyncPlayEvent) {
        if (_uiState.value.activeSyncPlayGroupName == null) return
        when (event) {
            is SyncPlayEvent.Command -> {
                withContext(Dispatchers.Main) {
                    isApplyingRemoteSyncCommand = true
                    try {
                        event.positionTicks?.let { ticks ->
                            val targetMs = (ticks / 10_000L).coerceAtLeast(0L)
                            if (kotlin.math.abs(player.currentPosition - targetMs) > 1_500L) {
                                player.seekTo(targetMs)
                            }
                        }
                        when (event.command) {
                            SendCommandType.UNPAUSE -> player.play()
                            SendCommandType.PAUSE -> player.pause()
                            SendCommandType.STOP -> dismissPlaybackEnded()
                            SendCommandType.SEEK -> Unit
                        }
                    } finally {
                        isApplyingRemoteSyncCommand = false
                    }
                }
            }
            is SyncPlayEvent.GroupUpdated -> refreshSyncPlayGroups()
        }
    }

    override fun onCleared() {
        super.onCleared()
        Timber.d("Clearing Player ViewModel")
        adjacentEpisodesJob?.cancel()
        cancelLiveBufferingWatchdog()
        sessionEventManager.setPlayerForeground(false)
        val pendingPlayers =
            synchronized(supersededPlayersPendingRelease) {
                supersededPlayersPendingRelease.toList().also {
                    supersededPlayersPendingRelease.clear()
                }
            }
        pendingPlayers.forEach { oldPlayer ->
            runCatching {
                oldPlayer.stop()
                oldPlayer.release()
            }
        }
        releasePlayer()
    }

    override fun onTracksChanged(tracks: Tracks) {
        super.onTracksChanged(tracks)
        if (tracks.groups.isEmpty()) return
        val mediaId = player.currentMediaItem?.mediaId ?: return
        val sessionKey = "${System.identityHashCode(player)}:$mediaId"
        if (appliedSessionTrackKey != sessionKey) {
            appliedSessionTrackKey = sessionKey
            sessionAudioPref?.let { applySessionTrackPreference(tracks, C.TRACK_TYPE_AUDIO, it) }
            sessionSubtitlePref?.let { applySessionTrackPreference(tracks, C.TRACK_TYPE_TEXT, it) }
        }
        if (appliedAutoTrackKey != sessionKey) {
            appliedAutoTrackKey = sessionKey
            applyAutoTrackPreferences(tracks)
        }
    }

    private fun expandLanguagePreferences(lang: String?): Array<String>? {
        val clean = lang?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val normalized = clean.lowercase()
        return when {
            normalized in setOf("spa", "es-419", "es", "lat") ->
                arrayOf("es-419", "spa", "es", "lat")
            normalized.startsWith("es-") ->
                arrayOf(normalized, "es-419", "spa", "es", "lat")
            else -> arrayOf(clean)
        }
    }

    private fun applyUserConfigurationToTrackSelector(userConfig: UserConfiguration) {
        if (isUsingTestPlayer) return
        val localAudioPref =
            appPreferences.getValue(appPreferences.preferredAudioLanguage)?.takeIf { it.isNotBlank() }
        val localSubtitlePref =
            appPreferences.getValue(appPreferences.preferredSubtitleLanguage)?.takeIf {
                it.isNotBlank()
            }
        val effectiveAudio =
            localAudioPref ?: userConfig.audioLanguagePreference?.takeIf { it.isNotBlank() }
        val effectiveSub =
            localSubtitlePref ?: userConfig.subtitleLanguagePreference?.takeIf { it.isNotBlank() }

        val selectorBuilder = trackSelector.buildUponParameters()
        if (localAudioPref == null) {
            expandLanguagePreferences(effectiveAudio)?.let {
                selectorBuilder.setPreferredAudioLanguages(*it)
            }
        }
        if (localSubtitlePref == null) {
            if (userConfig.subtitleMode == SubtitlePlaybackMode.NONE) {
                selectorBuilder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            } else {
                expandLanguagePreferences(effectiveSub)?.let {
                    selectorBuilder.setPreferredTextLanguages(*it)
                }
            }
        }
        trackSelector.setParameters(selectorBuilder)

        val playerBuilder = player.trackSelectionParameters.buildUpon()
        var playerChanged = false
        if (sessionAudioPref == null && localAudioPref == null) {
            expandLanguagePreferences(effectiveAudio)?.let {
                playerBuilder.setPreferredAudioLanguages(*it)
                playerChanged = true
            }
        }
        if (sessionSubtitlePref == null && localSubtitlePref == null) {
            if (userConfig.subtitleMode == SubtitlePlaybackMode.NONE) {
                playerBuilder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                playerChanged = true
            } else {
                expandLanguagePreferences(effectiveSub)?.let {
                    playerBuilder.setPreferredTextLanguages(*it)
                    playerChanged = true
                }
            }
        }
        if (playerChanged) {
            player.trackSelectionParameters = playerBuilder.build()
        }
    }

    private fun applyAutoTrackPreferences(tracks: Tracks) {
        val localAudioPref =
            appPreferences.getValue(appPreferences.preferredAudioLanguage)?.takeIf { it.isNotBlank() }
        val localSubtitlePref =
            appPreferences.getValue(appPreferences.preferredSubtitleLanguage)?.takeIf {
                it.isNotBlank()
            }
        val userConfig = serverUserConfig
        val targetAudioLang =
            localAudioPref ?: userConfig?.audioLanguagePreference?.takeIf { it.isNotBlank() }
        val targetSubLang =
            localSubtitlePref ?: userConfig?.subtitleLanguagePreference?.takeIf { it.isNotBlank() }
        val subtitleMode =
            if (localSubtitlePref != null) null else userConfig?.subtitleMode

        val audioGroups =
            tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO && it.isSupported }
        var effectiveSelectedAudioGroup = audioGroups.firstOrNull { it.isSelected }

        if (sessionAudioPref == null && audioGroups.isNotEmpty()) {
            val chosenAudio =
                selectPreferredTrackGroup(
                    groups = audioGroups,
                    preferredLang = targetAudioLang,
                    preferLatinoWhenSpanish = true,
                    preferNonForced = false,
                )
            if (chosenAudio != null) {
                effectiveSelectedAudioGroup = chosenAudio
                if (!chosenAudio.isSelected) {
                    applyTrackOverride(
                        trackType = C.TRACK_TYPE_AUDIO,
                        mediaTrackGroup = chosenAudio.mediaTrackGroup,
                        language = chosenAudio.mediaTrackGroup.getFormat(0).language,
                    )
                }
            } else {
                player.trackSelectionParameters =
                    player.trackSelectionParameters
                        .buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                        .build()
                if (
                    effectiveSelectedAudioGroup != null &&
                        isSpanishFormat(effectiveSelectedAudioGroup.mediaTrackGroup.getFormat(0))
                ) {
                    val bestSpaAudio =
                        audioGroups
                            .filter { isSpanishFormat(it.mediaTrackGroup.getFormat(0)) }
                            .maxByOrNull {
                                scoreSpanishTrack(
                                    it.mediaTrackGroup.getFormat(0),
                                    preferNonForced = false,
                                )
                            }
                    if (bestSpaAudio != null && !bestSpaAudio.isSelected) {
                        effectiveSelectedAudioGroup = bestSpaAudio
                        applyTrackOverride(
                            trackType = C.TRACK_TYPE_AUDIO,
                            mediaTrackGroup = bestSpaAudio.mediaTrackGroup,
                            language = bestSpaAudio.mediaTrackGroup.getFormat(0).language,
                        )
                    }
                }
            }
        }

        if (sessionSubtitlePref != null) return
        val subtitleGroups =
            tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.isSupported }
        val isAudioSpanish =
            effectiveSelectedAudioGroup?.let {
                isSpanishFormat(it.mediaTrackGroup.getFormat(0))
            } == true

        when (subtitleMode) {
            SubtitlePlaybackMode.NONE -> {
                applyTrackDisable(C.TRACK_TYPE_TEXT)
            }
            SubtitlePlaybackMode.ONLY_FORCED -> {
                val forcedGroup =
                    subtitleGroups
                        .filter { group ->
                            val fmt = group.mediaTrackGroup.getFormat(0)
                            val isForced = (fmt.selectionFlags and C.SELECTION_FLAG_FORCED) != 0 ||
                                fmt.label?.contains("forced", ignoreCase = true) == true ||
                                fmt.label?.contains("forz", ignoreCase = true) == true
                            isForced &&
                                (targetSubLang == null || matchesLanguage(fmt, targetSubLang))
                        }
                        .maxByOrNull {
                            val fmt = it.mediaTrackGroup.getFormat(0)
                            if (isSpanishFormat(fmt)) {
                                scoreSpanishTrack(fmt, preferNonForced = false)
                            } else {
                                0
                            }
                        }
                if (forcedGroup != null) {
                    if (!forcedGroup.isSelected) {
                        applyTrackOverride(
                            C.TRACK_TYPE_TEXT,
                            forcedGroup.mediaTrackGroup,
                            forcedGroup.mediaTrackGroup.getFormat(0).language,
                        )
                    }
                } else {
                    applyTrackDisable(C.TRACK_TYPE_TEXT)
                }
            }
            SubtitlePlaybackMode.SMART -> {
                if (isAudioSpanish) {
                    applyTrackDisable(C.TRACK_TYPE_TEXT)
                } else {
                    val smartLang = targetSubLang ?: "spa"
                    val chosenSub =
                        selectPreferredTrackGroup(
                            groups = subtitleGroups,
                            preferredLang = smartLang,
                            preferLatinoWhenSpanish = true,
                            preferNonForced = true,
                        )
                            ?: if (isSpanishLanguageCode(smartLang)) {
                                null
                            } else {
                                selectPreferredTrackGroup(
                                    groups = subtitleGroups,
                                    preferredLang = "spa",
                                    preferLatinoWhenSpanish = true,
                                    preferNonForced = true,
                                )
                            }
                    if (chosenSub != null && !chosenSub.isSelected) {
                        applyTrackOverride(
                            C.TRACK_TYPE_TEXT,
                            chosenSub.mediaTrackGroup,
                            chosenSub.mediaTrackGroup.getFormat(0).language,
                        )
                    }
                }
            }
            SubtitlePlaybackMode.ALWAYS,
            SubtitlePlaybackMode.DEFAULT,
            null -> {
                if (targetSubLang != null) {
                    val chosenSub =
                        selectPreferredTrackGroup(
                            groups = subtitleGroups,
                            preferredLang = targetSubLang,
                            preferLatinoWhenSpanish = true,
                            preferNonForced = true,
                        )
                    if (chosenSub != null && !chosenSub.isSelected) {
                        applyTrackOverride(
                            C.TRACK_TYPE_TEXT,
                            chosenSub.mediaTrackGroup,
                            chosenSub.mediaTrackGroup.getFormat(0).language,
                        )
                    }
                } else {
                    val selectedSub = subtitleGroups.firstOrNull { it.isSelected }
                    if (selectedSub != null && isSpanishFormat(selectedSub.mediaTrackGroup.getFormat(0))) {
                        val bestSpaSub =
                            subtitleGroups
                                .filter { isSpanishFormat(it.mediaTrackGroup.getFormat(0)) }
                                .maxByOrNull {
                                    scoreSpanishTrack(
                                        it.mediaTrackGroup.getFormat(0),
                                        preferNonForced = true,
                                    )
                                }
                        if (bestSpaSub != null && !bestSpaSub.isSelected) {
                            applyTrackOverride(
                                C.TRACK_TYPE_TEXT,
                                bestSpaSub.mediaTrackGroup,
                                bestSpaSub.mediaTrackGroup.getFormat(0).language,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun selectPreferredTrackGroup(
        groups: List<Tracks.Group>,
        preferredLang: String?,
        preferLatinoWhenSpanish: Boolean,
        preferNonForced: Boolean,
    ): Tracks.Group? {
        if (groups.isEmpty() || preferredLang.isNullOrBlank()) return null
        if (isSpanishLanguageCode(preferredLang)) {
            val spanishGroups = groups.filter { isSpanishFormat(it.mediaTrackGroup.getFormat(0)) }
            if (spanishGroups.isEmpty()) return null
            return if (preferLatinoWhenSpanish) {
                spanishGroups.maxByOrNull {
                    scoreSpanishTrack(it.mediaTrackGroup.getFormat(0), preferNonForced)
                }
            } else {
                spanishGroups.firstOrNull()
            }
        }
        val matching = groups.filter { matchesLanguage(it.mediaTrackGroup.getFormat(0), preferredLang) }
        return matching.firstOrNull { it.isSelected } ?: matching.firstOrNull()
    }

    private fun isSpanishLanguageCode(lang: String?): Boolean {
        val norm = lang?.trim()?.lowercase() ?: return false
        return norm == "spa" || norm == "es" || norm == "lat" || norm.startsWith("es-")
    }

    private fun isSpanishFormat(format: androidx.media3.common.Format): Boolean {
        if (isSpanishLanguageCode(format.language)) return true
        val label = format.label?.lowercase().orEmpty()
        return label.contains("español") ||
            label.contains("espanol") ||
            label.contains("spanish") ||
            label.contains("latino") ||
            label.contains("castellano")
    }

    private fun matchesLanguage(format: androidx.media3.common.Format, targetLang: String): Boolean {
        val target = targetLang.trim().lowercase()
        if (isSpanishLanguageCode(target)) return isSpanishFormat(format)
        val fmtLang = format.language?.trim()?.lowercase().orEmpty()
        return fmtLang == target || fmtLang.startsWith("$target-") || target.startsWith("$fmtLang-")
    }

    private fun scoreSpanishTrack(
        format: androidx.media3.common.Format,
        preferNonForced: Boolean,
    ): Int {
        val lang = format.language?.trim()?.lowercase().orEmpty()
        val label = format.label?.lowercase().orEmpty()
        var score = 0

        val isLatino =
            lang in setOf("es-419", "es-mx", "es-ar", "es-co", "es-cl", "es-pe", "es-ve", "es-us", "lat") ||
                label.contains("latino") ||
                label.contains("latam") ||
                label.contains("latin") ||
                label.contains("419") ||
                label.contains("méxico") ||
                label.contains("mexico") ||
                label.contains("américa") ||
                label.contains("america") ||
                label.contains("neutral") ||
                label.contains("hispano")

        val isCastellano =
            lang in setOf("es-es", "spa-es") ||
                label.contains("castellano") ||
                label.contains("españa") ||
                label.contains("espana") ||
                label.contains("spain") ||
                label.contains("iberian") ||
                label.contains("european")

        score +=
            when {
                isLatino && !isCastellano -> 100
                !isCastellano -> 50
                else -> -100
            }

        if (preferNonForced) {
            val isForced =
                (format.selectionFlags and C.SELECTION_FLAG_FORCED) != 0 ||
                    label.contains("forced") ||
                    label.contains("forz")
            if (!isForced) {
                score += 10
            }
        }
        return score
    }

    fun switchToTrack(trackType: @C.TrackType Int, index: Int) {
        // Index -1 equals disable track
        if (index == -1) {
            saveSessionTrackPreference(trackType, SessionTrackPreference(disabled = true))
            applyTrackDisable(trackType)
        } else {
            val supportedGroups =
                player.currentTracks.groups.filter { it.type == trackType && it.isSupported }
            val targetGroup = supportedGroups.getOrNull(index) ?: return
            val format = targetGroup.mediaTrackGroup.getFormat(0)
            saveSessionTrackPreference(
                trackType,
                SessionTrackPreference(
                    disabled = false,
                    language = format.language?.takeIf { it.isNotBlank() },
                    label = format.label?.takeIf { it.isNotBlank() },
                    fallbackIndex = index,
                ),
            )
            applyTrackOverride(trackType, targetGroup.mediaTrackGroup, format.language)
        }
    }

    private fun saveSessionTrackPreference(
        trackType: @C.TrackType Int,
        pref: SessionTrackPreference,
    ) {
        when (trackType) {
            C.TRACK_TYPE_TEXT -> sessionSubtitlePref = pref
            C.TRACK_TYPE_AUDIO -> sessionAudioPref = pref
        }
    }

    private fun applySessionTrackPreference(
        tracks: Tracks,
        trackType: @C.TrackType Int,
        pref: SessionTrackPreference,
    ) {
        if (pref.disabled) {
            applyTrackDisable(trackType)
            return
        }
        val supportedGroups = tracks.groups.filter { it.type == trackType && it.isSupported }
        if (supportedGroups.isEmpty()) return
        val matchedIndex = findMatchingTrackIndex(tracks, trackType, pref) ?: return
        val targetGroup = supportedGroups.getOrNull(matchedIndex) ?: return
        if (!targetGroup.isSelected) {
            applyTrackOverride(
                trackType = trackType,
                mediaTrackGroup = targetGroup.mediaTrackGroup,
                language = targetGroup.mediaTrackGroup.getFormat(0).language,
            )
        }
    }

    private fun clearStaleTrackOverrides() {
        player.trackSelectionParameters =
            player.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .build()
    }

    private fun applyTrackDisable(trackType: @C.TrackType Int) {
        player.trackSelectionParameters =
            player.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(trackType)
                .setTrackTypeDisabled(trackType, true)
                .build()
    }

    private fun applyTrackOverride(
        trackType: @C.TrackType Int,
        mediaTrackGroup: androidx.media3.common.TrackGroup,
        language: String?,
    ) {
        val builder =
            player.trackSelectionParameters
                .buildUpon()
                .setOverrideForType(TrackSelectionOverride(mediaTrackGroup, 0))
                .setTrackTypeDisabled(trackType, false)
        if (!language.isNullOrBlank()) {
            when (trackType) {
                C.TRACK_TYPE_TEXT -> builder.setPreferredTextLanguage(language)
                C.TRACK_TYPE_AUDIO -> builder.setPreferredAudioLanguage(language)
            }
        }
        player.trackSelectionParameters = builder.build()
    }

    internal fun findMatchingTrackIndex(
        tracks: Tracks,
        trackType: @C.TrackType Int,
        pref: SessionTrackPreference,
    ): Int? {
        if (pref.disabled) return null
        val supportedGroups = tracks.groups.filter { it.type == trackType && it.isSupported }
        if (supportedGroups.isEmpty()) return null

        val targetLang = pref.language?.trim()?.lowercase()
        val targetLabel = pref.label?.trim()?.lowercase()

        if (!targetLang.isNullOrBlank() && !targetLabel.isNullOrBlank()) {
            supportedGroups.indexOfFirst { group ->
                val fmt = group.mediaTrackGroup.getFormat(0)
                fmt.language?.trim()?.lowercase() == targetLang &&
                    fmt.label?.trim()?.lowercase() == targetLabel
            }.takeIf { it >= 0 }?.let { return it }
        }

        if (!targetLabel.isNullOrBlank()) {
            supportedGroups.indexOfFirst { group ->
                group.mediaTrackGroup.getFormat(0).label?.trim()?.lowercase() == targetLabel
            }.takeIf { it >= 0 }?.let { return it }
        }

        if (!targetLang.isNullOrBlank()) {
            supportedGroups.indexOfFirst { group ->
                group.mediaTrackGroup.getFormat(0).language?.trim()?.lowercase() == targetLang
            }.takeIf { it >= 0 }?.let { return it }
        }

        return pref.fallbackIndex?.takeIf { it in supportedGroups.indices }
    }

    private fun syncExoTunnelingForSpeedAndPip(speed: Float, inPip: Boolean) {
        if (isUsingTestPlayer || player !is ExoPlayer) return
        val currentParams = trackSelector.parameters
        if (currentParams.tunnelingEnabled) {
            trackSelector.setParameters(
                currentParams.buildUpon().setTunnelingEnabled(false)
            )
        }
    }

    fun updatePictureInPictureMode(inPip: Boolean) {
        isInPictureInPictureMode = inPip
        syncExoTunnelingForSpeedAndPip(activePlaybackSpeed, inPip)
    }

    fun applyTemporarySpeed(speed: Float) {
        activePlaybackSpeed = speed
        syncExoTunnelingForSpeedAndPip(speed, isInPictureInPictureMode)
        player.setPlaybackSpeed(speed)
    }

    fun selectSpeed(speed: Float) {
        playbackSpeed = speed
        activePlaybackSpeed = speed
        _uiState.update { it.copy(playbackSpeed = speed) }
        syncExoTunnelingForSpeedAndPip(speed, isInPictureInPictureMode)
        player.setPlaybackSpeed(speed)
    }

    private suspend fun getSegments(itemId: UUID, isLocalPlayback: Boolean = false) {
        try {
            currentMediaItemSegments =
                if (isLocalPlayback) {
                    repository.getLocalSegments(itemId)
                } else {
                    repository.getSegments(itemId)
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentMediaItemSegments = emptyList()
            Timber.e(e)
        }
    }

    private suspend fun getTrickplay(item: PlayerItem) {
        val trickplayInfo = item.trickplayInfo ?: return
        Timber.d("Trickplay Resolution: ${trickplayInfo.width}")

        withContext(Dispatchers.Default) {
            val maxIndex =
                ceil(
                        trickplayInfo.thumbnailCount
                            .toDouble()
                            .div(trickplayInfo.tileWidth * trickplayInfo.tileHeight)
                    )
                    .toInt()
            val bitmaps = mutableListOf<Bitmap>()

            for (i in 0 until maxIndex) {
                repository.getTrickplayData(item.itemId, trickplayInfo.width, i)?.let { byteArray ->
                    val fullBitmap =
                        BitmapFactory.decodeByteArray(byteArray, 0, byteArray.size)
                            ?: return@let
                    try {
                        for (offsetY in
                            0..<trickplayInfo.height * trickplayInfo.tileHeight step
                                trickplayInfo.height) {
                            for (offsetX in
                                0..<trickplayInfo.width * trickplayInfo.tileWidth step
                                    trickplayInfo.width) {
                                if (
                                    offsetX + trickplayInfo.width <= fullBitmap.width &&
                                        offsetY + trickplayInfo.height <= fullBitmap.height
                                ) {
                                    val bitmap =
                                        Bitmap.createBitmap(
                                            fullBitmap,
                                            offsetX,
                                            offsetY,
                                            trickplayInfo.width,
                                            trickplayInfo.height,
                                        )
                                    bitmaps.add(bitmap)
                                }
                            }
                        }
                    } finally {
                        fullBitmap.recycle()
                    }
                }
            }
            _uiState.update {
                it.copy(currentTrickplay = Trickplay(trickplayInfo.interval, bitmaps))
            }
        }
    }

    fun skipSegment(segment: JellyxSegment) {
        if (shouldSkipToNextEpisode(segment)) {
            player.seekToNextMediaItem()
        } else {
            player.seekTo(segment.endTicks)
        }
        _uiState.update { it.copy(currentSegment = null) }
    }

    // Check if the outro segment's end time is within n milliseconds of the player's total duration
    private fun shouldSkipToNextEpisode(segment: JellyxSegment): Boolean {
        val hasNext = player.hasNextMediaItem() || _uiState.value.hasNextEpisode
        return if (segment.type == JellyxSegmentType.OUTRO && hasNext) {
            val playerDurationMillis = player.duration
            if (playerDurationMillis <= 0L) return false
            val segmentEndTimeMillis = segment.endTicks
            val thresholdMillis =
                playerDurationMillis -
                    appPreferences.getValue(appPreferences.playerMediaSegmentsNextEpisodeThreshold)

            segmentEndTimeMillis > thresholdMillis
        } else {
            false
        }
    }

    private fun getSkipButtonTextStringId(segment: JellyxSegment): Int {
        return when (shouldSkipToNextEpisode(segment)) {
            true -> R.string.player_controls_next_episode
            false ->
                when (segment.type) {
                    JellyxSegmentType.INTRO -> R.string.player_controls_skip_intro
                    JellyxSegmentType.OUTRO -> R.string.player_controls_skip_outro
                    JellyxSegmentType.RECAP -> R.string.player_controls_skip_recap
                    JellyxSegmentType.COMMERCIAL -> R.string.player_controls_skip_commercial
                    JellyxSegmentType.PREVIEW -> R.string.player_controls_skip_preview
                    else -> R.string.player_controls_skip_unknown
                }
        }
    }

    /**
     * Get chapters of current item
     *
     * @return list of [PlayerChapter]
     */
    private fun getChapters(): List<PlayerChapter> {
        return uiState.value.currentChapters
    }

    /**
     * Get the index of the current chapter
     *
     * @return the index of the current chapter
     */
    private fun getCurrentChapterIndex(): Int? {
        val chapters = getChapters()

        for (i in chapters.indices.reversed()) {
            if (chapters[i].startPosition < player.currentPosition) {
                return i
            }
        }

        return null
    }

    /**
     * Get the index of the next chapter
     *
     * @return the index of the next chapter
     */
    private fun getNextChapterIndex(): Int? {
        val chapters = getChapters()
        val currentChapterIndex = getCurrentChapterIndex() ?: return null

        return minOf(chapters.size - 1, currentChapterIndex + 1)
    }

    /**
     * Get the index of the previous chapter. Only use this for seeking as it will return the
     * current chapter when player position is more than 5 seconds past the start of the chapter
     *
     * @return the index of the previous chapter
     */
    private fun getPreviousChapterIndex(): Int? {
        val chapters = getChapters()
        val currentChapterIndex = getCurrentChapterIndex() ?: return null

        // Return current chapter when more than 5 seconds past chapter start
        if (player.currentPosition > chapters[currentChapterIndex].startPosition + 5000L) {
            return currentChapterIndex
        }

        return maxOf(0, currentChapterIndex - 1)
    }

    fun isLastChapter(): Boolean =
        getChapters().let { chapters -> getCurrentChapterIndex() == chapters.size - 1 }

    /**
     * Seek to chapter
     *
     * @param [chapterIndex] the index of the chapter to seek to
     * @return the [PlayerChapter] which has been sought to
     */
    private fun seekToChapter(chapterIndex: Int): PlayerChapter? {
        return getChapters().getOrNull(chapterIndex)?.also { chapter ->
            player.seekTo(chapter.startPosition)
        }
    }

    /**
     * Seek to the next chapter
     *
     * @return the [PlayerChapter] which has been sought to
     */
    fun seekToNextChapter(): PlayerChapter? {
        return getNextChapterIndex()?.let { seekToChapter(it) }
    }

    /**
     * Seek to the previous chapter Will seek to start of current chapter if player position is more
     * than 5 seconds past start of chapter
     *
     * @return the [PlayerChapter] which has been sought to
     */
    fun seekToPreviousChapter(): PlayerChapter? {
        return getPreviousChapterIndex()?.let { seekToChapter(it) }
    }

    fun switchToEpisode(episodeId: UUID) {
        if (isBlockedByConcurrentLimit) return
        liveReconnectJob?.cancel()
        cancelLiveBufferingWatchdog()
        liveReconnectAttempts = 0
        playbackPosition = 0L
        currentMediaItemIndex = 0
        savedStateHandle["position"] = 0L
        clearStaleTrackOverrides()
        initializePlayer(
            itemId = episodeId,
            itemKind = BaseItemKind.EPISODE.serialName,
            startFromBeginning = false,
        )
    }

    fun switchChannel(delta: Int): Boolean {
        if (isBlockedByConcurrentLimit) return false
        val nextChannelId = playlistManager.getChannelIdAtOffset(delta) ?: return false
        return switchToChannel(nextChannelId)
    }

    fun switchToChannel(channelId: UUID): Boolean {
        if (isBlockedByConcurrentLimit) return false
        liveReconnectJob?.cancel()
        cancelLiveBufferingWatchdog()
        liveReconnectAttempts = 0
        playbackPosition = 0L
        currentMediaItemIndex = 0
        savedStateHandle["position"] = 0L
        val previousLiveStreamIds = items.mapNotNull { it.liveStreamId }.distinct()
        if (previousLiveStreamIds.isNotEmpty()) {
            viewModelScope.launch {
                previousLiveStreamIds.forEach { repository.closeLiveStream(it) }
            }
        }
        initializePlayer(
            itemId = channelId,
            itemKind = org.jellyfin.sdk.model.api.BaseItemKind.TV_CHANNEL.serialName,
            startFromBeginning = true,
        )
        return true
    }

    private fun liveReconnectDelayForAttempt(attemptNumber: Int): Long {
        val index = (attemptNumber - 1).coerceIn(0, LIVE_RECONNECT_BACKOFF_MS.lastIndex)
        return LIVE_RECONNECT_BACKOFF_MS[index]
    }

    private fun attemptLiveAutoReconnect(reason: String): Boolean {
        if (!_uiState.value.isLiveTv || isBlockedByConcurrentLimit) return false
        if (liveReconnectAttempts >= LIVE_RECONNECT_MAX_ATTEMPTS) {
            Timber.w(
                "Live TV %s after reconnect limit (%d/%d)",
                reason,
                liveReconnectAttempts,
                LIVE_RECONNECT_MAX_ATTEMPTS,
            )
            _uiState.update { it.copy(isReconnectingLive = false) }
            return false
        }
        liveReconnectAttempts++
        val delayMs = liveReconnectDelayForAttempt(liveReconnectAttempts)
        Timber.w(
            "Live TV %s; auto-reconnect attempt %d/%d in %dms",
            reason,
            liveReconnectAttempts,
            LIVE_RECONNECT_MAX_ATTEMPTS,
            delayMs,
        )
        reconnectCurrentChannel(delayMs = delayMs, resetAttempts = false)
        return true
    }

    private fun startLiveBufferingWatchdog() {
        liveBufferingWatchdogJob?.cancel()
        if (!_uiState.value.isLiveTv || isBlockedByConcurrentLimit || !player.playWhenReady) return
        liveBufferingWatchdogJob =
            viewModelScope.launch {
                delay(LIVE_BUFFERING_WATCHDOG_MS)
                if (
                    _uiState.value.isLiveTv &&
                        !isBlockedByConcurrentLimit &&
                        player.playbackState == ExoPlayer.STATE_BUFFERING &&
                        player.playWhenReady
                ) {
                    attemptLiveAutoReconnect(
                        "buffering stall watchdog (${LIVE_BUFFERING_WATCHDOG_MS}ms)"
                    )
                }
            }
    }

    private fun cancelLiveBufferingWatchdog() {
        liveBufferingWatchdogJob?.cancel()
        liveBufferingWatchdogJob = null
    }

    fun reconnectCurrentChannel(delayMs: Long = 800L, resetAttempts: Boolean = true) {
        if (isBlockedByConcurrentLimit) return
        val channelId = _uiState.value.currentChannel?.id ?: _uiState.value.currentItemId ?: return
        liveReconnectJob?.cancel()
        cancelLiveBufferingWatchdog()
        if (resetAttempts) {
            liveReconnectAttempts = 0
        }
        playbackPosition = 0L
        currentMediaItemIndex = 0
        savedStateHandle["position"] = 0L
        _uiState.update { it.copy(isReconnectingLive = true) }
        liveReconnectJob =
            viewModelScope.launch {
                if (delayMs > 0L) delay(delayMs)
                if (isBlockedByConcurrentLimit) return@launch
                val previousLiveStreamIds = items.mapNotNull { it.liveStreamId }.distinct()
                previousLiveStreamIds.forEach { repository.closeLiveStream(it) }
                initializePlayer(
                    itemId = channelId,
                    itemKind = org.jellyfin.sdk.model.api.BaseItemKind.TV_CHANNEL.serialName,
                    startFromBeginning = true,
                )
            }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        super.onIsPlayingChanged(isPlaying)
        if (isPlaying && isBlockedByConcurrentLimit) {
            runCatching {
                player.pause()
                player.stop()
            }
            return
        }
        if (
            isPlaying &&
                !isBlockedByConcurrentLimit &&
                player.playbackState == ExoPlayer.STATE_READY
        ) {
            cancelLiveBufferingWatchdog()
            liveReconnectJob?.cancel()
            liveReconnectAttempts = 0
            if (_uiState.value.isReconnectingLive) {
                _uiState.update { it.copy(isReconnectingLive = false) }
            }
        }
        eventsChannel.trySend(PlayerEvents.IsPlayingChanged(isPlaying))
    }

    fun getLiveBufferAheadSec(): Double {
        val mpv = player as? MPVPlayer
        if (mpv != null) {
            return mpv.getBufferedAheadSec()
        }
        val pos = player.currentPosition.coerceAtLeast(0L)
        return ((player.bufferedPosition - pos).coerceAtLeast(0L)) / 1000.0
    }

    fun getPlaybackStatsText(): String {
        val currentItem = items.getOrNull(player.currentMediaItemIndex)
        val exo = player as? ExoPlayer
        val mpv = player as? MPVPlayer
        val mpvStats = mpv?.getPlaybackStats()
        val vFormat = exo?.videoFormat
        val aFormat = exo?.audioFormat
        val vCounters = exo?.videoDecoderCounters

        val width =
            if (mpvStats != null) {
                mpvStats.width.takeIf { it > 0 } ?: player.videoSize.width.takeIf { it > 0 } ?: 0
            } else {
                vFormat?.width?.takeIf { it > 0 } ?: player.videoSize.width.takeIf { it > 0 } ?: 0
            }
        val height =
            if (mpvStats != null) {
                mpvStats.height.takeIf { it > 0 } ?: player.videoSize.height.takeIf { it > 0 } ?: 0
            } else {
                vFormat?.height?.takeIf { it > 0 } ?: player.videoSize.height.takeIf { it > 0 } ?: 0
            }
        val fps =
            if (mpvStats != null) {
                mpvStats.fps?.takeIf { it > 0.0 }?.let { String.format("%.2f fps", it) } ?: "N/A"
            } else {
                vFormat?.frameRate?.takeIf { it > 0f }?.let { String.format("%.2f fps", it) }
                    ?: "N/A"
            }
        val rawVideoCodec =
            if (mpvStats != null) {
                mpvStats.videoCodec?.uppercase() ?: "Auto"
            } else {
                vFormat?.sampleMimeType?.substringAfter("/")?.uppercase()
                    ?: vFormat?.codecs
                    ?: "Auto"
            }
        val videoCodec =
            when {
                rawVideoCodec.contains("HEVC") ||
                    rawVideoCodec.contains("H265") ||
                    rawVideoCodec.contains("H.265") -> "HEVC"
                rawVideoCodec.contains("H264") ||
                    rawVideoCodec.contains("H.264") ||
                    rawVideoCodec.contains("AVC") -> "H.264"
                rawVideoCodec.contains("AV1") -> "AV1"
                rawVideoCodec.contains("VP9") -> "VP9"
                else -> rawVideoCodec
            }
        val videoCodecProfile =
            if (mpvStats != null) {
                mpvStats.hwdec?.takeIf { it.isNotBlank() && it != "no" }?.let { " [HW: $it]" }
                    ?: " [SW]"
            } else {
                vFormat?.codecs?.let { " ($it)" } ?: ""
            }
        val rangeLabel =
            if (mpvStats != null) {
                when (mpvStats.gamma?.lowercase()) {
                    "pq" -> "HDR10 / PQ"
                    "hlg" -> "HLG"
                    else -> currentItem?.videoRangeLabel ?: "SDR"
                }
            } else {
                currentItem?.videoRangeLabel ?: "SDR"
            }

        val vBitrateBps: Long? =
            if (mpvStats != null) {
                mpvStats.videoBitrateBps?.takeIf { it > 0L }
                    ?: currentItem?.videoStreamBitrate?.toLong()
                    ?: currentItem?.sourceBitrate?.toLong()
            } else {
                vFormat?.bitrate?.takeIf { it > 0 }?.toLong()
                    ?: currentItem?.videoStreamBitrate?.toLong()
                    ?: currentItem?.sourceBitrate?.toLong()
            }
        val vBitrateStr =
            vBitrateBps?.let { String.format("%.2f Mbps", it / 1_000_000.0) } ?: "Variable"

        val audioCodec =
            if (mpvStats != null) {
                mpvStats.audioCodec?.uppercase() ?: "Auto"
            } else {
                aFormat?.sampleMimeType?.substringAfter("/")?.uppercase()
                    ?: aFormat?.codecs
                    ?: "Auto"
            }
        val rawAudioChannels =
            if (mpvStats != null) {
                mpvStats.audioChannels
            } else {
                aFormat?.channelCount?.takeIf { it > 0 }
            }
        val audioChannels =
            rawAudioChannels?.let { ch ->
                when (ch) {
                    1 -> "1.0 Mono"
                    2 -> "2.0 Stereo"
                    6 -> "5.1 Surround"
                    8 -> "7.1 Surround"
                    else -> "$ch ch"
                }
            } ?: "N/A"
        val audioSampleRate =
            if (mpvStats != null) {
                mpvStats.audioSampleRate?.let { "${it / 1000.0} kHz" } ?: ""
            } else {
                aFormat?.sampleRate?.takeIf { it > 0 }?.let { "${it / 1000.0} kHz" } ?: ""
            }
        val aBitrateBps =
            if (mpvStats != null) {
                mpvStats.audioBitrateBps?.toInt() ?: currentItem?.audioStreamBitrate
            } else {
                aFormat?.bitrate?.takeIf { it > 0 } ?: currentItem?.audioStreamBitrate
            }
        val aBitrateStr = aBitrateBps?.let { "${it / 1000} kbps" } ?: "Variable"
        val audioLang =
            if (mpvStats != null) {
                mpvStats.audioLang?.uppercase() ?: ""
            } else {
                aFormat?.language?.uppercase() ?: ""
            }

        val framesLine =
            if (mpvStats != null) {
                val avSyncSuffix =
                    mpvStats.avSyncMs?.let { " · A/V Sync: ${String.format("%.1f ms", it)}" } ?: ""
                "• Frames: ${mpvStats.droppedFrames + mpvStats.decoderDroppedFrames} dropped (dec: ${mpvStats.decoderDroppedFrames}, delayed: ${mpvStats.voDelayedFrames})$avSyncSuffix"
            } else {
                val droppedFrames = vCounters?.droppedBufferCount ?: 0
                val renderedFrames = vCounters?.renderedOutputBufferCount ?: 0
                val maxConsecutiveDropped = vCounters?.maxConsecutiveDroppedBufferCount ?: 0
                val totalFrames = droppedFrames + renderedFrames
                val dropPct =
                    if (totalFrames > 0) String.format("%.1f%%", (droppedFrames * 100.0) / totalFrames)
                    else "0.0%"
                "• Frames: $droppedFrames dropped / $renderedFrames rendered ($dropPct) [máx consec: $maxConsecutiveDropped]"
            }

        val bufferAheadSec =
            mpvStats?.bufferAheadSec?.takeIf { it > 0.0 } ?: getLiveBufferAheadSec()
        val backendName =
            when {
                exo != null -> "ExoPlayer (Media3)"
                mpvDirectReason != null -> "libmpv (Directo: $mpvDirectReason)"
                mpvFallbackReason != null -> "libmpv (Auto-Fallback: $mpvFallbackReason)"
                else -> "libmpv (Native)"
            }
        val sourceLabel =
            currentItem?.sourceName?.takeIf { it.isNotBlank() } ?: uiState.value.currentItemTitle
        val sourcesCountInfo =
            currentItem?.totalSourcesCount?.let { count ->
                if (count > 1) " [Smart Auto · $count symlinks]" else " [Direct Play]"
            } ?: ""

        return buildString {
            appendLine("ⓘ Estadísticas de Reproducción (Jellyx.tv)")
            appendLine("──────────────────────────────────────")
            appendLine("• Fuente: $sourceLabel$sourcesCountInfo")
            appendLine("• Motor: $backendName")
            appendLine("• Video: ${width}x${height} @ $fps · $videoCodec$videoCodecProfile · $rangeLabel")
            appendLine("• Bitrate Video: $vBitrateStr")
            appendLine(
                "• Audio: $audioCodec · $audioChannels ${if (audioSampleRate.isNotEmpty()) "($audioSampleRate)" else ""} ${if (audioLang.isNotEmpty()) "[$audioLang]" else ""}"
            )
            appendLine("• Bitrate Audio: $aBitrateStr")
            appendLine(framesLine)
            append("• Buffer en RAM/Caché: ${String.format("%.1f s", bufferAheadSec)}")
        }
    }

    companion object {
        const val NEXT_EPISODE_COUNTDOWN_SECONDS = 10
        const val NEXT_EPISODE_FALLBACK_WINDOW_MS = 10_000L
        const val LIVE_RECONNECT_MAX_ATTEMPTS = 3
        val LIVE_RECONNECT_BACKOFF_MS = longArrayOf(1_000L, 2_500L, 5_000L)
        const val LIVE_BUFFERING_WATCHDOG_MS = 15_000L
        const val LIVE_EPG_REFRESH_INTERVAL_MS = 60_000L
        const val LIVE_EPG_EMPTY_REFRESH_INTERVAL_MS = 300_000L
    }
}

sealed interface PlayerEvents {
    data object NavigateBack : PlayerEvents

    data class IsPlayingChanged(val isPlaying: Boolean) : PlayerEvents

    data class PlayerSwitched(
        val newPlayer: Player,
        val previousPlayer: Player? = null,
    ) : PlayerEvents
}
