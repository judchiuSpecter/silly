package dev.photohub.shared.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.photohub.shared.data.PhotoActionsController
import dev.photohub.shared.db.MediaItem
import kotlinx.coroutines.delay
import kotlin.time.Clock

/**
 * Settings > Trash: everything soft-deleted and not yet purged, newest-trashed
 * first. Items drop off here on their own once the daily sweep purges them —
 * there is no "empty trash" button, only Restore (undo) and Delete Forever
 * (skip the wait).
 */
@Composable
fun TrashScreen(
    items: List<MediaItem>,
    busy: Boolean,
    onRestore: (MediaItem) -> Unit,
    onDeleteForever: (MediaItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    // The countdown text is derived from wall-clock time, not app state, so it
    // has to tick on its own rather than wait for the next recomposition.
    var now by remember { mutableStateOf(Clock.System.now().toEpochMilliseconds()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000)
            now = Clock.System.now().toEpochMilliseconds()
        }
    }

    var pendingForever by remember { mutableStateOf<MediaItem?>(null) }

    Column(modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Trash", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Deleted items stay here for 24 hours so they can be undone, then are " +
                "removed for good automatically.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (items.isEmpty()) {
            Text(
                "Trash is empty.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(items, key = { it.id }) { item ->
                    TrashRow(
                        item = item,
                        now = now,
                        busy = busy,
                        onRestore = { onRestore(item) },
                        onDeleteForever = { pendingForever = item },
                    )
                }
            }
        }
    }

    pendingForever?.let { item ->
        AlertDialog(
            onDismissRequest = { pendingForever = null },
            title = { Text("Delete forever?") },
            text = {
                Text("${item.displayName} will be removed from ${item.sourceId} immediately. This cannot be undone.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingForever = null
                        onDeleteForever(item)
                    },
                ) { Text("Delete forever") }
            },
            dismissButton = {
                TextButton(onClick = { pendingForever = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun TrashRow(
    item: MediaItem,
    now: Long,
    busy: Boolean,
    onRestore: () -> Unit,
    onDeleteForever: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(4.dp),
                modifier = Modifier.size(56.dp),
            ) {
                val model = item.imageModel
                if (model != null) {
                    AsyncImage(
                        model = model,
                        contentDescription = item.displayName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(Modifier.fillMaxSize())
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    item.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    timeLeftLabel(item.trashedAt, now),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(onClick = onRestore, enabled = !busy) { Text("Restore") }
            TextButton(onClick = onDeleteForever, enabled = !busy) { Text("Delete forever") }
        }
    }
}

/** "23h left", "12m left", or "purging soon" once the window has run out. */
private fun timeLeftLabel(trashedAt: Long?, now: Long): String {
    if (trashedAt == null) return ""
    val remaining = trashedAt + PhotoActionsController.TRASH_RETENTION_MS - now
    if (remaining <= 0) return "Purging soon"
    val hours = remaining / 3_600_000L
    val minutes = (remaining / 60_000L) % 60L
    return if (hours > 0) "${hours}h left" else "${minutes}m left"
}
