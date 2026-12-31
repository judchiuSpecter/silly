package dev.photohub.shared.data

import dev.photohub.shared.db.MediaItem
import dev.photohub.shared.model.RemoteMedia
import dev.photohub.shared.model.SourceType
import dev.photohub.shared.platform.cacheDir
import dev.photohub.shared.platform.fileSystem
import dev.photohub.shared.platform.isUnmeteredNetwork
import dev.photohub.shared.platform.sha256OfFile
import dev.photohub.shared.source.MediaSource
import dev.photohub.shared.source.SourceRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import okio.Path
import okio.Path.Companion.toPath
import java.util.UUID

/**
 * Explicit, user-triggered Delete/Move actions for timeline items.
 *
 * These are deliberately separate from sync: nothing here runs automatically.
 * [delete] is a soft-delete — it only sets [MediaItem.trashedAt], so an item
 * can be undone from Settings > Trash for [TRASH_RETENTION_MS] before it is
 * gone for good. [deleteForever] is the real, irreversible removal from the
 * owning source: it is what Trash's "Delete Forever" button calls, and what
 * [purgeExpired] calls automatically once an item's window has elapsed. Move
 * first copies the original to the destination chosen for this operation,
 * verifies the bytes, and only then deletes the source copy and the local
 * index row. Any failed step keeps the original and the index row, so a retry
 * is always safe.
 */
class PhotoActionsController(
    private val repository: MediaRepository,
    private val sources: SourceRegistry,
    private val networkAllowed: () -> Boolean = { isUnmeteredNetwork() },
) {

    data class State(
        val running: Boolean = false,
        val message: String? = null,
    )

    /** Counts for one batch action, shown after the run finishes. */
    data class Outcome(
        val succeeded: Int = 0,
        val failed: Int = 0,
    ) {
        val text: String
            get() = when {
                failed == 0 -> "Done: $succeeded item(s)."
                succeeded == 0 -> "Failed: $failed item(s). Originals were kept."
                else -> "$succeeded item(s) done, $failed failed. Failed originals were kept."
            }
    }

    /** Most recent failure detail, kept so the final summary does not hide it. */
    private var lastMessage: String? = null

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    // Deletes and moves touch remote originals and can take minutes. They must
    // outlive the composable that started them — a dialog dismiss or rotation
    // used to cancel the job mid-batch and leave the source copy behind.
    //
    // The handler is a last resort: every known failure path already reports
    // through [State.message], but a source implementation that throws
    // instead of returning Result.failure would otherwise crash the whole
    // app from a background dispatcher with no UI feedback at all.
    private val crashGuard = CoroutineExceptionHandler { _, t ->
        lastMessage = t.message
        _state.value = State(message = "Action failed: ${t.message ?: t::class.simpleName}")
    }
    private val actionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + crashGuard)
    private var actionJob: Job? = null

    /** Starts a delete outside Compose's scope; ignored if one is already running. */
    fun requestDelete(items: List<MediaItem>, onComplete: () -> Unit = {}) {
        if (actionJob?.isActive == true || _state.value.running) return
        actionJob = actionScope.launch {
            delete(items)
            withContext(Dispatchers.Main) { onComplete() }
        }
    }

    /** Starts a permanent delete (from Trash) outside Compose's scope. */
    fun requestDeleteForever(items: List<MediaItem>, onComplete: () -> Unit = {}) {
        if (actionJob?.isActive == true || _state.value.running) return
        actionJob = actionScope.launch {
            deleteForever(items)
            withContext(Dispatchers.Main) { onComplete() }
        }
    }

    /** Starts a move outside Compose's scope; ignored if one is already running. */
    fun requestMove(items: List<MediaItem>, destinationId: String, onComplete: () -> Unit = {}) {
        if (actionJob?.isActive == true || _state.value.running) return
        actionJob = actionScope.launch {
            move(items, destinationId)
            withContext(Dispatchers.Main) { onComplete() }
        }
    }

    fun clearMessage() {
        lastMessage = null
        _state.value = State()
    }

    /**
     * Soft-deletes: marks each item trashed and hides it from the timeline.
     * Nothing is sent to the source yet, so this is always instant and
     * offline-safe, and always "succeeds" for a known item. Undo it from
     * Settings > Trash, or wait out [TRASH_RETENTION_MS] for [purgeExpired]
     * to finish the job via [deleteForever].
     */
    suspend fun delete(items: List<MediaItem>): Result<Outcome> {
        if (_state.value.running) return alreadyRunning()
        lastMessage = null
        _state.value = State(running = true)
        val distinct = items.distinctBy { it.id }
        repository.markTrashed(distinct.map { it.id }, Clock.System.now().toEpochMilliseconds())
        val outcome = Outcome(succeeded = distinct.size)
        _state.value = finishedState(outcome)
        return Result.success(outcome)
    }

    /** Brings a trashed item back into the timeline; a no-op if it was not trashed. */
    fun restore(item: MediaItem) = repository.restoreFromTrash(item.id)

    /**
     * On-device originals that already have a confirmed copy on at least one
     * cloud source, for the Settings "free up space" card's count. Same set
     * [deleteCloudBackedLocalCopies] would act on.
     */
    fun cloudBackedLocalItems(): List<MediaItem> = repository.localCloudBackedItems()

    /**
     * Soft-deletes every on-device original that already has a copy on at
     * least one cloud source — "remove photos already backed up" from
     * Settings. Reuses [delete]: same Trash window and undo path as deleting
     * from the timeline, just batched and pre-filtered to cloud-backed items.
     */
    suspend fun deleteCloudBackedLocalCopies(): Result<Outcome> {
        val items = repository.localCloudBackedItems()
        if (items.isEmpty()) return Result.success(Outcome())
        return delete(items)
    }

    /** Starts [deleteCloudBackedLocalCopies] outside Compose's scope. */
    fun requestDeleteCloudBackedLocalCopies(onComplete: () -> Unit = {}) {
        if (actionJob?.isActive == true || _state.value.running) return
        actionJob = actionScope.launch {
            deleteCloudBackedLocalCopies()
            withContext(Dispatchers.Main) { onComplete() }
        }
    }

    /** Everything currently in Trash, most-recently-trashed first. */
    fun trashedItems(): List<MediaItem> = repository.trashedItems()

    /**
     * Deletes the source copy and the index row for good. This is the real
     * delete: it is what [delete] used to do directly, now reached only via
     * Trash's "Delete Forever" or the daily [purgeExpired] sweep.
     */
    suspend fun deleteForever(items: List<MediaItem>): Result<Outcome> {
        if (_state.value.running) return alreadyRunning()
        lastMessage = null
        _state.value = State(running = true)
        var outcome = Outcome()

        try {
            for (item in items.distinctBy { it.id }) {
                val config = repository.sourceById(item.sourceId)
                if (config == null) {
                    outcome = outcome.copy(failed = outcome.failed + 1)
                    continue
                }
                val source = sources.create(config)
                if (source == null || !source.canDelete) {
                    outcome = outcome.copy(failed = outcome.failed + 1)
                    publish(outcome, "${item.displayName}: source cannot be deleted from")
                    continue
                }

                val deleted = runCatching { source.delete(item.toRemoteMedia()) }
                    .getOrElse { Result.failure(it) }
                if (deleted.isSuccess) {
                    finishRemoval(item)
                    outcome = outcome.copy(succeeded = outcome.succeeded + 1)
                } else {
                    outcome = outcome.copy(failed = outcome.failed + 1)
                    publish(
                        outcome,
                        "Could not delete ${item.displayName} from ${config.displayName}: " +
                            (deleted.exceptionOrNull()?.message ?: "unknown error"),
                    )
                }
            }
        } finally {
            _state.value = finishedState(outcome)
        }
        return Result.success(outcome)
    }

    /**
     * Daily sweep: finds everything trashed more than [TRASH_RETENTION_MS]
     * ago and actually removes it via [deleteForever]. A failure (source
     * offline, revoked token) leaves the row trashed so the next sweep
     * retries it; it is not resurrected into the timeline.
     */
    suspend fun purgeExpired(): Result<Outcome> {
        if (_state.value.running) return alreadyRunning()
        val cutoff = Clock.System.now().toEpochMilliseconds() - TRASH_RETENTION_MS
        val expired = repository.expiredTrash(cutoff)
        if (expired.isEmpty()) return Result.success(Outcome())
        return deleteForever(expired)
    }

    /**
     * Moves items to the destination chosen for this operation. Requires Wi-Fi
     * on Android: copies full originals and deletes source copies only after
     * verification.
     */
    suspend fun move(items: List<MediaItem>, destinationId: String): Result<Outcome> {
        if (_state.value.running) return alreadyRunning()
        if (!networkAllowed()) return fail("Connect to Wi-Fi before moving.")

        val targetConfig = repository.sourceById(destinationId)
            ?: return fail("That move destination is no longer available.")
        if (!targetConfig.enabled || items.any { it.sourceId == destinationId }) {
            return fail("Choose a destination other than the source of these items.")
        }
        val targetSource = sources.create(targetConfig)
            ?: return fail("${targetConfig.displayName} is not available right now.")
        if (!targetSource.canUpload) {
            return fail("${targetConfig.displayName} cannot receive moved photos.")
        }

        lastMessage = null
        _state.value = State(running = true)
        var outcome = Outcome()
        val workDir = cacheDir / "archive-in"

        try {
            for (item in items.distinctBy { it.id }) {
                val sourceConfig = repository.sourceById(item.sourceId)
                if (sourceConfig == null || sourceConfig.id == targetConfig.id) {
                    outcome = outcome.copy(failed = outcome.failed + 1)
                    continue
                }
                val source = sources.create(sourceConfig)
                if (source == null || !source.canDelete) {
                    outcome = outcome.copy(failed = outcome.failed + 1)
                    publish(outcome, "${item.displayName}: source cannot be moved from")
                    continue
                }

                publish(outcome, "Moving ${item.displayName} to ${targetConfig.displayName}…")
                val localFile = workDir / "${UUID.randomUUID()}-${ArchivePaths.fileName(item.displayName, item.id)}"
                val verifyFile = workDir / "${UUID.randomUUID()}-verify.bin"

                val copied = try {
                    runCatching { fileSystem.createDirectories(workDir) }
                    val downloaded = source.downloadOriginal(item.toRemoteMedia(), localFile)
                    if (downloaded.isFailure) {
                        publish(
                            outcome,
                            "Could not download ${item.displayName}: " +
                                (downloaded.exceptionOrNull()?.message ?: "unknown error"),
                        )
                        false
                    } else {
                        val working = downloaded.getOrThrow()
                        val remoteFolder = ArchivePaths.relativeFolder(sourceConfig.type, item.dateTaken)
                        val uploaded = targetSource.upload(working, remoteFolder)
                        if (uploaded.isFailure) {
                            publish(
                                outcome,
                                "Could not copy ${item.displayName} to ${targetConfig.displayName}: " +
                                    (uploaded.exceptionOrNull()?.message ?: "unknown error"),
                            )
                            false
                        } else {
                            // The NAS writer reads its own copy back before returning.
                            // Other targets are checked here by hashing a fresh read.
                            val verified = targetConfig.type == SourceType.NAS_ARCHIVE ||
                                verifyCopy(targetSource, uploaded.getOrThrow(), working, verifyFile)
                            if (!verified) {
                                publish(outcome, "Moved copy of ${item.displayName} failed verification; original kept.")
                                runCatching { targetSource.delete(uploaded.getOrThrow()) }
                                false
                            } else {
                                val deleted = runCatching { source.delete(item.toRemoteMedia()) }
                                    .getOrElse { Result.failure(it) }
                                if (deleted.isSuccess) {
                                    true
                                } else {
                                    publish(
                                        outcome,
                                        "Copied ${item.displayName} to ${targetConfig.displayName} but could not " +
                                            "remove it from ${sourceConfig.displayName}: " +
                                            (deleted.exceptionOrNull()?.message ?: "unknown error"),
                                    )
                                    false
                                }
                            }
                        }
                    }
                } finally {
                    // Local desktop sources return the original path rather than a
                    // temp copy; never delete that when cleaning up.
                    if (localFile != item.remoteId.toPathOrNull()) {
                        runCatching { fileSystem.delete(localFile) }
                    }
                    runCatching { fileSystem.delete(verifyFile) }
                }

                if (copied) {
                    finishRemoval(item)
                    outcome = outcome.copy(succeeded = outcome.succeeded + 1)
                } else {
                    outcome = outcome.copy(failed = outcome.failed + 1)
                }
            }
        } finally {
            _state.value = finishedState(outcome)
        }
        return Result.success(outcome)
    }

    /** Re-downloads the moved copy and compares SHA-256 with the local original. */
    private suspend fun verifyCopy(
        target: MediaSource,
        uploaded: RemoteMedia,
        working: Path,
        verifyFile: Path,
    ): Boolean {
        val expected = sha256OfFile(working.toString()) ?: return false
        val readback = target.downloadOriginal(uploaded, verifyFile)
        if (readback.isFailure) return false
        val actual = sha256OfFile(readback.getOrThrow().toString()) ?: return false
        return expected == actual
    }

    /** Drops cached pixels too — otherwise a removed item keeps wasting space. */
    private fun finishRemoval(item: MediaItem) {
        repository.deleteMedia(item.id)
        for (path in listOf(item.thumbCachePath, item.originalCachePath)) {
            path?.takeIf { it.isNotBlank() }?.let { cached ->
                runCatching { fileSystem.delete(cached.toPath()) }
            }
        }
    }

    private fun publish(outcome: Outcome, message: String) {
        lastMessage = message
        _state.value = State(running = true, message = message)
    }

    private fun alreadyRunning(): Result<Outcome> = fail("Another photo action is already running")

    private fun fail(message: String): Result<Outcome> {
        lastMessage = message
        _state.value = State(message = message)
        return Result.failure(IllegalStateException(message))
    }

    private fun MediaItem.toRemoteMedia() = RemoteMedia(
        remoteId = remoteId,
        displayName = displayName,
        mimeType = mimeType,
        isVideo = isVideo == 1L,
        sizeBytes = sizeBytes,
        dateTakenEpochMs = dateTaken,
        width = width?.toInt(),
        height = height?.toInt(),
        thumbnailUrl = remoteThumbUrl,
        contentHash = contentHash,
    )

    private fun String.toPathOrNull(): Path? = runCatching { toPath() }.getOrNull()

    private fun finishedState(outcome: Outcome): State = State(
        message = listOfNotNull(outcome.text, lastMessage).joinToString(" "),
    )

    companion object {
        /** How long a soft-deleted item can be restored from Trash before the sweep purges it. */
        const val TRASH_RETENTION_MS: Long = 24 * 60 * 60 * 1000L
    }
}
