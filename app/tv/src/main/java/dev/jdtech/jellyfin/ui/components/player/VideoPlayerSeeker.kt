package dev.jdtech.jellyfin.ui.components.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButton
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.presentation.theme.JellyxTheme
import dev.jdtech.jellyfin.presentation.theme.spacings
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

@Composable
fun VideoPlayerSeeker(
    focusRequester: FocusRequester,
    state: VideoPlayerState,
    isPlaying: Boolean,
    onPlayPauseToggle: (Boolean) -> Unit,
    onSeek: (Float) -> Unit,
    contentProgress: Duration,
    contentDuration: Duration,
    isSeekable: Boolean = true,
    chapters: List<PlayerChapter> = emptyList(),
) {
    val durationMs = contentDuration.inWholeMilliseconds.coerceAtLeast(0L)
    val canSeek = isSeekable && durationMs > 0L
    val safeDuration = durationMs.milliseconds
    val safeProgress =
        if (durationMs > 0L) {
            (contentProgress / contentDuration).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }
    var scrubPreviewProgress by remember { mutableStateOf<Float?>(null) }

    val previewProgress = scrubPreviewProgress
    val displayedProgress =
        if (previewProgress != null && durationMs > 0L) {
            (durationMs * previewProgress.coerceIn(0f, 1f)).toLong().milliseconds
        } else {
            contentProgress.coerceAtLeast(Duration.ZERO)
        }

    val contentProgressString = displayedProgress.toComponents { h, m, s, _ ->
        if (h > 0) {
            "$h:${m.padStartWith0()}:${s.padStartWith0()}"
        } else {
            "${m.padStartWith0()}:${s.padStartWith0()}"
        }
    }
    val contentDurationString = safeDuration.toComponents { h, m, s, _ ->
        if (h > 0) {
            "$h:${m.padStartWith0()}:${s.padStartWith0()}"
        } else {
            "${m.padStartWith0()}:${s.padStartWith0()}"
        }
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(
            onClick = { onPlayPauseToggle(!isPlaying) },
            modifier = Modifier.focusRequester(focusRequester),
        ) {
            if (!isPlaying) {
                Icon(
                    painter = painterResource(id = CoreR.drawable.ic_play),
                    contentDescription = null,
                )
            } else {
                Icon(
                    painter = painterResource(id = CoreR.drawable.ic_pause),
                    contentDescription = null,
                )
            }
        }
        Spacer(modifier = Modifier.width(MaterialTheme.spacings.medium))
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = contentProgressString,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White,
                )
                Text(
                    text = contentDurationString,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White,
                )
            }
            Spacer(modifier = Modifier.height(MaterialTheme.spacings.small))
            VideoPlayerSeekBar(
                progress = safeProgress,
                onSeek = { fraction ->
                    if (canSeek) {
                        onSeek(fraction)
                    }
                },
                state = state,
                durationMs = durationMs,
                isSeekable = canSeek,
                chapters = chapters,
                onPlayPauseToggle = { onPlayPauseToggle(!isPlaying) },
                onScrubbingChanged = { isScrubbing, preview ->
                    scrubPreviewProgress = if (isScrubbing) preview else null
                },
            )
        }
    }
}

@Preview
@Composable
private fun VideoPlayerSeekerPreview() {
    JellyxTheme {
        VideoPlayerSeeker(
            focusRequester = FocusRequester(),
            state = rememberVideoPlayerState(),
            isPlaying = false,
            onPlayPauseToggle = {},
            onSeek = {},
            contentProgress = Duration.parse("7m 51s"),
            contentDuration = Duration.parse("23m 40s"),
        )
    }
}

private fun Number.padStartWith0() = this.toString().padStart(2, '0')
