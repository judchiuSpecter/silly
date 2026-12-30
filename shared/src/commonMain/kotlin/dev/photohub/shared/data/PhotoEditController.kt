package dev.photohub.shared.data

import dev.photohub.shared.db.MediaItem
import dev.photohub.shared.model.EditedMedia
import dev.photohub.shared.model.PhotoEditEstimate
import dev.photohub.shared.model.PhotoEditOptions
import dev.photohub.shared.model.RemoteMedia
import dev.photohub.shared.platform.cacheDir
import dev.photohub.shared.platform.fileSystem
import dev.photohub.shared.platform.renderEditedImage
import dev.photohub.shared.platform.sha256OfFile
import dev.photohub.shared.source.SourceRegistry
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.Path
import java.io.File
import java.util.UUID

/**
 * Explicit Edit action: re-encode photos as JPEG, optionally scaling them, and
 * overwrite the source copy in place.
 *
 * Nothing here runs automatically. An edit is only started from a user dialog,
 * and every source implementation verifies the new bytes before discarding the
 * old ones. The index row is rewritten afterwards so a changed remote id,
 * filename, MIME type or size is reflected immediately in the timeline.
 */
class PhotoEditController(
    private val repository: MediaRepository,
    private val sources: SourceRegistry,
    private val networkAllowed: () -> Boolean = { true },
) {

    data class State(
        val running: Boolean = false,
        val message: String? = null,
        val estimating: Boolean = false,
        /** Options used for [estimate]; the dialog ignores stale results. */
        val estimateKey: String? = null,
        val estimateOptions: PhotoEditOptions? = null,
        val estimate: PhotoEditEstimate? = null,
        val estimateError: String? = null,
    )

    /** Counts for one batch, shown after the run finishes. */
    data class Outcome(
        val succeeded: Int = 0,
        val failed: Int = 0,
    ) {
        val text: String
            get() = when {
                failed == 0 -> "Edited $succeeded item(s)."
                succeeded == 0 -> "Failed: $failed item(s). Originals were kept."
                else -> "Edited $succeeded item(s); $failed failed. Failed originals were kept."
            }
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    // Edits touch remote originals and can take minutes for large HEIC files.
    // They must outlive the dialog that started them.
    //
    // Last-resort guard: a source throwing instead of returning
    // Result.failure would otherwise crash the app from a background
    // dispatcher with no UI feedback at all.
    private val crashGuard = CoroutineExceptionHandler { _, t ->
        _state.value = State(message = "Edit failed: ${t.message ?: t::class.simpleName}")
    }
    private val actionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + crashGuard)
    private var actionJob: Job? = null
    private var estimateJob: Job? = null

    fun requestEdit(
        items: List<MediaItem>,
        options: PhotoEditOptions,
        sourceRefs: Map<String, String> = emptyMap(),
        onComplete: () -> Unit = {},
    ) {
        if (actionJob?.isActive == true || _state.value.running) return
        actionJob = actionScope.launch {
            edit(items, options, sourceRefs)
            withContext(Dispatchers.Main) { onComplete() }
        }
    }

    /** Debounced estimate for the dialog; a superseded slider value is discarded. */
    fun requestEstimate(item: MediaItem, options: PhotoEditOptions, sourceRef: String? = null) {
        estimateJob?.cancel()
        val key = estimateKey(item, options)
        estimateJob = actionScope.launch {
            delay(ESTIMATE_DEBOUNCE_MS)
            val current = _state.value
            _state.value = current.copy(
                estimating = true,
                estimateKey = key,
                estimateOptions = options,
                estimateError = null,
            )
            // estimate() already converts failures into a Result; wrapping it in
            // another runCatching would nest Results and leave the dialog empty.
            val result = estimate(item, options, sourceRef)
            withContext(Dispatchers.Main) {
                if (_state.value.estimateKey == key) {
                    _state.value = _state.value.copy(
                        estimating = false,
                        estimate = result.getOrNull(),
                        estimateError = result.exceptionOrNull()?.message,
                    )
                }
            }
        }
    }

    fun clearEstimate() {
        estimateJob?.cancel()
        _state.value = _state.value.copy(
            estimating = false,
            estimateKey = null,
            estimateOptions = null,
            estimate = null,
            estimateError = null,
        )
    }

    fun clearMessage() {
        _state.value = _state.value.copy(message = null)
    }

    suspend fun edit(
        items: List<MediaItem>,
        options: PhotoEditOptions,
        sourceRefs: Map<String, String> = emptyMap(),
    ): Result<Outcome> {
        if (_state.value.running) return Result.failure(IllegalStateException("Another photo action is already running"))
        if (!options.hasChanges) {
            return Result.failure(IllegalArgumentException("Choose JPG conversion or a size reduction"))
        }
        if (items.any { it.isVideo == 1L || !it.mimeType.startsWith("image/") }) {
            return Result.failure(IllegalArgumentException("Videos cannot be edited"))
        }

        _state.value = State(running = true)
        var outcome = Outcome()
        var lastMessage: String? = null
        val workDir = cacheDir / EDIT_DIR

        try {
            for (item in items.distinctBy { it.id }) {
                val config = repository.sourceById(item.sourceId)
                val source = config?.let { sources.create(it) }
                if (config == null || source == null || !source.canEdit) {
                    outcome = outcome.copy(failed = outcome.failed + 1)
                    lastMessage = "${item.displayName}: source cannot be edited"
                    continue
                }

                publish(outcome, "Editing ${item.displayName}…")
                var downloaded: Path? = null
                var rendered: Path? = null
                try {
                    runCatching { fileSystem.createDirectories(workDir) }

                    val resolved = resolveSourceRef(item, sourceRefs[item.id], source, config.type)
                    if (resolved == null) {
                        lastMessage = "Could not open ${item.displayName}"
                        outcome = outcome.copy(failed = outcome.failed + 1)
                        continue
                    }
                    downloaded = resolved.second

                    val outputName = editedName(item.displayName, item.mimeType, options)
                    rendered = workDir / "${UUID.randomUUID()}-${safeName(outputName)}.jpg"
                    val image = renderEditedImage(
                        resolved.first,
                        rendered,
                        options,
                        item.dateTaken,
                    ).getOrElse { throw it }
                    val hash = sha256OfFile(rendered.toString())

                    val edited = EditedMedia(
                        localPath = rendered.toString(),
                        displayName = outputName,
                        mimeType = JPEG_MIME,
                        sizeBytes = image.sizeBytes,
                        width = image.width,
                        height = image.height,
                        contentHash = hash,
                        dateTakenEpochMs = item.dateTaken,
                    )

                    val replaced = source.replaceEdited(item.toRemoteMedia(), edited)
                        .getOrElse { throw it }
                    if (replaced.remoteId.isBlank()) error("Source returned no id for ${item.displayName}")

                    // The source owns the remote write, but the index must never
                    // move a photo off its original day because of a metadata
                    // mismatch. Keep the original date as the authoritative one.
                    val indexed = replaced.copy(
                        displayName = edited.displayName,
                        mimeType = JPEG_MIME,
                        isVideo = false,
                        sizeBytes = edited.sizeBytes,
                        width = edited.width,
                        height = edited.height,
                        dateTakenEpochMs = item.dateTaken,
                        contentHash = edited.contentHash,
                    )
                    repository.replaceEditedMedia(item.id, indexed, config, System.currentTimeMillis())
                    clearStaleCaches(item, indexed)
                    outcome = outcome.copy(succeeded = outcome.succeeded + 1)
                } catch (t: Throwable) {
                    outcome = outcome.copy(failed = outcome.failed + 1)
                    lastMessage = "Could not edit ${item.displayName}: ${t.message ?: "unknown error"}"
                } finally {
                    for (temp in listOfNotNull(downloaded, rendered)) {
                        if (temp.toString() != item.remoteId) runCatching { fileSystem.delete(temp) }
                    }
                }
            }
        } finally {
            _state.value = State(
                message = listOfNotNull(outcome.text, lastMessage).joinToString(" "),
            )
        }
        return Result.success(outcome)
    }

    suspend fun estimate(
        item: MediaItem,
        options: PhotoEditOptions,
        sourceRef: String? = null,
    ): Result<PhotoEditEstimate> = runCatching {
        if (!options.hasChanges) {
            return@runCatching PhotoEditEstimate(
                originalBytes = item.sizeBytes,
                estimatedBytes = item.sizeBytes,
                originalWidth = item.width?.toInt(),
                originalHeight = item.height?.toInt(),
                outputWidth = item.width?.toInt(),
                outputHeight = item.height?.toInt(),
            )
        }
        if (item.isVideo == 1L || !item.mimeType.startsWith("image/")) {
            error("Videos cannot be edited")
        }

        val config = repository.sourceById(item.sourceId)
        val source = config?.let { sources.create(it) }
            ?: error("${item.displayName}'s source is not available")
        var downloaded: Path? = null
        var rendered: Path? = null
        try {
            runCatching { fileSystem.createDirectories(cacheDir / EDIT_DIR) }
            val resolved = resolveSourceRef(item, sourceRef, source, config.type)
                ?: error("Could not open ${item.displayName}")
            downloaded = resolved.second
            rendered = cacheDir / EDIT_DIR / "${UUID.randomUUID()}-estimate.jpg"
            val image = renderEditedImage(
                resolved.first,
                rendered,
                options,
                item.dateTaken,
            ).getOrElse { throw it }
            PhotoEditEstimate(
                originalBytes = item.sizeBytes,
                estimatedBytes = image.sizeBytes,
                originalWidth = image.originalWidth,
                originalHeight = image.originalHeight,
                outputWidth = image.width,
                outputHeight = image.height,
            )
        } finally {
            for (temp in listOfNotNull(downloaded, rendered)) {
                if (temp.toString() != item.remoteId) runCatching { fileSystem.delete(temp) }
            }
        }
    }

    /**
     * Picks the most local ref available: the fullscreen viewer's already loaded
     * original first, then a cached original, then the device file/content URI.
     * Only a remote item with no local bytes is downloaded, into a temp file the
     * caller deletes.
     */
    private suspend fun resolveSourceRef(
        item: MediaItem,
        explicit: String?,
        source: dev.photohub.shared.source.MediaSource,
        type: dev.photohub.shared.model.SourceType,
    ): Pair<String, Path?>? {
        explicit?.takeIf { it.isNotBlank() }?.let { return it to null }
        item.originalCachePath?.takeIf { it.isNotBlank() && File(it).isFile }?.let { return it to null }

        if (type == dev.photohub.shared.model.SourceType.LOCAL) {
            val localRef = item.remoteThumbUrl?.takeIf { it.startsWith("content://") }
                ?: item.remoteId
            if (localRef.startsWith("content://") || File(localRef).isFile) return localRef to null
        }

        if (!networkAllowed()) return null
        val temp = cacheDir / EDIT_DIR / "${UUID.randomUUID()}-source.bin"
        val downloaded = source.downloadOriginal(item.toRemoteMedia(), temp).getOrNull() ?: return null
        return downloaded.toString() to temp
    }

    /** Removes stale cached pixels without touching a source's real file. */
    private fun clearStaleCaches(item: MediaItem, replacement: RemoteMedia) {
        val keep = setOfNotNull(
            item.remoteId,
            item.remoteThumbUrl,
            replacement.remoteId,
            replacement.thumbnailUrl,
        )
        for (path in listOf(item.thumbCachePath, item.originalCachePath)) {
            val cached = path?.takeIf { it.isNotBlank() } ?: continue
            if (cached in keep) continue
            runCatching { File(cached).delete() }
        }
    }

    private fun publish(outcome: Outcome, message: String) {
        _state.value = State(running = true, message = message)
    }

    private fun estimateKey(item: MediaItem, options: PhotoEditOptions): String =
        "${item.id}|${item.sizeBytes}|${item.dateTaken}|${options.convertToJpg}|${options.reduceSize}|" +
            "${options.percent}|${options.rotateQuarterTurns}"

    private fun editedName(current: String, mimeType: String, options: PhotoEditOptions): String {
        if (!options.convertToJpg && mimeType == JPEG_MIME) return current
        val base = current.substringBeforeLast('.').takeIf { it.isNotBlank() } ?: "photo"
        return "$base.jpg"
    }

    private fun safeName(name: String): String = name.map { c ->
        if (c.isLetterOrDigit() || c in ".-_") c else '_'
    }.joinToString("").take(80).ifBlank { "photo" }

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

    private companion object {
        const val EDIT_DIR = "edits"
        const val JPEG_MIME = "image/jpeg"
        const val ESTIMATE_DEBOUNCE_MS = 350L
    }
}
