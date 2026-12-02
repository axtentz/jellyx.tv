package dev.jdtech.jellyfin.player.local.mpv

import android.net.Uri
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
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
}
