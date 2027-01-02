package dev.photohub.shared.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.photohub.shared.data.AccountsController
import dev.photohub.shared.data.AccountsController.LinkState
import dev.photohub.shared.data.AccountsController.SourceAccount
import dev.photohub.shared.data.ArchiveController
import dev.photohub.shared.data.PhotoActionsController
import dev.photohub.shared.data.ThemeMode
import dev.photohub.shared.model.LocalSourceConfig
import dev.photohub.shared.model.SourceType
import dev.photohub.shared.platform.MediaBucketCandidate
import dev.photohub.shared.platform.LocalFolderCandidate
import dev.photohub.shared.platform.androidMediaBuckets
import dev.photohub.shared.platform.desktopLocalFolderCandidates
import dev.photohub.shared.platform.pickDesktopFolder
import dev.photohub.shared.platform.rememberExportFileLauncher
import dev.photohub.shared.platform.rememberImportFileLauncher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Clock

/**
 * Sources screen: every configured source instance, an "add source" picker, and
 * the settings that are not tied to a particular source.
 *
 * Deliberately plain. The design goal is a Google-Photos-shaped timeline
 * without the surrounding product, so settings are a short list of real
 * decisions rather than a browsable tree.
 */
@Composable
fun AccountsScreen(
    controller: AccountsController,
    archiveController: ArchiveController? = null,
    photoActions: PhotoActionsController? = null,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    confirmDelete: Boolean = true,
    onConfirmDeleteChange: (Boolean) -> Unit = {},
    maxUploadsPerHour: Int = 300,
    onMaxUploadsPerHourChange: (Int) -> Unit = {},
    onRetrySource: (String) -> Unit,
    onOpenTrash: () -> Unit = {},
    /** The source currently being synced by [dev.photohub.shared.data.TimelineController], if any. */
    syncingSourceId: String? = null,
    modifier: Modifier = Modifier,
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    var showAddSource by remember { mutableStateOf(false) }
    var megaTargetId by remember { mutableStateOf<String?>(null) }
    var megaInitialEmail by remember { mutableStateOf("") }
    var showMegaDialogForNew by remember { mutableStateOf(false) }
    var showNasDialog by remember { mutableStateOf(false) }
    var nasTargetId by remember { mutableStateOf<String?>(null) }

    val launchExport = rememberExportFileLauncher(
        suggestedName = AccountsController.EXPORT_FILE_NAME,
        content = controller::exportText,
        onResult = { result ->
            result.exceptionOrNull()?.let { controller.reportExportFailure(it) }
        },
    )
    val launchImport = rememberImportFileLauncher(
        onResult = { result ->
            result.fold(
                onSuccess = { text -> scope.launch { controller.importSources(text) } },
                onFailure = { controller.reportExportFailure(it) },
            )
        },
    )

    // Storage is the source of truth, and it can change while this screen is
    // backgrounded (a link completing, tokens being cleared), so re-read on show.
    LaunchedEffect(Unit) {
        controller.refresh()
        // Quota is a live, account-wide number: fetch only while this screen is
        // open, not as part of the timeline sync.
        controller.refreshQuotas()
    }

    // The upload queue drains on a background worker this screen does not
    // own, so its counts need their own poll to move while "Sync now" (or the
    // periodic worker) is running — refresh() alone only reacts to actions
    // taken from this screen.
    LaunchedEffect(Unit) {
        while (true) {
            delay(2_000)
            controller.refresh()
        }
    }

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Sources", style = MaterialTheme.typography.headlineSmall)

        Text(
            "Every connected source appears in one timeline. One source receives " +
                "Local Photo Sync from this device; moving asks where to send each " +
                "item. Use Show on a source to hide it from the timeline.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        TargetsCard(
            syncTarget = state.sources.firstOrNull { it.isUploadTarget }?.displayName,
        )

        // One-shot post-connect prompt: shown only right after a Drive/MEGA
        // link while no upload target exists. "Use" is the explicit tap that
        // sets the target; nothing here ever sets it automatically.
        state.syncPromptSourceId?.let { promptId ->
            state.sources.firstOrNull { it.id == promptId }?.let { promptSource ->
                if (!promptSource.isUploadTarget || state.syncPromptChosen) {
                    SyncPromptCard(
                        displayName = promptSource.displayName,
                        chosen = state.syncPromptChosen,
                        onUse = { controller.acceptSyncPrompt() },
                        onNotNow = { controller.dismissSyncPrompt() },
                        onSyncNow = { controller.syncNowFromPrompt() },
                    )
                }
            }
        }

        if (!state.oauthConfigured) {
            SetupNeededCard(state.setupPath)
        }

        for (source in state.sources) {
            SourceCard(
                account = source,
                setupPath = state.setupPath,
                quotaLoading = state.quotaLoading,
                isSyncing = source.id == syncingSourceId,
                onLink = {
                    when (source.type) {
                        SourceType.MEGA -> {
                            megaTargetId = source.id
                            // Prefill from the stored config, not by parsing
                            // the display name back apart.
                            megaInitialEmail = source.accountEmail.orEmpty()
                        }
                        SourceType.NAS_ARCHIVE -> nasTargetId = source.id
                        else -> scope.launch { controller.linkDrive(source.id) }
                    }
                },
                onLocalRootsChange = controller::setLocalRoots,
                onToggleLocalBucket = controller::toggleLocalBucket,
                onUnlink = { scope.launch { controller.unlinkSource(source.id) } },
                onReconnect = { scope.launch { controller.reconnectSource(source.id) } },
                onSetTarget = { controller.setUploadTarget(source.id) },
                onSetVisible = { show -> controller.setSourceVisible(source.id, show) },
                onUploadNow = controller::uploadNow,
                onRetry = { onRetrySource(source.id) },
                onDelete = { scope.launch { controller.deleteSource(source.id) } },
            )
        }

        Button(
            onClick = { showAddSource = true },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("+ Add source")
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(onClick = launchExport, modifier = Modifier.weight(1f)) {
                Text("Export sources")
            }
            OutlinedButton(onClick = launchImport, modifier = Modifier.weight(1f)) {
                Text("Import sources")
            }
        }

        if (archiveController != null) {
            ArchiveCard(
                controller = archiveController,
                nasSources = state.sources.filter {
                    it.type == SourceType.NAS_ARCHIVE && it.enabled && it.state == LinkState.LINKED
                },
                hasCloudSource = state.sources.any {
                    (it.type == SourceType.GOOGLE_DRIVE || it.type == SourceType.MEGA) &&
                        it.state == LinkState.LINKED
                },
            )
        }

        CloudCleanupCard()

        if (photoActions != null) {
            FreeUpSpaceCard(photoActions)
        }

        state.message?.let { message ->
            Card(Modifier.fillMaxWidth()) {
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        state.importError?.let { error ->
            Card(Modifier.fillMaxWidth()) {
                Text(
                    error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        AppearanceCard(themeMode = themeMode, onChange = onThemeModeChange)
        ActionsCard(
            confirmDelete = confirmDelete,
            onConfirmDeleteChange = onConfirmDeleteChange,
        )
        UploadRateCard(
            maxUploadsPerHour = maxUploadsPerHour,
            onChange = onMaxUploadsPerHourChange,
        )
        TrashEntryCard(onOpenTrash = onOpenTrash)
    }

    if (showAddSource) {
        AddSourceDialog(
            onDismiss = { showAddSource = false },
            onGoogleDrive = {
                showAddSource = false
                scope.launch { controller.linkDrive() }
            },
            onMega = {
                showAddSource = false
                showMegaDialogForNew = true
                megaTargetId = null
                megaInitialEmail = ""
            },
            onNas = {
                showAddSource = false
                showNasDialog = true
                nasTargetId = null
            },
        )
    }

    if (megaTargetId != null || showMegaDialogForNew) {
        val targetAccount = state.sources.firstOrNull { it.id == megaTargetId }
        LinkMegaDialog(
            initialEmail = megaInitialEmail,
            initialNeedsMfa = targetAccount?.megaNeedsMfa == true ||
                state.linkFailure?.needsMfa == true,
            initialError = state.linkFailure
                ?.takeIf { it.type == SourceType.MEGA }?.message,
            busy = megaTargetId != null && state.linkingId == megaTargetId,
            onDismiss = {
                showMegaDialogForNew = false
                megaTargetId = null
                controller.clearLinkFailure()
            },
            // The dialog owns closing: it stays open (fields intact) until
            // this returns success, and shows the failure inline otherwise.
            onSubmit = { email, password, mfa ->
                controller.linkMega(email, password, mfa, megaTargetId)
            },
        )
    }

    if (nasTargetId != null || showNasDialog) {
        val targetAccount = state.sources.firstOrNull { it.id == nasTargetId }
        LinkNasDialog(
            initialHost = targetAccount?.nasHost.orEmpty(),
            initialUsername = targetAccount?.nasUsername.orEmpty(),
            initialRemotePath = targetAccount?.nasRemotePath ?: "/share/Photos",
            initialPort = targetAccount?.nasPort ?: 22,
            initialError = state.linkFailure
                ?.takeIf { it.type == SourceType.NAS_ARCHIVE }?.message,
            busy = nasTargetId != null && state.linkingId == nasTargetId,
            onDismiss = {
                showNasDialog = false
                nasTargetId = null
                controller.clearLinkFailure()
            },
            onSubmit = { host, username, password, remotePath, port ->
                controller.linkNas(
                    host, username, password, remotePath,
                    port = port,
                    sourceId = nasTargetId,
                )
            },
        )
    }

    if (state.restoreOfferAvailable) {
        AlertDialog(
            onDismissRequest = controller::dismissRestoreOffer,
            title = { Text("Restore previous sources?") },
            text = {
                Text(
                    "A backup of your sources from before was found on this device. " +
                        "Restore it to bring back your settings — you will need to sign " +
                        "in again to each cloud or NAS source.",
                )
            },
            confirmButton = {
                TextButton(onClick = { scope.launch { controller.restoreFromAutoBackup() } }) {
                    Text("Restore")
                }
            },
            dismissButton = {
                TextButton(onClick = controller::dismissRestoreOffer) {
                    Text("Not now")
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceCard(
    account: SourceAccount,
    setupPath: String,
    quotaLoading: Boolean,
    isSyncing: Boolean = false,
    onLink: () -> Unit,
    onUnlink: () -> Unit,
    onReconnect: () -> Unit,
    onSetTarget: () -> Unit,
    onSetVisible: (Boolean) -> Unit,
    onUploadNow: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit,
    onLocalRootsChange: (List<String>) -> Unit = {},
    onToggleLocalBucket: (String, List<String>) -> Unit = { _, _ -> },
) {
    // A disconnected source has no live items to hide, so the toggle is inert
    // until it is connected again (the device source is always live).
    val showEnabled = account.enabled &&
        (account.type == SourceType.LOCAL || account.state == LinkState.LINKED)
    var confirmDelete by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(account.displayName, style = MaterialTheme.typography.titleMedium)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (account.isUploadTarget) {
                            Text(
                                "· Local Photo Sync",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        if (account.syncError != null) {
                            // A plain glyph rather than a material icon: the icon font
                            // extension is not pulled in and this is the one place in
                            // the app that would need it.
                            Text(
                                "  \u26A0",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    // "Connected" alone left the user with no way to tell a healthy
                    // account from one that is stuck or has never actually synced.
                    if (isSyncing) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(14.dp))
                            Text(
                                "  Syncing…",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else if (account.type != SourceType.LOCAL) {
                        Text(
                            formatLastSynced(account.lastSyncedAt),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Show",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (showEnabled) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    Switch(
                        checked = account.showInTimeline,
                        onCheckedChange = onSetVisible,
                        enabled = showEnabled,
                    )
                }
            }

            Text(
                when (account.type) {
                    SourceType.LOCAL -> "This device"
                    SourceType.GOOGLE_DRIVE -> "Google Drive"
                    SourceType.MEGA -> "MEGA"
                    SourceType.ONEDRIVE -> "OneDrive"
                    SourceType.TAKEOUT -> "Google Photos Takeout"
                    SourceType.NAS_ARCHIVE -> "NAS"
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            when {
                account.type == SourceType.LOCAL -> {
                    LocalSourceControls(
                        account = account,
                        onRootsChange = onLocalRootsChange,
                        onToggleBucket = onToggleLocalBucket,
                    )
                }

                account.state == LinkState.UNSUPPORTED -> {
                    Text(
                        "This source type is not implemented yet.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                account.state == LinkState.NOT_CONFIGURED -> {
                    Text(
                        "Setup needed. Save your Google OAuth client file to:",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        setupPath,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                account.state == LinkState.NOT_LINKED -> {
                    Text(
                        when (account.type) {
                            SourceType.MEGA -> "Not connected. Sign in with your MEGA email and password; " +
                                "only a session key is kept."
                            SourceType.NAS_ARCHIVE -> "Not connected. Connects over SFTP; " +
                                "Silly only reads from the folder you choose."
                            else -> "Not connected. Signing in opens your browser; " +
                                "Silly only gets access to files it creates itself."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(onClick = onLink) { Text("Connect") }
                }

                account.state == LinkState.LINKING -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp))
                        Text(
                            when (account.type) {
                                SourceType.MEGA -> "  Connecting to MEGA…"
                                SourceType.NAS_ARCHIVE -> "  Connecting to the NAS…"
                                else -> "  Waiting for Google in your browser…"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }

                account.state == LinkState.LINKED && !account.enabled -> {
                    Text(
                        "Turned off. Your sign-in is kept, but Silly won't sync this " +
                            "source until you turn it back on.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = onReconnect) { Text("Turn back on") }
                }

                account.state == LinkState.LINKED -> {
                    Text(
                        if (account.type == SourceType.NAS_ARCHIVE) {
                            "Connected. Queries are read-only; it only receives copies when " +
                                "you choose it for a move."
                        } else {
                            "Connected. Synced photos are copied into your configured folder."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (account.type != SourceType.NAS_ARCHIVE) {
                        val quota = account.quota
                        val storageLabel = if (account.type == SourceType.MEGA) {
                            "MEGA account storage"
                        } else {
                            "Google account storage"
                        }
                        when {
                            quota?.usedBytes != null && quota.limitBytes != null &&
                                quota.limitBytes!! > 0 -> {
                                val used = quota.usedBytes!!
                                val limit = quota.limitBytes!!
                                Text(
                                    "$storageLabel: ${formatBytes(used)} of ${formatBytes(limit)} used",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                LinearProgressIndicator(
                                    progress = { (used.toFloat() / limit).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            quota?.usedBytes != null -> {
                                Text(
                                    "$storageLabel: ${formatBytes(quota.usedBytes!!)} used",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            quotaLoading -> {
                                Text(
                                    "Checking storage…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    if (account.isUploadTarget) {
                        SyncStatusRow(account.queueStatus)
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (account.canUpload) {
                            if (!account.isUploadTarget) {
                                OutlinedButton(onClick = onSetTarget) {
                                    Text("Use for photo sync")
                                }
                            } else {
                                // Sync otherwise waits for the periodic pass, which
                                // needs Wi-Fi and a charged battery; this is the
                                // escape hatch for "sync it now".
                                Button(onClick = onUploadNow) { Text("Sync now") }
                            }
                        }
                        OutlinedButton(onClick = onUnlink) { Text("Disconnect") }
                    }
                }
            }

            // Separate from Disconnect: turning a source off keeps the entry,
            // its history and its saved sign-in; this removes all three.
            if (account.type != SourceType.LOCAL && account.state != LinkState.LINKING) {
                TextButton(onClick = { confirmDelete = true }) {
                    Text("Delete entry", color = MaterialTheme.colorScheme.error)
                }
            }

            account.error?.let { error ->
                Spacer(Modifier.height(4.dp))
                Text(
                    error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            // A sync failure (as opposed to a link failure above) is sticky:
            // it stays until the user retries by hand, so it needs its own
            // explanation and action rather than just the title-row glyph.
            account.syncError?.let { syncError ->
                Spacer(Modifier.height(4.dp))
                Text(
                    syncError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Text(
                    "Silly stopped trying automatically so it doesn't keep hitting " +
                        "the same error. Retry once the problem is fixed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = onRetry) { Text("Retry") }
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete ${account.displayName}?") },
            text = {
                Text(
                    "This forgets the saved sign-in and removes this source's indexed " +
                        "photos from Silly. Cached thumbnails are kept so re-adding is " +
                        "faster. Nothing is deleted from the cloud or NAS.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmDelete = false
                        onDelete()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text("Delete entry", color = MaterialTheme.colorScheme.onError)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("Cancel") }
            },
        )
    }
}

/**
 * One-shot prompt offered right after linking Drive/MEGA while no upload
 * target exists. After "Use" it turns into the "Sync now" offer; "Not now"
 * (or "Done") dismisses it for good.
 */
@Composable
private fun SyncPromptCard(
    displayName: String,
    chosen: Boolean,
    onUse: () -> Unit,
    onNotNow: () -> Unit,
    onSyncNow: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Use for Local Photo Sync?", style = MaterialTheme.typography.titleMedium)
            Text(
                if (chosen) {
                    "$displayName will now receive new photos from this device."
                } else {
                    "$displayName is connected, and no upload target is set yet. " +
                        "New photos from this device can be copied there automatically."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (chosen) {
                    Button(onClick = onSyncNow) { Text("Sync now") }
                    TextButton(onClick = onNotNow) { Text("Done") }
                } else {
                    Button(onClick = onUse) { Text("Use") }
                    OutlinedButton(onClick = onNotNow) { Text("Not now") }
                }
            }
        }
    }
}

/**
 * Folder/bucket controls for the LOCAL source. Desktop offers detected
 * preset folders plus a folder picker; Android offers the MediaStore
 * buckets present on the device (empty selection means all of them).
 */
@Composable
private fun LocalSourceControls(
    account: SourceAccount,
    onRootsChange: (List<String>) -> Unit,
    onToggleBucket: (String, List<String>) -> Unit,
) {
    val config = account.localConfig ?: LocalSourceConfig()
    var candidates by remember { mutableStateOf<List<LocalFolderCandidate>>(emptyList()) }
    var buckets by remember { mutableStateOf<List<MediaBucketCandidate>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        // Folder walks and the MediaStore grouping are disk work; keep them
        // off the composition thread.
        val foundCandidates = withContext(Dispatchers.Default) { desktopLocalFolderCandidates() }
        val foundBuckets = withContext(Dispatchers.Default) { androidMediaBuckets() }
        candidates = foundCandidates
        buckets = foundBuckets
        loaded = true
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            "Indexed automatically from this device. " +
                "You can disable it only by revoking Silly's photo permission.",
            style = MaterialTheme.typography.bodyMedium,
        )

        if (candidates.isNotEmpty()) {
            Text("Folders to index", style = MaterialTheme.typography.labelLarge)
            for (candidate in candidates) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = candidate.path in config.roots,
                        onCheckedChange = { checked ->
                            onRootsChange(
                                if (checked) config.roots + candidate.path
                                else config.roots - candidate.path,
                            )
                        },
                    )
                    Column {
                        Text(candidate.label, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "${candidate.path} · ${candidate.mediaCount} media files",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // Roots chosen some other way (the picker, or an older build).
        val extraRoots = config.roots.filter { root -> candidates.none { it.path == root } }
        for (root in extraRoots) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = true,
                    onCheckedChange = { onRootsChange(config.roots - root) },
                )
                Text(
                    root,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { onRootsChange(config.roots - root) }) { Text("Remove") }
            }
        }

        if (buckets.isEmpty() && loaded) {
            // Desktop (or a device with no indexed media yet): folder picker.
            OutlinedButton(
                onClick = {
                    pickDesktopFolder()?.let { picked ->
                        if (picked !in config.roots) onRootsChange(config.roots + picked)
                    }
                },
            ) {
                Text("Choose folder…")
            }
            if (candidates.isNotEmpty() && config.roots.isEmpty()) {
                Text(
                    "No folder chosen yet — the default Pictures folder is used.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (buckets.isNotEmpty()) {
            Text("Folders on this device", style = MaterialTheme.typography.labelLarge)
            Text(
                if (config.includeBuckets.isEmpty()) {
                    "All folders are included."
                } else {
                    "${config.includeBuckets.size} of ${buckets.size} folders included."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            for (bucket in buckets) {
                val checked = config.includeBuckets.isEmpty() || bucket.bucket in config.includeBuckets
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = {
                            onToggleBucket(bucket.bucket, buckets.map { it.bucket })
                        },
                    )
                    Text(
                        "${bucket.bucket} (${bucket.mediaCount})",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

/** Two single-slot roles, always visible so they cannot be confused. */
/**
 * Bulk cloud → NAS archive (Gate 2 of the photo archival flow): copies
 * Drive/MEGA items older than the cutoff to the chosen NAS, verifies each
 * copy by SHA-256 read-back, and only then deletes the cloud original.
 * Explicitly user-triggered; the controller owns the work off Compose scope.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArchiveCard(
    controller: ArchiveController,
    nasSources: List<SourceAccount>,
    hasCloudSource: Boolean,
) {
    val state by controller.state.collectAsState()
    var selectedNasId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(nasSources) {
        if (nasSources.none { it.id == selectedNasId }) {
            selectedNasId = nasSources.firstOrNull()?.id
        }
    }
    var cutoffDays by remember { mutableStateOf(90) }
    var showConfirm by remember { mutableStateOf(false) }
    val selectedNas = nasSources.firstOrNull { it.id == selectedNasId }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Archive old photos to NAS", style = MaterialTheme.typography.titleMedium)
            Text(
                "Copies cloud photos and videos older than the cutoff to the NAS, " +
                    "verifies each copy (SHA-256), and only then deletes the cloud " +
                    "original. Anything that fails keeps its cloud copy and is " +
                    "retried on the next run.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (nasSources.isEmpty()) {
                Text(
                    "Connect a NAS source first (Add source → NAS).",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text("NAS destination", style = MaterialTheme.typography.labelLarge)
                for (nas in nasSources) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable { selectedNasId = nas.id },
                    ) {
                        RadioButton(
                            selected = selectedNasId == nas.id,
                            onClick = { selectedNasId = nas.id },
                        )
                        Text(nas.displayName)
                    }
                }
            }
            Text("Older than", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (days in listOf(30, 90, 180, 365)) {
                    if (days == cutoffDays) {
                        Button(onClick = { cutoffDays = days }) { Text("$days days") }
                    } else {
                        OutlinedButton(onClick = { cutoffDays = days }) { Text("$days days") }
                    }
                }
            }
            if (!hasCloudSource) {
                Text(
                    "Connect Drive or MEGA first — there is nothing to archive from.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(
                onClick = { showConfirm = true },
                enabled = selectedNas != null && hasCloudSource && !state.running,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Archive to NAS…")
            }
            if (state.running) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            state.message?.let { message ->
                Text(message, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }

    if (showConfirm && selectedNas != null) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            title = { Text("Archive older than $cutoffDays days?") },
            text = {
                Text(
                    "Photos and videos older than $cutoffDays days in linked " +
                        "Drive/MEGA will be copied to ${selectedNas.displayName}, " +
                        "verified, and then deleted from the cloud. This can take " +
                        "a while and only runs on unmetered network.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirm = false
                        val cutoffEpochMs = Clock.System.now().toEpochMilliseconds() -
                            cutoffDays * 86_400_000L
                        controller.requestRun(cutoffEpochMs, selectedNas.id)
                    },
                ) {
                    Text("Archive")
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirm = false }) { Text("Cancel") }
            },
        )
    }
}

/**
 * Gate-1 checklist for the iCloud / Google Photos lanes. Silly has no
 * connector for either library (and Google's Drive source cannot see the
 * Photos library at all), so freeing those cloud quotas stays a manual
 * step — this card keeps the safe order in front of the user: verified
 * MEGA copy first, cloud delete second, trash-emptying last.
 */
@Composable
private fun CloudCleanupCard() {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Free the iCloud / Google Photos lanes",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                "Silly cannot see or delete iCloud Photos or Google Photos " +
                    "libraries, so this last step is manual:",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val steps = listOf(
                "1. Move the photos to MEGA in Silly (or use it as the Local " +
                    "Photo Sync target) and wait for Done — Move deletes the " +
                    "source only after verifying the copy. On Android the " +
                    "lane is Silly's LOCAL source: Google Photos is a " +
                    "parallel phone backup Silly does not read.",
                "2. Refresh and check the MEGA copies appear in the timeline " +
                    "with the right dates.",
                "3. Delete the originals in iCloud Photos / Google Photos to " +
                    "free those cloud quotas. iCloud deletions sit in " +
                    "Recently Deleted (30 days); Google Photos deletions go " +
                    "to its Trash. Deleting the Google Photos cloud copy " +
                    "does not touch the device original in Silly's LOCAL " +
                    "source (and vice versa).",
                "4. Empty Recently Deleted / Trash only once the MEGA copy " +
                    "is confirmed. Keep the cloud original until then.",
            )
            for (step in steps) {
                Text(step, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/**
 * Settings action to trash every on-device original that already has a
 * confirmed copy on at least one cloud source — the common "I backed
 * everything up, now free up my phone's storage" request. Soft-deletes via
 * [PhotoActionsController.requestDeleteCloudBackedLocalCopies], so the same
 * Trash window and undo path apply as any other delete.
 */
@Composable
private fun FreeUpSpaceCard(photoActions: PhotoActionsController) {
    val state by photoActions.state.collectAsState()
    var count by remember { mutableStateOf(0) }
    var showConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(state.running) {
        // Recount once a run finishes (or on first show) so the button's
        // count and enabled state reflect what is left to remove.
        if (!state.running) count = photoActions.cloudBackedLocalItems().size
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Free up space on this device", style = MaterialTheme.typography.titleMedium)
            Text(
                "Moves every on-device photo already backed up to a connected " +
                    "cloud or NAS into Trash. Cloud/NAS copies are untouched; " +
                    "each one can be restored from Settings > Trash for 24 hours.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                if (count == 0) {
                    "Nothing to remove right now."
                } else {
                    "$count photo${if (count == 1) "" else "s"} already backed up elsewhere."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = { showConfirm = true },
                enabled = count > 0 && !state.running,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Remove backed-up photos from this device")
            }
            if (state.running) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }

    if (showConfirm) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            title = { Text("Remove $count backed-up photo${if (count == 1) "" else "s"}?") },
            text = {
                Text(
                    "These move to Trash, not gone for good — restore them from " +
                        "Settings > Trash within 24 hours if needed. Cloud and NAS " +
                        "copies are never touched.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirm = false
                        photoActions.requestDeleteCloudBackedLocalCopies()
                    },
                ) {
                    Text("Remove")
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirm = false }) { Text("Cancel") }
            },
        )
    }
}

/**
 * "Is it syncing right now, and how much is left" for the current Local
 * Photo Sync target. Pure counts rather than a spinner: on Android the
 * worker can be running while this screen is not even open, so the number
 * itself — not an animation only visible while watched — is what tells the
 * user it did something.
 */
@Composable
private fun SyncStatusRow(status: dev.photohub.shared.data.UploadManager.QueueStatus) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        when {
            status.isSyncing -> {
                CircularProgressIndicator(Modifier.size(16.dp))
                Text(
                    "  Syncing ${status.queued} photo${if (status.queued == 1L) "" else "s"}…",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            // "Up to date" only when nothing is queued, failed, or still
            // waiting for the scanner to queue it. It used to show whenever
            // the queue was empty, even with photos never offered.
            status.isUpToDate -> Text(
                "Up to date",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            status.unqueued > 0 -> Text(
                "${status.unqueued} photo${if (status.unqueued == 1L) "" else "s"} not yet queued",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            else -> Text(
                "Not synced",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (status.failed > 0) {
            Text(
                "  ·  ${status.failed} failed",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (status.isSyncing && status.unqueued > 0) {
            Text(
                "  ·  ${status.unqueued} not yet queued",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TargetsCard(syncTarget: String?) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Current target", style = MaterialTheme.typography.titleSmall)
            Text(
                "Local Photo Sync → ${syncTarget ?: "not set"}",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "Move asks where to send each item.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * The "+" picker. Unimplemented providers (OneDrive, Takeout) are hidden
 * entirely rather than shown as dead rows.
 */
@Composable
private fun AddSourceDialog(
    onDismiss: () -> Unit,
    onGoogleDrive: () -> Unit,
    onMega: () -> Unit,
    onNas: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add a source") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (type in SourceType.entries) {
                    // Not implemented yet: don't offer rows that go nowhere.
                    if (type == SourceType.ONEDRIVE || type == SourceType.TAKEOUT) continue
                    val (label, detail, enabled, onClick) = when (type) {
                        SourceType.LOCAL -> SourceChoice(
                            "This device",
                            "Added automatically — no setup needed.",
                            false,
                            {},
                        )
                        SourceType.GOOGLE_DRIVE -> SourceChoice(
                            "Google Drive",
                            "Sign in and copy new photos into your Drive.",
                            true,
                            onGoogleDrive,
                        )
                        SourceType.MEGA -> SourceChoice(
                            "MEGA",
                            "Sign in with your MEGA account and copy new photos there.",
                            true,
                            onMega,
                        )
                        SourceType.ONEDRIVE -> SourceChoice("OneDrive", "Planned — not implemented yet.", false, {})
                        SourceType.TAKEOUT -> SourceChoice(
                            "Google Photos Takeout",
                            "Import an existing Takeout library — planned.",
                            false,
                            {},
                        )
                        SourceType.NAS_ARCHIVE -> SourceChoice(
                            "NAS",
                            "Connect over SFTP and read photos stored there.",
                            true,
                            onNas,
                        )
                    }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (enabled) Modifier.clickable { onClick() } else Modifier),
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text(
                                label,
                                style = MaterialTheme.typography.titleSmall,
                                color = if (enabled) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                            Text(
                                detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * Credentials for one MEGA instance. The password lives only in Compose state.
 *
 * Stays open on failure with every field preserved and the reason shown
 * inline; [onSubmit] returns success only then does the dialog dismiss. The
 * 2FA field is collapsed until the account is known to need one (a previous
 * successful link said so, or an attempt just failed).
 */
@Composable
private fun LinkMegaDialog(
    initialEmail: String,
    initialNeedsMfa: Boolean = false,
    initialError: String? = null,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: suspend (String, String, String?) -> Result<String>,
) {
    var email by remember(initialEmail) { mutableStateOf(initialEmail) }
    var password by remember { mutableStateOf("") }
    var mfa by remember { mutableStateOf("") }
    var showMfa by remember(initialNeedsMfa) { mutableStateOf(initialNeedsMfa) }
    var submitting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(initialError) }
    val scope = rememberCoroutineScope()
    val effectiveBusy = busy || submitting

    AlertDialog(
        onDismissRequest = { if (!effectiveBusy) onDismiss() },
        title = { Text("Connect MEGA") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Only a resumable session is stored. Your password is never saved.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("Email") },
                    singleLine = true,
                    enabled = !effectiveBusy,
                    // The email keyboard also surfaces the account address
                    // for autofill on Android.
                    keyboardOptions = emailKeyboardOptions(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password") },
                    singleLine = true,
                    enabled = !effectiveBusy,
                    // PasswordVisualTransformation masks the text and marks it
                    // as a password for accessibility/autofill. The keyboard
                    // type plus plainTextKeyboardOptions keeps suggestions and
                    // learned words away from credentials.
                    keyboardOptions = plainTextKeyboardOptions(KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (showMfa) {
                    OutlinedTextField(
                        value = mfa,
                        onValueChange = { mfa = it },
                        label = { Text("2FA code (if enabled)") },
                        singleLine = true,
                        enabled = !effectiveBusy,
                        keyboardOptions = plainTextKeyboardOptions(KeyboardType.NumberPassword),
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    TextButton(
                        onClick = { showMfa = true },
                        enabled = !effectiveBusy,
                    ) {
                        Text("I use two-factor authentication")
                    }
                }
                error?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    scope.launch {
                        submitting = true
                        error = null
                        val result = onSubmit(
                            email.trim(),
                            password,
                            mfa.takeIf { it.isNotBlank() },
                        )
                        submitting = false
                        if (result.isSuccess) {
                            onDismiss()
                        } else {
                            error = result.exceptionOrNull()?.message
                                ?: "Could not connect to MEGA."
                            // A failed attempt is exactly when the missing
                            // 2FA code needs to become visible.
                            showMfa = true
                        }
                    }
                },
                enabled = !effectiveBusy && email.isNotBlank() && password.isNotBlank(),
            ) {
                Text(if (effectiveBusy) "Connecting…" else "Connect")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !effectiveBusy) { Text("Cancel") }
        },
    )
}

/**
 * Connection details for one NAS instance over SFTP. The password lives only
 * in Compose state. Like the MEGA dialog, it stays open on failure with the
 * entered details preserved and the reason shown inline.
 */
@Composable
private fun LinkNasDialog(
    initialHost: String = "",
    initialUsername: String = "",
    initialRemotePath: String = "/share/Photos",
    initialPort: Int = 22,
    initialError: String? = null,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: suspend (
        host: String,
        username: String,
        password: String,
        remotePath: String,
        port: Int,
    ) -> Result<String>,
) {
    var host by remember(initialHost) { mutableStateOf(initialHost) }
    var username by remember(initialUsername) { mutableStateOf(initialUsername) }
    var password by remember { mutableStateOf("") }
    var remotePath by remember(initialRemotePath) { mutableStateOf(initialRemotePath) }
    var port by remember(initialPort) { mutableStateOf(initialPort.toString()) }
    var submitting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(initialError) }
    val scope = rememberCoroutineScope()
    val effectiveBusy = busy || submitting

    AlertDialog(
        onDismissRequest = { if (!effectiveBusy) onDismiss() },
        title = { Text("Connect NAS") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Connects over SFTP. Queries are read-only; Silly writes " +
                        "or deletes here only if you choose it for a move.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text("Host or IP") },
                    singleLine = true,
                    enabled = !effectiveBusy,
                    keyboardOptions = plainTextKeyboardOptions(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Username") },
                        singleLine = true,
                        enabled = !effectiveBusy,
                        keyboardOptions = plainTextKeyboardOptions(),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = port,
                        onValueChange = { port = it.filter { c -> c.isDigit() } },
                        label = { Text("Port") },
                        singleLine = true,
                        enabled = !effectiveBusy,
                        keyboardOptions = plainTextKeyboardOptions(KeyboardType.Number),
                        modifier = Modifier.weight(0.45f),
                    )
                }
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password") },
                    singleLine = true,
                    enabled = !effectiveBusy,
                    // PasswordVisualTransformation masks the text and marks it
                    // as a password for accessibility/autofill. The keyboard
                    // type plus plainTextKeyboardOptions keeps suggestions and
                    // learned words away from credentials.
                    keyboardOptions = plainTextKeyboardOptions(KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = remotePath,
                    onValueChange = { remotePath = it },
                    label = { Text("Folder to index") },
                    singleLine = true,
                    enabled = !effectiveBusy,
                    keyboardOptions = plainTextKeyboardOptions(),
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    scope.launch {
                        submitting = true
                        error = null
                        val result = onSubmit(
                            host.trim(),
                            username.trim(),
                            password,
                            remotePath.trim(),
                            port.toIntOrNull() ?: 22,
                        )
                        submitting = false
                        if (result.isSuccess) {
                            onDismiss()
                        } else {
                            error = result.exceptionOrNull()?.message
                                ?: "Could not connect to the NAS."
                        }
                    }
                },
                enabled = !effectiveBusy && host.isNotBlank() && username.isNotBlank() &&
                    password.isNotBlank() && remotePath.isNotBlank(),
            ) {
                Text(if (effectiveBusy) "Connecting…" else "Connect")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !effectiveBusy) { Text("Cancel") }
        },
    )
}

/** One row in the add-source picker. */
private data class SourceChoice(
    val label: String,
    val detail: String,
    val enabled: Boolean,
    val onClick: () -> Unit,
)

@Composable
private fun SetupNeededCard(setupPath: String) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Google sign-in setup", style = MaterialTheme.typography.titleMedium)
            Text(
                "Silly does not ship a Google OAuth client ID — " +
                    "create one (Drive API, \"Desktop app\", scope drive.file) and save it as:",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                setupPath,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                """{ "clientId": "…apps.googleusercontent.com", "clientSecret": "…" }""",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                "Restart Silly after creating the file.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Light/dark selector.
 *
 * Three explicit options rather than a two-state switch: "System" has to be
 * reachable, otherwise a user who once tapped Dark can never get back to
 * following their phone's night schedule.
 */
@Composable
private fun AppearanceCard(
    themeMode: ThemeMode,
    onChange: (ThemeMode) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Appearance", style = MaterialTheme.typography.titleMedium)

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (mode in ThemeMode.entries) {
                    val selected = mode == themeMode
                    // Filled for the active choice, outlined for the rest, so
                    // the current theme is readable at a glance.
                    if (selected) {
                        Button(onClick = { onChange(mode) }) { Text(mode.label()) }
                    } else {
                        OutlinedButton(onClick = { onChange(mode) }) { Text(mode.label()) }
                    }
                }
            }
        }
    }
}

/** The one action preference that is not tied to a source. */
@Composable
private fun ActionsCard(
    confirmDelete: Boolean,
    onConfirmDeleteChange: (Boolean) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Actions", style = MaterialTheme.typography.titleMedium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.padding(end = 8.dp)) {
                    Text("Confirm before deleting", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Off means Delete acts immediately from the viewer or multiselect.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = confirmDelete, onCheckedChange = onConfirmDeleteChange)
            }
        }
    }
}

/**
 * Camera-upload pacing cap. Presets rather than a free-form number: the
 * useful choices are "gentle", "moderate", "fast", and "off", and a preset
 * cannot be fat-fingered into 3/hour.
 */
@Composable
private fun UploadRateCard(
    maxUploadsPerHour: Int,
    onChange: (Int) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Photo sync rate", style = MaterialTheme.typography.titleMedium)
            Text(
                "Uploads are paced evenly to at most this many photos per hour.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, cap) in listOf(
                    "60/hr" to 60,
                    "120/hr" to 120,
                    "300/hr" to 300,
                    "No limit" to 0,
                )) {
                    if (cap == maxUploadsPerHour) {
                        Button(onClick = { onChange(cap) }) { Text(label) }
                    } else {
                        OutlinedButton(onClick = { onChange(cap) }) { Text(label) }
                    }
                }
            }
        }
    }
}

/** Opens the Trash screen; deliberately no badge/count here, by design. */
@Composable
private fun TrashEntryCard(onOpenTrash: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onOpenTrash)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text("Trash", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Deleted items, undoable for 24 hours.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text("\u2192", style = MaterialTheme.typography.titleMedium)
        }
    }
}

private fun ThemeMode.label(): String = when (this) {
    ThemeMode.SYSTEM -> "System"
    ThemeMode.LIGHT -> "Light"
    ThemeMode.DARK -> "Dark"
}

/** Relative "last synced" label for a source card; never synced reads plainly as such. */
private fun formatLastSynced(epochMs: Long?): String {
    if (epochMs == null) return "Never synced"
    val now = Clock.System.now().toEpochMilliseconds()
    val deltaMs = (now - epochMs).coerceAtLeast(0L)
    val minutes = deltaMs / 60_000L
    return when {
        minutes < 1 -> "Synced just now"
        minutes < 60 -> "Synced ${minutes}m ago"
        minutes < 24 * 60 -> "Synced ${minutes / 60}h ago"
        else -> "Synced ${minutes / (24 * 60)}d ago"
    }
}

/** Human-readable sizes for quotas, selections, and the info panel. */
fun formatBytes(bytes: Long): String {
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1000.0 && unit < units.lastIndex) {
        value /= 1000.0
        unit++
    }
    val number = if (unit == 0 || value >= 100.0) {
        value.toLong().toString()
    } else {
        value.toString().take(4)
    }
    return "$number ${units[unit]}"
}
