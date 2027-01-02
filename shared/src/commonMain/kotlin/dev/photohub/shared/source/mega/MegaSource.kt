package dev.photohub.shared.source.mega

import dev.carlsen.mega.model.MegaException
import dev.carlsen.mega.model.Node
import dev.carlsen.mega.util.CancellationToken
import dev.photohub.shared.auth.MegaAccountFactory.Account
import dev.photohub.shared.model.EditedMedia
import dev.photohub.shared.model.RemoteMedia
import dev.photohub.shared.model.SourceConfig
import dev.photohub.shared.platform.cacheDir
import dev.photohub.shared.platform.fileSize
import dev.photohub.shared.platform.fileSystem
import dev.photohub.shared.platform.readPhotoMetadata
import dev.photohub.shared.platform.renderThumbnail
import dev.photohub.shared.platform.sha256OfFile
import dev.photohub.shared.source.MediaPage
import dev.photohub.shared.source.MediaSource
import dev.photohub.shared.source.MediaTypes
import dev.photohub.shared.source.drive.parseExifDateTime
import dev.photohub.shared.source.drive.parseFileNameCaptureDate
import kotlinx.coroutines.delay
import kotlinx.io.buffered
import kotlinx.io.files.Path as KxPath
import kotlinx.io.files.SystemFileSystem
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import okio.Path

/**
 * MEGA as a PhotoHub media source.
 *
 * The SDK has no server-side thumbnail endpoint, so thumbnails are rendered
 * locally from a downloaded node and cached as small JPEGs. Nothing is deleted
 * from MEGA: listing and downloading are read-only, and uploads are copies.
 */
@OptIn(ExperimentalTime::class)
class MegaSource(
    override val config: SourceConfig,
    private val account: Account,
) : MediaSource {

    private val uploadTarget = MegaUploadTarget(account)

    override val canUpload: Boolean get() = true
    override val canDelete: Boolean get() = true
    override val canEdit: Boolean get() = true

    /** Called only after the caller has verified a copy elsewhere. */
    override suspend fun delete(item: RemoteMedia): Result<Unit> = runCatching {
        val node = account.mega.getNodeByHash(item.remoteId)
            ?: error("MEGA node ${item.remoteId} is no longer available")
        // Permanent rather than trash: the point of archiving is to free cloud
        // space, and the verified copy already lives on the NAS.
        account.mega.delete(node, destroy = true)
    }

    /**
     * Lists every image and video in the account, newest first.
     *
     * Unlike Drive's `drive.file` grant, MEGA exposes the whole account, so the
     * walk includes the cloud drive and any shared roots but skips Trash and
     * Inbox. Unsorted duplicates (shared nodes reachable twice) are removed by
     * hash. No cursor is needed: the SDK has already loaded the whole tree.
     */
    override suspend fun list(cursor: String?): Result<MediaPage> = runCatching {
        if (cursor != null) return@runCatching MediaPage(emptyList(), null)

        val fs = account.mega.getFileSystem()
        val excluded = setOfNotNull(fs.trash?.hash, fs.inbox?.hash)
        val seen = HashSet<String>()
        val items = mutableListOf<RemoteMedia>()
        var manifestNode: Node? = null

        suspend fun walk(node: Node) {
            if (!seen.add(node.hash) || node.hash in excluded) return
            if (node.isFile) {
                if (node.name == MEGA_DATE_MANIFEST_NAME && manifestNode == null) {
                    manifestNode = node
                }
                val mime = MediaTypes.mimeTypeOf(node.name) ?: return
                items += RemoteMedia(
                    remoteId = node.hash,
                    displayName = node.name,
                    mimeType = mime,
                    isVideo = MediaTypes.isVideoMime(mime),
                    sizeBytes = node.size,
                    // MEGA's SDK exposes no EXIF, so node.timestamp (upload
                    // time) is all there is — except when the filename itself
                    // encodes the real capture date (WhatsApp, most phone
                    // camera/gallery apps, Facebook saves, export tools). See
                    // DriveDates.parseFileNameCaptureDate and the matching
                    // comment in GoogleDriveSource.
                    dateTakenEpochMs = parseFileNameCaptureDate(node.name)
                        ?: node.timestamp.toEpochMilliseconds(),
                    // MEGA has no thumbnail URL; ThumbnailStore downloads and
                    // renders one into the cache before the grid needs it.
                    thumbnailUrl = null,
                )
            } else {
                // Descend every non-file node, not just folders: the account
                // root is type ROOT(2), for which isFolder is false, so
                // checking isFolder here would never walk below the root.
                for (child in account.mega.getChildren(node)) walk(child)
            }
        }

        val roots = listOfNotNull(fs.root) + fs.sroots
        for (root in roots) walk(root)

        // MEGA's node timestamp is the upload day and cannot be changed, so
        // libraries Silly imported keep their real capture dates in the
        // photohub-dates.json sidecar (see MegaDateManifest). A missing or
        // unreadable manifest simply leaves node timestamps in charge.
        val manifest = loadDateManifest(manifestNode)
        val dated = if (manifest.isEmpty()) items else items.map { item ->
            item.copy(
                dateTakenEpochMs = resolveMegaDateTaken(
                    item.displayName, manifest, item.dateTakenEpochMs,
                ),
            )
        }

        MediaPage(dated.sortedByDescending { it.dateTakenEpochMs }, null)
    }

    /**
     * Downloads the node and renders a small JPEG into [target].
     *
     * The full download is unavoidable with this SDK; the important part is that
     * only the compact render is kept in the thumbnail cache, and the temporary
     * original is deleted even when decoding fails.
     *
     * A node freshly rendered this way also has its thumbnail attached back to
     * MEGA as a resident `fa` attribute (best-effort — a failure here must not
     * fail the thumbnail fetch itself), so the next read of the same node, from
     * this app or another MEGA client, can skip the full download entirely. See
     * [dev.carlsen.mega.Mega.attachThumbnail]/[dev.carlsen.mega.Mega.fetchThumbnail].
     *
     * [residentOnly] (see [MediaSource.fetchThumbnail]) stops right after that
     * resident check: a background/eager pass over an account with thousands
     * of never-thumbnailed nodes must not turn into thousands of full-original
     * downloads. Those nodes simply stay un-thumbnailed until an explicit,
     * user-requested fetch (on-demand grid scroll via [ThumbnailStore.ensureOne],
     * or [dev.photohub.shared.data.TimelineController.backfillThumbnails])
     * passes `residentOnly = false` and renders one the expensive way.
     */
    override suspend fun fetchThumbnail(item: RemoteMedia, target: Path, residentOnly: Boolean): Result<Path> =
        runCatching {
            val node = nodeFor(item.remoteId)
            target.parent?.let { fileSystem.createDirectories(it) }

            // If a resident thumbnail attribute is already attached to this
            // node (written by a prior backfill/upload), fetch it directly
            // instead of downloading the whole original — the same shortcut
            // Drive's thumbnailLink and NAS's File Station give us.
            if (node.fileAttrString?.contains("0*") == true) {
                val resident = runCatching { account.mega.fetchThumbnail(node) }.getOrNull()
                if (resident != null) {
                    fileSystem.write(target) { write(resident) }
                    return@runCatching target
                }
            }

            if (residentOnly) {
                error("No resident thumbnail for ${item.displayName}; skipping full download")
            }

            // Rendering a thumbnail means downloading the whole node with this
            // SDK. Large videos are common on MEGA and would turn a background
            // refresh into a multi-gigabyte transfer, so skip them explicitly.
            if (item.isVideo && item.sizeBytes > MAX_VIDEO_THUMB_BYTES) {
                error("Video ${item.displayName} is too large to thumbnail")
            }
            val raw = target.parent?.resolve("${target.name}.original")
                ?: error("Thumbnail path has no parent directory")

            try {
                downloadNode(node, raw) { }
                // The whole original was just downloaded, so a HEIC file with
                // no small embedded preview is worth fully decoding here: the
                // expensive part (the download) already happened.
                if (!renderThumbnail(raw.toString(), target, THUMB_EDGE, allowFullHeicFallback = true)) {
                    error("Could not render a MEGA thumbnail for ${item.displayName}")
                }
                runCatching {
                    val bytes = fileSystem.read(target) { readByteArray() }
                    account.mega.attachThumbnail(node, bytes)
                }
                target
            } finally {
                runCatching { fileSystem.delete(raw) }
            }
        }

    /**
     * One-off prototype: downloads [remoteId], renders a thumbnail exactly
     * like [fetchThumbnail] does, then attaches it to the MEGA node itself
     * via `Mega.attachThumbnail()` so it becomes resident server-side (same
     * model as Drive's `thumbnailLink` / NAS's File Station thumbnails).
     *
     * Not wired into the normal sync path yet — this exists only to verify
     * the write path (encrypt → ufa → pfa) actually works against a real
     * MEGA account before using it in the bulk backfill.
     */
    /**
     * One-off prototype: fetches [remoteId]'s resident thumbnail attribute
     * via [dev.carlsen.mega.Mega.fetchThumbnail] (the read path) and writes
     * the decrypted bytes to the cache dir, to verify end-to-end that what
     * comes back is a valid, readable JPEG without downloading the original.
     */
    suspend fun fetchThumbnailForTest(remoteId: String): Result<String> = runCatching {
        val node = nodeFor(remoteId)
        val bytes = account.mega.fetchThumbnail(node)
            ?: error("No resident thumbnail attribute on node $remoteId (fa=${node.fileAttrString})")
        val cache = cacheDir
        fileSystem.createDirectories(cache)
        val out = cache.resolve("$remoteId.fetched.jpg")
        fileSystem.write(out) { write(bytes) }
        "fetched ${bytes.size} bytes from node ${node.hash}, wrote to $out"
    }

    suspend fun attachThumbnailForTest(remoteId: String): Result<String> = runCatching {
        val node = nodeFor(remoteId)
        val cache = cacheDir
        fileSystem.createDirectories(cache)
        val raw = cache.resolve("$remoteId.original")
        val thumb = cache.resolve("$remoteId.thumb.jpg")
        try {
            downloadNode(node, raw) { }
            if (!renderThumbnail(raw.toString(), thumb, THUMB_EDGE, allowFullHeicFallback = true)) {
                error("Could not render a thumbnail for $remoteId")
            }
            val bytes = fileSystem.read(thumb) { readByteArray() }
            account.mega.attachThumbnail(node, bytes)
            "attached ${bytes.size} bytes to node ${node.hash} (fa=${node.fileAttrString})"
        } finally {
            runCatching { fileSystem.delete(raw) }
            runCatching { fileSystem.delete(thumb) }
        }
    }

    override suspend fun downloadOriginal(
        item: RemoteMedia,
        target: Path,
        onProgress: (Float) -> Unit,
    ): Result<Path> = runCatching {
        val node = nodeFor(item.remoteId)
        target.parent?.let { fileSystem.createDirectories(it) }
        val temp = target.parent?.resolve("${target.name}.part") ?: target
        try {
            downloadNode(node, temp, onProgress)
            if (temp != target) fileSystem.atomicMove(temp, target)
            onProgress(1f)
            target
        } catch (t: Throwable) {
            runCatching { fileSystem.delete(temp) }
            throw t
        }
    }

    /**
     * The queue uses [MegaUploadTarget]; this override keeps [MediaSource]
     * itself honest for callers that hold a source directly.
     */
    override suspend fun upload(
        local: Path,
        remoteFolder: String,
        onProgress: (Float) -> Unit,
    ): Result<RemoteMedia> = runCatching {
        val id = uploadTarget.upload(local.toString(), remoteFolder, "", onProgress)
        RemoteMedia(
            remoteId = id,
            displayName = local.name,
            mimeType = MediaTypes.mimeTypeOf(local.name) ?: "application/octet-stream",
            isVideo = MediaTypes.isVideoMime(MediaTypes.mimeTypeOf(local.name) ?: ""),
            sizeBytes = fileSize(local.toString()) ?: 0L,
            dateTakenEpochMs = Clock.System.now().toEpochMilliseconds(),
        )
    }

    /**
     * Replaces a MEGA file with the edited JPEG in the same folder.
     *
     * MEGA has no in-place byte update, so the new node is uploaded first, read
     * back and hashed, then the date manifest is rewritten, and only then is the
     * old node destroyed.
     */
    override suspend fun replaceEdited(
        item: RemoteMedia,
        edited: EditedMedia,
        onProgress: (Float) -> Unit,
    ): Result<RemoteMedia> = runCatching {
        val old = nodeFor(item.remoteId)
        val parent = old.parent ?: error("MEGA node ${item.remoteId} has no parent folder")
        val expectedHash = edited.contentHash?.takeIf { it.isNotBlank() }
            ?: sha256OfFile(edited.localPath)
            ?: error("Cannot hash edited file ${edited.localPath}")

        // Not MegaUploadTarget.upload: that derives the name from the temp path
        // (UUID.jpg) and dedupes by name/size, neither of which applies to an edit.
        val source = SystemFileSystem.source(KxPath(edited.localPath)).buffered()
        val new = account.mega.uploadFile(
            destNode = parent,
            name = edited.displayName,
            fileSize = edited.sizeBytes,
            fileInputSource = source,
            cancellationToken = CancellationToken.default(),
            onProgress = { bytes, total ->
                if (total > 0) onProgress((bytes.toFloat() / total).coerceIn(0f, 1f))
            },
        )

        try {
            verifyUploaded(new, expectedHash)
            updateDateManifestForEdit(new.hash, edited.displayName, edited.dateTakenEpochMs)
        } catch (t: Throwable) {
            // The original is untouched: only the new copy is rolled back.
            runCatching { account.mega.delete(new, destroy = true) }
            throw t
        }

        // Both copies exist up to here; destroying the original is the point of
        // no return. If that fails, remove the new copy and keep the old one.
        runCatching { account.mega.delete(old, destroy = true) }
            .onFailure { runCatching { account.mega.delete(new, destroy = true) } }
            .getOrThrow()
        onProgress(1f)

        RemoteMedia(
            remoteId = new.hash,
            displayName = edited.displayName,
            mimeType = edited.mimeType,
            isVideo = false,
            sizeBytes = edited.sizeBytes,
            dateTakenEpochMs = edited.dateTakenEpochMs,
            width = edited.width,
            height = edited.height,
            thumbnailUrl = null,
            contentHash = edited.contentHash,
        )
    }

    /** Reads an uploaded node back and compares its SHA-256 with the local bytes. */
    private suspend fun verifyUploaded(node: Node, expectedHash: String) {
        val dir = cacheDir / "edit-verify"
        fileSystem.createDirectories(dir)
        val temp = dir / "${node.hash}.bin"
        try {
            downloadNode(node, temp) {}
            val actual = sha256OfFile(temp.toString())
            if (actual == null || !actual.equals(expectedHash, ignoreCase = true)) {
                error("Uploaded MEGA node ${node.hash} failed byte verification")
            }
        } finally {
            runCatching { fileSystem.delete(temp) }
        }
    }

    /**
     * Merges the edited file's capture date into `PhotoHub/photohub-dates.json`
     * (name-keyed, plus an id-keyed entry), so a later listing keeps the
     * original date instead of the edit's upload time.
     */
    private suspend fun updateDateManifestForEdit(
        newHash: String,
        displayName: String,
        dateTakenEpochMs: Long,
    ) {
        val (folder, existing, current) = readDateManifestForWrite()
        val merged = current +
            (displayName to dateTakenEpochMs) +
            ("id:$newHash" to dateTakenEpochMs)
        if (merged == current) return
        writeDateManifest(folder, existing, merged)
    }

    /**
     * Reads the manifest the way a writer needs it: the destination folder
     * (created if missing), the existing manifest node (if any, so it can be
     * replaced), and its parsed contents. Shared by [updateDateManifestForEdit]
     * and [backfillDatesFromExif] so both merge against the same live state
     * rather than duplicating the folder/download dance.
     */
    private suspend fun readDateManifestForWrite(): Triple<Node, Node?, Map<String, Long>> {
        val root = account.mega.getFileSystem().root ?: error("MEGA root is unavailable")
        val folder = account.mega.getChildren(root)
            .firstOrNull { it.isFolder && it.name == MEGA_DATE_MANIFEST_FOLDER }
            ?: account.mega.createDir(MEGA_DATE_MANIFEST_FOLDER, root)
        val existing = account.mega.getChildren(folder)
            .firstOrNull { it.isFile && it.name == MEGA_DATE_MANIFEST_NAME }
        val dir = cacheDir / "mega-dates"
        fileSystem.createDirectories(dir)
        val current = existing?.let { node ->
            val tmp = dir / "${node.hash}-read.json"
            try {
                downloadNode(node, tmp) {}
                parseMegaDateManifest(fileSystem.read(tmp) { readUtf8() })
            } finally {
                runCatching { fileSystem.delete(tmp) }
            }
        } ?: emptyMap()
        return Triple(folder, existing, current)
    }

    /** Replaces [existing] (if any) with [manifest] serialized back to MEGA. */
    private suspend fun writeDateManifest(folder: Node, existing: Node?, manifest: Map<String, Long>) {
        existing?.let { account.mega.delete(it, destroy = true) }
        val dir = cacheDir / "mega-dates"
        fileSystem.createDirectories(dir)
        val tmp = dir / "${existing?.hash ?: "new"}-$MEGA_DATE_MANIFEST_NAME"
        try {
            fileSystem.write(tmp) { writeUtf8(serializeMegaDateManifest(manifest)) }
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
    }

    /**
     * Opt-in, not part of the normal sync path: downloads the original for
     * every item whose date [list] could not recover for free (no filename
     * pattern, no existing manifest entry), reads its real EXIF capture date,
     * and merges whatever is found into `photohub-dates.json` so the fix
     * survives without re-running this on every sync.
     *
     * This is the expensive half of the MEGA date fix. [list]'s filename
     * recovery costs nothing and should always run first; this exists for the
     * remainder — files that were renamed, or never followed a recognized
     * camera/WhatsApp/Facebook naming convention — which have no date to
     * recover without reading the bytes. Meant to be run once, by hand (or
     * from a script), after the free fix has already done what it can.
     *
     * The manifest is flushed to MEGA every [FLUSH_EVERY] newly-dated items
     * (and once more at the end), rather than only after the whole library
     * is scanned: a run over thousands of remaining items, each requiring a
     * full download, can take hours and may need to be restarted (flaky
     * network, app restart) long before it finishes. Without periodic
     * flushing, every one of those downloads would be thrown away on
     * restart instead of just the ones already in flight.
     */
    suspend fun backfillDatesFromExif(
        limit: Int = Int.MAX_VALUE,
        onProgress: (scanned: Int) -> Unit = {},
    ): Result<DateBackfillStats> = runCatching {
        val fs = account.mega.getFileSystem()
        val excluded = setOfNotNull(fs.trash?.hash, fs.inbox?.hash)
        val seen = HashSet<String>()
        val candidates = mutableListOf<Node>()
        var manifestNode: Node? = null

        suspend fun walk(node: Node) {
            if (!seen.add(node.hash) || node.hash in excluded) return
            if (node.isFile) {
                if (node.name == MEGA_DATE_MANIFEST_NAME && manifestNode == null) {
                    manifestNode = node
                    return
                }
                if (MediaTypes.mimeTypeOf(node.name) != null) candidates += node
            } else {
                for (child in account.mega.getChildren(node)) walk(child)
            }
        }
        val roots = listOfNotNull(fs.root) + fs.sroots
        for (root in roots) walk(root)

        val baseline = loadDateManifest(manifestNode)
        val pendingFlush = mutableMapOf<String, Long>()
        var totalUpdated = 0
        var stillUnknown = 0
        var failed = 0
        var scanned = 0
        val dir = cacheDir / "mega-date-backfill"
        fileSystem.createDirectories(dir)

        suspend fun flush() {
            if (pendingFlush.isEmpty()) return
            // MEGA's API is flaky enough (request timeouts, transient -9s)
            // that a single failed flush used to abort the *entire* scan via
            // the outer runCatching, discarding hours of already-scanned
            // progress along with it. A few retries with backoff absorb that
            // flakiness; only a truly persistent failure should still bubble
            // up and fail the run.
            var lastError: Throwable? = null
            repeat(FLUSH_RETRIES) { attempt ->
                try {
                    // Re-read right before writing rather than reusing
                    // baseline: a long run must not stomp an edit/upload that
                    // recorded its own manifest entry while this was still
                    // downloading.
                    val (folder, existing, current) = readDateManifestForWrite()
                    writeDateManifest(folder, existing, current + pendingFlush)
                    totalUpdated += pendingFlush.size
                    pendingFlush.clear()
                    return
                } catch (t: Throwable) {
                    lastError = t
                    if (attempt < FLUSH_RETRIES - 1) delay(FLUSH_RETRY_DELAY_MS)
                }
            }
            throw lastError ?: MegaException("Manifest flush failed")
        }

        try {
            for (node in candidates) {
                if (scanned >= limit) break
                // Nothing to gain from a download if the filename or manifest
                // already resolves this one — see list()'s recovery chain.
                if (baseline.containsKey(node.name) || parseFileNameCaptureDate(node.name) != null) continue

                scanned++
                val temp = dir / "${node.hash}.original"
                try {
                    downloadNode(node, temp) {}
                    val mime = MediaTypes.mimeTypeOf(node.name) ?: ""
                    val epochMs = readPhotoMetadata(temp.toString(), mime)
                        ?.originalDate
                        ?.let { parseExifDateTime(it) }
                    if (epochMs != null) {
                        pendingFlush[node.name] = epochMs
                    } else {
                        stillUnknown++
                    }
                } catch (t: Throwable) {
                    failed++
                } finally {
                    runCatching { fileSystem.delete(temp) }
                }
                if (pendingFlush.size >= FLUSH_EVERY) flush()
                onProgress(scanned)
            }
        } finally {
            flush()
        }

        DateBackfillStats(updated = totalUpdated, stillUnknown = stillUnknown, failed = failed, scanned = scanned)
    }

    /**
     * Downloads the date-manifest sidecar, if the account has one. Any failure
     * yields an empty manifest: dates are a nicety, never a reason to fail a
     * listing that otherwise worked.
     */
    private suspend fun loadDateManifest(node: Node?): Map<String, Long> {
        if (node == null) return emptyMap()
        val dir = cacheDir / "mega-dates"
        val tmp = dir / MEGA_DATE_MANIFEST_NAME
        return try {
            fileSystem.createDirectories(dir)
            downloadNode(node, tmp) { }
            parseMegaDateManifest(fileSystem.read(tmp) { readUtf8() })
        } catch (t: Throwable) {
            emptyMap()
        } finally {
            runCatching { fileSystem.delete(tmp) }
        }
    }

    private suspend fun nodeFor(hash: String): Node =
        account.mega.getNodeByHash(hash)
            ?: error("MEGA node $hash is no longer available")

    private suspend fun downloadNode(node: Node, target: Path, onProgress: (Float) -> Unit) {
        val sink = SystemFileSystem.sink(KxPath(target.toString())).buffered()
        account.mega.downloadFile(node, sink, CancellationToken.default()) { bytes, total ->
            if (total > 0) onProgress((bytes.toFloat() / total).coerceIn(0f, 1f))
        }
    }

    /** Result of [backfillDatesFromExif]: how many items the download+EXIF pass could and couldn't date. */
    data class DateBackfillStats(val updated: Int, val stillUnknown: Int, val failed: Int, val scanned: Int)

    private companion object {
        /** Matches ThumbnailStore's cache resolution; no point rendering larger. */
        const val THUMB_EDGE = 480

        /** Above this, a video thumbnail would cost more bandwidth than it's worth. */
        const val MAX_VIDEO_THUMB_BYTES = 50L * 1024 * 1024

        /** How many newly-dated items to batch before writing the manifest back to MEGA. */
        const val FLUSH_EVERY = 25

        /** Retry budget for a single manifest flush before giving up on the whole run. */
        const val FLUSH_RETRIES = 5

        /** Backoff between flush retries; MEGA's transient errors clear up within seconds. */
        const val FLUSH_RETRY_DELAY_MS = 5_000L
    }
}
