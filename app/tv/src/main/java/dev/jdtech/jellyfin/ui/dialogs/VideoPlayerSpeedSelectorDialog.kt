package dev.jdtech.jellyfin.ui.dialogs

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ClickableSurfaceScale
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.RadioButton
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import dev.jdtech.jellyfin.presentation.theme.spacings
import kotlin.math.abs

val PLAYBACK_SPEED_OPTIONS: List<Float> = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

fun formatPlaybackSpeedLabel(speed: Float): String {
    val trimmed =
        speed.toString().trimEnd('0').trimEnd('.')
    return "${trimmed}x"
}

@Composable
fun VideoPlayerSpeedSelectorDialog(
    currentSpeed: Float,
    onSpeedSelected: (Float) -> Unit,
    speeds: List<Float> = PLAYBACK_SPEED_OPTIONS,
) {
    val selectedFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        runCatching { selectedFocusRequester.requestFocus() }
    }

    Surface(shape = RoundedCornerShape(12.dp)) {
        Column(
            modifier = Modifier.width(300.dp).padding(MaterialTheme.spacings.medium)
        ) {
            Text(
                text = "Velocidad de reproducción",
                style = MaterialTheme.typography.headlineSmall,
            )
            Spacer(modifier = Modifier.height(MaterialTheme.spacings.medium))
            LazyColumn(
                verticalArrangement =
                    Arrangement.spacedBy(
                        MaterialTheme.spacings.medium - MaterialTheme.spacings.extraSmall
                    ),
                contentPadding = PaddingValues(vertical = MaterialTheme.spacings.extraSmall),
            ) {
                items(speeds, key = { it }) { speed ->
                    val isSelected = abs(currentSpeed - speed) < 0.01f
                    val itemModifier =
                        if (isSelected) {
                            Modifier.fillMaxWidth().focusRequester(selectedFocusRequester)
                        } else {
                            Modifier.fillMaxWidth()
                        }
                    Surface(
                        onClick = { onSpeedSelected(speed) },
                        shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(4.dp)),
                        colors =
                            ClickableSurfaceDefaults.colors(
                                containerColor = Color.Transparent,
                                contentColor = MaterialTheme.colorScheme.onSurface,
                                focusedContainerColor =
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                                focusedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            ),
                        border =
                            ClickableSurfaceDefaults.border(
                                focusedBorder =
                                    Border(
                                        BorderStroke(4.dp, MaterialTheme.colorScheme.primary),
                                        shape = RoundedCornerShape(10.dp),
                                    )
                            ),
                        scale = ClickableSurfaceScale.None,
                        modifier = itemModifier,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(MaterialTheme.spacings.extraSmall),
                        ) {
                            RadioButton(selected = isSelected, onClick = null, enabled = true)
                            Spacer(modifier = Modifier.width(MaterialTheme.spacings.medium))
                            Text(
                                text =
                                    if (abs(speed - 1f) < 0.01f) {
                                        "1x (Normal)"
                                    } else {
                                        formatPlaybackSpeedLabel(speed)
                                    },
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                }
            }
        }
    }
}
