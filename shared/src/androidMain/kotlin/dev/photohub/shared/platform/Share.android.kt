package dev.photohub.shared.platform

import android.app.WallpaperManager
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Google-Photos-style export actions for the fullscreen viewer.
 *
 * Sharing goes through the system share sheet (`ACTION_SEND` + chooser), so
 * WhatsApp, mail, Bluetooth and every other target the user has installed
 * appears — Silly itself stays out of the middle. Files in the app cache
 * (downloaded originals) are exposed through the FileProvider declared in
 * the manifest; MediaStore `content://` URIs from the LOCAL source are
 * shared directly with a read grant.
 */
actual fun shareMediaFile(path: String, mimeType: String): Boolean = runCatching {
    val context = AndroidPlatform.appContext
    val uri: Uri = if (path.startsWith("content://")) {
        Uri.parse(path)
    } else {
        val file = File(path)
        require(file.exists()) { "No local file to share: $path" }
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }
    val send = Intent(Intent.ACTION_SEND).apply {
        type = mimeType.ifBlank { "*/*" }
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val chooser = Intent.createChooser(send, null).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(chooser)
    true
}.getOrDefault(false)

/** Longest edge kept when decoding a wallpaper bitmap (the system crops anyway). */
private const val WALLPAPER_MAX_DIMENSION = 2048

actual suspend fun setAsWallpaper(path: String): Boolean = withContext(Dispatchers.IO) {
    runCatching {
        val context = AndroidPlatform.appContext
        val bitmap = decodeSampled(path) ?: error("Could not decode $path")
        try {
            WallpaperManager.getInstance(context)
                .setBitmap(bitmap, null, true, WallpaperManager.FLAG_SYSTEM)
        } finally {
            bitmap.recycle()
        }
        true
    }.getOrDefault(false)
}

/**
 * Decodes [path] (file path or `content://` URI) downsampled to at most
 * [WALLPAPER_MAX_DIMENSION] on the longest edge. HEIC decodes through the
 * platform decoder on API 28+ (minSdk paths without it simply fail, and the
 * caller reports that instead of guessing).
 */
private fun decodeSampled(path: String): android.graphics.Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    if (path.startsWith("content://")) {
        val stream = AndroidPlatform.appContext.contentResolver
            .openInputStream(Uri.parse(path)) ?: return null
        stream.use { BitmapFactory.decodeStream(it, null, bounds) }
    } else {
        BitmapFactory.decodeFile(path, bounds)
    }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    var sample = 1
    while (longest / (sample * 2) >= WALLPAPER_MAX_DIMENSION) sample *= 2

    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    return if (path.startsWith("content://")) {
        val stream = AndroidPlatform.appContext.contentResolver
            .openInputStream(Uri.parse(path)) ?: return null
        stream.use { BitmapFactory.decodeStream(it, null, options) }
    } else {
        BitmapFactory.decodeFile(path, options)
    }
}
