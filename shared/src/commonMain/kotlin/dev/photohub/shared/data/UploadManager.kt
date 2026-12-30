package dev.photohub.shared.data

import dev.photohub.shared.auth.ReauthRequiredException
import dev.photohub.shared.db.PhotoHubDatabase
import dev.photohub.shared.platform.displayName
import dev.photohub.shared.platform.fileSize
import dev.photohub.shared.platform.fileSystem
import dev.photohub.shared.platform.sha256OfFile
import dev.photohub.shared.source.MediaTypes
import dev.photohub.shared.source.drive.DriveApiException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import okio.Path

/**
 * What an uploader must provide for [UploadManager] to drive it.
 *
 * Abstracting this keeps the queue logic — dedupe, retry, bookkeeping —
 * independent of Drive, so MEGA and OneDrive reuse all of it in M4/M5.
 */
interface UploadTarget {
    /** Source id this target writes to, matching `Source.id`. */
    val sourceId: String

    /**
     * Uploads [local] into [remoteFolder]; returns the remote id.
     *
     * [local] is the opaque queue reference (a `content://` URI on Android), so
     * implementations must read it through the platform file seam rather than
     * okio.
     */
    suspend fun upload(
        local: String,
        remoteFolder: String,
        mimeType: String,
        onProgress: (Float) -> Unit,
    ): String

    /**
     * Lists everything already stored for this target, for reconciling the
     * local queue against the cloud before a drain pass starts uploading.
     *
     * This exists because local dedupe (`UploadManager.isAlreadyUploaded`)
     * only sees DONE rows in the local DB — after an uninstall/reinstall that
     * DB is empty, so a rescanned photo that is already in the cloud would be
     * uploaded again as a duplicate. Returning the full remote listing lets
     * the drain pass catch that case by (displayName, sizeBytes) instead.
     *
     * Returns null when the target has no cheap way to answer (default), in
     * which case the caller must fall back to local-only dedupe rather than
     * block uploads on it.
     */
    suspend fun listExisting(): List<RemoteFileInfo>? = null
}

/** Enough identity to match a local file against something already uploaded. */
data class RemoteFileInfo(val displayName: String, val sizeBytes: Long)

/**
 * Durable camera-upload queue.
 *
 * Uploads are a **copy**: the DCIM file is never deleted, and nothing is ever
 * removed from the cloud. Queue state lives in SQLite so a reboot or app kill
 * resumes instead of losing pending work.
 *
 * Progress is deliberately coarse-grained in the DB (state transitions only);
 * per-byte progress stays in memory, since writing it would mean thousands of
 * writes per file.
 */
class UploadManager(
    private val db: PhotoHubDatabase,
    private val now: () -> Long,
    /**
     * Cap on upload starts per hour; <= 0 means unlimited. Read per upload
     * so a settings change takes effect on the next item, not next restart.
     */
    private val maxUploadsPerHour: () -> Int = { DEFAULT_MAX_UPLOADS_PER_HOUR },
    /** Injectable so tests can pace against a fake clock instead of waiting. */
    private val delayMillis: suspend (Long) -> Unit = { delay(it) },
) {
    /**
     * When the last upload started, for pacing. In-memory only: after a
     * restart the first upload goes immediately, which is one extra photo
     * against the cap — not worth a schema change to prevent.
     */
    private var lastUploadStartMs: Long? = null

    /**
     * Waits until starting another upload respects the hourly cap.
     *
     * Simple pacing rather than a burst-allowing token bucket: uploads are
     * spread evenly (300/hour = one start every 12s), so the cap holds over
     * any window, not just clock hours. Tradeoff: the delay happens inside
     * the pass, so a WorkManager pass with a big backlog runs long and may
     * be stopped by the OS — the queue is durable, so the next pass resumes
     * where it left off, still paced.
     */
    private suspend fun paceUploadStart() {
        val cap = maxUploadsPerHour()
        if (cap <= 0) return
        val intervalMs = 3_600_000L / cap
        val last = lastUploadStartMs
        if (last != null) {
            val waitMs = last + intervalMs - now()
            if (waitMs > 0) delayMillis(waitMs)
        }
        lastUploadStartMs = now()
    }
    data class Stats(
        val uploaded: Int = 0,
        val skippedDuplicate: Int = 0,
        val failed: Int = 0,
        /** Set when the queue stopped early; remaining items stay QUEUED. */
        val haltedReason: String? = null,
    )

    /**
     * Adds [local] to the queue for [targetSourceId].
     *
     * The file is hashed now rather than at upload time so the unique index on
     * `(sha256, targetSourceId)` can reject a re-queued duplicate immediately —
     * this is what makes a repeated camera scan cheap.
     *
     * @return true when newly queued, false when already present.
     */
    suspend fun enqueue(
        local: String,
        targetSourceId: String,
        remoteFolder: String? = null,
    ): Boolean = enqueueRef(local, targetSourceId, remoteFolder) == EnqueueResult.QUEUED

    /** What an enqueue attempt did, for callers paging through candidates. */
    enum class EnqueueResult {
        QUEUED,

        /**
         * Not queued, but a queue row now exists for this path (duplicate
         * content, or already queued), so it leaves the scanner's
         * candidate set.
         */
        SKIPPED_RECORDED,

        /**
         * Not queued and no row was written (bytes unreadable), so the
         * item stays in the scanner's candidate set.
         */
        SKIPPED_UNRECORDED,
    }

    /**
     * Queues a media reference, which on Android may be a `content://` URI
     * rather than a path.
     *
     * MediaStore identifies camera photos by content URI, and on Android 10+
     * their real paths are frequently unreadable — so the queue stores whatever
     * reference can actually be opened, and the platform resolves it.
     */
    suspend fun enqueueRef(
        ref: String,
        targetSourceId: String,
        remoteFolder: String? = null,
    ): EnqueueResult {
        val size = fileSize(ref) ?: return EnqueueResult.SKIPPED_UNRECORDED

        val hash = sha256OfFile(ref)
        val id = "$targetSourceId:${hash ?: ref}"

        val before = db.uploadQueueQueries.countByState("QUEUED").executeAsOne()
        db.uploadQueueQueries.enqueue(
            id = id,
            localPath = ref,
            sha256 = hash,
            sizeBytes = size,
            targetSourceId = targetSourceId,
            targetRemotePath = remoteFolder,
            queuedAt = now(),
        )
        val added = db.uploadQueueQueries.countByState("QUEUED").executeAsOne() > before
        if (!added && hash != null) {
            // Identical content is already queued/done for this target under
            // another path (the INSERT was ignored on the hash index). Leave
            // a SKIPPED_DUPLICATE row for *this* path so the scanner stops
            // re-offering it every pass and starving older photos behind it.
            // Keyed by path, not hash: the hash index already holds the
            // original. A same-path re-enqueue inserts nothing (same id),
            // which is fine — that path already has its row.
            db.uploadQueueQueries.enqueueSkippedDuplicate(
                id = "$targetSourceId:dup:$ref",
                localPath = ref,
                sizeBytes = size,
                targetSourceId = targetSourceId,
                targetRemotePath = remoteFolder,
                queuedAt = now(),
                finishedAt = now(),
            )
        }
        return if (added) EnqueueResult.QUEUED else EnqueueResult.SKIPPED_RECORDED
    }

    /**
     * Uploads everything pending for [target].
     *
     * Items are processed oldest-first so the backlog drains in capture order.
     * The pass stops early on an auth failure — every subsequent item would fail
     * the same way, and hammering a revoked grant risks rate limiting.
     */
    // The periodic worker and a manual "Sync now" are separate WorkManager
    // jobs that can run at the same time; without this lock both passes read
    // the same QUEUED rows and upload duplicates. Waiting (not skipping)
    // keeps the manual action effective once the running pass finishes.
    private val runMutex = Mutex()

    suspend fun runPending(
        target: UploadTarget,
        onProgress: (completed: Int, total: Int, fileProgress: Float) -> Unit = { _, _, _ -> },
    ): Stats = runMutex.withLock { runPendingLocked(target, onProgress) }

    private suspend fun runPendingLocked(
        target: UploadTarget,
        onProgress: (completed: Int, total: Int, fileProgress: Float) -> Unit = { _, _, _ -> },
    ): Stats {
        val pending = db.uploadQueueQueries.selectPending().executeAsList()
            .filter { it.targetSourceId == target.sourceId }
        if (pending.isEmpty()) return Stats()

        // Reconciles against what is actually in the cloud before uploading
        // anything, so a fresh install (empty local DB, re-scanned photos
        // already in the cloud) does not re-upload duplicates. Local dedupe
        // above only sees DONE rows this device wrote itself. One listing for
        // the whole pass, not per item — `target.listExisting()` already
        // pages to completion. A failed or unsupported listing yields an
        // empty index, which is exactly "fall back to local-only dedupe";
        // it must never block uploads.
        val remoteIndex: Set<Pair<String, Long>> = runCatching { target.listExisting() }
            .getOrNull()
            ?.map { it.displayName to it.sizeBytes }
            ?.toSet()
            ?: emptySet()

        var uploaded = 0
        var skipped = 0
        var failed = 0
        var completed = 0

        for (item in pending) {
            // The user may have deleted the photo after it was queued. Checked
            // through the platform rather than okio, since on Android the
            // reference is usually a content URI that okio cannot resolve.
            if (fileSize(item.localPath) == null) {
                db.uploadQueueQueries.markFailed("Local file no longer exists", now(), item.id)
                failed++
                completed++
                continue
            }

            // Already in the cloud from a previous device or run.
            if (item.sha256 != null && isAlreadyUploaded(item.sha256, target.sourceId)) {
                db.uploadQueueQueries.markSkippedDuplicate(now(), item.id)
                skipped++
                completed++
                continue
            }

            // Same reconciliation, but for a fresh install: no DONE row exists
            // locally at all, so the check above cannot catch it. Matched by
            // (displayName, sizeBytes) since the remote listing has no local
            // sha256 to compare against.
            if ((displayName(item.localPath) to item.sizeBytes) in remoteIndex) {
                db.uploadQueueQueries.markSkippedDuplicate(now(), item.id)
                skipped++
                completed++
                continue
            }

            paceUploadStart()
            db.uploadQueueQueries.markRunning(item.id)

            val folder = item.targetRemotePath
                ?: remoteFolderFor(item.queuedAt, item.localPath, DEFAULT_ROOT)
            val mime = MediaTypes.mimeTypeOf(displayName(item.localPath))
                ?: "application/octet-stream"

            val result = runCatching {
                target.upload(item.localPath, folder, mime) { p -> onProgress(completed, pending.size, p) }
            }

            result.fold(
                onSuccess = {
                    db.uploadQueueQueries.markDone(now(), item.id)
                    uploaded++
                },
                onFailure = { cause ->
                    // Auth is broken for every item, so stop rather than burning
                    // through the queue marking everything failed.
                    if (cause is ReauthRequiredException) {
                        db.uploadQueueQueries.markRetry(cause.message, item.id)
                        return Stats(uploaded, skipped, failed, cause.message)
                    }

                    val retryable = (cause as? DriveApiException)?.retryable ?: true
                    if (retryable && item.attempts + 1 < MAX_ATTEMPTS) {
                        // Back to QUEUED so the next pass picks it up.
                        db.uploadQueueQueries.markRetry(cause.message, item.id)
                    } else {
                        db.uploadQueueQueries.markFailed(cause.message, now(), item.id)
                        failed++
                    }
                },
            )
            completed++
            onProgress(completed, pending.size, 1f)
        }

        return Stats(uploaded, skipped, failed)
    }

    /**
     * Gives FAILED items for [targetSourceId] a fresh set of attempts.
     *
     * Called from the manual "Sync now" action only. FAILED is otherwise
     * terminal — the scanner never re-offers an item that has a queue row —
     * so without this, a photo that exhausted its attempts (or hit a
     * non-retryable error) would silently never sync. Periodic passes do
     * not call this: a permanently failing item should not burn a fresh
     * set of attempts every six hours unasked.
     */
    fun requeueFailed(targetSourceId: String) {
        db.uploadQueueQueries.requeueFailedForTarget(targetSourceId)
    }

    /** Items still waiting to upload, for deciding whether to run another pass. */
    fun pendingCount(): Long =
        db.uploadQueueQueries.countByState("QUEUED").executeAsOne()

    /** Counts by state, for the accounts/status UI. */
    fun countByState(state: String): Long =
        db.uploadQueueQueries.countByState(state).executeAsOne()

    /**
     * Queue counts for one cloud target, for the sources screen's sync status.
     *
     * RUNNING is folded into [QueueStatus.queued] rather than given its own
     * field: with [runMutex] there is at most one RUNNING row across the whole
     * app at a time, and the card only needs "is work still outstanding", not
     * which single item is mid-upload.
     */
    fun queueStatus(
        targetSourceId: String,
        localSourceIds: List<String> = emptyList(),
    ): QueueStatus = QueueStatus(
        queued = db.uploadQueueQueries.countByStateForTarget(targetSourceId, "QUEUED").executeAsOne() +
            db.uploadQueueQueries.countByStateForTarget(targetSourceId, "RUNNING").executeAsOne(),
        failed = db.uploadQueueQueries.countByStateForTarget(targetSourceId, "FAILED").executeAsOne(),
        // Local photos the scanner has not queued yet. Without this the UI
        // said "Up to date" whenever the queue happened to be empty, even
        // with a backlog the scanner had not reached.
        unqueued = localSourceIds.sumOf { localId ->
            db.uploadQueueQueries.countUnqueuedLocalItems(localId, targetSourceId).executeAsOne()
        },
    )

    data class QueueStatus(
        val queued: Long = 0,
        val failed: Long = 0,
        /** Local photos not yet offered to this target by the scanner. */
        val unqueued: Long = 0,
    ) {
        val isSyncing: Boolean get() = queued > 0

        /** Only true when there is genuinely nothing left to sync. */
        val isUpToDate: Boolean get() = queued == 0L && failed == 0L && unqueued == 0L
    }

    /** True when this content already reached the cloud. */
    private fun isAlreadyUploaded(sha256: String, targetSourceId: String): Boolean =
        db.uploadQueueQueries.selectDoneByHash(sha256, targetSourceId).executeAsOneOrNull() != null

    /**
     * Builds the `PhotoHub/YYYY/MM` destination from capture time.
     *
     * Date-based foldering keeps any single folder small, which matters because
     * cloud UIs and APIs both degrade on folders with tens of thousands of
     * children. The device-local zone is used so a photo files under the month
     * the user took it in, not a UTC-shifted one.
     */
    internal fun remoteFolderFor(
        epochMs: Long,
        local: String,
        root: String,
        zone: TimeZone = TimeZone.currentSystemDefault(),
    ): String {
        val source = if (epochMs > 0) {
            epochMs
        } else {
            // Fall back to the file's own mtime before giving up on a date.
            // Only a real path has an mtime available here; a content URI
            // falls through to "now", which is correct enough for foldering.
            runCatching { fileSystem.metadata(toPath(local)).lastModifiedAtMillis }
                .getOrNull() ?: now()
        }
        val dt = Instant.fromEpochMilliseconds(source).toLocalDateTime(zone)
        val month = dt.monthNumber.toString().padStart(2, '0')
        return "$root/${dt.year}/$month"
    }

    private fun toPath(value: String): Path = with(okio.Path.Companion) { value.toPath() }

    companion object {
        const val DEFAULT_ROOT = "PhotoHub"

        /** Transient failures get a few passes before being written off. */
        const val MAX_ATTEMPTS = 5

        /** Default pacing cap; the user-facing setting overrides this. */
        const val DEFAULT_MAX_UPLOADS_PER_HOUR = 300
    }
}
