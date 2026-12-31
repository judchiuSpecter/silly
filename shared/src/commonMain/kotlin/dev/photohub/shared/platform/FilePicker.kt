package dev.photohub.shared.platform

import androidx.compose.runtime.Composable

/**
 * Lets the user choose where to save a file and writes [content] there.
 *
 * Android goes through Storage Access Framework's `CreateDocument`, so the
 * file survives an uninstall (it is wherever the user picked, not app
 * storage) and the user sees — and controls — exactly where it lands. Desktop
 * uses a native save dialog. [onResult] fires once, with the outcome; a
 * dismissed dialog reports nothing at all, since cancelling is not an error.
 *
 * Returns a launch function to call from a click handler.
 */
@Composable
expect fun rememberExportFileLauncher(
    suggestedName: String,
    mimeType: String = "application/json",
    content: () -> String,
    onResult: (Result<Unit>) -> Unit,
): () -> Unit

/**
 * Lets the user pick an existing file and reads it as UTF-8 text.
 *
 * Android goes through Storage Access Framework's `OpenDocument`; desktop
 * uses a native open dialog. [onResult] fires once with the file's text or a
 * read failure; a dismissed dialog reports nothing at all.
 *
 * Returns a launch function to call from a click handler.
 */
@Composable
expect fun rememberImportFileLauncher(
    mimeTypes: List<String> = listOf("application/json"),
    onResult: (Result<String>) -> Unit,
): () -> Unit
