package dev.jdtech.jellyfin.repository

import android.content.Context
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import dev.jdtech.jellyfin.api.JellyfinApi
import dev.jdtech.jellyfin.cache.MediaCacheEvictionBus
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.models.CollectionType
import dev.jdtech.jellyfin.models.JellyxChannel
import dev.jdtech.jellyfin.models.JellyxCollection
import dev.jdtech.jellyfin.models.JellyxEpisode
import dev.jdtech.jellyfin.models.JellyxItem
import dev.jdtech.jellyfin.models.JellyxMovie
import dev.jdtech.jellyfin.models.JellyxPerson
import dev.jdtech.jellyfin.models.JellyxProgram
import dev.jdtech.jellyfin.models.JellyxSeason
import dev.jdtech.jellyfin.models.JellyxSegment
import dev.jdtech.jellyfin.models.JellyxShow
import dev.jdtech.jellyfin.models.JellyxSource
import dev.jdtech.jellyfin.models.JellyxSourceType
import dev.jdtech.jellyfin.models.LatestReleasesRanker
import dev.jdtech.jellyfin.models.PlaybackBlockedException
import dev.jdtech.jellyfin.models.ReleaseCandidate
import dev.jdtech.jellyfin.models.SortBy
import dev.jdtech.jellyfin.models.SortOrder
import dev.jdtech.jellyfin.models.StreamingPlatformCatalog
import dev.jdtech.jellyfin.models.toJellyxChannel
import dev.jdtech.jellyfin.models.toJellyxCollection
import dev.jdtech.jellyfin.models.toJellyxEpisode
import dev.jdtech.jellyfin.models.toJellyxItem
import dev.jdtech.jellyfin.models.toJellyxMovie
import dev.jdtech.jellyfin.models.toJellyxPerson
import dev.jdtech.jellyfin.models.toJellyxProgram
import dev.jdtech.jellyfin.models.toJellyxSeason
import dev.jdtech.jellyfin.models.toJellyxShow
import dev.jdtech.jellyfin.models.toJellyxSource
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.io.File
import java.time.LocalDateTime
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.DeviceOptionsDto
import org.jellyfin.sdk.model.api.DeviceProfile
import org.jellyfin.sdk.model.api.DirectPlayProfile
import org.jellyfin.sdk.model.api.DlnaProfileType
import org.jellyfin.sdk.model.api.GeneralCommandType
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemFilter
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.JoinGroupRequestDto
import org.jellyfin.sdk.model.api.MediaStreamProtocol
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.NewGroupRequestDto
import org.jellyfin.sdk.model.api.PlayMethod
import org.jellyfin.sdk.model.api.PlaybackInfoDto
import org.jellyfin.sdk.model.api.PlaybackOrder
import org.jellyfin.sdk.model.api.PlaybackProgressInfo
import org.jellyfin.sdk.model.api.PlaybackStartInfo
import org.jellyfin.sdk.model.api.PlaybackStopInfo
import org.jellyfin.sdk.model.api.PublicSystemInfo
import org.jellyfin.sdk.model.api.RepeatMode
import org.jellyfin.sdk.model.api.SeekRequestDto
import org.jellyfin.sdk.model.api.SortOrder as ItemSortOrder
import org.jellyfin.sdk.model.api.SubtitleDeliveryMethod
import org.jellyfin.sdk.model.api.SubtitleProfile
import org.jellyfin.sdk.model.api.TranscodingProfile
import org.jellyfin.sdk.model.api.UserConfiguration
import timber.log.Timber

class JellyfinRepositoryImpl(
    private val context: Context,
    private val jellyfinApi: JellyfinApi,
    private val database: ServerDatabaseDao,
    private val appPreferences: AppPreferences,
    private val cacheEvictionBus: MediaCacheEvictionBus? = null,
) : JellyfinRepository {
    private val segmentResolver = SegmentResolver(jellyfinApi, database)
    private val studiosMutex = Mutex()
    private var cachedStudiosUserId: UUID? = null
    private var cachedStudiosFetchedAtMs: Long = 0L
    private var cachedStudios: List<Pair<UUID, String>> = emptyList()
    private var hasCachedStudios: Boolean = false
    private val tagsMutex = Mutex()
    private var cachedTagsUserId: UUID? = null
    private var cachedTagsFetchedAtMs: Long = 0L
    private var cachedTags: List<String> = emptyList()
    private var hasCachedTags: Boolean = false

    private suspend fun resolveUserIdOrNull(): UUID? {
        jellyfinApi.userId?.let { return it }
        val serverId = appPreferences.getValue(appPreferences.currentServer) ?: return null
        return database.getServerCurrentUser(serverId)?.id
    }

    private suspend fun requireUserId(): UUID =
        resolveUserIdOrNull() ?: throw IllegalStateException("No active Jellyfin user session")

    override suspend fun getPublicSystemInfo(): PublicSystemInfo =
        withContext(Dispatchers.IO) { jellyfinApi.systemApi.getPublicSystemInfo().content }

    override suspend fun getUserViews(): List<BaseItemDto> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            jellyfinApi.userViewApi.getUserViews(userId).content.items
        }

    private suspend fun syncLocalPlayedTimestampIfDownloaded(
        userId: UUID,
        itemId: UUID,
        playedOnline: Boolean,
    ) {
        if (!playedOnline) return
        if (database.getSources(itemId).isEmpty()) return
        val existing = database.getUserData(itemId, userId)
        if (existing?.toBeSynced == true) return
        if (existing == null || !existing.played || existing.playedAtEpochMs == null) {
            database.upsertPlayed(userId, itemId, true)
        }
    }

    override suspend fun getEpisode(itemId: UUID): JellyxEpisode =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull()
            try {
                val activeUserId =
                    userId ?: throw IllegalStateException("No active Jellyfin user session")
                val episode =
                    jellyfinApi.libraryApi
                        .getItem(itemId, activeUserId)
                        .content
                        .toJellyxEpisode(this@JellyfinRepositoryImpl, database)
                        ?: throw NoSuchElementException("Episode not found: $itemId")
                syncLocalPlayedTimestampIfDownloaded(activeUserId, episode.id, episode.played)
                episode
            } catch (e: Exception) {
                if (userId == null) throw e
                database.getEpisodeOrNull(itemId)?.toJellyxEpisode(database, userId) ?: throw e
            }
        }

    override suspend fun getMovie(itemId: UUID): JellyxMovie =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull()
            try {
                val activeUserId =
                    userId ?: throw IllegalStateException("No active Jellyfin user session")
                val movie =
                    jellyfinApi.libraryApi
                        .getItem(itemId, activeUserId)
                        .content
                        .toJellyxMovie(this@JellyfinRepositoryImpl, database)
                syncLocalPlayedTimestampIfDownloaded(activeUserId, movie.id, movie.played)
                movie
            } catch (e: Exception) {
                if (userId == null) throw e
                database.getMovieOrNull(itemId)?.toJellyxMovie(database, userId) ?: throw e
            }
        }

    override suspend fun getShow(itemId: UUID): JellyxShow =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull()
            try {
                val activeUserId =
                    userId ?: throw IllegalStateException("No active Jellyfin user session")
                jellyfinApi.libraryApi
                    .getItem(itemId, activeUserId)
                    .content
                    .toJellyxShow(this@JellyfinRepositoryImpl)
            } catch (e: Exception) {
                if (userId == null) throw e
                database.getShowOrNull(itemId)?.toJellyxShow(database, userId) ?: throw e
            }
        }

    override suspend fun getSeason(itemId: UUID): JellyxSeason =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull()
            try {
                val activeUserId =
                    userId ?: throw IllegalStateException("No active Jellyfin user session")
                jellyfinApi.libraryApi
                    .getItem(itemId, activeUserId)
                    .content
                    .toJellyxSeason(this@JellyfinRepositoryImpl)
            } catch (e: Exception) {
                if (userId == null) throw e
                database.getSeasonOrNull(itemId)?.toJellyxSeason(database, userId) ?: throw e
            }
        }

    override suspend fun getLibraries(): List<JellyxCollection> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            jellyfinApi.userViewApi.getUserViews(userId).content.items.mapNotNull {
                it.toJellyxCollection(this@JellyfinRepositoryImpl)
            }
        }

    override suspend fun getItem(itemId: UUID): JellyxItem? =
        withContext(Dispatchers.IO) {
            val userId = requireUserId()
            val item =
                jellyfinApi.libraryApi
                    .getItem(itemId = itemId, userId = userId)
                    .content
                    .toJellyxItem(this@JellyfinRepositoryImpl, database)
            if (item != null) {
                syncLocalPlayedTimestampIfDownloaded(userId, item.id, item.played)
            }
            item
        }

    override suspend fun getItems(
        parentId: UUID?,
        includeTypes: List<BaseItemKind>?,
        recursive: Boolean,
        sortBy: SortBy,
        sortOrder: SortOrder,
        startIndex: Int?,
        limit: Int?,
    ): List<JellyxItem> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            jellyfinApi.libraryApi
                .getItems(
                    userId,
                    parentId = parentId,
                    includeItemTypes = includeTypes,
                    recursive = recursive,
                    sortBy = listOf(ItemSortBy.fromName(sortBy.sortString)),
                    sortOrder = listOf(ItemSortOrder.fromName(sortOrder.sortString)),
                    startIndex = startIndex,
                    limit = limit,
                    fields = listOf(ItemFields.PROVIDER_IDS),
                )
                .content
                .items
                .mapNotNull { it.toJellyxItem(this@JellyfinRepositoryImpl, database) }
        }

    override suspend fun getItemsPaging(
        parentId: UUID?,
        includeTypes: List<BaseItemKind>?,
        recursive: Boolean,
        sortBy: SortBy,
        sortOrder: SortOrder,
    ): Flow<PagingData<JellyxItem>> {
        return Pager(
                config = PagingConfig(pageSize = 40, initialLoadSize = 40, enablePlaceholders = false),
                pagingSourceFactory = {
                    ItemsPagingSource(this, parentId, includeTypes, recursive, sortBy, sortOrder)
                },
            )
            .flow
    }

    override suspend fun getPerson(personId: UUID): JellyxPerson =
        withContext(Dispatchers.IO) {
            val userId = requireUserId()
            jellyfinApi.libraryApi
                .getItem(personId, userId)
                .content
                .toJellyxPerson(this@JellyfinRepositoryImpl)
        }

    override suspend fun getPersonItems(
        personIds: List<UUID>,
        includeTypes: List<BaseItemKind>?,
        recursive: Boolean,
    ): List<JellyxItem> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            jellyfinApi.libraryApi
                .getItems(
                    userId,
                    personIds = personIds,
                    includeItemTypes = includeTypes,
                    recursive = recursive,
                )
                .content
                .items
                .mapNotNull { it.toJellyxItem(this@JellyfinRepositoryImpl, database) }
        }

    override suspend fun getFavoriteItems(): List<JellyxItem> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            jellyfinApi.libraryApi
                .getItems(
                    userId,
                    filters = listOf(ItemFilter.IS_FAVORITE),
                    includeItemTypes =
                        listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES, BaseItemKind.EPISODE),
                    recursive = true,
                )
                .content
                .items
                .mapNotNull { it.toJellyxItem(this@JellyfinRepositoryImpl, database) }
        }

    private suspend fun fetchAllStudiosPaged(
        userId: UUID,
        pageSize: Int = STUDIOS_PAGE_SIZE,
        maxPages: Int = MAX_STUDIO_PAGES,
    ): Pair<List<Pair<UUID, String>>, Boolean> {
        val collected = mutableListOf<Pair<UUID, String>>()
        var startIndex = 0
        var totalFetched = 0
        var completedCleanly = true
        for (page in 0 until maxPages) {
            val result =
                try {
                    jellyfinApi.studioApi
                        .getStudios(
                            userId = userId,
                            startIndex = startIndex,
                            limit = pageSize,
                            enableTotalRecordCount = true,
                        )
                        .content
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Failed to fetch studios page=%d startIndex=%d", page, startIndex)
                    completedCleanly = false
                    break
                }
            if (result.items.isEmpty()) break
            for (dto in result.items) {
                val name = dto.name?.takeIf { it.isNotBlank() } ?: continue
                collected += dto.id to name
            }
            totalFetched += result.items.size
            startIndex += result.items.size
            if (result.totalRecordCount > 0 && totalFetched >= result.totalRecordCount) {
                break
            }
        }
        return collected to completedCleanly
    }

    private suspend fun fetchAllItemsPaged(
        pageSize: Int = ITEMS_PAGE_SIZE,
        maxPages: Int = MAX_ITEM_PAGES,
        label: String,
        fetchPage: suspend (startIndex: Int, limit: Int) -> BaseItemDtoQueryResult,
    ): List<JellyxItem> {
        val collectedDtos = mutableListOf<BaseItemDto>()
        var startIndex = 0
        for (page in 0 until maxPages) {
            val result =
                try {
                    fetchPage(startIndex, pageSize)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Failed to fetch %s page=%d startIndex=%d", label, page, startIndex)
                    break
                }
            if (result.items.isEmpty()) break
            collectedDtos.addAll(result.items)
            startIndex += result.items.size
            if (result.totalRecordCount > 0 && collectedDtos.size >= result.totalRecordCount) {
                break
            }
        }
        return collectedDtos.mapNotNull { it.toJellyxItem(this@JellyfinRepositoryImpl, database) }
    }

    private suspend fun fetchPagedLibraryItems(
        userId: UUID,
        label: String,
        parentId: UUID? = null,
        studioIds: List<UUID> = emptyList(),
        studios: List<String> = emptyList(),
        tags: List<String> = emptyList(),
        searchTerm: String? = null,
        includeItemTypes: List<BaseItemKind> = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
        fields: List<ItemFields> = listOf(ItemFields.PROVIDER_IDS),
        sortBy: List<ItemSortBy> = emptyList(),
    ): List<JellyxItem> =
        fetchAllItemsPaged(label = label) { startIndex, limit ->
            jellyfinApi.libraryApi
                .getItems(
                    userId = userId,
                    parentId = parentId,
                    studioIds = studioIds,
                    studios = studios,
                    tags = tags,
                    searchTerm = searchTerm,
                    includeItemTypes = includeItemTypes,
                    recursive = true,
                    fields = fields,
                    sortBy = sortBy,
                    startIndex = startIndex,
                    limit = limit,
                    enableTotalRecordCount = true,
                )
                .content
        }

    private suspend fun getCachedServerStudios(userId: UUID): List<Pair<UUID, String>> =
        studiosMutex.withLock {
            val now = System.currentTimeMillis()
            if (
                hasCachedStudios &&
                    cachedStudiosUserId == userId &&
                    (now - cachedStudiosFetchedAtMs) <= STUDIOS_CACHE_TTL_MS
            ) {
                return@withLock cachedStudios
            }
            val (fetched, completedCleanly) = fetchAllStudiosPaged(userId)
            if (completedCleanly) {
                cachedStudiosUserId = userId
                cachedStudiosFetchedAtMs = now
                cachedStudios = fetched
                hasCachedStudios = true
            }
            fetched
        }

    private suspend fun fetchTagsSafe(
        label: String,
        fetch: suspend () -> List<String>?,
    ): Pair<List<String>, Boolean> =
        try {
            fetch().orEmpty().filter { it.isNotBlank() }.distinct() to true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Failed to fetch %s", label)
            emptyList<String>() to false
        }

    private suspend fun getCachedServerTags(userId: UUID): Pair<List<String>, Boolean> =
        tagsMutex.withLock {
            val now = System.currentTimeMillis()
            if (
                hasCachedTags &&
                    cachedTagsUserId == userId &&
                    (now - cachedTagsFetchedAtMs) <= STUDIOS_CACHE_TTL_MS
            ) {
                return@withLock cachedTags to true
            }
            val itemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES)
            val (primaryTags, primaryOk) =
                fetchTagsSafe("queryFilters") {
                    jellyfinApi.filterApi
                        .getQueryFilters(userId = userId, includeItemTypes = itemTypes)
                        .content
                        .tags
                }
            val (fetched, fetchedOk) =
                if (primaryTags.isNotEmpty()) {
                    primaryTags to true
                } else {
                    val (legacyTags, legacyOk) =
                        fetchTagsSafe("queryFiltersLegacy") {
                            jellyfinApi.filterApi
                                .getQueryFiltersLegacy(userId = userId, includeItemTypes = itemTypes)
                                .content
                                .tags
                        }
                    if (legacyTags.isNotEmpty() || legacyOk) {
                        legacyTags to true
                    } else {
                        emptyList<String>() to primaryOk
                    }
                }
            if (fetchedOk) {
                cachedTagsUserId = userId
                cachedTagsFetchedAtMs = now
                cachedTags = fetched
                hasCachedTags = true
            }
            fetched to fetchedOk
        }

    override suspend fun getItemsByStreamingPlatform(platformId: String): List<JellyxItem> =
        withContext(Dispatchers.IO) {
            val spec =
                StreamingPlatformCatalog.findById(platformId)
                    ?: StreamingPlatformCatalog.findByQuery(platformId)
                    ?: return@withContext emptyList()
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            coroutineScope {
                val studiosDeferred = async { getCachedServerStudios(userId) }
                val tagsDeferred = async { getCachedServerTags(userId) }
                val boxSetsDeferred = async {
                    fetchPagedLibraryItems(
                        userId = userId,
                        label = "boxSets(${spec.id})",
                        includeItemTypes = listOf(BaseItemKind.BOX_SET),
                        fields = emptyList(),
                    ).filter { StreamingPlatformCatalog.matchesContainerName(spec, it.name) }
                }
                val viewsDeferred = async {
                    runCatching { getUserViews() }
                        .onFailure { throwable ->
                            if (throwable is CancellationException) throw throwable
                            Timber.w(throwable, "Failed to fetch user views for %s", spec.id)
                        }
                        .getOrDefault(emptyList())
                        .filter { dto ->
                            dto.name?.let { name ->
                                StreamingPlatformCatalog.matchesContainerName(spec, name)
                            } == true
                        }
                }
                val searchTermDeferred = async {
                    fetchPagedLibraryItems(
                        userId = userId,
                        label = "platformSearchTerm(${spec.id})",
                        searchTerm = spec.displayLabel,
                        sortBy = listOf(ItemSortBy.SORT_NAME),
                    )
                }

                val serverStudios = studiosDeferred.await()
                val matchedIds = StreamingPlatformCatalog.matchStudioIds(spec, serverStudios)
                val studioQueries =
                    if (matchedIds.isNotEmpty()) {
                        matchedIds.chunked(25).map { chunk ->
                            async {
                                fetchPagedLibraryItems(
                                    userId = userId,
                                    label = "platformStudioIds(${spec.id})",
                                    studioIds = chunk,
                                    sortBy = listOf(ItemSortBy.SORT_NAME),
                                )
                            }
                        }
                    } else {
                        listOf(
                            async {
                                fetchPagedLibraryItems(
                                    userId = userId,
                                    label = "platformStudios(${spec.id})",
                                    studios = spec.exactStudioNames.toList(),
                                    sortBy = listOf(ItemSortBy.SORT_NAME),
                                )
                            }
                        )
                    }

                val (serverTags, hasTagsSnapshot) = tagsDeferred.await()
                val matchedTags =
                    when {
                        hasTagsSnapshot && serverTags.isEmpty() -> emptyList()
                        hasTagsSnapshot -> StreamingPlatformCatalog.matchTagNames(spec, serverTags)
                        else -> spec.tagNames
                    }
                val tagQueries =
                    matchedTags.chunked(25).map { chunk ->
                        async {
                            fetchPagedLibraryItems(
                                userId = userId,
                                label = "platformTags(${spec.id})",
                                tags = chunk,
                                sortBy = listOf(ItemSortBy.SORT_NAME),
                            )
                        }
                    }

                val matchedContainerIds =
                    (boxSetsDeferred.await().map { it.id } + viewsDeferred.await().map { it.id })
                        .distinct()
                val containerQueries =
                    matchedContainerIds.map { containerId ->
                        async {
                            fetchPagedLibraryItems(
                                userId = userId,
                                label = "platformContainer(${spec.id}:$containerId)",
                                parentId = containerId,
                                sortBy = listOf(ItemSortBy.SORT_NAME),
                            )
                        }
                    }

                val studioResults = studioQueries.awaitAll().flatten()
                val tagResults = tagQueries.awaitAll().flatten()
                val containerResults = containerQueries.awaitAll().flatten()
                val searchTermResults = searchTermDeferred.await()

                (studioResults + tagResults + containerResults + searchTermResults)
                    .distinctBy { it.id }
                    .sortedBy { it.name.lowercase(Locale.ROOT) }
            }
        }

    override suspend fun getQuickSearchItems(query: String, limit: Int): List<JellyxItem> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@withContext emptyList()
            jellyfinApi.libraryApi
                .getItems(
                    userId = userId,
                    searchTerm = trimmed,
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                    recursive = true,
                    fields = listOf(ItemFields.OVERVIEW, ItemFields.PROVIDER_IDS),
                    limit = limit,
                )
                .content
                .items
                .mapNotNull { it.toJellyxItem(this@JellyfinRepositoryImpl, database) }
        }

    override suspend fun getSearchItems(query: String): List<JellyxItem> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            val trimmed = query.trim()
            if (trimmed.isEmpty()) {
                return@withContext emptyList()
            }

            val matchedPlatform = StreamingPlatformCatalog.findByQuery(trimmed)
            if (matchedPlatform != null) {
                return@withContext coroutineScope {
                    val platformDeferred = async {
                        getItemsByStreamingPlatform(matchedPlatform.id)
                    }
                    val searchTermDeferred = async {
                        fetchPagedLibraryItems(
                            userId = userId,
                            label = "searchPlatformTerm(${matchedPlatform.id})",
                            searchTerm = query,
                        )
                    }
                    (platformDeferred.await() + searchTermDeferred.await()).distinctBy { it.id }
                }
            }

            coroutineScope {
                val bySearchTermDeferred = async {
                    fetchPagedLibraryItems(
                        userId = userId,
                        label = "searchTerm",
                        searchTerm = query,
                    )
                }

                val byCachedStudioDeferred = async {
                    val serverStudios = getCachedServerStudios(userId)
                    val matchedStudioIds =
                        serverStudios
                            .filter { (_, name) ->
                                name.equals(trimmed, ignoreCase = true) ||
                                    (trimmed.length >= 4 &&
                                        name.startsWith(trimmed, ignoreCase = true))
                            }
                            .map { (id, _) -> id }
                            .distinct()
                            .take(20)
                    if (matchedStudioIds.isEmpty()) {
                        emptyList()
                    } else {
                        matchedStudioIds
                            .chunked(25)
                            .map { chunk ->
                                async {
                                    fetchPagedLibraryItems(
                                        userId = userId,
                                        label = "searchStudioIds",
                                        studioIds = chunk,
                                    )
                                }
                            }
                            .awaitAll()
                            .flatten()
                    }
                }

                val byStudioDeferred = async {
                    fetchPagedLibraryItems(
                        userId = userId,
                        label = "searchStudios",
                        studios = listOf(trimmed),
                    )
                }

                (bySearchTermDeferred.await() +
                        byCachedStudioDeferred.await() +
                        byStudioDeferred.await())
                    .distinctBy { it.id }
            }
        }

    override suspend fun getSuggestions(): List<JellyxItem> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            jellyfinApi.suggestionApi
                .getSuggestions(
                    userId,
                    limit = 6,
                    type = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                )
                .content
                .items
                .mapNotNull { it.toJellyxItem(this@JellyfinRepositoryImpl, database) }
        }

    override suspend fun getSimilarItems(itemId: UUID, limit: Int): List<JellyxItem> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            val similar =
                runCatching {
                        jellyfinApi.libraryApi
                            .getSimilarItems(
                                itemId = itemId,
                                userId = userId,
                                limit = limit,
                            )
                            .content
                            .items
                            .mapNotNull { it.toJellyxItem(this@JellyfinRepositoryImpl, database) }
                    }
                    .getOrDefault(emptyList())

            if (similar.isNotEmpty()) {
                similar.take(limit)
            } else {
                runCatching { getSuggestions().filter { it.id != itemId }.take(limit) }
                    .getOrDefault(emptyList())
            }
        }

    override suspend fun getGenres(): List<String> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            runCatching {
                    jellyfinApi.genreApi
                        .getGenres(userId = userId)
                        .content
                        .items
                        .mapNotNull { it.name?.trim() }
                        .filter { it.isNotBlank() }
                        .distinct()
                        .sorted()
                }
                .getOrDefault(emptyList())
        }

    override suspend fun getItemsByGenre(genre: String): List<JellyxItem> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            runCatching {
                    jellyfinApi.libraryApi
                        .getItems(
                            userId = userId,
                            genres = listOf(genre),
                            includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
                            recursive = true,
                            sortBy = listOf(ItemSortBy.SORT_NAME),
                        )
                        .content
                        .items
                        .mapNotNull { it.toJellyxItem(this@JellyfinRepositoryImpl, database) }
                }
                .getOrDefault(emptyList())
        }

    override suspend fun getResumeItems(): List<JellyxItem> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            jellyfinApi.libraryApi
                .getResumeItems(
                    userId,
                    limit = 12,
                    includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.EPISODE),
                    fields = listOf(ItemFields.PROVIDER_IDS),
                )
                .content
                .items
                .mapNotNull { it.toJellyxItem(this@JellyfinRepositoryImpl, database) }
        }

    override suspend fun getLatestMedia(parentId: UUID): List<JellyxItem> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            jellyfinApi.libraryApi
                .getLatestMedia(
                    userId,
                    parentId = parentId,
                    limit = 16,
                    fields = listOf(ItemFields.PROVIDER_IDS),
                )
                .content
                .mapNotNull { it.toJellyxItem(this@JellyfinRepositoryImpl, database) }
        }

    override suspend fun getLatestReleases(
        parentId: UUID,
        collectionType: CollectionType,
        limit: Int,
    ): List<JellyxItem> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            val now = LocalDateTime.now()

            when (collectionType) {
                CollectionType.Movies -> {
                    val dtos =
                        jellyfinApi.libraryApi
                            .getItems(
                                userId = userId,
                                parentId = parentId,
                                includeItemTypes = listOf(BaseItemKind.MOVIE),
                                recursive = true,
                                sortBy =
                                    listOf(
                                        ItemSortBy.PREMIERE_DATE,
                                        ItemSortBy.PRODUCTION_YEAR,
                                        ItemSortBy.DATE_CREATED,
                                    ),
                                sortOrder = listOf(ItemSortOrder.DESCENDING),
                                maxPremiereDate = now.plusDays(14),
                                limit = (limit * 2).coerceAtLeast(32),
                                fields = listOf(ItemFields.PROVIDER_IDS),
                            )
                            .content
                            .items
                    val candidates = dtos.toReleaseCandidates()
                    LatestReleasesRanker.rankMovies(candidates, now = now, limit = limit)
                        .ifEmpty { getLatestMedia(parentId) }
                }
                CollectionType.TvShows -> {
                    val ranked = coroutineScope {
                        val seriesDeferred = async {
                            jellyfinApi.libraryApi
                                .getItems(
                                    userId = userId,
                                    parentId = parentId,
                                    includeItemTypes = listOf(BaseItemKind.SERIES),
                                    recursive = true,
                                    sortBy =
                                        listOf(
                                            ItemSortBy.PREMIERE_DATE,
                                            ItemSortBy.PRODUCTION_YEAR,
                                            ItemSortBy.DATE_CREATED,
                                        ),
                                    sortOrder = listOf(ItemSortOrder.DESCENDING),
                                    maxPremiereDate = now.plusDays(7),
                                    limit = (limit * 2).coerceAtLeast(32),
                                    fields = listOf(ItemFields.PROVIDER_IDS),
                                )
                                .content
                                .items
                        }
                        val episodesDeferred = async {
                            runCatching {
                                    jellyfinApi.libraryApi
                                        .getItems(
                                            userId = userId,
                                            parentId = parentId,
                                            includeItemTypes = listOf(BaseItemKind.EPISODE),
                                            recursive = true,
                                            sortBy =
                                                listOf(
                                                    ItemSortBy.PREMIERE_DATE,
                                                    ItemSortBy.DATE_CREATED,
                                                ),
                                            sortOrder = listOf(ItemSortOrder.DESCENDING),
                                            maxPremiereDate = now.plusDays(7),
                                            limit = 60,
                                        )
                                        .content
                                        .items
                                }
                                .getOrDefault(emptyList())
                        }

                        val seriesDtos = seriesDeferred.await()
                        val episodeDtos = episodesDeferred.await()

                        val latestEpisodeDateBySeriesId =
                            buildMap<UUID, LocalDateTime> {
                                for (ep in episodeDtos) {
                                    val seriesId = ep.seriesId ?: continue
                                    val premiereDate = ep.premiereDate ?: continue
                                    val existing = this[seriesId]
                                    if (existing == null || premiereDate.isAfter(existing)) {
                                        put(seriesId, premiereDate)
                                    }
                                }
                            }

                        val existingSeriesIds = seriesDtos.mapTo(HashSet()) { it.id }
                        val missingSeriesIds =
                            latestEpisodeDateBySeriesId.entries
                                .sortedByDescending { it.value }
                                .map { it.key }
                                .filter { it !in existingSeriesIds }
                                .take(limit)

                        val extraSeriesDtos =
                            if (missingSeriesIds.isNotEmpty()) {
                                runCatching {
                                        jellyfinApi.libraryApi
                                            .getItems(
                                                userId = userId,
                                                ids = missingSeriesIds,
                                                includeItemTypes = listOf(BaseItemKind.SERIES),
                                                fields = listOf(ItemFields.PROVIDER_IDS),
                                            )
                                            .content
                                            .items
                                    }
                                    .getOrDefault(emptyList())
                            } else {
                                emptyList()
                            }

                        val mergedSeriesDtos = (seriesDtos + extraSeriesDtos).distinctBy { it.id }
                        val candidates = mergedSeriesDtos.toReleaseCandidates()
                        LatestReleasesRanker.rankSeries(
                            candidates,
                            latestEpisodeDateBySeriesId,
                            now = now,
                            limit = limit,
                        )
                    }
                    ranked.ifEmpty { getLatestMedia(parentId) }
                }
                else -> getLatestMedia(parentId)
            }
        }

    private suspend fun List<BaseItemDto>.toReleaseCandidates():
        List<ReleaseCandidate<JellyxItem>> = mapNotNull { dto ->
        val item = dto.toJellyxItem(this@JellyfinRepositoryImpl, database) ?: return@mapNotNull null
        ReleaseCandidate(
            id = dto.id,
            item = item,
            premiereDate = dto.premiereDate,
            productionYear = dto.productionYear,
            communityRating = dto.communityRating,
            name = dto.name.orEmpty(),
        )
    }

    override suspend fun getSeasons(seriesId: UUID, offline: Boolean): List<JellyxSeason> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull()
            if (!offline) {
                try {
                    val activeUserId =
                        userId ?: throw IllegalStateException("No active Jellyfin user session")
                    jellyfinApi.showApi.getSeasons(seriesId, activeUserId).content.items.map {
                        it.toJellyxSeason(this@JellyfinRepositoryImpl)
                    }
                } catch (e: Exception) {
                    if (userId == null) throw e
                    val local = database.getSeasonsByShowId(seriesId)
                    if (local.isNotEmpty()) {
                        local.map { it.toJellyxSeason(database, userId) }
                    } else {
                        throw e
                    }
                }
            } else {
                val activeUserId = userId ?: return@withContext emptyList()
                database.getSeasonsByShowId(seriesId).map {
                    it.toJellyxSeason(database, activeUserId)
                }
            }
        }

    override suspend fun getNextUp(seriesId: UUID?): List<JellyxEpisode> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            try {
                jellyfinApi.showApi
                    .getNextUp(
                        userId,
                        limit = 24,
                        seriesId = seriesId,
                        enableResumable = false,
                    )
                    .content
                    .items
                    .mapNotNull { it.toJellyxEpisode(this@JellyfinRepositoryImpl, database) }
            } catch (_: Exception) {
                if (seriesId != null) {
                    database
                        .getEpisodesByShowId(seriesId)
                        .map { it.toJellyxEpisode(database, userId) }
                        .firstOrNull { !it.played }
                        ?.let { listOf(it) }
                        ?: emptyList()
                } else {
                    emptyList()
                }
            }
        }

    override suspend fun getEpisodes(
        seriesId: UUID,
        seasonId: UUID,
        fields: List<ItemFields>?,
        startItemId: UUID?,
        limit: Int?,
        offline: Boolean,
    ): List<JellyxEpisode> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull()
            if (!offline) {
                try {
                    val activeUserId =
                        userId ?: throw IllegalStateException("No active Jellyfin user session")
                    jellyfinApi.showApi
                        .getEpisodes(
                            seriesId,
                            activeUserId,
                            seasonId = seasonId,
                            fields = fields,
                            startItemId = startItemId,
                            limit = limit,
                        )
                        .content
                        .items
                        .mapNotNull { it.toJellyxEpisode(this@JellyfinRepositoryImpl, database) }
                } catch (e: Exception) {
                    if (userId == null) throw e
                    val local =
                        database.getEpisodesBySeasonId(seasonId).map {
                            it.toJellyxEpisode(database, userId)
                        }
                    if (local.isNotEmpty()) {
                        if (startItemId != null) local.dropWhile { it.id != startItemId } else local
                    } else {
                        throw e
                    }
                }
            } else {
                val activeUserId = userId ?: return@withContext emptyList()
                database.getEpisodesBySeasonId(seasonId).map {
                    it.toJellyxEpisode(database, activeUserId)
                }
            }
        }

    override suspend fun getMediaSources(itemId: UUID, includePath: Boolean): List<JellyxSource> =
        withContext(Dispatchers.IO) {
            val localSources = database.getSources(itemId).map { it.toJellyxSource(database) }
            val hasCompletedLocalSource = localSources.any(::isCompletedLocalSource)
            val remoteSources =
                try {
                    val userId = requireUserId()
                    val playbackInfo =
                        jellyfinApi.mediaInfoApi
                            .getPostedPlaybackInfo(
                                itemId,
                                PlaybackInfoDto(
                                    userId = userId,
                                    enableDirectPlay = true,
                                    enableDirectStream = true,
                                    enableTranscoding = includePath,
                                    allowVideoStreamCopy = true,
                                    allowAudioStreamCopy = true,
                                    autoOpenLiveStream = includePath,
                                    deviceProfile =
                                        DeviceProfile(
                                            name = "Direct play all",
                                            maxStaticBitrate = 1_000_000_000,
                                            maxStreamingBitrate = 1_000_000_000,
                                            codecProfiles = emptyList(),
                                            containerProfiles = emptyList(),
                                            directPlayProfiles =
                                                listOf(
                                                    DirectPlayProfile(
                                                        container = "mp4,mkv,webm,mov,avi,ts,m2ts,mpegts,hls,m3u8",
                                                        type = DlnaProfileType.VIDEO,
                                                    ),
                                                    DirectPlayProfile(
                                                        container = "mp3,aac,flac,ogg,wav,opus,m4a",
                                                        type = DlnaProfileType.AUDIO,
                                                    ),
                                                ),
                                            transcodingProfiles =
                                                if (includePath) {
                                                    listOf(
                                                        org.jellyfin.sdk.model.api.TranscodingProfile(
                                                            container = "ts",
                                                            type =
                                                                org.jellyfin.sdk.model.api.DlnaProfileType
                                                                    .VIDEO,
                                                            videoCodec = "h264,hevc",
                                                            audioCodec = "aac,mp3,ac3,eac3",
                                                            protocol =
                                                                org.jellyfin.sdk.model.api
                                                                    .MediaStreamProtocol.HLS,
                                                            estimateContentLength = false,
                                                            enableMpegtsM2TsMode = false,
                                                            transcodeSeekInfo =
                                                                org.jellyfin.sdk.model.api
                                                                    .TranscodeSeekInfo.AUTO,
                                                            copyTimestamps = true,
                                                            context =
                                                                org.jellyfin.sdk.model.api.EncodingContext
                                                                    .STREAMING,
                                                            enableSubtitlesInManifest = false,
                                                            minSegments = 1,
                                                            segmentLength = 3,
                                                            breakOnNonKeyFrames = true,
                                                            conditions = emptyList(),
                                                        )
                                                    )
                                                } else {
                                                    emptyList()
                                                },
                                            subtitleProfiles =
                                                listOf(
                                                    SubtitleProfile("srt", SubtitleDeliveryMethod.EXTERNAL),
                                                    SubtitleProfile("ass", SubtitleDeliveryMethod.EXTERNAL),
                                                    SubtitleProfile("ssa", SubtitleDeliveryMethod.EXTERNAL),
                                                ),
                                        ),
                                    maxStreamingBitrate = 1_000_000_000,
                                ),
                            )
                            .content
                    if (
                        !hasCompletedLocalSource &&
                            playbackInfo.errorCode != null &&
                            playbackInfo.mediaSources.isEmpty()
                    ) {
                        throw PlaybackBlockedException(
                            playbackInfo.errorCode!!.serialName,
                            "El servidor bloqueó la reproducción (${playbackInfo.errorCode!!.serialName}). Verifica el límite de pantallas autorizadas en tu cuenta.",
                        )
                    }
                    playbackInfo.mediaSources.map {
                        it.toJellyxSource(this@JellyfinRepositoryImpl, itemId, includePath)
                    }
                } catch (e: Exception) {
                    if (e is PlaybackBlockedException && !hasCompletedLocalSource) {
                        throw e
                    }
                    if (
                        e is InvalidStatusException &&
                            (e.status == 401 || e.status == 403) &&
                            !hasCompletedLocalSource
                    ) {
                        throw e
                    }
                    if (hasCompletedLocalSource) {
                        return@withContext localSources
                    }
                    throw e
                }
            remoteSources + localSources
        }

    override suspend fun closeLiveStream(liveStreamId: String) {
        withContext(Dispatchers.IO) {
            runCatching { jellyfinApi.mediaInfoApi.closeLiveStream(liveStreamId) }
                .onFailure { Timber.w(it, "Failed to close live stream %s", liveStreamId) }
        }
    }

    override suspend fun getStreamUrl(itemId: UUID, mediaSourceId: String): String =
        withContext(Dispatchers.IO) {
            try {
                jellyfinApi.videoApi.getVideoStreamUrl(
                    itemId,
                    static = true,
                    mediaSourceId = mediaSourceId,
                )
            } catch (e: Exception) {
                Timber.e(e)
                ""
            }
        }

    override suspend fun getLocalSegments(itemId: UUID): List<JellyxSegment> =
        segmentResolver.resolveLocalSegments(itemId)

    override suspend fun getSegments(itemId: UUID): List<JellyxSegment> =
        withContext(Dispatchers.IO) { segmentResolver.resolveSegments(itemId) }

    override suspend fun getTrickplayData(itemId: UUID, width: Int, index: Int): ByteArray? =
        withContext(Dispatchers.IO) {
            try {
                try {
                    val sources = File(context.filesDir, "trickplay/$itemId").listFiles()
                    if (sources != null) {
                        return@withContext File(sources.first(), index.toString()).readBytes()
                    }
                } catch (_: Exception) {}

                return@withContext jellyfinApi.trickPlayApi
                    .getTrickplayTileImage(itemId, width, index)
                    .content
            } catch (_: Exception) {
                return@withContext null
            }
        }

    override suspend fun postCapabilities() {
        Timber.d("Sending capabilities")
        withContext(Dispatchers.IO) {
            jellyfinApi.sessionApi.postCapabilities(
                playableMediaTypes = listOf(MediaType.VIDEO),
                supportedCommands =
                    listOf(
                        GeneralCommandType.VOLUME_UP,
                        GeneralCommandType.VOLUME_DOWN,
                        GeneralCommandType.TOGGLE_MUTE,
                        GeneralCommandType.SET_AUDIO_STREAM_INDEX,
                        GeneralCommandType.SET_SUBTITLE_STREAM_INDEX,
                        GeneralCommandType.MUTE,
                        GeneralCommandType.UNMUTE,
                        GeneralCommandType.SET_VOLUME,
                        GeneralCommandType.DISPLAY_MESSAGE,
                        GeneralCommandType.PLAY,
                        GeneralCommandType.PLAY_STATE,
                        GeneralCommandType.PLAY_NEXT,
                        GeneralCommandType.PLAY_MEDIA_SOURCE,
                    ),
                supportsMediaControl = true,
            )
        }
    }

    override suspend fun postPlaybackStart(itemId: UUID) {
        postPlaybackStart(
            itemId = itemId,
            playSessionId = null,
            mediaSourceId = null,
            liveStreamId = null,
        )
    }

    override suspend fun postPlaybackStart(
        itemId: UUID,
        playSessionId: String?,
        mediaSourceId: String?,
        liveStreamId: String?,
    ) {
        Timber.d("Sending start $itemId")
        withContext(Dispatchers.IO) {
            runCatching {
                jellyfinApi.sessionApi.reportPlaybackStart(
                    PlaybackStartInfo(
                        itemId = itemId,
                        canSeek = true,
                        isPaused = false,
                        isMuted = false,
                        playMethod = PlayMethod.DIRECT_PLAY,
                        repeatMode = RepeatMode.REPEAT_NONE,
                        playbackOrder = PlaybackOrder.DEFAULT,
                        playSessionId = playSessionId,
                        mediaSourceId = mediaSourceId,
                        liveStreamId = liveStreamId,
                    )
                )
            }
        }
    }

    override suspend fun postPlaybackStop(
        itemId: UUID,
        positionTicks: Long,
        playedPercentage: Int,
    ) {
        postPlaybackStop(
            itemId = itemId,
            positionTicks = positionTicks,
            playedPercentage = playedPercentage,
            playSessionId = null,
            mediaSourceId = null,
            liveStreamId = null,
        )
    }

    override suspend fun postPlaybackStop(
        itemId: UUID,
        positionTicks: Long,
        playedPercentage: Int,
        playSessionId: String?,
        mediaSourceId: String?,
        liveStreamId: String?,
    ) {
        Timber.d("Sending stop $itemId")
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext
            when {
                playedPercentage < 10 -> {
                    database.upsertPlaybackPositionTicks(itemId, userId, 0)
                    database.upsertPlayed(userId, itemId, false)
                }
                playedPercentage > 90 -> {
                    database.upsertPlaybackPositionTicks(itemId, userId, 0)
                    database.upsertPlayed(userId, itemId, true)
                    cacheEvictionBus?.requestEviction(itemId)
                }
                else -> {
                    database.upsertPlaybackPositionTicks(itemId, userId, positionTicks)
                    database.upsertPlayed(userId, itemId, false)
                }
            }
            try {
                jellyfinApi.sessionApi.reportPlaybackStopped(
                    PlaybackStopInfo(
                        itemId = itemId,
                        positionTicks = positionTicks,
                        failed = false,
                        playSessionId = playSessionId,
                        mediaSourceId = mediaSourceId,
                        liveStreamId = liveStreamId,
                    )
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                database.upsertUserDataToBeSynced(userId, itemId, true)
            }
        }
    }

    override suspend fun postPlaybackProgress(
        itemId: UUID,
        positionTicks: Long,
        isPaused: Boolean,
    ) {
        postPlaybackProgress(
            itemId = itemId,
            positionTicks = positionTicks,
            isPaused = isPaused,
            playSessionId = null,
            mediaSourceId = null,
            liveStreamId = null,
        )
    }

    override suspend fun postPlaybackProgress(
        itemId: UUID,
        positionTicks: Long,
        isPaused: Boolean,
        playSessionId: String?,
        mediaSourceId: String?,
        liveStreamId: String?,
    ) {
        Timber.d("Posting progress of $itemId, position: $positionTicks")
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext
            database.upsertPlaybackPositionTicks(itemId, userId, positionTicks)
            try {
                jellyfinApi.sessionApi.reportPlaybackProgress(
                    PlaybackProgressInfo(
                        itemId = itemId,
                        canSeek = true,
                        isPaused = isPaused,
                        isMuted = false,
                        playMethod = PlayMethod.DIRECT_PLAY,
                        repeatMode = RepeatMode.REPEAT_NONE,
                        playbackOrder = PlaybackOrder.DEFAULT,
                        positionTicks = positionTicks,
                        playSessionId = playSessionId,
                        mediaSourceId = mediaSourceId,
                        liveStreamId = liveStreamId,
                    )
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                database.upsertUserDataToBeSynced(userId, itemId, true)
            }
        }
    }

    override suspend fun markAsFavorite(itemId: UUID) {
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext
            database.upsertFavorite(userId, itemId, true)
            try {
                jellyfinApi.userDataApi.markFavoriteItem(itemId = itemId, userId = userId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                database.upsertUserDataToBeSynced(userId, itemId, true)
                throw e
            }
        }
    }

    override suspend fun unmarkAsFavorite(itemId: UUID) {
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext
            database.upsertFavorite(userId, itemId, false)
            try {
                jellyfinApi.userDataApi.unmarkFavoriteItem(itemId = itemId, userId = userId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                database.upsertUserDataToBeSynced(userId, itemId, true)
                throw e
            }
        }
    }

    override suspend fun markAsPlayed(itemId: UUID) {
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext
            database.upsertPlayed(userId, itemId, true)
            cacheEvictionBus?.requestEviction(itemId)
            try {
                jellyfinApi.userDataApi.markPlayedItem(itemId = itemId, userId = userId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                database.upsertUserDataToBeSynced(userId, itemId, true)
            }
        }
    }

    override suspend fun markAsUnplayed(itemId: UUID) {
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext
            database.upsertPlayed(userId, itemId, false)
            try {
                jellyfinApi.userDataApi.markUnplayedItem(itemId = itemId, userId = userId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                database.upsertUserDataToBeSynced(userId, itemId, true)
            }
        }
    }

    override fun getBaseUrl() = jellyfinApi.api.baseUrl.orEmpty()

    override fun getAccessToken(): String? = jellyfinApi.api.accessToken

    override suspend fun updateDeviceName(name: String) {
        withContext(Dispatchers.IO) {
            jellyfinApi.jellyfin.deviceInfo?.id?.let { id ->
                jellyfinApi.deviceApi.updateDeviceOptions(
                    id,
                    DeviceOptionsDto(0, customName = name),
                )
            }
        }
    }

    override suspend fun getUserConfiguration(): UserConfiguration? =
        withContext(Dispatchers.IO) { jellyfinApi.userApi.getCurrentUser().content.configuration }

    override suspend fun getDownloads(): List<JellyxItem> =
        withContext(Dispatchers.IO) {
            val serverId =
                appPreferences.getValue(appPreferences.currentServer)
                    ?: return@withContext emptyList()
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()

            suspend fun hasDownloadSource(itemId: UUID): Boolean {
                return database.getSources(itemId).any { source ->
                    source.path.endsWith(".download") ||
                        File(source.path).let { file -> file.exists() && file.length() > 0L }
                }
            }

            val items = mutableListOf<JellyxItem>()
            items.addAll(
                database
                    .getMoviesByServerId(serverId)
                    .filter { hasDownloadSource(it.id) }
                    .map { it.toJellyxMovie(database, userId) }
            )
            items.addAll(
                database
                    .getShowsByServerId(serverId)
                    .filter { show ->
                        database.getEpisodesByShowId(show.id).any { episode ->
                            hasDownloadSource(episode.id)
                        }
                    }
                    .map { it.toJellyxShow(database, userId) }
            )
            items
        }

    private fun isCompletedLocalSource(source: JellyxSource): Boolean =
        source.type == JellyxSourceType.LOCAL &&
            !source.path.endsWith(".download") &&
            source.size > 0L

    override suspend fun getLocalMediaSources(itemId: UUID): List<JellyxSource> =
        withContext(Dispatchers.IO) {
            database
                .getSources(itemId)
                .map { it.toJellyxSource(database) }
                .filter(::isCompletedLocalSource)
        }

    override suspend fun getLocalMovie(itemId: UUID): JellyxMovie? =
        withContext(Dispatchers.IO) {
            if (getLocalMediaSources(itemId).isEmpty()) return@withContext null
            val userId = resolveUserIdOrNull() ?: return@withContext null
            database.getMovieOrNull(itemId)?.toJellyxMovie(database, userId)
        }

    override suspend fun getLocalEpisode(itemId: UUID): JellyxEpisode? =
        withContext(Dispatchers.IO) {
            if (getLocalMediaSources(itemId).isEmpty()) return@withContext null
            val userId = resolveUserIdOrNull() ?: return@withContext null
            database.getEpisodeOrNull(itemId)?.toJellyxEpisode(database, userId)
        }

    override suspend fun getLocalSeasonEpisodes(seasonId: UUID): List<JellyxEpisode> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserIdOrNull() ?: return@withContext emptyList()
            database
                .getEpisodesBySeasonId(seasonId)
                .map { it.toJellyxEpisode(database, userId) }
                .filter { episode -> episode.sources.any(::isCompletedLocalSource) }
        }

    override suspend fun getLiveTvChannels(): List<JellyxChannel> =
        fetchLiveTvChannels(limit = null)

    override suspend fun getLiveTvChannelsPreview(limit: Int): List<JellyxChannel> =
        fetchLiveTvChannels(limit = limit)

    private suspend fun fetchLiveTvChannels(limit: Int?): List<JellyxChannel> =
        withContext(Dispatchers.IO) {
            val rawChannels =
                jellyfinApi.liveTvApi
                    .getLiveTvChannels(
                        userId = jellyfinApi.userId,
                        addCurrentProgram = true,
                        enableUserData = true,
                        enableImages = true,
                        limit = limit,
                        fields = listOf(ItemFields.TAGS, ItemFields.GENRES, ItemFields.OVERVIEW),
                    )
                    .content
                    .items

            val now = LocalDateTime.now()
            val channelIds = rawChannels.map { it.id }
            val programsByChannel =
                if (channelIds.isEmpty()) {
                    emptyMap()
                } else {
                    channelIds
                        .chunked(40)
                        .flatMap { chunk ->
                            runCatching {
                                    jellyfinApi.liveTvApi
                                        .getLiveTvPrograms(
                                            channelIds = chunk,
                                            userId = jellyfinApi.userId,
                                            hasAired = false,
                                            minEndDate = now,
                                            maxStartDate = now.plusHours(12),
                                            enableImages = false,
                                            enableUserData = false,
                                            fields = listOf(ItemFields.OVERVIEW),
                                        )
                                        .content
                                        .items
                                        .map { it.toJellyxProgram() }
                                        .mapNotNull { prog -> prog.channelId?.let { it to prog } }
                                }
                                .getOrDefault(emptyList())
                        }
                        .groupBy({ it.first }, { it.second })
                }

            rawChannels
                .map { dto ->
                    mapChannelDto(
                        dto = dto,
                        channelPrograms = programsByChannel[dto.id].orEmpty(),
                        now = now,
                    )
                }
                .sortedWith(
                    compareByDescending<JellyxChannel> { it.favorite }
                        .thenBy { it.channelNumber?.toDoubleOrNull() ?: Double.MAX_VALUE }
                        .thenBy { it.displayName.lowercase() }
                )
        }

    override suspend fun getLiveTvChannel(channelId: UUID): JellyxChannel =
        withContext(Dispatchers.IO) {
            val dto =
                jellyfinApi.liveTvApi
                    .getChannel(channelId = channelId, userId = jellyfinApi.userId)
                    .content
            val now = LocalDateTime.now()
            val channelPrograms =
                runCatching {
                        jellyfinApi.liveTvApi
                            .getLiveTvPrograms(
                                channelIds = listOf(channelId),
                                userId = jellyfinApi.userId,
                                hasAired = false,
                                minEndDate = now,
                                maxStartDate = now.plusHours(12),
                                limit = 6,
                                enableImages = false,
                                enableUserData = false,
                                fields = listOf(ItemFields.OVERVIEW),
                            )
                            .content
                            .items
                            .map { it.toJellyxProgram() }
                    }
                    .getOrDefault(emptyList())
            mapChannelDto(dto = dto, channelPrograms = channelPrograms, now = now)
        }

    private suspend fun mapChannelDto(
        dto: BaseItemDto,
        channelPrograms: List<JellyxProgram>,
        now: LocalDateTime,
    ): JellyxChannel {
        val (currentProg, nextProg) =
            resolveChannelPrograms(
                dtoCurrentProgram = dto.currentProgram?.toJellyxProgram(),
                channelPrograms = channelPrograms,
                now = now,
            )
        val mapped = dto.toJellyxChannel(this@JellyfinRepositoryImpl, nextProg)
        return if (mapped.currentProgram == null && currentProg != null) {
            mapped.copy(currentProgram = currentProg)
        } else {
            mapped
        }
    }

    private fun resolveChannelPrograms(
        dtoCurrentProgram: JellyxProgram?,
        channelPrograms: List<JellyxProgram>,
        now: LocalDateTime,
    ): Pair<JellyxProgram?, JellyxProgram?> {
        val sortedPrograms = channelPrograms.sortedBy { it.startDate ?: LocalDateTime.MIN }
        val currentProg =
            dtoCurrentProgram
                ?: sortedPrograms.firstOrNull { prog ->
                    val s = prog.startDate
                    val e = prog.endDate
                    s != null && e != null && !now.isBefore(s) && now.isBefore(e)
                }
        val nextProg =
            sortedPrograms.firstOrNull { prog ->
                val s = prog.startDate
                val currentEnd = currentProg?.endDate
                prog.id != currentProg?.id &&
                    s != null &&
                    (if (currentEnd != null) !s.isBefore(currentEnd.minusMinutes(1))
                    else s.isAfter(now))
            }
        return currentProg to nextProg
    }

    override suspend fun getSyncPlayGroups(): List<SyncPlayGroupInfo> =
        withContext(Dispatchers.IO) {
            runCatching {
                    jellyfinApi.syncPlayApi.syncPlayGetGroups().content.map { group ->
                        SyncPlayGroupInfo(
                            groupId = group.groupId,
                            groupName = group.groupName,
                            participants = group.participants,
                        )
                    }
                }
                .getOrDefault(emptyList())
        }

    override suspend fun createSyncPlayGroup(groupName: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                    jellyfinApi.syncPlayApi.syncPlayCreateGroup(
                        NewGroupRequestDto(groupName = groupName)
                    )
                    true
                }
                .getOrDefault(false)
        }

    override suspend fun joinSyncPlayGroup(groupId: UUID): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                    jellyfinApi.syncPlayApi.syncPlayJoinGroup(
                        JoinGroupRequestDto(groupId = groupId)
                    )
                    true
                }
                .getOrDefault(false)
        }

    override suspend fun leaveSyncPlayGroup(): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                    jellyfinApi.syncPlayApi.syncPlayLeaveGroup()
                    true
                }
                .getOrDefault(false)
        }

    override suspend fun sendSyncPlayPause() {
        withContext(Dispatchers.IO) {
            runCatching { jellyfinApi.syncPlayApi.syncPlayPause() }
        }
    }

    override suspend fun sendSyncPlayUnpause() {
        withContext(Dispatchers.IO) {
            runCatching { jellyfinApi.syncPlayApi.syncPlayUnpause() }
        }
    }

    override suspend fun sendSyncPlaySeek(positionMs: Long) {
        withContext(Dispatchers.IO) {
            runCatching {
                jellyfinApi.syncPlayApi.syncPlaySeek(
                    SeekRequestDto(positionTicks = positionMs.coerceAtLeast(0L) * 10_000L)
                )
            }
        }
    }

    override fun getUserId(): UUID {
        return jellyfinApi.userId
            ?: throw IllegalStateException("No active Jellyfin user session")
    }

    companion object {
        private const val STUDIOS_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val STUDIOS_PAGE_SIZE = 500
        private const val MAX_STUDIO_PAGES = 40
        private const val ITEMS_PAGE_SIZE = 250
        private const val MAX_ITEM_PAGES = 100
    }
}
