package dev.jdtech.jellyfin.player.local.domain

import android.net.Uri
import androidx.media3.common.MimeTypes
import dev.jdtech.jellyfin.models.JellyxChannel
import dev.jdtech.jellyfin.models.JellyxEpisode
import dev.jdtech.jellyfin.models.JellyxImages
import dev.jdtech.jellyfin.models.JellyxMediaStream
import dev.jdtech.jellyfin.models.JellyxMovie
import dev.jdtech.jellyfin.models.JellyxSeason
import dev.jdtech.jellyfin.models.JellyxSource
import dev.jdtech.jellyfin.models.JellyxSourceType
import dev.jdtech.jellyfin.repository.JellyfinRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.File
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaStreamType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaylistManagerTest {
    @Rule @JvmField val tempFolder = TemporaryFolder()

    private lateinit var repository: JellyfinRepository
    private lateinit var smartSourceSelector: SmartSourceSelector
    private lateinit var playlistManager: PlaylistManager

    @Before
    fun setup() {
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } answers {
            val raw = firstArg<String>()
            mockk<Uri>(relaxed = true) {
                every { this@mockk.toString() } returns raw
                every { path } returns raw.removePrefix("file://")
            }
        }
        every { Uri.fromFile(any()) } answers {
            val file = firstArg<File>()
            mockk<Uri>(relaxed = true) {
                every { this@mockk.toString() } returns "file://${file.path}"
                every { path } returns file.path
            }
        }
        repository = mockk(relaxed = true)
        coEvery { repository.getLocalMovie(any()) } returns null
        coEvery { repository.getLocalEpisode(any()) } returns null
        coEvery { repository.getLocalSeasonEpisodes(any()) } returns emptyList()
        coEvery { repository.getLocalMediaSources(any()) } returns emptyList()
        smartSourceSelector = mockk()
        playlistManager = PlaylistManager(repository, smartSourceSelector)
    }

    @After
    fun tearDown() {
        unmockkStatic(Uri::class)
    }

    private fun buildChannel(id: UUID, name: String, number: String, favorite: Boolean): JellyxChannel {
        return JellyxChannel(
            id = id,
            name = name,
            originalTitle = null,
            overview = "",
            channelNumber = number,
            currentProgram = null,
            favorite = favorite,
        )
    }

    private fun buildLiveSource(channelId: UUID): JellyxSource {
        return JellyxSource(
            id = "src-$channelId",
            name = "Live HLS",
            type = JellyxSourceType.REMOTE,
            path = "https://jellyx.test/live/$channelId.m3u8",
            size = 0L,
            mediaStreams = emptyList(),
        )
    }

    @Test
    fun `TV channel zapping reuses cached channels and updateChannelFavorite sorts favorites first`() =
        runTest {
            val ch1Id = UUID.randomUUID()
            val ch2Id = UUID.randomUUID()
            val ch3Id = UUID.randomUUID()
            val channels =
                listOf(
                    buildChannel(ch1Id, "Canal 1", "1", favorite = false),
                    buildChannel(ch2Id, "Canal 2", "2", favorite = false),
                    buildChannel(ch3Id, "Canal 3", "3", favorite = true),
                )
            val source1 = buildLiveSource(ch1Id)
            val source2 = buildLiveSource(ch2Id)

            coEvery { repository.getLiveTvChannels() } returns channels
            coEvery { repository.getMediaSources(ch1Id, true) } returns listOf(source1)
            coEvery { repository.getMediaSources(ch2Id, true) } returns listOf(source2)
            coEvery { smartSourceSelector.selectSource(listOf(source1), any()) } returns source1
            coEvery { smartSourceSelector.selectSource(listOf(source2), any()) } returns source2

            val first =
                playlistManager.getInitialItem(
                    itemId = ch1Id,
                    itemKind = BaseItemKind.TV_CHANNEL,
                    startFromBeginning = true,
                )
            assertEquals(ch1Id, first?.itemId)

            val second =
                playlistManager.getInitialItem(
                    itemId = ch2Id,
                    itemKind = BaseItemKind.TV_CHANNEL,
                    startFromBeginning = true,
                )
            assertEquals(ch2Id, second?.itemId)
            coVerify(exactly = 1) { repository.getLiveTvChannels() }

            val updated = playlistManager.updateChannelFavorite(ch2Id, favorite = true)
            assertEquals(listOf(ch2Id, ch3Id, ch1Id), updated.map { it.id })
            assertTrue(playlistManager.getCurrentChannel()?.favorite == true)
            assertEquals(ch2Id, playlistManager.getCurrentChannel()?.id)
        }

    private fun buildEpisode(
        id: UUID,
        index: Int,
        seriesId: UUID,
        seasonId: UUID,
        parentIndexNumber: Int = 1,
        missing: Boolean = false,
        playbackPositionTicks: Long = 0L,
    ): JellyxEpisode {
        return JellyxEpisode(
            id = id,
            name = "S${parentIndexNumber}E$index",
            originalTitle = null,
            overview = "",
            indexNumber = index,
            indexNumberEnd = null,
            parentIndexNumber = parentIndexNumber,
            sources = emptyList(),
            played = false,
            favorite = false,
            canPlay = true,
            canDownload = true,
            runtimeTicks = 0L,
            playbackPositionTicks = playbackPositionTicks,
            premiereDate = null,
            seriesId = seriesId,
            seriesName = "Vision Quest",
            seasonId = seasonId,
            seasonName = "Season $parentIndexNumber",
            communityRating = null,
            people = emptyList(),
            images = JellyxImages(),
            chapters = emptyList(),
            trickplayInfo = null,
            missing = missing,
        )
    }

    private fun buildSeason(id: UUID, seriesId: UUID, indexNumber: Int): JellyxSeason {
        return JellyxSeason(
            id = id,
            name = if (indexNumber == 0) "Specials" else "Season $indexNumber",
            seriesId = seriesId,
            seriesName = "Vision Quest",
            originalTitle = null,
            overview = "",
            played = false,
            unplayedItemCount = null,
            indexNumber = indexNumber,
            sources = emptyList(),
            episodes = emptyList(),
            favorite = false,
            canPlay = true,
            canDownload = true,
            runtimeTicks = 0L,
            playbackPositionTicks = 0L,
            images = JellyxImages(),
        )
    }

    @Test
    fun `resetLoadedNeighbors preserves target episode and allows reloading prev and next cleanly`() =
        runTest {
            val seriesId = UUID.randomUUID()
            val seasonId = UUID.randomUUID()
            val ep3 = buildEpisode(UUID.randomUUID(), 3, seriesId, seasonId)
            val ep4 = buildEpisode(UUID.randomUUID(), 4, seriesId, seasonId)
            val ep5 = buildEpisode(UUID.randomUUID(), 5, seriesId, seasonId)
            val episodes = listOf(ep3, ep4, ep5)

            coEvery { repository.getEpisode(ep4.id) } returns ep4
            coEvery { repository.getEpisodes(seriesId = seriesId, seasonId = seasonId, fields = any()) } returns episodes
            listOf(ep3, ep4, ep5).forEach { ep ->
                val src = buildLiveSource(ep.id).copy(name = "1080p", path = "https://jellyx.test/${ep.id}.mkv")
                coEvery { repository.getMediaSources(ep.id, true) } returns listOf(src)
                coEvery { smartSourceSelector.selectSource(listOf(src), any()) } returns src
            }

            val initial =
                playlistManager.getInitialItem(
                    itemId = ep4.id,
                    itemKind = BaseItemKind.EPISODE,
                    startFromBeginning = false,
                )
            assertEquals(ep4.id, initial?.itemId)
            assertEquals(3, playlistManager.getSeasonEpisodes().size)
            assertEquals(seasonId to seriesId, playlistManager.getCurrentEpisodeSeasonAndSeries())

            assertEquals(ep3.id, playlistManager.getPreviousPlayerItem()?.itemId)
            assertEquals(ep5.id, playlistManager.getNextPlayerItem()?.itemId)

            // Calling again before reset returns null (already loaded)
            assertNull(playlistManager.getPreviousPlayerItem())
            assertNull(playlistManager.getNextPlayerItem())

            // Resetting neighbors keeps only ep4 and allows prev/next to be loaded again
            playlistManager.resetLoadedNeighbors(ep4.id)
            assertEquals(ep3.id, playlistManager.getPreviousPlayerItem()?.itemId)
            assertEquals(ep5.id, playlistManager.getNextPlayerItem()?.itemId)

            val refreshed = playlistManager.refreshItemSource(ep4.id, 12_500L)
            assertNotNull(refreshed)
            assertEquals(ep4.id, refreshed?.itemId)
            assertEquals(12_500L, refreshed?.playbackPosition)
        }

    private fun buildSubtitleStream(codec: String, isExternal: Boolean = false, path: String? = null): JellyxMediaStream {
        return JellyxMediaStream(
            title = "Sub",
            displayTitle = null,
            language = "spa",
            type = MediaStreamType.SUBTITLE,
            codec = codec,
            isExternal = isExternal,
            path = path,
            channelLayout = null,
            videoRangeType = null,
            height = null,
            width = null,
            videoDoViTitle = null,
        )
    }

    @Test
    fun `toPlayerItem sets hasAssSubtitles true for ASS or SSA streams and false for SRT-only or subtitle-less sources`() =
        runTest {
            val seriesId = UUID.randomUUID()
            val seasonId = UUID.randomUUID()
            val epAss = buildEpisode(UUID.randomUUID(), 1, seriesId, seasonId)
            val epSsaExt = buildEpisode(UUID.randomUUID(), 2, seriesId, seasonId)
            val epSrt = buildEpisode(UUID.randomUUID(), 3, seriesId, seasonId)
            val epNoSubs = buildEpisode(UUID.randomUUID(), 4, seriesId, seasonId)

            val assSource =
                buildLiveSource(epAss.id).copy(
                    path = "https://jellyx.test/ep1.mkv",
                    mediaStreams = listOf(buildSubtitleStream("ass")),
                )
            val ssaExtSource =
                buildLiveSource(epSsaExt.id).copy(
                    path = "https://jellyx.test/ep2.mkv",
                    mediaStreams = listOf(
                        buildSubtitleStream(
                            codec = "ssa",
                            isExternal = true,
                            path = "https://jellyx.test/ep2.ssa?api_key=123",
                        )
                    ),
                )
            val srtSource =
                buildLiveSource(epSrt.id).copy(
                    path = "https://jellyx.test/ep3.mkv",
                    mediaStreams = listOf(
                        buildSubtitleStream(
                            codec = "subrip",
                            isExternal = true,
                            path = "https://jellyx.test/ep3.srt",
                        )
                    ),
                )
            val noSubsSource =
                buildLiveSource(epNoSubs.id).copy(
                    path = "https://jellyx.test/ep4.mkv",
                    mediaStreams = emptyList(),
                )

            coEvery { repository.getEpisode(epAss.id) } returns epAss
            coEvery { repository.getEpisode(epSsaExt.id) } returns epSsaExt
            coEvery { repository.getEpisode(epSrt.id) } returns epSrt
            coEvery { repository.getEpisode(epNoSubs.id) } returns epNoSubs
            coEvery { repository.getEpisodes(seriesId = seriesId, seasonId = seasonId, fields = any()) } returns
                listOf(epAss, epSsaExt, epSrt, epNoSubs)

            coEvery { repository.getMediaSources(epAss.id, true) } returns listOf(assSource)
            coEvery { smartSourceSelector.selectSource(listOf(assSource), any()) } returns assSource
            coEvery { repository.getMediaSources(epSsaExt.id, true) } returns listOf(ssaExtSource)
            coEvery { smartSourceSelector.selectSource(listOf(ssaExtSource), any()) } returns ssaExtSource
            coEvery { repository.getMediaSources(epSrt.id, true) } returns listOf(srtSource)
            coEvery { smartSourceSelector.selectSource(listOf(srtSource), any()) } returns srtSource
            coEvery { repository.getMediaSources(epNoSubs.id, true) } returns listOf(noSubsSource)
            coEvery { smartSourceSelector.selectSource(listOf(noSubsSource), any()) } returns noSubsSource

            val assItem = playlistManager.getInitialItem(epAss.id, BaseItemKind.EPISODE)
            assertTrue(assItem?.hasAssSubtitles == true)

            val ssaItem = playlistManager.getInitialItem(epSsaExt.id, BaseItemKind.EPISODE)
            assertTrue(ssaItem?.hasAssSubtitles == true)

            val srtItem = playlistManager.getInitialItem(epSrt.id, BaseItemKind.EPISODE)
            assertFalse(srtItem?.hasAssSubtitles == true)

            val noSubsItem = playlistManager.getInitialItem(epNoSubs.id, BaseItemKind.EPISODE)
            assertFalse(noSubsItem?.hasAssSubtitles == true)
        }

    @Test
    fun `local movie skips remote getMovie and getMediaSources and normalizes file URI`() =
        runTest {
            val movieId = UUID.randomUUID()
            val movieFile = tempFolder.newFile("movie.jellyx").apply { writeText("video") }
            val localSource =
                JellyxSource(
                    id = "local-src",
                    name = "Offline",
                    type = JellyxSourceType.LOCAL,
                    path = movieFile.absolutePath,
                    size = movieFile.length(),
                    mediaStreams = emptyList(),
                )
            val localMovie =
                JellyxMovie(
                    id = movieId,
                    name = "Downloaded Movie",
                    originalTitle = null,
                    overview = "",
                    sources = listOf(localSource),
                    played = false,
                    favorite = false,
                    canPlay = true,
                    canDownload = false,
                    runtimeTicks = 0L,
                    playbackPositionTicks = 50_000_000L,
                    premiereDate = null,
                    people = emptyList(),
                    genres = emptyList(),
                    communityRating = null,
                    officialRating = null,
                    status = "Ended",
                    productionYear = 2025,
                    endDate = null,
                    trailer = null,
                    images = JellyxImages(),
                    chapters = emptyList(),
                    trickplayInfo = null,
                )

            coEvery { repository.getLocalMovie(movieId) } returns localMovie
            coEvery { repository.getLocalMediaSources(movieId) } returns listOf(localSource)
            coEvery { smartSourceSelector.selectSource(listOf(localSource), null) } returns
                localSource

            val playerItem = playlistManager.getInitialItem(movieId, BaseItemKind.MOVIE)

            assertNotNull(playerItem)
            assertEquals("file://${movieFile.absolutePath}", playerItem?.mediaSourceUri)
            coVerify(exactly = 0) { repository.getMovie(any()) }
            coVerify(exactly = 0) { repository.getMediaSources(any(), any()) }
        }

    @Test
    fun `local episode skips remote getEpisode getEpisodes and getMediaSources`() = runTest {
        val seriesId = UUID.randomUUID()
        val seasonId = UUID.randomUUID()
        val ep = buildEpisode(UUID.randomUUID(), 1, seriesId, seasonId)
        val epFile = tempFolder.newFile("ep1.jellyx").apply { writeText("episode") }
        val localSource =
            JellyxSource(
                id = "local-ep-src",
                name = "Offline Ep",
                type = JellyxSourceType.LOCAL,
                path = epFile.absolutePath,
                size = epFile.length(),
                mediaStreams = emptyList(),
            )

        coEvery { repository.getLocalEpisode(ep.id) } returns ep
        coEvery { repository.getLocalSeasonEpisodes(seasonId) } returns listOf(ep)
        coEvery { repository.getLocalMediaSources(ep.id) } returns listOf(localSource)
        coEvery { smartSourceSelector.selectSource(listOf(localSource), null) } returns localSource

        val playerItem = playlistManager.getInitialItem(ep.id, BaseItemKind.EPISODE)

        assertNotNull(playerItem)
        assertEquals(ep.id, playerItem?.itemId)
        assertEquals("file://${epFile.absolutePath}", playerItem?.mediaSourceUri)
        coVerify(exactly = 0) { repository.getEpisode(any()) }
        coVerify(exactly = 0) { repository.getEpisodes(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { repository.getMediaSources(any(), any()) }
    }

    @Test
    fun `toPlayerItem maps srt vtt ass ssa subtitles and drops unknown codecs and invalid local paths`() =
        runTest {
            val movieId = UUID.randomUUID()
            val movieFile = tempFolder.newFile("film.jellyx").apply { writeText("video") }
            val srtFile = tempFolder.newFile("sub.srt").apply { writeText("1\n00:00:01,000 --> 00:00:02,000\nHi") }
            val vttFile = tempFolder.newFile("sub.vtt").apply { writeText("WEBVTT") }
            val assFile = tempFolder.newFile("sub.ass").apply { writeText("[Script Info]") }
            val ssaFile = tempFolder.newFile("sub.ssa").apply { writeText("[Script Info]") }
            val emptyFile = tempFolder.newFile("empty.srt")
            val missingFile = File(tempFolder.root, "missing.srt")
            val downloadFile = tempFolder.newFile("pending.srt.download").apply { writeText("partial") }
            val unknownFile = tempFolder.newFile("sub.pgs").apply { writeText("pgs") }

            val localSource =
                JellyxSource(
                    id = "local-subs-src",
                    name = "Offline",
                    type = JellyxSourceType.LOCAL,
                    path = movieFile.absolutePath,
                    size = movieFile.length(),
                    mediaStreams =
                        listOf(
                            buildSubtitleStream("srt", isExternal = true, path = srtFile.absolutePath),
                            buildSubtitleStream("vtt", isExternal = true, path = vttFile.absolutePath),
                            buildSubtitleStream("ass", isExternal = true, path = assFile.absolutePath),
                            buildSubtitleStream("ssa", isExternal = true, path = ssaFile.absolutePath),
                            buildSubtitleStream("pgssub", isExternal = true, path = unknownFile.absolutePath),
                            buildSubtitleStream("srt", isExternal = true, path = emptyFile.absolutePath),
                            buildSubtitleStream("srt", isExternal = true, path = missingFile.absolutePath),
                            buildSubtitleStream("srt", isExternal = true, path = downloadFile.absolutePath),
                        ),
                )
            val localMovie =
                JellyxMovie(
                    id = movieId,
                    name = "Subbed Movie",
                    originalTitle = null,
                    overview = "",
                    sources = listOf(localSource),
                    played = false,
                    favorite = false,
                    canPlay = true,
                    canDownload = false,
                    runtimeTicks = 0L,
                    playbackPositionTicks = 0L,
                    premiereDate = null,
                    people = emptyList(),
                    genres = emptyList(),
                    communityRating = null,
                    officialRating = null,
                    status = "Ended",
                    productionYear = 2025,
                    endDate = null,
                    trailer = null,
                    images = JellyxImages(),
                    chapters = emptyList(),
                    trickplayInfo = null,
                )

            coEvery { repository.getLocalMovie(movieId) } returns localMovie
            coEvery { repository.getLocalMediaSources(movieId) } returns listOf(localSource)
            coEvery { smartSourceSelector.selectSource(listOf(localSource), null) } returns
                localSource

            val playerItem = playlistManager.getInitialItem(movieId, BaseItemKind.MOVIE)

            assertNotNull(playerItem)
            assertEquals(
                listOf(
                    MimeTypes.APPLICATION_SUBRIP,
                    MimeTypes.TEXT_VTT,
                    MimeTypes.TEXT_SSA,
                    MimeTypes.TEXT_SSA,
                ),
                playerItem!!.externalSubtitles.map { it.mimeType },
            )
            assertTrue(playerItem.hasAssSubtitles)
        }

    @Test
    fun `getNextPlayerItem rolls over from S01E10 to S02E01 skipping S00 specials`() = runTest {
        val seriesId = UUID.randomUUID()
        val s0Id = UUID.randomUUID()
        val s1Id = UUID.randomUUID()
        val s2Id = UUID.randomUUID()
        val s01e10 = buildEpisode(UUID.randomUUID(), 10, seriesId, s1Id, parentIndexNumber = 1)
        val s02e01 =
            buildEpisode(
                UUID.randomUUID(),
                1,
                seriesId,
                s2Id,
                parentIndexNumber = 2,
                playbackPositionTicks = 99_000_000L,
            )
        val s02e02 = buildEpisode(UUID.randomUUID(), 2, seriesId, s2Id, parentIndexNumber = 2)

        listOf(s01e10, s02e01, s02e02).forEach { ep ->
            val src = buildLiveSource(ep.id).copy(path = "https://jellyx.test/${ep.id}.mkv")
            coEvery { repository.getMediaSources(ep.id, true) } returns listOf(src)
            coEvery { smartSourceSelector.selectSource(listOf(src), any()) } returns src
        }
        coEvery { repository.getEpisode(s01e10.id) } returns s01e10
        coEvery {
            repository.getEpisodes(seriesId = seriesId, seasonId = s1Id, fields = any(), offline = false)
        } returns listOf(s01e10)
        coEvery { repository.getSeasons(seriesId, offline = false) } returns
            listOf(
                buildSeason(s0Id, seriesId, indexNumber = 0),
                buildSeason(s1Id, seriesId, indexNumber = 1),
                buildSeason(s2Id, seriesId, indexNumber = 2),
            )
        coEvery {
            repository.getEpisodes(seriesId = seriesId, seasonId = s2Id, fields = any(), offline = false)
        } returns listOf(s02e01, s02e02)

        val initial = playlistManager.getInitialItem(s01e10.id, BaseItemKind.EPISODE)
        assertEquals(s01e10.id, initial?.itemId)

        val next = playlistManager.getNextPlayerItem()
        assertNotNull(next)
        assertEquals(s02e01.id, next?.itemId)
        assertEquals(2, next?.parentIndexNumber)
        assertEquals(1, next?.indexNumber)
        assertEquals(0L, next?.playbackPosition)
        coVerify(exactly = 1) { repository.getSeasons(seriesId, offline = false) }
        coVerify(exactly = 0) {
            repository.getEpisodes(seriesId = seriesId, seasonId = s0Id, fields = any(), offline = any())
        }
        // Calling again before advancing must not duplicate S02E01
        assertNull(playlistManager.getNextPlayerItem())
    }

    @Test
    fun `getNextPlayerItem skips empty next season and rolls over to S03E01`() = runTest {
        val seriesId = UUID.randomUUID()
        val s1Id = UUID.randomUUID()
        val s2Id = UUID.randomUUID()
        val s3Id = UUID.randomUUID()
        val s01e10 = buildEpisode(UUID.randomUUID(), 10, seriesId, s1Id, parentIndexNumber = 1)
        val s02e01Missing =
            buildEpisode(UUID.randomUUID(), 1, seriesId, s2Id, parentIndexNumber = 2, missing = true)
        val s03e01 = buildEpisode(UUID.randomUUID(), 1, seriesId, s3Id, parentIndexNumber = 3)

        listOf(s01e10, s03e01).forEach { ep ->
            val src = buildLiveSource(ep.id).copy(path = "https://jellyx.test/${ep.id}.mkv")
            coEvery { repository.getMediaSources(ep.id, true) } returns listOf(src)
            coEvery { smartSourceSelector.selectSource(listOf(src), any()) } returns src
        }
        coEvery { repository.getEpisode(s01e10.id) } returns s01e10
        coEvery {
            repository.getEpisodes(seriesId = seriesId, seasonId = s1Id, fields = any(), offline = false)
        } returns listOf(s01e10)
        coEvery { repository.getSeasons(seriesId, offline = false) } returns
            listOf(
                buildSeason(s1Id, seriesId, indexNumber = 1),
                buildSeason(s2Id, seriesId, indexNumber = 2),
                buildSeason(s3Id, seriesId, indexNumber = 3),
            )
        coEvery {
            repository.getEpisodes(seriesId = seriesId, seasonId = s2Id, fields = any(), offline = false)
        } returns listOf(s02e01Missing)
        coEvery {
            repository.getEpisodes(seriesId = seriesId, seasonId = s3Id, fields = any(), offline = false)
        } returns listOf(s03e01)

        playlistManager.getInitialItem(s01e10.id, BaseItemKind.EPISODE)
        val next = playlistManager.getNextPlayerItem()
        assertEquals(s03e01.id, next?.itemId)
        assertEquals(3, next?.parentIndexNumber)
        assertEquals(1, next?.indexNumber)
    }

    @Test
    fun `getNextPlayerItem returns null at end of last season`() = runTest {
        val seriesId = UUID.randomUUID()
        val s0Id = UUID.randomUUID()
        val s2Id = UUID.randomUUID()
        val s02e08 = buildEpisode(UUID.randomUUID(), 8, seriesId, s2Id, parentIndexNumber = 2)
        val src = buildLiveSource(s02e08.id).copy(path = "https://jellyx.test/${s02e08.id}.mkv")

        coEvery { repository.getEpisode(s02e08.id) } returns s02e08
        coEvery {
            repository.getEpisodes(seriesId = seriesId, seasonId = s2Id, fields = any(), offline = false)
        } returns listOf(s02e08)
        coEvery { repository.getSeasons(seriesId, offline = false) } returns
            listOf(
                buildSeason(s0Id, seriesId, indexNumber = 0),
                buildSeason(s2Id, seriesId, indexNumber = 2),
            )
        coEvery { repository.getMediaSources(s02e08.id, true) } returns listOf(src)
        coEvery { smartSourceSelector.selectSource(listOf(src), any()) } returns src

        playlistManager.getInitialItem(s02e08.id, BaseItemKind.EPISODE)
        assertNull(playlistManager.getNextPlayerItem())
    }

    @Test
    fun `getNextPlayerItem offline rolls over to next season local episodes`() = runTest {
        val seriesId = UUID.randomUUID()
        val s1Id = UUID.randomUUID()
        val s2Id = UUID.randomUUID()
        val ep1File = tempFolder.newFile("s1e10.jellyx").apply { writeText("v1") }
        val ep2File = tempFolder.newFile("s2e01.jellyx").apply { writeText("v2") }
        val s01e10 = buildEpisode(UUID.randomUUID(), 10, seriesId, s1Id, parentIndexNumber = 1)
        val s02e01 = buildEpisode(UUID.randomUUID(), 1, seriesId, s2Id, parentIndexNumber = 2)

        val src1 =
            JellyxSource("l1", "Offline", JellyxSourceType.LOCAL, ep1File.absolutePath, ep1File.length(), emptyList())
        val src2 =
            JellyxSource("l2", "Offline", JellyxSourceType.LOCAL, ep2File.absolutePath, ep2File.length(), emptyList())

        coEvery { repository.getLocalEpisode(s01e10.id) } returns s01e10
        coEvery { repository.getLocalSeasonEpisodes(s1Id) } returns listOf(s01e10)
        coEvery { repository.getLocalMediaSources(s01e10.id) } returns listOf(src1)
        coEvery { smartSourceSelector.selectSource(listOf(src1), null) } returns src1

        coEvery { repository.getSeasons(seriesId, offline = true) } returns
            listOf(
                buildSeason(s1Id, seriesId, indexNumber = 1),
                buildSeason(s2Id, seriesId, indexNumber = 2),
            )
        coEvery { repository.getLocalSeasonEpisodes(s2Id) } returns listOf(s02e01)
        coEvery { repository.getLocalMediaSources(s02e01.id) } returns listOf(src2)
        coEvery { smartSourceSelector.selectSource(listOf(src2), null) } returns src2

        playlistManager.getInitialItem(s01e10.id, BaseItemKind.EPISODE)
        val next = playlistManager.getNextPlayerItem()

        assertNotNull(next)
        assertEquals(s02e01.id, next?.itemId)
        assertEquals("file://${ep2File.absolutePath}", next?.mediaSourceUri)
        coVerify(exactly = 1) { repository.getSeasons(seriesId, offline = true) }
        coVerify(exactly = 0) { repository.getSeasons(seriesId, offline = false) }
    }
}

