package dev.jdtech.jellyfin

import android.app.AppOpsManager
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Rational
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.Space
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button as ComposeButton
import androidx.compose.material3.Icon as ComposeIcon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text as ComposeText
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerControlView
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage
import dagger.hilt.android.AndroidEntryPoint
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.core.presentation.components.ConcurrentScreenAlertDialog
import dev.jdtech.jellyfin.core.presentation.components.JellyxLoadingLogo
import dev.jdtech.jellyfin.databinding.ActivityPlayerBinding
import dev.jdtech.jellyfin.film.presentation.livetv.computeProgramProgress
import dev.jdtech.jellyfin.film.presentation.livetv.formatLiveEpgSummary
import dev.jdtech.jellyfin.film.presentation.livetv.formatNextProgramLabel
import dev.jdtech.jellyfin.models.JellyxChannel
import dev.jdtech.jellyfin.models.JellyxEpisode
import dev.jdtech.jellyfin.models.JellyxItem
import dev.jdtech.jellyfin.models.JellyxSegmentType
import dev.jdtech.jellyfin.models.JellyxShow
import dev.jdtech.jellyfin.player.local.R as PlayerLocalR
import dev.jdtech.jellyfin.player.local.mpv.MPVPlayer
import dev.jdtech.jellyfin.player.local.presentation.PlayerEvents
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import dev.jdtech.jellyfin.presentation.player.SpeedSelectionDialogFragment
import dev.jdtech.jellyfin.presentation.player.TrackSelectionDialogFragment
import dev.jdtech.jellyfin.presentation.theme.JellyxTheme
import dev.jdtech.jellyfin.repository.SyncPlayGroupInfo
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.utils.PipParamsHelper
import dev.jdtech.jellyfin.utils.PlayerGestureHelper
import dev.jdtech.jellyfin.utils.PlayerGestureMath
import dev.jdtech.jellyfin.utils.PreviewScrubListener
import org.jellyfin.sdk.model.api.BaseItemKind
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

var isControlsLocked: Boolean = false

@AndroidEntryPoint
class PlayerActivity : BasePlayerActivity() {

    @Inject lateinit var appPreferences: AppPreferences

    lateinit var binding: ActivityPlayerBinding
    private var playerGestureHelper: PlayerGestureHelper? = null
    override val viewModel: PlayerViewModel by viewModels()
    private var previewScrubListener: PreviewScrubListener? = null
    private var liveTvOverlayComposeView: ComposeView? = null
    private var playbackEndedComposeView: ComposeView? = null
    private var concurrentAlertComposeView: ComposeView? = null
    private var wasZoom: Boolean = false
    private val isControllerVisibleState = mutableStateOf(false)
    private val showLiveChannelDrawerState = mutableStateOf(false)
    private val showEpisodesDrawerState = mutableStateOf(false)
    private val showWatchPartyDialogState = mutableStateOf(false)
    private val nextEpisodeCountdownSecondsState = mutableStateOf<Int?>(null)
    private var nextEpisodeCountdownKey: String? = null
    private val cancelledNextEpisodeKeys = mutableSetOf<String>()
    private var nextEpisodeCountdownJob: Job? = null
    private val isInPipState = mutableStateOf(false)
    private val isBufferingState = mutableStateOf(true)
    private val playerUiListener =
        object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                isBufferingState.value = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    updatePipParams()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                updatePipParams(isPlaying)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                updatePipParams()
            }
        }

    private lateinit var skipSegmentButton: Button

    private val isPipSupported by lazy {
        // Check if device has PiP feature
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            return@lazy false
        }

        // Check if PiP is enabled for the app
        val appOps = getSystemService(APP_OPS_SERVICE) as AppOpsManager?
        appOps?.checkOpNoThrow(
            AppOpsManager.OPSTR_PICTURE_IN_PICTURE,
            Process.myUid(),
            packageName,
        ) == AppOpsManager.MODE_ALLOWED
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val rawItemId = intent.extras?.getString("itemId")
        val itemId = rawItemId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        if (itemId == null) {
            finish()
            return
        }
        val itemKind = intent.extras?.getString("itemKind")
        val startFromBeginning = intent.extras?.getBoolean("startFromBeginning") ?: false

        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val activeAlert = viewModel.uiState.value.concurrentSessionAlert
                    if (
                        activeAlert?.isConcurrentStreamBlock == true ||
                            viewModel.uiState.value.isPlaybackBlockedByLimit
                    ) {
                        return
                    }
                    if (showEpisodesDrawerState.value) {
                        showEpisodesDrawerState.value = false
                    } else if (showLiveChannelDrawerState.value) {
                        showLiveChannelDrawerState.value = false
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            },
        )

        val liveTvOverlayView =
            ComposeView(this).apply {
                setContent {
                    JellyxTheme {
                        val state by viewModel.uiState.collectAsState()
                        val inPip = isInPipState.value || viewModel.isInPictureInPictureMode

                        LaunchedEffect(state.isLiveTv, state.currentChannel?.id) {
                            if (
                                state.isLiveTv &&
                                    state.currentChannel != null &&
                                    !showLiveChannelDrawerState.value &&
                                    !inPip
                            ) {
                                binding.playerView.showController()
                            }
                        }

                        val timeFormatter = remember { DateTimeFormatter.ofPattern("HH:mm") }

                        Box(modifier = Modifier.fillMaxSize()) {
                            if (isBufferingState.value && !state.playbackEnded && !inPip) {
                                Box(
                                    modifier =
                                        Modifier.fillMaxSize()
                                            .windowInsetsPadding(WindowInsets.displayCutout)
                                ) {
                                    JellyxLoadingLogo(modifier = Modifier.align(Alignment.Center))
                                }
                            }

                            // 2. Left Edge Handle
                            AnimatedVisibility(
                                visible =
                                    state.isLiveTv &&
                                        isControllerVisibleState.value &&
                                        !showLiveChannelDrawerState.value &&
                                        !inPip,
                                modifier = Modifier.align(Alignment.CenterStart),
                                enter = fadeIn(),
                                exit = fadeOut(),
                            ) {
                                Row(
                                    modifier =
                                        Modifier.clip(
                                                RoundedCornerShape(
                                                    topEnd = 12.dp,
                                                    bottomEnd = 12.dp,
                                                )
                                            )
                                            .background(ComposeColor(0xB80B111E))
                                            .border(
                                                1.dp,
                                                ComposeColor.White.copy(alpha = 0.16f),
                                                RoundedCornerShape(
                                                    topEnd = 12.dp,
                                                    bottomEnd = 12.dp,
                                                ),
                                            )
                                            .clickable {
                                                binding.playerView.hideController()
                                                showLiveChannelDrawerState.value = true
                                            }
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    ComposeIcon(
                                        painter = painterResource(CoreR.drawable.ic_tv),
                                        contentDescription = "Canales",
                                        tint = ComposeColor.White,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    ComposeText(
                                        text = "Canales",
                                        color = ComposeColor.White,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }

                            // 3. Reconnecting Badge
                            AnimatedVisibility(
                                visible =
                                    state.isLiveTv && state.isReconnectingLive && !inPip,
                                modifier =
                                    Modifier.align(Alignment.TopEnd)
                                        .padding(top = 64.dp, end = 16.dp),
                                enter = fadeIn(),
                                exit = fadeOut(),
                            ) {
                                Row(
                                    modifier =
                                        Modifier.clip(RoundedCornerShape(20.dp))
                                            .background(ComposeColor(0xCC0B111E))
                                            .border(
                                                1.dp,
                                                ComposeColor.White.copy(alpha = 0.2f),
                                                RoundedCornerShape(20.dp),
                                            )
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    JellyxLoadingLogo(size = 18.dp)
                                    ComposeText(
                                        text = "Reconectando...",
                                        color = ComposeColor.White,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }

                            // 4. Hideable Translucent Left Channel Drawer
                            AnimatedVisibility(
                                visible =
                                    state.isLiveTv && showLiveChannelDrawerState.value && !inPip,
                                enter = slideInHorizontally { -it } + fadeIn(),
                                exit = slideOutHorizontally { -it } + fadeOut(),
                            ) {
                                LiveTvChannelDrawer(
                                    channels = state.liveChannels,
                                    currentChannelId = state.currentChannel?.id,
                                    epgNowEpochSec = state.epgNowEpochSec,
                                    timeFormatter = timeFormatter,
                                    onSelectChannel = { channelId ->
                                        viewModel.switchToChannel(channelId)
                                        showLiveChannelDrawerState.value = false
                                    },
                                    onToggleFavorite = { channelId ->
                                        viewModel.toggleChannelFavorite(channelId)
                                    },
                                    onDismiss = { showLiveChannelDrawerState.value = false },
                                )
                            }

                            // 5. Hideable VOD Episodes Drawer
                            AnimatedVisibility(
                                visible =
                                    !state.isLiveTv &&
                                        showEpisodesDrawerState.value &&
                                        !inPip &&
                                        state.seasonEpisodes.isNotEmpty(),
                                enter = slideInHorizontally { -it } + fadeIn(),
                                exit = slideOutHorizontally { -it } + fadeOut(),
                            ) {
                                VodEpisodesDrawer(
                                    episodes = state.seasonEpisodes,
                                    currentEpisodeId = state.currentItemId,
                                    onSelectEpisode = { episodeId ->
                                        showEpisodesDrawerState.value = false
                                        viewModel.switchToEpisode(episodeId)
                                    },
                                    onDismiss = { showEpisodesDrawerState.value = false },
                                )
                            }

                            // 6. Next Episode 10s Auto-Countdown Pill
                            val countdownSeconds = nextEpisodeCountdownSecondsState.value
                            AnimatedVisibility(
                                visible =
                                    countdownSeconds != null &&
                                        !inPip &&
                                        !state.playbackEnded &&
                                        !state.isLiveTv &&
                                        !isControlsLocked,
                                modifier =
                                    Modifier.align(Alignment.BottomEnd)
                                        .padding(end = 24.dp, bottom = 68.dp),
                                enter = fadeIn(),
                                exit = fadeOut(),
                            ) {
                                Row(
                                    modifier =
                                        Modifier.clip(RoundedCornerShape(24.dp))
                                            .background(ComposeColor(0xD90B111E))
                                            .border(
                                                1.dp,
                                                ComposeColor.White.copy(alpha = 0.25f),
                                                RoundedCornerShape(24.dp),
                                            )
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    ComposeButton(
                                        onClick = {
                                            stopNextEpisodeCountdown()
                                            viewModel.player.seekToNextMediaItem()
                                        }
                                    ) {
                                        ComposeText(
                                            text =
                                                "${getString(PlayerLocalR.string.player_controls_next_episode)} (${countdownSeconds ?: 0}s)"
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            cancelNextEpisodeCountdown(nextEpisodeCountdownKey)
                                            updateSkipSegmentButton()
                                        }
                                    ) {
                                        ComposeText(
                                            text = "Cancelar",
                                            color = ComposeColor.White,
                                        )
                                    }
                                }
                            }

                            // 7. Watch Party (SyncPlay) Dialog
                            if (showWatchPartyDialogState.value && !inPip) {
                                WatchPartyDialog(
                                    groups = state.syncPlayGroups,
                                    activeGroupName = state.activeSyncPlayGroupName,
                                    onCreateGroup = { groupName ->
                                        viewModel.createSyncPlayGroup(groupName)
                                    },
                                    onJoinGroup = { group -> viewModel.joinSyncPlayGroup(group) },
                                    onLeaveGroup = { viewModel.leaveSyncPlayGroup() },
                                    onRefresh = { viewModel.refreshSyncPlayGroups() },
                                    onDismiss = { showWatchPartyDialogState.value = false },
                                )
                            }
                        }
                    }
                }
            }
        liveTvOverlayComposeView = liveTvOverlayView
        (binding.root as? ViewGroup)?.addView(
            liveTvOverlayView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val playbackEndedView =
            ComposeView(this).apply {
                isVisible = false
                setContent {
                    JellyxTheme {
                        val state by viewModel.uiState.collectAsState()
                        if (state.playbackEnded && state.similarItems.isNotEmpty()) {
                            MobilePlaybackEndedOverlay(
                                currentTitle = state.currentItemTitle,
                                isFavorite = state.isCurrentItemFavorite,
                                recommendations = state.similarItems.take(4),
                                onToggleFavorite = { viewModel.toggleCurrentItemFavorite() },
                                onExit = { viewModel.dismissPlaybackEnded() },
                                onSelectItem = { item ->
                                    val kind =
                                        when (item) {
                                            is JellyxShow -> BaseItemKind.SERIES
                                            is JellyxEpisode -> BaseItemKind.EPISODE
                                            else -> BaseItemKind.MOVIE
                                        }
                                    val nextIntent =
                                        Intent(this@PlayerActivity, PlayerActivity::class.java).apply {
                                            putExtra("itemId", item.id.toString())
                                            putExtra("itemKind", kind.serialName)
                                            putExtra("startFromBeginning", false)
                                        }
                                    startActivity(nextIntent)
                                },
                            )
                        }
                    }
                }
            }
        playbackEndedComposeView = playbackEndedView
        (binding.root as? ViewGroup)?.addView(
            playbackEndedView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val concurrentAlertView =
            ComposeView(this).apply {
                setContent {
                    JellyxTheme {
                        val state by viewModel.uiState.collectAsState()
                        state.concurrentSessionAlert?.let { alert ->
                            ConcurrentScreenAlertDialog(
                                header = alert.header,
                                message = alert.text,
                                isBlocking =
                                    alert.isConcurrentStreamBlock ||
                                        state.isPlaybackBlockedByLimit,
                                timeoutMs = alert.timeoutMs,
                                onDismiss = { viewModel.dismissConcurrentSessionAlert() },
                            )
                        }
                    }
                }
            }
        concurrentAlertComposeView = concurrentAlertView
        (binding.root as? ViewGroup)?.addView(
            concurrentAlertView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val initialZoomEnabled =
            appPreferences.getValue(appPreferences.playerGesturesStartMaximized)
        binding.playerView.player = viewModel.player
        binding.playerView.resizeMode =
            PlayerGestureMath.resolveResizeMode(
                isMpvPlayer = viewModel.player is MPVPlayer,
                isZoomEnabled = initialZoomEnabled,
            )
        (viewModel.player as? MPVPlayer)?.updateZoomMode(initialZoomEnabled)
        viewModel.player.addListener(playerUiListener)
        isBufferingState.value =
            viewModel.player.playbackState == Player.STATE_BUFFERING ||
                !viewModel.uiState.value.fileLoaded
        binding.playerView.subtitleView?.apply {
            setApplyEmbeddedStyles(false)
            setApplyEmbeddedFontSizes(false)
            setStyle(
                androidx.media3.ui.CaptionStyleCompat(
                    android.graphics.Color.WHITE,
                    android.graphics.Color.TRANSPARENT,
                    android.graphics.Color.TRANSPARENT,
                    androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                    android.graphics.Color.BLACK,
                    null,
                )
            )
            setBottomPaddingFraction(0.03f)
            setFractionalTextSize(
                androidx.media3.ui.SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 0.85f
            )
        }
        binding.playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                isControllerVisibleState.value = (visibility == View.VISIBLE)
                if (visibility == View.GONE) {
                    hideSystemUI()
                }
                updateSkipSegmentButton()
            }
        )

        val playerControls = binding.playerView.findViewById<View>(R.id.player_controls)
        val lockedControls = binding.playerView.findViewById<View>(R.id.locked_player_view)

        isControlsLocked = false

        configureInsets(playerControls)
        configureInsets(lockedControls)

        if (appPreferences.getValue(appPreferences.playerGestures)) {
            playerGestureHelper =
                PlayerGestureHelper(
                    appPreferences,
                    this,
                    binding.playerView,
                    getSystemService(AUDIO_SERVICE) as AudioManager,
                )
        }

        binding.playerView.findViewById<View>(R.id.back_button).setOnClickListener {
            finishPlayback()
        }

        val videoNameTextView = binding.playerView.findViewById<TextView>(R.id.video_name)

        val playerControlView =
            binding.playerView.findViewById<PlayerControlView>(R.id.exo_controller)
        val exoPrev = binding.playerView.findViewById<ImageButton>(R.id.exo_prev)
        val exoRew = binding.playerView.findViewById<ImageButton>(R.id.exo_rew)
        val exoFfwd = binding.playerView.findViewById<ImageButton>(R.id.exo_ffwd)
        val exoNext = binding.playerView.findViewById<ImageButton>(R.id.exo_next)
        val livePrevChannelButton =
            binding.playerView.findViewById<View>(R.id.btn_live_prev_channel)
        val liveNextChannelButton =
            binding.playerView.findViewById<View>(R.id.btn_live_next_channel)

        val audioButton = binding.playerView.findViewById<ImageButton>(R.id.btn_audio_track)
        val subtitleButton = binding.playerView.findViewById<ImageButton>(R.id.btn_subtitle)
        val speedButton = binding.playerView.findViewById<ImageButton>(R.id.btn_speed)
        val spaceSpeed = binding.playerView.findViewById<Space>(R.id.space_speed)
        val infoButton = binding.playerView.findViewById<ImageButton>(R.id.btn_info)
        val statsOverlay = binding.playbackStatsOverlay
        skipSegmentButton = binding.playerView.findViewById(R.id.btn_skip_segment)
        val pipButton = binding.playerView.findViewById<ImageButton>(R.id.btn_pip)
        val lockButton = binding.playerView.findViewById<ImageButton>(R.id.btn_lockview)
        val unlockButton = binding.playerView.findViewById<ImageButton>(R.id.btn_unlock)

        val vodTimeRow = binding.playerView.findViewById<View>(R.id.vod_time_row)
        val timeBar = binding.playerView.findViewById<DefaultTimeBar>(R.id.exo_progress)
        val liveCacheBarContainer =
            binding.playerView.findViewById<View>(R.id.live_cache_bar_container)
        val liveCacheProgressBar =
            binding.playerView.findViewById<ProgressBar>(R.id.live_cache_progress_bar)
        val liveCacheStatusText =
            binding.playerView.findViewById<TextView>(R.id.live_cache_status_text)
        val liveEpgChannelName =
            binding.playerView.findViewById<TextView>(R.id.live_epg_channel_name)
        val liveEpgProgramTitle =
            binding.playerView.findViewById<TextView>(R.id.live_epg_program_title)
        val liveEpgTimelineRow =
            binding.playerView.findViewById<View>(R.id.live_epg_timeline_row)
        val liveEpgStartTime =
            binding.playerView.findViewById<TextView>(R.id.live_epg_start_time)
        val liveEpgEndTime =
            binding.playerView.findViewById<TextView>(R.id.live_epg_end_time)
        val liveEpgNextContainer =
            binding.playerView.findViewById<View>(R.id.live_epg_next_container)
        val liveEpgNextProgram =
            binding.playerView.findViewById<TextView>(R.id.live_epg_next_program)
        val liveEpgTimeText =
            binding.playerView.findViewById<TextView>(R.id.live_epg_time_text)
        val liveEpgProgressBar =
            binding.playerView.findViewById<ProgressBar>(R.id.live_epg_progress_bar)
        val epgTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

        fun updateUnifiedLiveEpgHud(channel: JellyxChannel?, epgNowEpochSec: Long) {
            liveEpgChannelName.text =
                if (channel != null) {
                    val numberPrefix =
                        if (!channel.channelNumber.isNullOrBlank()) {
                            "CH ${channel.channelNumber} · "
                        } else {
                            ""
                        }
                    "$numberPrefix${channel.displayName}"
                } else {
                    ""
                }

            val currentProgram = channel?.currentProgram
            liveEpgProgramTitle.text =
                currentProgram?.name?.takeIf { it.isNotBlank() } ?: "Transmisión en directo"

            val nowDateTime =
                Instant.ofEpochSecond(epgNowEpochSec)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDateTime()
            val start = currentProgram?.startDate
            val end = currentProgram?.endDate
            val epgProgress = computeProgramProgress(start = start, end = end, now = nowDateTime)
            if (epgProgress != null && start != null && end != null) {
                liveEpgTimelineRow.isVisible = true
                liveEpgStartTime.text = start.format(epgTimeFormatter)
                liveEpgEndTime.text = end.format(epgTimeFormatter)
                liveEpgProgressBar.progress = (epgProgress * 1000f).toInt().coerceIn(20, 1000)
            } else {
                liveEpgTimelineRow.isVisible = false
            }

            liveEpgTimeText.isVisible = true
            liveEpgTimeText.text =
                formatLiveEpgSummary(
                    start = start,
                    end = end,
                    now = nowDateTime,
                    timeFormatter = epgTimeFormatter,
                ) ?: "Sin programación EPG disponible"

            val nextLabel =
                formatNextProgramLabel(
                    nextProgram = channel?.nextProgram,
                    timeFormatter = epgTimeFormatter,
                )
            if (nextLabel != null) {
                liveEpgNextContainer.isVisible = true
                liveEpgNextProgram.text = nextLabel
            } else {
                liveEpgNextContainer.isVisible = false
            }
        }
        val liveChannelsButton =
            binding.playerView.findViewById<ImageButton>(R.id.btn_live_channels)
        val spaceLiveChannels = binding.playerView.findViewById<Space>(R.id.space_live_channels)
        val liveFavoriteButton =
            binding.playerView.findViewById<ImageButton>(R.id.btn_live_favorite)
        val spaceLiveFavorite = binding.playerView.findViewById<Space>(R.id.space_live_favorite)
        val liveReconnectButton =
            binding.playerView.findViewById<ImageButton>(R.id.btn_live_reconnect)
        val spaceLiveReconnect = binding.playerView.findViewById<Space>(R.id.space_live_reconnect)
        val episodesButton = binding.playerView.findViewById<ImageButton>(R.id.btn_episodes)
        val spaceEpisodes = binding.playerView.findViewById<Space>(R.id.space_episodes)
        val watchPartyButton = binding.playerView.findViewById<ImageButton>(R.id.btn_watch_party)
        val spaceWatchParty = binding.playerView.findViewById<Space>(R.id.space_watch_party)

        liveChannelsButton.setOnClickListener {
            binding.playerView.hideController()
            showLiveChannelDrawerState.value = true
        }
        livePrevChannelButton.setOnClickListener { viewModel.switchChannel(-1) }
        liveNextChannelButton.setOnClickListener { viewModel.switchChannel(+1) }
        liveFavoriteButton.setOnClickListener { viewModel.toggleCurrentItemFavorite() }
        liveReconnectButton.setOnClickListener { viewModel.reconnectCurrentChannel(delayMs = 0L) }
        episodesButton.setOnClickListener {
            binding.playerView.hideController()
            showEpisodesDrawerState.value = true
        }
        watchPartyButton.setOnClickListener {
            binding.playerView.hideController()
            viewModel.refreshSyncPlayGroups()
            showWatchPartyDialogState.value = true
        }

        infoButton.setOnClickListener {
            statsOverlay.isVisible = !statsOverlay.isVisible
            if (statsOverlay.isVisible) {
                statsOverlay.text = viewModel.getPlaybackStatsText()
            }
        }
        statsOverlay.setOnClickListener { statsOverlay.isVisible = false }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { uiState ->
                        Timber.d("$uiState")
                        uiState.apply {
                            val showEndOverlay =
                                playbackEnded && similarItems.isNotEmpty() && !isInPictureInPictureMode
                            playbackEndedComposeView?.isVisible = showEndOverlay
                            if (showEndOverlay) {
                                binding.playerView.hideController()
                            }

                            // Title
                            videoNameTextView.text = currentItemTitle

                            // Live TV controls & gestures
                            playerGestureHelper?.isLiveTv = isLiveTv
                            playerControlView.setShowPreviousButton(!isLiveTv)
                            playerControlView.setShowNextButton(!isLiveTv)
                            playerControlView.setShowRewindButton(!isLiveTv)
                            playerControlView.setShowFastForwardButton(!isLiveTv)

                            val isBlocked =
                                isPlaybackBlockedByLimit ||
                                    concurrentSessionAlert?.isConcurrentStreamBlock == true

                            exoPrev.isVisible = !isLiveTv
                            exoRew.isVisible = !isLiveTv
                            exoRew.isEnabled = !isLiveTv && !isBlocked
                            exoFfwd.isVisible = !isLiveTv
                            exoFfwd.isEnabled = !isLiveTv && !isBlocked
                            exoNext.isVisible = !isLiveTv
                            livePrevChannelButton.isVisible = isLiveTv && !isBlocked
                            liveNextChannelButton.isVisible = isLiveTv && !isBlocked
                            speedButton.isVisible = !isLiveTv
                            spaceSpeed.isVisible = !isLiveTv
                            vodTimeRow.isVisible = !isLiveTv
                            timeBar.isVisible = !isLiveTv
                            timeBar.isEnabled = !isLiveTv && !isBlocked
                            liveCacheBarContainer.isVisible = isLiveTv
                            if (isLiveTv) {
                                updateUnifiedLiveEpgHud(
                                    channel = currentChannel,
                                    epgNowEpochSec = epgNowEpochSec,
                                )
                            }

                            liveChannelsButton.isVisible = isLiveTv
                            spaceLiveChannels.isVisible = isLiveTv
                            val showFavoriteButton = currentItemId != null && !isBlocked
                            liveFavoriteButton.isVisible = showFavoriteButton
                            spaceLiveFavorite.isVisible = showFavoriteButton
                            liveReconnectButton.isVisible = isLiveTv
                            spaceLiveReconnect.isVisible = isLiveTv
                            val showEpisodesButton = !isLiveTv && seasonEpisodes.isNotEmpty()
                            episodesButton.isVisible = showEpisodesButton
                            spaceEpisodes.isVisible = showEpisodesButton
                            val showWatchPartyButton = !isLiveTv && !isBlocked
                            watchPartyButton.isVisible = showWatchPartyButton
                            spaceWatchParty.isVisible = showWatchPartyButton
                            liveFavoriteButton.setImageResource(
                                if (isCurrentItemFavorite) CoreR.drawable.ic_heart_filled
                                else CoreR.drawable.ic_heart
                            )

                            // Media segment & fallback next episode
                            updateSkipSegmentButton()

                            // Trickplay
                            previewScrubListener?.let { it.currentTrickplay = currentTrickplay }

                            playerGestureHelper?.let { it.currentTrickplay = currentTrickplay }

                            // Chapters
                            if (currentChapters.isNotEmpty()) {
                                val numOfChapters = currentChapters.size
                                playerControlView.setExtraAdGroupMarkers(
                                    LongArray(numOfChapters) { index ->
                                        currentChapters[index].startPosition
                                    },
                                    BooleanArray(numOfChapters) { false },
                                )
                            } else {
                                playerControlView.setExtraAdGroupMarkers(null, null)
                            }

                            // File Loaded
                            if (isBlocked) {
                                releaseMediaSession()
                                binding.playerView.useController = false
                                binding.playerView.hideController()
                                showLiveChannelDrawerState.value = false
                                showEpisodesDrawerState.value = false
                                showWatchPartyDialogState.value = false
                                stopNextEpisodeCountdown()
                                skipSegmentButton.isVisible = false
                                audioButton.isEnabled = false
                                audioButton.imageAlpha = 75
                                lockButton.isEnabled = false
                                lockButton.imageAlpha = 75
                                subtitleButton.isEnabled = false
                                subtitleButton.imageAlpha = 75
                                speedButton.isEnabled = false
                                speedButton.imageAlpha = 75
                                pipButton.isEnabled = false
                                pipButton.imageAlpha = 75
                                updatePipParams(isPlaying = false)
                            } else if (fileLoaded) {
                                audioButton.isEnabled = true
                                audioButton.imageAlpha = 255
                                lockButton.isEnabled = true
                                lockButton.imageAlpha = 255
                                subtitleButton.isEnabled = true
                                subtitleButton.imageAlpha = 255
                                speedButton.isEnabled = true
                                speedButton.imageAlpha = 255
                                pipButton.isEnabled = true
                                pipButton.imageAlpha = 255
                            }
                        }
                    }
                }

                launch {
                    viewModel.eventsChannelFlow.collect { event ->
                        when (event) {
                            is PlayerEvents.NavigateBack -> finishPlayback()
                            is PlayerEvents.PlayerSwitched -> {
                                binding.playerView.player?.removeListener(playerUiListener)
                                binding.playerView.player = null
                                releaseMediaSession()
                                viewModel.releaseSupersededPlayer(event.previousPlayer)
                                binding.playerView.player = event.newPlayer
                                event.newPlayer.addListener(playerUiListener)
                                if (
                                    !viewModel.uiState.value.isPlaybackBlockedByLimit &&
                                        viewModel.uiState.value.concurrentSessionAlert
                                            ?.isConcurrentStreamBlock != true
                                ) {
                                    updateMediaSessionPlayer(event.newPlayer)
                                } else {
                                    releaseMediaSession()
                                }
                                previewScrubListener?.updatePlayer(event.newPlayer)
                                val zoomEnabled =
                                    playerGestureHelper?.isZoomEnabled
                                        ?: appPreferences.getValue(
                                            appPreferences.playerGesturesStartMaximized
                                        )
                                binding.playerView.resizeMode =
                                    PlayerGestureMath.resolveResizeMode(
                                        isMpvPlayer = event.newPlayer is MPVPlayer,
                                        isZoomEnabled = zoomEnabled,
                                    )
                                playerGestureHelper?.updateZoomMode(zoomEnabled)
                                (event.newPlayer as? MPVPlayer)?.updateZoomMode(zoomEnabled)
                                isBufferingState.value =
                                    event.newPlayer.playbackState == Player.STATE_BUFFERING
                                updatePipParams()
                            }
                            is PlayerEvents.IsPlayingChanged -> {
                                if (event.isPlaying) {
                                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                                } else {
                                    window.clearFlags(
                                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                                    )
                                }

                                updatePipParams(event.isPlaying)
                            }
                        }
                    }
                }

                launch {
                    while (true) {
                        if (statsOverlay.isVisible) {
                            statsOverlay.text = viewModel.getPlaybackStatsText()
                        }
                        delay(1000L)
                    }
                }

                launch {
                    while (true) {
                        if (viewModel.uiState.value.isLiveTv) {
                            val bufferSec = viewModel.getLiveBufferAheadSec()
                            liveCacheProgressBar.progress =
                                (bufferSec * 10).toInt().coerceIn(0, 300)
                            liveCacheStatusText.text =
                                String.format("Precarga: %.1fs / 30s", bufferSec)
                            updateUnifiedLiveEpgHud(
                                channel = viewModel.uiState.value.currentChannel,
                                epgNowEpochSec = viewModel.uiState.value.epgNowEpochSec,
                            )
                        }
                        delay(500L)
                    }
                }

                launch {
                    while (true) {
                        viewModel.updatePlaybackProgress()
                        delay(5000L)
                    }
                }

                val segmentsEnabled =
                    appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButton) ||
                        appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkip)
                launch {
                    while (true) {
                        if (segmentsEnabled) {
                            viewModel.updateCurrentSegment()
                        }
                        updateSkipSegmentButton()
                        delay(1000L)
                    }
                }
            }
        }

        audioButton.isEnabled = false
        audioButton.imageAlpha = 75

        lockButton.isEnabled = false
        lockButton.imageAlpha = 75

        subtitleButton.isEnabled = false
        subtitleButton.imageAlpha = 75

        speedButton.isEnabled = false
        speedButton.imageAlpha = 75

        if (isPipSupported) {
            pipButton.isEnabled = false
            pipButton.imageAlpha = 75
        } else {
            val pipSpace = binding.playerView.findViewById<Space>(R.id.space_pip)
            pipButton.isVisible = false
            pipSpace.isVisible = false
        }

        audioButton.setOnClickListener {
            TrackSelectionDialogFragment(C.TRACK_TYPE_AUDIO, viewModel)
                .show(supportFragmentManager, "trackselectiondialog")
        }

        val exoPlayerControlView = findViewById<FrameLayout>(R.id.player_controls)
        val lockedLayout = findViewById<FrameLayout>(R.id.locked_player_view)

        lockButton.setOnClickListener {
            exoPlayerControlView.visibility = View.GONE
            lockedLayout.visibility = View.VISIBLE
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
            isControlsLocked = true
            updateSkipSegmentButton()
            updatePipParams()
        }

        unlockButton.setOnClickListener {
            exoPlayerControlView.visibility = View.VISIBLE
            lockedLayout.visibility = View.GONE
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            isControlsLocked = false
            updateSkipSegmentButton()
            updatePipParams()
        }

        subtitleButton.setOnClickListener {
            TrackSelectionDialogFragment(C.TRACK_TYPE_TEXT, viewModel)
                .show(supportFragmentManager, "trackselectiondialog")
        }

        speedButton.setOnClickListener {
            SpeedSelectionDialogFragment(viewModel)
                .show(supportFragmentManager, "speedselectiondialog")
        }

        pipButton.setOnClickListener { pictureInPicture() }

        // Set marker color
        timeBar.setAdMarkerColor(Color.WHITE)

        if (appPreferences.getValue(appPreferences.playerTrickplay)) {
            val imagePreview = binding.playerView.findViewById<ImageView>(R.id.image_preview)
            val listener = PreviewScrubListener(imagePreview, timeBar, viewModel.player)
            previewScrubListener = listener

            timeBar.addListener(listener)
        }

        viewModel.initializePlayer(
            itemId = itemId,
            itemKind = itemKind ?: "",
            startFromBeginning = startFromBeginning,
        )
        hideSystemUI()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        showLiveChannelDrawerState.value = false
        showEpisodesDrawerState.value = false
        showWatchPartyDialogState.value = false
        stopNextEpisodeCountdown()
        cancelledNextEpisodeKeys.clear()

        val rawItemId = intent.extras?.getString("itemId") ?: return
        val itemId = runCatching { UUID.fromString(rawItemId) }.getOrNull() ?: return
        val itemKind = intent.extras?.getString("itemKind")
        val startFromBeginning = intent.extras?.getBoolean("startFromBeginning") ?: false

        viewModel.initializePlayer(
            itemId = itemId,
            itemKind = itemKind ?: "",
            startFromBeginning = startFromBeginning,
        )
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val state = viewModel.uiState.value
        val isBlocked =
            state.isPlaybackBlockedByLimit ||
                state.concurrentSessionAlert?.isConcurrentStreamBlock == true
        if (
            !isBlocked &&
                Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
                appPreferences.getValue(appPreferences.playerPipGesture) &&
                viewModel.player.isPlaying &&
                !isControlsLocked
        ) {
            pictureInPicture()
        }
    }

    override fun onDestroy() {
        stopNextEpisodeCountdown()
        if (::binding.isInitialized) {
            binding.playerView.player?.removeListener(playerUiListener)
        }
        super.onDestroy()
    }

    private fun finishPlayback() {
        try {
            viewModel.player.clearVideoSurfaceView(
                binding.playerView.videoSurfaceView as SurfaceView
            )
        } catch (e: Exception) {
            Timber.e(e)
        }
        finish()
    }

    private fun stopNextEpisodeCountdown() {
        nextEpisodeCountdownJob?.cancel()
        nextEpisodeCountdownJob = null
        nextEpisodeCountdownKey = null
        nextEpisodeCountdownSecondsState.value = null
    }

    private fun cancelNextEpisodeCountdown(key: String?) {
        stopNextEpisodeCountdown()
        if (key != null) {
            cancelledNextEpisodeKeys.add(key)
        }
    }

    private fun startNextEpisodeCountdownIfNeeded(key: String) {
        if (key in cancelledNextEpisodeKeys) return
        if (nextEpisodeCountdownKey == key && nextEpisodeCountdownJob?.isActive == true) return
        stopNextEpisodeCountdown()
        nextEpisodeCountdownKey = key
        nextEpisodeCountdownJob =
            lifecycleScope.launch {
                for (seconds in PlayerViewModel.NEXT_EPISODE_COUNTDOWN_SECONDS downTo 1) {
                    val currentState = viewModel.uiState.value
                    if (
                        isInPictureInPictureMode ||
                            currentState.playbackEnded ||
                            isControlsLocked ||
                            currentState.isLiveTv ||
                            currentState.isPlaybackBlockedByLimit
                    ) {
                        stopNextEpisodeCountdown()
                        return@launch
                    }
                    nextEpisodeCountdownSecondsState.value = seconds
                    delay(1000L)
                }
                stopNextEpisodeCountdown()
                if (!viewModel.uiState.value.playbackEnded && !isFinishing && !isDestroyed) {
                    viewModel.player.seekToNextMediaItem()
                }
            }
    }

    private fun updateSkipSegmentButton() {
        if (!::skipSegmentButton.isInitialized) return
        val state = viewModel.uiState.value
        val canShow = !isInPictureInPictureMode && !state.playbackEnded && !isControlsLocked
        if (!canShow) {
            stopNextEpisodeCountdown()
            skipSegmentButton.isVisible = false
            return
        }

        val player = viewModel.player
        val hasNext = !state.isLiveTv && (player.hasNextMediaItem() || state.hasNextEpisode)

        val segment = state.currentSegment
        if (segment != null) {
            if (segment.type == JellyxSegmentType.OUTRO && hasNext) {
                val outroKey = "outro_${state.currentItemId}_${segment.startTicks}"
                if (outroKey !in cancelledNextEpisodeKeys) {
                    skipSegmentButton.isVisible = false
                    startNextEpisodeCountdownIfNeeded(outroKey)
                    return
                }
            } else {
                stopNextEpisodeCountdown()
            }
            skipSegmentButton.text = getString(state.currentSkipButtonStringRes)
            skipSegmentButton.isVisible = true
            skipSegmentButton.setOnClickListener {
                viewModel.skipSegment(segment)
                skipSegmentButton.isVisible = false
            }
            return
        }

        val durationMs = player.duration
        val positionMs = player.currentPosition
        val remainingMs =
            if (durationMs > 0L && positionMs >= 0L) {
                (durationMs - positionMs).coerceAtLeast(0L)
            } else {
                0L
            }
        val showFallbackNextEpisode =
            hasNext &&
                durationMs > 0L &&
                remainingMs in 1L..PlayerViewModel.NEXT_EPISODE_FALLBACK_WINDOW_MS

        if (showFallbackNextEpisode) {
            val fallbackKey = "fallback_${state.currentItemId}"
            if (fallbackKey !in cancelledNextEpisodeKeys) {
                skipSegmentButton.isVisible = false
                startNextEpisodeCountdownIfNeeded(fallbackKey)
            } else {
                skipSegmentButton.text = getString(PlayerLocalR.string.player_controls_next_episode)
                skipSegmentButton.isVisible = true
                skipSegmentButton.setOnClickListener {
                    player.seekToNextMediaItem()
                    skipSegmentButton.isVisible = false
                }
            }
        } else {
            stopNextEpisodeCountdown()
            skipSegmentButton.isVisible = false
        }
    }

    private fun pipParams(
        enableAutoEnter: Boolean =
            appPreferences.getValue(appPreferences.playerPipGesture) &&
                viewModel.player.isPlaying &&
                !isControlsLocked &&
                !viewModel.uiState.value.isPlaybackBlockedByLimit,
        clearActions: Boolean =
            viewModel.uiState.value.isPlaybackBlockedByLimit ||
                viewModel.uiState.value.concurrentSessionAlert?.isConcurrentStreamBlock == true,
    ): PictureInPictureParams {
        val videoSize = binding.playerView.player?.videoSize ?: VideoSize.UNKNOWN
        val geometry =
            PipParamsHelper.computeSafePipGeometry(
                videoWidth = videoSize.width,
                videoHeight = videoSize.height,
                pixelWidthHeightRatio = videoSize.pixelWidthHeightRatio,
                viewWidth = binding.playerView.width,
                viewHeight = binding.playerView.height,
            )

        val builder =
            PictureInPictureParams.Builder()
                .setAspectRatio(Rational(geometry.aspectNumerator, geometry.aspectDenominator))

        if (geometry.hasValidSourceRect) {
            builder.setSourceRectHint(
                Rect(
                    geometry.sourceLeft,
                    geometry.sourceTop,
                    geometry.sourceRight,
                    geometry.sourceBottom,
                )
            )
        }

        if (clearActions) {
            builder.setActions(emptyList())
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(enableAutoEnter && !clearActions)
            builder.setSeamlessResizeEnabled(true)
        }

        return builder.build()
    }

    private fun updatePipParams(isPlaying: Boolean = viewModel.player.isPlaying) {
        if (!isPipSupported || isFinishing || isDestroyed || !::binding.isInitialized) {
            return
        }
        val state = viewModel.uiState.value
        val isBlocked =
            state.isPlaybackBlockedByLimit ||
                state.concurrentSessionAlert?.isConcurrentStreamBlock == true
        val autoEnter =
            !isBlocked &&
                appPreferences.getValue(appPreferences.playerPipGesture) &&
                isPlaying &&
                !isControlsLocked
        runCatching {
                setPictureInPictureParams(
                    pipParams(enableAutoEnter = autoEnter, clearActions = isBlocked)
                )
            }
            .onFailure { Timber.w(it, "Failed to update PiP params") }
    }

    private fun pictureInPicture() {
        val state = viewModel.uiState.value
        if (
            !isPipSupported ||
                isFinishing ||
                isDestroyed ||
                state.isPlaybackBlockedByLimit ||
                state.concurrentSessionAlert?.isConcurrentStreamBlock == true
        ) {
            return
        }

        val autoEnter =
            appPreferences.getValue(appPreferences.playerPipGesture) && viewModel.player.isPlaying
        runCatching { enterPictureInPictureMode(pipParams(enableAutoEnter = autoEnter)) }
            .onFailure { Timber.w(it, "Failed to enter PiP mode") }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPipState.value = isInPictureInPictureMode
        viewModel.updatePictureInPictureMode(isInPictureInPictureMode)
        liveTvOverlayComposeView?.isVisible = !isInPictureInPictureMode
        when (isInPictureInPictureMode) {
            true -> {
                binding.playerView.useController = false
                binding.playerView.hideController()
                skipSegmentButton.isVisible = false
                playbackEndedComposeView?.isVisible = false

                wasZoom = playerGestureHelper?.isZoomEnabled == true
                playerGestureHelper?.updateZoomMode(false)

                // Brightness mode Auto
                window.attributes =
                    window.attributes.apply {
                        screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    }
            }

            false -> {
                val state = viewModel.uiState.value
                val isBlocked =
                    state.isPlaybackBlockedByLimit ||
                        state.concurrentSessionAlert?.isConcurrentStreamBlock == true
                binding.playerView.useController = !isBlocked
                if (isBlocked) {
                    binding.playerView.hideController()
                }
                playerGestureHelper?.updateZoomMode(wasZoom)
                updateSkipSegmentButton()
                playbackEndedComposeView?.isVisible =
                    state.playbackEnded && state.similarItems.isNotEmpty()
                updatePipParams()

                // Override auto brightness
                if (
                    appPreferences.getValue(appPreferences.playerGesturesVB) &&
                        appPreferences.getValue(appPreferences.playerGesturesBrightnessRemember)
                ) {
                    window.attributes =
                        window.attributes.apply {
                            screenBrightness =
                                appPreferences.getValue(appPreferences.playerBrightness)
                        }
                }
            }
        }
    }
}

@Composable
private fun MobilePlaybackEndedOverlay(
    currentTitle: String,
    isFavorite: Boolean,
    recommendations: List<JellyxItem>,
    onToggleFavorite: () -> Unit,
    onExit: () -> Unit,
    onSelectItem: (JellyxItem) -> Unit,
) {
    Box(
        modifier =
            Modifier.fillMaxSize()
                .background(ComposeColor.Black.copy(alpha = 0.9f))
                .padding(horizontal = 24.dp, vertical = 20.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ComposeText(
                    text = "Recomendados para ti",
                    color = ComposeColor.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                )
                if (currentTitle.isNotBlank()) {
                    ComposeText(
                        text = "Porque viste $currentTitle",
                        color = ComposeColor.White.copy(alpha = 0.72f),
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                items(recommendations, key = { it.id }) { item ->
                    Column(
                        modifier =
                            Modifier.width(160.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(ComposeColor.White.copy(alpha = 0.08f))
                                .clickable { onSelectItem(item) }
                                .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AsyncImage(
                            model = item.images.backdrop ?: item.images.primary,
                            contentDescription = item.name,
                            contentScale = ContentScale.Crop,
                            modifier =
                                Modifier.fillMaxWidth()
                                    .height(92.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(ComposeColor.DarkGray),
                        )
                        ComposeText(
                            text = item.name,
                            color = ComposeColor.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ComposeButton(onClick = onToggleFavorite) {
                    ComposeIcon(
                        painter =
                            painterResource(
                                id =
                                    if (isFavorite) CoreR.drawable.ic_heart_filled
                                    else CoreR.drawable.ic_heart
                            ),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    ComposeText(text = if (isFavorite) "En Mi lista" else "Agregar a Mi lista")
                }
                OutlinedButton(onClick = onExit) {
                    ComposeText(text = "Salir", color = ComposeColor.White)
                }
            }
        }
    }
}

@Composable
private fun LiveTvChannelDrawer(
    channels: List<JellyxChannel>,
    currentChannelId: UUID?,
    epgNowEpochSec: Long,
    timeFormatter: DateTimeFormatter,
    onSelectChannel: (UUID) -> Unit,
    onToggleFavorite: (UUID) -> Unit,
    onDismiss: () -> Unit,
) {
    val categories = remember(channels) {
        channels.map { it.group.trim() }.filter { it.isNotBlank() }.distinct()
    }
    var selectedFilter by remember { mutableStateOf("Todos") }
    val filterOptions = remember(categories) {
        buildList {
            add("Todos")
            add("Favoritos")
            addAll(categories)
        }
    }
    val filteredChannels = remember(channels, selectedFilter) {
        when (selectedFilter) {
            "Todos" -> channels
            "Favoritos" -> channels.filter { it.favorite }
            else -> channels.filter { it.group.trim() == selectedFilter }
        }
    }
    val nowDateTime = remember(epgNowEpochSec) {
        Instant.ofEpochSecond(epgNowEpochSec)
            .atZone(ZoneId.systemDefault())
            .toLocalDateTime()
    }
    val currentIndex = remember(filteredChannels, currentChannelId) {
        filteredChannels.indexOfFirst { it.id == currentChannelId }
    }
    val targetScrollIndex = if (currentIndex >= 0) (currentIndex - 2).coerceAtLeast(0) else 0
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = targetScrollIndex)
    LaunchedEffect(currentChannelId, selectedFilter) {
        listState.scrollToItem(targetScrollIndex)
    }

    Row(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier =
                Modifier.width(300.dp)
                    .fillMaxHeight()
                    .background(ComposeColor(0xCC0A0E17))
                    .border(1.dp, ComposeColor.White.copy(alpha = 0.12f))
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                    ) {}
                    .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                ComposeText(
                    text = "Canales (${filteredChannels.size})",
                    color = ComposeColor.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
                IconButton(onClick = onDismiss) {
                    ComposeIcon(
                        painter = painterResource(CoreR.drawable.ic_x),
                        contentDescription = "Cerrar",
                        tint = ComposeColor.White,
                    )
                }
            }

            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(filterOptions, key = { it }) { filter ->
                    val isFilterSelected = filter == selectedFilter
                    val chipShape = RoundedCornerShape(16.dp)
                    Box(
                        modifier =
                            Modifier.clip(chipShape)
                                .background(
                                    if (isFilterSelected) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
                                    } else {
                                        ComposeColor.White.copy(alpha = 0.08f)
                                    }
                                )
                                .border(
                                    width = 1.dp,
                                    color =
                                        if (isFilterSelected) MaterialTheme.colorScheme.primary
                                        else ComposeColor.White.copy(alpha = 0.14f),
                                    shape = chipShape,
                                )
                                .clickable { selectedFilter = filter }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        ComposeText(
                            text = filter,
                            color =
                                if (isFilterSelected) ComposeColor.White
                                else ComposeColor.White.copy(alpha = 0.78f),
                            fontSize = 11.sp,
                            fontWeight =
                                if (isFilterSelected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(filteredChannels, key = { it.id }) { channel ->
                    val isSelected = channel.id == currentChannelId
                    val itemShape = RoundedCornerShape(10.dp)
                    val logoModel = channel.images.primary ?: channel.images.backdrop
                    val program = channel.currentProgram
                    val epgProgress =
                        computeProgramProgress(
                            start = program?.startDate,
                            end = program?.endDate,
                            now = nowDateTime,
                        )
                    Row(
                        modifier =
                            Modifier.fillMaxWidth()
                                .clip(itemShape)
                                .background(
                                    if (isSelected) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
                                    } else {
                                        ComposeColor.White.copy(alpha = 0.05f)
                                    }
                                )
                                .then(
                                    if (isSelected) {
                                        Modifier.border(
                                            1.5.dp,
                                            MaterialTheme.colorScheme.primary,
                                            itemShape,
                                        )
                                    } else {
                                        Modifier
                                    }
                                )
                                .clickable { onSelectChannel(channel.id) }
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!channel.channelNumber.isNullOrBlank()) {
                            ComposeText(
                                text = channel.channelNumber.orEmpty(),
                                color = ComposeColor.White.copy(alpha = 0.65f),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.widthIn(min = 24.dp),
                            )
                        }

                        if (logoModel != null) {
                            AsyncImage(
                                model = logoModel,
                                contentDescription = channel.displayName,
                                contentScale = ContentScale.Fit,
                                error = painterResource(CoreR.drawable.ic_tv),
                                placeholder = painterResource(CoreR.drawable.ic_tv),
                                modifier =
                                    Modifier.size(34.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(ComposeColor.White.copy(alpha = 0.08f))
                                        .padding(2.dp),
                            )
                        } else {
                            Box(
                                modifier =
                                    Modifier.size(34.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(ComposeColor.White.copy(alpha = 0.08f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                ComposeIcon(
                                    painter = painterResource(CoreR.drawable.ic_tv),
                                    contentDescription = channel.displayName,
                                    tint = ComposeColor.White.copy(alpha = 0.75f),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                ComposeText(
                                    text = channel.displayName,
                                    color = ComposeColor.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (isSelected) {
                                    ComposeText(
                                        text = "Actual",
                                        color = ComposeColor.White,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        modifier =
                                            Modifier.clip(RoundedCornerShape(6.dp))
                                                .background(
                                                    MaterialTheme.colorScheme.primary.copy(
                                                        alpha = 0.85f
                                                    )
                                                )
                                                .padding(horizontal = 5.dp, vertical = 1.dp),
                                    )
                                }
                            }
                            val programLabel =
                                if (program != null && program.name.isNotBlank()) {
                                    val endSuffix =
                                        program.endDate?.let { " · ${it.format(timeFormatter)}" }
                                            ?: ""
                                    "${program.name}$endSuffix"
                                } else {
                                    "En vivo"
                                }
                            ComposeText(
                                text = programLabel,
                                color = ComposeColor.White.copy(alpha = 0.65f),
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (epgProgress != null) {
                                Box(
                                    modifier =
                                        Modifier.fillMaxWidth()
                                            .height(3.dp)
                                            .clip(RoundedCornerShape(2.dp))
                                            .background(ComposeColor.White.copy(alpha = 0.16f))
                                ) {
                                    Box(
                                        modifier =
                                            Modifier.fillMaxWidth(
                                                    epgProgress.coerceIn(0.03f, 1f)
                                                )
                                                .fillMaxHeight()
                                                .clip(RoundedCornerShape(2.dp))
                                                .background(MaterialTheme.colorScheme.primary)
                                    )
                                }
                            }
                        }

                        IconButton(
                            onClick = { onToggleFavorite(channel.id) },
                            modifier = Modifier.size(32.dp),
                        ) {
                            ComposeIcon(
                                painter =
                                    painterResource(
                                        id =
                                            if (channel.favorite) CoreR.drawable.ic_heart_filled
                                            else CoreR.drawable.ic_heart
                                    ),
                                contentDescription = "Favorito",
                                tint =
                                    if (channel.favorite) ComposeColor(0xFFEF4444)
                                    else ComposeColor.White.copy(alpha = 0.7f),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }

        Box(
            modifier =
                Modifier.weight(1f)
                    .fillMaxHeight()
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                    ) {
                        onDismiss()
                    }
        )
    }
}

@Composable
private fun VodEpisodesDrawer(
    episodes: List<JellyxEpisode>,
    currentEpisodeId: UUID?,
    onSelectEpisode: (UUID) -> Unit,
    onDismiss: () -> Unit,
) {
    val currentIndex = remember(episodes, currentEpisodeId) {
        episodes.indexOfFirst { it.id == currentEpisodeId }
    }
    val targetScrollIndex = if (currentIndex >= 0) (currentIndex - 2).coerceAtLeast(0) else 0
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = targetScrollIndex)
    LaunchedEffect(episodes, currentEpisodeId) {
        listState.scrollToItem(targetScrollIndex)
    }

    Row(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier =
                Modifier.width(320.dp)
                    .fillMaxHeight()
                    .background(ComposeColor(0xD60A0E17))
                    .border(1.dp, ComposeColor.White.copy(alpha = 0.14f))
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                    ) {}
                    .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                ComposeText(
                    text = "Episodios (${episodes.size})",
                    color = ComposeColor.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
                IconButton(onClick = onDismiss) {
                    ComposeIcon(
                        painter = painterResource(CoreR.drawable.ic_x),
                        contentDescription = "Cerrar",
                        tint = ComposeColor.White,
                    )
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(episodes, key = { it.id }) { episode ->
                    val isSelected = episode.id == currentEpisodeId
                    val itemShape = RoundedCornerShape(10.dp)
                    Row(
                        modifier =
                            Modifier.fillMaxWidth()
                                .clip(itemShape)
                                .background(
                                    if (isSelected) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
                                    } else {
                                        ComposeColor.White.copy(alpha = 0.05f)
                                    }
                                )
                                .then(
                                    if (isSelected) {
                                        Modifier.border(
                                            1.5.dp,
                                            MaterialTheme.colorScheme.primary,
                                            itemShape,
                                        )
                                    } else {
                                        Modifier
                                    }
                                )
                                .clickable { onSelectEpisode(episode.id) }
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val thumb = episode.images.primary ?: episode.images.backdrop
                        if (thumb != null) {
                            AsyncImage(
                                model = thumb,
                                contentDescription = episode.name,
                                contentScale = ContentScale.Crop,
                                modifier =
                                    Modifier.size(width = 72.dp, height = 42.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(ComposeColor.White.copy(alpha = 0.08f)),
                            )
                        } else {
                            Box(
                                modifier =
                                    Modifier.size(width = 72.dp, height = 42.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(ComposeColor.White.copy(alpha = 0.08f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                ComposeIcon(
                                    painter = painterResource(CoreR.drawable.ic_play),
                                    contentDescription = episode.name,
                                    tint = ComposeColor.White.copy(alpha = 0.75f),
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                ComposeText(
                                    text =
                                        "S${episode.parentIndexNumber}:E${episode.indexNumber} · ${episode.name}",
                                    color = ComposeColor.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (isSelected) {
                                    ComposeText(
                                        text = "Reproduciendo",
                                        color = ComposeColor.White,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        modifier =
                                            Modifier.clip(RoundedCornerShape(6.dp))
                                                .background(
                                                    MaterialTheme.colorScheme.primary.copy(
                                                        alpha = 0.85f
                                                    )
                                                )
                                                .padding(horizontal = 5.dp, vertical = 1.dp),
                                    )
                                }
                            }
                            if (episode.overview.isNotBlank()) {
                                ComposeText(
                                    text = episode.overview,
                                    color = ComposeColor.White.copy(alpha = 0.65f),
                                    fontSize = 11.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        if (episode.played) {
                            ComposeIcon(
                                painter = painterResource(CoreR.drawable.ic_check),
                                contentDescription = "Visto",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }

        Box(
            modifier =
                Modifier.weight(1f)
                    .fillMaxHeight()
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                    ) {
                        onDismiss()
                    }
        )
    }
}

@Composable
private fun WatchPartyDialog(
    groups: List<SyncPlayGroupInfo>,
    activeGroupName: String?,
    onCreateGroup: (String) -> Unit,
    onJoinGroup: (SyncPlayGroupInfo) -> Unit,
    onLeaveGroup: () -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    var groupNameInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { ComposeText(text = "Watch Party (SyncPlay)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!activeGroupName.isNullOrBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        ComposeText(
                            text = "Grupo activo: $activeGroupName",
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TextButton(onClick = onLeaveGroup) { ComposeText("Salir") }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = groupNameInput,
                        onValueChange = { groupNameInput = it },
                        placeholder = { ComposeText("Nombre de la sala") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    ComposeButton(
                        onClick = {
                            val name = groupNameInput.trim()
                            if (name.isNotEmpty()) {
                                onCreateGroup(name)
                                groupNameInput = ""
                            }
                        }
                    ) {
                        ComposeText("Crear")
                    }
                }

                if (groups.isEmpty()) {
                    ComposeText(
                        text = "No hay salas activas.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().height(160.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(groups, key = { it.groupId }) { group ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                ComposeText(
                                    text = "${group.groupName} (${group.participants.size})",
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                TextButton(onClick = { onJoinGroup(group) }) {
                                    ComposeText("Unirse")
                                }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onRefresh) { ComposeText("Actualizar") } },
        confirmButton = { TextButton(onClick = onDismiss) { ComposeText("Cerrar") } },
    )
}
