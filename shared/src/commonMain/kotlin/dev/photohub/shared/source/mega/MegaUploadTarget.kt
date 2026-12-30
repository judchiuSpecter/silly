package dev.photohub.shared.source.mega

import dev.carlsen.mega.model.Node
import dev.carlsen.mega.util.CancellationToken
import dev.photohub.shared.auth.MegaAccountFactory.Account
import dev.photohub.shared.data.RemoteFileInfo
import dev.photohub.shared.data.UploadTarget
import dev.photohub.shared.platform.cacheDir
import dev.photohub.shared.platform.displayName
import dev.photohub.shared.platform.fileSize
import dev.photohub.shared.platform.fileSystem
import dev.photohub.shared.platform.materializeLocalFile
import kotlinx.io.buffered
import kotlinx.io.files.Path as KxPath
import kotlinx.io.files.SystemFileSystem
import java.util.UUID

/**
 * Adapts a MEGA account to the queue's [UploadTarget].
 *
 * Uploads are copies: the camera file is only read. Folders are created on
 * demand with `YYYY/MM` under PhotoHub, matching the Drive layout, and a
 * temporary copy is used when Android supplies a content URI instead of a path.
 *
 * Files uploaded from a real desktop path also get an entry in the
 * `photohub-dates.json` sidecar (see [MegaDateManifest]), because MEGA cannot
 * stamp a node with its capture date. That write is best-effort and skipped
 * for temporary materialisations (Android content URIs, Move's download
 * cache), whose mtimes are "just now" and would corrupt real dates.
 */
class MegaUploadTarget(
    private val account: Account,
) : UploadTarget {

    override val sourceId: String get() = account.sourceId

    /**
     * Walks the whole account tree once and returns every file's name+size.
     *
     * MEGA's SDK has already loaded the whole tree into memory (see the
     * matching comment on [dev.photohub.shared.source.mega.MegaSource.list]),
     * so this is a single in-memory walk, not a paginated network call — one
     * walk per drain pass either way, which is what matters for cost.
     */
    override suspend fun listExisting(): List<RemoteFileInfo>? = runCatching {
        val fs = account.mega.getFileSystem()
        val excluded = setOfNotNull(fs.trash?.hash, fs.inbox?.hash)
        val seen = HashSet<String>()
        val items = mutableListOf<RemoteFileInfo>()

        suspend fun walk(node: Node) {
            if (!seen.add(node.hash) || node.hash in excluded) return
            if (node.isFile) {
                items += RemoteFileInfo(node.name, node.size)
            } else {
                for (child in account.mega.getChildren(node)) walk(child)
            }
        }

        val roots = listOfNotNull(fs.root) + fs.sroots
        for (root in roots) walk(root)
        items
    }.getOrNull()

    override suspend fun upload(
        local: String,
        remoteFolder: String,
        mimeType: String,
        onProgress: (Float) -> Unit,
    ): String {
        val size = fileSize(local) ?: error("Cannot determine size of $local")
        val materialized = materializeLocalFile(local)
        try {
            val destination = ensureFolder(remoteFolder)
            val name = displayName(local)

            // A retry only reaches here after the previous attempt's exception
            // propagated as a failure — which also happens when MEGA received
            // and stored the file but the client lost the connection before
            // seeing confirmation. Without this check, that retry re-uploads
            // and leaves two identical files in the folder; the local queue
            // has no record of the first one succeeding, so its own dedupe
            // (by content hash) never catches it either. See the matching fix
            // in DriveUploader.upload().
            val captureEpochMs = captureEpochOf(materialized.path, materialized.isTemporary)
            account.mega.getChildren(destination)
                .firstOrNull { it.isFile && it.name == name && it.size == size }
                ?.let { existing ->
                    recordCaptureDate(name, captureEpochMs)
                    onProgress(1f)
                    return existing.hash
                }

            val source = SystemFileSystem.source(KxPath(materialized.path.toString())).buffered()
            val node = account.mega.uploadFile(
                destNode = destination,
                name = name,
                fileSize = size,
                fileInputSource = source,
                cancellationToken = CancellationToken.default(),
                onProgress = { bytes, total ->
                    if (total > 0) onProgress((bytes.toFloat() / total).coerceIn(0f, 1f))
                },
            )
            recordCaptureDate(name, captureEpochMs)
            return node.hash
        } finally {
            if (materialized.isTemporary) {
                runCatching { fileSystem.delete(materialized.path) }
            }
        }
    }

    /**
     * The mtime to record in the date manifest, or null when it would be a
     * lie: temporary materialisations (Android content URIs) and anything
     * under the app cache (Move's downloaded working copies) carry a
     * "downloaded just now" mtime, not a capture date.
     */
    private fun captureEpochOf(path: okio.Path, isTemporary: Boolean): Long? {
        if (isTemporary) return null
        if (path.toString().startsWith(cacheDir.toString())) return null
        val modified = runCatching { fileSystem.metadata(path) }.getOrNull()
            ?.lastModifiedAtMillis ?: return null
        return modified.takeIf { it >= MIN_PLAUSIBLE_EPOCH_MS }
    }

    /**
     * Merges [epochMs] for [name] into `PhotoHub/photohub-dates.json`.
     * Best-effort by design: the photo is already safely uploaded, and a
     * failed date entry must never fail the upload queue over it.
     */
    private suspend fun recordCaptureDate(name: String, epochMs: Long?) {
        if (epochMs == null) return
        try {
            val folder = ensureFolder(MEGA_DATE_MANIFEST_FOLDER)
            val existing = account.mega.getChildren(folder)
                .firstOrNull { it.isFile && it.name == MEGA_DATE_MANIFEST_NAME }
            val current = existing?.let { node ->
                val dir = cacheDir / "mega-dates"
                fileSystem.createDirectories(dir)
                val tmp = dir / "${UUID.randomUUID()}-read.json"
                try {
                    val sink = SystemFileSystem.sink(KxPath(tmp.toString())).buffered()
                    account.mega.downloadFile(node, sink, CancellationToken.default())
                    parseMegaDateManifest(fileSystem.read(tmp) { readUtf8() })
                } finally {
                    runCatching { fileSystem.delete(tmp) }
                }
            } ?: emptyMap()
            val merged = current + (name to epochMs)
            if (merged == current) return

            existing?.let { account.mega.delete(it, destroy = true) }
            val dir = cacheDir / "mega-dates"
            fileSystem.createDirectories(dir)
            val tmp = dir / "${UUID.randomUUID()}-$MEGA_DATE_MANIFEST_NAME"
            try {
                fileSystem.write(tmp) { writeUtf8(serializeMegaDateManifest(merged)) }
                val source = SystemFileSystem.source(KxPath(tmp.toString())).buffered()
                account.mega.uploadFile(
                    destNode = folder,
                    name = MEGA_DATE_MANIFEST_NAME,
                    fileSize = fileSize(tmp.toString()) ?: 0L,
                    fileInputSource = source,
                    cancellationToken = CancellationToken.default(),
                ) { _, _ -> }
            } finally {
                runCatching { fileSystem.delete(tmp) }
            }
        } catch (t: Throwable) {
            // Dates are a nicety; the uploaded photo stands on its own.
        }
    }

    /** Resolves `PhotoHub/YYYY/MM`, creating any missing folder along the way. */
    private suspend fun ensureFolder(path: String): Node {
        var parent = account.mega.getFileSystem().root ?: error("MEGA root is unavailable")
        for (part in path.split('/').filter { it.isNotBlank() }) {
            val existing = account.mega.getChildren(parent)
                .firstOrNull { it.isFolder && it.name == part }
            parent = existing ?: account.mega.createDir(part, parent)
        }
        return parent
    }

    private companion object {
        /** 2000-01-01: an mtime before this is a filesystem artefact, not a capture date. */
        const val MIN_PLAUSIBLE_EPOCH_MS = 946_684_800_000L
    }
}
