package dev.photohub.shared.platform

import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import dev.photohub.shared.db.PhotoHubDatabase
import kotlinx.coroutines.CompletableDeferred
import dev.photohub.shared.model.SourceConfig
import dev.photohub.shared.source.MediaSource
import dev.photohub.shared.source.MediaStoreSource
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import java.util.concurrent.TimeUnit

/**
 * Holder for the application [Context]. The Android app sets this in its
 * Application.onCreate before any platform function is used.
 */
/**
 * OAuth client already registered with Google for this app's package name
 * (`dev.photohub.android`) and release signing certificate — see README
 * "Connecting Google Drive". Must match [AndroidRedirectCapture]'s scheme
 * and the custom-scheme `intent-filter` in AndroidManifest.xml, all three
 * of which are derived from or hardcoded to this same client.
 */
actual val bundledGoogleClientId: String? =
    "901152469854-fn0oojtk2som4luru7btk6lkldoej43h.apps.googleusercontent.com"

object AndroidPlatform {
    lateinit var appContext: Context
        private set

    private var activityRef: java.lang.ref.WeakReference<Activity>? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** The foreground activity, needed for MediaStore's delete/write-consent dialogs. */
    fun attachActivity(activity: Activity) {
        activityRef = java.lang.ref.WeakReference(activity)
    }

    fun detachActivity(activity: Activity) {
        if (activityRef?.get() === activity) activityRef = null
    }

    val currentActivity: Activity? get() = activityRef?.get()

    /**
     * Installs a crash handler that writes the stack trace to a file before
     * the process dies, so a crash is readable afterwards (`adb pull`'s
     * `filesDir/crashes`, or `adb shell run-as dev.photohub.android cat
     * files/crashes/<name>`) even when no debugger was attached when it
     * happened. Chains to the platform's default handler so Android still
     * shows its own "app stopped" dialog and records the crash in its own
     * logs as usual.
     */
    fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val dir = java.io.File(appContext.filesDir, "crashes").apply { mkdirs() }
                // Keep only the handful of most recent crashes; this is a
                // debugging aid, not a log archive.
                dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(9)?.forEach { it.delete() }
                val file = java.io.File(dir, "crash-${System.currentTimeMillis()}.txt")
                file.writeText(
                    buildString {
                        appendLine("Thread: ${thread.name}")
                        appendLine("Android: ${Build.VERSION.SDK_INT} (${Build.MODEL})")
                        appendLine()
                        appendLine(throwable.stackTraceToString())
                    },
                )
                Log.e("PhotoHub", "Uncaught exception, saved to ${file.absolutePath}", throwable)
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    // One counter for both consent dialogs keeps their request codes distinct;
    // each result is routed to the map that registered it.
    private var nextRequestCode = 1000
    private val deleteRequests = mutableMapOf<Int, CompletableDeferred<Boolean>>()
    private val writeRequests = mutableMapOf<Int, CompletableDeferred<Boolean>>()

    /**
     * Deletes MediaStore items, asking the user through Android's own consent
     * dialog on API 30+. We wait for the activity result before reporting success
     * so a cancelled dialog cannot leave the item marked as gone in our index.
     *
     * createDeleteRequest does not exist before API 30 (R) — calling it on API
     * 29 (Q) throws NoSuchMethodError and crashes the app, so the direct-delete
     * fallback must cover Q too, not just pre-Q.
     */
    suspend fun requestMediaDelete(uris: List<Uri>): Result<Unit> {
        val activity = currentActivity
            ?: return Result.failure(IllegalStateException("PhotoHub is not in the foreground"))
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                val sender = MediaStore.createDeleteRequest(activity.contentResolver, uris)
                awaitUserConsent(activity, sender.intentSender, deleteRequests)
            }
            // Q has no createDeleteRequest (added in R) but does throw
            // RecoverableSecurityException when deleting an item this app did
            // not create; its own action intent is the Q equivalent. Kept in
            // its own method so devices below Q never have to resolve that
            // class — Android verifies methods lazily, only when called.
            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q ->
                deleteOnQ(activity, uris)
            else ->
                runCatching { uris.forEach { activity.contentResolver.delete(it, null, null) } }
        }
    }

    private suspend fun deleteOnQ(activity: Activity, uris: List<Uri>): Result<Unit> = try {
        uris.forEach { activity.contentResolver.delete(it, null, null) }
        Result.success(Unit)
    } catch (security: RecoverableSecurityException) {
        awaitUserConsent(activity, security.userAction.actionIntent.intentSender, deleteRequests)
    } catch (t: Throwable) {
        Log.e("PhotoHub", "Delete failed for $uris", t)
        Result.failure(t)
    }

    private suspend fun awaitUserConsent(
        activity: Activity,
        intentSender: android.content.IntentSender,
        requests: MutableMap<Int, CompletableDeferred<Boolean>>,
    ): Result<Unit> {
        val code = nextRequestCode++
        val deferred = CompletableDeferred<Boolean>()
        requests[code] = deferred
        try {
            activity.startIntentSenderForResult(intentSender, code, null, 0, 0, 0)
        } catch (t: Throwable) {
            requests.remove(code)
            Log.e("PhotoHub", "Could not start consent dialog", t)
            return Result.failure(t)
        }
        return if (deferred.await()) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("Cancelled by user"))
        }
    }

    /** Called by MainActivity.onActivityResult; returns true when we handled it. */
    fun onDeleteResult(requestCode: Int, resultCode: Int): Boolean {
        val deferred = deleteRequests.remove(requestCode) ?: return false
        deferred.complete(resultCode == Activity.RESULT_OK)
        return true
    }

    /**
     * Grants write access to [uris], using Android's consent dialog on API 30+.
     * Older versions have no write-request API, so the caller writes through the
     * ContentResolver directly; opening the stream here confirms that is allowed.
     *
     * createWriteRequest does not exist before API 30 (R) — same NoSuchMethodError
     * risk as [requestMediaDelete], so the direct-write fallback covers Q too.
     */
    suspend fun requestMediaWrite(uris: List<Uri>): Result<Unit> {
        val activity = currentActivity
            ?: return Result.failure(IllegalStateException("PhotoHub is not in the foreground"))
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                val sender = MediaStore.createWriteRequest(activity.contentResolver, uris)
                awaitUserConsent(activity, sender.intentSender, writeRequests)
            }
            // Same createWriteRequest-is-R-only story as requestMediaDelete.
            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q ->
                writeOnQ(activity, uris)
            else ->
                runCatching {
                    uris.forEach { uri ->
                        // "rw" checks write access without truncating the photo;
                        // the caller opens the stream again to write the new bytes.
                        val output = activity.contentResolver.openOutputStream(uri, "rw")
                            ?: error("Cannot write $uri")
                        output.close()
                    }
                }
        }
    }

    private suspend fun writeOnQ(activity: Activity, uris: List<Uri>): Result<Unit> = try {
        uris.forEach { uri ->
            val output = activity.contentResolver.openOutputStream(uri, "rw") ?: error("Cannot write $uri")
            output.close()
        }
        Result.success(Unit)
    } catch (security: RecoverableSecurityException) {
        awaitUserConsent(activity, security.userAction.actionIntent.intentSender, writeRequests)
    } catch (t: Throwable) {
        Log.e("PhotoHub", "Write check failed for $uris", t)
        Result.failure(t)
    }

    /** Called by MainActivity.onActivityResult; returns true when we handled it. */
    fun onWriteResult(requestCode: Int, resultCode: Int): Boolean {
        val deferred = writeRequests.remove(requestCode) ?: return false
        deferred.complete(resultCode == Activity.RESULT_OK)
        return true
    }
}

actual val platformName: String = "Android ${android.os.Build.VERSION.SDK_INT}"

actual fun createDatabaseDriver(): SqlDriver =
    AndroidSqliteDriver(
        schema = PhotoHubDatabase.Schema,
        context = AndroidPlatform.appContext,
        name = "photohub.db",
    ).also { migrateSchema(it) }

actual val fileSystem: FileSystem = FileSystem.SYSTEM

actual val cacheDir: Path by lazy {
    AndroidPlatform.appContext.cacheDir.resolve("photohub").apply { mkdirs() }.toOkioPath()
}

actual val externalFilesDir: Path by lazy {
    // getExternalFilesDir(null) can return null when external storage is
    // unmounted (rare, but possible); the private files dir is still
    // app-specific storage and a reasonable fallback for the same purpose.
    val dir = AndroidPlatform.appContext.getExternalFilesDir(null)
        ?: AndroidPlatform.appContext.filesDir
    dir.apply { mkdirs() }.toOkioPath()
}

actual fun createLocalSource(config: SourceConfig): MediaSource? =
    MediaStoreSource(config)

actual fun desktopLocalFolderCandidates(): List<LocalFolderCandidate> = emptyList()

actual fun androidMediaBuckets(): List<MediaBucketCandidate> =
    dev.photohub.shared.source.listAndroidMediaBuckets(
        AndroidPlatform.appContext.contentResolver,
    )

actual fun pickDesktopFolder(): String? = null

actual fun isUnmeteredNetwork(): Boolean {
    val manager = AndroidPlatform.appContext.getSystemService(ConnectivityManager::class.java)
        ?: return false
    val network = manager.activeNetwork ?: return false
    val capabilities = manager.getNetworkCapabilities(network) ?: return false
    return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
}

actual class BackgroundScheduler {
    private val workManager get() = WorkManager.getInstance(AndroidPlatform.appContext)

    actual fun scheduleDailySync() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.UNMETERED) // Wi-Fi only by default
            .build()
        val request = PeriodicWorkRequestBuilder<SyncWorker>(1, TimeUnit.DAYS)
            .setConstraints(constraints)
            .build()
        workManager.enqueueUniquePeriodicWork(
            "photohub-daily-sync",
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    actual fun setCameraUploadEnabled(enabled: Boolean) {
        if (enabled) {
            UploadWorker.schedulePeriodic(AndroidPlatform.appContext)
        } else {
            UploadWorker.cancel(AndroidPlatform.appContext)
        }
    }

    actual fun requestUploadNow() {
        // Explicit user action, so allow a metered network: the user asked for
        // this upload and is presumably watching it.
        UploadWorker.runNow(AndroidPlatform.appContext, requireUnmetered = false)
    }

    actual fun cancelAll() {
        workManager.cancelUniqueWork("photohub-daily-sync")
        UploadWorker.cancel(AndroidPlatform.appContext)
    }
}
