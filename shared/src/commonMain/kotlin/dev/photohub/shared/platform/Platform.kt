package dev.photohub.shared.platform

import app.cash.sqldelight.db.SqlDriver
import dev.photohub.shared.model.PhotoEditOptions
import dev.photohub.shared.model.PhotoMetadata
import dev.photohub.shared.model.RenderedImage
import dev.photohub.shared.model.SourceConfig
import dev.photohub.shared.source.MediaSource
import okio.FileSystem
import okio.Path

/** Human-readable platform name, for the About screen / logs. */
expect val platformName: String

/**
 * A Google OAuth client id to use when no override ([OAuthConfigLoader]'s env
 * var or JSON file) is present, or null when this platform has none.
 *
 * Google OAuth client ids are not secrets — they identify the app, not a
 * user or a credential — so shipping one here is safe. What actually
 * restricts who can use it is the signing certificate Google has on file for
 * an Android client (there is no such restriction for a Desktop app client,
 * which is why desktop still has no bundled default and keeps asking for
 * `google-oauth.json`; see README "Connecting Google Drive"). A build signed
 * with a different key than the one registered for this client still fails
 * at Google's consent screen even with this id in place.
 */
expect val bundledGoogleClientId: String?

/** Creates the platform's SQLDelight driver (Android: AndroidSqliteDriver, Desktop: JDBC). */
expect fun createDatabaseDriver(): SqlDriver

/**
 * Adds columns introduced after a database already shipped, for an existing
 * installation whose tables predate them.
 *
 * SQLDelight's `Schema.create` only runs for a brand-new database file, so an
 * additive column needs a manual `ALTER TABLE` for everyone who already has an
 * index on disk. `ALTER TABLE ADD COLUMN` has no `IF NOT EXISTS` in SQLite, so
 * running it twice (e.g. on every launch) throws "duplicate column" — that
 * failure is expected and ignored rather than checked for up front, since
 * inspecting `pragma_table_info` per platform driver would be more code for
 * the same result.
 */
fun migrateSchema(driver: SqlDriver) {
    runCatching {
        driver.execute(null, "ALTER TABLE Source ADD COLUMN lastSyncError TEXT", 0)
    }
    runCatching {
        driver.execute(
            null,
            "ALTER TABLE Source ADD COLUMN isArchiveTarget INTEGER NOT NULL DEFAULT 0",
            0,
        )
    }
    runCatching {
        driver.execute(null, "ALTER TABLE MediaItem ADD COLUMN metadataJson TEXT", 0)
    }
    runCatching {
        driver.execute(
            null,
            "ALTER TABLE Source ADD COLUMN isVisible INTEGER NOT NULL DEFAULT 1",
            0,
        )
    }
    runCatching {
        driver.execute(null, "ALTER TABLE MediaItem ADD COLUMN thumbCacheKey TEXT", 0)
    }
    runCatching {
        driver.execute(null, "ALTER TABLE MediaItem ADD COLUMN trashedAt INTEGER", 0)
    }
}

/**
 * Reads camera metadata from a local file or Android `content://` URI. Returns
 * null when the file is missing, unsupported, or has no readable EXIF tags.
 */
expect suspend fun readPhotoMetadata(ref: String, mimeType: String): PhotoMetadata?

/** The filesystem to use for cache reads/writes (okio). */
expect val fileSystem: FileSystem

/** Directory where PhotoHub caches thumbnails and originals. Created if missing. */
expect val cacheDir: Path

/**
 * Directory for the auto-written sources config backup.
 *
 * On Android this is `getExternalFilesDir(null)`: app-specific storage that
 * survives a plain "clear cache" (unlike [cacheDir]) and is reachable over
 * USB/MTP for a manual copy. It is still removed on a full uninstall, same as
 * internal storage — the auto-copy is a convenience for "clear data" or a
 * device-migration tool that preserves app-specific external storage, not a
 * substitute for the explicit JSON export via Storage Access Framework, whose
 * whole point is surviving an uninstall because the user chooses where it is
 * saved. On desktop this is the same per-OS app data directory the database
 * already lives in.
 */
expect val externalFilesDir: Path

/**
 * Builds the device-local photo source (MediaStore on Android, directory walk on
 * desktop). Returns null on platforms with no local camera roll.
 */
expect fun createLocalSource(config: SourceConfig): MediaSource?

/**
 * A folder the desktop local source might index, offered as a preset checkbox
 * in Sources. [mediaCount] is the number of supported image/video files found
 * under [path] at scan time, so an empty preset can be recognised as such
 * before it is enabled.
 */
data class LocalFolderCandidate(
    val path: String,
    val label: String,
    val mediaCount: Int,
)

/**
 * One Android MediaStore bucket (a folder media lives in), offered as a
 * checkbox in Sources. [bucket] is the id stored in
 * `LocalSourceConfig.includeBuckets` (relative path, e.g. `DCIM/Camera`).
 */
data class MediaBucketCandidate(
    val bucket: String,
    val mediaCount: Int,
)

/**
 * Detected desktop folder presets (Pictures/Photos/Images/DCIM plus the XDG
 * pictures directory) that exist on this machine, with media counts.
 * Empty on Android, where buckets are offered instead.
 */
expect fun desktopLocalFolderCandidates(): List<LocalFolderCandidate>

/**
 * MediaStore buckets present on this device, with item counts. Empty on
 * desktop, which has no media index.
 */
expect fun androidMediaBuckets(): List<MediaBucketCandidate>

/**
 * Lets the user pick one folder for the desktop local source. Returns its
 * absolute path, or null when cancelled / on Android (which offers buckets).
 */
expect fun pickDesktopFolder(): String?

/**
 * Renders a downscaled thumbnail of [sourceRef] into [target] as JPEG, with its
 * longest edge capped at [maxEdge] pixels and aspect ratio preserved.
 *
 * [sourceRef] is whatever the platform's loader understands: a `content://` URI
 * on Android, an absolute file path on desktop. Returns false when the image
 * could not be decoded (corrupt file, unsupported codec) so the caller can skip
 * it rather than failing the whole batch.
 *
 * [allowFullHeicFallback] controls what happens when a HEIC file has no small
 * embedded preview frame (some iPhone photos only carry the full-resolution
 * grid). Expanding that grid costs ~4s and several hundred MB, so it is off by
 * default: a local-library scan would pay that cost for nothing extra, since
 * the original is already sitting on disk either way. MEGA and NAS callers set
 * this true because they already download the whole original to build a
 * thumbnail at all, so the extra decode is the only remaining cost, not an
 * additional one. Desktop's actual honors the flag directly; Android's does
 * not need to, because its platform fallback (hardware HEVC decode) is cheap
 * enough to always attempt regardless.
 */
expect suspend fun renderThumbnail(
    sourceRef: String,
    target: Path,
    maxEdge: Int,
    allowFullHeicFallback: Boolean = false,
): Boolean

/**
 * Decodes the full image at [sourceRef], applies [options], and writes a JPEG to
 * [target]. Unlike [renderThumbnail] this is only called for an explicit edit, so
 * a full HEIC decode is acceptable here. The original capture time is stamped
 * into EXIF on the output file. Returns null in [Result] when decoding fails.
 */
expect suspend fun renderEditedImage(
    sourceRef: String,
    target: Path,
    options: PhotoEditOptions,
    dateTakenEpochMs: Long,
): Result<RenderedImage>

/**
 * How many thumbnails to render at once. Tracks available CPU cores, capped on
 * mobile so a first-run scan does not saturate the device or drain the battery.
 */
expect val thumbnailConcurrency: Int

/**
 * Builds the app's shared HTTP client (OkHttp on Android, the JDK client on
 * desktop). Connect timeouts are short so offline sources fail fast; request
 * and socket timeouts stay generous for large uploads on a slow connection.
 */
expect fun createHttpClient(): io.ktor.client.HttpClient

/**
 * HTTP client for a QTS NAS, whose HTTPS certificate is self-signed.
 *
 * Kept separate from [createHttpClient] so cloud providers still verify TLS
 * normally; only the explicitly trusted NAS host gets the relaxed verifier.
 */
expect fun createNasHttpClient(): io.ktor.client.HttpClient

/**
 * A bare engine with the same platform DNS/connection tuning as
 * [createHttpClient] (notably Android's DNS-over-HTTPS fallback), for a
 * caller that builds its own [io.ktor.client.HttpClient] with its own plugin
 * stack instead of using one wholesale — see [dev.carlsen.mega.Mega]'s
 * `engine` constructor parameter.
 */
expect fun createHttpEngine(): io.ktor.client.engine.HttpClientEngine

/**
 * Cryptographically secure random bytes, for PKCE verifiers and OAuth state.
 * Must not be a seeded/predictable generator.
 */
expect fun randomBytes(count: Int): ByteArray

/** SHA-256 digest, used for the PKCE challenge and upload dedupe. */
expect fun sha256(bytes: ByteArray): ByteArray

/**
 * SHA-256 of the bytes at [ref], streamed rather than buffered.
 *
 * Camera uploads include multi-gigabyte videos, so reading the whole file to
 * hash it would exhaust memory on a phone. [ref] is a plain path on desktop and
 * may additionally be a `content://` URI on Android, which okio cannot open —
 * so resolving it is the platform's job.
 *
 * Returns null when the bytes cannot be read (deleted file, revoked permission).
 */
expect suspend fun sha256OfFile(ref: String): String?

/**
 * Total byte size of [ref], or null when unknown.
 *
 * Exists for the same reason as [sha256OfFile]: on Android the reference may be
 * a content URI whose size only the ContentResolver knows.
 */
expect fun fileSize(ref: String): Long?

/**
 * Reads [length] bytes of [ref] starting at [offset], or null when unreadable.
 *
 * Resumable uploads send a file in chunks, and the chunk has to come from the
 * same seam as [fileSize] rather than okio: an okio `Path` cannot represent a
 * `content://` URI, and constructing one silently rewrites `content://` to
 * `content:/`, which then fails to open. Returns fewer bytes than requested at
 * end of file.
 */
expect suspend fun readChunk(ref: String, offset: Long, length: Int): ByteArray?

/** A local file prepared for APIs that need a real filesystem path. */
data class MaterializedFile(
    val path: Path,
    /** True when this is a temporary copy the caller must delete after use. */
    val isTemporary: Boolean,
)

/**
 * Resolves [ref] — a plain path on desktop, possibly a `content://` URI on
 * Android — to a real file some SDK can open.
 *
 * MEGA's upload API reads from a filesystem path, unlike Drive's chunk seam, so
 * content URIs have to be copied into the app's private cache first.
 */
expect suspend fun materializeLocalFile(ref: String): MaterializedFile

/**
 * File name to use for [ref] in the cloud.
 *
 * A content URI ends in a numeric id, so the real name has to be asked of the
 * ContentResolver; otherwise every uploaded photo would be called something
 * like `1000016271`.
 */
expect fun displayName(ref: String): String

/**
 * Opens [url] in the user's real browser for the OAuth consent screen.
 *
 * The flow deliberately avoids an in-app webview: Google blocks those for OAuth,
 * and a real browser lets the user see the domain and reuse an existing session.
 */
expect fun openInBrowser(url: String): Boolean

/**
 * Shares a local media file ([path] may be a file path or, on Android, a
 * MediaStore `content://` URI) through the OS share sheet — WhatsApp, mail,
 * Bluetooth, … — the way Google Photos does. Desktop has no share sheet, so
 * there this opens the file in the default application instead. Returns
 * false when nothing could be shown to the user.
 */
expect fun shareMediaFile(path: String, mimeType: String): Boolean

/**
 * Sets a local image ([path] may be a file path or `content://` URI) as the
 * system wallpaper. Android only; desktop and video items return false.
 * Decoding happens off the main thread, and the bitmap is downsampled so a
 * 50-megapixel original cannot exhaust memory.
 */
expect suspend fun setAsWallpaper(path: String): Boolean

/**
 * True when large transfers should be allowed right now. Android treats any
 * metered connection as "no" so the NAS archiver only runs on Wi-Fi; desktop has
 * no mobile data concept and always allows it.
 */
expect fun isUnmeteredNetwork(): Boolean

/** Schedules periodic background sync (WorkManager on Android, executor on desktop). */
expect class BackgroundScheduler() {
    fun scheduleDailySync()

    /**
     * Starts the recurring camera-upload pass, or stops it.
     *
     * Called when a cloud becomes (or stops being) the upload target, so the
     * schedule follows the account rather than running against a cloud that is
     * not linked. No-op on desktop: there is no camera roll to watch, and
     * desktop ingest is the explicit [requestUploadNow] drain instead (a
     * folder under Pictures → the upload target).
     */
    fun setCameraUploadEnabled(enabled: Boolean)

    /**
     * Requests one upload pass now, for an explicit user action. On desktop
     * this drains the queue to empty (scan batch → upload → repeat) on a
     * background thread; on Android it enqueues the one-shot worker.
     */
    fun requestUploadNow()

    fun cancelAll()
}
