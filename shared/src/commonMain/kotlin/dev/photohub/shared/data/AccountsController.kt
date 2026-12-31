package dev.photohub.shared.data

import dev.photohub.shared.auth.DriveAccountFactory
import dev.photohub.shared.auth.DriveLinkCoordinator
import dev.photohub.shared.auth.MegaAccounts
import dev.photohub.shared.auth.NasAccounts
import dev.photohub.shared.auth.GoogleOAuthConfig
import dev.photohub.shared.auth.OAuthConfigLoader
import dev.photohub.shared.model.LocalSourceConfig
import dev.photohub.shared.model.SourceConfig
import dev.photohub.shared.model.SourceType
import dev.photohub.shared.model.StorageQuota
import dev.photohub.shared.platform.BackgroundScheduler
import dev.photohub.shared.source.drive.DriveSourceConfig
import dev.photohub.shared.source.mega.MegaSourceConfig
import dev.photohub.shared.source.nas.NasSourceConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.random.Random
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Drives the sources screen: every configured source instance, plus linking,
 * disconnecting and picking the Local Photo Sync and Move destinations.
 *
 * The "not configured" state is modelled explicitly rather than treated as an
 * error. A fresh install has no OAuth client id, and that is a setup step the
 * user has to perform — not a failure. Collapsing it into a generic error would
 * leave them with no idea what to do next.
 */
class AccountsController(
    private val repository: MediaRepository,
    private val drives: DriveAccountFactory,
    private val megas: MegaAccounts,
    private val nas: NasAccounts,
    private val oauthConfig: GoogleOAuthConfig,
    private val uploads: UploadManager,
    private val scheduler: BackgroundScheduler = BackgroundScheduler(),
    /** Overridable so tests can use predictable ids. */
    private val generateSourceId: () -> String = { newDriveSourceId() },
) {
    enum class LinkState {
        /** No OAuth client id supplied yet; the user must do setup first. */
        NOT_CONFIGURED,
        NOT_LINKED,
        LINKING,
        LINKED,
        /** A source row for a provider that has no implementation yet. */
        UNSUPPORTED,
    }

    /** One configured source instance as the screen renders it. */
    data class SourceAccount(
        val id: String,
        val type: SourceType,
        val displayName: String,
        val state: LinkState,
        /** Whether this source can receive Local Photo Sync (Drive/MEGA only). */
        val canUpload: Boolean = false,
        val isUploadTarget: Boolean = false,
        /** Whether this source can receive a Move chosen at action time. */
        val canReceiveMoves: Boolean = false,
        /** Whether an image from this source can be overwritten by Edit. */
        val canEdit: Boolean = false,
        /** False after Disconnect: credentials are kept but syncing is paused. */
        val enabled: Boolean = true,
        /** Whether this source's items are shown in the timeline. */
        val showInTimeline: Boolean = true,
        /** Account-wide storage quota, fetched only while this screen is open. */
        val quota: StorageQuota? = null,
        /** A link attempt (connect/reconnect) that failed; cleared by retrying the dialog. */
        val error: String? = null,
        /**
         * The last *sync* attempt failed (account blocked, host unreachable…).
         * Persisted, so it survives a restart, and shown as an alert icon
         * rather than inline text since it can happen to an otherwise-linked
         * source at any time. Cleared by [retrySource].
         */
        val syncError: String? = null,
        /** Queued/running/failed/unqueued camera-upload counts, non-zero only for the upload target. */
        val queueStatus: UploadManager.QueueStatus = UploadManager.QueueStatus(),
        /**
         * Non-secret link-dialog prefill, decoded from this source's
         * `configJson` (never parsed back out of [displayName], which is a
         * human label the user cannot be expected to keep machine-readable).
         */
        val accountEmail: String? = null,
        val nasHost: String = "",
        val nasUsername: String = "",
        val nasRemotePath: String = "/share/Photos",
        val nasPort: Int = 22,
        /** Whether this MEGA account previously needed a 2FA code to sign in. */
        val megaNeedsMfa: Boolean = false,
        /** Decoded local-source config (roots / buckets), for LOCAL sources. */
        val localConfig: LocalSourceConfig? = null,
    )

    /**
     * The most recent link attempt that failed. Kept in state (not just on the
     * source card) so the still-open link dialog can show the reason inline
     * and keep every field the user typed.
     */
    data class LinkFailure(
        val sourceId: String?,
        val type: SourceType,
        val message: String,
        /** MEGA only: the dialog should reveal its 2FA field now. */
        val needsMfa: Boolean = false,
    )

    data class State(
        val sources: List<SourceAccount> = emptyList(),
        /** Set after a successful action so the UI can confirm it. */
        val message: String? = null,
        val quotaLoading: Boolean = false,
        val oauthConfigured: Boolean = true,
        /** Where to put `google-oauth.json`, shown when OAuth is not configured. */
        val setupPath: String = OAuthConfigLoader.expectedPath(),
        /** Source currently linking, including a not-yet-created new source. */
        val linkingId: String? = null,
        /** Last failed link attempt, for the dialog's inline error. */
        val linkFailure: LinkFailure? = null,
        /**
         * One-shot post-connect prompt: a Drive/MEGA source that was just
         * linked while no upload target existed. Cleared by "Not now", by
         * choosing the target from its card, or after "Sync now".
         */
        val syncPromptSourceId: String? = null,
        /** True once the prompt's "Use" was tapped ("Sync now" is offered next). */
        val syncPromptChosen: Boolean = false,
    )

    /** Transient UI detail kept outside [State] so a storage refresh cannot lose it. */
    private var linkingId: String? = null
    private val errors = mutableMapOf<String, String>()
    /** Provider for errors that occurred before a Source row existed. */
    private val errorTypes = mutableMapOf<String, SourceType>()
    /** Last known quota per source; kept so an offline visit still shows a value. */
    private val quotas = mutableMapOf<String, StorageQuota>()
    private var quotaLoading = false
    private var message: String? = null
    private var linkFailure: LinkFailure? = null
    private var syncPromptSourceId: String? = null
    private var syncPromptChosen: Boolean = false

    private val _state = MutableStateFlow(buildState())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Recomputes from storage; call when the screen is shown. */
    fun refresh() {
        _state.value = buildState()
    }

    /**
     * Fetches account-wide storage quota for each connected Drive source.
     *
     * Called from the sources screen only. It is deliberately not part of sync:
     * quota is informational, changes independently of our index, and a network
     * failure must not affect the timeline. The last successful value stays on
     * screen when a later fetch fails.
     */
    suspend fun refreshQuotas() {
        val connected = repository.allSources().filter { source ->
            source.enabled && when (source.type) {
                SourceType.GOOGLE_DRIVE -> drives.isLinked(source.id)
                SourceType.MEGA -> megas.isLinked(source.id)
                else -> false
            }
        }
        if (connected.isEmpty()) return

        quotaLoading = true
        publish()
        for (source in connected) {
            val quota = when (source.type) {
                SourceType.MEGA -> megas.quota(source.id)
                else -> {
                    // `about` is already a Result — no need for a second runCatching.
                    val details = drives.forSource(source.id).api.about().getOrNull()?.storageQuota
                    details?.let {
                        StorageQuota(
                            limitBytes = it.limit?.toLongOrNull(),
                            usedBytes = it.usage?.toLongOrNull(),
                            usedInDriveBytes = it.usageInDrive?.toLongOrNull(),
                        )
                    }
                }
            }
            if (quota != null) quotas[source.id] = quota
        }
        quotaLoading = false
        publish()
    }

    /**
     * Re-arms background upload at app start when an account is linked.
     *
     * WorkManager schedules survive restarts, but not an app reinstall or a
     * "clear data", and a user who linked in an older build never got the
     * schedule at all. Re-asserting it is cheap: the periodic request uses KEEP,
     * so an existing schedule is left alone rather than restarted.
     */
    fun syncBackgroundWork() {
        scheduler.setCameraUploadEnabled(repository.uploadTarget()?.enabled == true)
    }

    /**
     * Explicit "upload now", for when the user does not want to wait.
     *
     * Also the one path that requeues FAILED items: an explicit tap means
     * "try again, including the ones that gave up", while the periodic
     * pass must not keep resurrecting permanently failing items unasked.
     */
    fun uploadNow() {
        repository.uploadTarget()?.let { uploads.requeueFailed(it.id) }
        scheduler.requestUploadNow()
        publish()
    }

    /**
     * Runs the Google sign-in flow for a new or previously disconnected source.
     *
     * Passing no id creates a new instance with its own credential namespace;
     * passing an existing id re-links that account. On success the source row
     * is created (or re-enabled) and, if it is the first cloud, made the camera
     * upload target.
     */
    suspend fun linkDrive(sourceId: String? = null): Boolean {
        if (!oauthConfig.isConfigured) {
            val id = sourceId ?: DriveSourceConfig.SOURCE_ID
            val reason = "No Google OAuth client ID found. See README → Connecting Google Drive."
            errors[id] = reason
            errorTypes[id] = SourceType.GOOGLE_DRIVE
            linkFailure = LinkFailure(id, SourceType.GOOGLE_DRIVE, reason)
            publish()
            return false
        }

        val id = sourceId ?: generateSourceId()
        linkingId = id
        errors.remove(id)
        linkFailure = null
        errorTypes[id] = SourceType.GOOGLE_DRIVE
        publish()

        val account = drives.forSource(id)
        return when (val outcome = account.link.link()) {
            is DriveLinkCoordinator.Outcome.Success -> {
                linkingId = null

                // A label is a convenience, not a precondition: if `about`
                // fails (offline, tightened scope), the source still works.
                val email = account.api.about().getOrNull()?.user?.emailAddress
                    ?.takeIf { it.isNotBlank() }
                val displayName = if (email != null) "Google Drive ($email)" else "Google Drive"

                val existing = repository.sourceById(id)
                val previousConfig = existing?.configJson?.let { json ->
                    runCatching { Json.decodeFromString<DriveSourceConfig>(json) }.getOrNull()
                }
                val config = (previousConfig ?: DriveSourceConfig()).copy(accountEmail = email)

                // Linking never silently turns on Local Photo Sync — only a
                // re-link of a source that was already the target stays one.
                // Otherwise the user must choose "Use for photo sync"
                // explicitly, or a test device could end up quietly backing
                // its camera roll up to someone else's real account.
                val makeTarget = existing?.isUploadTarget == true

                repository.upsertCloudSource(
                    id = id,
                    type = SourceType.GOOGLE_DRIVE,
                    displayName = displayName,
                    configJson = Json.encodeToString(config),
                    enabled = true,
                    makeUploadTarget = makeTarget,
                )
                if (makeTarget) scheduler.setCameraUploadEnabled(true)
                message = if (makeTarget) {
                    "$displayName connected. New photos will be copied to it."
                } else {
                    "$displayName connected. Choose \"Use for photo sync\" to back up this device's camera roll there."
                }
                offerSyncPrompt(id, makeTarget)
                publish()
                true
            }

            is DriveLinkCoordinator.Outcome.Failed -> {
                linkingId = null
                errors[id] = outcome.reason
                linkFailure = LinkFailure(id, SourceType.GOOGLE_DRIVE, outcome.reason)
                publish()
                false
            }
        }
    }

    /**
     * Arms the one-shot post-connect prompt when a freshly linked uploadable
     * source is not the target and nothing else is either. Linking itself
     * never sets the target — only the prompt's explicit "Use" tap does.
     * (NAS never arms it: it is read-only and can never be a sync target.)
     */
    private fun offerSyncPrompt(id: String, isExistingTarget: Boolean) {
        if (!isExistingTarget && repository.uploadTarget() == null) {
            syncPromptSourceId = id
            syncPromptChosen = false
        }
    }

    /**
     * Connects a MEGA account with email/password (and an optional 2FA code).
     *
     * Only the resumable session is stored; the password is never persisted.
     * On success a new source instance is created and, if no cloud owns camera
     * uploads yet, it becomes the upload target.
     */
    suspend fun linkMega(
        email: String,
        password: String,
        mfa: String? = null,
        sourceId: String? = null,
    ): Result<String> {
        val id = sourceId ?: ("mega_" + Random.nextBytes(4).joinToString("") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        })
        linkingId = id
        errors.remove(id)
        linkFailure = null
        errorTypes[id] = SourceType.MEGA
        publish()

        val outcome = megas.link(id, email, password, mfa)
        val label = outcome.getOrNull()?.ifBlank { "MEGA" }
        return if (label != null) {
            linkingId = null
            val displayName = "MEGA ($label)"

            val existing = repository.sourceById(id)
            val previousConfig = existing?.configJson?.let { json ->
                runCatching { Json.decodeFromString<MegaSourceConfig>(json) }.getOrNull()
            }
            val config = (previousConfig ?: MegaSourceConfig()).copy(
                accountEmail = label,
                // Remember that this account needed 2FA so the dialog can
                // show the field expanded next time (the code itself is
                // never stored).
                needsMfa = previousConfig?.needsMfa == true || !mfa.isNullOrBlank(),
            )

            // See the matching comment in linkDrive(): only a re-link of a
            // source that was already the target stays one.
            val makeTarget = existing?.isUploadTarget == true
            repository.upsertCloudSource(
                id = id,
                type = SourceType.MEGA,
                displayName = displayName,
                configJson = Json.encodeToString(config),
                enabled = true,
                makeUploadTarget = makeTarget,
            )
            if (makeTarget) scheduler.setCameraUploadEnabled(true)
            message = if (makeTarget) {
                "$displayName connected. New photos will be copied to it."
            } else {
                "$displayName connected. Choose \"Use for photo sync\" to back up this device's camera roll there."
            }
            offerSyncPrompt(id, makeTarget)
            publish()
            Result.success(id)
        } else {
            linkingId = null
            val reason = outcome.exceptionOrNull()?.message ?: "Could not connect to MEGA."
            errors[id] = reason
            // Any first failure reveals the 2FA field: a missing code is the
            // most common cause, and the dialog stays open with its fields
            // intact so the user can just add it and retry.
            linkFailure = LinkFailure(id, SourceType.MEGA, reason, needsMfa = true)
            publish()
            Result.failure(IllegalStateException(reason))
        }
    }

    /**
     * Connects a NAS archive over SFTP with a host/username/password and the
     * folder to index. The password is verified against the NAS before being
     * stored; nothing in this source is ever an upload target.
     */
    suspend fun linkNas(
        host: String,
        username: String,
        password: String,
        remotePath: String,
        port: Int = 22,
        sourceId: String? = null,
    ): Result<String> {
        val id = sourceId ?: ("nas_" + Random.nextBytes(4).joinToString("") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        })
        linkingId = id
        errors.remove(id)
        linkFailure = null
        errorTypes[id] = SourceType.NAS_ARCHIVE
        publish()

        val outcome = nas.link(id, host, port, username, password, remotePath)
        val label = outcome.getOrNull()
        return if (label != null) {
            linkingId = null
            val displayName = "NAS ($label)"
            val config = NasSourceConfig(host = host, port = port, username = username, remotePath = remotePath)

            repository.upsertCloudSource(
                id = id,
                type = SourceType.NAS_ARCHIVE,
                displayName = displayName,
                configJson = Json.encodeToString(config),
                enabled = true,
                // Read-only: never becomes the upload target.
                makeUploadTarget = false,
            )
            message = "$displayName connected."
            publish()
            Result.success(id)
        } else {
            linkingId = null
            val reason = outcome.exceptionOrNull()?.message ?: "Could not connect to the NAS."
            errors[id] = reason
            linkFailure = LinkFailure(id, SourceType.NAS_ARCHIVE, reason)
            publish()
            Result.failure(IllegalStateException(reason))
        }
    }

    /**
     * Turns one source off. The stored sign-in is deliberately kept: NAS has no
     * token to refresh, so clearing its password here meant re-entering it after
     * every pause. Indexed rows are kept too, so the timeline does not suddenly
     * lose entries. Only [deleteSource] forgets credentials.
     */
    suspend fun unlinkSource(id: String) {
        val source = repository.sourceById(id) ?: return
        repository.upsertCloudSource(
            id = id,
            type = source.type,
            displayName = source.displayName,
            configJson = source.configJson,
            enabled = false,
        )
        if (source.isUploadTarget) repository.clearUploadTarget(id)
        if (source.isMoveTarget) repository.clearMoveTarget(id)
        if (syncPromptSourceId == id) {
            syncPromptSourceId = null
            syncPromptChosen = false
        }
        updateScheduler()

        message = "${source.displayName} turned off. Sign-in details are kept."
        errors.remove(id)
        publish()
    }

    /**
     * Turns a previously paused source back on without asking for credentials
     * again. Upload/move destinations stay cleared so reconnecting never quietly
     * restarts camera uploads.
     */
    suspend fun reconnectSource(id: String) {
        val source = repository.sourceById(id) ?: return
        if (!isLinked(source)) {
            message = "Sign in to ${source.displayName} again before turning it on."
            publish()
            return
        }
        repository.upsertCloudSource(
            id = id,
            type = source.type,
            displayName = source.displayName,
            configJson = source.configJson,
            enabled = true,
        )
        updateScheduler()

        message = "${source.displayName} turned back on."
        errors.remove(id)
        publish()
    }

    private fun isLinked(source: SourceConfig): Boolean = when (source.type) {
        SourceType.GOOGLE_DRIVE -> drives.isLinked(source.id)
        SourceType.MEGA -> megas.isLinked(source.id)
        SourceType.NAS_ARCHIVE -> nas.isLinked(source.id)
        SourceType.LOCAL -> true
        else -> false
    }

    private suspend fun clearCredentials(source: SourceConfig): Boolean = when (source.type) {
        SourceType.MEGA -> {
            megas.unlink(source.id)
            true
        }
        SourceType.GOOGLE_DRIVE -> {
            drives.forSource(source.id).tokens.unlink()
            true
        }
        SourceType.NAS_ARCHIVE -> {
            nas.unlink(source.id)
            true
        }
        else -> false
    }

    /**
     * Forgets a source entry completely — credentials, queued uploads and the
     * indexed rows that came from it. Disconnect is the gentle version that
     * keeps the card and its history; this is the explicit "remove it" action.
     * Nothing in the cloud or on the NAS is deleted.
     */
    suspend fun deleteSource(id: String) {
        val source = repository.sourceById(id) ?: return
        clearCredentials(source)
        repository.deleteSource(id)
        if (linkingId == id) linkingId = null
        if (syncPromptSourceId == id) {
            syncPromptSourceId = null
            syncPromptChosen = false
        }
        errors.remove(id)
        errorTypes.remove(id)
        quotas.remove(id)
        updateScheduler()
        message = "${source.displayName} entry removed."
        publish()
    }

    /** Makes this cloud the destination for Local Photo Sync. Exactly one may be. */
    fun setUploadTarget(id: String) {
        if (!applyUploadTarget(id)) return
        // Choosing it from the source card answers the post-connect prompt
        // too; the card itself then offers "Sync now".
        if (syncPromptSourceId == id) {
            syncPromptSourceId = null
            syncPromptChosen = false
        }
        publish()
    }

    /** The prompt's explicit "Use" tap: the only path that arms the prompt's source. */
    fun acceptSyncPrompt() {
        val id = syncPromptSourceId ?: return
        if (!applyUploadTarget(id)) {
            dismissSyncPrompt()
            return
        }
        syncPromptChosen = true
        publish()
    }

    /** The prompt's "Not now": one-shot, so it is never offered again for this link. */
    fun dismissSyncPrompt() {
        syncPromptSourceId = null
        syncPromptChosen = false
        publish()
    }

    /** "Sync now" after choosing via the prompt; also closes the prompt. */
    fun syncNowFromPrompt() {
        uploadNow()
        syncPromptSourceId = null
        syncPromptChosen = false
        publish()
    }

    /** Clears the inline link-dialog error (e.g. when the dialog is dismissed). */
    fun clearLinkFailure() {
        linkFailure = null
        publish()
    }

    /** Sets the upload target without publishing; returns false when refused. */
    private fun applyUploadTarget(id: String): Boolean {
        val source = repository.sourceById(id) ?: return false
        if (source.type !in setOf(SourceType.GOOGLE_DRIVE, SourceType.MEGA) || !source.enabled) return false

        repository.upsertCloudSource(
            id = id,
            type = source.type,
            displayName = source.displayName,
            configJson = source.configJson,
            enabled = source.enabled,
            makeUploadTarget = true,
        )
        scheduler.setCameraUploadEnabled(true)
        message = "Local Photo Sync now writes to ${source.displayName}."
        return true
    }

    /** Replaces the desktop local source's folder roots. */
    fun setLocalRoots(roots: List<String>) {
        updateLocalConfig { it.copy(roots = roots.map { r -> r.trim() }.filter { r -> r.isNotEmpty() }.distinct()) }
    }

    /** Replaces the Android local source's bucket allow-list (empty = all). */
    fun setLocalIncludeBuckets(buckets: List<String>) {
        updateLocalConfig { it.copy(includeBuckets = buckets.distinct()) }
    }

    /**
     * Toggles one Android bucket checkbox, where an empty current list means
     * every bucket in [knownBuckets] (see [LocalSourceConfig.toggleIncludedBucket]).
     */
    fun toggleLocalBucket(bucket: String, knownBuckets: List<String>) {
        updateLocalConfig { config ->
            config.copy(
                includeBuckets = LocalSourceConfig.toggleIncludedBucket(
                    current = config.includeBuckets,
                    bucket = bucket,
                    allBuckets = knownBuckets,
                ),
            )
        }
    }

    private fun updateLocalConfig(transform: (LocalSourceConfig) -> LocalSourceConfig) {
        val existing = repository.sourceById(LocalSourceConfig.SOURCE_ID)
            ?: repository.ensureLocalSource()
        val current = runCatching { Json.decodeFromString<LocalSourceConfig>(existing.configJson) }
            .getOrElse { LocalSourceConfig() }
        val next = transform(current)
        if (next == current) return
        repository.upsertCloudSource(
            id = existing.id,
            type = SourceType.LOCAL,
            displayName = existing.displayName,
            configJson = Json.encodeToString(next),
            enabled = existing.enabled,
        )
        publish()
    }

    /** Shows or hides one source's photos in the timeline. */
    fun setSourceVisible(id: String, show: Boolean) {
        if (repository.sourceById(id) == null) return
        repository.setSourceVisible(id, show)
        message = "${sourceDisplay(id)} ${if (show) "shown" else "hidden"} in the timeline."
        publish()
    }

    private fun sourceDisplay(id: String): String =
        repository.sourceById(id)?.displayName ?: id

    /** Clears a one-shot message or error after the UI has shown it. */
    fun consumeMessage() {
        message = null
        errors.clear()
        errorTypes.clear()
        linkFailure = null
        publish()
    }

    private fun updateScheduler() {
        scheduler.setCameraUploadEnabled(repository.uploadTarget()?.enabled == true)
    }

    private fun publish() {
        _state.value = buildState()
    }

    private fun buildState(): State {
        val configured = repository.allSources()
        val rows = configured.map { source ->
            val linked = isLinked(source)
            // Link-dialog prefill comes from the stored config, never from
            // the display name: labels are for humans and may be renamed.
            val megaConfig = if (source.type == SourceType.MEGA) {
                runCatching { Json.decodeFromString<MegaSourceConfig>(source.configJson) }.getOrNull()
            } else {
                null
            }
            val driveConfig = if (source.type == SourceType.GOOGLE_DRIVE) {
                runCatching { Json.decodeFromString<DriveSourceConfig>(source.configJson) }.getOrNull()
            } else {
                null
            }
            val nasConfig = if (source.type == SourceType.NAS_ARCHIVE) {
                runCatching { Json.decodeFromString<NasSourceConfig>(source.configJson) }.getOrNull()
            } else {
                null
            }
            val localConfig = if (source.type == SourceType.LOCAL) {
                runCatching { Json.decodeFromString<LocalSourceConfig>(source.configJson) }
                    .getOrElse { LocalSourceConfig() }
            } else {
                null
            }
            SourceAccount(
                id = source.id,
                type = source.type,
                displayName = source.displayName,
                state = when {
                    source.type !in SUPPORTED_TYPES -> LinkState.UNSUPPORTED
                    !oauthConfig.isConfigured && source.type == SourceType.GOOGLE_DRIVE -> LinkState.NOT_CONFIGURED
                    source.id == linkingId -> LinkState.LINKING
                    linked -> LinkState.LINKED
                    else -> LinkState.NOT_LINKED
                },
                canUpload = source.type == SourceType.GOOGLE_DRIVE || source.type == SourceType.MEGA,
                isUploadTarget = source.isUploadTarget,
                canReceiveMoves = source.enabled && source.type in MOVE_DESTINATION_TYPES,
                canEdit = source.enabled && source.type in EDITABLE_TYPES,
                enabled = source.enabled,
                showInTimeline = source.showInTimeline,
                quota = quotas[source.id],
                error = errors[source.id],
                syncError = source.lastSyncError,
                queueStatus = if (source.isUploadTarget) {
                    uploads.queueStatus(
                        source.id,
                        localSourceIds = configured
                            .filter { it.type == SourceType.LOCAL }
                            .map { it.id },
                    )
                } else {
                    UploadManager.QueueStatus()
                },
                accountEmail = megaConfig?.accountEmail ?: driveConfig?.accountEmail,
                nasHost = nasConfig?.host.orEmpty(),
                nasUsername = nasConfig?.username.orEmpty(),
                nasRemotePath = nasConfig?.remotePath?.takeIf { it.isNotBlank() } ?: "/share/Photos",
                nasPort = nasConfig?.port ?: 22,
                megaNeedsMfa = megaConfig?.needsMfa == true,
                localConfig = localConfig,
            )
        }.toMutableList()

        // A first-time link that failed has no Source row, but its error still
        // needs a card to live on — otherwise the "+" flow fails silently.
        for ((id, error) in errors) {
            if (configured.none { it.id == id }) {
                val type = errorTypes[id] ?: SourceType.GOOGLE_DRIVE
                rows += SourceAccount(
                    id = id,
                    type = type,
                    displayName = when (type) {
                        SourceType.MEGA -> "MEGA"
                        SourceType.NAS_ARCHIVE -> "NAS archive"
                        else -> "Google Drive"
                    },
                    state = when {
                        !oauthConfig.isConfigured && type == SourceType.GOOGLE_DRIVE -> LinkState.NOT_CONFIGURED
                        else -> LinkState.NOT_LINKED
                    },
                    canUpload = type != SourceType.NAS_ARCHIVE,
                    canEdit = type in EDITABLE_TYPES,
                    enabled = false,
                    quota = quotas[id],
                    error = error,
                )
            }
        }

        return State(
            sources = rows,
            message = message,
            quotaLoading = quotaLoading,
            oauthConfigured = oauthConfig.isConfigured,
            linkingId = linkingId,
            linkFailure = linkFailure,
            syncPromptSourceId = syncPromptSourceId,
            syncPromptChosen = syncPromptChosen,
        )
    }

    companion object {
        /** Provider types the sources screen can actually connect. */
        private val SUPPORTED_TYPES =
            setOf(SourceType.LOCAL, SourceType.GOOGLE_DRIVE, SourceType.MEGA, SourceType.NAS_ARCHIVE)

        /** Sources with a write implementation, offered as per-move destinations. */
        private val MOVE_DESTINATION_TYPES =
            setOf(SourceType.GOOGLE_DRIVE, SourceType.MEGA, SourceType.NAS_ARCHIVE)

        /** Sources with an in-place Edit implementation; videos remain excluded. */
        private val EDITABLE_TYPES =
            setOf(
                SourceType.LOCAL,
                SourceType.GOOGLE_DRIVE,
                SourceType.MEGA,
                SourceType.NAS_ARCHIVE,
            )

        /**
         * Instance ids must be unique per account. The legacy single-account id is
         * kept as the prefix so existing installs keep their credential keys and
         * Source row, with no migration.
         */
        private fun newDriveSourceId(): String {
            val suffix = Random.nextBytes(4).joinToString("") { byte ->
                (byte.toInt() and 0xff).toString(16).padStart(2, '0')
            }
            return "${DriveSourceConfig.SOURCE_ID}_$suffix"
        }
    }
}
