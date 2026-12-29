package dev.jdtech.jellyfin.player.local.mpv

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import androidx.core.content.getSystemService
import androidx.media3.common.AdPlaybackState
import androidx.media3.common.AudioAttributes
import androidx.media3.common.BasePlayer
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.FlagSet
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Player.Commands
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.audio.AudioFocusRequestCompat
import androidx.media3.common.audio.AudioManagerCompat
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.Clock
import androidx.media3.common.util.ListenerSet
import androidx.media3.common.util.Size
import androidx.media3.common.util.Util
import dev.jdtech.mpv.MPVLib
import dev.jdtech.mpv.MPVLib.MpvEvent
import dev.jdtech.mpv.MPVLib.MpvFormat
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber

data class MpvPlaybackStats(
    val width: Int = 0,
    val height: Int = 0,
    val fps: Double? = null,
    val videoCodec: String? = null,
    val hwdec: String? = null,
    val videoBitrateBps: Long? = null,
    val primaries: String? = null,
    val gamma: String? = null,
    val audioCodec: String? = null,
    val audioChannels: Int? = null,
    val audioSampleRate: Int? = null,
    val audioBitrateBps: Long? = null,
    val audioLang: String? = null,
    val audioOutput: String? = null,
    val droppedFrames: Int = 0,
    val decoderDroppedFrames: Int = 0,
    val voDelayedFrames: Int = 0,
    val bufferAheadSec: Double = 0.0,
    val avSyncMs: Double? = null,
)

class MPVPlayer(
    context: Context,
    private val audioAttributes: AudioAttributes = AudioAttributes.DEFAULT,
    private val handleAudioFocus: Boolean = true,
    private var trackSelectionParameters: TrackSelectionParameters =
        TrackSelectionParameters.DEFAULT,
    private val seekBackIncrement: Long = C.DEFAULT_SEEK_BACK_INCREMENT_MS,
    private val seekForwardIncrement: Long = C.DEFAULT_SEEK_FORWARD_INCREMENT_MS,
    private val pauseAtEndOfMediaItems: Boolean = false,
    videoOutput: String = "gpu-next",
    audioOutput: String = "aaudio",
    hwDec: String = "mediacodec",
    private val isLowRamDevice: Boolean = false,
    private val totalRamMb: Long = 4096L,
    private val isLiveTvMode: Boolean = false,
) : BasePlayer(), MPVLib.EventObserver, AudioManager.OnAudioFocusChangeListener {
    val liveTvMode: Boolean
        get() = isLiveTvMode

    private val mpvLib: MPVLib
    private val audioManager: AudioManager by lazy { context.getSystemService()!! }
    private var audioFocusCallback: () -> Unit = {}
    private lateinit var audioFocusRequest: AudioFocusRequestCompat
    private val handler: Handler = Handler(context.mainLooper)
    private val isLowEndProfile: Boolean =
        MpvOptionsResolver.resolveIsLowEndProfile(isLowRamDevice, totalRamMb)
    private val effectiveVideoOutput: String =
        MpvOptionsResolver.resolveEffectiveVideoOutput(videoOutput, isLowEndProfile)
    private val effectiveHwDec: String = MpvOptionsResolver.resolveEffectiveHwDec(hwDec)
    private var isSurfaceAttached: Boolean = false
    private var pendingPrepare: Boolean = false
    private val pendingPrepareFallbackRunnable = Runnable {
        if (pendingPrepare && !isReleased) {
            pendingPrepare = false
            executePrepare()
            if (currentPlayWhenReady) {
                mpvLib.setPropertyBoolean("pause", false)
            }
        }
    }

    private constructor(
        builder: Builder
    ) : this(
        context = builder.context,
        audioAttributes = builder.audioAttributes,
        handleAudioFocus = builder.handleAudioFocus,
        trackSelectionParameters = builder.trackSelectionParameters,
        seekBackIncrement = builder.seekBackIncrementMs,
        seekForwardIncrement = builder.seekForwardIncrementMs,
        pauseAtEndOfMediaItems = builder.pauseAtEndOfMediaItems,
        videoOutput = builder.videoOutput,
        audioOutput = builder.audioOutput,
        hwDec = builder.hwDec,
        isLowRamDevice = builder.isLowRamDevice,
        totalRamMb = builder.totalRamMb,
        isLiveTvMode = builder.isLiveTvMode,
    )

    class Builder(val context: Context) {
        var audioAttributes: AudioAttributes = AudioAttributes.DEFAULT
            private set

        var handleAudioFocus: Boolean = true
            private set

        var trackSelectionParameters: TrackSelectionParameters = TrackSelectionParameters.DEFAULT
            private set

        var seekBackIncrementMs: Long = C.DEFAULT_SEEK_BACK_INCREMENT_MS
            private set

        var seekForwardIncrementMs: Long = C.DEFAULT_SEEK_FORWARD_INCREMENT_MS
            private set

        var pauseAtEndOfMediaItems: Boolean = false
            private set

        var videoOutput: String = "gpu-next"
            private set

        var audioOutput: String = "aaudio"
            private set

        var hwDec: String = "mediacodec"
            private set

        var isLowRamDevice: Boolean = false
            private set

        var totalRamMb: Long = 4096L
            private set

        var isLiveTvMode: Boolean = false
            private set

        fun setAudioAttributes(audioAttributes: AudioAttributes, handleAudioFocus: Boolean) =
            apply {
                this.audioAttributes = audioAttributes
                this.handleAudioFocus = handleAudioFocus
            }

        fun setTrackSelectionParameters(trackSelectionParameters: TrackSelectionParameters) =
            apply {
                this.trackSelectionParameters = trackSelectionParameters
            }

        fun setSeekBackIncrementMs(seekBackIncrementMs: Long) = apply {
            this.seekBackIncrementMs = seekBackIncrementMs
        }

        fun setSeekForwardIncrementMs(seekForwardIncrementMs: Long) = apply {
            this.seekForwardIncrementMs = seekForwardIncrementMs
        }

        fun setPauseAtEndOfMediaItems(pauseAtEndOfMediaItems: Boolean) = apply {
            this.pauseAtEndOfMediaItems = pauseAtEndOfMediaItems
        }

        fun setVideoOutput(videoOutput: String) = apply { this.videoOutput = videoOutput }

        fun setAudioOutput(audioOutput: String) = apply { this.audioOutput = audioOutput }

        fun setHwDec(hwDec: String) = apply { this.hwDec = hwDec }

        fun setDeviceMemoryProfile(isLowRamDevice: Boolean, totalRamMb: Long) = apply {
            this.isLowRamDevice = isLowRamDevice
            this.totalRamMb = totalRamMb
        }

        fun setLiveTvMode(isLiveTv: Boolean) = apply { this.isLiveTvMode = isLiveTv }

        fun build() = MPVPlayer(this)
    }

    init {
        val configDir = File(context.filesDir, "mpv")
        val cacheDir = File(context.cacheDir, "mpv")

        setupDirectories(context, configDir, cacheDir)

        mpvLib =
            MPVLib.create(context) ?: throw IllegalStateException("MPVLib.create() returned null")

        // General
        mpvLib.setOptionString("config", "yes")
        mpvLib.setOptionString("config-dir", configDir.path)
        for (opt in arrayOf("gpu-shader-cache-dir", "icc-cache-dir")) mpvLib.setOptionString(
            opt,
            cacheDir.path,
        )
        val effectiveAudioOutput =
            MpvOptionsResolver.resolveEffectiveAudioOutput(
                audioOutput = audioOutput,
                isLowRamDevice = isLowRamDevice,
                totalRamMb = totalRamMb,
                sdkInt = Build.VERSION.SDK_INT,
            )
        mpvLib.setOptionString("profile", "fast")
        mpvLib.setOptionString("vo", effectiveVideoOutput)
        mpvLib.setOptionString("ao", effectiveAudioOutput)
        if (isLowEndProfile || Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
            mpvLib.setOptionString("audio-format", "s16")
        }
        mpvLib.setOptionString("gpu-context", "android")
        mpvLib.setOptionString("opengl-es", "yes")
        mpvLib.setOptionString("keepaspect", "yes")
        mpvLib.setOptionString("video-sync", "audio")
        mpvLib.setOptionString("interpolation", "no")
        mpvLib.setOptionString("framedrop", "vo")
        if (isLowEndProfile) {
            mpvLib.setOptionString("scale", "bilinear")
            mpvLib.setOptionString("cscale", "bilinear")
            mpvLib.setOptionString("dither-depth", "no")
            mpvLib.setOptionString("sigmoid-upscaling", "no")
        }
        if (!isLowEndProfile && totalRamMb >= 4000L) {
            mpvLib.setOptionString("target-colorspace-hint", "yes")
        }

        // Hardware video decoding (zero-copy mediacodec first, copy-back fallback before CPU SW)
        mpvLib.setOptionString("hwdec", effectiveHwDec)
        mpvLib.setOptionString("hwdec-codecs", "all")
        mpvLib.setOptionString("vd-lavc-fast", "yes")

        // TLS & Network resilience for IPTV / HLS / Real-Debrid VFS delays
        mpvLib.setOptionString("tls-verify", "no")
        mpvLib.setOptionString("user-agent", "VLC/3.0.20 LibVLC/3.0.20")
        mpvLib.setOptionString("network-timeout", "25")
        mpvLib.setOptionString(
            "stream-lavf-o",
            MpvOptionsResolver.resolveLavfStreamOptions(isLiveTvMode),
        )
        if (!isLiveTvMode) {
            mpvLib.setOptionString("demuxer-seekable-cache", "yes")
        }

        // Cache
        mpvLib.setOptionString("cache", "yes")
        mpvLib.setOptionString("cache-secs", if (isLiveTvMode) "30" else "60")
        mpvLib.setOptionString("demuxer-readahead-secs", if (isLiveTvMode) "15" else "35")
        mpvLib.setOptionString("cache-pause-initial", "yes")
        mpvLib.setOptionString("cache-pause-wait", if (isLiveTvMode) "1.5" else "4")
        val (maxBytes, maxBackBytes) =
            when {
                totalRamMb <= 1536L -> "36MiB" to "12MiB"
                isLowRamDevice || totalRamMb <= 2500L -> "56MiB" to "16MiB"
                totalRamMb <= 3500L -> "64MiB" to "24MiB"
                totalRamMb >= 4000L -> "128MiB" to "48MiB"
                else -> "96MiB" to "32MiB"
            }
        mpvLib.setOptionString("demuxer-max-bytes", maxBytes)
        mpvLib.setOptionString("demuxer-max-back-bytes", maxBackBytes)

        // Subs
        mpvLib.setOptionString("sub-scale-with-window", "yes")
        mpvLib.setOptionString("sub-use-margins", "no")
        mpvLib.setOptionString("sub-pos", "98")
        mpvLib.setOptionString("sub-margin-y", "14")
        mpvLib.setOptionString("sub-font-size", "44")
        mpvLib.setOptionString("sub-back-color", "#00000000")
        mpvLib.setOptionString("sub-border-size", "2.5")

        // Language
        trackSelectionParameters.preferredAudioLanguages.firstOrNull()?.let {
            mpvLib.setOptionString("alang", resolveMpvLanguageList(it))
        }
        trackSelectionParameters.preferredTextLanguages.firstOrNull()?.let {
            mpvLib.setOptionString("slang", resolveMpvLanguageList(it))
        }

        // Other options
        mpvLib.setOptionString("force-window", "no")
        mpvLib.setOptionString("keep-open", "always")
        mpvLib.setOptionString("save-position-on-quit", "no")
        mpvLib.setOptionString("ytdl", "no")
        mpvLib.setOptionString("audio-set-media-role", "yes")

        mpvLib.init()

        mpvLib.addObserver(this)

        // Observe properties
        data class Property(val name: String, val format: Int)
        arrayOf(
                Property("track-list", MpvFormat.MPV_FORMAT_STRING),
                Property("paused-for-cache", MpvFormat.MPV_FORMAT_FLAG),
                Property("eof-reached", MpvFormat.MPV_FORMAT_FLAG),
                Property("seekable", MpvFormat.MPV_FORMAT_FLAG),
                Property("time-pos", MpvFormat.MPV_FORMAT_DOUBLE),
                Property("duration", MpvFormat.MPV_FORMAT_INT64),
                Property("demuxer-cache-time", MpvFormat.MPV_FORMAT_INT64),
                Property("demuxer-cache-duration", MpvFormat.MPV_FORMAT_DOUBLE),
                Property("speed", MpvFormat.MPV_FORMAT_DOUBLE),
                Property("dwidth", MpvFormat.MPV_FORMAT_INT64),
                Property("dheight", MpvFormat.MPV_FORMAT_INT64),
                Property("playlist-count", MpvFormat.MPV_FORMAT_INT64),
                Property("playlist-current-pos", MpvFormat.MPV_FORMAT_INT64),
                Property("vo", MpvFormat.MPV_FORMAT_STRING),
                Property("current-vo", MpvFormat.MPV_FORMAT_STRING),
                Property("hwdec-current", MpvFormat.MPV_FORMAT_STRING),
                Property("video-codec", MpvFormat.MPV_FORMAT_STRING),
                Property("audio-codec", MpvFormat.MPV_FORMAT_STRING),
            )
            .forEach { (name, format) -> mpvLib.observeProperty(name, format) }

        if (handleAudioFocus) {
            audioFocusRequest =
                AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(audioAttributes)
                    .setOnAudioFocusChangeListener(this)
                    .build()
            val res = AudioManagerCompat.requestAudioFocus(audioManager, audioFocusRequest)
            if (res != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                mpvLib.setPropertyBoolean("pause", true)
            }
        }
    }

    private fun setupDirectories(context: Context, configDir: File, cacheDir: File) {
        Timber.i("mpv config dir: $configDir")
        Timber.i("mpv cache dir: $cacheDir")

        if (!configDir.exists()) configDir.mkdirs()
        if (!cacheDir.exists()) cacheDir.mkdirs()

        writeFontsConf(context, configDir)
    }

    private fun writeFontsConf(context: Context, configDir: File) {
        val configFile = File(configDir, "fonts.conf")
        if (configFile.exists()) return

        val cacheDir = File(context.cacheDir, "fontconfig")
        if (!cacheDir.exists()) cacheDir.mkdirs()

        val config =
            """
            <fontconfig>
                <dir>/system/fonts/</dir>
                <dir>/product/fonts/</dir>

                <cachedir>${cacheDir.path}</cachedir>

                <alias>
                    <family>serif</family>
                    <prefer><family>Noto Serif</family></prefer>
                </alias>

                <alias>
                    <family>sans-serif</family>
                    <prefer>
                        <family>Roboto</family>
                        <family>Noto Sans</family>
                    </prefer>
                </alias>

                <alias>
                    <family>monospace</family>
                    <prefer><family>Droid Sans Mono</family></prefer>
                </alias>

            </fontconfig>
        """
                .trimIndent()

        try {
            configFile.writeText(config)
        } catch (e: IOException) {
            Timber.w("Failed to write fonts.conf: $e")
        }
    }

    // Listeners and notification.
    private val listeners: ListenerSet<Player.Listener> =
        ListenerSet(context.mainLooper, Clock.DEFAULT) { listener: Player.Listener, flags: FlagSet
            ->
            listener.onEvents(this, Player.Events(flags))
        }
    private val videoListeners = CopyOnWriteArraySet<Player.Listener>()

    // Internal state.
    private val internalMediaItems = mutableListOf<MediaItem>()

    @Player.State private var playbackState: Int = STATE_IDLE
    private var currentPlayWhenReady: Boolean = false

    @Player.RepeatMode private val repeatMode: Int = REPEAT_MODE_OFF
    private var currentTracks: Tracks = Tracks.EMPTY
    private var playbackParameters: PlaybackParameters = PlaybackParameters.DEFAULT

    // MPV Custom
    @Volatile private var isReleased: Boolean = false
    private var isPlayerReady: Boolean = false
    private var mpvFileLoadAttempted: Boolean = false
    private var isSeekable: Boolean = false
    private var currentMediaItemIndex: Int = 0
    private var currentPositionMs: Long? = null
    private var currentDurationMs: Long? = null
    private var currentCacheDurationMs: Long? = null
    @Volatile private var currentCacheAheadMs: Long = 0L
    private var currentVideoWidth: Int = 0
    private var currentVideoHeight: Int = 0
    private var initialCommands = mutableListOf<Array<String>>()
    private var initialIndex: Int = 0
    private var initialSeekTo: Long = 0L
    private var lastSeekOldPositionMs: Long? = null
    private var pendingInitialIndex: Int? = null
    private var oldMediaItem: MediaItem? = null
    private var zoomEnabled: Boolean = false
    private val lastLoggedMpvProperties = mutableMapOf<String, String>()

    // mpv events
    override fun eventProperty(property: String) {
        // Nothing to do...
    }

    override fun eventProperty(property: String, value: String) {
        handler.post {
            if (isReleased) return@post
            when (property) {
                "track-list" -> {
                    val newTracks = getTracks(value)
                    currentTracks = newTracks
                    listeners.sendEvent(EVENT_TRACKS_CHANGED) { listener ->
                        listener.onTracksChanged(currentTracks)
                    }
                }
                "vo",
                "current-vo",
                "hwdec-current",
                "video-codec",
                "audio-codec" -> {
                    val normalized = value.trim()
                    if (normalized.isNotEmpty() && lastLoggedMpvProperties[property] != normalized) {
                        lastLoggedMpvProperties[property] = normalized
                        Timber.i("MPV prop %s=%s", property, normalized)
                    }
                }
            }
        }
    }

    override fun eventProperty(property: String, value: Boolean) {
        handler.post {
            if (isReleased) return@post
            when (property) {
                "eof-reached" -> {
                    if (value && isPlayerReady) {
                        if (currentMediaItemIndex < (internalMediaItems.size - 1)) {
                            if (pauseAtEndOfMediaItems) {
                                setPlayerStateAndNotifyIfChanged(
                                    playWhenReady = false,
                                    playWhenReadyChangeReason =
                                        PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM,
                                    playbackState = STATE_READY,
                                )
                            } else {
                                prepareMediaItem(currentMediaItemIndex + 1)
                                play()
                            }
                        } else {
                            if (currentDurationMs != null && currentDurationMs!! > 0L) {
                                currentPositionMs = currentDurationMs
                            }
                            setPlayerStateAndNotifyIfChanged(
                                playWhenReady = false,
                                playWhenReadyChangeReason =
                                    PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM,
                                playbackState = STATE_ENDED,
                            )
                        }
                    }
                }
                "paused-for-cache" -> {
                    if (isPlayerReady) {
                        if (value) {
                            setPlayerStateAndNotifyIfChanged(playbackState = STATE_BUFFERING)
                        } else {
                            setPlayerStateAndNotifyIfChanged(playbackState = STATE_READY)
                        }
                    }
                }
                "seekable" -> {
                    if (isSeekable != value) {
                        isSeekable = value
                        notifyTimelineAndCommandsChanged()
                    }
                }
            }
        }
    }

    override fun eventProperty(property: String, value: Long) {
        handler.post {
            if (isReleased) return@post
            when (property) {
                "time-pos" -> {
                    if (isPlayerReady || initialSeekTo <= 0L) {
                        currentPositionMs = (value * C.MILLIS_PER_SECOND).coerceAtLeast(0L)
                    }
                }
                "duration" -> {
                    val newDuration = value * C.MILLIS_PER_SECOND
                    if (currentDurationMs != newDuration) {
                        currentDurationMs = newDuration
                        notifyTimelineAndCommandsChanged()
                    }
                }
                "demuxer-cache-time" -> currentCacheDurationMs = value * C.MILLIS_PER_SECOND
                "dwidth" -> {
                    val width = value.toInt()
                    if (width > 0 && currentVideoWidth != width) {
                        currentVideoWidth = width
                        notifyVideoSizeChangedIfReady()
                    }
                }
                "dheight" -> {
                    val height = value.toInt()
                    if (height > 0 && currentVideoHeight != height) {
                        currentVideoHeight = height
                        notifyVideoSizeChangedIfReady()
                    }
                }
                "playlist-count" -> {
                    listeners.sendEvent(EVENT_TIMELINE_CHANGED) { listener ->
                        listener.onTimelineChanged(
                            timeline,
                            TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED,
                        )
                    }
                }
                "playlist-current-pos" -> {
                    if (value < 0) {
                        return@post
                    }
                    val newIndex = value.toInt()
                    val expectedInitial = pendingInitialIndex
                    if (expectedInitial != null) {
                        if (newIndex != expectedInitial) {
                            return@post
                        }
                        pendingInitialIndex = null
                    }
                    currentMediaItemIndex = newIndex
                    val newMediaItem = currentMediaItem
                    if (oldMediaItem?.mediaId != newMediaItem?.mediaId) {
                        oldMediaItem = newMediaItem
                        listeners.sendEvent(EVENT_MEDIA_ITEM_TRANSITION) { listener ->
                            listener.onMediaItemTransition(
                                newMediaItem,
                                MEDIA_ITEM_TRANSITION_REASON_AUTO,
                            )
                        }
                    }
                }
            }
        }
    }

    override fun eventProperty(property: String, value: Double) {
        handler.post {
            if (isReleased) return@post
            when (property) {
                "time-pos" -> {
                    if (isPlayerReady || initialSeekTo <= 0L) {
                        currentPositionMs =
                            (value * C.MILLIS_PER_SECOND).toLong().coerceAtLeast(0L)
                    }
                }
                "demuxer-cache-duration" -> {
                    currentCacheAheadMs = (value * C.MILLIS_PER_SECOND).toLong().coerceAtLeast(0L)
                }
                "speed" -> {
                    val newSpeed = value.toFloat()
                    if (playbackParameters.speed != newSpeed) {
                        playbackParameters = playbackParameters.withSpeed(newSpeed)
                        listeners.sendEvent(EVENT_PLAYBACK_PARAMETERS_CHANGED) { listener ->
                            listener.onPlaybackParametersChanged(playbackParameters)
                        }
                    }
                }
            }
        }
    }

    override fun event(eventId: Int) {
        handler.post {
            if (isReleased) return@post
            when (eventId) {
                MpvEvent.MPV_EVENT_START_FILE -> {
                    mpvFileLoadAttempted = true
                    lastLoggedMpvProperties.clear()
                    val mediaId = currentMediaItem?.mediaId ?: "none"
                    val uri = currentMediaItem?.localConfiguration?.uri?.toString().orEmpty()
                    Timber.i(
                        "MPV_EVENT_START_FILE: mediaId=%s, index=%d, liveTv=%b, lowEnd=%b, vo=%s, hwdec=%s, local=%b",
                        mediaId,
                        currentMediaItemIndex,
                        isLiveTvMode,
                        isLowEndProfile,
                        effectiveVideoOutput,
                        effectiveHwDec,
                        isLocalMediaPath(uri),
                    )
                    if (!isPlayerReady) {
                        for (command in initialCommands) {
                            mpvLib.command(command)
                        }
                    }
                }
                MpvEvent.MPV_EVENT_FILE_LOADED -> {
                    mpvFileLoadAttempted = false
                    isSeekable = mpvLib.getPropertyBoolean("seekable") == true
                    currentDurationMs =
                        (mpvLib.getPropertyDouble("duration")?.times(C.MILLIS_PER_SECOND))?.toLong()
                    applyZoomProperties()
                    notifyTimelineAndCommandsChanged()
                    val vo =
                        mpvLib.getPropertyString("current-vo")
                            ?: mpvLib.getPropertyString("vo")
                            ?: "unknown"
                    val hwdec = mpvLib.getPropertyString("hwdec-current") ?: "unknown"
                    val vCodec = mpvLib.getPropertyString("video-codec") ?: "unknown"
                    val aCodec =
                        mpvLib.getPropertyString("audio-codec-name")
                            ?: mpvLib.getPropertyString("audio-codec")
                            ?: "unknown"
                    Timber.i(
                        "MPV_EVENT_FILE_LOADED: durationMs=%s, seekable=%b, vo=%s, hwdec=%s, vcodec=%s, acodec=%s",
                        currentDurationMs,
                        isSeekable,
                        vo,
                        hwdec,
                        vCodec,
                        aCodec,
                    )
                }
                MpvEvent.MPV_EVENT_END_FILE -> {
                    val eofReached = mpvLib.getPropertyBoolean("eof-reached") == true
                    val idleActive = mpvLib.getPropertyBoolean("idle-active") == true
                    val mpvError =
                        mpvLib.getPropertyString("error")
                            ?: mpvLib.getPropertyInt("err")?.takeIf { it != 0 }?.toString()
                    if (mpvFileLoadAttempted && !eofReached && !isPlayerReady && idleActive && playbackState == STATE_BUFFERING) {
                        mpvFileLoadAttempted = false
                        Timber.w(
                            "MPV_EVENT_END_FILE load failure: mediaId=%s, uri=%s, error=%s",
                            currentMediaItem?.mediaId ?: "none",
                            currentMediaItem?.localConfiguration?.uri?.toString().orEmpty(),
                            mpvError ?: "none",
                        )
                        setPlayerStateAndNotifyIfChanged(playbackState = STATE_IDLE)
                        val loadException =
                            PlaybackException(
                                "libmpv failed to open media",
                                null,
                                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                            )
                        listeners.sendEvent(EVENT_PLAYER_ERROR) { listener ->
                            listener.onPlayerError(loadException)
                        }
                    } else if (
                        isPlayerReady &&
                            !eofReached &&
                            !isReleased &&
                            currentPlayWhenReady &&
                            (mpvError != null || idleActive)
                    ) {
                        mpvFileLoadAttempted = false
                        Timber.w(
                            "MPV_EVENT_END_FILE unexpected mid-playback drop: mediaId=%s, uri=%s, idle=%b, error=%s",
                            currentMediaItem?.mediaId ?: "none",
                            currentMediaItem?.localConfiguration?.uri?.toString().orEmpty(),
                            idleActive,
                            mpvError ?: "none",
                        )
                        setPlayerStateAndNotifyIfChanged(playbackState = STATE_IDLE)
                        val dropException =
                            PlaybackException(
                                "libmpv playback dropped unexpectedly",
                                null,
                                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                            )
                        listeners.sendEvent(EVENT_PLAYER_ERROR) { listener ->
                            listener.onPlayerError(dropException)
                        }
                    } else if (mpvError != null || (!eofReached && !isPlayerReady)) {
                        Timber.w(
                            "MPV_EVENT_END_FILE: mediaId=%s, ready=%b, eof=%b, idle=%b, error=%s",
                            currentMediaItem?.mediaId ?: "none",
                            isPlayerReady,
                            eofReached,
                            idleActive,
                            mpvError ?: "none",
                        )
                    } else {
                        Timber.i(
                            "MPV_EVENT_END_FILE: mediaId=%s, ready=%b, eof=%b, idle=%b",
                            currentMediaItem?.mediaId ?: "none",
                            isPlayerReady,
                            eofReached,
                            idleActive,
                        )
                    }
                }
                MpvEvent.MPV_EVENT_SEEK -> {
                    val oldPos = buildPositionInfo(lastSeekOldPositionMs ?: currentPosition)
                    val newPos = buildPositionInfo(currentPosition)
                    lastSeekOldPositionMs = null
                    setPlayerStateAndNotifyIfChanged(playbackState = STATE_BUFFERING)
                    listeners.sendEvent(EVENT_POSITION_DISCONTINUITY) { listener ->
                        listener.onPositionDiscontinuity(
                            oldPos,
                            newPos,
                            DISCONTINUITY_REASON_SEEK,
                        )
                    }
                }
                MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                    if (!isPlayerReady) {
                        isPlayerReady = true
                        if (initialSeekTo > 0L) {
                            seekTo(C.TIME_UNSET)
                        }
                        if (playbackParameters.speed != 1f) {
                            mpvLib.setPropertyDouble("speed", playbackParameters.speed.toDouble())
                        }
                        if (currentPlayWhenReady) {
                            Timber.d("Starting playback...")
                        }
                        mpvLib.setPropertyBoolean("pause", !currentPlayWhenReady)
                        Timber.i(
                            "MPV playback ready: ao=%s, audioCodec=%s, channels=%s",
                            mpvLib.getPropertyString("current-ao"),
                            mpvLib.getPropertyString("audio-codec-name"),
                            mpvLib.getPropertyInt("audio-params/channel-count"),
                        )
                        for (videoListener in videoListeners) {
                            videoListener.onRenderedFirstFrame()
                        }
                        notifyTimelineAndCommandsChanged()
                        setPlayerStateAndNotifyIfChanged(
                            playWhenReady = currentPlayWhenReady,
                            playbackState = STATE_READY,
                        )
                    } else {
                        setPlayerStateAndNotifyIfChanged(
                            playWhenReady = currentPlayWhenReady,
                            playbackState = STATE_READY,
                        )
                    }
                }
                else -> Unit
            }
        }
    }

    private fun notifyTimelineAndCommandsChanged() {
        val commands = availableCommands
        listeners.queueEvent(EVENT_TIMELINE_CHANGED) { listener ->
            listener.onTimelineChanged(timeline, TIMELINE_CHANGE_REASON_SOURCE_UPDATE)
        }
        listeners.queueEvent(EVENT_AVAILABLE_COMMANDS_CHANGED) { listener ->
            listener.onAvailableCommandsChanged(commands)
        }
        listeners.flushEvents()
    }

    private fun buildPositionInfo(positionMs: Long): Player.PositionInfo {
        val safePositionMs = positionMs.coerceAtLeast(0L)
        return Player.PositionInfo(
            /* windowUid = */ currentMediaItemIndex,
            /* mediaItemIndex = */ currentMediaItemIndex,
            /* mediaItem = */ currentMediaItem,
            /* periodUid = */ currentMediaItemIndex,
            /* periodIndex = */ currentMediaItemIndex,
            /* positionMs = */ safePositionMs,
            /* contentPositionMs = */ safePositionMs,
            /* adGroupIndex = */ C.INDEX_UNSET,
            /* adIndexInAdGroup = */ C.INDEX_UNSET,
        )
    }

    private fun notifyVideoSizeChangedIfReady() {
        if (currentVideoWidth > 0 && currentVideoHeight > 0) {
            val videoSize = VideoSize(currentVideoWidth, currentVideoHeight)
            listeners.sendEvent(EVENT_VIDEO_SIZE_CHANGED) { listener ->
                listener.onVideoSizeChanged(videoSize)
            }
        }
    }

    private fun setPlayerStateAndNotifyIfChanged(
        playWhenReady: Boolean = getPlayWhenReady(),
        @Player.PlayWhenReadyChangeReason
        playWhenReadyChangeReason: Int = PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
        @Player.State playbackState: Int = getPlaybackState(),
    ) {
        val wasPlaying = isPlaying
        if (playbackState != getPlaybackState()) {
            this.playbackState = playbackState
            listeners.queueEvent(EVENT_PLAYBACK_STATE_CHANGED) { listener ->
                listener.onPlaybackStateChanged(playbackState)
            }
        }
        if (playWhenReady != getPlayWhenReady()) {
            this.currentPlayWhenReady = playWhenReady
            listeners.queueEvent(EVENT_PLAY_WHEN_READY_CHANGED) { listener ->
                listener.onPlayWhenReadyChanged(playWhenReady, playWhenReadyChangeReason)
            }
        }
        if (wasPlaying != isPlaying) {
            listeners.queueEvent(EVENT_IS_PLAYING_CHANGED) { listener ->
                listener.onIsPlayingChanged(isPlaying)
            }
        }
        listeners.flushEvents()
    }

    /**
     * Select a Track or disable a [MPVTrackType] in the current player.
     *
     * @param trackType The [MPVTrackType]
     * @param id Id to select or [C.INDEX_UNSET] to disable [MPVTrackType]
     * @return true if the track is or was already selected
     */
    private fun selectTrack(trackType: MPVTrackType, id: String) {
        if (isReleased) return
        mpvLib.setPropertyString(trackType.type, id)
    }

    // Timeline wrapper
    private val timeline: Timeline =
        object : Timeline() {
            /** Returns the number of windows in the timeline. */
            override fun getWindowCount(): Int {
                return internalMediaItems.size
            }

            /**
             * Populates a [Timeline.Window] with data for the window at the specified index.
             *
             * @param windowIndex The index of the window.
             * @param window The [Timeline.Window] to populate. Must not be null.
             * @param defaultPositionProjectionUs A duration into the future that the populated
             *   window's default start position should be projected.
             * @return The populated [Timeline.Window], for convenience.
             */
            override fun getWindow(
                windowIndex: Int,
                window: Window,
                defaultPositionProjectionUs: Long,
            ): Window {
                val currentMediaItem =
                    internalMediaItems.getOrNull(windowIndex) ?: MediaItem.Builder().build()
                return window.set(
                    /* uid = */ windowIndex,
                    /* mediaItem = */ currentMediaItem,
                    /* manifest = */ null,
                    /* presentationStartTimeMs = */ C.TIME_UNSET,
                    /* windowStartTimeMs = */ C.TIME_UNSET,
                    /* elapsedRealtimeEpochOffsetMs = */ C.TIME_UNSET,
                    /* isSeekable = */ isSeekable,
                    /* isDynamic = */ false,
                    /* liveConfiguration = */ if (isLiveTvMode) currentMediaItem.liveConfiguration else null,
                    /* defaultPositionUs = */ 0,
                    /* durationUs = */ Util.msToUs(currentDurationMs ?: C.TIME_UNSET),
                    /* firstPeriodIndex = */ windowIndex,
                    /* lastPeriodIndex = */ windowIndex,
                    /* positionInFirstPeriodUs = */ 0,
                )
            }

            /** Returns the number of periods in the timeline. */
            override fun getPeriodCount(): Int {
                return internalMediaItems.size
            }

            /**
             * Populates a [Timeline.Period] with data for the period at the specified index.
             *
             * @param periodIndex The index of the period.
             * @param period The [Timeline.Period] to populate. Must not be null.
             * @param setIds Whether [Timeline.Period.id] and [Timeline.Period.uid] should be
             *   populated. If false, the fields will be set to null. The caller should pass false
             *   for efficiency reasons unless the fields are required.
             * @return The populated [Timeline.Period], for convenience.
             */
            override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
                return period.set(
                    periodIndex,
                    periodIndex,
                    periodIndex,
                    Util.msToUs(currentDurationMs ?: C.TIME_UNSET),
                    0,
                    AdPlaybackState.NONE,
                    false,
                )
            }

            /**
             * Returns the index of the period identified by its unique [Timeline.Period.uid], or
             * [ ][C.INDEX_UNSET] if the period is not in the timeline.
             *
             * @param uid A unique identifier for a period.
             * @return The index of the period, or [C.INDEX_UNSET] if the period was not found.
             */
            override fun getIndexOfPeriod(uid: Any): Int {
                return uid as Int
            }

            /**
             * Returns the unique id of the period identified by its index in the timeline.
             *
             * @param periodIndex The index of the period.
             * @return The unique id of the period.
             */
            override fun getUidOfPeriod(periodIndex: Int): Any {
                return periodIndex
            }
        }

    // OnAudioFocusChangeListener implementation.

    /**
     * Called on the listener to notify it the audio focus for this listener has been changed. The
     * focusChange value indicates whether the focus was gained, whether the focus was lost, and
     * whether that loss is transient, or whether the new focus holder will hold it for an unknown
     * amount of time. When losing focus, listeners can use the focus change information to decide
     * what behavior to adopt when losing focus. A music player could for instance elect to lower
     * the volume of its music stream (duck) for transient focus losses, and pause otherwise.
     *
     * @param focusChange the type of focus change, one of [AudioManager.AUDIOFOCUS_GAIN],
     *   [AudioManager.AUDIOFOCUS_LOSS], [AudioManager.AUDIOFOCUS_LOSS_TRANSIENT] and
     *   [AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK].
     */
    override fun onAudioFocusChange(focusChange: Int) {
        if (isReleased) return
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                val oldAudioFocusCallback = audioFocusCallback
                val wasPlaying = isPlaying
                mpvLib.setPropertyBoolean("pause", true)
                setPlayerStateAndNotifyIfChanged(
                    playWhenReady = false,
                    playWhenReadyChangeReason = PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS,
                )
                audioFocusCallback = {
                    oldAudioFocusCallback()
                    if (wasPlaying && !isReleased) mpvLib.setPropertyBoolean("pause", false)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                mpvLib.command(arrayOf("multiply", "volume", "$AUDIO_FOCUS_DUCKING"))
                audioFocusCallback = {
                    if (!isReleased) {
                        mpvLib.command(arrayOf("multiply", "volume", "${1f / AUDIO_FOCUS_DUCKING}"))
                    }
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                audioFocusCallback()
                audioFocusCallback = {}
            }
        }
    }

    // Player implementation.

    /**
     * Returns the [Looper] associated with the application thread that's used to access the player
     * and on which player events are received.
     */
    override fun getApplicationLooper(): Looper {
        return handler.looper
    }

    /**
     * Registers a listener to receive all events from the player.
     *
     * @param listener The listener to register.
     */
    override fun addListener(listener: Player.Listener) {
        listeners.add(listener)
        videoListeners.add(listener)
    }

    /**
     * Unregister a listener registered through [.addListener]. The listener will no longer receive
     * events.
     *
     * @param listener The listener to unregister.
     */
    override fun removeListener(listener: Player.Listener) {
        listeners.remove(listener)
        videoListeners.remove(listener)
    }

    /**
     * Clears the playlist and adds the specified [MediaItems][MediaItem].
     *
     * @param mediaItems The new [MediaItems][MediaItem].
     * @param resetPosition Whether the playback position should be reset to the default position in
     *   the first [Timeline.Window]. If false, playback will start from the position defined by
     *   [.getCurrentWindowIndex] and [.getCurrentPosition].
     */
    override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) {
        if (isReleased) return
        mpvLib.command(arrayOf("playlist-clear"))
        mpvLib.command(arrayOf("playlist-remove", "current"))
        internalMediaItems.clear()
        internalMediaItems.addAll(mediaItems)
        mpvFileLoadAttempted = false
        oldMediaItem = null
        pendingInitialIndex = null
        if (resetPosition || internalMediaItems.isEmpty()) {
            currentMediaItemIndex = 0
            initialIndex = 0
            initialSeekTo = 0L
        } else {
            currentMediaItemIndex = currentMediaItemIndex.coerceIn(0, internalMediaItems.lastIndex)
        }
    }

    /**
     * Clears the playlist and adds the specified [MediaItems][MediaItem].
     *
     * @param mediaItems The new [MediaItems][MediaItem].
     * @param startWindowIndex The window index to start playback from. If [C.INDEX_UNSET] is
     *   passed, the current position is not reset.
     * @param startPositionMs The position in milliseconds to start playback from. If
     *   [ ][C.TIME_UNSET] is passed, the default position of the given window is used. In any case,
     *   if `startWindowIndex` is set to [C.INDEX_UNSET], this parameter is ignored and the position
     *   is not reset at all.
     * @throws androidx.media3.common.IllegalSeekPositionException If the provided
     *   `startWindowIndex` is not within the bounds of the list of media items.
     */
    override fun setMediaItems(
        mediaItems: MutableList<MediaItem>,
        startWindowIndex: Int,
        startPositionMs: Long,
    ) {
        if (isReleased) return
        mpvLib.command(arrayOf("playlist-clear"))
        mpvLib.command(arrayOf("playlist-remove", "current"))
        internalMediaItems.clear()
        internalMediaItems.addAll(mediaItems)
        mpvFileLoadAttempted = false
        oldMediaItem = null
        pendingInitialIndex = null
        val resolvedIndex =
            if (internalMediaItems.isEmpty() || startWindowIndex == C.INDEX_UNSET) {
                0
            } else {
                startWindowIndex.coerceIn(0, internalMediaItems.lastIndex)
            }
        currentMediaItemIndex = resolvedIndex
        initialIndex = resolvedIndex
        initialSeekTo = startPositionMs
    }

    /**
     * Adds a list of media items at the given index of the playlist.
     *
     * @param index The index at which to add the media items. If the index is larger than the size
     *   of the playlist, the media items are added to the end of the playlist.
     * @param mediaItems The [MediaItems][MediaItem] to add.
     */
    override fun addMediaItems(index: Int, mediaItems: MutableList<MediaItem>) {
        if (isReleased) return
        val hadItems = internalMediaItems.isNotEmpty()
        val insertIndex = index.coerceIn(0, internalMediaItems.size)
        internalMediaItems.addAll(insertIndex, mediaItems)
        if (hadItems && insertIndex <= currentMediaItemIndex) {
            currentMediaItemIndex += mediaItems.size
        }
        mediaItems.forEachIndexed { offset, mediaItem ->
            mpvLib.command(
                arrayOf(
                    "loadfile",
                    resolveMpvLoadPath(mediaItem.localConfiguration?.uri?.toString().orEmpty()),
                    "insert-at",
                    (insertIndex + offset).toString(),
                )
            )
        }
    }

    /**
     * Moves the media item range to the new index.
     *
     * @param fromIndex The start of the range to move.
     * @param toIndex The first item not to be included in the range (exclusive).
     * @param newIndex The new index of the first media item of the range. If the new index is
     *   larger than the size of the remaining playlist after removing the range, the range is moved
     *   to the end of the playlist.
     */
    override fun moveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) {
        Timber.d("moveMediaItems ignored in MPVPlayer (from=%d, to=%d, new=%d)", fromIndex, toIndex, newIndex)
    }

    override fun replaceMediaItems(
        fromIndex: Int,
        toIndex: Int,
        mediaItems: MutableList<MediaItem>,
    ) {
        Timber.d("replaceMediaItems ignored in MPVPlayer (from=%d, to=%d)", fromIndex, toIndex)
    }

    /**
     * Removes a range of media items from the playlist.
     *
     * @param fromIndex The index at which to start removing media items.
     * @param toIndex The index of the first item to be kept (exclusive). If the index is larger
     *   than the size of the playlist, media items to the end of the playlist are removed.
     */
    override fun removeMediaItems(fromIndex: Int, toIndex: Int) {
        if (isReleased || internalMediaItems.isEmpty()) return
        val safeFrom = fromIndex.coerceAtLeast(0)
        val safeTo = toIndex.coerceAtMost(internalMediaItems.size)
        if (safeFrom >= safeTo) return
        val removedCount = safeTo - safeFrom
        internalMediaItems.subList(safeFrom, safeTo).clear()
        if (internalMediaItems.isEmpty()) {
            mpvFileLoadAttempted = false
            currentMediaItemIndex = 0
            initialIndex = 0
            pendingInitialIndex = null
            oldMediaItem = null
            mpvLib.command(arrayOf("playlist-clear"))
            mpvLib.command(arrayOf("playlist-remove", "current"))
            stop()
        } else {
            for (i in (safeTo - 1) downTo safeFrom) {
                mpvLib.command(arrayOf("playlist-remove", i.toString()))
            }
            if (currentMediaItemIndex >= safeTo) {
                currentMediaItemIndex -= removedCount
            } else if (currentMediaItemIndex >= safeFrom) {
                currentMediaItemIndex = safeFrom.coerceAtMost(internalMediaItems.lastIndex)
            }
        }
        listeners.sendEvent(EVENT_TIMELINE_CHANGED) { listener ->
            listener.onTimelineChanged(timeline, TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED)
        }
    }

    /**
     * Returns the player's currently available [Commands].
     *
     * The returned [Commands] are not updated when available commands change. Use
     * [ ][Player.Listener.onAvailableCommandsChanged] to get an update when the available commands
     * change.
     *
     * Executing a command that is not available (for example, calling [.next] if
     * [ ][.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM] is unavailable) will neither throw an exception nor
     * generate a [.getPlayerError] player error}.
     *
     * [.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM] and [.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM] are unavailable
     * if there is no such [MediaItem].
     *
     * @return The currently available [Commands].
     * @see Player.Listener.onAvailableCommandsChanged
     */
    override fun getAvailableCommands(): Commands {
        return Commands.Builder()
            .addAll(permanentAvailableCommands)
            .addIf(COMMAND_SEEK_TO_DEFAULT_POSITION, !isPlayingAd)
            .addIf(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, isCurrentMediaItemSeekable && !isPlayingAd)
            .addIf(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, hasPreviousMediaItem() && !isPlayingAd)
            .addIf(
                COMMAND_SEEK_TO_PREVIOUS,
                !currentTimeline.isEmpty &&
                    (hasPreviousMediaItem() ||
                        !isCurrentMediaItemLive ||
                        isCurrentMediaItemSeekable) &&
                    !isPlayingAd,
            )
            .addIf(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, hasNextMediaItem() && !isPlayingAd)
            .addIf(
                COMMAND_SEEK_TO_NEXT,
                !currentTimeline.isEmpty &&
                    (hasNextMediaItem() || (isCurrentMediaItemLive && isCurrentMediaItemDynamic)) &&
                    !isPlayingAd,
            )
            .addIf(COMMAND_SEEK_TO_MEDIA_ITEM, !isPlayingAd)
            .addIf(COMMAND_SEEK_BACK, isCurrentMediaItemSeekable && !isPlayingAd)
            .addIf(COMMAND_SEEK_FORWARD, isCurrentMediaItemSeekable && !isPlayingAd)
            .build()
    }

    private fun resetInternalState(preservePlaybackIntent: Boolean = false) {
        isPlayerReady = false
        isSeekable = false
        playbackState = STATE_IDLE
        if (!preservePlaybackIntent) {
            currentPlayWhenReady = false
            playbackParameters = PlaybackParameters.DEFAULT
        }
        currentPositionMs = null
        currentDurationMs = null
        currentCacheDurationMs = null
        currentCacheAheadMs = 0L
        currentVideoWidth = 0
        currentVideoHeight = 0
        currentTracks = Tracks.EMPTY
        initialCommands.clear()
    }

    /** Prepares the player. */
    override fun prepare() {
        if (isReleased || internalMediaItems.isEmpty()) return
        if (!isSurfaceAttached) {
            pendingPrepare = true
            playbackState = STATE_BUFFERING
            listeners.sendEvent(EVENT_PLAYBACK_STATE_CHANGED) { listener ->
                listener.onPlaybackStateChanged(STATE_BUFFERING)
            }
            handler.removeCallbacks(pendingPrepareFallbackRunnable)
            handler.postDelayed(pendingPrepareFallbackRunnable, 1500L)
            return
        }
        executePrepare()
    }

    private fun executePrepare() {
        if (isReleased || internalMediaItems.isEmpty()) return
        val safeInitialIndex = initialIndex.coerceIn(0, internalMediaItems.lastIndex)
        initialIndex = safeInitialIndex
        pendingInitialIndex = safeInitialIndex.takeIf { it > 0 }
        prepareMediaItem(safeInitialIndex, preservePlaybackIntent = true, sendPlaylistCommand = false)
        internalMediaItems.forEachIndexed { index, mediaItem ->
            val rawUri = mediaItem.localConfiguration?.uri?.toString().orEmpty()
            val isLocal = isLocalMediaPath(rawUri)
            if (index == safeInitialIndex) {
                mpvLib.setOptionString("cache-pause-initial", if (isLocal) "no" else "yes")
                mpvLib.setOptionString(
                    "cache-pause-wait",
                    when {
                        isLocal -> "0"
                        isLiveTvMode -> "1.5"
                        else -> "4"
                    },
                )
            }
            mpvLib.command(
                arrayOf(
                    "loadfile",
                    resolveMpvLoadPath(rawUri),
                    if (index == 0) "replace" else "append",
                )
            )
        }
        if (safeInitialIndex > 0) {
            mpvLib.command(arrayOf("playlist-play-index", "$safeInitialIndex"))
        }
    }

    /**
     * Returns the current [playback state][Player.State] of the player.
     *
     * @return The current [playback state][Player.State].
     * @see Player.Listener.onPlaybackStateChanged
     */
    override fun getPlaybackState(): Int {
        return playbackState
    }

    /**
     * Returns the reason why playback is suppressed even though [.getPlayWhenReady] is `true`, or
     * [.PLAYBACK_SUPPRESSION_REASON_NONE] if playback is not suppressed.
     *
     * @return The current [playback suppression reason][Player.PlaybackSuppressionReason].
     * @see Player.Listener.onPlaybackSuppressionReasonChanged
     */
    override fun getPlaybackSuppressionReason(): Int {
        return PLAYBACK_SUPPRESSION_REASON_NONE
    }

    /**
     * Returns the error that caused playback to fail. This is the same error that will have been
     * reported via [Player.Listener.onPlayerError] at the time of failure. It can be queried using
     * this method until the player is re-prepared.
     *
     * Note that this method will always return `null` if [.getPlaybackState] is not [.STATE_IDLE].
     *
     * @return The error, or `null`.
     * @see Player.Listener.onPlayerError
     */
    override fun getPlayerError(): PlaybackException? {
        return null
    }

    /**
     * Sets whether playback should proceed when [.getPlaybackState] == [.STATE_READY].
     *
     * If the player is already in the ready state then this method pauses and resumes playback.
     *
     * @param playWhenReady Whether playback should proceed when ready.
     */
    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (isReleased) return
        if (currentPlayWhenReady != playWhenReady) {
            setPlayerStateAndNotifyIfChanged(
                playWhenReady = playWhenReady,
                playWhenReadyChangeReason = PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
            )
            if (isPlayerReady) {
                // Request audio focus when starting playback
                if (handleAudioFocus && playWhenReady) {
                    val res = AudioManagerCompat.requestAudioFocus(audioManager, audioFocusRequest)
                    if (res != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                        mpvLib.setPropertyBoolean("pause", true)
                    } else {
                        mpvLib.setPropertyBoolean("pause", false)
                    }
                } else {
                    mpvLib.setPropertyBoolean("pause", !playWhenReady)
                }
            }
        }
    }

    /**
     * Whether playback will proceed when [.getPlaybackState] == [.STATE_READY].
     *
     * @return Whether playback will proceed when ready.
     * @see Player.Listener.onPlayWhenReadyChanged
     */
    override fun getPlayWhenReady(): Boolean {
        return currentPlayWhenReady
    }

    /**
     * Sets the [Player.RepeatMode] to be used for playback.
     *
     * @param repeatMode The repeat mode.
     */
    override fun setRepeatMode(repeatMode: Int) {
        if (isReleased) return
        when (repeatMode) {
            REPEAT_MODE_OFF -> {
                mpvLib.setOptionString("loop-file", "no")
                mpvLib.setOptionString("loop-playlist", "no")
            }
            REPEAT_MODE_ONE -> {
                mpvLib.setOptionString("loop-file", "inf")
                mpvLib.setOptionString("loop-playlist", "no")
            }
            REPEAT_MODE_ALL -> {
                mpvLib.setOptionString("loop-file", "no")
                mpvLib.setOptionString("loop-playlist", "inf")
            }
        }
    }

    /**
     * Returns the current [Player.RepeatMode] used for playback.
     *
     * @return The current repeat mode.
     * @see Player.Listener.onRepeatModeChanged
     */
    override fun getRepeatMode(): Int {
        return repeatMode
    }

    /**
     * Sets whether shuffling of windows is enabled.
     *
     * @param shuffleModeEnabled Whether shuffling is enabled.
     */
    override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
        // Shuffle mode is not used by MPVPlayer.
    }

    /**
     * Returns whether shuffling of windows is enabled.
     *
     * @see Player.Listener.onShuffleModeEnabledChanged
     */
    override fun getShuffleModeEnabled(): Boolean {
        return false
    }

    /**
     * Whether the player is currently loading the source.
     *
     * @return Whether the player is currently loading the source.
     * @see Player.Listener.onIsLoadingChanged
     */
    override fun isLoading(): Boolean {
        return false
    }

    /**
     * Seeks to a position specified in milliseconds in the specified window.
     *
     * @param mediaItemIndex The index of the window.
     * @param positionMs The seek position in the specified window, or [C.TIME_UNSET] to seek to the
     *   window's default position.
     * @param seekCommand The {@link Player.Command} used to trigger the seek.
     * @param isRepeatingCurrentItem Whether this seeks repeats the current item.
     * @throws androidx.media3.common.IllegalSeekPositionException If the player has a non-empty
     *   timeline and the provided `windowIndex` is not within the bounds of the current timeline.
     */
    override fun seekTo(
        mediaItemIndex: Int,
        positionMs: Long,
        @Player.Command seekCommand: Int,
        isRepeatingCurrentItem: Boolean,
    ) {
        if (isReleased) return
        if (mediaItemIndex == currentMediaItemIndex) {
            val isExplicitSeek = positionMs != C.TIME_UNSET
            val rawTargetPos = if (isExplicitSeek) positionMs else initialSeekTo
            val duration = currentDurationMs
            val targetPos =
                if (duration != null && duration > 0L) {
                    rawTargetPos.coerceIn(0L, duration)
                } else {
                    rawTargetPos.coerceAtLeast(0L)
                }
            val previousPos = currentPosition
            initialSeekTo =
                if (isPlayerReady) {
                    val shouldIssueSeek = if (isExplicitSeek) targetPos >= 0L else targetPos > 0L
                    if (shouldIssueSeek) {
                        lastSeekOldPositionMs = previousPos
                        currentPositionMs = targetPos
                        mpvLib.command(
                            arrayOf(
                                "seek",
                                "${targetPos.toDouble().div(C.MILLIS_PER_SECOND)}",
                                "absolute",
                            )
                        )
                    }
                    0L
                } else {
                    if (targetPos > 0L) targetPos else 0L
                }
        } else {
            pendingInitialIndex = null
            prepareMediaItem(mediaItemIndex)
            play()
        }
    }

    private fun prepareMediaItem(
        index: Int,
        preservePlaybackIntent: Boolean = false,
        sendPlaylistCommand: Boolean = true,
    ) {
        if (isReleased) return
        mpvFileLoadAttempted = false
        internalMediaItems.getOrNull(index)?.let { mediaItem ->
            resetInternalState(preservePlaybackIntent)
            mediaItem.localConfiguration?.subtitleConfigurations?.forEach { subtitle ->
                initialCommands.add(
                    arrayOf(
                        /* command= */ "sub-add",
                        /* url= */ resolveMpvLoadPath("${subtitle.uri}"),
                        /* flags= */ "auto",
                        /* title= */ subtitle.label.orEmpty(),
                        /* lang= */ subtitle.language.orEmpty(),
                    )
                )
            }
            // Only set the playlist index when the index is not the currently playing item.
            // Otherwise
            // playback will be restarted.
            // This is a problem on initial load when the first item is still loading causing
            // duplicate
            // external subtitle entries.
            if (currentMediaItemIndex != index) {
                currentMediaItemIndex = index
                if (sendPlaylistCommand) {
                    mpvLib.command(arrayOf("playlist-play-index", "$index"))
                }
            }
            setPlayerStateAndNotifyIfChanged(playbackState = STATE_BUFFERING)
        }
    }

    override fun getSeekBackIncrement(): Long {
        return seekBackIncrement
    }

    override fun getSeekForwardIncrement(): Long {
        return seekForwardIncrement
    }

    override fun getMaxSeekToPreviousPosition(): Long {
        return C.DEFAULT_MAX_SEEK_TO_PREVIOUS_POSITION_MS
    }

    /**
     * Attempts to set the playback parameters. Passing [PlaybackParameters.DEFAULT] resets the
     * player to the default, which means there is no speed or pitch adjustment.
     *
     * Playback parameters changes may cause the player to buffer.
     * [ ][Player.Listener.onPlaybackParametersChanged] will be called whenever the currently active
     * playback parameters change.
     *
     * @param playbackParameters The playback parameters.
     */
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        if (isReleased) return
        this.playbackParameters = playbackParameters
        mpvLib.setPropertyDouble("speed", playbackParameters.speed.toDouble())
        listeners.sendEvent(EVENT_PLAYBACK_PARAMETERS_CHANGED) { listener ->
            listener.onPlaybackParametersChanged(this.playbackParameters)
        }
    }

    /**
     * Returns the currently active playback parameters.
     *
     * @see Player.Listener.onPlaybackParametersChanged
     */
    override fun getPlaybackParameters(): PlaybackParameters {
        return playbackParameters
    }

    override fun stop() {
        if (isReleased) return
        mpvFileLoadAttempted = false
        pendingPrepare = false
        handler.removeCallbacks(pendingPrepareFallbackRunnable)
        currentPlayWhenReady = false
        playbackState = STATE_IDLE
        mpvLib.command(arrayOf("stop"))
        listeners.sendEvent(EVENT_IS_PLAYING_CHANGED) { it.onIsPlayingChanged(false) }
        listeners.sendEvent(EVENT_PLAYBACK_STATE_CHANGED) { it.onPlaybackStateChanged(STATE_IDLE) }
        listeners.flushEvents()
    }

    /**
     * Releases the player. This method must be called when the player is no longer required. The
     * player must not be used after calling this method.
     */
    override fun release() {
        if (isReleased) return
        isReleased = true
        mpvFileLoadAttempted = false
        pendingPrepare = false
        handler.removeCallbacksAndMessages(null)
        attachedSurfaceView?.holder?.removeCallback(surfaceHolder)
        attachedSurfaceView = null
        audioFocusCallback = {}
        runCatching { mpvLib.detachSurface() }
        if (handleAudioFocus) {
            AudioManagerCompat.abandonAudioFocusRequest(audioManager, audioFocusRequest)
        }
        resetInternalState()
        mpvLib.removeObserver(this)
        mpvLib.destroy()
    }

    override fun getCurrentTracks(): Tracks {
        return currentTracks
    }

    override fun getTrackSelectionParameters(): TrackSelectionParameters {
        return trackSelectionParameters
    }

    override fun setTrackSelectionParameters(parameters: TrackSelectionParameters) {
        trackSelectionParameters = parameters
        if (isReleased) return

        parameters.preferredAudioLanguages.firstOrNull()?.let {
            mpvLib.setPropertyString("alang", resolveMpvLanguageList(it))
        }
        parameters.preferredTextLanguages.firstOrNull()?.let {
            mpvLib.setPropertyString("slang", resolveMpvLanguageList(it))
        }

        // Disabled track types
        val disabledTrackTypes =
            parameters.disabledTrackTypes.map { MPVTrackType.fromMedia3TrackType(it) }

        // Overrides
        val notOverriddenTypes =
            mutableSetOf(MPVTrackType.VIDEO, MPVTrackType.AUDIO, MPVTrackType.SUBTITLE)
        for (override in parameters.overrides) {
            val trackType = MPVTrackType.fromMedia3TrackType(override.key.type)
            notOverriddenTypes.remove(trackType)
            val id = override.key.getFormat(0).id ?: continue

            selectTrack(trackType, id)
        }
        for (notOverriddenType in notOverriddenTypes) {
            if (notOverriddenType in disabledTrackTypes) {
                selectTrack(notOverriddenType, "no")
            } else {
                selectTrack(notOverriddenType, "auto")
            }
        }
    }

    /**
     * Returns the current combined [MediaMetadata], or [MediaMetadata.EMPTY] if not supported.
     *
     * This [MediaMetadata] is a combination of the [MediaItem.mediaMetadata] and the static and
     * dynamic metadata sourced from [Player.Listener.onMediaMetadataChanged].
     */
    override fun getMediaMetadata(): MediaMetadata {
        return MediaMetadata.EMPTY
    }

    override fun getPlaylistMetadata(): MediaMetadata {
        return MediaMetadata.EMPTY
    }

    override fun setPlaylistMetadata(mediaMetadata: MediaMetadata) {
        // Playlist metadata is not stored in MPVPlayer.
    }

    /**
     * Returns the current [Timeline]. Never null, but may be empty.
     *
     * @see Player.Listener.onTimelineChanged
     */
    override fun getCurrentTimeline(): Timeline {
        return timeline
    }

    /** Returns the index of the period currently being played. */
    override fun getCurrentPeriodIndex(): Int {
        return currentMediaItemIndex
    }

    override fun getCurrentMediaItemIndex(): Int {
        return currentMediaItemIndex
    }

    /**
     * Returns the duration of the current content window or ad in milliseconds, or
     * [ ][C.TIME_UNSET] if the duration is not known.
     */
    override fun getDuration(): Long {
        return timeline.getWindow(currentMediaItemIndex, window).durationMs
    }

    /**
     * Returns the playback position in the current content window or ad, in milliseconds, or the
     * prospective position in milliseconds if the [current timeline][.getCurrentTimeline] is empty.
     */
    override fun getCurrentPosition(): Long {
        return (currentPositionMs ?: initialSeekTo.takeIf { it > 0L } ?: 0L).coerceAtLeast(0L)
    }

    /**
     * Returns an estimate of the position in the current content window or ad up to which data is
     * buffered, in milliseconds.
     */
    override fun getBufferedPosition(): Long {
        val pos = currentPositionMs?.coerceAtLeast(0L) ?: 0L
        if (currentCacheAheadMs > 0L) return pos + currentCacheAheadMs
        val absCache = currentCacheDurationMs
        return if (absCache != null && absCache >= pos) absCache else pos
    }

    fun getBufferedAheadSec(): Double {
        if (isReleased) return 0.0
        if (currentCacheAheadMs > 0L) return currentCacheAheadMs / 1000.0
        return runCatching { mpvLib.getPropertyDouble("demuxer-cache-duration") }
            .getOrNull()
            ?.coerceAtLeast(0.0) ?: 0.0
    }

    fun getPlaybackStats(): MpvPlaybackStats? {
        if (isReleased) return null
        return runCatching {
                val width =
                    mpvLib.getPropertyInt("video-params/w")
                        ?: mpvLib.getPropertyInt("dwidth")
                        ?: 0
                val height =
                    mpvLib.getPropertyInt("video-params/h")
                        ?: mpvLib.getPropertyInt("dheight")
                        ?: 0
                val fps =
                    mpvLib.getPropertyDouble("estimated-vf-fps")?.takeIf { it > 0.0 }
                        ?: mpvLib.getPropertyDouble("container-fps")?.takeIf { it > 0.0 }
                val videoCodec = mpvLib.getPropertyString("video-codec")?.takeIf { it.isNotBlank() }
                val hwdec = mpvLib.getPropertyString("hwdec-current")?.takeIf { it.isNotBlank() }
                val videoBitrateBps =
                    mpvLib.getPropertyDouble("video-bitrate")?.takeIf { it > 0.0 }?.toLong()
                val primaries =
                    mpvLib.getPropertyString("video-params/primaries")?.takeIf { it.isNotBlank() }
                val gamma =
                    mpvLib.getPropertyString("video-params/gamma")?.takeIf { it.isNotBlank() }
                val audioCodec =
                    mpvLib.getPropertyString("audio-codec-name")?.takeIf { it.isNotBlank() }
                        ?: mpvLib.getPropertyString("audio-codec")?.takeIf { it.isNotBlank() }
                val audioChannels =
                    mpvLib.getPropertyInt("audio-params/channel-count")?.takeIf { it > 0 }
                val audioSampleRate =
                    mpvLib.getPropertyInt("audio-params/samplerate")?.takeIf { it > 0 }
                val audioBitrateBps =
                    mpvLib.getPropertyDouble("audio-bitrate")?.takeIf { it > 0.0 }?.toLong()
                val audioLang =
                    mpvLib.getPropertyString("current-tracks/audio/lang")?.takeIf { it.isNotBlank() }
                val audioOutput =
                    mpvLib.getPropertyString("current-ao")?.takeIf { it.isNotBlank() }
                val droppedFrames = mpvLib.getPropertyInt("frame-drop-count") ?: 0
                val decoderDroppedFrames = mpvLib.getPropertyInt("decoder-frame-drop-count") ?: 0
                val voDelayedFrames = mpvLib.getPropertyInt("vo-delayed-frame-count") ?: 0
                val bufferAheadSec = getBufferedAheadSec()
                val avSyncMs = mpvLib.getPropertyDouble("avsync")?.let { it * 1000.0 }
                MpvPlaybackStats(
                    width = width,
                    height = height,
                    fps = fps,
                    videoCodec = videoCodec,
                    hwdec = hwdec,
                    videoBitrateBps = videoBitrateBps,
                    primaries = primaries,
                    gamma = gamma,
                    audioCodec = audioCodec,
                    audioChannels = audioChannels,
                    audioSampleRate = audioSampleRate,
                    audioBitrateBps = audioBitrateBps,
                    audioLang = audioLang,
                    audioOutput = audioOutput,
                    droppedFrames = droppedFrames,
                    decoderDroppedFrames = decoderDroppedFrames,
                    voDelayedFrames = voDelayedFrames,
                    bufferAheadSec = bufferAheadSec,
                    avSyncMs = avSyncMs,
                )
            }
            .getOrNull()
    }

    /**
     * Returns an estimate of the total buffered duration from the current position, in
     * milliseconds. This includes pre-buffered data for subsequent ads and windows.
     */
    override fun getTotalBufferedDuration(): Long {
        return bufferedPosition
    }

    /** Returns whether the player is currently playing an ad. */
    override fun isPlayingAd(): Boolean {
        return false
    }

    /**
     * If [.isPlayingAd] returns true, returns the index of the ad group in the period currently
     * being played. Returns [C.INDEX_UNSET] otherwise.
     */
    override fun getCurrentAdGroupIndex(): Int {
        return C.INDEX_UNSET
    }

    /**
     * If [.isPlayingAd] returns true, returns the index of the ad in its ad group. Returns
     * [C.INDEX_UNSET] otherwise.
     */
    override fun getCurrentAdIndexInAdGroup(): Int {
        return C.INDEX_UNSET
    }

    /**
     * If [.isPlayingAd] returns `true`, returns the content position that will be played once all
     * ads in the ad group have finished playing, in milliseconds. If there is no ad playing, the
     * returned position is the same as that returned by [.getCurrentPosition].
     */
    override fun getContentPosition(): Long {
        return currentPosition
    }

    /**
     * If [.isPlayingAd] returns `true`, returns an estimate of the content position in the current
     * content window up to which data is buffered, in milliseconds. If there is no ad playing, the
     * returned position is the same as that returned by [.getBufferedPosition].
     */
    override fun getContentBufferedPosition(): Long {
        return bufferedPosition
    }

    /** Returns the attributes for audio playback. */
    override fun getAudioAttributes(): AudioAttributes {
        return AudioAttributes.DEFAULT
    }

    /**
     * Sets the audio volume, with 0 being silence and 1 being unity gain (signal unchanged).
     *
     * @param audioVolume Linear output gain to apply to all audio channels.
     */
    override fun setVolume(audioVolume: Float) {
        if (isReleased) return
        val clamped = (audioVolume.coerceIn(0f, 1f) * 100f).toInt()
        mpvLib.setPropertyInt("volume", clamped)
    }

    /**
     * Returns the audio volume, with 0 being silence and 1 being unity gain (signal unchanged).
     *
     * @return The linear gain applied to all audio channels.
     */
    override fun getVolume(): Float {
        if (isReleased) return 0f
        return mpvLib.getPropertyInt("volume")?.div(100f) ?: 0f
    }

    /**
     * Clears any [Surface], [SurfaceHolder], [SurfaceView] or [TextureView] currently set on the
     * player.
     */
    override fun clearVideoSurface() {
        if (attachedSurfaceView != null) {
            clearVideoSurfaceView(attachedSurfaceView)
        } else if (isSurfaceAttached) {
            if (!isReleased) {
                runCatching {
                    mpvLib.setOptionString("vo", "null")
                    mpvLib.setOptionString("force-window", "no")
                    mpvLib.detachSurface()
                }
            }
            isSurfaceAttached = false
        }
    }

    /**
     * Clears the [Surface] onto which video is being rendered if it matches the one passed. Else
     * does nothing.
     *
     * @param surface The surface to clear.
     */
    override fun clearVideoSurface(surface: Surface?) {
        if (surface == null || attachedSurfaceView?.holder?.surface === surface) {
            clearVideoSurface()
        }
    }

    /**
     * Sets the [Surface] onto which video will be rendered. The caller is responsible for tracking
     * the lifecycle of the surface, and must clear the surface by calling `setVideoSurface(null)`
     * if the surface is destroyed.
     *
     * If the surface is held by a [SurfaceView], [TextureView] or [ ] then it's recommended to use
     * [.setVideoSurfaceView], [ ][.setVideoTextureView] or [.setVideoSurfaceHolder] rather than
     * this method, since passing the holder allows the player to track the lifecycle of the surface
     * automatically.
     *
     * @param surface The [Surface].
     */
    override fun setVideoSurface(surface: Surface?) {
        if (isReleased) return
        if (surface == null) {
            clearVideoSurface()
        } else {
            attachedSurfaceView?.holder?.removeCallback(surfaceHolder)
            attachedSurfaceView = null
            mpvLib.attachSurface(surface)
            mpvLib.setOptionString("force-window", "yes")
            mpvLib.setOptionString("vo", effectiveVideoOutput)
            isSurfaceAttached = true
        }
    }

    /**
     * Sets the [SurfaceHolder] that holds the [Surface] onto which video will be rendered. The
     * player will track the lifecycle of the surface automatically.
     *
     * @param surfaceHolder The surface holder.
     */
    override fun setVideoSurfaceHolder(surfaceHolder: SurfaceHolder?) {
        if (surfaceHolder == null) {
            clearVideoSurface()
        } else {
            setVideoSurface(surfaceHolder.surface)
        }
    }

    /**
     * Clears the [SurfaceHolder] that holds the [Surface] onto which video is being rendered if it
     * matches the one passed. Else does nothing.
     *
     * @param surfaceHolder The surface holder to clear.
     */
    override fun clearVideoSurfaceHolder(surfaceHolder: SurfaceHolder?) {
        if (surfaceHolder == null || attachedSurfaceView?.holder === surfaceHolder) {
            clearVideoSurface()
        }
    }

    /**
     * Sets the [SurfaceView] onto which video will be rendered. The player will track the lifecycle
     * of the surface automatically.
     *
     * @param surfaceView The surface view.
     */
    private var attachedSurfaceView: SurfaceView? = null

    override fun setVideoSurfaceView(surfaceView: SurfaceView?) {
        if (isReleased) return
        if (attachedSurfaceView === surfaceView && surfaceView != null) {
            if (surfaceView.width > 0 && surfaceView.height > 0 && !isReleased) {
                mpvLib.setPropertyString(
                    "android-surface-size",
                    "${surfaceView.width}x${surfaceView.height}",
                )
            }
            return
        }
        attachedSurfaceView?.holder?.removeCallback(surfaceHolder)
        attachedSurfaceView = surfaceView
        surfaceView?.holder?.addCallback(surfaceHolder)
        if (!isReleased && surfaceView != null && surfaceView.holder.surface?.isValid == true) {
            if (surfaceView.width > 0 && surfaceView.height > 0) {
                mpvLib.setPropertyString(
                    "android-surface-size",
                    "${surfaceView.width}x${surfaceView.height}",
                )
            }
            surfaceHolder.surfaceCreated(surfaceView.holder)
            if (surfaceView.width > 0 && surfaceView.height > 0) {
                surfaceHolder.surfaceChanged(
                    surfaceView.holder,
                    0,
                    surfaceView.width,
                    surfaceView.height,
                )
            }
        }
    }

    /**
     * Clears the [SurfaceView] onto which video is being rendered if it matches the one passed.
     * Else does nothing.
     *
     * @param surfaceView The texture view to clear.
     */
    override fun clearVideoSurfaceView(surfaceView: SurfaceView?) {
        surfaceView?.holder?.removeCallback(surfaceHolder)
        if (attachedSurfaceView === surfaceView) {
            surfaceView?.holder?.let { surfaceHolder.surfaceDestroyed(it) }
            attachedSurfaceView = null
        }
    }

    /**
     * Sets the [TextureView] onto which video will be rendered. The player will track the lifecycle
     * of the surface automatically.
     *
     * @param textureView The texture view.
     */
    override fun setVideoTextureView(textureView: TextureView?) {
        if (textureView != null) {
            Timber.w("setVideoTextureView is not supported by MPVPlayer; use SurfaceView")
        }
    }

    /**
     * Clears the [TextureView] onto which video is being rendered if it matches the one passed.
     * Else does nothing.
     *
     * @param textureView The texture view to clear.
     */
    override fun clearVideoTextureView(textureView: TextureView?) {
        // TextureView is not attached by MPVPlayer.
    }

    /**
     * Gets the size of the video.
     *
     * The video's width and height are `0` if there is no video or its size has not been determined
     * yet.
     *
     * @see Player.Listener.onVideoSizeChanged
     */
    override fun getVideoSize(): VideoSize {
        if (isReleased) return VideoSize.UNKNOWN
        if (currentVideoWidth > 0 && currentVideoHeight > 0) {
            return VideoSize(currentVideoWidth, currentVideoHeight)
        }
        val width = mpvLib.getPropertyInt("dwidth") ?: mpvLib.getPropertyInt("width")
        val height = mpvLib.getPropertyInt("dheight") ?: mpvLib.getPropertyInt("height")
        if (width == null || height == null || width <= 0 || height <= 0) {
            return VideoSize.UNKNOWN
        }
        return VideoSize(width, height)
    }

    override fun getSurfaceSize(): Size {
        if (isReleased) return Size.UNKNOWN
        val mpvSize =
            mpvLib.getPropertyString("android-surface-size")?.split("x") ?: return Size.UNKNOWN
        return try {
            Size(mpvSize[0].toInt(), mpvSize[1].toInt())
        } catch (_: Exception) {
            Size.UNKNOWN
        }
    }

    /** Returns the current [CueGroup]. This list may be empty. */
    override fun getCurrentCues(): CueGroup {
        return CueGroup(emptyList(), 0)
    }

    /** Gets the device information. */
    override fun getDeviceInfo(): DeviceInfo {
        return DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_LOCAL)
            .setMaxVolume(0)
            .setMaxVolume(100)
            .build()
    }

    /**
     * Gets the current volume of the device.
     *
     * For devices with [local playback][DeviceInfo.PLAYBACK_TYPE_LOCAL], the volume returned by
     * this method varies according to the current [stream type][C.StreamType]. The stream type is
     * determined by [AudioAttributes.usage] which can be converted to stream type with
     * [Util.getStreamTypeForAudioUsage].
     *
     * For devices with [remote playback][DeviceInfo.PLAYBACK_TYPE_REMOTE], the volume of the remote
     * device is returned.
     */
    override fun getDeviceVolume(): Int {
        if (isReleased) return 0
        return mpvLib.getPropertyInt("volume") ?: 0
    }

    /** Gets whether the device is muted or not. */
    override fun isDeviceMuted(): Boolean {
        if (isReleased) return false
        return mpvLib.getPropertyBoolean("mute") ?: false
    }

    /**
     * Sets the volume of the device.
     *
     * @param volume The volume to set.
     */
    @Deprecated("Deprecated in Java")
    override fun setDeviceVolume(volume: Int) {
        throw IllegalArgumentException(
            "You should use global volume controls. Check out AUDIO_SERVICE."
        )
    }

    override fun setDeviceVolume(volume: Int, flags: Int) {
        if (isReleased) return
        mpvLib.setPropertyInt("volume", volume)
    }

    /** Increases the volume of the device. */
    @Deprecated("Deprecated in Java")
    override fun increaseDeviceVolume() {
        throw IllegalArgumentException(
            "You should use global volume controls. Check out AUDIO_SERVICE."
        )
    }

    override fun increaseDeviceVolume(flags: Int) {
        throw IllegalArgumentException(
            "You should use global volume controls. Check out AUDIO_SERVICE."
        )
    }

    /** Decreases the volume of the device. */
    @Deprecated("Deprecated in Java")
    override fun decreaseDeviceVolume() {
        throw IllegalArgumentException(
            "You should use global volume controls. Check out AUDIO_SERVICE."
        )
    }

    override fun decreaseDeviceVolume(flags: Int) {
        throw IllegalArgumentException(
            "You should use global volume controls. Check out AUDIO_SERVICE."
        )
    }

    /** Sets the mute state of the device. */
    @Deprecated("Deprecated in Java")
    override fun setDeviceMuted(muted: Boolean) {
        throw IllegalArgumentException(
            "You should use global volume controls. Check out AUDIO_SERVICE."
        )
    }

    override fun setDeviceMuted(muted: Boolean, flags: Int) {
        if (isReleased) return
        mpvLib.setPropertyBoolean("mute", muted)
    }

    override fun mute() {
        if (isReleased) return
        mpvLib.setPropertyBoolean("mute", true)
    }

    override fun unmute() {
        if (isReleased) return
        mpvLib.setPropertyBoolean("mute", false)
    }

    override fun setAudioAttributes(audioAttributes: AudioAttributes, handleAudioFocus: Boolean) {
        // AudioAttributes are configured at MPVPlayer construction time.
    }

    fun updateZoomMode(enabled: Boolean) {
        zoomEnabled = enabled
        applyZoomProperties()
    }

    private fun applyZoomProperties() {
        if (isReleased) return
        mpvLib.setPropertyDouble("panscan", if (zoomEnabled) 1.0 else 0.0)
        mpvLib.setPropertyString("sub-use-margins", if (zoomEnabled) "yes" else "no")
        mpvLib.setPropertyString("sub-ass-force-margins", if (zoomEnabled) "yes" else "no")
    }

    private val surfaceHolder: SurfaceHolder.Callback =
        object : SurfaceHolder.Callback {
            /**
             * This is called immediately after the surface is first created. Implementations of
             * this should start up whatever rendering code they desire. Note that only one thread
             * can ever draw into a [Surface], so you should not draw into the Surface here if your
             * normal rendering will be in another thread.
             *
             * @param holder The SurfaceHolder whose surface is being created.
             */
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (isReleased) return
                mpvLib.attachSurface(holder.surface)
                attachedSurfaceView
                    ?.takeIf { it.width > 0 && it.height > 0 }
                    ?.let {
                        mpvLib.setPropertyString("android-surface-size", "${it.width}x${it.height}")
                    }
                mpvLib.setOptionString("force-window", "yes")
                mpvLib.setOptionString("vo", effectiveVideoOutput)
                isSurfaceAttached = true
                if (pendingPrepare) {
                    pendingPrepare = false
                    handler.removeCallbacks(pendingPrepareFallbackRunnable)
                    executePrepare()
                    if (currentPlayWhenReady) {
                        mpvLib.setPropertyBoolean("pause", false)
                    }
                }
            }

            /**
             * This is called immediately after any structural changes (format or size) have been
             * made to the surface. You should at this point update the imagery in the surface. This
             * method is always called at least once, after [.surfaceCreated].
             *
             * @param holder The SurfaceHolder whose surface has changed.
             * @param format The new [android.graphics.PixelFormat] of the surface.
             * @param width The new width of the surface.
             * @param height The new height of the surface.
             */
            override fun surfaceChanged(
                holder: SurfaceHolder,
                format: Int,
                width: Int,
                height: Int,
            ) {
                if (isReleased) return
                if (width > 0 && height > 0) {
                    mpvLib.setPropertyString("android-surface-size", "${width}x$height")
                }
            }

            /**
             * This is called immediately before a surface is being destroyed. After returning from
             * this call, you should no longer try to access this surface. If you have a rendering
             * thread that directly accesses the surface, you must ensure that thread is no longer
             * touching the Surface before returning from this function.
             *
             * @param holder The SurfaceHolder whose surface is being destroyed.
             */
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (isReleased) return
                isSurfaceAttached = false
                mpvLib.setOptionString("vo", "null")
                mpvLib.setOptionString("force-window", "no")
                mpvLib.detachSurface()
            }
        }

    companion object {
        /** Fraction to which audio volume is ducked on loss of audio focus */
        private const val AUDIO_FOCUS_DUCKING = 0.5f

        internal fun resolveMpvLanguageList(lang: String): String {
            val normalized = lang.trim().lowercase()
            return when {
                normalized in setOf("spa", "es-419", "es", "lat") -> "spa,es-419,es,lat"
                normalized.startsWith("es-") -> "$normalized,spa,es-419,es,lat"
                else -> normalized.split("-").last()
            }
        }

        internal fun isLocalMediaPath(uriStr: String): Boolean =
            MpvOptionsResolver.isLocalMediaPath(uriStr)

        internal fun resolveMpvLoadPath(uriStr: String): String =
            MpvOptionsResolver.resolveMpvLoadPath(uriStr)

        private val permanentAvailableCommands: Commands =
            Commands.Builder()
                .addAll(
                    COMMAND_PLAY_PAUSE,
                    COMMAND_SET_SPEED_AND_PITCH,
                    COMMAND_GET_CURRENT_MEDIA_ITEM,
                    COMMAND_GET_METADATA,
                    COMMAND_CHANGE_MEDIA_ITEMS,
                    COMMAND_SET_VIDEO_SURFACE,
                    COMMAND_GET_TRACKS,
                    COMMAND_SET_TRACK_SELECTION_PARAMETERS,
                )
                .build()

        private fun JSONObject.optNullableString(name: String): String? {
            return if (this.has(name) && !this.isNull(name)) {
                this.getString(name)
            } else {
                null
            }
        }

        private fun JSONObject.optNullableDouble(name: String): Double? {
            return if (this.has(name) && !this.isNull(name)) {
                this.getDouble(name)
            } else {
                null
            }
        }

        private fun createTracksGroupfromMpvJson(json: JSONObject): Tracks.Group? {
            val trackType =
                MPVTrackType.entries.firstOrNull { it.type == json.optString("type") }
                    ?: return null

            // Base format shared between video, audio and subtitles
            val baseFormat =
                Format.Builder()
                    .setId(json.optInt("id"))
                    .setLabel(json.optNullableString("title"))
                    .setLanguage(json.optNullableString("lang"))
                    .setSelectionFlags(
                        if (json.optBoolean("default")) C.SELECTION_FLAG_DEFAULT else 0
                    )
                    .setCodecs(json.optNullableString("codec"))
                    .build()

            // Video, audio and subtitle specific values
            val format =
                when (trackType) {
                    MPVTrackType.VIDEO -> {
                        baseFormat
                            .buildUpon()
                            .setSampleMimeType("video/${baseFormat.codecs}")
                            .setWidth(json.optInt("demux-w", Format.NO_VALUE))
                            .setHeight(json.optInt("demux-h", Format.NO_VALUE))
                            .setFrameRate(
                                (json.optNullableDouble("demux-fps") ?: Format.NO_VALUE).toFloat()
                            )
                            .build()
                    }

                    MPVTrackType.AUDIO -> {
                        baseFormat
                            .buildUpon()
                            .setSampleMimeType("audio/${baseFormat.codecs}")
                            .setChannelCount(json.optInt("demux-channel-count", Format.NO_VALUE))
                            .setSampleRate(json.optInt("demux-samplerate", Format.NO_VALUE))
                            .build()
                    }

                    MPVTrackType.SUBTITLE -> {
                        baseFormat
                            .buildUpon()
                            .setSampleMimeType("text/${baseFormat.codecs}")
                            .build()
                    }
                }

            val trackGroup = TrackGroup(format)

            return Tracks.Group(
                trackGroup,
                false,
                IntArray(trackGroup.length) { C.FORMAT_HANDLED },
                BooleanArray(trackGroup.length) { json.optBoolean("selected") },
            )
        }

        private fun getTracks(trackList: String): Tracks {
            var tracks = Tracks.EMPTY
            val trackGroups = mutableListOf<Tracks.Group>()
            try {
                val currentTrackList = JSONArray(trackList)
                for (index in 0 until currentTrackList.length()) {
                    createTracksGroupfromMpvJson(currentTrackList.getJSONObject(index))?.let {
                        trackGroups.add(it)
                    }
                }
                if (trackGroups.isNotEmpty()) {
                    tracks = Tracks(trackGroups)
                }
            } catch (_: JSONException) {}
            return tracks
        }
    }
}
