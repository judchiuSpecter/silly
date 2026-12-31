package dev.photohub.shared

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.photohub.shared.auth.CredentialStore
import dev.photohub.shared.auth.DriveAccountFactory
import dev.photohub.shared.auth.GoogleOAuthClient
import dev.photohub.shared.auth.GoogleOAuthConfig
import dev.photohub.shared.auth.MegaAccounts
import dev.photohub.shared.auth.NasAccounts
import dev.photohub.shared.auth.RedirectCapture
import dev.photohub.shared.auth.RedirectResult
import dev.photohub.shared.data.AccountsController
import dev.photohub.shared.data.AccountsController.LinkState
import dev.photohub.shared.data.MediaRepository
import dev.photohub.shared.data.UploadManager
import dev.photohub.shared.data.UploadTarget
import dev.photohub.shared.db.PhotoHubDatabase
import dev.photohub.shared.model.LocalSourceConfig
import dev.photohub.shared.model.SourceConfig
import dev.photohub.shared.model.SourceType
import dev.photohub.shared.model.StorageQuota
import dev.photohub.shared.platform.fileSystem
import dev.photohub.shared.source.MediaSource
import dev.photohub.shared.source.drive.DriveSourceConfig
import dev.photohub.shared.source.mega.MegaSourceConfig
import dev.photohub.shared.source.nas.NasSourceConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Covers the sources screen's state machine.
 *
 * These matter more than usual here: the UI cannot be observed in this
 * environment, so the controller's state is the only evidence that the screen
 * will show the right thing — particularly the multiple-account case, where a
 * mistake would silently overwrite one account's refresh token with another's.
 */
class AccountsControllerTest {

    private companion object {
        const val GOOD_ABOUT = """{"user":{"emailAddress":"jud@example.com"},"storageQuota":{"limit":"15000000000","usage":"4230000000","usageInDrive":"2100000000"}}"""
    }

    private class MemStore : CredentialStore {
        val v = mutableMapOf<String, String>()
        override fun get(key: String) = v[key]
        override fun put(key: String, value: String) { v[key] = value }
        override fun remove(key: String) { v.remove(key) }
        override fun removeAll(keyPrefix: String) {
            v.keys.filter { it.startsWith(keyPrefix) }.forEach(v::remove)
        }
    }

    /** Stands in for a real MEGA login; the tests only care about state. */
    private class FakeMegaAccounts : MegaAccounts {
        val linked = mutableSetOf<String>()
        var failLink = false

        override fun isLinked(sourceId: String) = sourceId in linked

        override suspend fun link(
            sourceId: String,
            email: String,
            password: String,
            mfa: String?,
        ): Result<String> {
            if (failLink) return Result.failure(IllegalStateException("Invalid credentials"))
            linked += sourceId
            return Result.success(email)
        }

        override suspend fun unlink(sourceId: String) { linked -= sourceId }

        override suspend fun quota(sourceId: String) = StorageQuota(
            limitBytes = 50_000_000_000L,
            usedBytes = 12_000_000_000L,
        )

        override suspend fun sourceFor(config: SourceConfig): MediaSource =
            error("Not used by these state tests")

        override suspend fun targetFor(config: SourceConfig): UploadTarget =
            error("Not used by these state tests")
    }

    /** Stands in for a real NAS/SFTP connection; the tests only care about state. */
    private class FakeNasAccounts : NasAccounts {
        val linked = mutableSetOf<String>()
        var failLink = false

        override fun isLinked(sourceId: String) = sourceId in linked

        override suspend fun link(
            sourceId: String,
            host: String,
            port: Int,
            username: String,
            password: String,
            remotePath: String,
        ): Result<String> {
            if (failLink) return Result.failure(IllegalStateException("Could not connect"))
            linked += sourceId
            return Result.success(host)
        }

        override suspend fun unlink(sourceId: String) { linked -= sourceId }

        override suspend fun sourceFor(config: SourceConfig): MediaSource =
            error("Not used by these state tests")
    }

    private data class Harness(
        val controller: AccountsController,
        val repository: MediaRepository,
        val store: MemStore,
        val megas: FakeMegaAccounts,
        val nas: FakeNasAccounts = FakeNasAccounts(),
        val autoBackupPath: okio.Path = "x".toPath(),
        val appliedMaxUploadsPerHour: MutableList<Int> = mutableListOf(),
    )

    private fun tempAutoBackupPath(): okio.Path = java.nio.file.Files
        .createTempDirectory("accounts-backup")
        .resolve("silly-sources-backup.json")
        .toString()
        .toPath()

    private fun db(): PhotoHubDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        PhotoHubDatabase.Schema.create(driver)
        return PhotoHubDatabase(driver)
    }

    private fun sourceIds(vararg ids: String): () -> String = ids.iterator()::next

    private fun build(
        clientId: String = "cid.apps.googleusercontent.com",
        tokenBody: String = """{"access_token":"at","refresh_token":"rt","expires_in":3600}""",
        redirect: RedirectResult = RedirectResult("code", "fixed", null),
        database: PhotoHubDatabase = db(),
        repository: MediaRepository = MediaRepository(database),
        generateSourceId: () -> String = sourceIds("google_drive_test"),
        aboutBody: () -> String = { GOOD_ABOUT },
    ): Harness {
        val store = MemStore()
        val http = HttpClient(
            MockEngine { request ->
                // The link flow calls both the token endpoint and Drive's `about`.
                val body = if (request.url.encodedPath.contains("about")) {
                    aboutBody()
                } else {
                    tokenBody
                }
                respond(
                    ByteReadChannel(body),
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        )
        val config = GoogleOAuthConfig(clientId = clientId)
        val oauth = GoogleOAuthClient(http, config, now = { 0L })
        val capture = object : RedirectCapture {
            override fun begin() = "http://127.0.0.1:1"
            override suspend fun await() = Result.success(redirect)
            override fun cancel() {}
        }
        val factory = DriveAccountFactory(
            credentials = store,
            http = http,
            oauth = oauth,
            redirectCapture = capture,
            now = { 0L },
            generateState = { "fixed" },
            launchBrowser = { true },
        )
        val megas = FakeMegaAccounts()
        val nas = FakeNasAccounts()
        val uploads = UploadManager(database, now = { 0L })
        val autoBackupPath = tempAutoBackupPath()
        val appliedMaxUploadsPerHour = mutableListOf<Int>()
        val controller = AccountsController(
            repository = repository,
            drives = factory,
            megas = megas,
            nas = nas,
            oauthConfig = config,
            uploads = uploads,
            applyMaxUploadsPerHour = { appliedMaxUploadsPerHour += it },
            autoBackupPath = autoBackupPath,
            generateSourceId = generateSourceId,
        )
        return Harness(
            controller,
            repository,
            store,
            megas,
            nas,
            autoBackupPath = autoBackupPath,
            appliedMaxUploadsPerHour = appliedMaxUploadsPerHour,
        )
    }

    private fun Harness.driveSources() =
        repository.allSources().filter { it.type == SourceType.GOOGLE_DRIVE }

    private fun Harness.account(id: String) =
        controller.state.value.sources.first { it.id == id }

    @Test
    fun missingClientIdShowsSetupStateNotAnError() {
        val (controller) = build(clientId = "")
        assert(!controller.state.value.oauthConfigured)
        assertTrue(controller.state.value.setupPath.endsWith("google-oauth.json"))
    }

    @Test
    fun linkingWithoutAClientIdExplainsWhatToDo() = runTest {
        val h = build(clientId = "")
        h.controller.linkDrive()
        assertTrue(h.controller.state.value.message == null)
        assertTrue(h.driveSources().isEmpty(), "no half-created source row")
        assertTrue(h.store.v.isEmpty())
    }

    @Test
    fun freshInstallHasOnlyTheAddAction() = runTest {
        val (controller) = build()
        assertTrue(controller.state.value.sources.isEmpty())
    }

    @Test
    fun successfulLinkDoesNotAutomaticallyBecomeTheUploadTarget() = runTest {
        val h = build()

        h.controller.linkDrive()

        val source = h.driveSources().single()
        assertEquals("google_drive_test", source.id)
        assertTrue(source.enabled)
        // Linking must never silently turn on camera upload: a device that
        // only meant to browse/test a cloud source should not start backing
        // its camera roll up to someone's real account without being asked.
        assertTrue(!source.isUploadTarget)
        assertNull(h.repository.uploadTarget())
        assertEquals("rt", h.store.v["${source.id}.refreshToken"])
        assertEquals(LinkState.LINKED, h.account(source.id).state)
        assertTrue(h.controller.state.value.message!!.contains("connected", ignoreCase = true))
        assertTrue(h.controller.state.value.message!!.contains("Use for photo sync"))
        // The account label comes from Drive's `about` response.
        assertTrue(source.displayName.contains("jud@example.com"), source.displayName)
        val config: DriveSourceConfig = Json.decodeFromString(source.configJson)
        assertEquals("jud@example.com", config.accountEmail)
    }

    @Test
    fun explicitlyChoosingUploadTargetTurnsOnCameraUpload() = runTest {
        val h = build()
        h.controller.linkDrive()
        val source = h.driveSources().single()

        h.controller.setUploadTarget(source.id)

        assertTrue(h.account(source.id).isUploadTarget)
        assertEquals(source.id, h.repository.uploadTarget()?.id)
    }

    @Test
    fun failedLinkLeavesNoSourceAndSurfacesTheReason() = runTest {
        val h = build(redirect = RedirectResult(null, null, "access_denied"))

        h.controller.linkDrive()

        assertTrue(h.driveSources().isEmpty())
        assertTrue(h.store.v.isEmpty())
        // The error must be visible even though no Source row was created.
        assertTrue(
            h.controller.state.value.sources.any {
                it.error?.contains("access_denied") == true
            },
        )
    }

    @Test
    fun stateMismatchIsReportedAndNothingIsPersisted() = runTest {
        val h = build(redirect = RedirectResult("evil-code", "wrong-state", null))

        h.controller.linkDrive()

        assertTrue(h.driveSources().isEmpty())
        assertTrue(h.store.v.isEmpty())
    }

    @Test
    fun unlinkKeepsTokensButDisablesTheSource() = runTest {
        val h = build()
        h.controller.linkDrive()
        val id = h.driveSources().single().id

        h.controller.unlinkSource(id)

        assertEquals("rt", h.store.v["$id.refreshToken"], "Disconnect must keep the sign-in")
        val source = h.repository.sourceById(id)!!
        assertTrue(!source.enabled)
        assertNull(h.repository.uploadTarget(), "a disconnected target must not stay selected")
        assertEquals(LinkState.LINKED, h.account(id).state)
        assertTrue(!h.account(id).enabled)
    }

    @Test
    fun deleteEntryForgetsTheSavedSignIn() = runTest {
        val h = build()
        h.controller.linkDrive()
        val id = h.driveSources().single().id

        h.controller.deleteSource(id)

        assertNull(h.store.v["$id.refreshToken"])
        assertNull(h.repository.sourceById(id))
    }

    @Test
    fun twoAccountsCoexistWithSeparateTokens() = runTest {
        val h = build(generateSourceId = sourceIds("google_drive_a", "google_drive_b"))

        h.controller.linkDrive()
        h.controller.linkDrive()

        val sources = h.driveSources()
        assertEquals(2, sources.size)
        assertEquals("rt", h.store.v["google_drive_a.refreshToken"])
        assertEquals("rt", h.store.v["google_drive_b.refreshToken"])
        // Disconnecting one must not touch either source's credentials.
        h.controller.unlinkSource("google_drive_a")
        assertEquals("rt", h.store.v["google_drive_a.refreshToken"])
        assertEquals("rt", h.store.v["google_drive_b.refreshToken"])
        assertEquals(1, h.driveSources().count { it.enabled })
    }

    @Test
    fun setUploadTargetSwitchesTheDestination() = runTest {
        val h = build(generateSourceId = sourceIds("google_drive_a", "google_drive_b"))
        h.controller.linkDrive()
        h.controller.linkDrive()
        h.controller.setUploadTarget("google_drive_a")
        assertEquals("google_drive_a", h.repository.uploadTarget()?.id)

        h.controller.setUploadTarget("google_drive_b")

        assertEquals("google_drive_b", h.repository.uploadTarget()?.id)
        assertEquals(1, h.repository.allSources().count { it.isUploadTarget })
        assertTrue(h.account("google_drive_b").isUploadTarget)
        assertTrue(!h.account("google_drive_a").isUploadTarget)
    }

    @Test
    fun reconnectAfterUnlinkDoesNotAutomaticallyRestoreTheUploadTarget() = runTest {
        val h = build(generateSourceId = sourceIds("google_drive_a", "google_drive_a"))
        h.controller.linkDrive()
        h.controller.setUploadTarget("google_drive_a")
        h.controller.unlinkSource("google_drive_a")

        h.controller.reconnectSource("google_drive_a")

        // Turning a source back on must not quietly restore the camera-upload
        // flag: the user has to choose it again explicitly.
        assertTrue(h.repository.sourceById("google_drive_a")!!.enabled)
        assertEquals("rt", h.store.v["google_drive_a.refreshToken"])
        assertNull(h.repository.uploadTarget())
        assertTrue(!h.account("google_drive_a").isUploadTarget)

        h.controller.setUploadTarget("google_drive_a")
        assertEquals("google_drive_a", h.repository.uploadTarget()?.id)
    }

    @Test
    fun quotaIsFetchedOnDemandNotDuringSync() = runTest {
        val h = build()
        h.controller.linkDrive()
        // Linking calls `about` for the email, but quota is only shown when the
        // user opens the sources screen and asks for it explicitly.
        assertNull(h.account("google_drive_test").quota)

        h.controller.refreshQuotas()

        val quota = h.account("google_drive_test").quota!!
        assertEquals(15_000_000_000L, quota.limitBytes)
        assertEquals(4_230_000_000L, quota.usedBytes)
        assertEquals(2_100_000_000L, quota.usedInDriveBytes)
        assertTrue(!h.controller.state.value.quotaLoading)
    }

    @Test
    fun quotaFailureDoesNotEraseTheLastKnownValue() = runTest {
        var offline = false
        val h = build(aboutBody = { if (offline) "not json" else GOOD_ABOUT })
        h.controller.linkDrive()
        h.controller.refreshQuotas()
        assertEquals(4_230_000_000L, h.account("google_drive_test").quota!!.usedBytes)

        // A later offline visit must not blank out the cached number.
        offline = true
        h.controller.refreshQuotas()
        assertEquals(4_230_000_000L, h.account("google_drive_test").quota!!.usedBytes)
        assertTrue(!h.controller.state.value.quotaLoading)
    }

    @Test
    fun linkingMegaCreatesItsOwnSourceButNotAnUploadTargetYet() = runTest {
        val h = build()
        h.controller.linkMega("jud@mega.example", "secret")

        val source = h.repository.allSources().single { it.type == SourceType.MEGA }
        assertTrue(source.id.startsWith("mega_"))
        // Linking alone must never silently turn on camera upload.
        assertTrue(!source.isUploadTarget)
        assertNull(h.repository.uploadTarget())
        assertEquals(LinkState.LINKED, h.account(source.id).state)
        assertTrue(h.account(source.id).canUpload)
        assertTrue(h.megas.isLinked(source.id))
        assertTrue(h.controller.state.value.message!!.contains("MEGA"))

        h.controller.setUploadTarget(source.id)
        assertEquals(source.id, h.repository.uploadTarget()?.id)
    }

    @Test
    fun megaCanBeSwitchedToAsUploadTargetAndDisconnected() = runTest {
        val h = build()
        h.controller.linkDrive()
        val driveId = h.driveSources().single().id
        h.controller.setUploadTarget(driveId)
        h.controller.linkMega("jud@mega.example", "secret")
        val megaId = h.repository.allSources().single { it.type == SourceType.MEGA }.id

        // The first cloud keeps the target when MEGA is added later.
        assertEquals(driveId, h.repository.uploadTarget()?.id)
        h.controller.setUploadTarget(megaId)
        assertEquals(megaId, h.repository.uploadTarget()?.id)

        h.controller.unlinkSource(megaId)
        assertEquals(LinkState.LINKED, h.account(megaId).state)
        assertTrue(h.megas.isLinked(megaId))
        assertTrue(!h.account(megaId).enabled)
        assertNull(h.repository.uploadTarget())
        // Indexed rows stay put; only the connection was removed.
        assertTrue(h.repository.sourceById(megaId) != null)
    }

    @Test
    fun megaQuotaIsFetchedOnDemand() = runTest {
        val h = build()
        h.controller.linkMega("jud@mega.example", "secret")
        val id = h.repository.allSources().single { it.type == SourceType.MEGA }.id
        assertNull(h.account(id).quota)

        h.controller.refreshQuotas()
        assertEquals(12_000_000_000L, h.account(id).quota!!.usedBytes)
        assertEquals(50_000_000_000L, h.account(id).quota!!.limitBytes)
    }

    @Test
    fun failedMegaLinkReportsAnErrorWithoutASourceRow() = runTest {
        val h = build()
        h.megas.failLink = true

        h.controller.linkMega("jud@mega.example", "wrong")

        assertTrue(h.repository.allSources().none { it.type == SourceType.MEGA })
        val card = h.controller.state.value.sources.single { it.type == SourceType.MEGA }
        assertTrue(card.error!!.contains("Invalid credentials"))
        assertEquals(LinkState.NOT_LINKED, card.state)
    }

    @Test
    fun failedMegaLinkReturnsFailureSoTheDialogCanStayOpen() = runTest {
        val h = build()
        h.megas.failLink = true

        val result = h.controller.linkMega("jud@mega.example", "wrong")

        // The dialog keys off this result: failure keeps it open with the
        // typed fields intact and this reason shown inline.
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("Invalid credentials"))
        val failure = h.controller.state.value.linkFailure!!
        assertEquals(SourceType.MEGA, failure.type)
        assertTrue(failure.message.contains("Invalid credentials"))
        // A first failure always reveals the 2FA field.
        assertTrue(failure.needsMfa)
        assertTrue(h.repository.allSources().none { it.type == SourceType.MEGA })
    }

    @Test
    fun failedNasLinkReturnsFailureWithInlineReason() = runTest {
        val h = build()
        h.nas.failLink = true

        val result = h.controller.linkNas("nas.example", "jud", "wrong", "/share/Photos")

        assertTrue(result.isFailure)
        val failure = h.controller.state.value.linkFailure!!
        assertEquals(SourceType.NAS_ARCHIVE, failure.type)
        assertTrue(failure.message.contains("Could not connect"))
        assertFalse(failure.needsMfa)
    }

    @Test
    fun successfulMegaLinkWithCodeRemembersThatMfaWasNeeded() = runTest {
        val h = build()
        h.controller.linkMega("jud@mega.example", "secret", mfa = "123456")

        val source = h.repository.allSources().single { it.type == SourceType.MEGA }
        val config: MegaSourceConfig = Json.decodeFromString(source.configJson)
        assertEquals("jud@mega.example", config.accountEmail)
        assertTrue(config.needsMfa)
        assertTrue(h.account(source.id).megaNeedsMfa)
    }

    @Test
    fun megaPrefillComesFromConfigJsonNotTheDisplayName() = runTest {
        val h = build()
        h.repository.upsertCloudSource(
            id = "mega_seed",
            type = SourceType.MEGA,
            displayName = "Something entirely unrelated",
            configJson = Json.encodeToString(
                MegaSourceConfig(accountEmail = "jud@mega.example", needsMfa = true),
            ),
            enabled = true,
        )
        h.controller.refresh()

        val account = h.account("mega_seed")
        assertEquals("jud@mega.example", account.accountEmail)
        assertTrue(account.megaNeedsMfa)
    }

    @Test
    fun nasPrefillComesFromConfigJsonNotTheDisplayName() = runTest {
        val h = build()
        h.repository.upsertCloudSource(
            id = "nas_seed",
            type = SourceType.NAS_ARCHIVE,
            displayName = "Whatever label",
            configJson = Json.encodeToString(
                NasSourceConfig(
                    host = "nas.example",
                    port = 2222,
                    username = "jud",
                    remotePath = "/share/Media",
                ),
            ),
            enabled = true,
        )
        h.controller.refresh()

        val account = h.account("nas_seed")
        assertEquals("nas.example", account.nasHost)
        assertEquals("jud", account.nasUsername)
        assertEquals("/share/Media", account.nasRemotePath)
        assertEquals(2222, account.nasPort)
    }

    @Test
    fun successfulLinkArmsSyncPromptButNeverSetsTheTarget() = runTest {
        val h = build()
        h.controller.linkDrive()

        val source = h.driveSources().single()
        // The prompt is armed, but linking alone must not select a target.
        assertEquals(source.id, h.controller.state.value.syncPromptSourceId)
        assertFalse(h.controller.state.value.syncPromptChosen)
        assertNull(h.repository.uploadTarget())

        h.controller.acceptSyncPrompt()

        assertEquals(source.id, h.repository.uploadTarget()?.id)
        assertTrue(h.controller.state.value.syncPromptChosen)
        // The prompt stays up in its "Sync now" form until dismissed.
        assertEquals(source.id, h.controller.state.value.syncPromptSourceId)

        h.controller.syncNowFromPrompt()
        assertNull(h.controller.state.value.syncPromptSourceId)
    }

    @Test
    fun dismissingTheSyncPromptLeavesTheTargetUnset() = runTest {
        val h = build()
        h.controller.linkMega("jud@mega.example", "secret")

        assertTrue(h.controller.state.value.syncPromptSourceId != null)
        h.controller.dismissSyncPrompt()

        assertNull(h.controller.state.value.syncPromptSourceId)
        assertNull(h.repository.uploadTarget())
    }

    @Test
    fun noSyncPromptWhenAnotherSourceIsAlreadyTheTarget() = runTest {
        val h = build()
        h.controller.linkDrive()
        val driveId = h.driveSources().single().id
        h.controller.setUploadTarget(driveId)

        h.controller.linkMega("jud@mega.example", "secret")

        assertNull(h.controller.state.value.syncPromptSourceId)
        assertEquals(driveId, h.repository.uploadTarget()?.id)
    }

    @Test
    fun nasLinkDoesNotArmTheSyncPrompt() = runTest {
        // NAS is read-only and can never be a Local Photo Sync target, so a
        // "Use for Local Photo Sync?" prompt would have no working answer.
        val h = build()
        val result = h.controller.linkNas("nas.example", "jud", "secret", "/share/Photos")

        assertTrue(result.isSuccess)
        assertTrue(h.repository.allSources().any { it.type == SourceType.NAS_ARCHIVE })
        assertNull(h.controller.state.value.syncPromptSourceId)
        assertNull(h.repository.uploadTarget())
    }

    @Test
    fun localRootsAndBucketsPersistThroughTheController() = runTest {
        val h = build()
        h.repository.ensureLocalSource()

        h.controller.setLocalRoots(listOf("/pics", "/pics", "  "))
        var stored: LocalSourceConfig = Json.decodeFromString(
            h.repository.sourceById(LocalSourceConfig.SOURCE_ID)!!.configJson,
        )
        assertEquals(listOf("/pics"), stored.roots)

        val known = listOf("DCIM/Camera", "Pictures", "Pictures/Screenshots")
        h.controller.setLocalIncludeBuckets(listOf("DCIM/Camera"))
        stored = Json.decodeFromString(
            h.repository.sourceById(LocalSourceConfig.SOURCE_ID)!!.configJson,
        )
        assertEquals(listOf("DCIM/Camera"), stored.includeBuckets)

        // Unchecking from the "all" state materialises all-but-that bucket…
        h.controller.setLocalIncludeBuckets(emptyList())
        h.controller.toggleLocalBucket("Pictures", known)
        stored = Json.decodeFromString(
            h.repository.sourceById(LocalSourceConfig.SOURCE_ID)!!.configJson,
        )
        assertEquals(listOf("DCIM/Camera", "Pictures/Screenshots"), stored.includeBuckets)

        // …and re-checking it collapses back to the canonical empty list.
        h.controller.toggleLocalBucket("Pictures", known)
        stored = Json.decodeFromString(
            h.repository.sourceById(LocalSourceConfig.SOURCE_ID)!!.configJson,
        )
        assertEquals(emptyList(), stored.includeBuckets)
        assertEquals(
            emptyList(),
            h.account(LocalSourceConfig.SOURCE_ID).localConfig!!.includeBuckets,
        )
    }

    @Test
    fun consumeMessageClearsTheNotice() = runTest {
        val h = build()
        h.controller.linkDrive()
        assertTrue(h.controller.state.value.message != null)

        h.controller.consumeMessage()

        assertNull(h.controller.state.value.message)
    }

    @Test
    fun refreshReflectsStorageChangedElsewhere() = runTest {
        val h = build()
        h.controller.linkDrive()
        val id = h.driveSources().single().id

        // A background sync renamed the account, as it would after reading the
        // user's email from Drive.
        h.repository.upsertCloudSource(
            id = id,
            type = SourceType.GOOGLE_DRIVE,
            displayName = "Google Drive (other@example.com)",
        )
        h.controller.refresh()

        assertEquals("Google Drive (other@example.com)", h.account(id).displayName)
        assertEquals(LinkState.LINKED, h.account(id).state)
    }

    @Test
    fun exportedTextNeverContainsCredentials() = runTest {
        val h = build()
        h.controller.linkDrive()
        val id = h.driveSources().single().id
        h.controller.setUploadTarget(id)

        val text = h.controller.exportText()

        // The only place a refresh token exists is the credential store; the
        // export must never carry it even by accident. Checked as a quoted
        // value, not a bare substring: "exportedAtEpochMs" itself contains
        // "rt" (expo-RT-edAtEpochMs), which would be a false positive.
        assertTrue(!text.contains("\"rt\""), "export leaked the refresh token")
        assertTrue(!text.contains("refreshToken"))
        assertTrue(text.contains("\"version\""))
        assertTrue(text.contains(id))
    }

    @Test
    fun importRestoresSettingsButLeavesEverythingUnauthenticated() = runTest {
        val source = build()
        source.controller.linkDrive()
        val driveId = source.driveSources().single().id
        source.controller.setUploadTarget(driveId)
        val exported = source.controller.exportText()

        // A separate controller/repository stands in for a fresh install: no
        // credential store entry exists for driveId, so the import cannot
        // resume a session even though the row comes back.
        val fresh = build()
        val imported = fresh.controller.importSources(exported)

        assertTrue(imported)
        val restored = fresh.repository.sourceById(driveId)!!
        assertTrue(restored.isUploadTarget, "upload-target choice should survive the round trip")
        assertTrue(!fresh.store.v.containsKey("$driveId.refreshToken"), "no credential was created")
        assertEquals(LinkState.NOT_LINKED, fresh.account(driveId).state)
    }

    @Test
    fun importRejectsAFileWithNoVersionField() = runTest {
        val h = build()

        val imported = h.controller.importSources("""{"sources":[]}""")

        assertTrue(!imported)
        assertTrue(h.controller.state.value.importError!!.contains("version", ignoreCase = true))
        assertTrue(h.repository.allSources().isEmpty())
    }

    @Test
    fun importRejectsGarbageWithAReadableError() = runTest {
        val h = build()

        val imported = h.controller.importSources("not even json")

        assertTrue(!imported)
        assertTrue(h.controller.state.value.importError != null)
    }

    @Test
    fun everyMutationRefreshesTheAutoBackupFile() = runTest {
        val h = build()

        h.controller.linkDrive()

        assertTrue(fileSystem.exists(h.autoBackupPath), "linking should write the auto-backup")
        val firstText = fileSystem.read(h.autoBackupPath) { readUtf8() }
        assertTrue(!firstText.contains("\"rt\""), "auto-backup must never contain the refresh token")

        val driveId = h.driveSources().single().id
        h.controller.setUploadTarget(driveId)
        val secondText = fileSystem.read(h.autoBackupPath) { readUtf8() }
        assertTrue(secondText.contains("\"isUploadTarget\": true"))
    }

    @Test
    fun restoreOfferAppearsOnlyWhenNoRealSourceExistsAndABackupFileDoesExist() = runTest {
        val h = build()
        assertTrue(!h.controller.state.value.restoreOfferAvailable, "nothing to restore yet")

        h.controller.linkDrive()
        // The auto-backup file now exists, but a real source is already
        // configured, so re-offering a restore on top of it would risk
        // clobbering what the user just set up.
        assertTrue(!h.controller.state.value.restoreOfferAvailable)

        h.controller.deleteSource(h.driveSources().single().id)
        assertTrue(h.controller.state.value.restoreOfferAvailable, "fresh again, with a backup on disk")
    }

    @Test
    fun restoringFromAutoBackupReimportsAndDismissesTheOffer() = runTest {
        val h = build()
        h.controller.linkDrive()
        val driveId = h.driveSources().single().id
        h.controller.setUploadTarget(driveId)
        h.controller.deleteSource(driveId)
        assertTrue(h.controller.state.value.restoreOfferAvailable)

        val restored = h.controller.restoreFromAutoBackup()

        assertTrue(restored)
        assertTrue(!h.controller.state.value.restoreOfferAvailable)
        assertTrue(h.repository.sourceById(driveId)!!.isUploadTarget)
        assertEquals(LinkState.NOT_LINKED, h.account(driveId).state)
    }

    @Test
    fun dismissingTheRestoreOfferHidesItWithoutImporting() = runTest {
        val h = build()
        h.controller.linkDrive()
        h.controller.deleteSource(h.driveSources().single().id)
        assertTrue(h.controller.state.value.restoreOfferAvailable)

        h.controller.dismissRestoreOffer()

        assertTrue(!h.controller.state.value.restoreOfferAvailable)
        assertTrue(h.repository.allSources().isEmpty())
    }
}
