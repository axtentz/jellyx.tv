package dev.jdtech.jellyfin.presentation.film

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.tooling.preview.Preview
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.core.presentation.components.JellyxLoadingLogo
import dev.jdtech.jellyfin.core.presentation.dummy.dummyMovies
import dev.jdtech.jellyfin.film.presentation.collection.CollectionAction
import dev.jdtech.jellyfin.film.presentation.collection.CollectionState
import dev.jdtech.jellyfin.film.presentation.collection.CollectionViewModel
import dev.jdtech.jellyfin.models.CollectionSection
import dev.jdtech.jellyfin.models.JellyxEpisode
import dev.jdtech.jellyfin.models.JellyxMovie
import dev.jdtech.jellyfin.models.JellyxShow
import dev.jdtech.jellyfin.models.UiText
import dev.jdtech.jellyfin.presentation.theme.JellyxTheme
import dev.jdtech.jellyfin.presentation.theme.spacings
import dev.jdtech.jellyfin.ui.components.Direction
import dev.jdtech.jellyfin.ui.components.ItemCard
import java.util.UUID
import org.jellyfin.sdk.model.api.BaseItemKind

@Composable
fun CollectionScreen(
    collectionId: UUID,
    collectionName: String,
    navigateToMovie: (itemId: UUID) -> Unit,
    navigateToShow: (itemId: UUID) -> Unit,
    navigateToPlayer: (itemId: UUID, itemKind: BaseItemKind) -> Unit,
    viewModel: CollectionViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(collectionId) { viewModel.loadItems(collectionId) }

    CollectionScreenLayout(
        collectionName = collectionName,
        state = state,
        onAction = { action ->
            when (action) {
                is CollectionAction.OnItemClick -> {
                    when (action.item) {
                        is JellyxMovie -> navigateToMovie(action.item.id)
                        is JellyxShow -> navigateToShow(action.item.id)
                        is JellyxEpisode ->
                            navigateToPlayer(action.item.id, BaseItemKind.EPISODE)
                        else -> Unit
                    }
                }
                else -> Unit
            }
        },
    )
}

@Composable
private fun CollectionScreenLayout(
    collectionName: String,
    state: CollectionState,
    onAction: (CollectionAction) -> Unit,
) {
    val focusRequester = remember { FocusRequester() }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(5),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.default),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.default),
            contentPadding =
                PaddingValues(
                    horizontal = MaterialTheme.spacings.default * 2,
                    vertical = MaterialTheme.spacings.large,
                ),
            modifier = Modifier.fillMaxSize().focusRequester(focusRequester),
        ) {
            item(span = { GridItemSpan(this.maxLineSpan) }, key = "collection_title") {
                Text(text = collectionName, style = MaterialTheme.typography.displayMedium)
            }
            state.sections.forEach { section ->
                item(
                    span = { GridItemSpan(this.maxLineSpan) },
                    key = "section_header_${section.id}",
                ) {
                    Text(
                        text = section.name.asString(),
                        style = MaterialTheme.typography.headlineMedium,
                        modifier = Modifier.padding(top = MaterialTheme.spacings.medium),
                    )
                }
                items(items = section.items, key = { it.id }) { item ->
                    ItemCard(
                        item = item,
                        direction =
                            if (item is JellyxEpisode) Direction.HORIZONTAL else Direction.VERTICAL,
                        onClick = { onAction(CollectionAction.OnItemClick(item)) },
                        modifier = Modifier.animateItem(),
                    )
                }
            }
        }
        if (state.isLoading && state.sections.isEmpty()) {
            JellyxLoadingLogo(modifier = Modifier.align(Alignment.Center))
        }
    }

    LaunchedEffect(state.sections.isNotEmpty()) {
        if (state.sections.isNotEmpty()) {
            runCatching { focusRequester.requestFocus() }
        }
    }
}

@Preview(device = "id:tv_1080p")
@Composable
private fun CollectionScreenLayoutPreview() {
    JellyxTheme {
        CollectionScreenLayout(
            collectionName = "Marvel",
            state =
                CollectionState(
                    sections =
                        listOf(
                            CollectionSection(
                                id = 0,
                                name = UiText.StringResource(CoreR.string.movies_label),
                                items = dummyMovies,
                            )
                        )
                ),
            onAction = {},
        )
    }
}
