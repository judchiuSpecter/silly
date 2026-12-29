package dev.photohub.shared.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.photohub.shared.data.PhotoEditController
import dev.photohub.shared.model.PhotoEditOptions
import kotlin.math.roundToInt

/**
 * Edit options for one or more still images.
 *
 * The preview is deliberately an estimate: it renders the same JPEG the Edit
 * action will write, but for a batch it describes the first photo only. Both
 * paths overwrite the source copy, so the dialog says so plainly.
 */
@Composable
fun EditPhotoDialog(
    count: Int,
    state: PhotoEditController.State,
    onDismiss: () -> Unit,
    onOptionsChange: (PhotoEditOptions) -> Unit,
    onApply: (PhotoEditOptions) -> Unit,
) {
    var convertToJpg by remember { mutableStateOf(false) }
    var reduceSize by remember { mutableStateOf(false) }
    var percent by remember { mutableStateOf(90f) }
    var rotate by remember { mutableStateOf(0) }
    val options = PhotoEditOptions(
        convertToJpg = convertToJpg,
        reduceSize = reduceSize,
        percent = percent.roundToInt().coerceIn(0, 100),
        rotate = rotate,
    )

    LaunchedEffect(options) { onOptionsChange(options) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (count == 1) "Edit photo" else "Edit $count photos")
        },
        text = {
            Column {
                Text(
                    "Edits overwrite the originals to save space. The capture date is kept.",
                    style = MaterialTheme.typography.bodyMedium,
                )

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = convertToJpg,
                        onCheckedChange = { convertToJpg = it },
                    )
                    Text("Convert to JPG", style = MaterialTheme.typography.bodyMedium)
                }
                Text(
                    "HEIC, PNG and BMP photos are always written as JPG when edited.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 44.dp),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = reduceSize,
                        onCheckedChange = { reduceSize = it },
                    )
                    Text("Reduce image size", style = MaterialTheme.typography.bodyMedium)
                }

                Text(
                    if (options.reduceSize) "Keep ${options.percent}% of each edge" else "Original dimensions",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (options.reduceSize) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Slider(
                    value = percent,
                    onValueChange = { percent = it },
                    valueRange = 0f..100f,
                    steps = 99,
                    enabled = reduceSize,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                )
                Text(
                    "100% keeps the original size; 0% makes the longest edge 1px.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Rotate", style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(
                        onClick = { rotate -= 1 },
                        modifier = Modifier.padding(start = 12.dp),
                    ) { Text("⟲ Left") }
                    OutlinedButton(
                        onClick = { rotate += 1 },
                        modifier = Modifier.padding(start = 8.dp),
                    ) { Text("⟳ Right") }
                }
                if (options.rotateQuarterTurns != 0) {
                    Text(
                        "${options.rotateQuarterTurns * 90}° clockwise",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                val current = state.estimate?.takeIf { state.estimateOptions == options }
                Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    when {
                        state.estimating -> {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(
                                "Estimating new size…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        current != null -> {
                            val change = if (current.estimatedBytes <= current.originalBytes) {
                                "save ${formatBytes(current.originalBytes - current.estimatedBytes)}"
                            } else {
                                "add ${formatBytes(current.estimatedBytes - current.originalBytes)}"
                            }
                            Text(
                                "Estimated size: ${formatBytes(current.estimatedBytes)} " +
                                    "($change from ${formatBytes(current.originalBytes)})",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            val size = if (current.outputWidth != null && current.outputHeight != null) {
                                "${current.outputWidth} × ${current.outputHeight}"
                            } else {
                                "unknown dimensions"
                            }
                            Text(
                                if (count == 1) "Output: $size" else "First photo: $size",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        state.estimateError != null -> Text(
                            "Estimate unavailable: ${state.estimateError}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onApply(options) },
                enabled = options.hasChanges && !state.running,
            ) { Text("Edit") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
