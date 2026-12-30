package dev.photohub.shared.data

import dev.photohub.shared.db.PhotoHubDatabase
import dev.photohub.shared.model.SourceType

/**
 * Finds indexed local photos that have not been queued for upload yet.
 *
 * Camera upload is defined against PhotoHub's own index rather than by watching
 * the filesystem: the indexer already knows every local photo, so a scan is a
 * database query instead of a directory walk. That also means upload picks up
 * anything that appeared while the app was not running, including photos from
 * before PhotoHub was installed.
 *
 * Uploads are always a **copy** — see DESIGN.md §8.5. Nothing is deleted
 * locally or remotely.
 */
class CameraUploadScanner(
    private val db: PhotoHubDatabase,
    private val repository: MediaRepository,
    private val uploads: UploadManager,
) {
    data class Result(
        val queued: Int = 0,
        /** Items whose bytes could not be read, or already queued. */
        val skipped: Int = 0,
        /** Set when the scan did not run; nothing was changed. */
        val reason: String? = null,
    )

    /**
     * Queues up to [limit] not-yet-uploaded local items.
     *
     * Bounded per pass because enqueueing hashes each file, and a first run on a
     * large library would otherwise hold a background worker for a very long
     * time. Later passes continue where this one stopped.
     */
    suspend fun scan(limit: Long = DEFAULT_LIMIT): Result {
        val target = repository.uploadTarget()
            ?: return Result(reason = "No cloud account is set as the upload target.")

        if (!target.enabled) {
            return Result(reason = "${target.displayName} is disconnected.")
        }

        // Uploading from one cloud to another is not the feature; only
        // device-local photos are camera-upload candidates.
        val localSourceIds = repository.allSources()
            .filter { it.type == SourceType.LOCAL }
            .map { it.id }
        if (localSourceIds.isEmpty()) return Result(reason = "No local source is configured.")

        var queued = 0
        var skipped = 0

        for (sourceId in localSourceIds) {
            // Page through candidates until [limit] are actually queued or
            // the source is exhausted. A single bounded fetch starves: items
            // that cannot be queued (unreadable bytes) stay "unqueued" and
            // would be re-picked at the head of every pass, so older photos
            // behind them never got a slot. Queued items leave the candidate
            // set as they are enqueued, so the offset only advances past
            // the items that were skipped and therefore remain in it.
            var offset = 0L
            while (queued < limit) {
                val batchSize = limit - queued
                val candidates = db.uploadQueueQueries
                    .selectUnqueuedLocalItems(sourceId, target.id, batchSize, offset)
                    .executeAsList()
                if (candidates.isEmpty()) break

                var skippedInBatch = 0
                for (candidate in candidates) {
                    // Prefer the content URI / local URI the indexer recorded, since
                    // on Android that is the only reference that can be opened.
                    val ref = candidate.remoteThumbUrl ?: candidate.remoteId

                    val result = uploads.enqueueRef(
                        ref = ref,
                        targetSourceId = target.id,
                        // Folder is derived from capture time, not from when the
                        // upload happens, so a backlog still files by the right month.
                        remoteFolder = uploads.remoteFolderFor(
                            epochMs = candidate.dateTaken,
                            local = ref,
                            root = UploadManager.DEFAULT_ROOT,
                        ),
                    )
                    when (result) {
                        UploadManager.EnqueueResult.QUEUED -> queued++
                        UploadManager.EnqueueResult.SKIPPED_RECORDED -> skipped++
                        UploadManager.EnqueueResult.SKIPPED_UNRECORDED -> {
                            skipped++
                            // Still in the candidate set; page past it.
                            skippedInBatch++
                        }
                    }
                }
                offset += skippedInBatch
                // A short batch means the candidate set is exhausted; a full
                // batch of skips still advances via the offset.
                if (candidates.size < batchSize) break
            }

            if (queued >= limit) break
        }

        return Result(queued = queued, skipped = skipped)
    }

    private companion object {
        /** One pass hashes this many files at most; the next pass continues. */
        const val DEFAULT_LIMIT = 200L
    }
}
