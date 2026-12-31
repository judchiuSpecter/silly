package dev.photohub.shared.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import java.io.File
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

/**
 * Desktop has no SAF; a native `JFileChooser` save dialog is the closest
 * equivalent and, like SAF, leaves the choice of location (and therefore
 * uninstall-survival) entirely to the user.
 */
@Composable
actual fun rememberExportFileLauncher(
    suggestedName: String,
    mimeType: String,
    content: () -> String,
    onResult: (Result<Unit>) -> Unit,
): () -> Unit {
    val currentContent by rememberUpdatedState(content)
    val currentOnResult by rememberUpdatedState(onResult)
    return {
        val chooser = JFileChooser().apply {
            dialogTitle = "Export sources"
            selectedFile = File(suggestedName)
            fileFilter = FileNameExtensionFilter("JSON", "json")
        }
        if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
            val result = runCatching {
                chooser.selectedFile.writeText(currentContent(), Charsets.UTF_8)
            }
            currentOnResult(result)
        }
    }
}

/** Desktop counterpart of SAF's `OpenDocument`: a native open dialog. */
@Composable
actual fun rememberImportFileLauncher(
    mimeTypes: List<String>,
    onResult: (Result<String>) -> Unit,
): () -> Unit {
    val currentOnResult by rememberUpdatedState(onResult)
    return {
        val chooser = JFileChooser().apply {
            dialogTitle = "Import sources"
            fileFilter = FileNameExtensionFilter("JSON", "json")
        }
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
            val result = runCatching {
                chooser.selectedFile.readText(Charsets.UTF_8)
            }
            currentOnResult(result)
        }
    }
}
