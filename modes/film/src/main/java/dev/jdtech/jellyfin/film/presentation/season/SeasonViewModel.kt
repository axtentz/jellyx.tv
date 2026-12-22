package dev.jdtech.jellyfin.film.presentation.season

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.models.isDownloaded
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.utils.Downloader
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.ItemFields

@HiltViewModel
class SeasonViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
    private val downloader: Downloader,
) : ViewModel() {
    private val _state = MutableStateFlow(SeasonState())
    val state = _state.asStateFlow()

    lateinit var seasonId: UUID

    fun loadSeason(seasonId: UUID) {
        this.seasonId = seasonId
        viewModelScope.launch {
            try {
                runCatching { downloader.reconcileCompletedDownloads() }
                val season = repository.getSeason(seasonId)
                val episodes =
                    repository.getEpisodes(
                        seriesId = season.seriesId,
                        seasonId = seasonId,
                        fields = listOf(ItemFields.OVERVIEW),
                    )
                val downloadedCount = episodes.count { it.isDownloaded() }
                _state.update { current ->
                    current.copy(
                        season = season,
                        episodes = episodes,
                        downloadedCount = downloadedCount,
                        showOnlyDownloaded =
                            if (downloadedCount == 0) false else current.showOnlyDownloaded,
                    )
                }
            } catch (e: Exception) {
                _state.emit(_state.value.copy(error = e))
            }
        }
    }

    fun toggleDownloadedFilter(onlyDownloaded: Boolean) {
        _state.update { it.copy(showOnlyDownloaded = onlyDownloaded) }
    }

    fun onAction(action: SeasonAction) {
        when (action) {
            is SeasonAction.MarkAsPlayed -> {
                viewModelScope.launch {
                    repository.markAsPlayed(seasonId)
                    loadSeason(seasonId)
                }
            }
            is SeasonAction.UnmarkAsPlayed -> {
                viewModelScope.launch {
                    repository.markAsUnplayed(seasonId)
                    loadSeason(seasonId)
                }
            }
            is SeasonAction.MarkAsFavorite -> {
                val previousFavorite = _state.value.season?.favorite ?: false
                _state.update { it.copy(season = it.season?.copy(favorite = true)) }
                viewModelScope.launch {
                    runCatching { repository.markAsFavorite(seasonId) }
                        .onSuccess { loadSeason(seasonId) }
                        .onFailure { e ->
                            if (e is CancellationException) throw e
                            _state.update {
                                it.copy(season = it.season?.copy(favorite = previousFavorite))
                            }
                        }
                }
            }
            is SeasonAction.UnmarkAsFavorite -> {
                val previousFavorite = _state.value.season?.favorite ?: true
                _state.update { it.copy(season = it.season?.copy(favorite = false)) }
                viewModelScope.launch {
                    runCatching { repository.unmarkAsFavorite(seasonId) }
                        .onSuccess { loadSeason(seasonId) }
                        .onFailure { e ->
                            if (e is CancellationException) throw e
                            _state.update {
                                it.copy(season = it.season?.copy(favorite = previousFavorite))
                            }
                        }
                }
            }
            else -> Unit
        }
    }
}
