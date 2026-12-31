package dev.photohub.shared.platform

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState

/**
 * `CreateDocument` opens the system "Save as" picker (Files app, Drive,
 * Downloads, …); the returned `content://` URI is where the write actually
 * lands, chosen entirely by the user — exactly what makes the export survive
 * an uninstall, unlike anything under app storage.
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
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(mimeType),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val result = runCatching {
            val resolver = AndroidPlatform.appContext.contentResolver
            val stream = resolver.openOutputStream(uri) ?: error("Could not open $uri for writing")
            stream.use { it.write(currentContent().toByteArray(Charsets.UTF_8)) }
        }
        currentOnResult(result)
    }
    return { launcher.launch(suggestedName) }
}

/**
 * `OpenDocument` opens the system document picker; reading goes through the
 * ContentResolver the same way every other `content://` reference in this
 * app does ([Files.android.kt]'s `openStream`).
 */
@Composable
actual fun rememberImportFileLauncher(
    mimeTypes: List<String>,
    onResult: (Result<String>) -> Unit,
): () -> Unit {
    val currentOnResult by rememberUpdatedState(onResult)
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val result = runCatching {
            val resolver = AndroidPlatform.appContext.contentResolver
            val stream = resolver.openInputStream(uri) ?: error("Could not open $uri for reading")
            stream.use { it.readBytes().toString(Charsets.UTF_8) }
        }
        currentOnResult(result)
    }
    return { launcher.launch(mimeTypes.toTypedArray()) }
}
