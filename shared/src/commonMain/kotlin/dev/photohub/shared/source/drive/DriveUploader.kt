package dev.photohub.shared.source.drive

import dev.photohub.shared.auth.TokenProvider
import dev.photohub.shared.platform.displayName
import dev.photohub.shared.platform.fileSize
import dev.photohub.shared.platform.readChunk
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import okio.Path

/**
 * Uploads a local file to Drive with a resumable session.
 *
 * Camera uploads happen on mobile networks where connections drop mid-transfer.
 * A resumable session lets an interrupted upload continue from the last byte
 * Drive confirmed, instead of re-sending a 50 MB video from the start.
 *
 * Uploads are always additive: nothing is ever deleted locally or remotely.
 */
class DriveUploader(
    private val http: HttpClient,
    private val api: DriveApi,
    private val tokens: TokenProvider,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Uploads [local] into [remoteFolderPath], creating the folders if needed.
     *
     * [local] is an opaque reference, not a filesystem path: on Android it is
     * normally a `content://` MediaStore URI. It must not be converted to an
     * okio `Path`, which rewrites `content://` to `content:/` and then cannot
     * open it — the bug that left every queued camera photo failing with
     * "no such file".
     *
     * [onProgress] receives 0f..1f. Returns the created [DriveFile].
     *
     * Before starting a *new* session, this checks whether a same-named,
     * same-sized file already exists in the folder. A retry only ever
     * reaches here after the previous attempt's exception propagated as a
     * failure — which also happens when Drive received and created the file
     * but the client lost the connection before seeing the success response.
     * Without this check, that retry starts a second resumable session and
     * leaves two identical files in Drive; the local queue has no record of
     * the first one succeeding, so its own dedupe (by content hash) never
     * catches it either.
     */
    suspend fun upload(
        local: String,
        remoteFolderPath: String,
        mimeType: String,
        onProgress: (Float) -> Unit = {},
    ): DriveFile {
        val total = fileSize(local) ?: error("Cannot determine size of $local")
        val name = displayName(local)

        val folderId = api.ensureFolderPath(remoteFolderPath)
        api.findFileByNameAndSize(name, folderId, total)?.let { existing ->
            onProgress(1f)
            return existing
        }

        val sessionUrl = api.startResumableUpload(name, folderId, mimeType)
        return uploadChunks(sessionUrl, local, total, onProgress)
    }

    /**
     * Creates a new file in [parentFolderId] as a replacement for an edit.
     *
     * Unlike [upload] this skips name+size deduplication: an edited copy may
     * share a name with the original while having different bytes, and that
     * dedupe would silently return the stale file instead of uploading.
     */
    suspend fun uploadReplacement(
        local: String,
        parentFolderId: String,
        name: String,
        mimeType: String,
        dateTakenEpochMs: Long,
        onProgress: (Float) -> Unit = {},
    ): DriveFile {
        val total = fileSize(local) ?: error("Cannot determine size of $local")
        val sessionUrl = api.startResumableUpload(
            name = name,
            parentFolderId = parentFolderId,
            mimeType = mimeType,
            dateTakenEpochMs = dateTakenEpochMs,
        )
        return uploadChunks(sessionUrl, local, total, onProgress)
    }

    /**
     * Replaces the bytes of an existing file in place with [local].
     *
     * The name and MIME type may change (edited output is always JPEG), while
     * [dateTakenEpochMs] is written into Drive metadata so a later listing
     * keeps the original capture date instead of the edit's upload time.
     */
    suspend fun update(
        local: String,
        fileId: String,
        name: String,
        mimeType: String,
        dateTakenEpochMs: Long,
        onProgress: (Float) -> Unit = {},
    ): DriveFile {
        val total = fileSize(local) ?: error("Cannot determine size of $local")
        val sessionUrl = api.startResumableUpdate(fileId, name, mimeType, dateTakenEpochMs)
        return uploadChunks(sessionUrl, local, total, onProgress)
    }

    /**
     * Sends the file in chunks, honouring Drive's resume protocol.
     *
     * Drive replies 308 while it wants more data, and its `Range` header is
     * authoritative about how much it actually stored — which can be less than
     * what was sent. Trusting the local counter instead would corrupt the file
     * by continuing from the wrong offset.
     */
    internal suspend fun uploadChunks(
        sessionUrl: String,
        local: String,
        total: Long,
        onProgress: (Float) -> Unit,
    ): DriveFile {
        var offset = 0L
        var attempts = 0

        while (true) {
            val remaining = total - offset
            val chunkSize = minOf(CHUNK_SIZE.toLong(), remaining).toInt()
            val chunk = readChunk(local, offset, chunkSize)
                ?: error("Could not read $chunkSize bytes at $offset from $local")

            val response = http.put(sessionUrl) {
                header("Authorization", "Bearer ${tokens.accessToken()}")
                // Drive requires the exact byte range and the total length.
                header("Content-Range", "bytes $offset-${offset + chunkSize - 1}/$total")
                contentType(ContentType.Application.OctetStream)
                setBody(chunk)
            }

            when {
                // 200/201: the final chunk landed and Drive returned the file.
                response.status.isSuccess() -> {
                    onProgress(1f)
                    return json.decodeFromString(response.bodyAsText())
                }

                // 308 Resume Incomplete: more bytes wanted.
                response.status.value == 308 -> {
                    attempts = 0
                    offset = response.headers["Range"]
                        ?.substringAfter('-')
                        ?.toLongOrNull()
                        ?.plus(1)
                        ?: (offset + chunkSize)
                    onProgress((offset.toFloat() / total).coerceIn(0f, 1f))
                }

                // Rate limit or server fault: the session survives, so retry
                // this chunk rather than abandoning the whole upload.
                response.status.value == 429 || response.status.value >= 500 -> {
                    if (++attempts > MAX_CHUNK_ATTEMPTS) {
                        throw DriveApiException(
                            response.status.value,
                            "Upload stalled at $offset/$total after $attempts attempts",
                            retryable = true,
                        )
                    }
                }

                else -> throw DriveApiException(
                    response.status.value,
                    "Upload failed (${response.status.value}): ${response.bodyAsText().take(200)}",
                    retryable = false,
                )
            }
        }
    }

    private companion object {
        /**
         * Drive requires chunks to be a multiple of 256 KiB (except the last).
         * 8 MiB balances request overhead against how much work is repeated
         * when a chunk has to be retried.
         */
        const val CHUNK_SIZE = 8 * 1024 * 1024

        const val MAX_CHUNK_ATTEMPTS = 5
    }
}
