package dev.photohub.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.photohub.shared.db.MediaItem
import dev.photohub.shared.model.SourceType

/**
 * A single square cell in the timeline grid.
 *
 * Loads the item's thumbnail through Coil when one is available ([imageModel]),
 * and falls back to a labelled placeholder for items that are indexed but not
 * yet cached — which keeps the grid stable while a sync is still filling in.
 *
 * The top-left checkbox appears on desktop hover, and stays visible once the
 * user has entered multiselect mode (the only way to select on touch devices).
 * Info lives in the fullscreen viewer, not on the tiles.
 *
 * The top-right corner carries two tiny badges, stacked so they never collide
 * with the checkbox (top-left) or the video marker (bottom-right): a colored
 * letter for which source this copy lives on ([sourceType], nothing for
 * local), and a small dot once that photo also has a copy on some cloud
 * source ([synced]).
 */
@Composable
fun MediaCell(
    item: MediaItem,
    modifier: Modifier = Modifier,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onToggleSelection: () -> Unit = {},
    onEnsureThumbnail: suspend (MediaItem) -> Unit = {},
    sourceType: SourceType? = null,
    synced: Boolean = false,
) {
    val hoverInteraction = remember { MutableInteractionSource() }
    val hovered by hoverInteraction.collectIsHoveredAsState()
    val model = item.imageModel
    val showCheckbox = selectionMode || hovered

    Surface(
        tonalElevation = 1.dp,
        modifier = modifier
            .aspectRatio(1f)
            .hoverable(hoverInteraction),
    ) {
        Box(Modifier.fillMaxSize()) {
            if (model == null) {
                Placeholder(item)
                // A remote row with no cached pixels is not lost: ask the owner
                // source for just this thumbnail while the cell is on screen.
                LaunchedEffect(item.id) { onEnsureThumbnail(item) }
            } else {
                AsyncImage(
                    model = model,
                    contentDescription = item.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            if (showCheckbox) {
                Checkbox(
                    checked = selected,
                    onCheckedChange = { onToggleSelection() },
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(2.dp)
                        .size(24.dp),
                )
            }

            if (item.isVideoItem) {
                // Mark videos so a still frame is not mistaken for a photo.
                Text(
                    text = "▶",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp),
                )
            }

            val badgeLetter = sourceType?.badgeLetter()
            if (badgeLetter != null || synced) {
                Column(
                    modifier = Modifier.align(Alignment.TopEnd).padding(2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (badgeLetter != null) {
                        Box(
                            modifier = Modifier
                                .size(16.dp)
                                .background(sourceType.badgeColor(), CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = badgeLetter,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                            )
                        }
                    }
                    if (synced) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(Color(0xFF2E7D32), CircleShape),
                        )
                    }
                }
            }

            // Only selected tiles get a size badge, so the grid stays calm until
            // the user is actually choosing things to act on.
            if (selected) {
                Text(
                    text = formatBytes(item.sizeBytes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(4.dp)
                        .background(
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f),
                            RoundedCornerShape(4.dp),
                        )
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }
        }
    }
}

/** Single-letter badge for a tile's source, or null for local (no badge). */
private fun SourceType.badgeLetter(): String? = when (this) {
    SourceType.MEGA -> "M"
    SourceType.GOOGLE_DRIVE -> "G"
    SourceType.ONEDRIVE -> "O"
    SourceType.LOCAL, SourceType.TAKEOUT, SourceType.NAS_ARCHIVE -> null
}

private fun SourceType.badgeColor(): Color = when (this) {
    SourceType.MEGA -> Color(0xFFD32F2F)
    SourceType.GOOGLE_DRIVE -> Color(0xFF1976D2)
    SourceType.ONEDRIVE -> Color(0xFF0078D4)
    SourceType.LOCAL, SourceType.TAKEOUT, SourceType.NAS_ARCHIVE -> Color.Gray
}

@Composable
private fun Placeholder(item: MediaItem) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomStart) {
        Text(
            text = item.displayName,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(4.dp),
        )
    }
}
