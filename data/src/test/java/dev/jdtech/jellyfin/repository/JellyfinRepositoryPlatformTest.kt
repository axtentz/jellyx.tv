package dev.jdtech.jellyfin.repository

import android.content.Context
import android.net.Uri
import dev.jdtech.jellyfin.api.JellyfinApi
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.models.User
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.models.Preference
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.Response
import org.jellyfin.sdk.api.operations.FilterApi
import org.jellyfin.sdk.api.operations.LibraryApi
import org.jellyfin.sdk.api.operations.StudioApi
import org.jellyfin.sdk.api.operations.UserViewApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.QueryFilters
import org.jellyfin.sdk.model.api.QueryFiltersLegacy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class JellyfinRepositoryPlatformTest {
    private lateinit var context: Context
    private lateinit var jellyfinApi: JellyfinApi
    private lateinit var database: ServerDatabaseDao
    private lateinit var appPreferences: AppPreferences
    private lateinit var studioApi: StudioApi
    private lateinit var filterApi: FilterApi
    private lateinit var libraryApi: LibraryApi
    private lateinit var userViewApi: UserViewApi
    private val userId = UUID.randomUUID()

    @Before
    fun setUp() {
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } returns mockk(relaxed = true)

        context = mockk(relaxed = true)
        jellyfinApi = mockk(relaxed = true)
        database = mockk(relaxed = true)
        appPreferences = mockk(relaxed = true)
        studioApi = mockk()
        filterApi = mockk()
        libraryApi = mockk()
        userViewApi = mockk()

        every { jellyfinApi.userId } returns userId
        every { jellyfinApi.api.baseUrl } returns "https://demo.jellyx.tv"
        every { jellyfinApi.studioApi } returns studioApi
        every { jellyfinApi.filterApi } returns filterApi
        every { jellyfinApi.libraryApi } returns libraryApi
        every { jellyfinApi.userViewApi } returns userViewApi
    }

    @After
    fun tearDown() {
        unmockkStatic(Uri::class)
    }

    private fun createMovieDto(id: UUID, name: String): BaseItemDto =
        BaseItemDto(id = id, type = BaseItemKind.MOVIE, name = name)

    private fun createBoxSetDto(id: UUID, name: String): BaseItemDto =
        BaseItemDto(id = id, type = BaseItemKind.BOX_SET, name = name)

    private fun createViewDto(id: UUID, name: String): BaseItemDto =
        BaseItemDto(id = id, type = BaseItemKind.COLLECTION_FOLDER, name = name)

    private fun createStudioDto(id: UUID, name: String): BaseItemDto =
        BaseItemDto(id = id, type = BaseItemKind.STUDIO, name = name)

    private fun <T> okResponse(content: T): Response<T> =
        Response(content = content, status = 200, headers = emptyMap())

    @Test
    fun `getItemsByStreamingPlatform paginates studios and 80-item pages without truncation`() =
        runTest {
            val netflixStudioId = UUID.randomUUID()
            val netflixAnimId = UUID.randomUUID()

            val studioPage0 =
                (0 until 79).map { createStudioDto(UUID.randomUUID(), "Studio $it") } +
                    createStudioDto(netflixStudioId, "Netflix Studios")
            val studioPage1 =
                (80 until 119).map { createStudioDto(UUID.randomUUID(), "Studio $it") } +
                    createStudioDto(netflixAnimId, "Netflix Animation")

            coEvery {
                studioApi.getStudios(
                    userId = userId,
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(studioPage0, totalRecordCount = 120, startIndex = 0))

            coEvery {
                studioApi.getStudios(
                    userId = userId,
                    startIndex = 80,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(studioPage1, totalRecordCount = 120, startIndex = 80))

            coEvery { filterApi.getQueryFilters(userId = userId, includeItemTypes = any()) } returns
                okResponse(QueryFilters(tags = emptyList()))
            coEvery {
                filterApi.getQueryFiltersLegacy(userId = userId, includeItemTypes = any())
            } returns okResponse(QueryFiltersLegacy(tags = emptyList()))
            coEvery { userViewApi.getUserViews(userId) } returns
                okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            val allNetflixMovies =
                (0 until 220).map { idx ->
                    createMovieDto(UUID.randomUUID(), "Netflix Movie ${idx.toString().padStart(3, '0')}")
                }

            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    studioIds = match { it.containsAll(listOf(netflixStudioId, netflixAnimId)) },
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns
                okResponse(
                    BaseItemDtoQueryResult(
                        items = allNetflixMovies.subList(0, 80),
                        totalRecordCount = 220,
                        startIndex = 0,
                    )
                )

            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    studioIds = match { it.containsAll(listOf(netflixStudioId, netflixAnimId)) },
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = 80,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns
                okResponse(
                    BaseItemDtoQueryResult(
                        items = allNetflixMovies.subList(80, 160),
                        totalRecordCount = 220,
                        startIndex = 80,
                    )
                )

            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    studioIds = match { it.containsAll(listOf(netflixStudioId, netflixAnimId)) },
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = 160,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns
                okResponse(
                    BaseItemDtoQueryResult(
                        items = allNetflixMovies.subList(160, 220),
                        totalRecordCount = 220,
                        startIndex = 160,
                    )
                )

            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    tags = any(),
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = any(),
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    includeItemTypes = listOf(BaseItemKind.BOX_SET),
                    recursive = true,
                    fields = emptyList(),
                    sortBy = emptyList(),
                    startIndex = any(),
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    searchTerm = "Netflix",
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = any(),
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            val repository =
                JellyfinRepositoryImpl(context, jellyfinApi, database, appPreferences)

            val items = repository.getItemsByStreamingPlatform("netflix")

            assertEquals(220, items.size)
            assertEquals(allNetflixMovies.map { it.id }.toSet(), items.map { it.id }.toSet())
            coVerify(exactly = 1) {
                studioApi.getStudios(
                    userId = userId,
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            }
            coVerify(exactly = 1) {
                studioApi.getStudios(
                    userId = userId,
                    startIndex = 80,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            }
        }

    @Test
    fun `getItemsByStreamingPlatform merges dynamic tags, matching BoxSets, and UserViews with deduplication`() =
        runTest {
            coEvery {
                studioApi.getStudios(
                    userId = userId,
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            coEvery { filterApi.getQueryFilters(userId = userId, includeItemTypes = any()) } returns
                okResponse(
                    QueryFilters(
                        tags = listOf("Action", "Netflix Original", "  ", "Netflix Original")
                    )
                )

            val netflixBoxSetId = UUID.randomUUID()
            val unrelatedBoxSetId = UUID.randomUUID()
            val netflixViewId = UUID.randomUUID()
            val disneyViewId = UUID.randomUUID()

            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    includeItemTypes = listOf(BaseItemKind.BOX_SET),
                    recursive = true,
                    fields = emptyList(),
                    sortBy = emptyList(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns
                okResponse(
                    BaseItemDtoQueryResult(
                        items =
                            listOf(
                                createBoxSetDto(netflixBoxSetId, "Películas Netflix"),
                                createBoxSetDto(unrelatedBoxSetId, "Action Classics"),
                            ),
                        totalRecordCount = 2,
                        startIndex = 0,
                    )
                )

            coEvery { userViewApi.getUserViews(userId) } returns
                okResponse(
                    BaseItemDtoQueryResult(
                        items =
                            listOf(
                                createViewDto(netflixViewId, "Netflix"),
                                createViewDto(disneyViewId, "Disney+"),
                            ),
                        totalRecordCount = 2,
                        startIndex = 0,
                    )
                )

            val sharedMovie = createMovieDto(UUID.randomUUID(), "Shared Original")
            val tagOnlyMovie = createMovieDto(UUID.randomUUID(), "Tag Match Movie")
            val boxSetOnlyMovie = createMovieDto(UUID.randomUUID(), "BoxSet Match Movie")
            val viewOnlyMovie = createMovieDto(UUID.randomUUID(), "View Match Movie")
            val disneyOnlyMovie = createMovieDto(UUID.randomUUID(), "Disney View Movie")
            val searchOnlyMovie = createMovieDto(UUID.randomUUID(), "Search Match Movie")

            // Studio fallback (since server studios are empty)
            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    studios = any(),
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            // Dynamic tag query includes "Netflix Original"
            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    tags = match { it.contains("Netflix Original") },
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns
                okResponse(
                    BaseItemDtoQueryResult(
                        items = listOf(tagOnlyMovie, sharedMovie),
                        totalRecordCount = 2,
                        startIndex = 0,
                    )
                )

            // Fallback tag query for Disney (no Netflix Original tag)
            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    tags = match { !it.contains("Netflix Original") },
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            // BoxSet expansion
            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    parentId = netflixBoxSetId,
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns
                okResponse(
                    BaseItemDtoQueryResult(
                        items = listOf(boxSetOnlyMovie, sharedMovie),
                        totalRecordCount = 2,
                        startIndex = 0,
                    )
                )

            // UserView expansion: Netflix view
            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    parentId = netflixViewId,
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns
                okResponse(
                    BaseItemDtoQueryResult(
                        items = listOf(viewOnlyMovie),
                        totalRecordCount = 1,
                        startIndex = 0,
                    )
                )

            // UserView expansion: Disney+ view
            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    parentId = disneyViewId,
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns
                okResponse(
                    BaseItemDtoQueryResult(
                        items = listOf(disneyOnlyMovie),
                        totalRecordCount = 1,
                        startIndex = 0,
                    )
                )

            // SearchTerm query for Netflix
            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    searchTerm = "Netflix",
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns
                okResponse(
                    BaseItemDtoQueryResult(
                        items = listOf(searchOnlyMovie, sharedMovie),
                        totalRecordCount = 2,
                        startIndex = 0,
                    )
                )

            // SearchTerm query for Disney+
            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    searchTerm = "Disney+",
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            val repository =
                JellyfinRepositoryImpl(context, jellyfinApi, database, appPreferences)

            val netflixItems = repository.getItemsByStreamingPlatform("netflix")
            assertEquals(
                listOf(
                    "BoxSet Match Movie",
                    "Search Match Movie",
                    "Shared Original",
                    "Tag Match Movie",
                    "View Match Movie",
                ),
                netflixItems.map { it.name },
            )
            assertEquals(5, netflixItems.size)
            assertTrue(netflixItems.none { it.id == disneyOnlyMovie.id })

            val disneyItems = repository.getItemsByStreamingPlatform("disney")
            assertEquals(listOf(disneyOnlyMovie.id), disneyItems.map { it.id })
        }

    @Test
    fun `getItemsByStreamingPlatform falls back to getQueryFiltersLegacy when getQueryFilters fails`() =
        runTest {
            coEvery {
                studioApi.getStudios(
                    userId = userId,
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            coEvery { filterApi.getQueryFilters(userId = userId, includeItemTypes = any()) } throws
                IllegalStateException("404 on Filters2")
            coEvery {
                filterApi.getQueryFiltersLegacy(userId = userId, includeItemTypes = any())
            } returns okResponse(QueryFiltersLegacy(tags = listOf("Prime Video Original")))

            coEvery { userViewApi.getUserViews(userId) } returns
                okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            val legacyTagMovie = createMovieDto(UUID.randomUUID(), "Legacy Tag Movie")

            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    studios = any(),
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    tags = match { it.contains("Prime Video Original") },
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns
                okResponse(
                    BaseItemDtoQueryResult(
                        items = listOf(legacyTagMovie),
                        totalRecordCount = 1,
                        startIndex = 0,
                    )
                )

            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    includeItemTypes = listOf(BaseItemKind.BOX_SET),
                    recursive = true,
                    fields = emptyList(),
                    sortBy = emptyList(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    searchTerm = "Prime Video",
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = any(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            val repository =
                JellyfinRepositoryImpl(context, jellyfinApi, database, appPreferences)

            val items = repository.getItemsByStreamingPlatform("prime")
            assertEquals(listOf(legacyTagMovie.id), items.map { it.id })
        }

    @Test
    fun `getSearchItems resolves userId from database and paginates multi-page results`() =
        runTest {
            val currentServerPref = Preference<String?>("pref_current_server", null)
            every { jellyfinApi.userId } returns null
            every { appPreferences.currentServer } returns currentServerPref
            every { appPreferences.getValue(currentServerPref) } returns "server-1"
            coEvery { database.getServerCurrentUser("server-1") } returns
                User(id = userId, name = "tester", serverId = "server-1")

            coEvery {
                studioApi.getStudios(
                    userId = userId,
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            val page0Movies =
                (0 until 80).map { createMovieDto(UUID.randomUUID(), "Sci-Fi $it") }
            val page1Movies =
                (80 until 110).map { createMovieDto(UUID.randomUUID(), "Sci-Fi $it") }

            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    searchTerm = "Sci-Fi",
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = emptyList(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns
                okResponse(
                    BaseItemDtoQueryResult(
                        items = page0Movies,
                        totalRecordCount = 110,
                        startIndex = 0,
                    )
                )

            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    searchTerm = "Sci-Fi",
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = emptyList(),
                    startIndex = 80,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns
                okResponse(
                    BaseItemDtoQueryResult(
                        items = page1Movies,
                        totalRecordCount = 110,
                        startIndex = 80,
                    )
                )

            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    studios = listOf("Sci-Fi"),
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = emptyList(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            val repository =
                JellyfinRepositoryImpl(context, jellyfinApi, database, appPreferences)

            val results = repository.getSearchItems("Sci-Fi")
            assertEquals(110, results.size)
            assertEquals((page0Movies + page1Movies).map { it.id }.toSet(), results.map { it.id }.toSet())
        }

    @Test
    fun `getSearchItems returns emptyList immediately for blank query without API calls`() =
        runTest {
            val repository =
                JellyfinRepositoryImpl(context, jellyfinApi, database, appPreferences)

            val emptyResult = repository.getSearchItems("")
            val whitespaceResult = repository.getSearchItems("   ")

            assertTrue(emptyResult.isEmpty())
            assertTrue(whitespaceResult.isEmpty())
            coVerify { libraryApi wasNot Called }
            coVerify { studioApi wasNot Called }
        }

    @Test
    fun `getSearchItems with 3-letter query does not query unanchored studios`() =
        runTest {
            coEvery {
                studioApi.getStudios(
                    userId = userId,
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns
                okResponse(
                    BaseItemDtoQueryResult(
                        items =
                            listOf(
                                createStudioDto(UUID.randomUUID(), "The Asylum"),
                                createStudioDto(UUID.randomUUID(), "Theater Pictures"),
                                createStudioDto(UUID.randomUUID(), "Another Studio"),
                            ),
                        totalRecordCount = 3,
                        startIndex = 0,
                    )
                )

            val expectedMovie = createMovieDto(UUID.randomUUID(), "The Matrix")
            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    searchTerm = "the",
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = emptyList(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns
                okResponse(
                    BaseItemDtoQueryResult(
                        items = listOf(expectedMovie),
                        totalRecordCount = 1,
                        startIndex = 0,
                    )
                )

            coEvery {
                libraryApi.getItems(
                    userId = userId,
                    studios = listOf("the"),
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = any(),
                    sortBy = emptyList(),
                    startIndex = 0,
                    limit = any(),
                    enableTotalRecordCount = true,
                )
            } returns okResponse(BaseItemDtoQueryResult(emptyList(), totalRecordCount = 0, startIndex = 0))

            val repository =
                JellyfinRepositoryImpl(context, jellyfinApi, database, appPreferences)

            val results = repository.getSearchItems("the")
            assertEquals(listOf(expectedMovie.id), results.map { it.id })
            coVerify(exactly = 0) {
                libraryApi.getItems(
                    userId = userId,
                    studioIds = any(),
                    includeItemTypes = any(),
                    recursive = any(),
                    fields = any(),
                    sortBy = any(),
                    startIndex = any(),
                    limit = any(),
                    enableTotalRecordCount = any(),
                )
            }
        }
}
