package dev.photohub.shared.model

import kotlinx.serialization.Serializable

/**
 * Decoded form of [SourceConfig.configJson] for a [SourceType.LOCAL] source.
 *
 * On Android the camera roll is enumerated through MediaStore, so [roots] is
 * ignored — the OS decides what the app may see based on the granted media
 * permission. On desktop there is no media index, so [roots] lists the
 * directories to walk (defaulting to the user's Pictures folder).
 *
 * [includeBuckets] applies on Android only: MediaStore "buckets" (the folders
 * media lives in, identified by their relative path such as `DCIM/Camera` or
 * `Pictures/Screenshots`). Empty means *all* buckets — the historical
 * behaviour, kept as the canonical "everything" value so an unconfigured
 * install indexes the whole device library.
 */
@Serializable
data class LocalSourceConfig(
    val roots: List<String> = emptyList(),
    val includeVideos: Boolean = true,
    val includeBuckets: List<String> = emptyList(),
) {
    /**
     * Whether media in [bucket] should be indexed. [bucket] is the bucket id
     * as derived by the Android scanner (relative path without a trailing
     * slash); on pre-Android-10 devices only the leaf bucket name is
     * available, so a leaf-name match against a stored path id also counts.
     * Unknown buckets are excluded only when a filter is actually set.
     */
    fun includesBucket(bucket: String?): Boolean {
        if (includeBuckets.isEmpty()) return true
        val id = bucket?.takeIf { it.isNotBlank() } ?: return false
        if (id in includeBuckets) return true
        val leaf = id.substringAfterLast('/')
        return includeBuckets.any { it.substringAfterLast('/') == leaf }
    }

    companion object {
        /** Stable id for the single device-local source. */
        const val SOURCE_ID: String = "local"

        /**
         * Toggles [bucket] in an include-list where empty means "all bucket in
         * [allBuckets]". Unchecking from the all state materialises
         * all-but-that bucket; re-checking the last missing bucket collapses
         * back to the canonical empty list. Pure, so the sources screen and
         * its tests share exactly one definition of the checkbox behaviour.
         */
        fun toggleIncludedBucket(
            current: List<String>,
            bucket: String,
            allBuckets: List<String>,
        ): List<String> {
            val effective = current.ifEmpty { allBuckets }
            val next = if (bucket in effective) {
                effective - bucket
            } else {
                (effective + bucket).distinct()
            }
            return if (next.containsAll(allBuckets) && allBuckets.isNotEmpty()) {
                emptyList()
            } else {
                next
            }
        }
    }
}
