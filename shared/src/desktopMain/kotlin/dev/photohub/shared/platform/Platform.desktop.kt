package dev.photohub.shared.platform

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.photohub.shared.data.CameraUploadScanner
import dev.photohub.shared.data.PhotoActionsController
import dev.photohub.shared.data.UploadManager
import dev.photohub.shared.data.UploadTarget
import dev.photohub.shared.db.PhotoHubDatabase
import dev.photohub.shared.model.SourceConfig
import dev.photohub.shared.source.LocalDirectorySource
import dev.photohub.shared.source.MediaSource
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

actual val platformName: String =
    "${System.getProperty("os.name")} ${System.getProperty("os.version")}"

/**
 * No bundled default on desktop. A Desktop app OAuth client carries a
 * `client_secret` and has no signing certificate for Google to check, so
 * unlike the Android client, bundling one here would ship a credential every
 * clone of this repo could use under the author's Google Cloud project.
 * `google-oauth.json` stays required — see README "Connecting Google Drive".
 */
actual val bundledGoogleClientId: String? = null

/**
 * Per-OS application data directory, following each platform's convention:
 * Windows %APPDATA%, macOS ~/Library/Application Support, Linux XDG_DATA_HOME.
 */
/**
 * Application data directory as a [java.io.File], for host code that has no
 * okio dependency (the desktop launcher module).
 */
fun appDataDirFile(): java.io.File = java.io.File(appDataDir.toString())

internal val appDataDir: Path by lazy {
    val home = System.getProperty("user.home")
    val os = System.getProperty("os.name").lowercase()
    val base = when {
        os.contains("win") ->
            System.getenv("APPDATA") ?: "$home\\AppData\\Roaming"
        os.contains("mac") ->
            "$home/Library/Application Support"
        else ->
            System.getenv("XDG_DATA_HOME") ?: "$home/.local/share"
    }
    val dir = "$base/PhotoHub".toPath()
    FileSystem.SYSTEM.createDirectories(dir)
    dir
}

actual fun createDatabaseDriver(): SqlDriver {
    val dbPath = appDataDir / "photohub.db"
    // Check existence BEFORE opening the driver — opening creates the file.
    val isNew = !FileSystem.SYSTEM.exists(dbPath)
    val driver = JdbcSqliteDriver("jdbc:sqlite:$dbPath")
    // JDBC driver does not auto-create the schema; do it on first run.
    if (isNew) {
        PhotoHubDatabase.Schema.create(driver)
    } else {
        migrateSchema(driver)
    }
    return driver
}

actual val fileSystem: FileSystem = FileSystem.SYSTEM

actual val cacheDir: Path by lazy {
    val dir = appDataDir / "cache"
    FileSystem.SYSTEM.createDirectories(dir)
    dir
}

/** No separate "external" storage concept on desktop; the app data dir already is one. */
actual val externalFilesDir: Path by lazy { appDataDir }

actual fun createLocalSource(config: SourceConfig): MediaSource? =
    LocalDirectorySource(config)

actual fun desktopLocalFolderCandidates(): List<LocalFolderCandidate> {
    val home = java.io.File(System.getProperty("user.home") ?: return emptyList())
    val presets = mutableListOf<Pair<java.io.File, String>>()
    listOf("Pictures", "Photos", "Images", "DCIM").forEach { name ->
        presets += java.io.File(home, name) to name
    }
    xdgPicturesDir(home)?.let { presets += it to "Pictures (XDG)" }

    val seen = mutableSetOf<String>()
    return presets.mapNotNull { (dir, label) ->
        if (!dir.isDirectory) return@mapNotNull null
        val canonical = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
        if (!seen.add(canonical)) return@mapNotNull null
        LocalFolderCandidate(
            path = canonical,
            label = label,
            mediaCount = countMediaFiles(dir),
        )
    }
}

actual fun androidMediaBuckets(): List<MediaBucketCandidate> = emptyList()

actual fun pickDesktopFolder(): String? = runCatching {
    val chooser = javax.swing.JFileChooser().apply {
        dialogTitle = "Choose a folder to index"
        fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
        isAcceptAllFileFilterUsed = false
    }
    if (chooser.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) {
        chooser.selectedFile?.absolutePath
    } else {
        null
    }
}.getOrNull()

/** The XDG pictures directory (`$XDG_PICTURES_DIR`), if one is configured and exists. */
private fun xdgPicturesDir(home: java.io.File): java.io.File? {
    val configHome = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }
        ?: java.io.File(home, ".config").absolutePath
    val dirsFile = java.io.File(configHome, "user-dirs.dirs")
    if (!dirsFile.isFile) return null
    val line = runCatching { dirsFile.readLines() }.getOrNull()
        ?.firstOrNull { it.trim().startsWith("XDG_PICTURES_DIR=") }
        ?: return null
    val raw = line.substringAfter('=').trim().removeSurrounding("\"")
    val expanded = raw.replace("\$HOME", home.absolutePath)
    val dir = java.io.File(expanded)
    return dir.takeIf { it.isDirectory }
}

private fun countMediaFiles(dir: java.io.File): Int =
    runCatching {
        dir.walkTopDown()
            .filter { it.isFile && dev.photohub.shared.source.MediaTypes.isSupported(it.name) }
            .count()
    }.getOrElse { 0 }

actual fun isUnmeteredNetwork(): Boolean = true

actual class BackgroundScheduler : KoinComponent {
    private var executor: ScheduledExecutorService? = null
    private var uploadExecutor: java.util.concurrent.ExecutorService? = null
    private val uploadRunning = AtomicBoolean(false)

    actual fun scheduleDailySync() {
        cancelAll()
        executor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "photohub-sync").apply { isDaemon = true }
        }.also {
            it.scheduleAtFixedRate(
                {
                    // TODO(M3): also refresh enabled sources here.
                    runCatching { runBlocking { get<PhotoActionsController>().purgeExpired() } }
                },
                1,
                24 * 60,
                TimeUnit.MINUTES,
            )
        }
    }

    /**
     * No periodic watching on desktop: there is no camera roll to observe.
     * Ingest is explicit ("Sync now"), which is also how a folder of photos
     * (an exported iCloud backup under Pictures, say) reaches the cloud.
     */
    actual fun setCameraUploadEnabled(enabled: Boolean) = Unit

    /**
     * Drains the upload queue on a background thread: scan a bounded batch
     * from every LOCAL source into the current upload target, upload it,
     * repeat until a scan queues nothing new. Mirrors Android's UploadWorker
     * minus WorkManager. Queue state is in SQLite, so an interrupted drain
     * resumes on the next tap instead of restarting.
     */
    actual fun requestUploadNow() {
        if (!uploadRunning.compareAndSet(false, true)) return
        val exec = uploadExecutor ?: Executors.newSingleThreadExecutor { r ->
            Thread(r, "photohub-upload").apply { isDaemon = true }
        }.also { uploadExecutor = it }
        exec.execute {
            try {
                runBlocking { drainUploadQueue() }
            } catch (t: Throwable) {
                // Auth/transient failures leave the queue intact in SQLite;
                // the next Sync now retries. Per-item failures are recorded
                // by UploadManager itself.
            } finally {
                uploadRunning.set(false)
            }
        }
    }

    private suspend fun drainUploadQueue() {
        val scanner = get<CameraUploadScanner>()
        val uploads = get<UploadManager>()
        while (true) {
            val scan = scanner.scan()
            if (scan.reason != null) return
            val target = runCatching { get<UploadTarget>() }.getOrNull()
                ?: return
            val stats = uploads.runPending(target)
            if (stats.haltedReason != null) return
            // Always run one pass (it also drains leftovers an interrupted
            // run queued); stop when a scan finds nothing new to queue.
            if (scan.queued == 0) return
        }
    }

    actual fun cancelAll() {
        executor?.shutdownNow()
        executor = null
        uploadExecutor?.shutdownNow()
        uploadExecutor = null
        uploadRunning.set(false)
    }
}
