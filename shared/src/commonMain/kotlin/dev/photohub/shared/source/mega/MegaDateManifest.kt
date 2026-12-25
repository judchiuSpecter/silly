package dev.photohub.shared.source.mega

import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Capture-date sidecar for MEGA libraries Silly itself imported.
 *
 * MEGA stamps every node with its upload time and the SDK offers no way to
 * set a node's timestamp, so a library imported from elsewhere (an iCloud
 * backup folder, say) would otherwise sort by import day. Silly keeps the
 * real capture dates in a small JSON sidecar, `photohub-dates.json`, stored
 * in the `PhotoHub` folder next to the `YYYY/MM` upload tree:
 *
 * ```json
 * { "IMG_0047.MOV": 1735689600000, "IMG_0868.HEIC": 1770595200000 }
 * ```
 *
 * Keys are display names (iCloud-style names are unique in practice), values
 * are epoch milliseconds. [MegaSource.list] applies the manifest over the
 * node timestamp; [MegaUploadTarget] merges an entry for each file it
 * uploads from a real desktop path. The manifest is an optimisation for
 * imported libraries only — files Silly uploads from a phone keep their
 * node timestamps, and a missing or unreadable manifest changes nothing.
 */
const val MEGA_DATE_MANIFEST_NAME = "photohub-dates.json"

/** Folder the manifest lives in, matching the `PhotoHub/YYYY/MM` upload tree. */
const val MEGA_DATE_MANIFEST_FOLDER = "PhotoHub"

private val manifestJson = Json { ignoreUnknownKeys = true }

/** Parses manifest text; blank or malformed input yields an empty manifest. */
fun parseMegaDateManifest(jsonText: String?): Map<String, Long> {
    if (jsonText.isNullOrBlank()) return emptyMap()
    val parsed = runCatching {
        manifestJson.decodeFromString<Map<String, Long>>(jsonText)
    }.getOrDefault(emptyMap())
    return parsed.filterValues { it > 0L }
}

/** Serialises deterministically (sorted keys) so diffs stay readable. */
fun serializeMegaDateManifest(manifest: Map<String, Long>): String =
    manifestJson.encodeToString(
        MapSerializer(String.serializer(), Long.serializer()),
        manifest.toSortedMap(),
    )

/** The date [MegaSource] should report for [displayName]. */
fun resolveMegaDateTaken(
    displayName: String,
    manifest: Map<String, Long>,
    fallbackEpochMs: Long,
): Long = manifest[displayName] ?: fallbackEpochMs
