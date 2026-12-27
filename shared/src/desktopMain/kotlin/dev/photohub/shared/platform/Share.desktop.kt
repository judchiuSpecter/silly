package dev.photohub.shared.platform

import java.awt.Desktop
import java.io.File

/**
 * Desktop has no share sheet, so "share" opens the file in the default
 * application (the OS photo viewer, usually) — the closest desktop analogue
 * of Photos' export button. Content URIs cannot occur on desktop.
 */
actual fun shareMediaFile(path: String, mimeType: String): Boolean = runCatching {
    val file = File(path)
    if (!file.exists()) return@runCatching false
    val desktop = Desktop.getDesktop()
    if (!desktop.isSupported(Desktop.Action.OPEN)) return@runCatching false
    desktop.open(file)
    true
}.getOrDefault(false)

/** No desktop wallpaper API worth calling; Android-only, like in Photos. */
actual suspend fun setAsWallpaper(path: String): Boolean = false
