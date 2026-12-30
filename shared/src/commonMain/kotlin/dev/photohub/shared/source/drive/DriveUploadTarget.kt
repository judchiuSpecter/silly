package dev.photohub.shared.source.drive

import dev.photohub.shared.data.RemoteFileInfo
import dev.photohub.shared.data.UploadTarget
import okio.Path

/**
 * Adapts [DriveUploader] to the generic [UploadTarget] the upload queue drives.
 *
 * This indirection is what lets MEGA and OneDrive reuse the entire queue —
 * dedupe, retry classification, date foldering — in M4/M5 by supplying their own
 * target instead of their own queue.
 */
class DriveUploadTarget(
    private val uploader: DriveUploader,
    override val sourceId: String,
    /** Present for sources built by the registry; tests can construct without it. */
    private val api: DriveApi? = null,
) : UploadTarget {

    override suspend fun upload(
        local: String,
        remoteFolder: String,
        mimeType: String,
        onProgress: (Float) -> Unit,
    ): String = uploader.upload(local, remoteFolder, mimeType, onProgress).id

    /**
     * Pages through every file PhotoHub can see (the `drive.file` scope limits
     * this to PhotoHub's own uploads already) and returns name+size for each.
     *
     * Follows `nextPageToken` until it is null, so one call here is one full
     * listing — the drain pass calls this once per pass, not once per item.
     */
    override suspend fun listExisting(): List<RemoteFileInfo>? {
        val api = api ?: return null
        val items = mutableListOf<RemoteFileInfo>()
        var cursor: String? = null
        do {
            val page = api.listMedia(folderId = null, pageToken = cursor)
            page.files.forEach { items += RemoteFileInfo(it.name, it.size?.toLongOrNull() ?: 0L) }
            cursor = page.nextPageToken
        } while (cursor != null)
        return items
    }
}
