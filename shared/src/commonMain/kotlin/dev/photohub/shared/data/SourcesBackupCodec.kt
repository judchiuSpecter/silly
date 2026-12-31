package dev.photohub.shared.data

import dev.photohub.shared.model.SourceConfig
import dev.photohub.shared.platform.fileSystem
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.Path

/**
 * On-disk shape of an exported sources file (suggested name `silly-sources.json`).
 *
 * Deliberately excludes every credential: tokens, passwords and session keys
 * live only in the platform's encrypted
 * [dev.photohub.shared.auth.CredentialStore], never in
 * [SourceConfig.configJson] or here. Every per-provider config class
 * (`DriveSourceConfig`, `MegaSourceConfig`, `NasSourceConfig`,
 * `LocalSourceConfig`) already holds only non-secret settings by design — root
 * folder, account email for display, host, folder path — so
 * [SourceConfig.configJson] can be copied through as-is. Importing a file
 * therefore always leaves every cloud/NAS entry un-authenticated: the user
 * signs in again per source, same as a fresh "Connect".
 */
@Serializable
data class SourcesBackupFile(
    /** 0 (the default) means the field was absent — never a real export. */
    val version: Int = 0,
    val exportedAtEpochMs: Long = 0L,
    /** Camera-upload pacing cap; see [UploadManager.DEFAULT_MAX_UPLOADS_PER_HOUR]. */
    val maxUploadsPerHour: Int = UploadManager.DEFAULT_MAX_UPLOADS_PER_HOUR,
    val sources: List<BackupSourceEntry> = emptyList(),
)

/** One [SourceConfig] with credentials excluded, as persisted in a backup file. */
@Serializable
data class BackupSourceEntry(
    val id: String,
    /**
     * [dev.photohub.shared.model.SourceType] name, kept as a string so an
     * entry from a provider a build does not recognise can be skipped on
     * import instead of failing to parse the whole file.
     */
    val type: String,
    val displayName: String,
    val enabled: Boolean,
    val isUploadTarget: Boolean,
    val isMoveTarget: Boolean,
    val showInTimeline: Boolean,
    /** Non-secret per-provider settings: root folder, host, account email, etc. */
    val configJson: String,
)

/**
 * Serializes/deserializes [SourcesBackupFile], and validates its version field
 * on the way in so a corrupt or unrelated JSON file gets a clear error rather
 * than a half-imported mess of sources.
 */
object SourcesBackupCodec {
    /** Bumped whenever the file shape changes in a way an older build cannot read. */
    const val CURRENT_VERSION: Int = 1

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    fun serialize(sources: List<SourceConfig>, maxUploadsPerHour: Int, exportedAtEpochMs: Long): String =
        json.encodeToString(
            SourcesBackupFile.serializer(),
            SourcesBackupFile(
                version = CURRENT_VERSION,
                exportedAtEpochMs = exportedAtEpochMs,
                maxUploadsPerHour = maxUploadsPerHour,
                sources = sources.map { it.toBackupEntry() },
            ),
        )

    /**
     * Parses [text] and checks its version is one this build understands.
     * Any parse failure (not JSON, wrong shape) or an unreadable version comes
     * back as a [Result.failure] with a message fit to show the user directly.
     */
    fun deserialize(text: String): Result<SourcesBackupFile> {
        val parsed = runCatching { json.decodeFromString(SourcesBackupFile.serializer(), text) }
            .getOrElse {
                return Result.failure(
                    IllegalArgumentException(
                        "That file is not a valid Silly sources export " +
                            "(${it.message ?: "could not parse JSON"}).",
                    ),
                )
            }

        if (parsed.version !in 1..CURRENT_VERSION) {
            val message = if (parsed.version <= 0) {
                "That file has no sources version field — it is not a Silly sources export."
            } else {
                "That file was exported by a newer version of Silly (format ${parsed.version}); " +
                    "update Silly before importing it."
            }
            return Result.failure(IllegalArgumentException(message))
        }

        return Result.success(parsed)
    }

    private fun SourceConfig.toBackupEntry() = BackupSourceEntry(
        id = id,
        type = type.name,
        displayName = displayName,
        enabled = enabled,
        isUploadTarget = isUploadTarget,
        isMoveTarget = isMoveTarget,
        showInTimeline = showInTimeline,
        configJson = configJson,
    )
}

/**
 * Best-effort write of the current sources config to [path], used as the
 * auto-backup copy that lets Sources offer a one-tap restore after a data
 * wipe even when the user never exported by hand. Failures are swallowed —
 * this is a convenience copy, not the primary (user-chosen) export, so it
 * must never surface an error of its own.
 */
fun writeSourcesAutoBackup(
    path: Path,
    sources: List<SourceConfig>,
    maxUploadsPerHour: Int,
    nowEpochMs: Long,
) {
    runCatching {
        val text = SourcesBackupCodec.serialize(sources, maxUploadsPerHour, nowEpochMs)
        path.parent?.let { fileSystem.createDirectories(it) }
        // Temp-then-rename, same reasoning as SettingsStore: a crash mid-write
        // must not leave a truncated file that later looks like a valid backup.
        val temp = path.parent?.resolve("${path.name}.tmp") ?: path
        fileSystem.write(temp) { writeUtf8(text) }
        if (temp != path) fileSystem.atomicMove(temp, path)
    }
}
