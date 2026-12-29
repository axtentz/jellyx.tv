package dev.jdtech.jellyfin.player.local.cache

import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.SimpleCache
import dev.jdtech.jellyfin.cache.MediaCacheEvictionBus
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.File
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JellyxCacheManagerTest {
    @Rule @JvmField val tempFolder = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var noBackupDir: File
    private lateinit var context: Context

    @Before
    fun setUp() {
        cacheDir = tempFolder.newFolder("cache")
        noBackupDir = tempFolder.newFolder("no_backup")
        context = mockk(relaxed = true)
        every { context.cacheDir } returns cacheDir
        every { context.noBackupFilesDir } returns noBackupDir
        mockkStatic(Uri::class)
    }

    @After
    fun tearDown() {
        unmockkStatic(Uri::class)
    }

    @Test
    fun `prepareForPlayback keeps cache across relaunches for same item and purges when switching content`() =
        runTest {
            val itemA = UUID.randomUUID()
            val itemB = UUID.randomUUID()

            val firstSession = JellyxCacheManager(context, MediaCacheEvictionBus())
            firstSession.prepareForPlayback(itemA)

            val cachedChunk = File(cacheDir, "jellyx_session_cache_v1/chunk.exo").apply {
                parentFile?.mkdirs()
                writeText("cached-blocks")
            }
            val mpvTemp = File(cacheDir, "mpv/shader.bin").apply {
                parentFile?.mkdirs()
                writeText("mpv-cache")
            }
            val offlineDownload = File(noBackupDir, "offline_cache/movie.jellyx").apply {
                parentFile?.mkdirs()
                writeText("voluntary-download")
            }

            // Relaunch and resume same item: blocks must stay intact
            val sameItemRelaunch = JellyxCacheManager(context, MediaCacheEvictionBus())
            sameItemRelaunch.prepareForPlayback(itemA)
            assertTrue(cachedChunk.exists())
            assertTrue(mpvTemp.exists())
            assertTrue(offlineDownload.exists())

            // Switch to a different content item: streaming cache must purge automatically,
            // while GPU shader cache (mpv) and voluntary offline_cache stay untouched
            val differentItemRelaunch = JellyxCacheManager(context, MediaCacheEvictionBus())
            differentItemRelaunch.prepareForPlayback(itemB)
            assertFalse(cachedChunk.exists())
            assertTrue(mpvTemp.exists())
            assertTrue(offlineDownload.exists())
        }

    @Test
    fun `prepareForPlayback preserves mpv cache when clearMpvCache is false`() = runTest {
        val itemA = UUID.randomUUID()
        val itemB = UUID.randomUUID()

        val manager = JellyxCacheManager(context, MediaCacheEvictionBus())
        manager.prepareForPlayback(itemA)

        val cachedChunk = File(cacheDir, "jellyx_session_cache_v1/chunk.exo").apply {
            parentFile?.mkdirs()
            writeText("cached-blocks")
        }
        val mpvTemp = File(cacheDir, "mpv/shader.bin").apply {
            parentFile?.mkdirs()
            writeText("mpv-cache")
        }

        manager.prepareForPlayback(itemB, clearMpvCache = false)
        assertFalse(cachedChunk.exists())
        assertTrue(mpvTemp.exists())
    }

    @Test
    fun `buildCacheDataSourceFactory bypasses disk cache on low-RAM TV and falls back safely`() {
        val uiModeManager = mockk<UiModeManager>(relaxed = true) {
            every { currentModeType } returns Configuration.UI_MODE_TYPE_TELEVISION
        }
        val activityManager = mockk<ActivityManager>(relaxed = true) {
            every { isLowRamDevice } returns true
        }
        every { context.getSystemService(Context.UI_MODE_SERVICE) } returns uiModeManager
        every { context.getSystemService(Context.ACTIVITY_SERVICE) } returns activityManager

        val directSource = mockk<DataSource>(relaxed = true)
        every { directSource.open(any()) } returns 123L
        val upstreamFactory = DataSource.Factory { directSource }
        var cacheFactoryCalled = false

        val lowRamTvManager = JellyxCacheManager(context, MediaCacheEvictionBus())
        lowRamTvManager.simpleCacheFactory = {
            cacheFactoryCalled = true
            throw AssertionError("SimpleCache should not be created on low-RAM TV")
        }
        assertFalse(lowRamTvManager.shouldUseDiskCache())

        val remoteUri = mockk<Uri>(relaxed = true) {
            every { scheme } returns "https"
            every { this@mockk.toString() } returns "https://example.com/movie.mkv"
        }
        val dataSpec = DataSpec(remoteUri)

        val factory = lowRamTvManager.buildCacheDataSourceFactory(upstreamFactory)
        val dataSource = factory.createDataSource()
        assertEquals(123L, dataSource.open(dataSpec))
        verify(exactly = 1) { directSource.open(dataSpec) }
        assertFalse(cacheFactoryCalled)
    }

    @Test
    fun `buildCacheDataSourceFactory falls back safely when SimpleCache initialization fails`() {
        val directSource = mockk<DataSource>(relaxed = true)
        every { directSource.open(any()) } returns 456L
        val upstreamFactory = DataSource.Factory { directSource }

        val manager = JellyxCacheManager(context, MediaCacheEvictionBus())
        manager.simpleCacheFactory = { throw IllegalStateException("Simulated SimpleCache failure") }

        val remoteUri = mockk<Uri>(relaxed = true) {
            every { scheme } returns "https"
            every { this@mockk.toString() } returns "https://example.com/movie.mkv"
        }
        val dataSpec = DataSpec(remoteUri)

        val factory = manager.buildCacheDataSourceFactory(upstreamFactory)
        val dataSource = factory.createDataSource()
        assertEquals(456L, dataSource.open(dataSpec))
        verify(exactly = 1) { directSource.open(dataSpec) }
    }

    @Test
    fun `LiveTvBypassDataSource skips SimpleCache completely for file and slash local paths`() {
        val directSource = mockk<DataSource>(relaxed = true)
        every { directSource.open(any()) } returns 789L
        val upstreamFactory = DataSource.Factory { directSource }
        var simpleCacheCreated = false

        val manager = JellyxCacheManager(context, MediaCacheEvictionBus())
        manager.simpleCacheFactory = {
            simpleCacheCreated = true
            throw AssertionError("SimpleCache must never be initialized for local playback")
        }

        val factory = manager.buildCacheDataSourceFactory(upstreamFactory)
        val fileUri = mockk<Uri>(relaxed = true) {
            every { scheme } returns "file"
            every { this@mockk.toString() } returns "file:///data/user/0/app/no_backup/offline_cache/movie.jellyx"
        }
        val slashUri = mockk<Uri>(relaxed = true) {
            every { scheme } returns null
            every { this@mockk.toString() } returns "/data/user/0/app/no_backup/offline_cache/movie.jellyx"
        }

        val fileDataSource = factory.createDataSource()
        assertEquals(789L, fileDataSource.open(DataSpec(fileUri)))
        val slashDataSource = factory.createDataSource()
        assertEquals(789L, slashDataSource.open(DataSpec(slashUri)))

        verify(exactly = 2) { directSource.open(any()) }
        assertFalse(simpleCacheCreated)
    }

    @Test
    fun `evictItemSync matches both hyphenated and 32-hex UUID cache keys case-insensitively`() =
        runTest {
            val targetId = UUID.fromString("12345678-90ab-cdef-1234-567890abcdef")
            val otherId = UUID.fromString("fedcba09-8765-4321-fedc-ba0987654321")

            val keyHyphenLower = "https://jellyx.test/Videos/$targetId/stream.mkv"
            val keyHyphenUpper = "https://jellyx.test/Videos/${targetId.toString().uppercase()}/sub.srt"
            val keyCompactLower = "https://jellyx.test/Videos/1234567890abcdef1234567890abcdef/stream.mkv"
            val keyCompactUpper = "https://jellyx.test/Videos/1234567890ABCDEF1234567890ABCDEF/audio.mka"
            val keyOther = "https://jellyx.test/Videos/${otherId.toString().replace("-", "")}/stream.mkv"

            val mockCache = mockk<SimpleCache>(relaxed = true)
            every { mockCache.keys } returns
                setOf(keyHyphenLower, keyHyphenUpper, keyCompactLower, keyCompactUpper, keyOther)

            val manager = JellyxCacheManager(context, MediaCacheEvictionBus())
            manager.simpleCacheFactory = { mockCache }
            manager.simpleCache // initialize simpleCacheInstance

            manager.evictItemSync(targetId)

            verify(exactly = 1) { mockCache.removeResource(keyHyphenLower) }
            verify(exactly = 1) { mockCache.removeResource(keyHyphenUpper) }
            verify(exactly = 1) { mockCache.removeResource(keyCompactLower) }
            verify(exactly = 1) { mockCache.removeResource(keyCompactUpper) }
            verify(exactly = 0) { mockCache.removeResource(keyOther) }
        }

    @Test
    fun `prepareForPlayback matches both hyphenated and 32-hex UUID keys and preserves mpv shader cache`() =
        runTest {
            val targetId = UUID.fromString("12345678-90ab-cdef-1234-567890abcdef")
            val otherId = UUID.fromString("fedcba09-8765-4321-fedc-ba0987654321")

            val targetHyphenKey = "https://jellyx.test/Videos/$targetId/stream.mkv"
            val targetCompactKey =
                "https://jellyx.test/Videos/${targetId.toString().replace("-", "").uppercase()}/stream.mkv"
            val otherHyphenKey = "https://jellyx.test/Videos/$otherId/stream.mkv"
            val otherCompactKey =
                "https://jellyx.test/Videos/${otherId.toString().replace("-", "")}/stream.mkv"

            val mockCache = mockk<SimpleCache>(relaxed = true)
            every { mockCache.keys } returns
                setOf(targetHyphenKey, targetCompactKey, otherHyphenKey, otherCompactKey)

            val mpvShader = File(cacheDir, "mpv/shader.bin").apply {
                parentFile?.mkdirs()
                writeText("gpu-shader")
            }

            val manager = JellyxCacheManager(context, MediaCacheEvictionBus())
            manager.simpleCacheFactory = { mockCache }
            manager.simpleCache

            manager.prepareForPlayback(targetId, clearMpvCache = true)

            verify(exactly = 0) { mockCache.removeResource(targetHyphenKey) }
            verify(exactly = 0) { mockCache.removeResource(targetCompactKey) }
            verify(exactly = 1) { mockCache.removeResource(otherHyphenKey) }
            verify(exactly = 1) { mockCache.removeResource(otherCompactKey) }
            assertTrue(mpvShader.exists())
        }

    @Test
    fun `LiveTvBypassDataSource falls back to directSource on ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE and remembers bypass`() {
        val mockCache = mockk<SimpleCache>(relaxed = true)
        val remoteUrl = "https://example.com/large-movie.mkv"
        val remoteUri = mockk<Uri>(relaxed = true) {
            every { scheme } returns "https"
            every { this@mockk.toString() } returns remoteUrl
        }
        val seekSpec = DataSpec(remoteUri, /* position = */ 500_000_000L, /* length = */ -1L)

        val manager = JellyxCacheManager(context, MediaCacheEvictionBus())
        manager.simpleCacheFactory = { mockCache }

        val outOfRange =
            DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)

        var createCount = 0
        var directOpened = 0
        var cachedOpened = 0
        val factory =
            manager.buildCacheDataSourceFactory {
                val id = ++createCount
                object : DataSource {
                    override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {}
                    override fun open(dataSpec: DataSpec): Long {
                        // Call #1 for ds1 is directSource; call #2 is CacheDataSource upstream.
                        return if (id == 2 && dataSpec.position == 500_000_000L) {
                            cachedOpened++
                            throw outOfRange
                        } else {
                            directOpened++
                            2048L
                        }
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
                    override fun getUri(): Uri? = remoteUri
                    override fun close() {}
                }
            }
        val ds1 = factory.createDataSource()
        val openedLength = ds1.open(seekSpec)
        assertEquals(2048L, openedLength)
        assertEquals(1, directOpened)

        // Second DataSource from the same factory must bypass cache immediately for the same URL
        val ds2 = factory.createDataSource()
        assertEquals(2048L, ds2.open(seekSpec))
        assertEquals(2, directOpened)
        // ds2 must never create a second cached upstream DataSource
        assertEquals(0, cachedOpened)
    }
}

