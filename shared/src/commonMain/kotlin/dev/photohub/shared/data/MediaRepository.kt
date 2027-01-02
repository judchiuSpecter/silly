package dev.photohub.shared.data

import dev.photohub.shared.db.PhotoHubDatabase
import dev.photohub.shared.db.upsert
import dev.photohub.shared.model.LocalSourceConfig
import dev.photohub.shared.model.RemoteMedia
import dev.photohub.shared.model.SourceConfig
import dev.photohub.shared.model.SourceType
import dev.photohub.shared.db.MediaItem as DbMediaItem

/**
 * Reads the local index for the timeline. In M1 this is backed only by the
 * database; sources populate it in later milestones. The UI never talks to a
 * source directly — it reads cached rows here, so the timeline works offline.
 */
class MediaRepository(private val db: PhotoHubDatabase) {

    /** One page of the unified timeline, newest first, with cloud copies hidden. */
    fun timelinePage(limit: Long, offset: Long): List<DbMediaItem> =
        dedupe(db.mediaItemQueries.timelinePage(limit, offset).executeAsList())

    /**
     * An uploaded file is indexed twice: once from the camera roll and once
     * from the cloud account holding the copy. Each row is still needed — you
     * can delete or move each copy independently — but the timeline must show
     * one photo, preferring the local one so offline actions work.
     *
     * Hashed rows match exactly. Most rows have no hash yet, so fall back to
     * name + size + type, which is what the uploader already uses to recognise
     * a copy it made earlier.
     */
    private fun dedupe(items: List<DbMediaItem>): List<DbMediaItem> {
        val kept = mutableListOf<DbMediaItem>()
        for (group in items.groupBy { nameKey(it) }.values) {
            val hashes = group.mapNotNull { it.contentHash?.takeIf { hash -> hash.isNotBlank() } }.toSet()
            if (hashes.size > 1) {
                // Same filename/size but different bytes: they really are
                // different photos, so keep one row per distinct hash.
                group.groupBy { it.contentHash?.takeIf { hash -> hash.isNotBlank() } ?: "nohash:${it.id}" }
                    .values
                    .forEach { kept += preferred(it) }
            } else {
                kept += preferred(group)
            }
        }
        return kept.sortedByDescending { it.dateTaken }
    }

    private fun nameKey(item: DbMediaItem): String =
        "name:${item.displayName}|${item.sizeBytes}|${item.mimeType}"

    private fun preferred(group: List<DbMediaItem>): DbMediaItem =
        group.minWith(
            compareBy<DbMediaItem> { if (it.sourceId == LocalSourceConfig.SOURCE_ID) 0 else 1 }
                .thenBy { it.id },
        )

    /**
     * Content hashes with a copy on at least one cloud source. The timeline's
     * own rows have already been deduped down to one per hash
     * ([timelinePage]), so this is how the UI still knows a given photo is
     * backed up somewhere besides its local copy.
     */
    fun cloudBackedHashes(): Set<String> =
        db.mediaItemQueries.selectCloudBackedHashes().executeAsList().filterNotNull().toSet()

    /**
     * LOCAL items whose content hash already has a copy on at least one cloud
     * source. Backs the Settings "free up space" action: once a photo is
     * confirmed backed up elsewhere, the on-device original is safe to trash.
     * Already-trashed rows are excluded so a repeat run does not re-offer them.
     */
    fun localCloudBackedItems(): List<DbMediaItem> {
        val hashes = cloudBackedHashes()
        if (hashes.isEmpty()) return emptyList()
        return db.mediaItemQueries.selectBySource(LocalSourceConfig.SOURCE_ID).executeAsList()
            .filter { it.trashedAt == null && it.contentHash != null && it.contentHash in hashes }
    }

    fun itemById(id: String): DbMediaItem? =
        db.mediaItemQueries.selectById(id).executeAsOneOrNull()

    fun itemsBySource(sourceId: String): List<DbMediaItem> =
        db.mediaItemQueries.selectBySource(sourceId).executeAsList()

    fun itemsByIds(ids: Collection<String>): List<DbMediaItem> =
        ids.mapNotNull { itemById(it) }

    /** Total indexed items across enabled sources (for empty-state detection). */
    fun totalCount(): Long =
        db.mediaItemQueries.countTimeline().executeAsOne()

    /** Removes one indexed row after its source copy has actually been deleted. */
    fun deleteMedia(id: String) = db.mediaItemQueries.delete(id)

    /** Soft-deletes: hides the row from the timeline, source copy untouched. */
    fun markTrashed(ids: Collection<String>, nowEpochMs: Long) {
        db.transaction {
            for (id in ids) db.mediaItemQueries.markTrashed(nowEpochMs, id)
        }
    }

    /** Undoes a soft-delete, bringing the item back into the timeline. */
    fun restoreFromTrash(id: String) = db.mediaItemQueries.restoreFromTrash(id)

    /**
     * Everything in Trash, most-recently-trashed first, for the Trash screen.
     *
     * The generated query type narrows `trashedAt` to non-null (it is
     * constrained by `IS NOT NULL`), so [DbMediaItem]'s own constructor is
     * passed as the mapper rather than using the default `SelectTrashed` row
     * type: callers everywhere else deal in [DbMediaItem], and a non-null
     * `Long` is always a valid [DbMediaItem.trashedAt] (which is `Long?`).
     */
    fun trashedItems(): List<DbMediaItem> =
        db.mediaItemQueries.selectTrashed(::DbMediaItem).executeAsList()

    /** Rows whose retention window has elapsed, for the daily purge sweep. */
    fun expiredTrash(cutoffEpochMs: Long): List<DbMediaItem> =
        db.mediaItemQueries.selectExpiredTrash(cutoffEpochMs, ::DbMediaItem).executeAsList()

    /**
     * Replaces one index row after an Edit changed the source object.
     *
     * A source may return a new id and filename (MEGA/NAS upload a new node,
     * Android/desktop keep the same path but may rename it), so the old row is
     * deleted and a fresh one inserted rather than updated in place. Cache paths
     * and EXIF metadata are deliberately dropped: both describe the old bytes.
     */
    fun replaceEditedMedia(
        oldId: String,
        replacement: RemoteMedia,
        source: SourceConfig,
        nowEpochMs: Long,
    ): DbMediaItem {
        val newId = "${source.id}:${replacement.remoteId}"
        db.transaction {
            db.mediaItemQueries.delete(oldId)
            db.mediaItemQueries.upsert(
                id = newId,
                sourceId = source.id,
                remoteId = replacement.remoteId,
                displayName = replacement.displayName,
                mimeType = replacement.mimeType,
                isVideo = if (replacement.isVideo) 1L else 0L,
                sizeBytes = replacement.sizeBytes,
                width = replacement.width?.toLong(),
                height = replacement.height?.toLong(),
                dateTaken = replacement.dateTakenEpochMs,
                contentHash = replacement.contentHash,
                thumbCachePath = null,
                originalCachePath = null,
                syncState = "INDEXED",
                remoteThumbUrl = replacement.thumbnailUrl,
                indexedAt = nowEpochMs,
                thumbCacheKey = ThumbnailKeys.forItem(source, replacement),
            )
        }
        return itemById(newId) ?: error("Edited row $newId was not indexed")
    }

    /**
     * Ensures the device-local source row exists and returns it. Called on
     * startup so the first index has a source to attach rows to.
     *
     * Existing rows are left alone — the user may have disabled the local source
     * or pointed it at specific folders, and startup must not undo that.
     */
    fun ensureLocalSource(): SourceConfig {
        val existing = db.sourceQueries
            .selectById(LocalSourceConfig.SOURCE_ID)
            .executeAsOneOrNull()

        if (existing != null) return existing.toSourceConfig()

        val created = SourceConfig(
            id = LocalSourceConfig.SOURCE_ID,
            type = SourceType.LOCAL,
            displayName = "This device",
            enabled = true,
            // The local camera roll is a source, never an upload destination.
            isUploadTarget = false,
            configJson = "{}",
        )
        db.sourceQueries.upsert(
            id = created.id,
            type = created.type.name,
            displayName = created.displayName,
            enabled = 1L,
            isUploadTarget = 0L,
            configJson = created.configJson,
            lastSyncedAt = null,
            // Local first, so it sorts above cloud sources in the sources list.
            sortOrder = 0L,
            lastSyncError = null,
        )
        return created
    }

    /** Every configured source, for the sources screen. */
    fun allSources(): List<SourceConfig> =
        db.sourceQueries.selectAll().executeAsList().map { it.toSourceConfig() }

    fun sourceById(id: String): SourceConfig? =
        db.sourceQueries.selectById(id).executeAsOneOrNull()?.toSourceConfig()

    /** Records a downloaded original so the fullscreen viewer can reuse it offline. */
    fun setOriginalCache(path: String, mediaId: String) =
        db.mediaItemQueries.setOriginalCache(path, mediaId)

    /** Caches EXIF read for the info panel so reopening it needs no file access. */
    fun setMetadata(json: String, mediaId: String) =
        db.mediaItemQueries.setMetadata(json, mediaId)

    /** The source Local Photo Sync writes to, or null when none is configured. */
    fun uploadTarget(): SourceConfig? =
        db.sourceQueries.selectUploadTarget().executeAsOneOrNull()?.toSourceConfig()

    /** The single source that receives explicit Move actions. */
    fun moveTarget(): SourceConfig? =
        db.sourceQueries.selectMoveTarget().executeAsOneOrNull()?.toSourceConfig()

    /**
     * Moves the destination slot to [id]. The clear-then-set pair is what
     * enforces "exactly one", just as it does for the Local Photo Sync target.
     */
    fun setMoveTarget(id: String) {
        if (sourceById(id) == null) return
        db.sourceQueries.clearAllMoveTargets()
        db.sourceQueries.setMoveTarget(id)
    }

    /** Clears the Move slot on one source (used when it is disconnected). */
    fun clearMoveTarget(id: String) = db.sourceQueries.clearMoveTarget(id)

    /** Hides or shows one source's items in the timeline. */
    fun setSourceVisible(id: String, show: Boolean) =
        db.sourceQueries.setSourceVisible(if (show) 1L else 0L, id)

    /**
     * Registers (or updates) a cloud source.
     *
     * [makeUploadTarget] clears the flag everywhere first: exactly one source may
     * receive camera uploads, so two targets would double-upload every photo.
     * An existing row's [SourceConfig.configJson] is preserved unless [configJson]
     * is supplied, so re-linking an account does not discard its folder settings.
     */
    fun upsertCloudSource(
        id: String,
        type: SourceType,
        displayName: String,
        configJson: String? = null,
        enabled: Boolean = true,
        makeUploadTarget: Boolean = false,
    ): SourceConfig {
        val existing = db.sourceQueries.selectById(id).executeAsOneOrNull()

        if (makeUploadTarget) db.sourceQueries.clearAllUploadTargets()

        val resolvedConfig = configJson ?: existing?.configJson ?: "{}"
        val isTarget = makeUploadTarget || (existing?.isUploadTarget == 1L && !makeUploadTarget)

        db.sourceQueries.upsert(
            id = id,
            type = type.name,
            displayName = displayName,
            enabled = if (enabled) 1L else 0L,
            isUploadTarget = if (isTarget) 1L else 0L,
            configJson = resolvedConfig,
            lastSyncedAt = existing?.lastSyncedAt,
            // Cloud sources sort after the local device.
            sortOrder = existing?.sortOrder ?: 1L,
            // A (re)link is a fresh start: clear any alert from a previous
            // failure rather than carrying it over to the new connection.
            lastSyncError = null,
        )

        return SourceConfig(
            id = id,
            type = type,
            displayName = displayName,
            enabled = enabled,
            isUploadTarget = isTarget,
            configJson = resolvedConfig,
            isMoveTarget = existing?.isArchiveTarget == 1L,
            showInTimeline = existing?.isVisible == 1L,
            lastSyncedAt = existing?.lastSyncedAt,
        )
    }

    /** Clears the upload-target flag on one source (used when it is disconnected). */
    fun clearUploadTarget(id: String) = db.sourceQueries.clearUploadTarget(id)

    /** Removes a source; its media rows cascade away via the foreign key. */
    /**
     * Removes a source entry and its index rows. Cloud files are not touched;
     * only Silly's local row and queued uploads go away. Foreign keys are not
     * enforced on every Android SQLite build, so the children are deleted
     * explicitly rather than relying on ON DELETE CASCADE.
     *
     * Cached thumbnails are deliberately kept. They are keyed by stable source
     * identity, so deleting an entry and re-adding the same NAS can reuse them —
     * deleting them here would throw away the only cheap previews we have.
     */
    fun deleteSource(id: String) {
        db.uploadQueueQueries.deleteBySource(id)
        db.mediaItemQueries.deleteBySource(id)
        db.sourceQueries.delete(id)
    }

    /**
     * Records the outcome of a sync attempt. Null clears a previous alert on
     * success; a message sets it so the Sources screen can show one and the
     * background scheduler can skip this source until the user retries by hand.
     */
    fun setSyncError(id: String, error: String?) = db.sourceQueries.setSyncError(error, id)

    private fun dev.photohub.shared.db.Source.toSourceConfig() = SourceConfig(
        id = id,
        type = SourceType.valueOf(type),
        displayName = displayName,
        enabled = enabled == 1L,
        isUploadTarget = isUploadTarget == 1L,
        configJson = configJson,
        lastSyncError = lastSyncError,
        isMoveTarget = isArchiveTarget == 1L,
        showInTimeline = isVisible == 1L,
        lastSyncedAt = lastSyncedAt,
    )
}
