package dev.jdtech.jellyfin.player.local.mpv

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import dev.jdtech.mpv.MPVLib
import dev.jdtech.mpv.MPVLib.MpvEvent
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MPVPlayerReleaseSafetyTest {
    @Before
    fun setup() {
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } answers {
            val raw = firstArg<String>()
            val parsedScheme =
                if (raw.contains("://")) raw.substringBefore("://") else null
            val parsedPath =
                if (raw.startsWith("file://", ignoreCase = true)) {
                    raw.removePrefix("file://")
                } else {
                    raw
                }
            mockk<Uri>(relaxed = true) {
                every { scheme } returns parsedScheme
                every { path } returns parsedPath
            }
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(Uri::class)
    }

    @Test
    fun `isLocalMediaPath detects slash and file URIs and rejects http streams`() {
        assertTrue(
            MpvOptionsResolver.isLocalMediaPath(
                "/data/user/0/app/no_backup/offline_cache/movie.jellyx"
            )
        )
        assertTrue(
            MpvOptionsResolver.isLocalMediaPath(
                "file:///data/user/0/app/no_backup/offline_cache/movie.jellyx"
            )
        )
        assertFalse(MpvOptionsResolver.isLocalMediaPath("https://jellyx.test/Videos/123/stream.mkv"))
    }

    @Test
    fun `resolveMpvLoadPath strips file scheme for local files and preserves http URLs`() {
        assertEquals(
            "/data/user/0/app/no_backup/offline_cache/movie.jellyx",
            MpvOptionsResolver.resolveMpvLoadPath(
                "file:///data/user/0/app/no_backup/offline_cache/movie.jellyx"
            ),
        )
        assertEquals(
            "/data/user/0/app/no_backup/offline_cache/movie.jellyx",
            MpvOptionsResolver.resolveMpvLoadPath(
                "/data/user/0/app/no_backup/offline_cache/movie.jellyx"
            ),
        )
        assertEquals(
            "https://jellyx.test/Videos/123/stream.mkv",
            MpvOptionsResolver.resolveMpvLoadPath("https://jellyx.test/Videos/123/stream.mkv"),
        )
    }

    @Test
    fun `MPVPlayer bytecode has zero NotImplementedError TODO stubs`() {
        val resourceStream =
            checkNotNull(
                javaClass.classLoader?.getResourceAsStream(
                    "dev/jdtech/jellyfin/player/local/mpv/MPVPlayer.class"
                )
            ) {
                "MPVPlayer.class must exist on test classpath"
            }
        val bytecodeText = resourceStream.use { it.readBytes().decodeToString() }
        assertFalse(
            "MPVPlayer must not contain NotImplementedError / TODO stubs",
            bytecodeText.contains("kotlin/NotImplementedError"),
        )
    }

    private fun createTestMpvPlayer(
        isLiveTvMode: Boolean,
        mockMpvLib: MPVLib,
        postedRunnables: MutableList<Runnable>,
    ): Pair<MPVPlayer, File> {
        val tempDir = Files.createTempDirectory("mpv-test").toFile()
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val mainLooper =
            mockk<Looper>(relaxed = true) {
                every { thread } returns Thread.currentThread()
            }
        val audioManager = mockk<AudioManager>(relaxed = true)
        val context =
            mockk<Context>(relaxed = true) {
                every { this@mockk.filesDir } returns filesDir
                every { this@mockk.cacheDir } returns cacheDir
                every { this@mockk.mainLooper } returns mainLooper
                every { getSystemService(AudioManager::class.java) } returns audioManager
            }
        mockkObject(MPVLib.Companion)
        every { MPVLib.create(any()) } returns mockMpvLib
        mockkConstructor(Handler::class)
        every { anyConstructed<Handler>().looper } returns mainLooper
        every { anyConstructed<Handler>().post(any()) } answers {
            postedRunnables.add(firstArg())
            true
        }
        every { anyConstructed<Handler>().hasMessages(any()) } returns false
        every { anyConstructed<Handler>().obtainMessage(any()) } answers {
            mockk<Message>(relaxed = true)
        }
        every { anyConstructed<Handler>().sendMessageAtFrontOfQueue(any()) } returns true
        val player =
            MPVPlayer(
                context = context,
                handleAudioFocus = false,
                isLiveTvMode = isLiveTvMode,
            )
        return player to tempDir
    }

    @Test
    fun `MPVPlayer VOD timeline reports isLive false even if MediaItem carries liveConfiguration`() {
        val mockMpvLib = mockk<MPVLib>(relaxed = true)
        val posted = mutableListOf<Runnable>()
        val (vodPlayer, tempDir) = createTestMpvPlayer(isLiveTvMode = false, mockMpvLib, posted)
        try {
            val liveConfig =
                MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(30_000L).build()
            val mediaItem =
                MediaItem.Builder()
                    .setMediaId("vod-1")
                    .setUri("https://jellyx.test/movie.mkv")
                    .setLiveConfiguration(liveConfig)
                    .build()
            vodPlayer.setMediaItems(mutableListOf(mediaItem), 0, 0L)

            val window = Timeline.Window()
            vodPlayer.currentTimeline.getWindow(0, window)
            assertFalse("VOD window must never report isLive=true", window.isLive)
            assertEquals(null, window.liveConfiguration)
        } finally {
            vodPlayer.release()
            unmockkConstructor(Handler::class)
            unmockkObject(MPVLib.Companion)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `MPVPlayer Live TV timeline preserves liveConfiguration and isLive true`() {
        val mockMpvLib = mockk<MPVLib>(relaxed = true)
        val posted = mutableListOf<Runnable>()
        val (livePlayer, tempDir) = createTestMpvPlayer(isLiveTvMode = true, mockMpvLib, posted)
        try {
            val liveConfig =
                MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(30_000L).build()
            val mediaItem =
                MediaItem.Builder()
                    .setMediaId("live-1")
                    .setUri("https://jellyx.test/live.m3u8")
                    .setLiveConfiguration(liveConfig)
                    .build()
            livePlayer.setMediaItems(mutableListOf(mediaItem), 0, 0L)

            val window = Timeline.Window()
            livePlayer.currentTimeline.getWindow(0, window)
            assertTrue("Live TV window must preserve isLive=true", window.isLive)
            assertEquals(liveConfig, window.liveConfiguration)
        } finally {
            livePlayer.release()
            unmockkConstructor(Handler::class)
            unmockkObject(MPVLib.Companion)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `MPVPlayer emits timeline source update and available commands on seekable duration file loaded and ready`() {
        val mockMpvLib = mockk<MPVLib>(relaxed = true)
        every { mockMpvLib.getPropertyBoolean("seekable") } returns true
        every { mockMpvLib.getPropertyDouble("duration") } returns 120.0
        val posted = mutableListOf<Runnable>()
        val (player, tempDir) = createTestMpvPlayer(isLiveTvMode = false, mockMpvLib, posted)
        try {
            val mediaItem =
                MediaItem.Builder()
                    .setMediaId("movie-1")
                    .setUri("https://jellyx.test/movie.mkv")
                    .build()
            player.setMediaItems(mutableListOf(mediaItem), 0, 45_000L)

            val listener = mockk<Player.Listener>(relaxed = true)
            player.addListener(listener)

            // 1. seekable change
            player.eventProperty("seekable", true)
            posted.removeAll { it.run(); true }
            assertTrue(player.isCurrentMediaItemSeekable)
            verify(exactly = 1) {
                listener.onTimelineChanged(any(), Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE)
            }
            // Note: FlagSet/SparseBooleanArray is an Android stub on plain JVM unit tests
            // (isReturnDefaultValues = true), so assert seekability on player state and command dispatch.
            verify(exactly = 1) { listener.onAvailableCommandsChanged(any()) }

            // 2. duration change
            player.eventProperty("duration", 150L)
            posted.removeAll { it.run(); true }
            verify(exactly = 2) {
                listener.onTimelineChanged(any(), Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE)
            }
            verify(exactly = 2) { listener.onAvailableCommandsChanged(any()) }

            // 3. MPV_EVENT_FILE_LOADED
            player.event(MpvEvent.MPV_EVENT_FILE_LOADED)
            posted.removeAll { it.run(); true }
            verify(exactly = 3) {
                listener.onTimelineChanged(any(), Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE)
            }
            verify(exactly = 3) { listener.onAvailableCommandsChanged(any()) }

            // Early time-pos=0 before ready must not clobber pending resume position 45_000ms
            player.eventProperty("time-pos", 0.0)
            posted.removeAll { it.run(); true }
            assertEquals(45_000L, player.currentPosition)

            // 4. MPV_EVENT_PLAYBACK_RESTART (!isPlayerReady -> isPlayerReady)
            player.event(MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
            posted.removeAll { it.run(); true }
            verify(exactly = 4) {
                listener.onTimelineChanged(any(), Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE)
            }
            verify(exactly = 4) { listener.onAvailableCommandsChanged(any()) }
            assertEquals(45_000L, player.currentPosition)
            verify { mockMpvLib.command(arrayOf("seek", "45.0", "absolute")) }

            // Explicit seek emits 3-arg onPositionDiscontinuity with optimistic clamped position
            player.seekTo(999_000L)
            assertEquals(120_000L, player.currentPosition)
            player.event(MpvEvent.MPV_EVENT_SEEK)
            posted.removeAll { it.run(); true }
            verify {
                listener.onPositionDiscontinuity(
                    match { it.positionMs == 45_000L },
                    match { it.positionMs == 120_000L },
                    Player.DISCONTINUITY_REASON_SEEK,
                )
            }
        } finally {
            player.release()
            unmockkConstructor(Handler::class)
            unmockkObject(MPVLib.Companion)
            tempDir.deleteRecursively()
        }
    }
}
