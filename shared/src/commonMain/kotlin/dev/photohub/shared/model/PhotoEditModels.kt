package dev.photohub.shared.model

/**
 * Choices made in the Edit photo dialog.
 *
 * The renderer always writes JPEG bytes, so any non-JPEG source becomes a JPEG
 * even when only resizing was selected. [convertToJpg] still lets the user ask
 * explicitly, and a JPEG source keeps its name when it is merely recompressed.
 */
data class PhotoEditOptions(
    val convertToJpg: Boolean = false,
    val reduceSize: Boolean = false,
    /** 100 keeps the original dimensions; 0 clamps the longest edge to 1px. */
    val percent: Int = 100,
) {
    val hasChanges: Boolean get() = convertToJpg || reduceSize
}

/** Dimensions and byte size of one rendered edit, used for the live estimate. */
data class PhotoEditEstimate(
    val originalBytes: Long,
    val estimatedBytes: Long,
    val originalWidth: Int?,
    val originalHeight: Int?,
    val outputWidth: Int?,
    val outputHeight: Int?,
)

/** Result of decoding, scaling and re-encoding one image. */
data class RenderedImage(
    val width: Int,
    val height: Int,
    val sizeBytes: Long,
    /** Dimensions before the reduction was applied; equals width/height at 100%. */
    val originalWidth: Int,
    val originalHeight: Int,
)

/**
 * The edited JPEG handed to a [dev.photohub.shared.source.MediaSource].
 *
 * [localPath] is a private cache file owned by the caller; sources copy from it
 * and must read it back before replacing the original. [dateTakenEpochMs] is the
 * original capture time and must be preserved by every replacement.
 */
data class EditedMedia(
    val localPath: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val contentHash: String?,
    val dateTakenEpochMs: Long,
)
